# Optional CLLS backup accounts — 1.2.38

## Windows launcher

In 1.2.43 and later, open **Bot Settings - TRUE CLLS Backups**. Enter the node username and password in any of the five numbered slots, then select **Save**. Earlier slots have priority. To keep a saved account, leave its password blank. Enter both values when changing the username. To clear a slot, select **Remove** on that row and then **Save**.

The Windows collector reads these pairs from the local `launcher-data/true-clls-credentials.properties` file. Auto Update preserves it. The primary CLLS login is configured as before. On Windows, choose **Bot Settings - SAM-BB** to save the gateway username and password. Run uses this pair even when the TRUE workbook contains another login. Clearing the local SAM-BB account restores the workbook login.

## TrueLogs and scheduled collection

Version 1.2.38 supports server-enabled TrueLogs fallback to the Control Console's
saved backup slots. The job always tries its own saved SAM and CLLS login first.
An explicit node rejection may then try Control backups in slot order, skipping
duplicate pairs. The personal SAM account remains unchanged. A gateway failure,
timeout, account lock or IP block does not authorize another account.
Control's primary CLLS and SAM accounts are never used by this fallback; only
the explicitly saved Backup 1–5 pairs are eligible.

The trusted TrueLogs worker supplies the Control store and shared-budget paths;
job input cannot select them. Each backup opens the same requested node and must
verify its prompt. ZTE backups negotiate enable even at `#`. Separate-account
jobs additionally acquire a shared Bot connection permit before using a Control
backup; shared jobs retain their existing permit. All permits close with the
connection. Backup passwords are redacted before transcripts leave the core.
Personal settings and the Control credential store remain unchanged.

Version 1.2.37 waits up to 120 seconds per node authentication response, with an
absolute deadline and interruption handling. Ordinary gateway and command read
timeouts remain unchanged. Partial replies survive timeouts. Explicit rejection
text is retained even if no new prompt follows; a short bounded drain captures
following lock details or a node disconnect instead of losing them on timeout.

After a node accepts the password, Huawei may ask
`The password needs to be changed. Change now? [Y/N]:`. The collector answers
`N` once and waits for the device prompt within the same login deadline. A
device that sends its prompt immediately proceeds directly to verification.

When an explicitly rejected login closes Telnet or returns to SAM, each backup
slot may reopen the same configured target once. The collector closes its old
gateway session before reconnecting, retains its shared connection lease and
daily admission, and waits for a fresh node username prompt. A verified matching
node prompt is still required for success. Disconnect without rejection, timeout,
connection reset/refusal, gateway failure, account/IP locks and expired accounts
do not authorize fallback. Duplicate pairs and the five-slot limit still apply.

Personal Live/TrueLogs logins use the same bounded authentication reader and
retain their prompt for enable/collection. They do not blindly resubmit rejected
credentials. Unconfigured clients keep personal-only behavior; the server-enabled
TrueLogs exception introduced in 1.2.38 follows the policy above.
For the ZTE local `who` account, Live/TrueLogs explicitly negotiate `enable` even
when login displays `#`; this account can otherwise reject all operational
commands with Error 140303. Other personal accounts retain their normal privilege
handling. Only the configured Enable password is sent when requested.

Version 1.2.29 adds opt-in collection with existing log preservation. Pass
`--link-optical-preserve-existing-logs` or inherit
`TRUE_LINKOPTICAL_PRESERVE_EXISTING_LOGS=1` through every child collector.
Validated complete logs retain the ordinary checkpoint skip; duplicate logs
stay in place. Global repair monitors, selected bulk cleanup and final global
deduplication are disabled. A conflicting partial is moved to a unique UUID
archive in `_output/Deleted_Log` without replacing an earlier archive. Despite
that directory's legacy name, these files are retained. Failed archival stops
that node before writing into the earlier transcript.

