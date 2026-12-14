package kr.ac.kongju.knupick

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.WebResourceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.ac.kongju.knupick.data.PortalReportFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal const val REPORT_MAX_BYTES = 30_720_000L

internal fun ContentResolver.selectedDocument(uri: Uri): PortalReportFile {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "기기의 파일을 선택해주세요." }
    return query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { data ->
        check(data.moveToFirst()) { "선택한 파일을 열 수 없습니다." }
        val name = data.getString(data.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        require(name != null && name.isNotBlank() && name.none { it in "/\\" || it.isISOControl() }) { "학교에 제출할 수 있는 파일명이 아닙니다." }
        val sizeIndex = data.getColumnIndex(OpenableColumns.SIZE)
        val size = if (sizeIndex >= 0 && !data.isNull(sizeIndex)) data.getLong(sizeIndex).takeIf { it >= 0 } else null
        PortalReportFile(uri.toString(), name, size)
    } ?: error("선택한 파일 정보를 읽지 못했습니다.")
}

internal fun ContentResolver.reportFile(uri: Uri): PortalReportFile = selectedDocument(uri).also {
    require('=' !in it.name) { "학교에 제출할 수 있는 파일명이 아닙니다." }
    require(it.size == null || it.size in 1..REPORT_MAX_BYTES) { "파일이 비어 있거나 학교의 제출 용량 제한을 넘었습니다." }
}

/** Provides one file to the verified school page through this WebView only. */
internal class PortalReportTransfer private constructor(
    val name: String, val type: String, internal val bytes: ByteArray,
) {
    val path = uploadPrefix + UUID.randomUUID().toString().replace("-", "")
    val size: Int get() = bytes.size
    private val opened = AtomicBoolean(false)

    fun serve(url: Uri, method: String, mainFrame: Boolean, beforeDispatch: () -> Boolean): WebResourceResponse? {
        if (url.path != path) return null
        if (url.scheme != "https" || url.host != "knuis-s.kongju.ac.kr" || url.port !in listOf(-1, 443) ||
            url.userInfo != null || url.query != null || mainFrame || method != "GET" || !opened.compareAndSet(false, true) ||
            !runCatching(beforeDispatch).getOrDefault(false)) {
            return unavailable()
        }
        return WebResourceResponse("application/octet-stream", null, 200, "OK",
            mapOf("Cache-Control" to "no-store", "X-KNU-PICK-Local-File" to "1", "X-Content-Type-Options" to "nosniff",
                "Content-Length" to size.toString()), ByteArrayInputStream(bytes))
    }

    companion object {
        private const val uploadPrefix = "/View/HAKSA/HE/HECV/__knupick_report_"

        private fun unavailable() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
            mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))

        fun guardInactivePath(url: Uri): WebResourceResponse? =
            if (url.path?.startsWith(uploadPrefix) == true) unavailable() else null

        suspend fun read(resolver: ContentResolver, selected: PortalReportFile): PortalReportTransfer = withContext(Dispatchers.IO) {
            val uri = Uri.parse(selected.uri)
            val file = resolver.reportFile(uri)
            require(file.name == selected.name && (file.size == null || selected.size == null || file.size == selected.size)) {
                "선택한 파일이 변경되었습니다. 다시 선택해주세요."
            }
            val bytes = resolver.openInputStream(uri)?.use { stream ->
                val content = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var count = stream.read(buffer)
                while (count >= 0) {
                    require(content.size() + count <= REPORT_MAX_BYTES) { "학교의 제출 용량 제한을 넘었습니다." }
                    content.write(buffer, 0, count)
                    count = stream.read(buffer)
                }
                content.toByteArray()
            } ?: error("선택한 파일을 읽지 못했습니다.")
            require(bytes.isNotEmpty() && (file.size == null || file.size == bytes.size.toLong())) {
                "선택한 파일이 비어 있거나 변경되었습니다."
            }
            PortalReportTransfer(file.name, resolver.getType(uri) ?: "application/octet-stream", bytes)
        }
    }
}
