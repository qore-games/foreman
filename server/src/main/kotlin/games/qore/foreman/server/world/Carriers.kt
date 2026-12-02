package games.qore.foreman.server.world

import com.sk89q.worldedit.extent.Extent
import com.sk89q.worldedit.extent.transform.BlockTransformExtent
import com.sk89q.worldedit.function.mask.Mask
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.transform.Transform
import com.sk89q.worldedit.session.ClipboardHolder
import com.sk89q.worldedit.world.block.BlockState

/**
 * Custom-block carriers: blocks whose exact states resource packs draw as blocks of their own (a tripwire's four sides
 * and flags, a mushroom block's faces). Turning or mirroring a build turns the sides in their states, which makes one
 * custom block another, so rotated and mirrored pastes keep their states as they are; everything else turns. Config
 * `carrier-blocks`, [DEFAULTS] without it.
 */
object Carriers {
    val DEFAULTS = listOf("tripwire", "note_block", "brown_mushroom_block", "red_mushroom_block", "mushroom_stem", "chorus_plant")

    /** Their ids, `minecraft:tripwire`. */
    @Volatile
    var ids: Set<String> = DEFAULTS.map(::id).toSet()
        private set

    /** Takes the carriers from the config's list (block ids, `minecraft:` optional; empty: none). */
    fun configure(names: List<String>) {
        ids = names.filter { it.isNotBlank() }.map(::id).toSet()
    }

    /** `minecraft:tripwire` from `tripwire`, `minecraft:tripwire` or a state `minecraft:tripwire[north=true]`. */
    fun id(name: String): String = name.trim().lowercase().substringBefore('[').let { if (':' in it) it else "minecraft:$it" }

    /** Whether [block] (an id or a state) is a carrier, whose state turns and mirrors keep. */
    fun keeps(block: String) = id(block) in ids

    private fun keeps(state: BlockState) = state.blockType.id in ids

    /** [state] turned by [transform] as WorldEdit turns a clipboard's blocks, a carrier's kept as it is. */
    fun turn(state: BlockState, transform: Transform): BlockState =
        if (keeps(state)) state else BlockTransformExtent.transform(state, transform)

    /**
     * Once [holder] was pasted into [target] at [to] (where [mask] holds on the clipboard, when the paste had a source
     * mask), puts back the carriers its transform turned, as they are in the clipboard: written in the paste's session,
     * they are undone with it. Nothing to do without a transform.
     */
    fun keep(target: Extent, holder: ClipboardHolder, to: BlockVector3, mask: Mask? = null) {
        val transform = holder.transform
        if (transform.isIdentity || ids.isEmpty()) return
        val clipboard = holder.clipboard
        val origin = clipboard.origin
        for (p in clipboard.region) {
            val state = clipboard.getBlock(p)
            if (!keeps(state) || (mask != null && !mask.test(p))) continue
            // Note blocks have no sides: nothing turned.
            if (BlockTransformExtent.transform(state, transform) == state) continue
            target.setBlock(transform.apply(p.subtract(origin).toVector3()).toBlockPoint().add(to), state)
        }
    }
}
