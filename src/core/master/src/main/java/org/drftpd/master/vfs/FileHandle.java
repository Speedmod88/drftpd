/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.drftpd.master.vfs;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.event.AsyncThreadSafeEventService;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.slave.exceptions.ObjectNotFoundException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

/**
 * @author zubov
 * @version $Id$
 */
public class FileHandle extends InodeHandle implements FileHandleInterface {
    protected static final Logger logger = LogManager.getLogger(FileHandle.class.getName());

    private static final ConcurrentHashMap<ChecksumRequestKey, CompletableFuture<Long>> ACTIVE_CHECKSUMS =
            new ConcurrentHashMap<>();

    public FileHandle(String path) {
        super(path);
    }

    @Override
    /**
     * @see org.drftpd.master.vfs.InodleHandle#getInode()
     */
    protected VirtualFileSystemFile getInode() throws FileNotFoundException {
        VirtualFileSystemInode inode = super.getInode();
        if (inode instanceof VirtualFileSystemFile) {
            return (VirtualFileSystemFile) inode;
        }
        throw new ClassCastException("FileHandle object pointing to Inode:"
                + inode);
    }

    /**
     * @return a Set containing the names of the slaves that contain the File.
     * @throws FileNotFoundException
     */
    public Set<String> getSlaveNames() throws FileNotFoundException {
        return new HashSet<>(getInode().getSlaves());
    }

    /**
     * Returns the FTP group credited for this file even when the visible VFS
     * group is configured to show its storage slave.
     */
    public String getRaceGroup() throws FileNotFoundException {
        return getInode().getRaceGroup();
    }

    /**
     * @return a Set containing the slaves that contain the File.
     * @throws FileNotFoundException
     */
    public Set<RemoteSlave> getSlaves() throws FileNotFoundException {
        HashSet<RemoteSlave> slaves = new HashSet<>();
        for (String slave : getInode().getSlaves()) {
            try {
                slaves.add(getGlobalContext().getSlaveManager().getRemoteSlave(
                        slave));
            } catch (ObjectNotFoundException e) {
                getInode().removeSlave(slave);
            }
        }
        return slaves;
    }

    /**
     * @return a filtered Collection containing only the avaiable slaves of
     * the Inode.
     * @throws NoAvailableSlaveException
     * @throws FileNotFoundException
     */
    public Collection<RemoteSlave> getAvailableSlaves()
            throws NoAvailableSlaveException, FileNotFoundException {
        HashSet<RemoteSlave> rslaves = new HashSet<>();
        for (RemoteSlave rslave : getSlaves()) {
            if (rslave.isAvailable()) {
                rslaves.add(rslave);
            }
        }
        if (rslaves.isEmpty()) {
            throw new NoAvailableSlaveException();
        }
        return rslaves;
    }

    /**
     * Removes a slave from the slavelist.
     */
    public void removeSlave(RemoteSlave sourceSlave)
            throws FileNotFoundException {
        getInode().removeSlave(sourceSlave.getName());
    }

    /**
     * @return the first slave of the slave list.
     * @throws FileNotFoundException     if there's no such file.
     * @throws NoAvailableSlaveException if there's no avaiable slave.
     */
    public RemoteSlave getASlaveForFunction() throws FileNotFoundException,
            NoAvailableSlaveException {
        for (RemoteSlave rslave : getAvailableSlaves()) {
            return rslave;
        }
        throw new NoAvailableSlaveException("No slaves are online for file "
                + this);
    }

    /**
     * @return the CRC32 of the file.
     * @throws FileNotFoundException     if there's no such file.
     * @throws NoAvailableSlaveException if there's no available slave.
     */
    public long getCheckSum() throws NoAvailableSlaveException,
            FileNotFoundException {
        long checksum = getInode().getChecksum();
        if (checksum == 0L) {
            return getCheckSumFromSlave();
        }
        return checksum;
    }

    /**
     * Changes the CRC32 of the File.
     *
     * @param checksum
     * @throws FileNotFoundException
     */
    public void setCheckSum(long checksum) throws FileNotFoundException {
        VirtualFileSystemFile file = getInode();
        file.setChecksum(checksum);
    }

    /**
     * @return the cached CRC32 of the file.
     * @throws FileNotFoundException if there's no such file.
     */
    public long getCheckSumCached() throws FileNotFoundException {
        return getInode().getChecksum();
    }

    /**
     * @return the CRC32 of the file ignoring the cached value.
     * @throws FileNotFoundException     if there's no such file.
     * @throws NoAvailableSlaveException if there's no available slave.
     */
    public long getCheckSumFromSlave() throws NoAvailableSlaveException,
            FileNotFoundException {
        long size = getSize();
        if (size == 0L) {
            return 0L;
        }
        if (AsyncThreadSafeEventService.isEventHandlerThread()) {
            throw new NoAvailableSlaveException(
                    "Remote checksum lookup deferred from an asynchronous event handler");
        }

        ChecksumRequestKey requestKey = new ChecksumRequestKey(getPath(), size, lastModified());
        CompletableFuture<Long> checksum = new CompletableFuture<>();
        CompletableFuture<Long> activeChecksum = ACTIVE_CHECKSUMS.putIfAbsent(requestKey, checksum);
        if (activeChecksum != null) {
            logger.debug("Joining active checksum scan for {}", getPath());
            return awaitChecksum(requestKey, activeChecksum);
        }

        try {
            long checksumValue = fetchFreshChecksum();
            checksum.complete(checksumValue);
            return checksumValue;
        } catch (FileNotFoundException | NoAvailableSlaveException e) {
            checksum.completeExceptionally(e);
            throw e;
        } catch (RuntimeException | Error e) {
            checksum.completeExceptionally(e);
            throw e;
        } finally {
            ACTIVE_CHECKSUMS.remove(requestKey, checksum);
        }
    }

