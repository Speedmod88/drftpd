# MP3 Metadata Without Optional ID3 Tags

MP3 cache validity is based on a positive parsed audio bitrate, not on the
presence of optional ID3 genre/year fields. Tagless audio and partially tagged
audio no longer cause repeated slave reads and repeated first-MP3 events during
directory metadata lookups. Unknown fields remain unknown rather than being
guessed from the release name.

Directory metadata publication and first-event creation are serialized with a
bounded set of path-based locks. Slave reads occur outside those locks. Concurrent
uploads into one directory cannot each publish a first event. Other releases,
the normal transfer pipeline and checksum behavior are unchanged. Removing the
directory MP3 metadata (as the existing last-MP3 DELE hook does) permits a new
first event. This is not a persistent announcement history across VFS rebuilds.

The legacy slave parser still reads ID3v1 only. A file with ID3v2 but no ID3v1 can
therefore still have unknown genre/year. A representative file or tag report is
needed to confirm whether that explains any particular missing value. ID3v2
support is not part of this fix.

Deploy drftpd-zipscript-master-4.0.12-SNAPSHOT.jar from the combined All_Fixes
runtime/master/build directory with the master stopped, then restart. No slave,
library, protocol, theme or configuration changes are required.
