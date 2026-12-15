package no.oktodrive.app

/** Names live through leave notifications, but never across confirmed client-ID reuse. */
internal class ClientDirectory {
    data class Entry(val name: String?, val uid: String?, val channel: Int?, val type: Int?, val bot: Boolean, val generation: Int)
    private val entries = java.util.concurrent.ConcurrentHashMap<Int, Entry>()
    @Synchronized fun update(id: Int, name: String? = null, uid: String? = null, channel: Int? = null, type: Int? = null, bot: Boolean? = null, newPresence: Boolean = false) {
        val old = entries[id]
        val reused = old != null && (uid != null && old.uid != null && uid != old.uid ||
            newPresence && old.channel == null && (uid == null || old.uid == null))
        val previous = if (reused) null else old
        val validName = name?.trim()?.takeIf { it.isNotEmpty() && it != "Klient $id" }
        entries[id] = Entry(validName ?: previous?.name, uid ?: previous?.uid, channel ?: previous?.channel, type ?: previous?.type, bot ?: previous?.bot ?: false, if (reused || old == null) (old?.generation ?: 0) + 1 else old.generation)
    }
    @Synchronized fun leave(id: Int) { entries[id]?.let { entries[id] = it.copy(channel = null) } }
    fun generation(id: Int) = entries[id]?.generation ?: 0
    fun name(id: Int): String? = entries[id]?.name
    fun uid(id: Int): String? = entries[id]?.uid
    fun visible(channel: Int? = null) = entries.filterValues { it.channel != null && (channel == null || it.channel == channel) && it.type == 0 && !it.bot }
    fun count(channel: Int? = null): Int? {
        val present = entries.values.filter { it.channel != null && (channel == null || it.channel == channel) }
        if (present.any { it.type == null }) return null
        return present.count { it.type == 0 && !it.bot }
    }
    fun clear() = entries.clear()
}
