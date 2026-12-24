package com.pmwatch.iosbridge.ancs

import android.content.Context

/**
 * Persists recently processed or dismissed ANCS NotificationUIDs across service restarts and
 * reconnects so already-seen iPhone notifications are never re-fetched or duplicated.
 */
class ProcessedUidStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val orderedUids = LinkedHashSet<Int>()

    init {
        val saved = prefs.getString(KEY_UIDS, "").orEmpty()
        if (saved.isNotBlank()) {
            saved.split(',').forEach { token ->
                token.toIntOrNull()?.let { orderedUids.add(it) }
            }
        }
    }

    fun contains(uid: Int): Boolean = orderedUids.contains(uid)

    fun markProcessed(uid: Int) {
        if (orderedUids.remove(uid)) {
            orderedUids.add(uid)
        } else {
            orderedUids.add(uid)
            trimToCapacity()
        }
        persist()
    }

    fun markAllProcessed(uids: Collection<Int>) {
        if (uids.isEmpty()) return
        for (uid in uids) {
            orderedUids.remove(uid)
            orderedUids.add(uid)
        }
        trimToCapacity()
        persist()
    }

    fun remove(uid: Int) {
        if (orderedUids.remove(uid)) {
            persist()
        }
    }

    fun clear() {
        orderedUids.clear()
        prefs.edit().remove(KEY_UIDS).apply()
    }

    private fun trimToCapacity() {
        while (orderedUids.size > MAX_PERSISTED_UIDS) {
            val eldest = orderedUids.firstOrNull() ?: break
            orderedUids.remove(eldest)
        }
    }

    private fun persist() {
        prefs.edit().putString(KEY_UIDS, orderedUids.joinToString(",")).apply()
    }

    companion object {
        private const val PREFS_NAME = "ancs_processed_uids"
        private const val KEY_UIDS = "uids"
        private const val MAX_PERSISTED_UIDS = 400
    }
}
