# BotGetLog Multi 1.2.46

Open **BotGetLog [DTAC]** and select **LLDP Auto** to follow AG, CO and AC neighbors from the selected LLDP-Link_OPTIC rows. The original selection mode remains the default.

The collector checks all rows in `deviceList_DTAC` first. Fill in missing IP addresses in `DTAC_Database.csv` beside the JAR. Opening DTAC creates a two-column header if this file is absent. Existing databases are retained.

Discovery visits each name and IP once per run, with bounded retries on collection errors. Shared nodes can lead to other rings. See `_output/DTAC_Ring` for per-run logs, address sources, unresolved neighbors and Link Optical reports.

[คู่มือ DTAC LLDP Auto](../guides/dtac-lldp-auto.md)
