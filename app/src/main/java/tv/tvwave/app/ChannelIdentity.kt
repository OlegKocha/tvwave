package tv.tvwave.app

import java.net.URI
import java.util.UUID

/** tvg-id identifies a schedule. Several streams may share it. Keep the assigned
 * channel id with the variant across reorders, token changes and removals. */
internal object ChannelIdentity {
    private fun bucket(c: Channel) = if (c.epgId.isNotBlank()) "id:" + c.epgId else "name:" + c.group + '\u0000' + c.name

    fun align(previous: Playlist, incoming: Playlist): Playlist {
        require(previous.id == incoming.id)
        if (previous.raw == incoming.raw && previous.source == incoming.source)
            return previous.copy(name = incoming.name)
        val old = previous.channels.groupBy(::bucket)
        val assigned = mutableMapOf<Int,String>()
        val used = previous.channels.mapTo(HashSet()) { it.id }
        incoming.channels.indices.groupBy { bucket(incoming.channels[it]) }.forEach { (key,indices) ->
            val prior = old[key] ?: return@forEach
            if (prior.size == 1 && indices.size == 1) {
                assigned[indices.first()] = prior.first().id
            } else {
                val remaining = prior.toMutableSet()
                // Match only one-to-one keys. Ambiguous new streams must never
                // inherit a favourite or a manual guide binding by ordinal.
                fun match(identity: (Channel) -> Any) {
                    val byOld = remaining.groupBy(identity)
                    val byNew = indices.filterNot(assigned::containsKey).groupBy { identity(incoming.channels[it]) }
                    for ((k, group) in byNew) {
                        val before = byOld[k]?.singleOrNull() ?: continue
                        val index = group.singleOrNull() ?: continue
                        assigned[index] = before.id
                        remaining.remove(before)
                    }
                }
                match { it.name to it.group }
                match { it.name }
                match { it.name to it.url }
                match { it.name to runCatching { URI(it.url).rawPath }.getOrNull() }
            }
        }
        val overrides = mutableMapOf<Int,String>()
        val channels = incoming.channels.mapIndexed { i,c ->
            val id = assigned[i] ?: if (c.id !in used) c.id else {
                // Both UUIDs together have the same encoded length as an M3U id.
                incoming.id + ":" + (UUID.randomUUID().toString()+UUID.randomUUID()).replace("-", "")
            }
            if (id == c.id) c else c.copy(id=id).also { overrides[i]=id }
        }
        return incoming.copy(channels=channels,stableIds=overrides)
    }
}
