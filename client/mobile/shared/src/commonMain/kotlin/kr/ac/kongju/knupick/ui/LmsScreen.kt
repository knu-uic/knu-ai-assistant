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
import kr.ac.kongju.knupick.data.LmsTask
import kr.ac.kongju.knupick.data.LmsPageRequest
import kr.ac.kongju.knupick.data.PortalBoardCategory
import kr.ac.kongju.knupick.data.PortalBoardAction
import kr.ac.kongju.knupick.data.PortalBoardActions
import kr.ac.kongju.knupick.data.PortalBoardDraft
import kr.ac.kongju.knupick.data.PortalBoardPost
import kr.ac.kongju.knupick.data.PortalBoardRequest
import kr.ac.kongju.knupick.data.PortalBoardTarget
import kr.ac.kongju.knupick.data.PortalQuestionReply
import kr.ac.kongju.knupick.data.PortalPostOperation
import kr.ac.kongju.knupick.data.assignmentDetailUrl
import kr.ac.kongju.knupick.data.learningDetailUrl
import kr.ac.kongju.knupick.data.writeAction
import kr.ac.kongju.knupick.data.linkedCourseId
import kr.ac.kongju.knupick.data.pageRequest
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

private data class LmsSelection(
    val page: LmsPageRequest, val sectionTitle: String?, val section: LmsCourseSection = LmsCourseSection.Weekly,
)

