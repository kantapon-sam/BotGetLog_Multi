# Release workflow

[Documentation index](../README.md) · [Auto Update](auto-update.md) · [Repository agreements](../../AGENTS.md)

Every public Bot release includes GitHub assets, Windows Auto Update, TrueLogs
and the scheduled collector displayed in Control Console. This also applies
when only a Desktop feature changes. Build the packages once and use the
verified dist archive as the source for both server deployments.

## Prepare and validate

1. Update the application version consistently in
   [project.properties](../../nbproject/project.properties),
   [manifest.mf](../../manifest.mf) and any version-specific launcher notes.
   Build with JDK 8 and the project's Ant build. Run regressions relevant to the
   collector, launcher or updater changes against the resulting artifacts.
2. Use [release.ps1](../../release.ps1) to prepare dist and portable packages.
   Review its parameters and local publisher configuration before running it.
   The helper can update the local manifest and tag; that does not by itself
   verify or publish GitHub release assets.
3. Check package layout, JAR versions, required libraries and SHA-256 sums.
   Exclude operational workbooks, credentials, logs and local evidence. Keep
   release binaries in release storage, not Git source commits. The build sources the empty workbook and site list from `defaults/release/`. The release script checks both packaged templates against those files.
4. Run `scripts/check_release_defaults.py` with Python 3.9+ as part of packaging.
   Verify the CSV pinned in `SiteReference.java` by launching an extracted copy.
   Compare its SHA-256 and mapping count to the scheduled Bot's
   `dist/defaults/NEW_Site.csv` before publishing. Stop on any mismatch.
   A reference change needs an approved distribution source and an updated
   digest. Never commit server workbooks, login data or a private CSV.
5. Commit the validated source, fetch and preserve remote changes, then publish
   through a normal fast-forward-safe push. Tag the exact source used for the
   release. Do not move a published tag or replace an existing version's assets.

The build can call the companion TrueLogs publisher when local configuration is
present. Use `-Dtrue.web.publish.skip=true` for a build that must not publish.
Do not interpret a local build as proof that a runtime was deployed.

## Publish the delivery channels

1. Create a draft GitHub Release for the source tag. Upload the dist ZIP,
   portable ZIP and checksum file. Keep the public body below **500 characters**
   for older Java 8 clients, with a link to detailed notes at the release tag.
2. Download the uploaded assets and verify their hashes and contents before
   publishing the release.
3. Publish [update/version.json](../../update/version.json) with that version,
   published dist URL and verified SHA-256. The manifest must not point at an
   unavailable or unverified asset. Verify the remote commit and test the public
   raw manifest, release-note enrichment and actual download using Java 8.
   Raw GitHub caches may briefly serve the previous manifest after a push.
4. Publish the matching immutable TrueLogs core through the companion
   [runtime publisher](https://github.com/kantapon-sam/LLDP_MapViewer/blob/main/true-log-console/README.md).
   Include a matching worker when its contract changed. Verify the current
   pointer, artifact hashes and a new job. Running jobs retain their pinned
   runtime; a core update does not require restarting the TrueLogs service.
5. Check the scheduled collector and workflow are idle. Hold the checkpoint
   scheduler's existing cycle lock, recheck activity, and keep a verified backup
   of the installed collector. Verify the libraries, stage the tested JAR on
   the same filesystem, then atomically replace `dist/BotGetLog_TrueCorp.jar`.
   Compare the active and default command sheets with the clean release workbook
   using `python3 scripts/sync_release_cmdset.py --template <verified-defaults-xlsx> --dist <bot-dist>`.
   For missing commands add `--apply --backup-dir <new-private-backup-directory>` under
   the same lock, then recheck. Existing command differences need review.
   Validate the installed JAR offline before releasing the lock. Restore the
   backup if validation fails. Preserve workbooks, credentials, logs, budgets,
   cron and scheduler scripts. Leave the next run to the scheduler.

## Verify the same build is installed

| Destination | Evidence |
| --- | --- |
| Windows Auto Update | Fetch the public manifest, check the dist ZIP against its SHA-256 and hash `BotGetLog_TrueCorp.jar` inside it. |
| TrueLogs | Resolve `bot-runtime/current.json` to its release, check the release manifest and hash the actual `TrueUserCollector.jar`. |
| Scheduled Bot | Read `Implementation-Version` from `dist/BotGetLog_TrueCorp.jar` as Control Console does for **Bot Installed**, and hash that file. |

Require the same version and collector SHA-256 in all three places. Existing
TrueLogs jobs can retain their original runtime. If a destination is unavailable
or the scheduled workflow is busy, report the outstanding version and retry
with the same release when available. A successful Desktop download alone
does not confirm server activation.

Use the companion [OPERATIONS](https://github.com/kantapon-sam/LLDP_MapViewer/blob/main/docs/OPERATIONS.md)
for the maintained scheduler and deployment boundaries. Do not install the old
scheduler copies in this repository over the maintained server scripts.

Documentation-only organization does not require a new application version.
Keep historical release notes under `docs/releases/`; links pinned to older
release tags remain valid after files move on `master`.
