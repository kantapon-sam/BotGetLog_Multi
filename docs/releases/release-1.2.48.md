# BotGetLog Multi 1.2.48

DTAC LLDP Auto moves past a pending device when its SSH port is unreachable. The operator no longer needs to select Continue Anyway for this case. A failed startup check counts as the first network attempt for that device. The existing queue allows up to three more rounds.

Startup uses up to six pending nodes and stops checking once one confirms the account. If none respond, the remaining tasks and retries check the login one at a time until confirmed. A rejected login prompts for correction at startup or stops further checks if it occurs during recovery. Standard DTAC mode keeps its existing login flow.

Keep the same output folder to reuse today's validated logs. See `Ring_Members.csv` for devices still marked `NETWORK_FAILED`.

[คู่มือ DTAC LLDP Auto](../guides/dtac-lldp-auto.md)
