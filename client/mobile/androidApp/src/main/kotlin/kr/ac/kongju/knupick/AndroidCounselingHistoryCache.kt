package kr.ac.kongju.knupick

import android.content.Context
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.PortalCounselingDetail
import kr.ac.kongju.knupick.data.PortalCounselingHistory
import kr.ac.kongju.knupick.data.PortalCounselingRecord

internal class AndroidCounselingHistoryCache(context: Context, server: String, student: String) {
    private val owner = "$server\n$student"
    private val directory = File(context.noBackupFilesDir, "counseling-history/${hash(owner)}")

    fun history(): PortalCounselingHistory? {
        val value = read<PortalCounselingHistory>("last-query", owner) ?: return null
        if (value.stored_records != null) return value
        return value.retaining(null).also {
            runCatching {
                write("last-query", owner, it)
                if (!it.items_complete) pruneDetails(it.cachedKeys)
            }
        }
    }

    fun saveHistory(history: PortalCounselingHistory): PortalCounselingHistory {
        require(history.success)
        val stored = history.retaining(history())
        write("last-query", owner, stored)
        pruneDetails(stored.cachedKeys)
        return stored.copy(items = history.items, items_complete = history.items_complete)
    }

    fun confirmCancellation(portalKey: String, removed: Boolean) {
        val current = history() ?: return
        fun update(record: PortalCounselingRecord): PortalCounselingRecord? = when {
            record.portal_key != portalKey -> record
            removed -> null
            else -> record.copy(status = "취소", result_confirmed = null, result_confirmed_at = null)
        }
        val stored = current.copy(items = current.items.mapNotNull(::update),
            stored_records = current.stored_records?.mapNotNull { item -> update(item.record)?.let { item.copy(record = it) } })
        if (stored != current) write("last-query", owner, stored)
        file("detail-${hash(portalKey)}").delete()
    }

    fun detail(record: PortalCounselingRecord): PortalCounselingDetail? {
        val id = requireNotNull(record.portal_key)
        return read<CachedDetail>("detail-${hash(id)}", "$owner\n$id")
            ?.takeIf { it.record == record }?.detail
    }

    fun saveDetail(record: PortalCounselingRecord, detail: PortalCounselingDetail) {
        val id = requireNotNull(record.portal_key)
        if (history()?.stored_records?.any { it.record == record } != true) return
        write("detail-${hash(id)}", "$owner\n$id", CachedDetail(record, detail))
    }

    private fun pruneDetails(allowed: Set<String>) {
        val retained = allowed.map { "detail-${hash(it)}" }.toSet()
        val detailFile = Regex("^(detail-[0-9a-f]{64})\\.enc(?:\\.(?:new|bak))?$")
        for (entry in directory.list().orEmpty()) {
            val name = detailFile.matchEntire(entry)?.groupValues?.get(1) ?: continue
            if (name !in retained) file(name).delete()
        }
    }

    @kotlinx.serialization.Serializable
    private data class CachedDetail(val record: PortalCounselingRecord, val detail: PortalCounselingDetail)

    private inline fun <reified T> read(name: String, scope: String): T? = runCatching {
        val plain = file(name).read(scope, 8 * 1024 * 1024)
        try { Json.decodeFromString<T>(plain.decodeToString()) }
        finally { plain.fill(0) }
    }.getOrNull()

    private inline fun <reified T> write(name: String, scope: String, value: T) {
        val plain = Json.encodeToString(value).encodeToByteArray()
        try { file(name).write(scope, plain) }
        finally { plain.fill(0) }
    }

    private fun file(name: String) = AndroidSecretFile(File(directory, "$name.enc"), "knu_pick_counseling_history_v1")

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()
}
