package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kr.ac.kongju.knupick.AppController
import kr.ac.kongju.knupick.AppState
import kr.ac.kongju.knupick.data.*

@Composable internal fun UniversityLifeScreen(state: AppState, controller: AppController, openUrl: (String) -> Unit) {
    val connected = state.knuServerConnected
    var departmentOpen by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf<UniversityGroup?>(null) }
    var yearsOpen by remember { mutableStateOf(false) }
    LaunchedEffect(connected) {
        if (!connected || (!state.universityLoading && (!state.universityLoaded || state.universityLife.groups.isEmpty()))) {
            controller.universityLife()
        }
        if (!connected) departmentOpen = false
    }
    guide?.let { UniversityGuideDetail(it, state, controller, openUrl) { guide = null } }
    val department = state.universityDepartment ?: state.profile?.major
        ?: state.universityLife.groups.firstOrNull()?.department
    val curriculum = state.universityLife.groups.firstOrNull { it.department == department }
    val default = remember(curriculum?.documents, state.profile) { curriculumForStudent(curriculum?.documents.orEmpty(), state.profile) }
    var id by remember(curriculum?.key) { mutableStateOf<Int?>(null) }
    val selected = curriculum?.documents?.firstOrNull { it.content_id == id } ?: default
    val loadingEmpty = state.universityLoading &&
        if (state.universityType == "curriculum") selected == null else state.universityLife.groups.isEmpty()
    val catalogTarget = Triple(state.universityType, state.universityDepartment, state.universityGuidePage)
    RefreshablePage(
        refreshKey = catalogTarget,
        loadingEmptyContent = loadingEmpty,
        loadingLabel = if (state.universityType == "curriculum") "교과과정 가져오는 중.." else "안내 가져오는 중..",
        enabled = connected,
        refreshing = state.universityLoading,
        onRefresh = {
            controller.requestPullRefresh(
                catalogTarget, refreshing = { it.universityLoading },
                relevant = {
                    it.knuServerConnected &&
                        catalogTarget == Triple(it.universityType, it.universityDepartment, it.universityGuidePage)
                },
            ) {
                controller.universityLife(catalogTarget.first, catalogTarget.second, refresh = true, guidePage = catalogTarget.third)
            }
        },
        header = {
            PageTitle(
                "대학생활", "학과별 교과과정과 학교 생활 안내", syncState = state,
                refreshStage = "대학생활 목록 갱신 중…".takeIf { state.universityRefreshing },
            )
        },
    ) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf("curriculum" to "교과과정", "guide" to "안내").forEach { (type, label) ->
                    FilterChip(selected = state.universityType == type,
                        onClick = { departmentOpen = false; yearsOpen = false; controller.universityLife(type) }, label = { Text(label) })
                }
            }
            if (state.universityType == "curriculum") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { yearsOpen = false; departmentOpen = !departmentOpen }, enabled = connected,
                        modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                        Text(department ?: "학과 선택", modifier = Modifier.weight(1f), fontSize = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.size(18.dp)) { PickIcon(9) }
                    }
                    DropdownMenu(expanded = departmentOpen && connected, onDismissRequest = { departmentOpen = false }) {
                        state.universityLife.departments.forEach { choice ->
                            DropdownMenuItem(text = { Text(choice) }, onClick = {
                                departmentOpen = false; controller.universityLife(department = choice)
                            })
                        }
                    }
                }
                Box(Modifier.weight(1.2f)) {
                    val label = selected?.year_label ?: selected?.title ?: "학년도 선택"
                    val shortLabel = if ("학년도" in label) label.substringBefore("학년도") + "학년도" else label
                    OutlinedButton(onClick = { departmentOpen = false; yearsOpen = !yearsOpen },
                        enabled = selected != null, modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                        Text(shortLabel, modifier = Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.size(18.dp)) { PickIcon(9) }
                    }
                    DropdownMenu(expanded = yearsOpen, onDismissRequest = { yearsOpen = false }) {
                        curriculum?.documents?.forEach { document ->
                            DropdownMenuItem(text = { Text(document.year_label ?: document.title) }, onClick = {
                                yearsOpen = false; id = document.content_id
                            })
                        }
                    }
                }
            }
            if (!connected) Caption("오프라인 · 저장된 대학생활 자료")
            if (connected && state.universityLife.groups.isNotEmpty()) {
                state.universityListError?.let { Caption(it) }
            }
        }
        if (state.universityType == "curriculum") {
            if (selected != null) {
                RequestUniversityDocument(selected.content_id, controller, connected)
                UniversityBody(selected.content_id, state, controller, Modifier.weight(1f))
            }
            else if (!loadingEmpty) EmptyUniversity(state, "저장된 교과과정 자료가 없습니다.")
        } else {
            val currentPage = state.universityGuidePage
            val totalPages = state.universityGuideTotalPages
            var firstPage by remember { mutableIntStateOf(1) }
            val window = noticePageWindow(currentPage, firstPage, totalPages)
            SideEffect { if (!window.isEmpty()) firstPage = window.first }
            val guideList = rememberLazyListState()
            LaunchedEffect(currentPage) { guideList.scrollToItem(0) }
            LazyColumn(Modifier.weight(1f), state = guideList, contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!loadingEmpty && state.universityLife.groups.isEmpty()) item { EmptyUniversity(state, "저장된 안내 자료가 없습니다.") }
                items(state.universityLife.groups, key = { it.key }) { group ->
                    PickCard(Modifier.clickable { guide = group }) {
                        Caption(group.department ?: "공통")
                        Text(group.title, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Ink)
                        Caption("안내 내용 보기")
                    }
                }
                if (!window.isEmpty()) item {
                    PageNumberBar(window, currentPage, totalPages, enabled = !state.universityLoading) { page ->
                        if (page != currentPage) controller.universityLife(guidePage = page)
                    }
                }
            }
        }
    }
}

