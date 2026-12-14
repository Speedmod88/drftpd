# Selective Upstream Backports (2026-12-14)

These changes extend `All_Fixes`; they do not replace it with upstream master or
5.0. The Java target and artifact versions stay Java 17 / 4.0.12-SNAPSHOT.

## Imported And Adapted

| Upstream PR | Backport |
| --- | --- |
| [711](https://github.com/drftpd-ng/drftpd/pull/711) | SSCN success replies use 200, retaining TLS checks and transfer state. |
| [712](https://github.com/drftpd-ng/drftpd/pull/712) | X-DUPE checks the complete STOR/PRET STOR filename and ignores PRET RETR/LIST. |
| [706](https://github.com/drftpd-ng/drftpd/pull/706), [719](https://github.com/drftpd-ng/drftpd/pull/719) | FIND rejects unknown sections rather than searching root, and matches names case-insensitively. |
| [724](https://github.com/drftpd-ng/drftpd/pull/724) | IMDb uses the transferred NFO's parent, including absolute-path uploads. Tiffara remains unchanged. |
| [707](https://github.com/drftpd-ng/drftpd/pull/707) | Negative nuke multipliers are refused by NUKE, FIND and the shared utility. |
| [705](https://github.com/drftpd-ng/drftpd/pull/705), [709](https://github.com/drftpd-ng/drftpd/pull/709) | Group-period statistics are case-insensitive; non-FTP STAT returns a clean refusal instead of a cast exception. |
| [725](https://github.com/drftpd-ng/drftpd/pull/725) | Invalid configured bind addresses fail startup; master binding stays at its startup value until restart. |
| [699](https://github.com/drftpd-ng/drftpd/pull/699) | Short temporary filenames; resolved link names over 255 UTF-8 bytes are skipped with a bounded warning set. |
| [700](https://github.com/drftpd-ng/drftpd/pull/700) | CommitManager serializes writes of the same object using 64 identity stripes, retaining existing commit timing and atomic replacement. |
| [686](https://github.com/drftpd-ng/drftpd/pull/686), [723](https://github.com/drftpd-ng/drftpd/pull/723) | REQFILLED credits qualifying uploaders, validates manifests and ignores untrusted SFVs; runner mode remains configurable. Includes upstream review corrections and tests. |
| [672](https://github.com/drftpd-ng/drftpd/pull/672) | Extends the existing shared CRC requests with bounded joined waits, generation-aware reply consumption and at most eight outstanding checksum timeouts before reconnect. Archive jobs keep existing destination copies on a master-side checksum timeout. |
| [673](https://github.com/drftpd-ng/drftpd/pull/673) | Per-slave upload/copy times and rename/move tombstones protect against stale remerge listings. Jobs avoid destinations currently remerging. |

Straightforward commits retain upstream authorship and cherry-pick provenance.
Overlapping changes were adapted to the fork's connection generations, deferred
operations, source-restricted archive jobs, persistent ownership and streaming
remerge. Transient remerge tracking does not alter saved VFS or wire formats.

The existing nonfatal checksum behavior and event-thread checksum guard remain.
Timeout 0 continues to mean no reply/join deadline. A joined checksum waiter that
times out does not cancel the original scan. File-not-found is returned only when
all available copies were explicitly reported missing; uncertainty remains an
unavailable-slave error. Existing one-argument APIs remain available; new internal
checksum callers carry the connection generation captured before issuing a command.

## Explicitly Excluded

- #441: no full in-memory filesystem tree / remerge scanner rewrite.
- #687: no per-save fsync, no replacement of the existing atomic writer or mirror timers.
- #698: no SRR protocol/plugin import.
- No Java 25, Lucene 10, json-io 5.0 migration or IPv6 protocol migration.
- Existing WebAdmin/DUPE2 caching, srrDB recovery, integrity audits, NFO display,
  SiteBot queues, adaptive workers, FULL-slave filtering and archive source
  restrictions remain in the combined source.

## Configuration And Theme Changes

`config/master.conf` and slave `config/slave.conf`: no new required keys.
Their `.conf.dist` comments clarify `master.ip` and `bind.ip`. A configured,
unresolvable value now stops startup instead of binding everywhere. An unset or
empty value retains all-interface binding. Changing master.ip requires restart;
SITE RELOAD preserves the active address and logs the restart requirement.

`config/plugins/request.conf` has these optional settings:

```properties
reqfilled.credit=uploaders
reqfilled.minsize=1MiB
```

Those are also the defaults for existing configs. A request is no longer filled
just because it has a directory: counted files must meet the minimum. Each
qualifying uploader gets a filled-request credit. Set `reqfilled.credit=runner`
to credit the command runner instead; the size check still applies.

FTP and IRC `config/commands/*/request.conf` document the optional permission:

```text
request.fill.override =siteop
```

It defaults to siteop when absent. With uploader crediting it permits forcing
incomplete requests, but does not bypass the total minimum size or award credit
to nonqualifying uploaders. Existing command permissions are retained.

Merge new `reqfilled.*` messages into the FTP/IRC request themes. The IRC request
announcer theme adds `${credited}`. Update the request JAR and themes together;
do not overwrite custom themes or configs wholesale. This fork continues using
the existing command `.conf` paths rather than importing a parallel set of
upstream command `.conf.dist` files.

## Runtime Files

Stop the master before deploying its updated files; keep a complete backup for
rollback. The changed master artifacts are:

- `build/drftpd-master-4.0.12-SNAPSHOT.jar`
- `build/drftpd-jobs-master-4.0.12-SNAPSHOT.jar`
- `build/drftpd-find-master-4.0.12-SNAPSHOT.jar`
- `build/drftpd-imdb-master-4.0.12-SNAPSHOT.jar`
- `build/drftpd-links-master-4.0.12-SNAPSHOT.jar`
- `build/drftpd-request-master-4.0.12-SNAPSHOT.jar`
- `lib/drftpd-common-4.0.12-SNAPSHOT.jar`
- `lib/drftpd-slave-4.0.12-SNAPSHOT.jar` (the master also uses slave classes)

For each slave being updated, stop it and deploy both:

- `build/drftpd-slave-4.0.12-SNAPSHOT.jar`
- `lib/drftpd-common-4.0.12-SNAPSHOT.jar`

Old slave versions remain protocol-compatible with the master-side backports.
Updating a slave supplies its fail-closed bind validation and shared utility
changes; it does not require enabling a new protocol extension. Keep each old
JAR set together for rollback rather than mixing shared libraries arbitrarily.

Other modules can be rebuilt as Maven dependencies without having changed source;
that does not mean every plugin needs replacement. The prepared runtime contains
the combined All_Fixes build, including the existing WebAdmin favicon and cache.

## Verification Scope

Tests cover the imported commands, both bind settings, same-object writer
serialization, long filenames, SFV trust/crediting, remerge upload/copy/rename
races, bounded checksum waits and late replies, and destination-copy retention.
Existing metadata persistence, jobs and WebAdmin tests are included. Browser
fixtures exercise DUPE2, cache/progress/scoring and the favicon without real wipes.
The selected Maven verification suite passed 232 tests with no failures, errors
or skips; the desktop/mobile browser fixture checks also passed.
No production deployment or PB-scale throughput benchmark is performed here.
