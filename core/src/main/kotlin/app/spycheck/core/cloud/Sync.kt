package app.spycheck.core.cloud

/** Something that is kept the same on all of a person's phones. */
data class ItemKey(val collection: String, val key: String)

/** What this phone and the server agreed on last time. */
class SyncState(var seq: Long = 0, val items: MutableMap<String, Known> = HashMap()) {
    /** [value] is null for deleted items. Their version is kept so that they can be added again. */
    data class Known(val seq: Long, val item: ItemKey?, val value: String?)
}

data class Change(val collection: String, val id: String, val base: Long, val data: String?)
data class Applied(val id: String, val seq: Long)
data class Remote(val collection: String, val id: String, val seq: Long, val data: String?)
data class SyncReply(val seq: Long, val more: Boolean, val applied: List<Applied>, val items: List<Remote>)

/**
 * Two-way synchronization. Local edits go up, edits from other phones come down. If both changed
 * the same item, the one that reached the server first wins and this phone takes it over.
 */
class SyncEngine(private val vault: Vault, private val exchange: (since: Long, changes: List<Change>) -> SyncReply) {
    /**
     * Updates [state] and returns what must change on this phone: new values, or null for items
     * that were deleted elsewhere.
     */
    fun run(local: Map<ItemKey, String>, state: SyncState): Map<ItemKey, String?> {
        val now = HashMap(local)
        val incoming = LinkedHashMap<ItemKey, String?>()
        repeat(MAX_ROUNDS) {
            val changes = pending(now, state)
            val reply = exchange(state.seq, changes.map { it.first })
            val sent = changes.associate { it.first.id to it.second }
            for (a in reply.applied) {
                val item = sent[a.id] ?: continue
                state.items[a.id] = SyncState.Known(a.seq, item, now[item])
            }
            val mine = reply.applied.associate { it.id to it.seq }
            for (r in reply.items) if (mine[r.id] != r.seq) take(r, state, now, incoming)
            state.seq = reply.seq
            if (!reply.more && changes.size < PAGE && pending(now, state).isEmpty()) return incoming
        }
        return incoming
    }

    private fun take(r: Remote, state: SyncState, now: MutableMap<ItemKey, String>, incoming: MutableMap<ItemKey, String?>) {
        val known = state.items[r.id]
        if (known != null && known.seq >= r.seq) return
        if (r.data == null) {
            // A deleted item carries no name; look it up among our own.
            val item = known?.item ?: now.keys.firstOrNull { vault.itemId(it.collection, it.key) == r.id }
            state.items[r.id] = SyncState.Known(r.seq, item, null)
            if (item != null && now.remove(item) != null) incoming[item] = null
            return
        }
        val text = String(vault.open(r.data, purpose(r.collection, r.id)))
        val item = ItemKey(r.collection, text.substringBefore('\u0000'))
        val value = text.substringAfter('\u0000')
        state.items[r.id] = SyncState.Known(r.seq, item, value)
        if (now.put(item, value) != value) incoming[item] = value
    }

    private fun pending(now: Map<ItemKey, String>, state: SyncState): List<Pair<Change, ItemKey>> {
        val out = ArrayList<Pair<Change, ItemKey>>()
        for ((item, value) in now) {
            if (out.size == PAGE) return out
            val id = vault.itemId(item.collection, item.key)
            val known = state.items[id]
            if (known?.value == value) continue
            val data = vault.seal("${item.key}\u0000$value".toByteArray(), purpose(item.collection, id))
            out += Change(item.collection, id, known?.seq ?: 0, data) to item
        }
        for ((id, known) in state.items) {
            if (out.size == PAGE) return out
            val item = known.item ?: continue
            if (known.value != null && item !in now) out += Change(item.collection, id, known.seq, null) to item
        }
        return out
    }

    private fun purpose(collection: String, id: String) = "sync/$collection/$id"

    private companion object {
        const val PAGE = 500
        const val MAX_ROUNDS = 60
    }
}
