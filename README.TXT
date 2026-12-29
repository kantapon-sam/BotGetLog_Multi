BotGetLog_Multi
===============

Included tools:
- Bot Tool Launcher.jar
- BotGetLog_TrueCorp.jar
- BotGetLog_DTAC.jar
- Link_Optical.jar
- ARP.jar
- PTP.jar
- MPLS_LSP.jar
- SID.jar
- Segment_Routing_Prefix.jar
- HW-Interface.jar
- ISIS_Peer.jar
- Deleted_Log_Checker.jar

How to run:
1. Portable package: run run.bat.
2. Dist package: run "Bot Tool Launcher.jar" with Java.

DTAC LLDP Auto:
- Open BotGetLog [DTAC] and enable LLDP Auto to follow AG, CO and AC neighbors.
- Select Y on starting LLDP-Link_OPTIC rows in deviceList_DTAC. All DTAC rows can supply addresses.
- Put DTAC_Database.csv (Device Name,IP) beside the JAR. A unique name/IP pair sets the name for that IP.
- Excel still selects the IP and row. If the CSV pair is missing or ambiguous, the Excel name stays in use.
- Close Excel and CSV before starting. After a fresh collection, matching command prompts and a verified
  local loopback IP allow Auto to correct existing names in Excel, CSV, log filenames and reports.
- Check Name_Updates.csv in the run folder. Changed inputs are backed up in _output/System_Log/Input_Backup.
- Original log text is preserved. Reused logs never change the inputs.
- Auto checks _output/Total_Log and earlier Auto runs before SSH, including previous days.
  It uses the newest complete matching log by filename date, then modification time.
  For a fresh collection, move all matching logs out of both locations before starting.
- Leave login blank to check local logs. Only missing or incomplete nodes need collection.
- Unreachable nodes go to the bounded network retry queue without a confirmation dialog.
- Shared nodes can lead to other rings. See _output/DTAC_Ring for reports.

Required folders in the application directory:
- defaults
- lib
- updater
- _output

Default input files:
- defaults\UserInterface_Input.xlsx
- defaults\NEW_Site.csv

Update behavior:
- Scheduled SSH collection interprets ANSI pager erasure using the original
  response case. Huawei's cursor-left sequence must remain CSI D, so the final
  same-node prompt is recognized after Space advances a page. Pagination and
  completion checks remain enabled; this source fix needs a published runtime
  before it changes installed collectors.
- Optional --link-optical-preserve-existing-logs (or TRUE_LINKOPTICAL_PRESERVE_EXISTING_LOGS=1)
  retains complete/duplicate logs and archives conflicting partials without overwrite.
  Only explicit --link-optical-discard-incomplete-logs (or TRUE_LINKOPTICAL_DISCARD_INCOMPLETE_LOGS=1)
  additionally removes positively verified incomplete transcripts before replacement.
  See docs/guides/clls-backup-accounts.md; unknown or unreadable logs are retained.
- Long GitHub release notes are parsed without recursive regex backtracking,
  preventing a Java 8 StackOverflowError before the launcher window opens.
- Auto Update checks the cmdSet in UserInterface_Input.xlsx against the release.
  Close Excel before updating. Existing settings, device lists, _output, and launcher-data stay local.
- On first launch per release, the launcher verifies the approved site reference and
  saves it to defaults\NEW_Site.csv. A failed download leaves the old file in place
  and retries next launch. Replaced files are backed up under _output\System_Log\Input_Backup.
- SID.jar exports Huawei, ZTE, and Nokia loopback/SID rows. Segment_Routing_Prefix.jar remains as a compatibility entry point.

ZTE Enable settings:
- TRUE collection uses the latest authenticated node prompt. User mode (>) sends
  enable before collection; a normal primary login already at # stays unchanged.
- ZTE CLLS backup logins explicitly negotiate enable even when their login prompt
  is #. Only a requested Enable password uses the saved Enable settings; login
  passwords are never substituted. Errors, timeouts and different-node prompts
  stop collection. See docs/guides/zte-enable-negotiation.md.
- Personal Live/TrueLogs logins using the ZTE local who account also explicitly
  negotiate enable at # before collecting operational commands.
- Server-enabled TrueLogs tries each job's saved SAM/CLLS login first. Only an
  explicit node rejection permits Control backup slots, under shared capacity,
  with the personal SAM account and saved settings preserved.
- Open Bot Settings - ZTE Enable in the Windows launcher.
- No Enable passwords are embedded in the application. Add passwords and Save before first use.
- Only saved passwords are used. Clear saved passwords or delete device-enable.enc to leave no passwords for new connections.
- Passwords are stored encrypted in launcher-data/device-enable.enc with device-enable.key; keep both when backing up or moving saved settings.
- Store up to five passwords: one primary and four fallbacks. Passwords are case-sensitive.
- The default attempt limit is two. The collector stops as soon as privileged mode succeeds.
- Leave a saved field blank to keep its value; use Show to view it or the arrows to change priority.
- Changes apply to new node connections. Each Windows installation has its own settings.
- Server settings are managed separately by an Admin in Control Console > Bot Settings - ZTE Enable.

