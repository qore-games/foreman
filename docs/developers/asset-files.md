# Asset files

An asset file (`.fasset`) holds one [asset area](../server/assets.md#assets-from-areas) with everything in it, and the
asset areas its nested copies copy, so that it stands alone: to move an asset to another world or server, keep it in
git, back it up. `export_asset` writes one into the asset library, `import_asset` builds one in a world
([Assets: asset files](../server/assets.md#asset-files)). This page is the format, for tools that read or write them.

The file is [NBT](https://minecraft.wiki/w/NBT_format), gzipped, like a schematic: a root compound named `""`. Readers
take what they know and leave the rest; a key not listed here is ignored.

## What a reader checks

Foreman reads a file within limits, and refuses it, saying why, rather than build something it doesn't hold together:

- its size, gzipped (`limits.max-asset-file-mb`, 8 MB by default) and unpacked (`limits.max-asset-data-mb`, 64 MB):
  every length (an array's, a list's) is checked against the bytes left before anything is allocated, and one value at
  most is read per 16 bytes;
- each asset's `Size`: every side above 0, the volume at most `limits.max-edit-blocks`; `Blocks` holds exactly one
  varint per block of it, each at most the palette's size;
- what it holds stands near its bounds: parts, block entities and block data inside them; entities, points,
  furniture, areas and nested copies (their boxes and parts) within 16 blocks of them (where an entity may stand and
  show its model); its `Origin` no farther from them than their longest side and 16 blocks;
- what it names, it has: furniture's and copies' entities among its `Entities`, owners and parents among its copies,
  `Embedded` keys equal to the ids of the assets under them;
- names are as worlds have them: one word (no spaces nor control characters), tags lowercase, copy ids as written
  below, asset ids `area:<world>/<area>` or a schematic's name.

## Why not a schematic

A schematic holds blocks, block entities and entities. An asset also has parts (only what is inside them is the asset),
plugins' block data, furniture through its plugin, points and areas, a note, tags and data, and copies of other assets
nested in it, which follow those assets. A schematic can't say them, and its entities carry their UUIDs and world
positions, so the same build saved twice gives different bytes.

## The same asset gives the same bytes

Writing the same asset twice gives the same file, so an unchanged asset never shows as changed in git:

- Compounds are written with their keys sorted (by UTF-16 code unit), lists in an order that depends on their content
  only (given below), the gzip header without a time.
- No UUID of an entity is written: entities are numbered, and wherever their UUIDs appear in the file's content
  (entity NBT, block entities, block data), as an int array `[I; a, b, c, d]` or as text, entity `n` (from 0) of the same
  asset is written as the UUID `00000000-0000-0000-0000-` followed by `n + 1` in 12 hexadecimal digits. A UUID of
  something outside the asset is left as it is.
- No time, no author, no world-specific id: copies nested in it have ids of the file's own (below).
- Exact positions are rounded to 1/1048576 of a block (2⁻²⁰), and yaws written in [-180, 180): a file built into a
  world and written again gives the same numbers.

`Source` is the only key that depends on where the asset stands: two copies of one asset in two places differ there.

## Coordinates

Blocks are counted from the min corner of the asset's bounds (the union of its parts): `[0, 0, 0]` to
`Size - [1, 1, 1]`. Exact positions (entities, points) are from the bottom centre of the `Origin` block: a point at
`[dx, dy, dz]` stands at `min + Origin + [0.5 + dx, dy, 0.5 + dz]`. Pasting an asset puts the bottom centre of its
`Origin` block at the paste's position and turns everything about it.

## Root

| Key | Type | What |
|---|---|---|
| `Version` | int | `1`. A reader refuses a greater one ([versions](#versions)) |
| `DataVersion` | int | The Minecraft data version of the server that wrote it: block states, block entities and entity NBT are in that version's format |
| `Asset` | compound | The asset ([below](#an-asset)) |
| `Embedded` | compound | The assets its nested copies copy (theirs too), by asset id (`area:<world>/<area>`), each an asset compound like `Asset`. Absent when there are none |

## An asset

| Key | Type | What |
|---|---|---|
| `Id` | string | Its asset id where it was written, `area:<world>/<area>` |
| `Name` | string | Its area's name |
| `Note` | string | Its area's note (its description). Absent when empty |
| `Tags` | list of string | Its area's tags, `asset` left out. Absent when none |
| `Kind`, `Theme` | string | Its area's kind (`build`…) and zone theme, when it has them |
| `Data` | string | Its area's data (the fields of its area types), JSON with its keys sorted. Absent when empty |
| `Size` | int array (3) | The size of its bounds, x y z |
| `Origin` | int array (3) | Its origin block: its area's [anchor](../server/assets.md#anchors), else the bottom centre of its bounds (`[floor((Size.x - 1) / 2), 0, floor((Size.z - 1) / 2)]`). An import anchors the new area there when it isn't the bottom centre |
| `Source` | compound | `World` (string) and `Min` (int array 3): where its min corner was when the file was written. Plugins whose data names world positions map them from there |
| `Parts` | list of int array (6) | Its boxes, `[x1, y1, z1, x2, y2, z2]` inclusive. Only what is inside them is the asset |
| `Palette` | list of string | Block states as Minecraft writes them (`minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]`), sorted |
| `Blocks` | byte array | One unsigned LEB128 varint per block of the bounds, x fastest, then z, then y (index `(y * Size.z + z) * Size.x + x`): `0` for a block outside every part (nothing: a paste leaves what is there), `n` for `Palette[n - 1]` (air inside a part is air) |
| `BlockEntities` | list of compound | `Pos` (int array 3) and `Nbt` (compound: the block entity's NBT without `x`, `y`, `z`). By position (y, z, x) |
| `BlockData` | list of compound | Plugins' block data (the CustomBlockData library's: a block's persistent data container per namespace): `Namespace` (string), `Pos` (int array 3), `Nbt` (compound: the container). By position, then namespace |
| `Entities` | list of compound | [Below](#entities) |
| `Furniture` | list of compound | [Below](#furniture) |
| `Points` | list of compound | [Below](#points-and-areas) |
| `Areas` | list of compound | [Below](#points-and-areas) |
| `Copies` | list of compound | [Below](#nested-copies) |

Lists that would be empty are absent.

### Entities

The persistent entities that belong to the asset (where they stand or where they show is in a part; riders go with what
they ride), mobs that despawn left out. By position (y, z, x), yaw, pitch, then NBT (its bytes, as written here, its
own entities' UUIDs zeroed).

| Key | Type | What |
|---|---|---|
| `Pos` | list of double (3) | From the bottom centre of the origin block |
| `Rotation` | list of float (2) | Yaw (in [-180, 180)) and pitch |
| `Nbt` | compound | Its NBT, with its `id`, without what says where and when it is: `UUID`, `Pos`, `Rotation`, a hanging entity's `block_pos` (`TileX`…), the server's bookkeeping (`Paper.Origin`, `Paper.OriginWorld`, `Paper.SpawnReason`, `Spigot.ticksLived`, `Bukkit.updateLevel`, `WorldUUIDMost`, `WorldUUIDLeast`), and the `foreman:instance` key of its persistent data (`BukkitValues`). Riders (`Passengers`) keep their rotation |
| `Snbt` | string | Instead of `Nbt`, for tools that write text: the same as SNBT (65535 bytes at most). Read, never written by Foreman |
| `Copy` | string | The nested copy it belongs to (its id in the file), when it does |

### Furniture

The furniture of the server's [furniture plugin](furniture.md) lying in it: what to place again where the plugin
doesn't take in a copy of its root display. By root (y, z, x), then type.

| Key | Type | What |
|---|---|---|
| `Type` | string | The furniture's type |
| `Root` | int array (3) | Its root block |
| `Yaw` | float | Its yaw |
| `State` | string | Its state |
| `Entity` | int | Its root display among `Entities`, when there is one |

### Points and areas

The [points](../server/world-context.md) and the areas lying inside its parts (its own area aside). A name may be
relative to whose it is, `Owner`: absent, the name is as written; `.`, it is the asset's own (its name is the asset
area's name followed by `Build` or `Name`: an asset built under another name renames them); else the id of a nested copy
(its id where it is built, followed by `Build` or `Name`).

| Key (points) | Type | What |
|---|---|---|
| `Pos` | list of double (3) | From the bottom centre of the origin block |
| `Yaw`, `Pitch` | float | When it faces somewhere |
| `Type`, `Kind` | string | `container`, `chest`… (`Kind` absent when empty) |
| `Build`, `Room` | string | Its build (relative to `Owner`) and room, absent when empty |
| `Owner` | string | Above |
| `Data` | string | Its data, JSON with its keys sorted, absent when empty |

By owner, build, type, kind, room, then position.

| Key (areas) | Type | What |
|---|---|---|
| `Name` | string | Relative to `Owner` |
| `Owner` | string | Above |
| `Boxes` | list of int array (6) | From the asset's min corner |
| `Kind`, `Note`, `Theme`, `Tags`, `Data` | | As the asset's own |

By owner, then name.

### Nested copies

The [copies of other assets](../server/assets.md#nested-copies) lying in its parts (detached ones are plain content). By
id.

| Key | Type | What |
|---|---|---|
| `Id` | string | Its id in the file: `<asset name>-<n>`, `n` counting the copies of one asset under one parent by position (y, z, x), under its parent's id (`a-1/b-2`) for a copy nested in another copy |
| `Asset` | string | The asset it copies: an asset id, embedded in `Embedded` when the writer could read it, or a schematic's name |
| `Origin` | int array (3) | Where its asset's origin block went |
| `Rotate` | int | Clockwise quarter turns seen from above, in degrees (0, 90, 180, 270) |
| `Mirror` | byte | 1: mirrored east–west (x negated about the origin) before the turn |
| `Air` | byte | 1: its paste wrote its asset's air too |
| `Edited` | byte | 1: changed by hand since it was pasted |
| `Box`, `Parts` | int array (6), list of int array (6) | Where it lies: its bounds and its parts |
| `Entities` | int array | Pairs: an entity's index in its asset's `Entities` (-1 when unknown) and the same entity's copy among this asset's `Entities` |
| `Written` | byte array | The blocks its paste wrote, a bit per block of its `Box` (x fastest, then z, then y; the bits of a little-endian bit set, as Java's `BitSet.toByteArray`) |

## Versions

`Version` is the lowest version of this format that reads the file correctly. A writer writes `1` unless the file
holds something a reader of version 1 would get wrong; a reader refuses a file of a greater version, and ignores the
keys it doesn't know, at every level. So a key added later that older readers can do without (a note for other tools,
the [layers](asset-layers.md) a base carries) leaves files readable everywhere, and one they can't (a file that holds no
`Asset`) is refused with a clear message rather than misread. The root keys `Layer`, `Layers` and `Variants` are
reserved for [asset layers](asset-layers.md), a proposal.

## Building one

`import_asset` builds a file at a position (its origin block there, not turned): the blocks of its parts, air included,
block entities and block data, entities (UUIDs of the file's entities in their data stand for the new entities: plugins
follow them through [`RegionCopyEvent`](asset-library.md#regioncopyevent), whose `entities` map them, and `imported` says
it is an import), furniture (taken in by its plugin, else placed again), points and areas (named after their owners), an
asset area of its name, and its nested copies, as copies of the assets of this server with the same ids, or of those
`Embedded` holds, built first beside it.