    private long fetchFreshChecksum() throws NoAvailableSlaveException, FileNotFoundException {
        synchronized (getInode()) {
            Exception lastFailure = null;
            int missing = 0;
            Collection<RemoteSlave> available = getAvailableSlaves();
            for (RemoteSlave rslave : available) {
                try {
                    long checksum = rslave.getCheckSumForPath(getPath());
                    setCheckSum(checksum);
                    return checksum;
                } catch (FileNotFoundException e) {
                    missing++;
                    lastFailure = e;
                } catch (IOException | SlaveUnavailableException e) {
                    lastFailure = e;
                    logger.warn("Unable to fetch checksum for {} from slave {}: {}",
                            getPath(), rslave.getName(), e.getMessage());
                }
            }

            if (missing == available.size()) throw new FileNotFoundException("Every available slave reports missing file " + getPath());
            String failureMessage = lastFailure == null || lastFailure.getMessage() == null
                    ? "" : ": " + lastFailure.getMessage();
            throw new NoAvailableSlaveException(
                    "Unable to fetch checksum for " + getPath() + failureMessage);
        }
    }

    private long awaitChecksum(ChecksumRequestKey requestKey, CompletableFuture<Long> checksum)
            throws NoAvailableSlaveException, FileNotFoundException {
        try {
            long bound = 0L;
            for (RemoteSlave slave : getAvailableSlaves()) {
                int timeout = slave.getResponseTimeoutMillis();
                if (timeout == 0) return checksum.get();
                bound = Math.addExact(bound, 2L * Math.max(1, timeout));
            }
            return checksum.get(Math.max(1, bound), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new NoAvailableSlaveException("Timed out joining checksum scan for " + requestKey.path());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoAvailableSlaveException(
                    "Interrupted while waiting for checksum of " + requestKey.path());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof FileNotFoundException) {
                throw (FileNotFoundException) cause;
            }
            if (cause instanceof NoAvailableSlaveException) {
                throw (NoAvailableSlaveException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new NoAvailableSlaveException(
                    "Unable to fetch checksum for " + requestKey.path() + ": " + cause.getMessage());
        }
    }

    private record ChecksumRequestKey(String path, long size, long lastModified) {
    }

    /**
     * Add a slave to the slave list.
     *
     * @param destinationSlave
     * @throws FileNotFoundException if there's no such file.
     */
    public void addSlave(RemoteSlave destinationSlave)
            throws FileNotFoundException {
        getInode().addSlave(destinationSlave.getName());
    }

    /**
     * Adds a slave that just received this file by a copy from another slave (job manager, archive): a remerge of
     * that slave whose listing predates the copy keeps it on the file.
     *
     * @throws FileNotFoundException if there's no such file.
     */
    public void addSlaveAfterCopy(RemoteSlave destinationSlave) throws FileNotFoundException {
        getInode().addSlaveAfterCopy(destinationSlave.getName());
    }

    /**
     * @return the xfertime.
     * @throws FileNotFoundException if there's no such file.
     */
    public long getXfertime() throws FileNotFoundException {
        return getInode().getXfertime();
    }

    /**
     * Sets the xfertime of this file
     *
     * @throws FileNotFoundException if there's no such file.
     */
    public void setXfertime(long x) throws FileNotFoundException {
        getInode().setXfertime(x);
    }

    public boolean isUploading() throws FileNotFoundException {
        return getInode().isUploading();
    }

    public boolean isDownloading() throws FileNotFoundException {
        return getInode().isDownloading();
    }

    public boolean isTransferring() throws FileNotFoundException {
        return getInode().isTransferring();
    }

    /**
     * @return true if an upload of this file to the given slave has not finished yet
     */
    public boolean isUploadingTo(RemoteSlave rslave) throws FileNotFoundException {
        return getInode().isUploadingTo(rslave.getName());
    }

    /**
     * @return when (master clock) the given slave last received this file while a remerge was open (end of an upload
     * to it, or {@link #addSlaveAfterCopy}), 0 if unknown
     */
    public long getReceivedAt(RemoteSlave rslave) throws FileNotFoundException {
        return getInode().getReceivedAt(rslave.getName());
    }

    public void abortTransfers(String reason) throws FileNotFoundException {
        getInode().abortTransfers(reason);
    }

    public void abortUploads(String reason) throws FileNotFoundException {
        getInode().abortUploads(reason);
    }

    public void abortDownloads(String reason) throws FileNotFoundException {
        getInode().abortDownloads(reason);
    }

    /**
     * @return true if there's an avaiable slave for the file or
     * false if there isn't.
     */
    public boolean isAvailable() throws FileNotFoundException {
        try {
            return !getAvailableSlaves().isEmpty();
        } catch (NoAvailableSlaveException e) {
            return false;
        }
    }

    /**
     * Returns the size of the file in bytes
     */
    public long getSize() throws FileNotFoundException {
        return getInode().getSize();
    }

    /**
     * Changes the size of the file.
     *
     * @param size
     * @throws FileNotFoundException
     */
    public void setSize(long size) throws FileNotFoundException {
        getInode().setSize(size);
        getInode().commit();
    }

    @Override
    public boolean isDirectory() {
        return false;
    }

    @Override
    public boolean isFile() {
        return true;
    }

    @Override
    public boolean isLink() {
        return false;
    }

    @Override
    public void deleteUnchecked() throws FileNotFoundException {
        synchronized (getInode()) {
            abortTransfers("File " + getPath() + " is being deleted");
            for (RemoteSlave rslave : getSlaves()) {
                rslave.simpleDelete(getPath());
            }
            super.deleteUnchecked();
        }
    }
}
