# Diagnosing NPC entities on a live Paper server

Use this procedure on a staging server or after making a backup of the plugin data directory.

## Install the diagnostic build

1. Stop the server cleanly.
2. Back up `plugins/RaskolNPC/` and the currently installed JAR.
3. Replace the old JAR with the JAR built by the current CI run.
4. Start the server and confirm RaskolNPC enables without errors.

Do not delete or recreate the SQLite database for this test.

## Reproduce one resident spawn

1. Stand in a safe, loaded location with enough space for a villager.
2. Run `/raskolnpc create resident DiagnosticResident`.
3. Confirm the command response and immediately check the entity at the player's feet.
4. If the entity disappears, do not repeatedly recreate it. Save the console log from 10 seconds before creation through 20 seconds after disappearance.

## Interpret diagnostic messages

The diagnostic listener logs only entities carrying a RaskolNPC persistent tag.

- `Tagged NPC entity removed ... cause=PLUGIN`: a plugin removed the tagged entity. Record the full line and the plugins enabled on the server.
- `cause=DEATH`: the entity died; inspect nearby damage, combat, and protection plugins.
- `cause=DESPAWN`: the server or another system despawned it.
- `cause=UNLOAD`: normal chunk/entity unload; this is logged at INFO and is not by itself a failure.
- `cause=CHUNK_GEN` or another cause: retain the exact cause and surrounding log lines for investigation.
- `NPC spawn verification failed ... world entity disappeared`: the entity did not remain valid through the spawn/persistence sequence. Compare its UUID with any removal diagnostic.

A missing removal line does not prove that no plugin interfered: an entity can be removed during the initial spawn call before RaskolNPC attaches its persistent tag. In that case the spawn-verification warning and its UUID are still useful.

## What to send with a failure report

- Full RaskolNPC log lines around the reproduction, not only a screenshot of the chat message.
- Server software and exact Paper build.
- Java version.
- Enabled plugin list and versions, especially entity-management, mob-control, protection, and anti-lag plugins.
- Whether the resident appeared for even a moment.
- The NPC ID and entity UUID from `/raskolnpc info` or the command output, if available.

Do not send the SQLite database or other player data unless specifically requested.
