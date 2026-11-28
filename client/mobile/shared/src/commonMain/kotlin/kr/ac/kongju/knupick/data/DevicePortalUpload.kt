package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okio.ByteString.Companion.encodeUtf8

@Serializable
data class DevicePortalUploadReceipt(val hash: String, val syncedAt: Long, val legacy: Boolean)

interface DevicePortalUploadStore {
    fun read(server: String, student: String): DevicePortalUploadReceipt?
    fun write(server: String, student: String, receipt: DevicePortalUploadReceipt)
    fun clear(server: String, student: String)
}

internal class MemoryDevicePortalUploadStore : DevicePortalUploadStore {
    private val receipts = mutableMapOf<Pair<String, String>, DevicePortalUploadReceipt>()
    override fun read(server: String, student: String) = receipts[server to student]
    override fun write(server: String, student: String, receipt: DevicePortalUploadReceipt) {
        receipts[server to student] = receipt
    }
    override fun clear(server: String, student: String) { receipts.remove(server to student) }
}

private fun JsonElement.sortedObjectKeys(): JsonElement = when (this) {
    is JsonObject -> JsonObject(entries.sortedBy { it.key }.associate { it.key to it.value.sortedObjectKeys() })
    is JsonArray -> JsonArray(map { it.sortedObjectKeys() })
    else -> this
}

internal fun JsonObject.portalContentHash(lmsVersioned: Boolean, reportsObservedAt: Long? = null): String {
    val content = JsonObject(this - "synced_at" - "warnings").sortedObjectKeys()
    val version = if (reportsObservedAt != null) "$lmsVersioned:$reportsObservedAt" else "$lmsVersioned"
    return "$version\n$content".encodeUtf8().sha256().hex()
}
