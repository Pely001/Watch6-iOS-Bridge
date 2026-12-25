package com.pmwatch.iosbridge.ancs

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import com.pmwatch.iosbridge.model.AncsEventId
import com.pmwatch.iosbridge.model.AncsNotificationEvent

/**
 * Decision returned by [ProcessedUidStore.evaluateIncomingEvent] for an ANCS Notification Source
 * packet, ensuring stale persisted UIDs never suppress live notifications after an iOS UID reset.
 */
enum class IncomingUidDecision {
    REMOVE,
    SKIP_PRE_EXISTING,
    SKIP_DUPLICATE_PRE_EXISTING,
    SKIP_BURST_LIMIT,
    FETCH_PRE_EXISTING,
    FETCH_LIVE,
    FETCH_LIVE_AFTER_UID_RESET,
}

/**
 * Persists recently processed or dismissed ANCS NotificationUIDs across service restarts and
 * reconnects so already-seen pre-existing iPhone notifications are not duplicated.
 */
class ProcessedUidStore private constructor(
    initialSerialized: String,
    private val persistSerialized: (String) -> Unit,
    private val clearPersisted: () -> Unit,
) {
    private val orderedUids = LinkedHashSet<Int>()

    constructor(context: Context) : this(
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    private constructor(prefs: SharedPreferences) : this(
        initialSerialized = prefs.getString(KEY_UIDS, "").orEmpty(),
        persistSerialized = { value -> prefs.edit().putString(KEY_UIDS, value).apply() },
        clearPersisted = { prefs.edit().remove(KEY_UIDS).apply() },
    )

    @VisibleForTesting
    internal constructor(initialUids: Collection<Int> = emptyList()) : this(
        initialSerialized = initialUids.joinToString(","),
        persistSerialized = {},
        clearPersisted = {},
    )

    init {
        if (initialSerialized.isNotBlank()) {
            initialSerialized.split(',').forEach { token ->
                token.toIntOrNull()?.let { orderedUids.add(it) }
            }
        }
    }

    fun contains(uid: Int): Boolean = orderedUids.contains(uid)

    fun evaluateIncomingEvent(
        event: AncsNotificationEvent,
        skipPreExistingOnConnect: Boolean,
        preExistingFetchedThisSession: Int,
        maxPreExistingBurst: Int,
    ): IncomingUidDecision {
        if (event.eventId == AncsEventId.REMOVED) {
            remove(event.notificationUid)
            return IncomingUidDecision.REMOVE
        }

        if (event.isPreExisting) {
            if (skipPreExistingOnConnect) {
                markProcessed(event.notificationUid)
                return IncomingUidDecision.SKIP_PRE_EXISTING
            }
            if (contains(event.notificationUid)) {
                return IncomingUidDecision.SKIP_DUPLICATE_PRE_EXISTING
            }
            if (preExistingFetchedThisSession >= maxPreExistingBurst) {
                return IncomingUidDecision.SKIP_BURST_LIMIT
            }
            markProcessed(event.notificationUid)
            return IncomingUidDecision.FETCH_PRE_EXISTING
        }

        // Never drop live (!isPreExisting) events: if iOS restarted/reset its UID counter and reused
        // a previously persisted UID on a live ADDED event, invalidate stale UIDs from the old boot.
        if (event.eventId == AncsEventId.ADDED && contains(event.notificationUid)) {
            clear()
            markProcessed(event.notificationUid)
            return IncomingUidDecision.FETCH_LIVE_AFTER_UID_RESET
        }

        markProcessed(event.notificationUid)
        return IncomingUidDecision.FETCH_LIVE
    }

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
        clearPersisted()
    }

    private fun trimToCapacity() {
        while (orderedUids.size > MAX_PERSISTED_UIDS) {
            val eldest = orderedUids.firstOrNull() ?: break
            orderedUids.remove(eldest)
        }
    }

    private fun persist() {
        persistSerialized(orderedUids.joinToString(","))
    }

    companion object {
        private const val PREFS_NAME = "ancs_processed_uids"
        private const val KEY_UIDS = "uids"
        private const val MAX_PERSISTED_UIDS = 400
    }
}
