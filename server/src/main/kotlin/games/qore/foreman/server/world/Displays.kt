package games.qore.foreman.server.world

import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.util.BoundingBox
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Vector3d
import java.util.UUID

/**
 * Item and block display entities (furniture is usually item displays) as models placed in the world, the way the
 * client draws them.
 */
object Displays {
    /**
     * What the client needs to draw one display: read on the main thread, baked later. [saved]: it is saved with the
     * world (a plugin's derived parts, made again when they load, aren't). [data]: what of its item picks the models.
     */
    class Entry(
        val id: UUID, val pose: Matrix4d, val item: String?, val block: BlockData?, val saved: Boolean = true, val data: ModelData = ModelData.NONE,
        /** The item display transform it draws its item with (fixed, head, none…). */
        val context: ItemDisplay.ItemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED,
    )

    /** A display baked in world coordinates: [what] it shows (an item model, a block). */
    class Shown(val id: UUID, val baked: Baked, val what: String = "", val saved: Boolean = true)

    /** Main thread. */
    fun read(world: World, box: Box): List<Entry> {
        val bounds = BoundingBox(box.min.x() - 4.0, box.min.y() - 4.0, box.min.z() - 4.0, box.max.x() + 5.0, box.max.y() + 5.0, box.max.z() + 5.0)
        return world.getNearbyEntities(bounds) { it is ItemDisplay || it is BlockDisplay }.mapNotNull { entry(it as Display) }
    }

    /** What the client needs to draw [e]; null for what has no model (text, no item). Main thread. */
    fun entry(e: Display): Entry? {
        val l = e.location
        val t = e.transformation
        // Display: position, orientation (fixed billboard), then its transformation.
        val pose = Matrix4d().translate(l.x, l.y, l.z)
            .rotate(Quaterniond().rotationYXZ(-Math.toRadians(l.yaw.toDouble()), Math.toRadians(l.pitch.toDouble()), 0.0))
            .translate(t.translation.x.toDouble(), t.translation.y.toDouble(), t.translation.z.toDouble())
            .rotate(Quaterniond(t.leftRotation.x.toDouble(), t.leftRotation.y.toDouble(), t.leftRotation.z.toDouble(), t.leftRotation.w.toDouble()))
            .scale(t.scale.x.toDouble(), t.scale.y.toDouble(), t.scale.z.toDouble())
            .rotate(Quaterniond(t.rightRotation.x.toDouble(), t.rightRotation.y.toDouble(), t.rightRotation.z.toDouble(), t.rightRotation.w.toDouble()))
        return when (e) {
            is ItemDisplay -> {
                val stack = e.itemStack
                if (stack.type.isAir) return null
                val meta = stack.itemMeta
                val model = if (meta != null && meta.hasItemModel()) meta.itemModel.toString() else stack.type.key.toString()
                // ItemDisplayRenderer turns the item half a turn before rendering it with its display context.
                Entry(e.uniqueId, pose.rotateY(Math.PI), model, null, e.isPersistent, ModelData.of(meta), e.itemDisplayTransform)
            }

            is BlockDisplay -> Entry(e.uniqueId, pose, null, e.block, e.isPersistent)
            else -> null
        }
    }

    /** Bakes [entries] to world quads. Off the main thread is fine. */
    fun bake(entries: List<Entry>): List<Shown> = entries.mapNotNull { e ->
        when {
            e.item != null -> Models.item(e.item, e.data)?.let { m -> Shown(e.id, m.baked.transformed(Matrix4d(e.pose).mul(transform(m, e.context))), e.item, e.saved) }
            e.block != null -> Shown(e.id, Models.block(e.block).transformed(e.pose), e.block.material.key.toString(), e.saved)
            else -> null
        }?.takeIf { !it.baked.empty }
    }

    /** The display transform [context] puts an item model through: its own (fixed, head), none's, or fixed's for the rest. */
    private fun transform(m: Models.ItemModel, context: ItemDisplay.ItemDisplayTransform): Matrix4d = when (context) {
        ItemDisplay.ItemDisplayTransform.NONE -> Matrix4d().translate(-0.5, -0.5, -0.5)
        ItemDisplay.ItemDisplayTransform.HEAD -> m.head
        else -> m.fixed
    }

    /**
     * A plain item display at the centre of the block whose corner is the origin, with the item display renderer's half
     * turn: apply it to an item model's fixed transform.
     */
    fun itemPose(): Matrix4d = Matrix4d().translate(0.5, 0.5, 0.5).rotateY(Math.PI)

    fun describe(min: Vector3d, max: Vector3d) =
        "x %.1f..%.1f, y %.1f..%.1f, z %.1f..%.1f".format(min.x, max.x, min.y, max.y, min.z, max.z)
}
