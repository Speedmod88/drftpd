# Remerge Case-Only Directory Duplicates

## Failure

A slave can report Linux directory siblings whose names differ only by case.
The master VFS resolves names case-insensitively. Its sorted remerge loop consumed
the VFS destination for the first directory entry, then treated the second entry
as an unscanned directory (case 2 or case 3). During a partial remerge this requests
a full fallback; the same mismatch during that fallback disconnects the slave.

## Fix

The master lazily removes repeated directory names from each received listing,
using the VFS's case-insensitive comparison. It logs the ignored directory entry.
The first directory entry is retained. Regular files, including same-name file
collisions, keep their original order and existing reconciliation behavior.

No physical directory or file is renamed, deleted or moved by this filter. It
does not mark a missing subtree as scanned or a release as complete. A genuinely
unscanned directory still requests the existing full-remerge fallback.

This is a per-listing guard, not an in-memory filesystem tree. Streaming and
child-first traversal remain unchanged. No protocol, slave, configuration, CRC,
ownership, atomic-save or upload-selection changes are included.

This does not give physically distinct case-only siblings independent FTP names:
the VFS remains case-insensitive. It also does not change the existing handling
of multiple child-directory snapshots sent by an older slave.

## Deployment

Only `runtime/master/build/drftpd-master-4.0.12-SNAPSHOT.jar` changes for this fix.
Stop the master before replacement. No new slave update or config changes are
required for the directory guard itself.

The JAR is built from the combined `All_Fixes` source, including PR #87. Sites
that have not deployed #87 must also deploy its matching shared libraries and
changed plugins; see `docs/upstream-selective-backports.md`. Do not install the
combined master JAR over an older, mismatched library set.

Tests reproduce the old case-2 and case-3 failures, verify preservation of child
files and regular-file collisions, and retain failure for a genuinely missing
directory. Existing remerge upload/copy/rename protections are tested too.
The focused core build passed 92 tests, including 32 directory-remerge tests.
