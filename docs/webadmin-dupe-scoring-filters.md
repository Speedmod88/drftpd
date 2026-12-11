# WebAdmin DUPE2 Review Controls

Confirmation uses the available viewport width, up to 1600 pixels. Long selections
scroll and long paths wrap; the modal stays within mobile screens. Versioned asset
URLs prevent reuse of an older cached stylesheet or script after deployment.

Result filters select a case-insensitive substring of release keys/paths, an exact
status, and minimum/maximum scores. Filtering affects the currently loaded review,
not index discovery, group limits, completion, keeper decisions or saved history.
All matching rows remain on one page. Changing or clearing filters clears the
selection. Bulk UNKNOWN and deletion-candidate selection operate on visible rows;
manual selections still support KEEP, UNKNOWN and incomplete releases. Deletion
retains its existing confirmation and permission checks.

The scoring editor reads config/plugins/autofreespace.conf below WebAdmin's
configured config.root. It edits only dupe.score.N.regex/points, with consecutive
numbering. Other properties, keep buckets and comments are preserved. Java regex
validation, bounded rule counts/points, session/siteop/CSRF checks, version checks,
timestamped backups and atomic replacement apply. A concurrent edit returns a
conflict rather than overwriting it. The active .conf must exist; the editor does
not silently modify a distributed template or create a replacement config.

Saving requires explicit confirmation because these rules are shared with FIND,
DUPE2 and AutoFreeSpace and can affect automatic cleanup choices. Saving does not
reload settings, execute cleanup or rescore existing results. Apply with the
normal SITE RELOAD / !reload, then run a new scan. Existing saved results remain
snapshots of the rules used when they were created.

Deploy only drftpd-webadmin-master-4.0.12-SNAPSHOT.jar from the combined All_Fixes
runtime/master/build directory while the master is stopped, then restart.
No new configuration keys, theme files, libraries or slave changes are needed.
The scoring editor changes autofreespace.conf only when the operator saves it.

Regression checks include Java property continuation/escaping/Unicode handling,
unrelated setting preservation, validation, backups, optimistic conflicts and
unauthenticated endpoint access. The fixture-only Playwright test covers result
filters, hidden-selection safety, scoring confirmation/save, and a 29-release
delete confirmation at wide desktop, desktop and mobile sizes. No actual wipe is
executed during UI verification.
