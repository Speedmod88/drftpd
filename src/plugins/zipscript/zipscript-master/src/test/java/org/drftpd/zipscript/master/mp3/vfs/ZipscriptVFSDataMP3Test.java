package org.drftpd.zipscript.master.mp3.vfs;

import java.io.FileNotFoundException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.event.AsyncThreadSafeEventService;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.zipscript.common.mp3.AsyncResponseMP3Info;
import org.drftpd.zipscript.common.mp3.ID3Tag;
import org.drftpd.zipscript.common.mp3.MP3Info;
import org.drftpd.zipscript.master.mp3.ZipscriptMP3Issuer;
import org.drftpd.zipscript.master.mp3.event.MP3Event;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ZipscriptVFSDataMP3Test {
    private static MP3Info audio() {
        var info = new MP3Info();
        info.setBitrate(320000);
        return info;
    }

    private static final class Fixture {
        final GlobalContext context = mock(GlobalContext.class, RETURNS_DEEP_STUBS);
        final AsyncThreadSafeEventService events = mock(AsyncThreadSafeEventService.class);
        final DirectoryHandle dir = mock(DirectoryHandle.class);
        final RemoteSlave slave = mock(RemoteSlave.class);
        final ZipscriptMP3Issuer issuer = mock(ZipscriptMP3Issuer.class);
        final Map<String, MP3Info> metadata = new ConcurrentHashMap<>();
        final MP3Info info = audio();

        Fixture() throws Exception {
            when(dir.getPath()).thenReturn("/SECTION/Release-GRP");
            when(dir.getPluginMetaData(MP3Info.MP3INFO)).thenAnswer(call -> {
                if (!metadata.containsKey("directory")) throw new KeyNotFoundException();
                return metadata.get("directory");
            });
            doAnswer(call -> { metadata.put("directory", call.getArgument(1)); return null; })
                    .when(dir).addPluginMetaData(eq(MP3Info.MP3INFO), any(MP3Info.class));
            when(context.getSlaveManager().getProtocolCentral().getIssuerForClass(ZipscriptMP3Issuer.class))
                    .thenReturn(issuer);
            when(issuer.issueMP3FileToSlave(eq(slave), anyString())).thenReturn("index");
            when(slave.fetchResponse("index")).thenReturn(new AsyncResponseMP3Info("index", info));
        }

        FileHandle file(String name) throws Exception {
            var file = mock(FileHandle.class);
            when(file.getName()).thenReturn(name);
            when(file.getPath()).thenReturn("/SECTION/Release-GRP/" + name);
            when(file.getParent()).thenReturn(dir);
            when(file.isFile()).thenReturn(true);
            when(file.getSize()).thenReturn(100L);
            when(file.getXfertime()).thenReturn(100L);
            when(file.getASlaveForFunction()).thenReturn(slave);
            when(file.getPluginMetaData(MP3Info.MP3INFO)).thenThrow(new KeyNotFoundException());
            return file;
        }

        MP3Info read(org.drftpd.master.vfs.InodeHandle inode) throws Exception {
            try (var global = mockStatic(GlobalContext.class)) {
                global.when(GlobalContext::getGlobalContext).thenReturn(context);
                global.when(GlobalContext::getEventService).thenReturn(events);
                return new ZipscriptVFSDataMP3(inode).getMP3Info();
            }
        }
    }

    @Test void cachedAudioDoesNotRequireOptionalTags() throws Exception {
        var f = new Fixture();
        var file = f.file("track.mp3");
        doReturn(f.info).when(file).getPluginMetaData(MP3Info.MP3INFO);
        assertSame(f.info, f.read(file));
        var tag = new ID3Tag();
        tag.setGenre((byte) 0);
        f.info.setID3Tag(tag);
        assertSame(f.info, f.read(file));
        verifyNoInteractions(f.issuer, f.events);
    }

    @Test void repeatedTaglessDirectoryReadsOnlyFetchAndAnnounceOnce() throws Exception {
        var f = new Fixture();
        var file = f.file("track.mp3");
        when(f.dir.getFilesUnchecked()).thenReturn(Set.of(file));
        for (int i = 0; i < 100; i++) assertSame(f.info, f.read(f.dir));
        verify(f.issuer).issueMP3FileToSlave(eq(f.slave), anyString());
        verify(f.events).publishAsync(any(MP3Event.class));
    }

    @Test void concurrentUploadsPublishOneFirstEvent() throws Exception {
        var f = new Fixture();
        var first = f.file("01.mp3");
        var second = f.file("02.mp3");
        var barrier = new CyclicBarrier(2);
        when(f.slave.fetchResponse("index")).thenAnswer(call -> {
            barrier.await(5, TimeUnit.SECONDS);
            return new AsyncResponseMP3Info("index", f.info);
        });
        var workers = Executors.newFixedThreadPool(2);
        try {
            var a = workers.submit(() -> f.read(first));
            var b = workers.submit(() -> f.read(second));
            assertSame(f.info, a.get(10, TimeUnit.SECONDS));
            assertSame(f.info, b.get(10, TimeUnit.SECONDS));
            verify(f.dir).addPluginMetaData(MP3Info.MP3INFO, f.info);
            verify(f.events).publishAsync(any(MP3Event.class));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test void emptyParserResponseIsNotCachedOrAnnounced() throws Exception {
        var f = new Fixture();
        var file = f.file("track.mp3");
        when(f.dir.getFilesUnchecked()).thenReturn(Set.of(file));
        when(f.slave.fetchResponse("index")).thenReturn(new AsyncResponseMP3Info("index", new MP3Info()));
        assertThrows(FileNotFoundException.class, () -> f.read(f.dir));
        assertTrue(f.metadata.isEmpty());
        verifyNoInteractions(f.events);
    }

    @Test void activeAndUnfinishedFilesRemainSkipped() throws Exception {
        var f = new Fixture();
        var active = f.file("active.mp3");
        var unfinished = f.file("unfinished.mp3");
        when(active.isUploading()).thenReturn(true);
        when(unfinished.getXfertime()).thenReturn(-1L);
        when(f.dir.getFilesUnchecked()).thenReturn(Set.of(active, unfinished));
        assertThrows(FileNotFoundException.class, () -> f.read(f.dir));
        verifyNoInteractions(f.issuer, f.events);
    }

    @Test void removingDirectoryMetadataAllowsFreshFirstAnnouncement() throws Exception {
        var f = new Fixture();
        var file = f.file("track.mp3");
        when(f.dir.getFilesUnchecked()).thenReturn(Set.of(file));
        f.read(f.dir);
        f.metadata.clear();
        f.read(f.dir);
        verify(f.events, times(2)).publishAsync(any(MP3Event.class));
    }
}
