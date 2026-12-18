package games.qore.foreman.server.integrations

import com.ticxo.modelengine.api.ModelEngineAPI
import com.ticxo.modelengine.api.model.ModeledEntity
import games.qore.foreman.server.world.ModelData
import games.qore.foreman.server.world.Models
import games.qore.foreman.server.world.Scene
import games.qore.foreman.server.world.Solid
import org.bukkit.World
import org.bukkit.util.BoundingBox
import org.joml.Matrix4d
import org.joml.Quaterniond

/**
 * ModelEngine's models in the world as [Scene] pieces: each bone's item models where the plugin draws them (an item
 * display at the bone's place, its yaw, rotations and scale, the `head` display transform). Models of entities that
 * are not Bukkit's (NPCs of other plugins) are found in ModelEngine's own registry. Loaded only while ModelEngine runs.
 */
object ModelEngineScene {
    /** The models whose base stands in [bounds]. Main thread. */
    fun pieces(world: World, bounds: BoundingBox): List<Scene.Piece> {
        val out = ArrayList<Scene.Piece>()
        for (modeled in registered()) {
            val base = modeled.base ?: continue
            val l = runCatching { base.location }.getOrNull() ?: continue
            if (l.world != world || !bounds.contains(l.x, l.y, l.z) || runCatching { modeled.isDestroyed }.getOrDefault(false)) continue
            for ((id, model) in modeled.models) {
                val solids = ArrayList<Solid>()
                for (bone in model.bones.values) {
                    if (!bone.isVisible) continue
                    val stacks = runCatching { bone.models.items.values.toList() }.getOrNull() ?: continue
                    if (stacks.isEmpty()) continue
                    val at = bone.location
                    val t = bone.globalTransform
                    val left = t.leftQuaternion
                    val right = t.rightQuaternion
                    val scale = t.scale
                    if (scale.x == 0f && scale.y == 0f && scale.z == 0f) continue
                    val pose = Matrix4d().translate(at.x, at.y, at.z)
                        .rotateY(-Math.toRadians(bone.yaw.toDouble()))
                        .rotate(Quaterniond(left.x.toDouble(), left.y.toDouble(), left.z.toDouble(), left.w.toDouble()))
                        .scale(scale.x.toDouble(), scale.y.toDouble(), scale.z.toDouble())
                        .rotate(Quaterniond(right.x.toDouble(), right.y.toDouble(), right.z.toDouble(), right.w.toDouble()))
                        .rotateY(Math.PI)
                    for (stack in stacks) {
                        val meta = stack.itemMeta
                        val item = if (meta != null && meta.hasItemModel()) meta.itemModel.toString() else stack.type.key.toString()
                        val m = Models.item(item, ModelData.of(meta)) ?: continue
                        solids += m.baked.transformed(Matrix4d(pose).mul(m.head)).solids
                    }
                }
                if (solids.isEmpty()) continue
                val label = "ModelEngine model $id at [%.1f, %.1f, %.1f]".format(l.x, l.y, l.z)
                out += Scene.Piece("model:${base.uuid}:$id", Scene.Kind.MODEL, "model $id", label, solids)
            }
        }
        return out
    }

    /** Every modeled entity ModelEngine keeps, by its updaters' registry (no public list of them). */
    @Suppress("UNCHECKED_CAST")
    private fun registered(): Collection<ModeledEntity> {
        val updaters = ModelEngineAPI.getAPI().modelUpdaters
        val field = updaters.javaClass.declaredFields.firstOrNull { it.name == "uuidLookup" }
            ?: updaters.javaClass.declaredFields.firstOrNull { Map::class.java.isAssignableFrom(it.type) } ?: return emptyList()
        field.isAccessible = true
        val map = field.get(updaters) as? Map<*, *> ?: return emptyList()
        return map.values.filterIsInstance<ModeledEntity>()
    }
}
