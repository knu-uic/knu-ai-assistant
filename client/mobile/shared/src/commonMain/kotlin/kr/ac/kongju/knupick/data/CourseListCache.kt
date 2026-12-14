package kr.ac.kongju.knupick.data

import kotlinx.serialization.Serializable

@Serializable
data class CourseListObservation(val checkedAt: Long, val run: String = "", val sequence: Long = 0) {
    fun isFresh(now: Long): Boolean = checkedAt <= now && now - checkedAt < 15 * 60_000L
    fun accepts(other: CourseListObservation): Boolean = run != other.run || sequence < other.sequence
}

@Serializable
data class CourseListSnapshot<T>(val value: T, val observation: CourseListObservation)
