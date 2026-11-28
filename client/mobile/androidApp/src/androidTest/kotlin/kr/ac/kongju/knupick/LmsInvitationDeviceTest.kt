package kr.ac.kongju.knupick

import android.webkit.CookieManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LmsInvitationDeviceTest {
    @Test fun csrfTokenComesFromTheWebSessionCookie() {
        assertEquals("a+b/=", canvasCsrfToken("unrelated=1; _csrf_token=a%2Bb%2F%3D; another=2"))
        assertEquals("a+b", canvasCsrfToken("_csrf_token=a+b"))
        assertNull(canvasCsrfToken("unrelated=1"))
        assertNull(canvasCsrfToken("_csrf_token=%0Ainvalid"))
    }

    @Test fun pendingInvitationsCanBeReadWithoutResponding() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("check_live_course_invites") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = AndroidSessionStore(context).serverUrl
        val student = requireNotNull(AndroidAcademicStore(context).read(server)).student_id
        val invitations = AndroidPortalClient(context).courseInvitations(student)
        assertEquals(invitations.size, invitations.distinctBy { it.enrollmentId }.size)
        val csrfAvailable = withContext(Dispatchers.Main) {
            CookieManager.getInstance().getCookie("https://knulms.kongju.ac.kr/api/v1/courses")?.let(::canvasCsrfToken) != null
        }
        println("LMS invitations read: count=${invitations.size} sessionCsrf=$csrfAvailable")
        assertTrue("The school WebView session should provide the CSRF token.", csrfAvailable)
    }
}
