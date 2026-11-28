package kr.ac.kongju.knupick.data

import io.ktor.http.Url

internal sealed interface ChatDetailTarget {
    val actionLabel: String

    data class Notice(val id: Long) : ChatDetailTarget {
        override val actionLabel = "공지 상세 열기"
    }

    data class LmsItem(val item: LmsCourseItemTarget) : ChatDetailTarget {
        override val actionLabel = if (item.kind == LmsCourseItemKind.Learning) "강의 상세 열기" else "과제 상세 열기"
    }
}

private val lectureLink = Regex(
    """https://knulms\.kongju\.ac\.kr/courses/([1-9][0-9]*)/modules/items/([1-9][0-9]*)#knu-pick-lecture""",
)
private val noticeFragment = Regex("knu-pick-notice-([1-9][0-9]*)")

internal fun chatDetailTarget(url: String): ChatDetailTarget? {
    chatAssignmentTarget(url)?.let { return ChatDetailTarget.LmsItem(it) }
    lectureLink.matchEntire(url)?.let { match ->
        val course = match.groupValues[1].toIntOrNull() ?: return null
        val item = match.groupValues[2].toLongOrNull() ?: return null
        return ChatDetailTarget.LmsItem(LmsCourseItemTarget(course, LmsCourseItemKind.Learning, item))
    }
    val id = noticeFragment.matchEntire(url.substringAfterLast('#'))?.groupValues?.get(1)?.toLongOrNull() ?: return null
    if (!url.startsWith("https://") || url.count { it == '#' } != 1) return null
    val source = runCatching { Url(url) }.getOrNull() ?: return null
    return ChatDetailTarget.Notice(id).takeIf { source.host.isNotBlank() && source.user == null && source.password == null }
}
