# BotGetLog Multi 1.2.47

**DTAC LLDP Auto** checks today's logs before connecting. It matches device names and IPs, validates the device prompt and command sequence, and reuses complete logs from `_output/Total_Log` or prior Auto runs. Leave login blank to check local files first. A complete set needs no SSH login.

With an empty folder, collection starts from the selected LLDP rows. With partial results, only missing or incomplete devices need collection. Each round merges the validated links before following new AG, CO and AC neighbors. Shared nodes can lead to other rings.

The last step generates the full Link Optical reports once. See `Ring_Members.csv` for reused and new logs. Keep shared logs for future exports. Re-export checks file hashes and also supports 1.2.46 reports.

[คู่มือ DTAC LLDP Auto](../guides/dtac-lldp-auto.md)
