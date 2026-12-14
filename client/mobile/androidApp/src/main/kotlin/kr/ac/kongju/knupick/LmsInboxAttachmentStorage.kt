package kr.ac.kongju.knupick

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@RequiresApi(Build.VERSION_CODES.Q)
internal suspend fun saveInboxAttachmentToDownloads(context: Context, file: File, mimeType: String, checkAccount: () -> Unit) =
    withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val name = MediaStore.Downloads.DISPLAY_NAME
        val pending = MediaStore.Downloads.IS_PENDING
        val values = ContentValues().apply {
            put(name, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(pending, 1)
        }
        var item: Uri? = null
        try {
            checkAccount()
            val destination = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Download folder unavailable")
            item = destination
            resolver.writeInboxFile(file, destination)
            ensureActive()
            checkAccount()
            val updated = resolver.update(destination, ContentValues().apply { put(pending, 0) }, null, null)
            if (updated != 1) throw IOException("Could not publish download")
        } catch (e: Exception) {
            item?.let { runCatching { resolver.delete(it, null, null) } }
            if (e is CancellationException) throw e
            throw IllegalArgumentException("다운로드 폴더에 첨부파일을 저장하지 못했습니다.", e)
        }
    }

internal suspend fun saveInboxAttachmentAt(context: Context, file: File, destination: Uri, checkAccount: () -> Unit) =
    withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        try {
            checkAccount()
            resolver.writeInboxFile(file, destination)
            ensureActive()
            checkAccount()
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, destination) }
            if (e is CancellationException) throw e
            throw IllegalArgumentException("선택한 위치에 첨부파일을 저장하지 못했습니다.", e)
        }
    }

private fun ContentResolver.writeInboxFile(file: File, destination: Uri) {
    val output = openOutputStream(destination, "w") ?: throw IOException("Could not open attachment destination")
    output.use { file.inputStream().use { source -> source.copyTo(it) } }
}
