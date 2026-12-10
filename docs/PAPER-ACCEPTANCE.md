# Paper acceptance and load-test plan

This checklist is for a live integration server. Unit tests and CI do not replace these checks.

## Supported test baseline

- Paper API: 26.2 (the version declared by `build.gradle.kts` and `plugin.yml`).
- Java: 25.
- Towny: 0.103.2.0.
- SiegeWar: 3.7.0.
- WorldGuard: 7.0.19.
- Configured hard NPC ceiling: 150.
- Guard ceiling: 30 per Nation.
- Resident ceiling: 15 per Town.

Run this plan on a disposable staging server with backups. Do not run payment scenarios against a live town bank.

## 1. Startup, persistence and shutdown

- Start with Towny, SiegeWar and WorldGuard enabled; confirm RaskolNPC reports successful data/entity recovery.
- Restart with a mix of guards and residents; verify each NPC UUID is restored once and no duplicate entity is created; confirm its four-digit public ID is unchanged.
- Stop/restart while NPC chunks are unloaded; confirm recovery does not force-load those chunks.
- Disable RaskolNPC cleanly; confirm shared scheduler tasks are cancelled and SQLite closes without outstanding writes.

### Resident spawn disappearance diagnostics

- Create one resident and verify the vanilla villager appears at the player's location.
- Confirm the command reports success only after the entity binding is persisted and the entity is still valid.
- If a tagged NPC is later removed, inspect the `Tagged NPC entity removed` console entry. It includes NPC ID, entity UUID, cause, type, world and block coordinates.
- Treat `UNLOAD` as normal chunk lifecycle information. Treat `PLUGIN`, `DESPAWN`, `DEATH` and other causes as investigation leads; the cause identifies the removal category, not the name of the responsible plugin.
- If the entity disappears without a matching removal entry, preserve the complete server log and compare the UUID against the NPC record before changing plugin settings.

## 2. Resident runtime roster

- Start with zero residents and create one resident after startup. Stand at two safe, loaded locations and run `/raskolnpc resident setpoint <ID> HOME` and `/raskolnpc resident setpoint <ID> WORK` (the ID is the four-digit public NPC ID).
- For a movement-only check that does not invoke work production, add one all-day `ERRAND → WORK` schedule entry for each day (MONDAY through SUNDAY) with `/raskolnpc resident schedule add <ID> <DAY> 00:00 24:00 ERRAND WORK`; confirm with `/raskolnpc resident schedule list <ID>`.
- Schedule weekday and time are based on the resident's own Minecraft world age/time, not real-world weekdays or wall-clock time. Keep both destination chunks loaded during the observation and verify it moves without a plugin restart.
- Create additional residents, then delete one; verify the behavior roster follows the registry and deleted residents are no longer processed.
- Change a schedule/destination while residents are active; verify the next loaded behavior snapshot is used.
- Put a destination in an unloaded chunk; verify no chunk is force-loaded and the resident waits until it is loaded.
- Place a wall or one-block obstacle in a route; verify Paper pathfinding routes around it rather than selecting a straight-line or wall-hugging route.\n- Place a closed door and a closed fence gate on the route; verify the resident opens and passes through them. Ordinary fences must be routed around, not treated as openable.\n- Observe the resident model while moving in all four directions; verify it faces its actual travel direction and does not walk sideways.\n- Verify no route step enters a solid block or hazardous block, and no unloaded chunk is force-loaded.


## 2A. Public NPC IDs and migration

- On a database containing existing NPCs, upgrade to schema version 26; verify every existing NPC receives a unique four-digit public ID without changing its internal UUID or entity binding.
- Create several residents and guards; verify their player-facing IDs are four digits and unique.
- Restart the server; verify public IDs remain unchanged.
- Use the four-digit ID with resident schedule, destination, quest, guard info, guard order, and delete commands.
- Verify legacy UUID command arguments remain accepted for existing NPCs.
- Delete one NPC and create another; verify the new ID is unique among active NPCs and does not alter payment-journal UUID references.

## 3. Resident professions and Towny authorization

