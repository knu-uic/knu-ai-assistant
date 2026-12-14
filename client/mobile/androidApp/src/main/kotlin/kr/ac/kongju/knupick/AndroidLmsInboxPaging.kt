package kr.ac.kongju.knupick

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kr.ac.kongju.knupick.data.LMS_INBOX_PAGE_SIZE

internal data class InboxScopeResult(
    val pages: List<Pair<String?, AndroidLmsReader.ParsedInboxPage>>,
    val error: Exception? = null,
)

internal suspend fun AndroidLmsReader.inboxPagesWithMeta(
    firstCursor: String?, scope: LmsInboxScope, known: Set<Long>,
): InboxScopeResult {
    val pages = mutableListOf<Pair<String?, AndroidLmsReader.ParsedInboxPage>>()
    val visited = mutableSetOf<String?>()
    val newIds = mutableSetOf<Long>()
    var cursor = firstCursor
    val error = try {
        val finished = withTimeoutOrNull(9_000L) {
            repeat(6) {
                check(visited.add(cursor)) { "학교 쪽지 목록을 이어서 조회하지 못했어요." }
                val parsed = inboxPageWithMeta(cursor, scope)
                pages += cursor to parsed
                parsed.page.entries.forEach { if (it.id !in known) newIds += it.id }
                cursor = parsed.page.nextPage
                if (cursor == null || newIds.size >= LMS_INBOX_PAGE_SIZE) return@withTimeoutOrNull true
            }
            true
        }
        if (finished == null) {
            IllegalStateException("학교 쪽지 목록 조회가 지연됐어요.")
        } else null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) { error }
    return InboxScopeResult(pages, error)
}
