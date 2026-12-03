# World tools

With the plugin and [FastAsyncWorldEdit](https://modrinth.com/plugin/fastasyncworldedit), the AI can read and edit
the world. It looks before it builds, works in steps, checks its work the way a player would walk it, and every change
can be undone. Without FastAsyncWorldEdit these tools are off (`/foreman status` says so), and so are the areas,
overlays and furniture that go with them.

| | Tools |
|---|---|
| **Looking** | `get_context` (players, selections, areas, the world's profile, limits), `scan_area`, `read_blocks`, `find_blocks`, `render` (top, iso, plan, slope views), `look` (first person, textured) |
| **Editing** | `edit` (block operations: fills, shapes, roofs, doors, stairs, weathering, plants, trees…, all undone together), `transform_region` (move or copy, rotated) |
| **Terrain** | `make_ground`, `grade`, `foundation`, `blend_terrain`, `smooth_terrain`, `make_fields`, `build_path` (walkable roads over the relief) |
| **Buildings** | `build_structure` (a whole building from [templates](building-templates.md)), `demolish` (puts the land back), `list_styles` |
| **Library** | `list_assets`, `preview_asset`, `paste_asset`, `scatter_assets`, `save_asset` ([schematic library](assets.md)) |
| **Displays** | `list_displays`, `edit_displays` (move, turn, scale, stretch, view range), `spawn_display`, `remove_displays`, `list_models` ([displays and models](displays.md)) |
| **Entities** | `list_entities`, `edit_entities`, `remove_entities`, `copy_entities`: any entity's name, scoreboard tags, persistent data and NBT, a display's view range, a text display's text, a mob's AI, attributes and health, in bulk; removed with undo, copied ([entities](displays.md#entities)) |
| **Objects** | `object_kinds`, `list_objects`, `place_objects`, `edit_objects`, `remove_objects`: what plugins draw with entities and declare ([world objects](../developers/world-objects.md)) |
| **Checking** | `check`, `find_defects`, `measure_site`, `repair_terrain`, `connect_doors` |
| **Context** | `set_mark`, `claim`, `world_profile`, `points` ([world context](world-context.md)) |
| **Undo** | `undo` reverts your own changes, or given ones by id, furniture, displays and objects included, `history` lists them ([undo](#undo)) |

## check

`check` walks an area like a player and reports, with coordinates: unreachable rooms, seats and containers, steps that
need a jump, blocked doors, wrong double-door hinges, furniture in front of doors or inside walls, sunk or floating
builds, cliffs, steep or broken roads, floating blocks and overlapping claims. The client draws what it found as the
*Check issues* overlay.

With a [furniture plugin](../developers/furniture.md), it reads furniture and display models as the boxes of their
elements (from the server's resource packs, `resources.packs` in the config) and also finds:

| Check | Finds |
|---|---|
| `collision` | Furniture models players walk into (above their knees, under their head) where the furniture has no collision cell, with the footprint offsets to add (front facing north) |
| `overlaps` | Furniture models going into each other or into a display's model by more than 0.1 block (displays not saved with the world, flat ones and world objects' are left out) |
| `furniture` | Besides models inside walls and fronts facing a wall: floor furniture sunk into the blocks under it, hanging over air or water off an edge (a base spanning a gap is fine) or floating, and wall furniture bigger than the wall behind it |
| `objects` | [World objects](../developers/world-objects.md) drawn along a line (cables, ropes) passing through blocks or models, or with an end touching no block, model nor other line |

`list_furniture {audit: true}` checks the definitions themselves: each floor furniture's model against its footprint
on an open floor, the floor cells players walk into it without a collision cell (and what part of each its model
fills), and the footprint cells its model doesn't fill.

## find_defects

`find_defects` is QA for a whole map (500 x 500 blocks and more, up to 80 million blocks): it reads the box chunk by
chunk and lists, grouped by kind and biggest first, what a level designer must fix, with positions, the block and a
short reason. Give the box from at or under the ground (its bottom layer and the blocks around the box hold everything)
to above the tallest build or tree.

| Kind | Finds |
|---|---|
| `floating` | Groups of blocks held by nothing: joined by no face to the ground, a build or the blocks around the box (a plant holds only plants, so a block resting on a flower floats; a barrier holds only what stands on it, a furniture's collision cells hold like blocks). Plants, carpets and torches over air that the game would drop (those hanging under a block are left alone), sand and gravel over air |
| `floating_leaves` | Leaves joined to no log and held by nothing: a cut crown's remains. Leaves joined to a log through other leaves, or by a corner, are attached however far they reach |
| `cut_trees` | Trees floating, trunks ending in the air or in water under their crown (with the gap), and pasted trees (copies whose blocks are mostly logs and leaves) missing blocks since their paste, a gap between two logs counted apart |
| `trees_in_builds` | Logs and leaves touching blocks of a build (anything but natural ground, trees and plants), named by the pasted copy or the claim the block belongs to, and trees inside `build` claims. Paving around a trunk's foot, bushes and hedges resting on the ground, and trees nested in the copy they touch are fine |
| `floating_displays` | Floor furniture with air under its whole base, not standing on another furniture nor mounted against a block |

`kinds` narrows it, `limit` caps the findings listed per kind (the summary counts them all), `format: json` returns them
for programs. `fix: true` removes the findings marked fixable (floating leaves, single floating blocks, plants that
can't stay and the plants hanging under them), as one undo step, skipping blocks changed since or in an area someone
else locked.

## Undo

Every change is one undo step, recorded in the history of whoever made it: each player has their own (their AI's
calls with their token or through the relay, and their commands), the console shares one with the server's token, and
an agent that names itself gets its own ([below](#agents-sharing-a-connection)). Each change has an id, `#41`: the
call that made it ends with it, and `history` lists it.

`undo` and `/foreman undo [count]` take back the last changes of your history, newest first, never someone else's.
`undo {changes: [41, 43]}` and `/foreman undo #41 #43` take back those changes alone, newest first, whatever was changed
elsewhere since: yours and your agents', or anyone's with `foreman.admin`.

Undoing a change puts back the blocks as they were before it, so it would wipe what was built there since. When a later
change overlaps its box (blocks or entities it touched), undo refuses it and says whose change it is (its id, label
and box); `force: true` (`/foreman undo [count] force`) undoes it anyway. Plain undo counts the changes of other
histories; undo by id counts any later change, your own too: undo those first, or name them all. A player's AI agents
that name themselves ([below](#agents-sharing-a-connection)) work in histories of the player's (`Alex/roof-builder`):
the player reads and undoes them without `foreman.admin`, `undo {player: "Alex/roof-builder"}` (or `roof-builder`
alone), `/foreman undo [count] Alex/roof-builder [force]`. With `foreman.admin` you can undo anyone's history:
`undo {player: "Steve"}`, `/foreman undo [count] [history] [force]` (`console` for the console's history,
`console/roof-builder` or `roof-builder` for an agent's).

`history` and `/foreman history [history]` list the recent changes, newest first: the id, when, who, the label, the
world and box, the blocks changed. You see your own (`agents: true`: with your agents'; `/foreman history` shows a
player both, and the mod's [History page](../client/hub.md#history) too), one of your agents' histories by its name,
and with `foreman.admin` (or the server's token) everyone's or any history's.

The histories are in memory, a restart clears them, and they stay bounded (`undo` in [`config.yml`](setup.md)): each
keeps 50 changes (`per-history`), and all of them together 1000 changes (`max-changes`) that changed 20 million blocks
(`max-blocks`) and keep 8 million blocks of WorldEdit commands' snapshots (`max-snapshot-blocks`), the oldest changes,
anyone's, leaving first. The history of an MCP session of the server's token ([below](#agents-sharing-a-connection))
goes 30 minutes after the session ended (`session-minutes`).

### Agents sharing a connection

Agents using one token, even one MCP connection (an MCP proxy serving several agents, an agent and its subagents), are
one caller to the server: by default their changes go into one history, and a plain `undo` takes back whichever change
was last, another agent's too. Two ways keep them apart:

- **Undo by id.** An agent undoes its own work with the ids its calls returned, `undo {changes: [41]}`: that change
  alone, refused while a later change overlaps it. Nothing to set up.
- **`actor`.** Every tool that changes the world takes `actor`, the agent's name (`roof-builder`, the same on every
  call): its changes go into a history of its own, `console/roof-builder` (`Alex/roof-builder` with a player's token),
  that `undo {actor}`, `history {actor}` and `get_context {actor}` read, as a player's (other tools ignore it, and a
  tool's own `actor` argument is its own). Another agent's later change over its work stops its
  plain undo, as another player's would.

Each MCP session of the server's token (from `initialize` to its end) also has a history of its own, named after its
client and the start of its id (`claude-code#k3f9`), so agents on separate connections are apart without `actor`. A
player's sessions all share the player's history, their AI acting as them.

## Watching the AI

Ops with `foreman.watch` see each change in chat (the tool, who asked, how long it took); what builders change
themselves in the mod's pages (panels, forms) isn't announced. The client draws the box the AI just changed as the
*Last AI change* overlay, with whose change it is.

## Furniture

Foreman has no furniture of its own. A furniture plugin can provide it by registering a
[`FurnitureProvider`](../developers/furniture.md): the AI then gets `list_furniture`, `place_furniture` and
`remove_furniture`, and generated buildings are furnished with it. Notes in `catalog/furniture.yml` are shown to the
AI next to each furniture id. [Display editing](displays.md#furniture) perfects the look of each furniture, its plugin
keeping track of it.

## Limits

`limits` in `config.yml` caps the blocks one call may edit, read or render; `get_context` tells the AI, which splits
large edits.

<video src="../assets/videos/ai-build.mp4" controls muted loop playsinline preload="metadata" width="100%"></video>

*A market square built from one prompt, with the overlays of the AI's changes ([the run](../ai/examples.md#build-a-place)).*

![The square with Foreman's overlays: its area, the path's claim, the last change](../assets/screenshots/ai-build-overlays.jpg)

=== "`render` iso"

    ![render view=iso_se of a town square](../assets/screenshots/world-render-iso.png)

=== "`look`"

    ![look: a textured first-person view, drawn by the server](../assets/screenshots/world-look.jpg)

=== "`render` top"

    ![render view=top: the same square from above, 11 px per block](../assets/screenshots/world-render-top.png)

The AI sees what it builds without a game client: `render` draws the blocks of a box from above, in plan or in
isometric views, `look` draws a first-person view with the game's textures.
