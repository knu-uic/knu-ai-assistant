package kr.ac.kongju.knupick

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia

/** Returns Android attachment selections to the LMS page that requested them. */
internal class LmsFilePicker(private val activity: ComponentActivity) {
    private data class Selection(
        val page: WebView,
        val url: String?,
        val multiple: Boolean,
        val callback: ValueCallback<Array<Uri>>,
    )

    private var selection: Selection? = null
    private var sourceDialog: AlertDialog? = null
    private var pickerOpen = false
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = selection
        selection = null
        pickerOpen = false
        if (request != null) {
            val files = if (result.resultCode == Activity.RESULT_OK && request.page.url == request.url) {
                selectedUris(result.data, request.multiple)
            } else null
            request.callback.onReceiveValue(files)
        }
    }

    fun open(page: WebView, params: FileChooserParams, callback: ValueCallback<Array<Uri>>) {
        val multiple = params.mode == FileChooserParams.MODE_OPEN_MULTIPLE
        if (selection != null || pickerOpen || (params.mode != FileChooserParams.MODE_OPEN && !multiple)) {
            callback.onReceiveValue(null)
            return
        }
        val types = params.acceptTypes.orEmpty().flatMap { it.split(',') }.mapNotNull { value ->
            val type = value.trim().lowercase()
            if (type.startsWith('.')) MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.drop(1))
            else type.takeIf { '/' in it }
        }.distinct()
        val documents = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = types.singleOrNull() ?: "*/*"
            if (types.size > 1 && "*/*" !in types) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        }
        val mediaTypes = if (types.isEmpty() || "*/*" in types) listOf("image/*", "video/*")
        else types.filter { it.startsWith("image/") || it.startsWith("video/") }

        val request = Selection(page, page.url, multiple, callback)
        selection = request
        if (mediaTypes.isEmpty()) {
            launch(page) { documents }
            return
        }
        sourceDialog = AlertDialog.Builder(activity)
            .setTitle("첨부할 위치 선택")
            .setItems(arrayOf("갤러리", "파일")) { _, index ->
                if (selection === request) {
                    sourceDialog = null
                    launch(page) { if (index == 0) galleryIntent(mediaTypes, multiple) else documents }
                }
            }
            .setOnCancelListener { if (selection === request) cancel(page) }
            .show()
    }

    private fun galleryIntent(types: List<String>, multiple: Boolean): Intent {
        val exactType = types.singleOrNull()?.takeUnless { it.endsWith("/*") }
        val mediaType = when {
            exactType != null -> PickVisualMedia.SingleMimeType(exactType)
            types.all { it.startsWith("image/") } -> PickVisualMedia.ImageOnly
            types.all { it.startsWith("video/") } -> PickVisualMedia.VideoOnly
            else -> PickVisualMedia.ImageAndVideo
        }
        val request = PickVisualMediaRequest(mediaType)
        val intent = if (multiple) PickMultipleVisualMedia().createIntent(activity, request)
        else PickVisualMedia().createIntent(activity, request)
        if (types.size > 1) {
            if (intent.action == Intent.ACTION_OPEN_DOCUMENT) intent.type = "*/*"
            intent.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
        }
        return intent
    }

    private fun launch(page: WebView, createIntent: () -> Intent) {
        pickerOpen = true
        try {
            launcher.launch(createIntent())
        } catch (_: ActivityNotFoundException) {
            pickerOpen = false
            cancel(page)
        } catch (_: SecurityException) {
            pickerOpen = false
            cancel(page)
        }
    }

    fun cancel(page: WebView) {
        val request = selection?.takeIf { it.page === page } ?: return
        selection = null
        sourceDialog?.dismiss()
        sourceDialog = null
        request.callback.onReceiveValue(null)
    }

    private fun selectedUris(data: Intent?, multiple: Boolean): Array<Uri>? {
        val files = buildList {
            val clip = data?.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { add(it) }
            } else data?.data?.let { add(it) }
        }.filter { it.scheme == "content" }.distinct()
        return (if (multiple) files else files.take(1)).takeIf { it.isNotEmpty() }?.toTypedArray()
    }
}
