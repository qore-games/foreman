# Asset layers (proposal)

!!! note "A proposal"
    Nothing on this page is built yet. It is the design asset files are shaped for, written down so that files written
    today stay valid when it comes: comments and issues are welcome.

A layer customises an asset without copying it: a winter variant of a house is its base plus a layer that puts snow
on the roof, freezes the pond, hangs a wreath on the door and swaps its lamps for warmer ones. Today a variant is a
second asset area, a copy edited by hand, and it drifts: a fix to the base must be made twice, and nothing says the two
are related. With layers the base stays the one truth, and a variant is the base and its layers, applied in order at
every paste and every sync.

## What a layer is

A layer is a sparse set of changes over one base asset, in the base's own coordinates (from the min corner of its
bounds, exact positions from the bottom centre of its origin block, as [asset files](asset-files.md#coordinates)
count them):

- **Blocks:** cells it sets, to a block state or to air, with their block entities and plugins' block data. A cell it
  doesn't name is the base's. Its cells may lie outside the base's parts and bounds (snow on a roof rises above the
  base's box): a layer adds the parts it needs.
- **Entities:** ones it adds (as an asset holds them), base entities it removes, and base entities it changes (an NBT
  compound merged into theirs, as `/data merge` does).
- **Furniture, points and areas:** added, removed, or changed (a point's or an area's data merged into the base's).
- **The asset's own:** its note, tags and data, merged.
- **Nested copies:** added, removed, or given layers of their own asset (the winter house's lamps are the lamp asset
  with its winter layer).

A **variant** is a name and an ordered list of layers (`winter` = `snow`, `warm_lights`). Applying one starts from
the base and applies each layer in turn: a later layer wins over an earlier one on the same cell, entity, point or
field.

## Pasting and syncing variants

`paste_asset {name, variant}` (or `layers: [...]`) pastes the base with its layers applied, as one paste: one undo
step, one `RegionCopyEvent` (with the layers it applied, for plugins whose data differs per variant). The copy records
its variant, so `sync_asset` and `sync_instance` paste it the same way, and a change to the base or to one of its layers
reaches every copy of every variant that uses it. `list_instances` and the mod's copies layer say which variant each
copy is.

Layers are edited in the world like assets: `define_layer {asset, name}` pastes the base (and the layers below it in a
variant) into a work area, the builder changes what they want, and `save_layer` keeps the difference between the work
area and what lies below it, as `diff_regions` reads it. The work area stays an asset area tagged `layer`, so the
layer can be opened again.

## Which base it applies to

A layer names its base by asset id and by the base's content hash when the layer was saved: the SHA-256 of the base's
`Asset` compound written as plain NBT without its `Source` (the part of an asset file equal for two copies of one
asset, which Foreman already compares to tell an asset's content). It keeps the base's `Size` and `Origin` too, to
place its cells when the base's bounds change.

## When the base changes

The base keeps changing after its layers are made: a layer must survive that, and say what it can no longer be sure of.

- **Same hash:** the layer applies as it is.
- **Another hash:** the layer still applies, cell by cell, relative to the base's origin (so a base trimmed to new
  bounds, its anchor kept, leaves its layers in place). What it changes but the base changed too is a **conflict**:
  a cell whose base block isn't what it was under the layer's cell, an entity, point or area it removes or changes
  that the base no longer has. The layer wins on cells (its block is set); changes to things that are gone are
  dropped. Pastes and syncs say how many conflicts each layer had, and `layer_conflicts` lists them, so the builder
  checks them in the world; `rebase_layer` then records the new hash (and drops the dropped changes for good).
- **Base entities, points and areas** are named in a layer by what they are, not by their number in the base (which
  changes as soon as one is added before them): an entity by its position (on the file's 2⁻²⁰ grid), type and the hash
  of its NBT without UUIDs; a point by its position, type and kind; an area by its name relative to the asset. A base
  entity moved or edited is then gone for the layer: a conflict, never a change to the wrong entity.
- **Nested copies** are named by their id in the file (`<asset name>-<n>`, numbered by position), which holds while
  the copies stay where they are.

A layer never changes its base: deleting a layer, or every layer, gives back the base as it is.

## In files

Two places, both readable by the asset files of today:

- **In the base's file**, under the root key `Layers` (a compound of layer compounds by name) and `Variants` (a
  compound: a variant's name to a list of layer names, in order). A reader that knows nothing of layers ignores both
  keys and builds the base, as it should: the file stays version 1.
- **Alone**, for a layer made by someone else than the base's author (a seasonal pack over a shared library): a file
  whose root holds `Layer` instead of `Asset`, with `Version` 2, so that a reader of version 1 refuses it ("newer than
  this Foreman reads") instead of finding no asset in it.

A layer compound would hold:

| Key | Type | What |
|---|---|---|
| `Name` | string | Its name (`snow`) |
| `Base` | compound | `Id` (string), `Hash` (byte array, 32), `Size` and `Origin` (int arrays, 3): the base it was made over |
| `Parts` | list of int array (6) | Boxes it adds to the base's parts (its cells outside them lie in these) |
| `Palette` | list of string | The block states its cells set, sorted |
| `Cells` | int array | Quadruples `x, y, z, n` (from the base's min corner, sorted y, z, x): `n` for `Palette[n - 1]` |
| `BlockEntities`, `BlockData`, `Entities`, `Furniture`, `Points`, `Areas`, `Copies` | | What it adds, as an asset holds them |
| `Removed` | compound | What it removes from the base: `Entities`, `Furniture`, `Points`, `Areas`, `Copies`, each a list of keys (above) |
| `Changed` | compound | What it changes in the base: lists of a key and a compound merged into it (`Nbt` for an entity, `Data` for a point or area); `Asset` for the asset's own note, tags and data |
| `CopyLayers` | compound | A nested copy's id to the list of its asset's layers it applies |

The same rules as asset files: keys sorted, lists in an order that depends on their content only, no UUIDs, no times:
the same layer gives the same bytes.

## What asset files already do for this

- `Version` is the lowest format version that reads a file correctly: a writer writes `1` unless the file holds
  something a reader of version 1 would get wrong, and a reader refuses a greater one. Layers kept in a base's file
  don't raise it; a layer alone does.
- A reader ignores the keys it doesn't know, at every level: a base with `Layers` and `Variants` builds as the base.
- The root keys `Layer`, `Layers` and `Variants` are reserved for this.
- An asset's content compares by its `Asset` compound without `Source`, written the same way for the same asset: the
  base hash is that, hashed.

## Open questions

- Biomes: a winter variant would want its biome too (snow falling, grass colour). Asset files don't hold biomes yet;
  layers could hold them per cell column, or the base could hold them first.
- Whether a copy can switch variant in place (`set_variant`), rewriting only the cells that differ between the two.
- Lights and other plugins' world objects that differ per variant: their entities are plain entities to layers, but a
  plugin may want to be told which variant a paste is (the `RegionCopyEvent` field above).
