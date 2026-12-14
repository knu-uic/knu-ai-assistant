package kr.ac.kongju.knupick

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import java.io.File
import java.net.URI

internal object LmsAttachmentDownload {
    private const val LMS = "knulms.kongju.ac.kr"
    private const val KOOLS = "kools.kongju.ac.kr"

    private fun Uri.isSchoolPage() =
        scheme == "https" && host in setOf(LMS, KOOLS) && port in listOf(-1, 443) && userInfo == null

    fun enqueue(
        context: Context, pageUrl: String?, url: String, userAgent: String?, disposition: String?, mimeType: String?,
    ): Boolean {
        val page = Uri.parse(pageUrl.orEmpty())
        val file = Uri.parse(url)
        if (!page.isSchoolPage() || !file.isSchoolPage() || file.host != KOOLS) return false

        val declaredType = mimeType?.takeUnless { it.equals("application/octet-stream", ignoreCase = true) }
        val fileName = URLUtil.guessFileName(url, disposition, declaredType)
        return enqueueDownload(context, file, fileName, declaredType) {
            // KOOLS checks the school page's origin. Do not forward a WebView login cookie or an LTI URL.
            addRequestHeader("Referer", "https://${page.host}/")
            if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
        }
    }

    fun isInboxStorage(url: URI): Boolean {
        val host = url.host.orEmpty()
        return url.scheme == "https" && url.port in listOf(-1, 443) && url.rawUserInfo == null &&
            (host == "kr.object.gov-ncloudstorage.com" || host.endsWith(".amazonaws.com") ||
                host.endsWith(".instructure.com") || host.endsWith(".instructureusercontent.com"))
    }

    fun enqueueInboxAttachment(context: Context, url: URI, name: String, mimeType: String): Boolean {
        if (!isInboxStorage(url) || url.rawQuery.isNullOrBlank()) return false
        // The storage URL already authorizes access to this file. The download job carries no LMS credentials.
        return enqueueDownload(context, Uri.parse(url.toASCIIString()), name, mimeType)
    }

    @Synchronized
    @Suppress("DEPRECATION")
    private fun enqueueDownload(
        context: Context, file: Uri, displayName: String, declaredType: String?,
        configure: DownloadManager.Request.() -> Unit = {},
    ): Boolean {
        val fileName = displayName
            .map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }
            .joinToString("")
        val extension = fileName.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) }.orEmpty()
        val stem = fileName.removeSuffix(if (extension.isEmpty()) "" else ".$extension")
            .trim(' ', '.').take(65).ifBlank { "학교 첨부파일" }
        val suffix = if (extension.isEmpty()) "" else ".$extension"
        val type = declaredType ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())
        val publicDownloads = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val directory = if (publicDownloads) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            else context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
        val manager = context.getSystemService(DownloadManager::class.java) ?: return false
        val destination = availableName(manager, directory, stem, suffix)

        val request = DownloadManager.Request(file)
            .setTitle(destination)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .apply(configure)
        if (type != null) request.setMimeType(type)
        if (publicDownloads) request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, destination)
        else request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, destination)
        return manager.enqueue(request) > 0
    }

    private fun availableName(manager: DownloadManager, directory: File, stem: String, suffix: String): String {
        val activeNames = mutableSetOf<String>()
        val query = DownloadManager.Query().setFilterByStatus(
            DownloadManager.STATUS_PENDING or DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_PAUSED,
        )
        manager.query(query)?.use { cursor ->
            val title = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)
            while (cursor.moveToNext()) cursor.getString(title)?.let(activeNames::add)
        }
        return generateSequence(0) { it + 1 }
            .map { if (it == 0) "$stem$suffix" else "$stem ($it)$suffix" }
            .first { it !in activeNames && !directory.resolve(it).exists() }
    }
}