Only when explicitly requested, also pass
`--link-optical-discard-incomplete-logs` or set
`TRUE_LINKOPTICAL_DISCARD_INCOMPLETE_LOGS=1`. This requires preservation mode and
removes only a positively identified incomplete transcript before replacement:
known command bounds, a matching node/vendor head, a stable readable regular
UTF-8 file, the first command present, and a missing closing command or explicit
`[BOT-COLLECTION-INCOMPLETE]` marker. Complete files, duplicates, unknown command
sets, invalid headers, decoding/read errors and ambiguous partials are retained;
uncertain conflicting files use the unique archive instead. The default remains
archival without removal. These collector flags do not authorize shell-level
cleanup, a daily-budget reset, or deletion of exported CSV files; configure the
maintained companion scheduler/publisher preservation flags separately.

Version 1.2.28 corrects SSH sessions whose accumulated login transcript retains
the initial SAM IP-selection menu. That historical menu must not prevent a
backup after an explicit node authentication rejection, or reject a successful
primary login. Only a current terminal SAM menu prompt means the node session
has returned to the gateway. Actual transport failures and account/IP locks
still stop fallback. Regression coverage includes the combined SAM banner and
ZTE rejection through a verified backup prompt, plus current-menu, ANSI,
timeout, closed-connection and lock cases. Existing logs and daily counts are
retained; updating does not restore attempts consumed by a previous run.

Scheduled TRUE collection supports the existing primary CLLS login and up to
five optional backup username/password pairs. An Admin manages the server pairs
in the companion Control Console's SAM & CLLS settings. Leaving all backup slots
empty preserves primary-only behavior. Windows installations keep their own
local credential store; an old primary-only CLI or dialog save retains backups.

The encrypted store keeps `clls.username` and `clls.password` for the primary
account and adds `clls.backup.1.username` / `clls.backup.1.password` through slot
5. Passwords use the existing encrypted v1 format. Empty, incomplete or
undecryptable backup entries are not attempted. An identical username/password
pair is tried at most once in the login sequence.

For an operator-controlled idle installation, `TrueCllsCredentialCli
--backup-slot=1 --stdin` accepts the username and password as two UTF-8 input
lines, saves only that slot and verifies the encrypted readback. Use a slot from
1 through 5. Do not put either secret in command arguments or shell history.
The CLI preserves the primary and other backup slots, and refuses to overwrite
an existing unreadable or malformed store. The Control Console supports removing
unneeded slots; the CLI does not clear credentials implicitly.

Fallback starts only after an explicit node authentication rejection. It reuses
an open login exchange or performs the bounded reconnection described above,
waiting for a fresh username prompt before submitting the next pair. It stops
on a verified matching node prompt or a nonretryable failure and never bypasses
shared connection or daily admission budgets.
Personal Live/TrueLogs credentials and L2 accounts remain separate.

A verified successful backup login whose username is not literal `clls`
(case-insensitive) appends one UTF-8 JSON object per line to
`_output/System_Log/clls-fallback-events.jsonl`. Fields are `version` (1), `ip`,
`node`, `slot` (1–5), `username`, and `timestamp` (ISO-8601 with Bangkok offset).
No password is included. The same object appears after
`[CLLS-FALLBACK-SUCCESS]` in console/work logs. These events support the companion
Control Console's persistent notes. Failed authentication does not create notes.
Version 1.2.31 emits a verified
`clls-success` recovery event for the same node so the matching Control Console
can resolve its Note automatically. See [automatic recovery](clls-note-recovery.md).

Upgrade the matching Control Console and Bot together while collection is idle.
Preserve the workbook, credential store, daily budget state and all collected
logs. This change requires no log cleanup or collection-counter reset.

Validation uses fake authentication streams and isolated encrypted stores. It
covers sparse/empty slots, duplicate pairs, explicit rejection, Huawei Error:
responses, lock/block/timeout stops, exact prompt identity, primary-only saves,
safe success events and concurrent append integrity. Existing Juniper login,
scheduled SSH reader and network retry regressions also pass.
