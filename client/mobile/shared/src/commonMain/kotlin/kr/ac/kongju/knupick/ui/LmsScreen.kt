package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.LmsRefreshTarget
import kr.ac.kongju.knupick.data.LmsCourseItemKind
import kr.ac.kongju.knupick.data.LmsCourseItemTarget
import kr.ac.kongju.knupick.data.LmsLearningModule
import kr.ac.kongju.knupick.data.LmsInboxUnreadSummary
import kr.ac.kongju.knupick.data.LmsTask
import kr.ac.kongju.knupick.data.LmsPageRequest
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalBoardActions
import kr.ac.kongju.knupick.data.PortalBoardDraft
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardRequest
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.PortalReportFile
import kr.ac.kongju.knupick.data.PortalQuestionReply
import kr.ac.kongju.knupick.data.PortalPostOperation
import kr.ac.kongju.knupick.data.announcementDetailUrl
import kr.ac.kongju.knupick.data.assignmentDetailUrl
import kr.ac.kongju.knupick.data.learningDetailUrl
import kr.ac.kongju.knupick.data.writeAction
import kr.ac.kongju.knupick.data.linkedCourseId
import kr.ac.kongju.knupick.data.pageRequest
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.CancellationException

private data class LmsSelection(
    val page: LmsPageRequest, val sectionTitle: String?, val section: LmsCourseSection = LmsCourseSection.Weekly,
)

internal data class LmsCourseItem(
    val page: LmsPageRequest, val listIndex: Int, val moduleId: String? = null, val moduleTitle: String? = null,
)

internal fun weeklyModulesForDisplay(modules: List<LmsLearningModule>): List<LmsLearningModule> =
    modules.asReversed()

internal fun defaultExpandedWeeklyModuleId(modules: List<LmsLearningModule>): String? {
    val ordered = weeklyModulesForDisplay(modules)
    return ordered.firstOrNull { !it.locked && it.items.isNotEmpty() }?.id
        ?: ordered.firstOrNull { !it.locked }?.id
        ?: ordered.firstOrNull()?.id
}

internal fun AppState.findCourseItem(courseId: Int, section: LmsCourseSection, itemId: Long): LmsCourseItem? {
    when (section) {
        LmsCourseSection.Announcements -> {
            val notices = lmsCourseAnnouncements[courseId].orEmpty()
            val index = notices.indexOfFirst { it.id == itemId }
            val notice = notices.getOrNull(index) ?: return null
            return LmsCourseItem(LmsPageRequest(courseId, notice.url, notice.title), index)
        }
        LmsCourseSection.Assignments -> {
            var groupIndex = 0
            for (group in lmsAssignmentGroups[courseId].orEmpty()) {
                val index = group.assignments.indexOfFirst { it.id == itemId }
                val assignment = group.assignments.getOrNull(index)
                if (assignment != null) {
                    return LmsCourseItem(assignment.pageRequest(courseId), groupIndex + 1 + index)
                }
                groupIndex += 1 + group.assignments.size
            }
            return null
        }
        LmsCourseSection.Weekly -> {
            val modules = lmsCourseContents[courseId]?.modules?.let(::weeklyModulesForDisplay).orEmpty()
            for ((index, module) in modules.withIndex()) {
                if (module.locked) continue
                val page = module.items.firstOrNull { it.id == itemId.toString() }?.pageRequest(courseId) ?: continue
                return LmsCourseItem(page, index, module.id, module.title)
            }
            return null
        }
        LmsCourseSection.PortalBoards -> return null
    }
}