Optional CLLS backup accounts:
- Control Console can save up to five optional backup username/password pairs in
  the existing encrypted CLLS store. Existing primary-only settings remain valid.
- Scheduled TRUE collection tries a backup only after the node explicitly rejects
  the prior login. Blank slots and repeated identical pairs are skipped. A primary
  login that works never tries a backup, and primary-only saves preserve backups.
- Node authentication waits up to 120 seconds for slow AAA responses, preserving
  received rejection details. A confirmed rejection followed by a closed node
  connection can reopen that same target once per backup slot, retaining the
  existing shared lease and daily admission. Timeout alone, gateway failure,
  account lock or IP block stops the sequence. L2 and personal Live/TrueLogs logins
  are separate from these scheduled-Bot backups.
- A backup success requires the expected node's authenticated prompt. Alternative
  usernames other than literal clls write a password-free event to
  _output/System_Log/clls-fallback-events.jsonl for the Control Console note list.
  A failed login does not create a note. A future verified primary CLLS login
  automatically resolves the matching Note in Control Console. Recovery requires
  a fresh same-node login using the actual configured primary account; old logs and
  gateway prompts never clear Notes. See docs/guides/clls-note-recovery.md.

Juniper Link Optical collection:
- Log validation accepts initial empty SSH prompts from the same node before
  paging setup. It still requires the paging command within the first 20 lines
  and a complete session close; other nodes, RE changes and unexpected commands
  remain invalid. A single CLLS q echo immediately before the close message is
  accepted only after the same node's quit/exit/logout command. These checks
  prevent complete captures being archived and retried.
- At login, the collector accepts the configured hostname or its re0/re1 peer
  on the same chassis, then pins the actual RE name for prompts and the log file.
  Different chassis names and RE changes during collection remain failures.
- Junos ---(more)--- and percentage paging prompts are continued automatically.
- An interrupted command fails the current attempt. The existing bounded node
  retry starts again at paging setup and preserves the incomplete log as evidence;
  reconnecting alone never counts as a completed command. Daily limits still apply.

ZTE Link Optical bandwidth:
- Max BW uses the physical interface's reported BW from show interface. The
  transceiver type in show opt brief is only a fallback for logs without BW.
  This avoids exporting a 6G module label as the capacity of a 10G interface,
  and retains negotiated 1G/100M rates on faster-capable modules.

Maintainer release publication:
- A public version update includes a GitHub Release with dist and portable ZIPs,
  checksums, and update/version.json pointing to the verified downloadable dist
  ZIP. Publish and verify assets before committing the updater manifest.
- For every public release, including DTAC-only changes, verify the same version
  and collector JAR SHA-256 on Windows Auto Update, TrueLogs and the scheduled
  Bot shown as Installed in Control Console. See docs/maintainers/releasing.md.
- TrueLogs uses a separate immutable Bot runtime. Updating the scheduled Bot
  alone does not update TrueLogs. Configured builds publish it automatically
  after the complete dist build; release.ps1 -SkipBuild invokes the same target.
- In ignored nbproject/private/private.properties, set true.web.publish.script
  to the companion LLDP_MapViewer/true-log-console/scripts/publish.ps1 and set
  true.web.publish.config to that publisher's private JSON configuration.
  Set true.web.publish.powershell to pwsh.exe when using a PowerShell 7 host.
  Never commit SSH credentials or DPAPI files. Unconfigured developer builds
  do not publish. A configured publication failure fails the build/release.
- The runtime installer validates checksums and worker compatibility before
  switching the pointer. New jobs use the new Bot; running jobs retain their
  pinned runtime. No TrueLogs restart is needed for a Bot-only update.

HW-Interface (desktop, Huawei only):
- On Huawei rows in the TRUE or DTAC device sheet, set the command-set value to HW-Interface.
- Built-in commands: screen-length 0 temporary; display interface brief; display interface; quit.
  Older workbooks work without replacing the cmdSet sheet or existing settings.
- Run BotGetLog [TRUE] or [DTAC] to collect, then click HW-Interface in the Tool Menu.
- Opens a searchable/sortable all-interface table and saves UTF-8 CSV in _output/HW-Interface.
- Columns: Site, IP node, Interface, Description, PHY, Protocol, InUti, OutUti, InErrors, OutErrors.
- Includes down ports, subinterfaces, trunk members and logical interfaces. Latest collection
  date per IP wins; older logs cannot fill missing current data. Incomplete logs show warnings.
- Headless: java -jar HW-Interface.jar --input LOG_FOLDER --output REPORT_FOLDER
- For local packaging, release.ps1 -DesktopOnly or Ant -Dtrue.web.publish.skip=true
  skips the TrueLogs publisher. Complete both server steps for a public release.
