package kr.ac.kongju.knupick.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable enum class AcademicField {
    @SerialName("profile") Profile,
    @SerialName("timetable") Timetable,
    @SerialName("grade_distribution") GradeDistribution,
    @SerialName("cumulative_grades") CumulativeGrades,
    @SerialName("graduation_credits") GraduationCredits,
}

@Serializable data class AcademicObservation(
    val observed_at: Long,
    val pending: Boolean = false,
    val from_server: Boolean = false,
)

@Serializable internal data class AcademicProfile(val name: String?, val major: String?, val year: Int?)

@Serializable internal data class AcademicValues(
    val profile: AcademicProfile? = null,
    val timetable: JsonElement? = null,
    val grade_distribution: JsonObject? = null,
    val cumulative_grades: JsonObject? = null,
    val graduation_credits: JsonObject? = null,
) {
    fun value(field: AcademicField): Any? = when (field) {
        AcademicField.Profile -> profile
        AcademicField.Timetable -> timetable
        AcademicField.GradeDistribution -> grade_distribution
        AcademicField.CumulativeGrades -> cumulative_grades
        AcademicField.GraduationCredits -> graduation_credits
    }

    fun select(other: AcademicValues, fromOther: Set<AcademicField>): AcademicValues {
        fun <T> pick(field: AcademicField, current: T, alternate: T) = if (field in fromOther) alternate else current
        return AcademicValues(
            pick(AcademicField.Profile, profile, other.profile),
            pick(AcademicField.Timetable, timetable, other.timetable),
            pick(AcademicField.GradeDistribution, grade_distribution, other.grade_distribution),
            pick(AcademicField.CumulativeGrades, cumulative_grades, other.cumulative_grades),
            pick(AcademicField.GraduationCredits, graduation_credits, other.graduation_credits),
        )
    }
}

@Serializable internal data class AcademicUpload(
    val values: AcademicValues,
    val observed_at: Map<AcademicField, Long>,
)

@Serializable internal data class AcademicSnapshot(
    val values: AcademicValues,
    val observed_at: Map<AcademicField, Long>,
    val processed: Set<AcademicField> = emptySet(),
)

private fun DevicePortalData.academicValues() = AcademicValues(
    AcademicProfile(name, major, year).takeIf { name.isNotBlank() || major.isNotBlank() || year > 0 },
    timetable, grade_distribution, cumulative_grades, graduation_credits,
)

private fun DevicePortalData.withAcademicValues(
    values: AcademicValues, observations: Map<AcademicField, AcademicObservation>, profileCheckedAt: Long?,
) = copy(
    name = values.profile?.name.orEmpty(), major = values.profile?.major.orEmpty(), year = values.profile?.year ?: 0,
    timetable = values.timetable, grade_distribution = values.grade_distribution,
    cumulative_grades = values.cumulative_grades, graduation_credits = values.graduation_credits,
    academic_observations = observations, profile_checked_at = profileCheckedAt,
)

internal fun DevicePortalData.retainAcademicValues(previous: DevicePortalData): DevicePortalData {
    val incoming = academicValues()
    val saved = previous.academicValues()
    val keep = AcademicField.entries.filterTo(mutableSetOf()) { field ->
        val old = previous.academic_observations[field]?.observed_at
        val fresh = academic_observations[field]?.observed_at
        incoming.value(field) == null || (old != null && (fresh == null || old >= fresh)) ||
            (field == AcademicField.Profile && (previous.profile_checked_at ?: 0) > (profile_checked_at ?: 0))
    }
    val observations = academic_observations.filterKeys { it !in keep } + previous.academic_observations.filterKeys { it in keep }
    val checked = if (AcademicField.Profile in keep) previous.profile_checked_at else profile_checked_at
    return withAcademicValues(incoming.select(saved, keep), observations, checked)
}

internal fun DevicePortalData.missingAcademicFields(): Set<AcademicField> {
    val values = academicValues()
    return AcademicField.entries.filterTo(mutableSetOf()) { field ->
        if (field == AcademicField.Profile) {
            val observation = academic_observations[field]
            name.isBlank() || major.isBlank() || (year <= 0 && (profile_checked_at == null || observation?.from_server == true))
        } else values.value(field) == null
    }
}

internal fun DevicePortalData.staleAcademicFields(fields: Set<AcademicField>, now: Long): Set<AcademicField> {
    val missing = missingAcademicFields()
    val cutoff = now - 24 * 60 * 60 * 1000L
    return fields.filterTo(mutableSetOf()) { field ->
        val observedAt = academic_observations[field]?.observed_at ?: 0L
        field in missing || observedAt <= 0 || observedAt <= cutoff
    }
}

internal fun DevicePortalData.pendingAcademicUpload(): AcademicUpload? {
    val values = academicValues()
    val pending = academic_observations.filter { (field, observation) -> observation.pending && values.value(field) != null }
    if (pending.isEmpty()) return null
    return AcademicUpload(AcademicValues().select(values, pending.keys), pending.mapValues { it.value.observed_at })
}

internal fun DevicePortalData.reconcileAcademic(snapshot: AcademicSnapshot, sent: AcademicUpload?): DevicePortalData {
    val saved = academicValues()
    val localTimetable = saved.timetable
    val remoteTimetable = snapshot.values.timetable
    // Older servers acknowledge the same observation without the optional term metadata.
    val remoteValues = if (localTimetable?.timetableTerm() != null && remoteTimetable != null &&
        remoteTimetable.timetableTerm() == null && localTimetable.withoutTimetableTerm() == remoteTimetable &&
        academic_observations[AcademicField.Timetable]?.observed_at == snapshot.observed_at[AcademicField.Timetable]
    ) snapshot.values.copy(timetable = localTimetable) else snapshot.values
    val takeRemote = AcademicField.entries.filterTo(mutableSetOf()) { field ->
        val local = academic_observations[field]
        val remoteTime = snapshot.observed_at[field]
        val confirmed = field in snapshot.processed && sent?.observed_at?.get(field) == local?.observed_at &&
            sent?.values?.value(field) == saved.value(field)
        when {
            local?.pending == true && !confirmed -> false
            remoteValues.value(field) == null -> false
            remoteTime == null -> local == null && saved.value(field) == null
            else -> local == null || remoteTime >= local.observed_at
        }
    }
    val observations = academic_observations.filterKeys { it !in takeRemote } + takeRemote.associateWith { field ->
        val observedAt = snapshot.observed_at[field] ?: 0L
        val local = academic_observations[field]
        if (local != null && local.observed_at == observedAt && saved.value(field) == remoteValues.value(field)) {
            local.copy(pending = false)
        } else AcademicObservation(observedAt, from_server = true)
    }
    val checked = if (AcademicField.Profile in takeRemote) snapshot.observed_at[AcademicField.Profile] else profile_checked_at
    return withAcademicValues(saved.select(remoteValues, takeRemote), observations, checked)
}