@Composable private fun EmptyUniversity(state: AppState, empty: String) {
    Box(Modifier.fillMaxWidth().padding(16.dp)) {
        PickCard { Caption(state.universityListError ?: empty) }
    }
}

@Composable private fun RequestUniversityDocument(id: Int, controller: AppController, connected: Boolean) {
    LaunchedEffect(id, connected) { controller.universityDocument(id, fetchRemote = connected) }
}

@Composable private fun UniversityBody(id: Int, state: AppState, controller: AppController, modifier: Modifier) {
    val incoming = state.universityDocument?.takeIf { it.content_id == id }
    var previous by remember { mutableStateOf<UniversityDocumentDetail?>(null) }
    SideEffect { if (incoming != null) previous = incoming }
    val connected = state.knuServerConnected
    val detail = incoming ?: previous?.takeIf { connected && it.document_type == "curriculum" }
    val loading = connected && (state.universityDocumentLoadingId == id || (incoming == null && state.universityDocumentError == null))
    val failure = state.universityDocumentError.takeIf { connected }
    Box(modifier.fillMaxWidth()) {
        if (detail?.document_type == "curriculum") {
            CurriculumPageImage(detail.page_image_url, controller, false, failure,
                retry = { controller.universityDocument(id) }, modifier = Modifier.fillMaxSize(), connected = connected)
        } else {
            if (detail != null) DocumentBodyView(detail.html, detail.text, controller.serverUrl, Modifier.fillMaxSize())
            if (loading && detail == null) {
                LoadingStatus("내용 가져오는 중..", Modifier.align(Alignment.Center).padding(horizontal = 24.dp))
            } else if (!connected && detail == null) Box(Modifier.align(Alignment.Center).padding(16.dp)) {
                Caption("오프라인에서 열 수 있는 저장 자료가 없습니다.")
            }
            else if (failure != null && detail == null) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Caption(failure)
                TextButton(onClick = { controller.universityDocument(id) }) { Text("다시 시도") }
            }
        }
    }
}

@Composable private fun UniversityGuideDetail(group: UniversityGroup, state: AppState, controller: AppController,
    openUrl: (String) -> Unit, close: () -> Unit) {
    val document = group.documents.firstOrNull() ?: return
    RequestUniversityDocument(document.content_id, controller, state.knuServerConnected)
    val detail = state.universityDocument?.takeIf { it.content_id == document.content_id }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Background) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(group.title, modifier = Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                    IconButton(onClick = close, modifier = Modifier.semantics { contentDescription = "대학생활 상세 닫기" }) { PickIcon(6) }
                }
                if (!state.knuServerConnected) Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { KnuDisconnectedLabel() }
                if (!detail?.attachments.isNullOrEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    detail?.attachments?.forEach { attachment ->
                        TextButton(onClick = { openUrl(controller.serverUrl + attachment.download_url) }, enabled = state.knuServerConnected) { Text(attachment.filename) }
                    }
                }
                HorizontalDivider(color = Soft)
                UniversityBody(document.content_id, state, controller, Modifier.weight(1f))
            }
        }
    }
}
