# Tool reference

Every tool the AI can use, by provider. In game, the hub's AI section (Tools) lists them with their full
descriptions; `/ai tools` prints them to chat, and `/foreman tools [filter]` on the server lists the server's.

## Client tools

Available on any server, to chats and to [outside agents](outside-agents.md).

### Seeing and acting

| Tool | Does |
|---|---|
| `client_context` | Where the player is and looks, the block or entity at the crosshair, their selection, dimension, the last chat lines |
| `client_screenshot` | What the player sees, as an image, optionally without the HUD (needs Vision) |
| `client_run_command` | Runs a command as the player and returns what the server printed (needs Commands) |
| `client_connect` | Joins a server (by default the last one joined) and waits until the player is in game, or leaves it (needs Commands) |
| `client_teleport` | Teleports the player: vanilla's `/minecraft:tp` as them (a plugin's `/tp` takes other arguments), else `/tp` where the server keeps namespaced commands from players; says when neither moved them |
| `client_look` | Turns the camera to a point, or a yaw and pitch |
| `client_input` | Holds key bindings across ticks, in steps, as the player holding keys: walking, sprinting, sneaking, a double jump, a dash, holding use or attack (needs Commands) |
| `client_wander` | Walks the player around like a bot, to random waypoints within a radius of where it starts, on safe ground, for a time; JSON: distance, waypoints reached, times stuck, jumps, final position (needs Commands). See [bots that move](testing.md#bots-that-move) |
| `client_path` | Walks the player through given points in order (or round in a loop), skipping one it can't get closer to; JSON: each point reached or skipped and how long it took (needs Commands) |
| `client_track` | Aims at an entity where this client draws it, every tick, holding keys or tapping one every so often: a perfect aimer for aim and hit-registration tests, leading a moving target for a projectile's speed if asked; JSON: ticks, ticks seen, taps, mean distance (needs Commands) |
| `client_lag` | Simulates a slow connection: adds a round trip to the link to the server, half each way, every packet both ways (the server measures it as the player's ping), with optional jitter; stays until set to 0 or the client disconnects. Needs a server with Foreman giving the player `foreman.test` (needs Commands) |
| `client_trace` | The client's own view, tick by tick: the player's position, velocity, ground and collision flags and pose, and nearby entities' boxes, optionally while holding keys; a summary line first (ticks on the ground and in the air, height range, each entity's feet range) (needs Commands) |
| `client_record`, `client_replay` | Record what the player does (keys, look, hotbar slot, commands, path), saved with a test that replays it from where it started and says where its path left the recorded one (needs Commands). Players record with `/foreman-record <name>` and `/foreman-record stop`, or a key |
| `client_stats` | A snapshot of the client: FPS, memory, graphics device, distances, rendered sections and entities, particles, ping, post effects, packs |
| `client_usage` | What the client process uses: heap and other JVM memory, resident memory, CPU time and CPU % over a few seconds, threads, the JVM's flags, frames drawn, [lean mode](lean-clients.md); `json` for scripts |
| `client_sounds` | The sounds the client plays over a few seconds: which, where, how far, volume and pitch |
| `client_pixels` | Exact colours of a rectangle of the world as rendered (post effects included, the HUD hidden), or a region's numbers (`stats`: mean colour, luminance spread, a grid of cell means) |
| `client_perf` | The client's frame times over a few seconds (average FPS, 1% and 0.1% lows, worst frame), optionally after a command: what a change costs |
| `client_frames` | Screenshots one after another as one labelled contact sheet, optionally after a command and turning the camera between frames (needs Vision) |
| `client_chat_log` | The last chat and system messages |
| `client_log` | The client's recent log lines, filtered by level and text |

### Tests

`client_test` runs a test in one call: steps calling client tools, the server's Foreman tools, commands, waits and
saved tests, each checked against what it returned, optionally under network conditions with the packets checked. It
answers a line a step, and the lines around a failure. A test is saved by `name` and runs again by its name. See
[Testing in game](testing.md).

| Tool | Does |
|---|---|
| `client_test` | Runs a test, saves it, lists, shows or deletes saved ones; `action: guide` gives the AI the testing skill (needs Commands) |
| `client_lock` | Who drives the client: one session at a time (see [Outside agents](outside-agents.md#one-agent-at-a-time)) |

### Screens

| Tool | Does |
|---|---|
| `client_screen` | The open screen: its class and title, the GUI size, each widget with its text and bounds |
| `client_click`, `client_hover`, `client_scroll` | Use the open screen like the mouse |
| `client_drag` | Hold a mouse button and move: across a screen (scrollbars, sliders), or turning the camera in the world (gizmos, mining) |
| `client_type`, `client_key` | Type into the focused field; press a key binding, or hold it (`hold_ms`); a physical key (`key.keyboard.i`, `key.keyboard.0`, `key.keyboard.delete`, with `shift` / `ctrl` / `alt`) goes through the game's keyboard handler like a real keyboard, with the character it types: mods' raw keys (the [editor](../client/editor.md)'s tool keys) and the open screen get it as from a player |
| `client_dialog_preview` | Opens a dialog on the client alone from its JSON, as the server would send it |
| `inventory_snapshot`, `inventory_actions` | Read the open container, and click it like a player (bursts in one tick, optionally under a network profile or inbound packet drop, which need `foreman.test`) — [dupe testing](../server/dupe-testing.md) |

### Entities, items, resources

| Tool | Does |
|---|---|
| `client_entities` | The entities around the player or along the look, with their synced data |
| `client_item` | An item the player has, with its components, as the client sees it |
| `client_resource_packs` | The loaded resource packs, bottom to top; `reload` reloads them and returns how long each step took, and what was logged |
| `client_post_effects` | The post effects (full-screen shaders) in use |

### Packets

| Tool | Does |
|---|---|
| `packets_record` | Starts or stops a recording |
| `packets_summary` | Totals each way, the busiest second, the types, entities and chunks that get the most |
| `packets_suspects` | The traffic grouped by what likely sends it, with clues to search for |
| `packets_list` | Kept packets one by one, filtered |
| `packets_timeline` | Packets and bytes per time bucket, with the peaks |
| `packets_stats` | The recording's numbers as compact JSON for reports: packets and bytes each way and per type, rates per second over time, silences from the server, keep-alives and the ping the server measured |
| `packets_export` | Writes the recording to a file |

### Replays (Flashback)

Cinematic shots of a recorded session, through the [Flashback](https://modrinth.com/mod/flashback) replay mod. Flashback
has no API, so these tools are made for one release of it: **Flashback 0.50.0 on Minecraft 26.3** (the 26.2 build has
none). With another release they refuse and say which one they need; without Flashback only `flashback_status` is
listed, to say so. Times are seconds (`t`, `at`, `start`, `end`) or replay ticks (`tick`, `start_tick`, `end_tick`,
20 a second).

| Tool | Does |
|---|---|
| `flashback_status` | Whether Flashback is there in the release the tools drive, whether it records, the open replay (time, length, paused, its keyframe tracks, the export range, the world clocks the client has: the day's and those datapack timelines read), the export running (frame of frames) or how the last one ended (its file and size), where replays are saved |
| `flashback_record` | `start` records what the client receives, `stop` saves it as a replay (`name`, else the date) and returns its file and length, `cancel` throws it away (needs Commands) |
| `flashback_replays` | The saved replays, newest first: name, file, length, date, size, world |
| `flashback_open`, `flashback_close` | Open a replay in Flashback's editor and wait until it is loaded (the player leaves their world or server), leave it for the title screen (needs Commands) |
| `flashback_seek` | Moves the replay to a time, waits until it is there and applies the camera keyframes; plays, pauses, or sets the playback speed (needs Commands) |
| `flashback_camera` | Replaces the camera tracks with keyframes, one undo step in Flashback: fixed keys (the eye's `x`, `y`, `z`, then `yaw` and `pitch` or `look_at` a point) or keys following an entity (`follow` a UUID or a player's name, `view_offset` [right, up, behind] from where it faces, `part` head, body or root); `easing` per key (smooth, linear, ease_in, ease_out, ease_in_out, hold, hermite); `fov` keys an FOV track (needs Commands) |
| `flashback_visibility` | What the replay shows in its editor and exports: HUD parts, name tags, entities, players, particles, sky, spectators, glowing outlines (`glow: false`: none, but on entities Flashback's entity menu forces to glow), and entities, their name tags or entity types hidden; without arguments, the current settings (needs Commands) |
| `flashback_effects` | The post effects (full-screen shaders) the replay draws, as the recording client had them at each time: what is recorded now, set by hand, drawn. `set` replaces them for the whole replay (`[]` for none), `add` draws more on top of the recorded ones, `remove` takes ids out of those, `clear` goes back to the recorded ones alone; saved for the replay. Ids not declared by the loaded resource packs are named (needs Commands) |
| `flashback_export` | Renders a range to a video frame by frame (`width`, `height`, `fps`, `container`, `codec`, `encoder`, `bitrate`, `audio`, `hud`, `ssaa`); `speed` below 1 is slow motion rendered frame by frame. Returns at once: the export holds the game until it ends, `flashback_status` shows its progress, then the file. Relative `output` paths go to `<game dir>/flashback/exports` (needs Commands) |

Post effects in replays: Flashback records the server's post effects (26.3's `/posteffect`, a plugin's full-screen
looks) but doesn't play them back. Foreman does, at their time, in the editor and in exports (Flashback's own export
window too), and writes the ones the client has into every snapshot of a recording, so a replay shows them from its
first tick and after a seek. A replay recorded without Foreman (or before this) only has the changes made while it
recorded: `flashback_effects` `set` gives its start what it lacks. A post effect is drawn only when a loaded resource
pack declares it: a server's pack, sent as the player joined, may not be there in the replay, so load the same pack
as one of the client's own. World clocks and their timelines (26.x environment attributes) replay as recorded:
`flashback_status` lists the clocks.

A shot, start to end: `flashback_record` `start`, play (or drive the player), `stop`; `flashback_open` the replay;
`flashback_camera` with a few keys; `flashback_seek` to a key and `client_screenshot` with `hide_hud` (F1 hides the
editor) to check the framing; `flashback_visibility` for what shouldn't show (`glow: false` for outlines the recording
player saw); `flashback_export`, then `flashback_status` until it says the file is done.

### HUD

`ui_capture`, `ui_watch`, `ui_measure`, `ui_glyphs`, `ui_check_widths`: see [HUD inspector](../client/hud-inspector.md).

### Files (chats only)

`client_list_files`, `client_read_file`, `client_write_file`, `client_search_files`: the chat's workspace folders.
Claude Code and opencode also have their own file tools on the same folders; OpenRouter chats rely on these.

## Server tools

Available where the Foreman plugin runs.

### Dev server

`server_command`, `server_log`, `server_log_mark`, `server_plugins`, `server_status`, `server_profile`,
`server_listeners`, `server_packets` (what the server sends and receives, every player at once),
`server_reload_plugin` (with PlugMan or PlugManX). See [Dev-server tools](../server/dev-tools.md).

### Skills

`read_skill` (one skill, or the list), `save_skill` (a skill for the server, from a chat). See
[Skills](../server/skills.md).

### Testing

`item_ledger` (count an item everywhere, with the change since last time), `inventory_watch` (the inventory events a
test fires and who handles them), `test_restore` (save/restore inventories): see [Dupe testing](../server/dupe-testing.md).
`test_player` saves and restores players as a test found them (position, game mode, health, hunger, effects,
experience, inventory; optionally unhurt meanwhile), `server_trace` records the server's view of a player tick by tick,
with the values plugins add ([your values in server traces](../developers/foreman-tools.md#your-values-in-server-traces)),
to compare with `client_trace`. Need `foreman.test`. `test_players` registers [test players](testing.md#test-players)
(through the whitelist, plain players until elevated) and elevates or demotes them; it needs `foreman.admin`.

### Panels

What the server's plugins show and let builders change about their things, and the relations between them
([panels and relations](../developers/panels.md); the `panels` feature):

| Tool | Does |
|---|---|
| `panel_get` | The panel of a target, or of what the calling player aims at (`aimed: true`): its values, fields (type, range, choices) and buttons |
| `panel_edit` | Sets a field of a panel, checked against it; the plugin applies or refuses it |
| `panel_action` | Presses a button of a panel (a list item's by its `item` arg; a conditions row's add with `condition`) |
| `panel_facts` | What a panel's conditions row can read: its subjects, a subject's facts (type, values, now), whether a condition holds now |
| `list_relations` | What links the plugins' things near a point or the player: ids, providers, both ends |
| `link_targets` | Links two things through the plugin serving the first: done, refused, or a question with options to answer with `choice` |
| `unlink` | Removes a relation through its plugin |
| `relink` | Changes a relation through its plugin: reverses it, or moves its from or to end to another thing (as `link_targets` answers) |

### Other plugins

| Plugin | Tools |
|---|---|
| ModelEngine | `modelengine_models`: the loaded models, their bones, hitboxes and animations |

Most plugins need no tool of their own: a [skill](../server/integrations.md) teaches the AI their commands, which it
runs with `server_command` (or `worldedit`).

### World

| Group | Tools |
|---|---|
| Inspect | `get_context`, `read_style_guide`, `scan_area`, `read_blocks`, `find_blocks`, `render`, `world_profile`, `set_mark` (`add`: one more box, an asset's [parts](../server/assets.md#assets-in-parts); `anchor`: where its pastes land, [anchors](../server/assets.md#anchors)), `diff_regions` (a box against its copy: [checking a copy](../server/assets.md#checking-a-copy)) |
| Quality | `check` (with `views`: what hides the hero pieces from an arrival point, and the angular gaps between groups seen from it: [check](../server/world-tools.md#check)), `survey` (every level design check over a whole map, tiled: reachability from the spawn, stairs, obstructions, furniture in blocks, clutter, surfaces, duplicated, sunk and floating displays and models, with fixes and snapshots: [survey](../server/world-tools.md#survey)), `find_defects` (map QA of a whole map: floating blocks and leaves, cut trees, trees in builds, floating furniture: [find_defects](../server/world-tools.md#find_defects)), `look`, `measure_site`, `claim`, `check_layout` (points and areas against the types plugins declare: [layout types](../server/world-context.md#layout-types)), `lock_area` and `unlock_area` (others' edits refused inside an area while you build in it: [locks](../server/world-context.md#locks)) |
| Edit | `edit`, `worldedit` (any WorldEdit command on a box, undoable), `transform_region`, `undo` (`changes`: those changes alone, by id; else your history's last ones, or `player`: one of your agents' histories), `history` (with each change's id; `agents`: your agents' too; `format: json` for programs): [undo](../server/world-tools.md#undo) |
| Terrain | `foundation`, `blend_terrain`, `smooth_terrain`, `make_ground`, `grade`, `build_path`, `make_fields` |
| Buildings | `build_structure`, `demolish`, `list_styles`, `points` (with their `data`), `layout_types` (the point and area types plugins declare, with their fields) |
| Repair | `connect_doors`, `repair_terrain` |
| Assets | `list_assets`, `index_assets`, `preview_asset`, `asset_content` (what one holds, as data), `scatter_assets`, `paste_asset`, `save_asset`, `copy_region` (a box into your clipboard, which `paste_asset {name: "clipboard"}` pastes: [clipboards](../server/assets.md#clipboards)); `export_asset` (an asset area with everything in it, and the assets its nested copies copy, into one `.fasset` file of the library), `import_asset` (builds one in any world as an asset area of its own: [asset files](../server/assets.md#asset-files)); asset areas (in [parts](../server/assets.md#assets-in-parts): pasted, synced and deleted only inside their boxes): `define_asset`, `fit_asset`, `resize_asset`, `move_asset` (with everything in it), `open_asset_source` (takes the player to an asset's source); pastes: `list_instances`, `instance_info`, `sync_asset` (every copy of an asset, nested ones included), `sync_instance`, `detach_instance`, `attach_instance`, `forget_instance`, `delete_instance`, `rotate_instance`: [assets](../server/assets.md#instances) |
| Models | `preview_model`, `list_models` (the item models of the server's resources) |
| Displays | `list_displays`, `edit_displays` (move, turn, scale, stretch item, block and text displays, furniture included; their view range), `spawn_display` (a model, block or text, or a copy of a display), `remove_displays`: [displays and models](../server/displays.md) |
| Entities | `list_entities` (any entity in a box, filtered by type, model, item or block, or by uuid: name, tags, persistent data, a display's view range, a text display's text, a mob's health, with `nbt` its whole NBT as SNBT), `edit_entities` (in bulk, by uuid or box: view range, tags, typed persistent data keys, custom name and text (MiniMessage), persistence, AI, attribute base values and health, NBT paths removed and an SNBT merged as `/data` does, one undo step), `remove_entities` (any entity but a player, by uuid or box; undo brings them back with their uuid), `copy_entities` (with all their data, new uuids, in place or moved): [entities](../server/displays.md#entities) |
| Furniture | `list_furniture`, `place_furniture`, `remove_furniture` (with a [furniture provider](../developers/furniture.md)) |
| Objects | `object_kinds` (what plugins let you edit: cables, props, with their shape and fields; with `kind` and `data`, the choices of fields that depend on others for that data), `list_objects`, `place_objects`, `edit_objects` (anchors and fields), `remove_objects`: [world objects](../developers/world-objects.md) |
| Lessons | `learn`, `lessons` |

See [World tools](../server/world-tools.md).

Every call that changes the world ends with the id of the change it recorded (`Change #41 (undo {changes: [41]} takes
it back alone)`; an answer asked as JSON has `undo_changes: [41]`), and takes `actor`: the name of the agent making it,
whose changes then go into their own undo history ([agents sharing a connection](../server/world-tools.md#agents-sharing-a-connection)).

### Your plugins' tools

Other plugins publish their own with [`ForemanTools`](../developers/foreman-tools.md). They're listed with their
plugin as the provider.
