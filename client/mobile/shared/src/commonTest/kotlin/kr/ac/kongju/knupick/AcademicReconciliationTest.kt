package kr.ac.kongju.knupick

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kr.ac.kongju.knupick.data.*
import kotlin.test.*

class AcademicReconciliationTest {
    private fun value(text: String) = buildJsonObject { put("value", text) }
    private fun stored(credits: String, stamp: Long, pending: Boolean = true) = DevicePortalData(
        "20990001", "시험 학생", "시험 학과", 1, graduation_credits = value(credits), synced_at = stamp,
        academic_observations = mapOf(AcademicField.GraduationCredits to AcademicObservation(stamp, pending)),
    )

    @Test fun offlineObservationSurvivesStorageAndLocalEditsWhileAnUploadIsInFlight() {
        val saved = DevicePortalCodec.decode(DevicePortalCodec.encode(stored("offline", 100)))
        val sent = assertNotNull(saved.pendingAcademicUpload())
        assertEquals(mapOf(AcademicField.GraduationCredits to 100L), sent.observed_at)
        val newer = stored("newer", 200).mergeAcademicSync(saved)
        val accepted = AcademicSnapshot(sent.values, sent.observed_at, sent.observed_at.keys)
        val reconciled = newer.reconcileAcademic(accepted, sent)
        assertEquals(value("newer"), reconciled.graduation_credits)
        assertEquals(200L, reconciled.pendingAcademicUpload()?.observed_at?.get(AcademicField.GraduationCredits))
    }

    @Test fun serverWinsAnEqualTimeConflictAndOtherFieldsMergeIndependently() {
        val saved = stored("phone", 100).copy(timetable = value("phone timetable"),
            academic_observations = mapOf(
                AcademicField.GraduationCredits to AcademicObservation(100, pending = true),
                AcademicField.Timetable to AcademicObservation(300),
            ))
        val sent = assertNotNull(saved.pendingAcademicUpload())
        val snapshot = AcademicSnapshot(
            AcademicValues(graduation_credits = value("server"), timetable = value("older timetable")),
            mapOf(AcademicField.GraduationCredits to 100, AcademicField.Timetable to 200),
            setOf(AcademicField.GraduationCredits),
        )
        val reconciled = saved.reconcileAcademic(snapshot, sent)
        assertEquals(value("server"), reconciled.graduation_credits)
        assertEquals(value("phone timetable"), reconciled.timetable)
        assertNull(reconciled.pendingAcademicUpload())
    }

    @Test fun olderServerAcknowledgesTheTimetableWithoutRemovingItsLocalTerm() {
        val withTerm = Json.parseToJsonElement("""[{"rows":[["교시"]],"term":{"year":2026,"semester":2}}]""")
        val withoutTerm = withTerm.withoutTimetableTerm()
        val saved = stored("credits", 100, pending = false).copy(
            timetable = withTerm,
            academic_observations = mapOf(AcademicField.Timetable to AcademicObservation(100, pending = true)),
        )
        val sent = assertNotNull(saved.pendingAcademicUpload())
        val server = AcademicSnapshot(AcademicValues(timetable = withoutTerm), sent.observed_at, sent.observed_at.keys)

        val accepted = saved.reconcileAcademic(server, sent)
        assertEquals(TimetableTerm(2026, 2), accepted.timetable.timetableTerm())
        assertNull(accepted.pendingAcademicUpload())
        val newerServer = server.copy(observed_at = mapOf(AcademicField.Timetable to 200))
        assertEquals(withoutTerm, accepted.reconcileAcademic(newerServer, null).timetable)
    }

    @Test fun replayingAnOlderLocalCollectionDoesNotRequeueAnAcknowledgedField() {
        val accepted = stored("accepted", 200, pending = false)
        val replay = stored("previous", 100).mergeAcademicSync(accepted)
        assertEquals(accepted.graduation_credits, replay.graduation_credits)
        assertNull(replay.pendingAcademicUpload())
    }
}
