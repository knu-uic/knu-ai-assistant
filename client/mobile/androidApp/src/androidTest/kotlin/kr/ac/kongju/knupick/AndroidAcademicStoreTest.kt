package kr.ac.kongju.knupick

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.ac.kongju.knupick.data.DevicePortalData
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidAcademicStoreTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun server() = "https://cache-test-${UUID.randomUUID()}.invalid"
    private fun file(server: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(server.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(context.noBackupFilesDir, "academic/$hash.enc")
    }
    private fun data() = DevicePortalData("20990001", "기기 저장 시험", "시험 학과", 1, synced_at = 1234)

    @Test fun encryptedSnapshotSurvivesStoreRecreationAndClearsOnLogout() {
        val endpoint = server()
        val store = AndroidAcademicStore(context)
        try {
            val value = data()
            store.write(endpoint, value)
            val ciphertext = file(endpoint).readBytes()
            assertFalse(String(ciphertext, Charsets.ISO_8859_1).contains(value.student_id))
            assertEquals(value, AndroidAcademicStore(context).read(endpoint, value.student_id))
            store.clear(endpoint)
            assertNull(store.read(endpoint))
        } finally { store.clear(endpoint) }
    }

    @Test fun anotherStudentAndAnotherServerCannotReadSnapshot() {
        val first = server(); val second = server()
        val store = AndroidAcademicStore(context)
        try {
            store.write(first, data())
            assertNull(store.read(first, "20999999"))
            file(first).copyTo(file(second), overwrite = true)
            assertNull(store.read(second)) // AES-GCM additional data binds the ciphertext to its KNU server.
            assertNotNull(store.read(first))
        } finally { store.clear(first); store.clear(second) }
    }

    @Test fun corruptedSnapshotCannotExposePartialAcademicData() {
        val endpoint = server(); val store = AndroidAcademicStore(context)
        try {
            store.write(endpoint, data())
            val bytes = file(endpoint).readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            file(endpoint).writeBytes(bytes)
            assertNull(store.read(endpoint))
        } finally { store.clear(endpoint) }
    }
}
