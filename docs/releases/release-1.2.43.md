# BotGetLog Multi 1.2.43

The Windows launcher now has **Bot Settings - TRUE CLLS Backups** for up to five local node accounts. Each numbered slot accepts a username and password. Select **Save** to apply your edits or **Remove** and then **Save** to clear a slot. Auto Update keeps the encrypted account store.

The collector tries the primary CLLS login first. An explicit node authentication rejection can trigger the configured backups in numerical order. Account locks, IP blocks and timeouts stop the fallback. See the [CLLS backup account guide](../guides/clls-backup-accounts.md).

Start the Windows Bot from the launcher as usual. If the workbook leaves the SAM gateway login blank and the local account is missing or rejected, Run opens the gateway settings and resumes validation after saving. If both values come from the workbook, Run identifies the workbook setting that needs correction.
