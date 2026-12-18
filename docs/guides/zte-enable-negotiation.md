# ZTE privilege negotiation

Version 1.2.32 accepts a balanced parenthesized site alias in a ZTE hostname,
for example `CPE-LBR0053_(LBR8566)#` or `CPE-LBR0053_(LBR8566)>`.
Earlier privilege checks rejected those names after successful authentication
and recorded `ZTE enable failed` before collecting commands. The alias remains
part of the same-node identity check; a different alias, malformed parentheses,
`(config)` and `(config-...)` prompts still fail. Primary and backup logins use
the same check, including password-free enable and saved-password negotiation.
This does not change saved credentials, retry allowances or retained logs.

Regression coverage replays all ten reported hostname shapes through the actual
login and enable readers, with both account roles and both prompt modes. It also
checks ANSI decoration, filename normalization, wrong aliases and config modes.
Run this regression with Java 8 and the built Bot JAR plus its `lib/*` classpath:
`com.java.botgetlog.truecorp.ZtePrivilegeRegression`.

TRUE collection checks privilege after node authentication and before paging or
collection commands. A fresh user prompt (`NODE>`) sends `enable`; a normal
primary login at `NODE#` proceeds directly to paging. SSH login and reconnect
responses replace any older prompt state, so a previous privileged session cannot
hide a new user-mode session.

### Primary login at a hash prompt

The standard TRUE `ZTE-LLDP-Link_OPTIC` collector checks the current login
and full workbook hostname at `#`, then runs the ordinary command list. It
ignores the former `launcher-data/zte-explicit-enable.tsv` list. Leave that
file in place for rollback to older builds. A login test confirms authentication
only. Check a completed collection to verify command access.

[ZteShowRecovery](../../src/com/java/botgetlog/truecorp/ZteShowRecovery.java)
observes replies from the current session. Two outcomes permit one Enable
recovery with the existing saved settings.

- `DENIED` means a show command returned a standalone permission rejection.
- `INVALID_SET` means the first three shows (`show processor`,
  `show lldp neighbor brief` and `show version`) all returned invalid input.
  This is a recovery heuristic for the known command set. It cannot establish
  why the device rejected the commands.

The collector uses the existing session and daily admission. It archives
the rejected capture in `Deleted_Log` with `before_zte_enable` in its name,
requires the same operational hostname at `#` after Enable, then restarts
at `terminal length 0`. Only the new transcript can pass final validation.
A repeated rejection, identity change, archive failure or failed Enable
stops the collection. The collector does not trigger this recovery on a
paging error, a single invalid command, a timeout, an interrupted session
or a custom command list. It does not send extra probes to healthy nodes.

The [offline privilege regression](../../test/com/java/botgetlog/truecorp/ZtePrivilegeRegression.java)
replays SSH and Telnet, including legacy list entries and clean collection
after recovery. Keep the existing login rules below for other prompt modes.

### User mode and backup accounts

When a TRUE Link Optical login ends in `>` and the hostname differs from the
workbook, the collector checks the fresh authenticated banner. The loopback
must equal the requested IP and the site must match the hostname or its site
suffix. A missing, conflicting or repeated field stops negotiation. The new
hostname is provisional until the exact same name returns at `#`. Collection
and reconnect then use this name. The normal inventory update writes the
corrected name back to the row after the collection batch. A failed privilege
check leaves the name unchanged.

An optional CLLS backup login to ZTE explicitly sends `enable` even when the login
prompt is `NODE#`. Some alternative accounts show that prompt before completing
Enable authentication. Reconnecting with the selected backup repeats negotiation
for the new session. This does not try another CLLS account on command errors or
obtain an additional connection outside the usual collection admission limits.

- If the device requests `Password:`, use only the saved encrypted ZTE Enable
  passwords, in their configured order and attempt limit.
- If `enable` returns the same node's plain privileged prompt without an error,
  continue without sending a password. No saved password is required in this case.
- An error, timeout, lock, wrong node or configuration-mode prompt stops collection.
  Error text followed by `NODE#` is not a successful privilege transition.
- A password request with no saved Enable password stops collection. The node
  login password is never guessed or substituted as an Enable password.

Enable secrets remain in `launcher-data/device-enable.enc` and its existing key.
Installing this release does not change those settings. Console diagnostics record
slot outcomes without passwords. The alternative-user Note continues to describe
successful node authentication; completed-log validation separately rejects failed
collection commands.

Offline Java 8 regressions cover primary and backup streams, explicit backup `#`,
password and password-free transitions, stale prompt recovery, error plus `#`,
wrong passwords, timeouts and same-node checks. These tests do not establish that
any particular production device has completed collection; verify its live log
with the installed collector validator before export.
