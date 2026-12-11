# DUPE2 Action Progress

A progress bar sits next to the DUPE2 status below the section controls. It shows
the current phase, work counters, current release/file or command where available,
elapsed execution time (or queued time), last server response age and last actual
work-update age.

Index discovery counts returned entries page by page. Release-path and metadata
processing, Web scoring, verification, moves and wipes report actual per-phase
counters. Verification updates its detail from the existing per-file CRC output.
RNFR/RNTO and SITE WIPE show waiting-for-reply phases around the existing command
calls. No command is reordered, retried, cancelled or replayed by this indicator.

Unknown totals use an indeterminate bar rather than invented percentages.
Determinate counts apply to the displayed phase, not a weighted overall estimate;
the bar may restart when phases change. A responding HTTP server does not prove
the worker has advanced: last-work-update time is separate and is never refreshed
merely by polling. Long index queries, duplicate matching and slave CRC reads can
legitimately remain in one phase. A stale server response is explicitly displayed
as waiting, not as fresh work. Connection loss leaves background job outcome
unknown; users must inspect its result before retrying destructive commands.

The existing 1.2-second job polling remains unchanged. A one-second browser timer
only updates elapsed/response-age labels locally and stops on completion, failure,
interruption or logout. Progress is a bounded in-memory snapshot and is included
in normal result/history saves, not serialized after every item. Existing history
recovery still marks interrupted jobs instead of automatically replaying them.

Deploy only drftpd-webadmin-master-4.0.12-SNAPSHOT.jar from the combined All_Fixes
runtime/master/build directory while the master is stopped, then restart. No
configuration, theme, library or slave updates are required. Existing scoring,
filters, date columns, permission checks and deletion confirmation are preserved.

Checks cover real index-page counters, unknown totals, timestamp immutability on
reads, bounded details, Web scoring progress, history serialization, and desktop/
mobile rendering of indeterminate, determinate, stale-response and terminal states.
Browser checks use fixtures and never execute an actual wipe.
