# NPCPro

Standalone player-NPC plugin extracted from the NPC subsystem in the user's ASC source archive.

- Target: Spigot 1.8.8 (`v1_8_R3`), Java 8
- Main class: `net.npcpro.NPCPro`
- Data: `plugins/NPCPro/npcs.yml` and `npcs.yml.bak`
- Optional dependency: PlaceholderAPI

## Commands

- `/npc create <name>` — create at the player's location and select it.
- `/npc sel` — select the NPC being looked at.
- `/npc skin <minecraft-name|placeholder|reset>` — apply/reset a Mojang skin.
- `/npc skin <file.png>` — upload `plugins/NPCPro/skins/file.png` to MineSkin as a **public** skin and apply its signed texture. PNGs must be 64x64 or 64x32 and no larger than 1 MB.

### Local PNG skins

Place PNG skin files in `plugins/NPCPro/skins/`. PNG uploads are generated with public visibility (not private), so the generated skin may be visible to other MineSkin users. PNG upload requires a MineSkin API key configured in `plugins/NPCPro/config.yml` under `mineskin.api-key`. Get a key from [MineSkin account settings](https://account.mineskin.org/keys). Keep the key private. The NPC stores the filename reference and regenerates its signed texture after a restart.
- `/npc rename <name>` — rename the selected NPC.
- `/npc equip` — edit hand and armor equipment.
- `/npc tphere` — move the selected NPC to the player's location and rotation.
- `/npc cmd [list|add|remove|clear]` — manage right-click commands.
- `/npc list` — list NPCs.
- `/npc remove` — remove the selected NPC.

NPC click commands support `<p>`, player execution with `-p`, and BungeeCord `/server <name>` forwarding. The NPC manager retains the ASC implementation's click cooldown, async skin lookup, tracker refresh, chunk-aware spawning, and resilient YAML backup behavior.

## Build

Run `build.bat` or `mvn clean package`. Output: `target/NPCPro.jar`.