internal data class LmsCourseItem(
    val page: LmsPageRequest, val listIndex: Int, val moduleId: String? = null, val moduleTitle: String? = null,
)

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
                    return LmsCourseItem(LmsPageRequest(courseId, assignment.url, assignment.title), groupIndex + 1 + index)
                }
                groupIndex += 1 + group.assignments.size
            }
            return null
        }
        LmsCourseSection.Weekly -> {
            val modules = lmsCourseContents[courseId]?.modules.orEmpty()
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
    portalBoardActions: PortalBoardActions? = null) {
    var courseId by rememberSaveable { mutableStateOf<Int?>(null) }
    var todoCourseIds by rememberSaveable(state.profile?.student_id, controller.serverUrl) { mutableStateOf(emptyList<Int>()) }
    var showInvitations by rememberSaveable(state.profile?.student_id, controller.serverUrl) { mutableStateOf(false) }
    var selection by remember(state.profile?.student_id, controller.serverUrl) { mutableStateOf<LmsSelection?>(null) }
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
    val needsPostRefresh = courseBoards?.get(portalCategory)?.any { it.can_edit == null } == true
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
    LaunchedEffect(courseId, courseSection, writeAction, needsPostRefresh, state.lmsTab, state.profile?.student_id) {
        if (courseId != null && courseSection == LmsCourseSection.PortalBoards && state.lmsTab == "courses" &&
            writeAction != null && needsPostRefresh) {
            portalBoardActions?.refreshPosts(PortalBoardRequest(requireNotNull(courseId), writeAction))
        }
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
    LaunchedEffect(courseBoards, courseSection) {
        if (courseBoards == null && courseSection == LmsCourseSection.PortalBoards) courseSection = LmsCourseSection.Weekly
    }
    LaunchedEffect(course?.course_id, state.profile?.student_id, state.lmsTab, courseSection) {
        if (state.lmsTab == "courses" && course != null) {
            when (courseSection) {
                LmsCourseSection.Announcements -> controller.loadLmsAnnouncements(course.course_id)
                LmsCourseSection.PortalBoards -> Unit
                LmsCourseSection.Weekly -> if (!(openFocusedItem && focusedItemId != null)) {
                    controller.loadLmsCourse(course.course_id, refresh = true)
                }
                LmsCourseSection.Assignments -> controller.loadLmsAssignments(course.course_id)
            }
        }
    }
    LaunchedEffect(courseId, content?.modules?.firstOrNull()?.id) {
        if (expanded.isEmpty()) content?.modules?.firstOrNull()?.id?.let { expanded = listOf(it) }
    }
    fun closePreview() {
        val previous = selection ?: return
        selection = null
        if (previous.section == LmsCourseSection.Assignments) {
            controller.loadLmsAssignments(previous.page.courseId)
        } else if (previous.page.isVideo || previous.page.directPlayer) {
            controller.loadLmsCourse(previous.page.courseId, refresh = true)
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
    NavigationBackHandler(state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = allowBack && state.lmsTab == "courses" && courseId != null,
        onBackCompleted = {
            if (selection != null) closePreview()
            else {
                val returnToTasks = openedFromTaskFeed
                backToCourses()
                if (returnToTasks) controller.selectLmsTab("tasks")
            }
        })

    fun openPage(request: LmsPageRequest) {
        if (openLmsPage != null) openLmsPage(request) else openUrl(request.url)
    }

    fun openPreview(sectionTitle: String?, request: LmsPageRequest, section: LmsCourseSection = LmsCourseSection.Weekly) {
        openFocusedItem = false
        if (inlinePlayer == null) {
            openPage(request)
            return
        }
        courseId = request.courseId
        courseSection = section
        controller.selectLmsTab("courses")
        selection = LmsSelection(request, sectionTitle, section)
    }

    fun openCourseItem(target: LmsCourseItemTarget) {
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
        val assignmentUrl = target.assignmentDetailUrl()
        if (assignmentUrl != null) {
            val page = target.itemId?.let { state.findCourseItem(target.courseId, courseSection, it)?.page }
                ?: LmsPageRequest(target.courseId, assignmentUrl, "과제 상세")
            openPreview(page.title, page, LmsCourseSection.Assignments)
        }
        val learningUrl = target.learningDetailUrl()
        if (target.openDirectly && learningUrl != null) {
            val item = target.itemId?.let { state.findCourseItem(target.courseId, courseSection, it) }
            val page = item?.page ?: LmsPageRequest(target.courseId, learningUrl, "강의 상세", directPlayer = true, isVideo = true)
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
                selection = LmsSelection(pending.copy(url = url, title = item.title, directPlayer = item.externalTool), module.title)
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
    val refreshStage = state.lmsRefreshStages[refreshTarget]
    val refreshError = state.lmsRefreshErrors[refreshTarget]
    RefreshablePage(
        refreshing = refreshStage != null || (!controller.devicePortalAvailable && state.schoolRefreshRequested("lms")),
        enabled = state.canRefreshSchoolData() && selection == null,
        pullFromStaticContent = true,
        onRefresh = {
            when (refreshTarget) {
                LmsRefreshTarget.Courses -> controller.refreshLmsCourses()
                LmsRefreshTarget.Todo -> controller.refreshLmsTodo(todoCourseIds)
                is LmsRefreshTarget.Weekly -> controller.loadLmsCourse(refreshTarget.courseId, refresh = true)
                is LmsRefreshTarget.Assignments -> controller.loadLmsAssignments(refreshTarget.courseId)
                is LmsRefreshTarget.Announcements -> controller.loadLmsAnnouncements(refreshTarget.courseId)
                is LmsRefreshTarget.Board -> controller.refreshLmsBoard(refreshTarget.courseId, refreshTarget.category)
            }
        },
        header = {
            Column(Modifier.fillMaxWidth()) {
                PageTitle("강의", syncState = state, refreshStage = refreshStage, schoolSyncKind = "lms") {
                    RecentNotificationsButton()
                }
                LmsTabs(state.lmsTab, ::selectLmsTab, Modifier.padding(horizontal = 12.dp).padding(top = 8.dp))
                if (state.lmsTab == "courses" && course != null) {
                    Column(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)) {
                        LmsCourseHeading(course.course_name, courseSection, ::selectCourseSection,
                            showPortalBoards = courseBoards != null)
                        if (courseSection == LmsCourseSection.PortalBoards && courseBoards != null) {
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
        if (state.lmsTab == "courses" && course != null && currentPage?.sectionTitle != null && inlinePlayer != null) {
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
        } else if (state.lmsTab == "courses" && course != null && courseBoards != null && courseSection == LmsCourseSection.PortalBoards) {
            Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp)) {
                portalPost?.let { post ->
                    val article = courseBoards[portalCategory]?.firstOrNull { it.id == post.id } ?: post
                    val boards = requireNotNull(state.portalBoards)
                    val loadReplies: (suspend () -> List<PortalQuestionReply>?)? =
                        if (portalCategory == PortalBoardCategory.Questions && article.can_edit == true &&
                            article.answer_count != 0 && portalBoardActions != null) {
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
                    lmsPortalBoards(course.course_id, courseBoards, portalCategory,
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
                        jobs = boardJobs)
                }
            }
        } else if (state.lmsTab == "tasks") {
            LmsTodoList(state, controller, taskListState, todoCourseIds, { todoCourseIds = it }, Modifier.weight(1f), ::openTask)
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                state = courseListState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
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
private fun LmsTabs(selected: String, select: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("courses" to "강의 목록", "tasks" to "할 일 목록").forEach { (tab, label) ->
            FilterChip(selected = selected == tab, onClick = { select(tab) },
                label = { Text(label, modifier = Modifier.padding(vertical = 4.dp)) }, modifier = Modifier.weight(1f))
        }
    }
}