- Interact with a resident whose mood, hunger, energy and rest meet the configured thresholds and whose traits permit retraining; verify that a profession proposal is shown.
- Repeat with a resident below each threshold and with a resident lacking a motivating trait; verify that no proposal is shown.
- As the mayor and then an assistant of the resident's Towny town, use the proposal action while standing inside that town; verify the profession changes.
- Repeat as an ordinary town resident, a manager of a different town, and a player outside any town; verify each unauthorized change is rejected without modifying the profile.
- Verify a RaskolNPC administrator can change a resident profession without standing in the town.
- Verify the request cooldown blocks a second proposal before seven in-game days, survives a plugin/server restart, and becomes available after the seventh day.
- Switch a resident between two professions; verify each profession's previously earned skill experience is retained.
- Confirm that the current launch behavior is a direct authority-checked profession action, not a queued mayor approval inbox.

## 4. Guard behavior and diplomacy

- Verify HOLD_POSITION, PATROL, DEFEND/RALLY, ESCORT and RETURN_TO_POST.
- Verify a neutral, allied, unresolved or unregistered entity is never treated as hostile.
- Verify a confirmed hostile registered NPC can be pursued and attacked only within the hiring Nation's territory.
- Verify a Towny-resolved hostile player is eligible; remove that player from the Towny roster and verify pursuit stops and the persisted order resumes.
- Make the nearest hostile target ineligible by territory; verify the guard selects another eligible target rather than becoming blocked by the ineligible one.
- Simulate Towny, diplomacy and territory lookup errors; verify movement/attack fails closed.

## 5. SiegeWar end-to-end

Use two disposable Nations and a controlled siege:

1. Confirm the Nations are neutral before the siege; guards must not attack one another.
2. Start a SiegeWar siege and verify the adapter resolves the attacker and defender Nation UUIDs.
3. Verify hostility is recognized in both directions only while SiegeWar reports an active, valid siege.
4. Verify a guard pursues/attacks only a verified hostile target that also passes hiring-territory and WorldGuard checks.
5. End or cancel the siege; verify the relation is no longer hostile and guards resume their persisted orders.
6. Repeat with incomplete/invalid siege data and with SiegeWar disabled; unknown data must never create hostility.

Record the SiegeWar version, server build, plugin load order, relevant logs and each observed result. A mocked adapter test is not evidence of this live integration test.

## 6. WorldGuard end-to-end

- With WorldGuard enabled, test a region allowing mob damage and one denying it.
- Confirm both attacker and target locations must return ALLOWED.
- Confirm missing adapter, null/unknown query results and thrown exceptions deny the attack.
- Repeat with WorldGuard absent; record the configured optional-integration behavior.

## 7. Load test at 150 NPCs

Create a disposable test layout with:
- 30 guards distributed across the test Nations (respecting the 30-per-Nation cap);
- 120 residents distributed across at least 8 Towns (respecting the 15-per-Town cap);
- 150 total registered NPCs, with representative loaded and unloaded chunks.

Run a baseline with no NPCs, then 150 NPCs for at least 30 minutes. Include normal movement, guard patrol, combat detection, resident schedules and at least one in-game day boundary.

Observe and record:
- median and p95 MSPT / tick duration before and during the test;
- CPU and heap usage before and during the test;
- active entity count and registered NPC count;
- chunk-load events and whether any NPC task causes a forced load;
- scheduler task count (must remain shared/bounded, not one repeating task per NPC);
- exceptions, warnings, SQLite latency and missed/late behavior updates.

The configured defaults currently process up to 6 guard orders and 4 combat checks per 10 ticks, and up to 8 residents per 10 ticks. Confirm actual task cadence and batch limits in the running build. Do not increase batch sizes merely to make the test finish faster; first inspect MSPT and the effect on server responsiveness.

## Result record

For each run, save:
- commit SHA and plugin JAR SHA-256;
- Paper build, Java version and integration plugin versions;
- exact NPC counts and distribution;
- test duration and workload;
- baseline and loaded median/p95 MSPT, CPU and heap;
- logs, exceptions and chunk-load observations;
- PASS / FAIL / NOT RUN for every section above.

A section is PASS only when it was executed on the live staging server and its expected behavior was observed. CI success alone is not a live-server pass.