@Composable
internal fun LmsScreen(state: AppState, controller: AppController, openUrl: (String) -> Unit,
    openLmsPage: ((LmsPageRequest) -> Unit)? = null,
    inlinePlayer: (@Composable (LmsPageRequest, Modifier, () -> Unit) -> Unit)? = null, allowBack: Boolean = true,
    portalBoardActions: PortalBoardActions? = null, chooseAssignmentFile: (suspend () -> PortalReportFile?)? = null) {
    var courseId by rememberSaveable { mutableStateOf<Int?>(null) }
    var todoCourseIds by rememberSaveable(state.profile?.student_id, controller.serverUrl) { mutableStateOf(emptyList<Int>()) }
    var showInvitations by rememberSaveable(state.profile?.student_id, controller.serverUrl) { mutableStateOf(false) }
    var selection by remember(state.profile?.student_id, controller.serverUrl) { mutableStateOf<LmsSelection?>(null) }
    var assignmentSubmission by remember(selection) { mutableStateOf<LmsPageRequest?>(null) }
    var assignmentQuiz by remember(selection) { mutableStateOf<Long?>(null) }
    var assignmentDetailReload by remember(selection) { mutableIntStateOf(0) }
    var openedFromTaskFeed by rememberSaveable { mutableStateOf(false) }
    var focusedItemId by rememberSaveable { mutableStateOf<Long?>(null) }
    var openFocusedItem by rememberSaveable { mutableStateOf(false) }
    var courseSection by rememberSaveable { mutableStateOf(LmsCourseSection.Weekly) }
    var portalCategory by rememberSaveable(courseId) { mutableStateOf(PortalBoardCategory.Board) }
    var portalPost by remember(courseId, courseSection, portalCategory, state.profile?.student_id) {
        mutableStateOf<PortalBoardPost?>(null)
    }
    var composeBoard by rememberSaveable(courseId, state.profile?.student_id) { mutableStateOf<PortalBoardAction?>(null) }
    var editPostId by rememberSaveable(courseId, state.profile?.student_id) { mutableStateOf<String?>(null) }
    var removePost by remember(courseId, portalCategory, state.profile?.student_id) { mutableStateOf<PortalBoardDraft?>(null) }
    var reportId by rememberSaveable(courseId, state.profile?.student_id) { mutableStateOf<String?>(null) }
    val boardJobs = portalBoardActions?.status?.collectAsState()?.value.orEmpty()
    val taskListState = rememberLazyListState()
    val courseListState = key(courseId, courseSection) { rememberLazyListState() }
    var expanded by rememberSaveable(courseId) { mutableStateOf(emptyList<String>()) }
    val course = state.courses.firstOrNull { it.course_id == courseId }
    val content = courseId?.let { state.lmsCourseContents[it] }
    val courseBoards = courseId?.let { state.portalBoards?.courses?.get(it) }
    val writeAction = portalCategory.writeAction
    val showPortalBoards = courseBoards != null || (controller.devicePortalAvailable && !course?.term.isNullOrBlank())
    val student = state.profile?.student_id
    val server = controller.serverUrl
    var unreadInbox by remember(student, server) { mutableStateOf<LmsInboxUnreadSummary?>(null) }
    LaunchedEffect(student, server, state.lmsInboxCacheRevision, state.lmsInboxRefreshing) {
        if (student != null && controller.devicePortalAvailable && !state.lmsInboxRefreshing) {
            try {
                unreadInbox = controller.cachedLmsInboxUnread()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A cache read failure should leave the previous badge visible.
            }
        }
    }
    LaunchedEffect(state.lmsTab, courseId, state.profile?.student_id, state.courses.isNotEmpty()) {
        if (state.lmsTab == "courses" && courseId == null) controller.loadLmsInvitations()
    }
    LaunchedEffect(state.lmsTab, courseId, state.profile?.student_id, controller.serverUrl) {
        if (state.lmsTab == "tasks" || courseId == null) controller.refreshLmsFavorites()
    }
    if (showInvitations) {
        LmsCourseInvitationsDialog(
            state.lmsInvitations, controller::loadLmsInvitations, controller::respondToLmsInvitation,
            onDismiss = { showInvitations = false },
        )
    }
    if (course != null && portalBoardActions != null) {
        composeBoard?.let { action ->
            val post = editPostId?.let { id -> courseBoards?.get(action.category)?.firstOrNull { it.id == id } }
            if (editPostId == null || post != null) {
                PortalBoardEditor(course, action, post, portalBoardActions::chooseFile, send = { draft ->
                    portalBoardActions.send(draft)
                    if (draft.request.itemId == null) courseListState.requestScrollToItem(0)
                }, onRemoveAttachment = post?.takeIf { it.attachment.isNotBlank() }?.let { attached ->
                    {
                        val request = PortalBoardRequest(course.course_id, action, attached.id)
                        removePost = PortalBoardDraft(request, attached.title, attached.body, PortalPostOperation.RemoveAttachment)
                        composeBoard = null
                        editPostId = null
                    }
                }, onDismiss = { composeBoard = null; editPostId = null })
            }
        }
        courseBoards?.get(PortalBoardCategory.Reports)?.firstOrNull { it.id == reportId }?.let { report ->
            PortalReportDialog(course.course_id, report, portalBoardActions, onDismiss = { reportId = null })
        }
    }
    LaunchedEffect(showPortalBoards, courseSection) {
        if (!showPortalBoards && courseSection == LmsCourseSection.PortalBoards) courseSection = LmsCourseSection.Weekly
    }
    LaunchedEffect(course?.course_id, course?.term, state.profile?.student_id, state.lmsTab, courseSection, portalCategory) {
        if (state.lmsTab == "courses" && course != null) {
            when (courseSection) {
                LmsCourseSection.Announcements -> controller.loadLmsAnnouncements(course.course_id)
                LmsCourseSection.PortalBoards -> if (showPortalBoards) {
                    controller.refreshLmsBoard(course.course_id, portalCategory, refresh = false)
                }
                LmsCourseSection.Weekly -> if (!(openFocusedItem && focusedItemId != null)) {
                    controller.loadLmsCourse(course.course_id)
                }
                LmsCourseSection.Assignments -> controller.loadLmsAssignments(course.course_id)
            }
        }
    }
    val defaultExpandedModuleId = remember(content?.modules) {
        content?.modules?.let(::defaultExpandedWeeklyModuleId)
    }
    LaunchedEffect(courseId, defaultExpandedModuleId) {
        if (expanded.isEmpty() && defaultExpandedModuleId != null) {
            expanded = listOf(defaultExpandedModuleId)
        }
    }
    fun usesNativeAssignment(candidate: LmsSelection) =
        controller.devicePortalAvailable && candidate.section == LmsCourseSection.Assignments && candidate.page.itemId != null

    fun closeAssignmentSubmission() {
        assignmentSubmission = null
        assignmentQuiz = null
        assignmentDetailReload++
    }

    fun closePreview() {
        val previous = selection ?: return
        selection = null
        val itemId = previous.page.itemId ?: return
        if (previous.section == LmsCourseSection.Assignments) {
            if (assignmentSubmission != null || !usesNativeAssignment(previous)) {
                controller.refreshLmsAssignmentStatus(previous.page.courseId, itemId)
            }
        } else if (previous.page.isVideo) {
            controller.refreshLmsVideoStatus(previous.page.courseId, itemId)
        }
    }
    fun backToCourses() {
        closePreview()
        courseId = null
        courseSection = LmsCourseSection.Weekly
        openedFromTaskFeed = false
        focusedItemId = null
        openFocusedItem = false
    }
    fun selectLmsTab(tab: String) {
        if (tab == "courses") backToCourses()
        controller.selectLmsTab(tab)
    }
    fun selectCourseSection(section: LmsCourseSection) {
        if (courseSection == section) return
        closePreview()
        focusedItemId = null
        openFocusedItem = false
        courseSection = section
    }
    val showingConversation = state.lmsTab == "inbox" && state.requestedLmsConversation != null
    val hasLmsBack = state.lmsTab != "courses" || courseId != null
    fun backFromLms() {
        when {
            showingConversation -> controller.openLmsInbox()
            state.lmsTab != "courses" -> selectLmsTab("courses")
            assignmentSubmission != null || assignmentQuiz != null -> closeAssignmentSubmission()
            selection != null -> closePreview()
            else -> {
                val returnToTasks = openedFromTaskFeed
                backToCourses()
                if (returnToTasks) controller.selectLmsTab("tasks")
            }
        }
    }
    NavigationBackHandler(state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = allowBack && hasLmsBack && !showingConversation,
        onBackCompleted = ::backFromLms)

    fun openPage(request: LmsPageRequest) {
        if (openLmsPage != null) openLmsPage(request) else openUrl(request.url)
    }

    fun openPreview(sectionTitle: String?, request: LmsPageRequest, section: LmsCourseSection = LmsCourseSection.Weekly) {
        openFocusedItem = false
        val next = LmsSelection(request, sectionTitle, section)
        if (inlinePlayer == null && !usesNativeAssignment(next)) {
            openPage(request)
            return
        }
        courseId = request.courseId
        courseSection = section
        controller.selectLmsTab("courses")
        selection = next
    }

    fun openCourseItem(target: LmsCourseItemTarget) {
        val alreadyInAnnouncements = state.lmsTab == "courses" && courseId == target.courseId &&
            courseSection == LmsCourseSection.Announcements
        closePreview()
        courseId = target.courseId
        courseSection = when (target.kind) {
            LmsCourseItemKind.Announcement -> LmsCourseSection.Announcements
            LmsCourseItemKind.Assignment -> LmsCourseSection.Assignments
            LmsCourseItemKind.Learning -> LmsCourseSection.Weekly
        }
        focusedItemId = target.itemId
        openFocusedItem = target.itemId != null
        openedFromTaskFeed = true
        controller.selectLmsTab("courses")
        val announcementUrl = target.announcementDetailUrl()
        if (announcementUrl != null) {
            val page = target.itemId?.let { state.findCourseItem(target.courseId, courseSection, it)?.page }
                ?: LmsPageRequest(target.courseId, announcementUrl, "공지 상세")
            openPreview(page.title, page, LmsCourseSection.Announcements)
            // Entering the announcements section refreshes it. A second alert in the same section must also refresh.
            if (alreadyInAnnouncements) controller.loadLmsAnnouncements(target.courseId, refresh = true)
            return
        }
        val assignmentUrl = target.assignmentDetailUrl()
        if (assignmentUrl != null) {
            val page = target.itemId?.let { state.findCourseItem(target.courseId, courseSection, it)?.page }
                ?: LmsPageRequest(target.courseId, assignmentUrl, "과제 상세", itemId = target.itemId)
            openPreview(page.title, page, LmsCourseSection.Assignments)
        }
        val learningUrl = target.learningDetailUrl()
        if (target.openDirectly && learningUrl != null) {
            val item = target.itemId?.let { state.findCourseItem(target.courseId, courseSection, it) }
            val page = item?.page ?: LmsPageRequest(target.courseId, learningUrl, "강의 상세", directPlayer = true,
                isVideo = true, itemId = target.itemId)
            openPreview(item?.moduleTitle ?: page.title, page, LmsCourseSection.Weekly)
            return
        }
        if (target.kind == LmsCourseItemKind.Learning && target.itemId != null &&
            LmsRefreshTarget.Weekly(target.courseId) !in controller.state.value.lmsRefreshStages) {
            controller.loadLmsCourse(target.courseId, refresh = true)
        }
    }

    LaunchedEffect(state.requestedLmsItem) {
        val target = state.requestedLmsItem ?: return@LaunchedEffect
        controller.consumeLmsItemRequest(target)
        if (state.courses.any { it.course_id == target.courseId }) openCourseItem(target)
        else controller.selectLmsTab("tasks")
    }

    var missingPortalPost by remember { mutableStateOf(false) }
    LaunchedEffect(state.requestedPortalPost, state.courses, state.portalBoards, courseId, courseSection, portalCategory) {
        val target = state.requestedPortalPost ?: return@LaunchedEffect
        val article = state.portalBoards?.post(target)
        if (article == null || state.courses.none { it.course_id == target.courseId }) {
            missingPortalPost = true
            controller.consumePortalPostRequest(target)
        } else if (courseId != target.courseId || courseSection != LmsCourseSection.PortalBoards) {
            closePreview()
            focusedItemId = null
            openFocusedItem = false
            openedFromTaskFeed = false
            showInvitations = false
            courseId = target.courseId
            courseSection = LmsCourseSection.PortalBoards
        } else if (portalCategory != target.category) {
            portalCategory = target.category
            courseListState.requestScrollToItem(0)
        } else {
            composeBoard = null
            editPostId = null
            removePost = null
            reportId = null
            portalPost = article
            controller.consumePortalPostRequest(target)
        }
    }
    if (missingPortalPost) AlertDialog(
        onDismissRequest = { missingPortalPost = false },
        title = { Text("포털 게시글을 열 수 없습니다") },
        text = { Text("삭제되었거나 현재 학기의 자료가 아닙니다.") },
        confirmButton = { TextButton(onClick = { missingPortalPost = false }) { Text("닫기") } },
    )

    fun openTask(task: LmsTask, target: LmsCourseItemTarget?) {
        if (target != null) {
            openCourseItem(target)
            return
        }
        val url = task.url ?: return
        val id = task.linkedCourseId()
        if (id == null) {
            openUrl(url)
            return
        }
        val isLecture = task.task_type == "lecture"
        val request = LmsPageRequest(id, url, task.title, isLecture, isLecture)
        if (isLecture && state.courses.any { it.course_id == id }) openPreview(null, request)
        else openPage(request)
    }

    val focusedItem = focusedItemId?.let { itemId ->
        course?.let { state.findCourseItem(it.course_id, courseSection, itemId) }
    }
    val courseRefreshTarget = courseId?.let { id ->
        when (courseSection) {
            LmsCourseSection.Announcements -> LmsRefreshTarget.Announcements(id)
            LmsCourseSection.Assignments -> LmsRefreshTarget.Assignments(id)
            LmsCourseSection.Weekly -> LmsRefreshTarget.Weekly(id)
            LmsCourseSection.PortalBoards -> LmsRefreshTarget.Board(id, portalCategory)
        }
    }
    val refreshTarget = when {
        state.lmsTab == "tasks" -> LmsRefreshTarget.Todo
        course != null && courseRefreshTarget != null -> courseRefreshTarget
        else -> LmsRefreshTarget.Courses
    }
    val sectionError = courseRefreshTarget?.let { state.lmsRefreshErrors[it] }
    val loadingFocusedCourse = courseRefreshTarget in state.lmsRefreshStages
    val leadingRows = (if (state.backgroundLmsIssue != null) 1 else 0) +
        (if (sectionError != null) 1 else 0)
    LaunchedEffect(state.lmsTab, focusedItem, openFocusedItem, selection, loadingFocusedCourse, leadingRows) {
        if (state.lmsTab != "courses" || focusedItem == null || selection != null || loadingFocusedCourse) return@LaunchedEffect
        if (openFocusedItem && (inlinePlayer != null || courseSection == LmsCourseSection.Weekly)) {
            focusedItem.moduleId?.let { expanded = (expanded + it).distinct() }
            openPreview(focusedItem.moduleTitle ?: focusedItem.page.title, focusedItem.page, courseSection)
        } else {
            val index = focusedItem.listIndex
            courseListState.scrollToItem(if (index <= 1) 0 else leadingRows + index)
        }
    }

    LaunchedEffect(state.lmsTab) {
        if (state.lmsTab != "courses") closePreview()
    }
    val currentPage = selection?.takeIf { it.sectionTitle != null && it.page.courseId == course?.course_id }
    val assignment = currentPage?.takeIf(::usesNativeAssignment)
    val weeklyTarget = courseId?.let { LmsRefreshTarget.Weekly(it) }
    val weeklyLoading = weeklyTarget != null && weeklyTarget in state.lmsRefreshStages
    val weeklyError = weeklyTarget?.let { state.lmsRefreshErrors[it] }
    LaunchedEffect(selection, content, weeklyLoading, weeklyError) {
        val pending = selection?.takeIf { it.sectionTitle == null }?.page ?: return@LaunchedEffect
        val url = pending.url.substringBefore('?').substringBefore('#').trimEnd('/')
        content?.modules?.forEach { module ->
            val item = module.items.firstOrNull { it.url == url && !it.locked }
            if (item != null) {
                expanded = (expanded + module.id).distinct()
                selection = LmsSelection(pending.copy(url = url, title = item.title, directPlayer = item.externalTool,
                    isVideo = item.kind == "video", itemId = item.id.toLongOrNull()), module.title)
                return@LaunchedEffect
            }
        }
        if (LmsRefreshTarget.Weekly(pending.courseId) !in state.lmsRefreshStages &&
            (content != null || LmsRefreshTarget.Weekly(pending.courseId) in state.lmsRefreshErrors)) {
            selection = null
            openPage(pending)
        }
    }

    removePost?.let { draft ->
        val attachmentOnly = draft.operation == PortalPostOperation.RemoveAttachment
        val actionText = if (attachmentOnly) "첨부 삭제" else "글 삭제"
        AlertDialog(
            onDismissRequest = { removePost = null },
            title = { Text(actionText) },
            text = { Text(if (attachmentOnly) "‘${draft.title}’의 첨부파일을 학교 포털에서 삭제할까요?"
                else "‘${draft.title}’ 글을 학교 포털에서 삭제할까요?") },
            confirmButton = {
                TextButton(onClick = {
                    removePost = null
                    portalBoardActions?.send(draft)
                }) {
                    Text(actionText, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { removePost = null }) { Text("취소") } },
        )
    }
    val inboxSelected = state.lmsTab == "inbox" && controller.devicePortalAvailable
    val refreshStage = if (inboxSelected) {
        when {
            state.lmsInboxRefreshing -> "쪽지 가져오는 중…"
            state.lmsInboxBackgroundRefreshing -> "쪽지함 갱신 중…"
            else -> null
        }
    } else state.lmsRefreshStages[refreshTarget].takeUnless {
        currentPage?.section == LmsCourseSection.Announcements
    }
    val refreshError = state.lmsRefreshErrors[refreshTarget]
    val emptyCourseContent = when (refreshTarget) {
        LmsRefreshTarget.Courses -> state.courses.isEmpty()
        LmsRefreshTarget.Todo -> false // The task list also considers filtered and personal tasks.
        is LmsRefreshTarget.Weekly -> content?.modules.isNullOrEmpty()
        is LmsRefreshTarget.Assignments -> state.lmsAssignmentGroups[refreshTarget.courseId].orEmpty()
            .all { it.assignments.isEmpty() }
        is LmsRefreshTarget.Announcements -> state.lmsCourseAnnouncements[refreshTarget.courseId].isNullOrEmpty()
        is LmsRefreshTarget.Board -> courseBoards?.get(refreshTarget.category).isNullOrEmpty()
    }
    val loadingEmpty = currentPage == null && emptyCourseContent && state.lmsContentLoading(refreshTarget)
    val loadingLabel = when (refreshTarget) {
        LmsRefreshTarget.Courses -> "강의 가져오는 중.."
        LmsRefreshTarget.Todo -> "할 일 가져오는 중.."
        is LmsRefreshTarget.Weekly -> "주차별 학습 가져오는 중.."
        is LmsRefreshTarget.Assignments -> "과제 가져오는 중.."
        is LmsRefreshTarget.Announcements -> "과목 공지 가져오는 중.."
        is LmsRefreshTarget.Board -> "${refreshTarget.category.label} 가져오는 중.."
    }
    RefreshablePage(
        refreshKey = refreshTarget,
        enabled = state.lmsTab != "inbox" && state.canRefreshSchoolData() && selection == null,
        refreshing = state.lmsPullRefreshBusy(refreshTarget, controller.devicePortalAvailable),
        pullFromStaticContent = true,
        loadingEmptyContent = state.lmsTab != "inbox" && loadingEmpty,
        loadingLabel = loadingLabel,
        onRefresh = {
            val selectedTodoCourses = todoCourseIds
            controller.requestPullRefresh(
                refreshTarget,
                refreshing = { it.lmsPullRefreshBusy(refreshTarget, controller.devicePortalAvailable) },
            ) {
                when (refreshTarget) {
                    LmsRefreshTarget.Courses -> controller.refreshLmsCourses()
                    LmsRefreshTarget.Todo -> controller.refreshLmsTodo(selectedTodoCourses)
                    is LmsRefreshTarget.Weekly -> controller.loadLmsCourse(refreshTarget.courseId, refresh = true)
                    is LmsRefreshTarget.Assignments -> controller.loadLmsAssignments(refreshTarget.courseId, refresh = true)
                    is LmsRefreshTarget.Announcements -> controller.loadLmsAnnouncements(refreshTarget.courseId, refresh = true)
                    is LmsRefreshTarget.Board -> controller.refreshLmsBoard(refreshTarget.courseId, refreshTarget.category)
                }
            }
        },
        header = {
            Column(Modifier.fillMaxWidth()) {
                val title = when (state.lmsTab) {
                    "tasks" -> "할 일 목록"
                    "inbox" -> "쪽지함"
                    else -> "강의"
                }
                val backDescription = when {
                    showingConversation -> "쪽지함으로 돌아가기"
                    (assignmentSubmission != null || assignmentQuiz != null) && state.lmsTab == "courses" -> "과제 상세로 돌아가기"
                    assignment != null && state.lmsTab == "courses" -> "과제 목록으로 돌아가기"
                    selection != null && state.lmsTab == "courses" -> "강의 상세로 돌아가기"
                    openedFromTaskFeed && state.lmsTab == "courses" -> "할 일 목록으로 돌아가기"
                    else -> "강의 목록으로 돌아가기"
                }
                PageTitle(title, syncState = state, refreshStage = refreshStage, schoolSyncKind = "lms",
                    onBack = ::backFromLms.takeIf { hasLmsBack }, backDescription = backDescription) {
                    LmsHeaderButton("할 일 목록", LmsTodoIcon, state.lmsTab == "tasks") { selectLmsTab("tasks") }
                    if (controller.devicePortalAvailable) {
                        LmsHeaderButton("쪽지함", LmsInboxIcon, inboxSelected, unread = unreadInbox) {
                            if (showingConversation) controller.openLmsInbox() else selectLmsTab("inbox")
                        }
                    }
                }
                if (state.lmsTab == "courses" && course != null) {
                    Column(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)) {
                        LmsCourseHeading(course.course_name, courseSection, ::selectCourseSection,
                            showPortalBoards = showPortalBoards)
                        if (courseSection == LmsCourseSection.PortalBoards && showPortalBoards) {
                            Spacer(Modifier.height(6.dp))
                            PortalBoardCategories(portalCategory) { category ->
                                if (portalCategory != category) {
                                    portalCategory = category
                                    courseListState.requestScrollToItem(0)
                                }
                            }
                        }
                    }
                }
            }
        },
    ) {
        if (state.lmsTab == "courses" && assignment != null) {
            val request = assignment.page
            val itemId = requireNotNull(request.itemId)
            val summary = state.lmsAssignmentGroups[request.courseId].orEmpty().asSequence()
                .flatMap { it.assignments.asSequence() }.firstOrNull { it.id == itemId }
            key(student, server, request.courseId, itemId) {
                val submission = assignmentSubmission
                val quiz = assignmentQuiz
                if (quiz != null) {
                    LmsClassicQuizScreen(request.courseId, itemId, quiz, request.title, controller,
                        openLink = openUrl, openSchoolQuiz = { openUrl("https://knulms.kongju.ac.kr/courses/${request.courseId}/quizzes/$quiz") },
                        modifier = Modifier.fillMaxWidth().weight(1f))
                } else LmsAssignmentDetailScreen(
                    request, summary, controller, assignmentDetailReload, openUrl,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    chooseAssignmentFile = chooseAssignmentFile,
                    openSubmission = { page ->
                        if (inlinePlayer != null) assignmentSubmission = page else openPage(page)
                    },
                    openClassicQuiz = { assignmentQuiz = it },
                    submissionContent = if (submission != null && inlinePlayer != null) {
                        {
                            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                                inlinePlayer(submission, Modifier.fillMaxWidth(), ::closeAssignmentSubmission)
                            }
                        }
                    } else null,
                )
            }
        } else if (state.lmsTab == "courses" && course != null && currentPage?.sectionTitle != null && inlinePlayer != null) {
            key(currentPage) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(currentPage.sectionTitle, Modifier.weight(1f), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        IconButton(
                            onClick = ::closePreview,
                            modifier = Modifier.semantics { contentDescription = "학교 페이지 닫기" }
                        ) { PickIcon(6, Modifier.size(20.dp)) }
                    }
                    HorizontalDivider(color = Soft)
                    inlinePlayer(currentPage.page, Modifier.fillMaxWidth(), ::closePreview)
                }
            }
        } else if (state.lmsTab == "courses" && course != null && showPortalBoards && courseSection == LmsCourseSection.PortalBoards) {
            Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp)) {
                portalPost?.let { post ->
                    val article = courseBoards?.get(portalCategory)?.firstOrNull { it.id == post.id } ?: post
                    val boards = state.portalBoards
                    val loadReplies: (suspend () -> List<PortalQuestionReply>?)? =
                        if (portalCategory == PortalBoardCategory.Questions && article.can_edit == true &&
                            article.answer_count != 0 && portalBoardActions != null && boards != null) {
                            val target = PortalBoardTarget(boards.year, boards.semester, course.course_id, portalCategory, article.id)
                            suspend { portalBoardActions.loadQuestionReplies(target) }
                        } else null
                    PortalBoardArticleDialog(article, portalCategory, loadReplies) { portalPost = null }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = courseListState) {
                    refreshError?.let { error ->
                        item(key = "portal_refresh_error") { Text(error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                    }
                    state.backgroundLmsIssue?.let { issue ->
                        item(key = "lms_sync_issue") {
                            Text(issue, Modifier.padding(vertical = 4.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    lmsPortalBoards(course.course_id, courseBoards.orEmpty(), portalCategory,
                        openPost = { post -> portalPost = post },
                        onReport = portalBoardActions?.let { { post -> reportId = post.id } },
                        onCheck = portalBoardActions?.let { it::check },
                        onCompose = portalBoardActions?.let { { action -> editPostId = null; composeBoard = action } },
                        onPostAction = if (portalBoardActions != null && writeAction != null) ({ post, operation ->
                            if (operation == PortalPostOperation.Save) {
                                editPostId = post.id
                                composeBoard = writeAction
                            } else {
                                val request = PortalBoardRequest(course.course_id, writeAction, post.id)
                                removePost = PortalBoardDraft(request, post.title, post.body, operation)
                            }
                        }) else null,
                        jobs = boardJobs, loading = loadingEmpty)
                }
            }
        } else if (state.lmsTab == "inbox") {
            if (controller.devicePortalAvailable) LmsInboxScreen(
                state, controller, allowBack, Modifier.weight(1f),
                chooseFile = portalBoardActions?.let { it::chooseFile },
            )
        } else if (state.lmsTab == "tasks") {
            LmsTodoList(state, controller, taskListState, todoCourseIds, { todoCourseIds = it }, Modifier.weight(1f), ::openTask)
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                state = courseListState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (course == null && refreshError != null) {
                    item(key = "lms_courses_refresh_error") {
                        Text(refreshError, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
                state.backgroundLmsIssue?.let { issue ->
                    item(key = "lms_sync_issue") { Text(issue, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                }
                if (courseSection == LmsCourseSection.Weekly && openFocusedItem && content != null &&
                    !loadingFocusedCourse && sectionError == null && focusedItem == null) {
                    item(key = "lms_learning_unavailable") {
                        Caption("현재 주차별 학습에서 이 자료를 열 수 없어요.")
                    }
                }
                lmsCourseList(state, controller, course, content, expanded,
                    select = { courseId = it.course_id },
                    section = courseSection,
                    focusedItemId = focusedItemId,
                    openInvitations = if (controller.devicePortalAvailable && state.profile?.student_id != null) {
                        { showInvitations = true; controller.loadLmsInvitations() }
                    } else null,
                    toggle = { id -> expanded = if (id in expanded) expanded - id else expanded + id },
                    open = ::openPage,
                    openItem = { title, request -> openPreview(title, request, courseSection) })
            }
        }
    }
}

@Composable
private fun LmsHeaderButton(
    label: String, icon: Int, active: Boolean, unread: LmsInboxUnreadSummary? = null, open: () -> Unit,
) {
    val badge = unread?.takeIf { it.minimumCount > 0 }
    IconButton(
        onClick = open,
        modifier = Modifier.semantics {
            contentDescription = label
            val count = badge?.let {
                if (it.hasUnknownCount) "읽지 않은 쪽지 최소 ${it.minimumCount}개" else "읽지 않은 쪽지 ${it.minimumCount}개"
            }
            listOfNotNull("선택됨".takeIf { active }, count).takeIf { it.isNotEmpty() }
                ?.let { stateDescription = it.joinToString(" · ") }
        },
        colors = IconButtonDefaults.iconButtonColors(contentColor = if (active) Blue else Ink),
    ) {
        BadgedBox(badge = {
            badge?.let {
                Badge(modifier = Modifier.clearAndSetSemantics {}) {
                    Text(when {
                        it.minimumCount > 99 -> "99+"
                        it.hasUnknownCount -> "${it.minimumCount}+"
                        else -> it.minimumCount.toString()
                    })
                }
            }
        }) { PickIcon(icon, Modifier.size(22.dp)) }
    }
}
