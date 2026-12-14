package kr.ac.kongju.knupick

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import kr.ac.kongju.knupick.data.LmsPageRequest

/** General school pages; videos are rendered directly inside the LMS screen. */
class LmsPlayerActivity : ComponentActivity() {
    companion object {
        const val COURSE_ID = "course_id"
        const val PAGE_URL = "page_url"
        const val DIRECT_PLAYER = "direct_player"
        const val TITLE = "page_title"
    }
    private val filePicker = LmsFilePicker(this)
    private var viewer: SchoolLmsPlayerView? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val id = intent.getIntExtra(COURSE_ID, 0)
        val url = intent.getStringExtra(PAGE_URL) ?: return finish()
        val request = LmsPageRequest(id, url, intent.getStringExtra(TITLE) ?: "학교 강의실",
            intent.getBooleanExtra(DIRECT_PLAYER, false))
        setResult(RESULT_OK, Intent().putExtra(COURSE_ID, id))
        viewer = SchoolLmsPlayerView(this, request, filePicker, inlineMode = false, onClosed = ::finish)
        setContentView(viewer)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (viewer?.handleBack() != true) finish() }
        })
    }
    override fun onResume() { super.onResume(); viewer?.resume() }
    override fun onPause() { viewer?.pause(); super.onPause() }
    override fun onDestroy() { viewer?.destroy(); viewer = null; super.onDestroy() }
}
