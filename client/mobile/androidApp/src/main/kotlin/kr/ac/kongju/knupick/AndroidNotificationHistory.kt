package kr.ac.kongju.knupick

import android.content.Context
import java.security.MessageDigest
import kr.ac.kongju.knupick.data.RecentNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json

internal class AndroidNotificationHistory(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun read(owner: String): List<RecentNotification> = runCatching {
        prefs.getString(key(owner), null)?.let { Json.decodeFromString<List<RecentNotification>>(it) }?.map { item ->
            val target = AndroidLmsBackground.restoreLearningTarget(context, owner, item.key, item.lmsTarget)
            if (target == item.lmsTarget) item else item.copy(lmsTarget = target)
        }
    }.getOrNull().orEmpty()

    fun add(owner: String, notification: RecentNotification) = updateHistory(owner) { entries ->
        if (entries.any { it.key == notification.key }) entries
        else (listOf(notification) + entries).sortedByDescending { it.receivedAt }.take(LIMIT)
    }

    fun markRead(owner: String, notificationKey: String) = updateHistory(owner) { entries ->
        entries.map {
            if (it.key == notificationKey && (!it.isRead || !it.isSeen)) it.copy(isRead = true, isSeen = true)
            else it
        }
    }

    fun markAllSeen(owner: String) = updateHistory(owner) { entries ->
        entries.map { if (!it.isSeen) it.copy(isSeen = true) else it }
    }

    fun dismiss(owner: String, notificationKey: String) = updateHistory(owner) { entries ->
        entries.filterNot { it.key == notificationKey }
    }

    fun clear(owner: String) = updateHistory(owner) { emptyList() }

    private fun updateHistory(owner: String, change: (List<RecentNotification>) -> List<RecentNotification>) = synchronized(guard) {
        val entries = read(owner)
        val updated = change(entries)
        if (entries == updated) return@synchronized
        val editor = prefs.edit()
        if (updated.isEmpty()) editor.remove(key(owner))
        else editor.putString(key(owner), Json.encodeToString(updated))
        if (editor.commit()) changes.update { it + 1 }
    }

    private fun key(owner: String): String =
        MessageDigest.getInstance("SHA-256").digest(owner.encodeToByteArray()).toHexString()

    companion object {
        internal const val PREFERENCES = "recent_notifications"
        private const val LIMIT = 50
        private val guard = Any()
        val changes = MutableStateFlow(0L)
    }
}
