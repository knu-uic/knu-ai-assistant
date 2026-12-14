package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kr.ac.kongju.knupick.data.TimetableTerm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidTimetableStoreTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun timetable(term: TimetableTerm, courses: String) = Json.parseToJsonElement(
        """[{"rows":$courses,"term":{"year":${term.year},"semester":${term.semester}}}]""",
    )

    @Test fun encryptedTimetablesSurviveReopeningAndStaySeparateByStudentAndTerm() {
        val student = UUID.randomUUID().toString()
        val otherStudent = UUID.randomUUID().toString()
        val spring = TimetableTerm(2025, 1)
        val summer = TimetableTerm(2025, 3)
        val nextSpring = TimetableTerm(2026, 1)
        val classes = timetable(spring, """[["교시","월요일"],["1교시","시험 시간표 과목"]]""")
        val empty = timetable(summer, """[["교시","월요일"]]""")
        val store = AndroidTimetableStore(context)
        try {
            store.write(student, spring, classes)
            store.write(student, summer, empty)

            val directory = AndroidTimetableStore(context)
            assertEquals(classes, directory.read(student, spring))
            assertEquals(empty, directory.read(student, summer))
            assertNull(directory.read(student, nextSpring))
            assertNull(directory.read(otherStudent, spring))

            val digest = MessageDigest.getInstance("SHA-256").digest(student.encodeToByteArray()).toHexString()
            val source = File(context.noBackupFilesDir, "timetables/$digest/2025-1.enc")
            assertFalse(source.readBytes().decodeToString().contains("시험 시간표 과목"))
            source.copyTo(File(source.parentFile, "2026-1.enc"))
            assertNull(directory.read(student, nextSpring))
            directory.clear(student)
            assertNull(store.read(student, spring))
            assertNull(store.read(student, summer))
        } finally {
            store.clear(student)
        }
    }
}
