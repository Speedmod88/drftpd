# DUPE2 Persistent Reviews

DUPE2 keeps using the existing Lucene release catalogue for discovery. WebAdmin
now stores gzip-compressed review snapshots beside `srrdb.state.file`, normally
`userdata/webadmin/dupe-cache`. This is a result cache, not a second authoritative
CRC database. No additional database dependency or slave update is needed.

## Configuration

Optional keys in `config/plugins/webadmin.conf` (defaults shown):

```properties
dupe2.cache.enabled=true
dupe2.cache.background=true
dupe2.cache.scopes=32
dupe2.cache.refresh.minutes=15
```

Existing configs inherit these defaults. Set `dupe2.cache.background=false` to
disable scheduling, or `dupe2.cache.enabled=false` to use only live reviews.
SITE RELOAD/restart applies changes. Reload invalidates WebAdmin login sessions.

## Behavior

- The first absolute-path scan builds a snapshot. Subsequent identical account,
  path and group-limit scans read that snapshot without repeating index discovery.
  Release-name queries remain live. Web-only scores never overwrite shared data.
- Only previously scanned scopes are refreshed automatically, not every section
  on the site. Retained scopes survive restart; a new master process treats their
  old results as outdated. Different accounts do not share snapshots.
- One existing DUPE2 review worker handles manual jobs and background refreshes.
  A 30-second scheduler starts at most one refresh when that worker is idle and
  its queue is empty. It never runs CRC verification or deletion. An already
  running background review can delay a new manual DUPE2 job; it does not occupy
  FTP transfer, SiteBot or HTTP request workers.
- Cached reads use a separate bounded single reader so a long background scan
  does not hold up snapshot display. Cache misses/corruption return to the review
  queue rather than starting an additional concurrent index scan.
- VFS events on both event buses and transfer events mark all snapshots outdated,
  covering duplicate partners in other sections. Refreshes coalesce changes:
  at least 60 seconds since the last snapshot and a 30-second quiet period, or
  the configured maximum age. Failed attempts back off for the refresh interval.
  Busy workers can delay refreshing beyond this age; it is not a deadline.
- The UI shows the displayed snapshot time, freshness and running background
  phase. When newer results exist it says so without replacing checked rows.
  Scan directory loads the latest snapshot; Refresh now always rebuilds it.
  Background executions and their progress/results also appear in saved history.
- Current account access and per-directory visibility are checked on cache reads.
  Before WIPE/MOVE, all selected duplicate groups are reviewed again using current
  VFS metadata, scores, completion, sizes and timestamps. Changed groups stop the
  operation before the first command. Active-transfer/permission checks and normal
  FTP command hooks remain in place. This is not a transaction against concurrent
  FTP users; normal per-operation checks still apply.
- Snapshots use atomic replacement. Invalid/truncated/oversized files are discarded
  and a live scan remains available. The default bound is 32 snapshots, each at
  most 16 MiB uncompressed (usually much smaller compressed). Rows are not retained
  in an unbounded new RAM map. Existing job/history retention remains separate.

This first version rebuilds whole watched scopes, with conservative global
invalidation. It does not implement per-release incremental database updates or
promise a measured latency improvement on a production PB-scale archive.

## Deployment And Verification

Replace only `runtime/master/build/drftpd-webadmin-master-4.0.12-SNAPSHOT.jar`
while the master is stopped, then restart. No slave JAR changes. The updated
`webadmin.conf.dist` documents the optional settings; do not overwrite live config.

Tests cover compressed restart recovery, account/scope/limit separation, eviction,
corruption/size limits, coalescing, forced refresh, visibility changes, scheduler
backoff and destructive preflight. Fixture-browser tests cover cached/fresh/stale
labels, background phase, Refresh now and desktop/mobile layout. No real wipe or
production-server load benchmark is performed by these tests.
