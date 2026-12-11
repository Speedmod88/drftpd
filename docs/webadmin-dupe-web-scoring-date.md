# Web-Only Scores and Release Date Added

The scoring editor defaults to Web only. Apply Web scores runs a bounded review
job against a completed, owner-matching scan, rechecks path visibility, and scores
the release basenames using case-insensitive Java regex matching. It never writes
autofreespace.conf, reloads settings, runs CRCs or calls slave transfer functions.
The maximum review size is 10000 releases. Rules and scored rows are retained in
that user's saved execution history, including across logout and master restarts.

Web scores are for ranking and filtering the review, not automatic keeper
decisions. The shared score, KEEP/Can delete status, eligibility and completion
information remain unchanged. Score basis selects Shared score or Web score;
minimum/maximum filters use that basis. Web ordering keeps duplicate groups
together and ranks their scored releases highest first. Changing filters clears
selections, and deletion still requires explicit confirmation and permission
checks. No file is deleted or selected automatically by applying Web scores.

The Shared rules mode retains its explicit confirmation, backed-up config save
and normal settings-reload requirement. Applying Web scores requires no reload.
New scans and CRC verification return to the shared score basis. Saved results
remain snapshots; applying Web scores does not refresh completion or physical data.

Date added is the release directory's VFS creationTime, displayed in the browser's
local time, with UTC available in the tooltip. This is not a metadata-provider
release date or a guaranteed original upload/arrival date. Recreated VFS entries
can have a later timestamp. Missing, invalid or legacy saved dates show Unknown;
run a new scan to populate them. Reading the date adds no slave or filesystem scan.

Deploy only drftpd-webadmin-master-4.0.12-SNAPSHOT.jar from the combined All_Fixes
runtime/master/build directory while the master is stopped, then restart.
No configuration, theme, library or slave changes are required. The existing
shared configuration is untouched unless Shared rules is explicitly saved.

Verification covers isolated Web jobs, source ownership, preservation of shared
decisions/configuration, timestamp fallbacks, saved rules/results, and browser
checks of Web/shared modes, score filters, dates, selection safety and responsive
desktop/mobile layouts. Browser API fixtures never execute a real deletion.
