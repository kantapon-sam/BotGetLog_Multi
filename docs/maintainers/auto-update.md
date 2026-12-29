# Desktop Auto Update

[Documentation index](../README.md) · [Release workflow](releasing.md)

The launcher checks for a newer version at startup and asks the user before
installing it. It reads its installed version from the JAR's
`Implementation-Version`, then fetches the published [update manifest](../../update/version.json)
from the `master` branch on raw GitHub. Users can move directly to the latest
published version; intermediate versions need not be installed separately.

## Update flow

1. Fetch the manifest and compare versions.
2. Enrich the update prompt with GitHub Release notes.
3. After user confirmation, download the dist ZIP and verify its SHA-256.
4. Start the separate `updater/BotGetLog_Updater.jar` process so it can replace
   application files after the launcher exits.
5. Apply the package and relaunch the application.

The downloader retries failed downloads and can use the GitHub release-asset API
when the normal download route fails. A failed checksum prevents installation.
The updater keeps the operational `UserInterface_Input.xlsx`, `DTAC_Database.csv`, `_output` and
`launcher-data`, including saved credentials and ZTE Enable settings. Application
JARs, the default workbook, `lib`, `updater` and `README.TXT` are updated. Existing workbook
data is retained; supported command-set migrations are handled by the updater.

Starting with 1.2.58 the updater keeps the installed site file through package
cleanup and extraction. On the first launcher start of each release,
[SiteReference](../../src/com/java/updater/SiteReference.java) compares
`defaults/NEW_Site.csv` with the approved server digest. If needed, it fetches
the pinned, already published CSV over HTTPS, normalizes Windows line endings,
verifies SHA-256, backs up the previous file and replaces it atomically.
The ZIP contains only a header until this first online launch. Failure keeps the
previous file and retries at next startup. Check `_output/System_Log/update.log`
and the `New site reference` line during Description export. This is a
release snapshot. It does not continuously mirror edits on the server.

Close Excel before updating. The updater compares all populated `cmdSet`
cells, checks the saved workbook before installing it and stops on failure
before changing the launcher version. An absent Input is initialized from the
clean template. Backups are local under `_output/System_Log/Input_Backup`.

Launchers from 1.1.30 onward use the incoming updater. Before upgrading from
1.1.29 or earlier, back up the file outside the application and restore it
after installation. Manual ZIP extraction can also overwrite local files.

The dist ZIP contains the application files at its root, including
`Bot Tool Launcher.jar`, `BotGetLog_TrueCorp.jar`, `BotGetLog_DTAC.jar`,
`README.TXT`, `defaults/`, `lib/` and `updater/`. Do not wrap them in another
`dist/` directory. The portable ZIP is for a complete Windows installation and
also includes Java and `run.bat`; the manifest points to the dist ZIP.

## Source and diagnostics

- [AutoUpdateManager.java](../../src/com/java/updater/AutoUpdateManager.java): startup check, manifest, release notes and verified download
- [UpdaterMain.java](../../src/com/java/updater/UpdaterMain.java): package installation and preservation rules
- [AppMetadata.java](../../src/com/java/shared/AppMetadata.java): installed version and application paths
- [Manifest template](../../update/version.template.json): version, asset URL, SHA-256 and notes

Update diagnostics are written to `_output/System_Log/update.log`. A test
installation can override the manifest with the JVM property
`-Dbotgetlog.update.manifestUrl=<manifest-url>`.

Publish and verify release assets before publishing the manifest. Test both
manifest download and release-note enrichment on Java 8: clients before 1.2.21
can fail on a long public release body. Keep that body below 500 characters and
link to detailed documentation. See the [release workflow](releasing.md).
