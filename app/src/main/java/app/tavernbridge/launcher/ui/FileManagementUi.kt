package app.tavernbridge.launcher.ui

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import app.tavernbridge.launcher.ui.theme.LocalV2ReducedMotion
import kotlinx.coroutines.delay
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.tavernbridge.launcher.model.*
import app.tavernbridge.launcher.ui.theme.V2Mono
import java.util.Locale
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ExistingInstallationImportCard(
    enabled: Boolean,
    onPickFolder: () -> Unit,
    onInspectPath: (String) -> Unit,
) {
    var pathPrompt by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("기존 설치 가져오기", style = MaterialTheme.typography.titleLarge)
            Text("내부 저장소 또는 Termux에 있는 SillyTavern 설치 폴더를 가져옵니다. 프로그램을 다시 내려받지 않고, 실행 패키지만 이 환경에 맞게 구성합니다.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (enabled) V2NavigationGroup {
                V2NavigationRow("내부 저장소 폴더 선택", onPickFolder, description = "Android 파일 앱이 열려요.",
                    leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) })
                V2NavigationRow("Termux 폴더 경로 입력", { pathPrompt = true },
                    leadingIcon = { Icon(Icons.Outlined.Terminal, null) })
            }
            Text("서버를 종료한 뒤 진행하세요. 검사 후 원본 유지 또는 이동을 선택합니다.", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (pathPrompt) ExistingInstallationPathDialog(enabled, onDismiss = { pathPrompt = false }, onInspect = onInspectPath)
}

/** Used by both first setup and the installed tool; entering a path only requests an inspection. */
@Composable
internal fun ExistingInstallationPathDialog(enabled: Boolean, onDismiss: () -> Unit, onInspect: (String) -> Unit,
    initialPath: String = "~/SillyTavern", previousError: String = "") {
    var path by rememberSaveable(initialPath) { mutableStateOf(initialPath) }
    V2AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("기존 설치 폴더 경로") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("package.json과 server.js가 들어 있는 SillyTavern 폴더를 입력하세요. 이 단계에서는 원본을 변경하지 않습니다.")
                OutlinedTextField(value = path, onValueChange = { path = it }, singleLine = true,
                    label = { Text("Termux에서 접근 가능한 경로") }, modifier = Modifier.fillMaxWidth())
                if (path == initialPath && previousError.isNotBlank()) Text(previousError, color = MaterialTheme.colorScheme.error)
                if (!enabled) Text("진행 중인 작업과 서버를 종료한 뒤 검사해 주세요.", style = MaterialTheme.typography.bodySmall)
                else if (path.isBlank()) Text("검사할 폴더 경로를 입력해 주세요.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { V2DialogAction(enabled = enabled && path.isNotBlank(), onClick = {
            onDismiss()
            onInspect(path.trim())
        }) { Text("검사") } },
        dismissButton = { V2DialogAction(tone = V2DialogTone.Quiet, onClick = onDismiss) { Text("취소") } },
    )
}

@Composable
internal fun InstallationImportConfirmation(
    installation: ExistingInstallation,
    destinationExists: Boolean,
    onConfirm: (InstallationImportMode, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var moveSource by rememberSaveable(installation.sourcePath) { mutableStateOf(false) }
    var backupExisting by rememberSaveable(installation.sourcePath) { mutableStateOf(true) }
    V2AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (installation.sameInstallation) "현재 설치를 사용할까요?" else "이 설치를 가져올까요?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("원본: ${installation.sourcePath}", fontFamily = V2Mono)
                Text("버전: ${installation.version.ifBlank { "알 수 없음" }}")
                Text("파일 용량: ${fileBytes(installation.sizeBytes)}")
                Text("사용할 위치: ${installation.destinationPath}", fontFamily = V2Mono)
                if (installation.sameInstallation) {
                    Text("이미 런처가 사용하는 설치 폴더입니다. 이 폴더를 복사하거나 삭제하지 않습니다.")
                } else {
                    Text("다른 런처에서 실행한 서버도 먼저 종료해 주세요. 가져오기가 실패하거나 중단되면 원본을 삭제하지 않습니다.")
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(!moveSource, role = Role.RadioButton, onClick = { moveSource = false }),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = !moveSource, onClick = null)
                        Text("복사해서 가져오기 · 원본 유지")
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(moveSource, role = Role.RadioButton, onClick = { moveSource = true }),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = moveSource, onClick = null)
                        Text("옮겨오기 · 검증 성공 후 원본 삭제")
                    }
                    Text(if (moveSource) "완료 후 원본이 변경되지 않았는지 다시 확인하고 삭제합니다."
                        else "이후 런처는 새 위치의 설치를 사용합니다. 원본과 자동 동기화되지 않으며 두 폴더가 남습니다.",
                        style = MaterialTheme.typography.bodySmall)
                    if (destinationExists) {
                        Text("현재 ${installation.destinationPath}의 데이터와 설정은 가져온 설치로 교체됩니다.", color = MaterialTheme.colorScheme.error)
                        ReplacementBackupChoice(backupExisting) { backupExisting = it }
                    }
                }
            }
        },
        confirmButton = { V2DialogAction(tone = if (moveSource || destinationExists && !installation.sameInstallation) V2DialogTone.Danger else V2DialogTone.Primary, onClick = {
            onConfirm(if (moveSource) InstallationImportMode.MOVE else InstallationImportMode.COPY,
                destinationExists && !installation.sameInstallation && backupExisting)
        }) { Text(when {
            installation.sameInstallation -> "현재 설치 사용"
            destinationExists && !backupExisting -> "백업 없이 교체"
            moveSource -> "검증 후 이동"
            else -> "검증 후 가져오기"
        }) } },
        dismissButton = { V2DialogAction(tone = V2DialogTone.Quiet, onClick = onDismiss) { Text("취소") } },
    )
}

@Composable
internal fun ReplacementBackupChoice(checked: Boolean, label: String = "현재 설치를 먼저 ZIP으로 백업", onChange: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = checked, onCheckedChange = null)
            Text(label, modifier = Modifier.weight(1f))
        }
        Text(if (checked) "Download에 전체 백업을 만듭니다. 데이터 크기만큼 시간·공간이 추가되며, 백업 실패 시 교체하지 않습니다. API 키 등 비밀 설정도 포함되며 암호화되지 않습니다."
            else "교체가 완료되면 기존 데이터의 임시 보호 사본은 삭제됩니다. 별도 백업이 없으면 이전 상태로 되돌릴 수 없습니다.",
            style = MaterialTheme.typography.bodySmall,
            color = if (checked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun TavernFileManagerDialog(
    state: LauncherUiState,
    onNavigate: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onOpenDirectory: () -> Unit,
    onEdit: (String) -> Unit,
    onSave: (String) -> Unit,
    onCloseEditor: () -> Unit,
    onCreateFolder: (String) -> Unit,
    onCreateFile: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onTrash: (String) -> Unit,
    onImport: () -> Unit,
    onImportFolder: () -> Unit,
    onClose: () -> Unit,
    onTrashMany: (List<TavernFileEntry>) -> Unit,
    onPreview: (String) -> Unit,
    preview: TavernFilePreview?,
    onClosePreview: () -> Unit,
    embedded: Boolean = false,
    sideBySide: Boolean = false,
    readTrash: suspend (String) -> TavernTrashPage = { TavernTrashPage(emptyList(), "", 0) },
    onRestoreTrash: (String) -> Unit = {},
) {
    var trashOpen by rememberSaveable { mutableStateOf(false) }
    var selected by remember(state.fileBrowserPath) { mutableStateOf<TavernFileEntry?>(null) }
    var renameTarget by remember { mutableStateOf<TavernFileEntry?>(null) }
    var trashTarget by remember { mutableStateOf<TavernFileEntry?>(null) }
    var newFolder by remember { mutableStateOf(false) }
    var newFile by remember { mutableStateOf(false) }
    var actionMenu by remember { mutableStateOf<FileActionMenu?>(null) }
    var externalFile by remember { mutableStateOf<TavernFileEntry?>(null) }
    var query by rememberSaveable(state.fileBrowserPath) { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(TavernFileSort.MODIFIED) }
    var sortSheet by remember { mutableStateOf(false) }
    var selectionMode by remember(state.fileBrowserPath) { mutableStateOf(false) }
    var selectedPaths by remember(state.fileBrowserPath) { mutableStateOf(emptySet<String>()) }
    var batchConfirmation by remember { mutableStateOf<List<TavernFileEntry>?>(null) }
    var moreMenu by remember { mutableStateOf(false) }
    BackHandler(embedded && !trashOpen && !state.fileBrowserMutating && (selectionMode || state.fileBrowserPath.isNotEmpty())) {
        if (selectionMode) { selectionMode = false; selectedPaths = emptySet() }
        else onNavigate(state.fileBrowserPath.substringBeforeLast('/', ""))
    }
    val appliedQuery = debouncedListQuery(query)
    val visibleEntries = remember(state.fileBrowserEntries, appliedQuery, sort) { visibleTavernFiles(state.fileBrowserEntries, appliedQuery, sort) }
    val canModify = state.canModifyTavernFiles()
    val selectedVersion = selected?.let { item ->
        state.fileBrowserEntries.firstOrNull { it.relativePath == item.relativePath }?.let { it.relativePath to it.revision }
    }
    val stop = rememberStopToContinue(state, Triple(state.fileBrowserPath, selectedVersion, trashOpen))
    val canEnter = canModify || (stop != null && !state.fileBrowserLoading && !state.fileBrowserMutating)
    fun openAction(label: String, next: () -> Unit) = enterStoppedAction(state.environment.processRunning, stop, label, next)
    val reduced = LocalV2ReducedMotion.current
    val haptics = LocalHapticFeedback.current
    val systemTouch = LocalViewConfiguration.current
    val rowTouch = remember(systemTouch) { object : ViewConfiguration by systemTouch {
        // Retain an explicitly extended Android accessibility long-press delay.
        override val longPressTimeoutMillis = if (systemTouch.longPressTimeoutMillis > 500L) systemTouch.longPressTimeoutMillis else 300L
    } }
    var highlighted by remember { mutableStateOf(emptySet<String>()) }
    val restoredResult = state.lastOperationResult?.takeIf { it.operation == "restore-st-trash" && it.succeeded }
    var seenRestore by rememberSaveable { mutableStateOf(if (state.fileBrowserMutating) null else restoredResult?.completedAtMillis) }
    LaunchedEffect(restoredResult?.completedAtMillis, state.fileBrowserMutating) {
        highlighted = emptySet()
        if (restoredResult != null && !state.fileBrowserMutating && restoredResult.completedAtMillis != seenRestore) {
            seenRestore = restoredResult.completedAtMillis
            highlighted = state.restoredFilePaths; delay(1000); highlighted = emptySet()
        }
    }
    fun selectEntry(entry: TavernFileEntry) {
        if (selected?.relativePath == entry.relativePath && selected?.revision == entry.revision) return
        selected = entry
        onClosePreview()
    }
    val previewable = selected?.takeIf { it.supportsAutoPreview() && !selectionMode && !trashOpen }
    val previewReady = !state.fileBrowserLoading && !state.isWorking
    var requestedPreview by remember(previewable?.relativePath, previewable?.revision) { mutableStateOf(false) }
    LaunchedEffect(previewable?.relativePath, previewable?.revision, previewReady) {
        if (previewable != null && previewReady && !requestedPreview) {
            requestedPreview = true
            onPreview(previewable.relativePath)
        }
    }
    LaunchedEffect(state.fileBrowserEntries, state.fileBrowserPath) {
        selectedPaths = selectedPaths.intersect(state.fileBrowserEntries.map { it.relativePath }.toSet())
    }
    fun toggleSelection(entry: TavernFileEntry) {
        if (!canModify) return
        if (entry.relativePath in selectedPaths) {
            selectedPaths = selectedPaths - entry.relativePath
            if (selectedPaths.isEmpty()) selectionMode = false
        }
        else if (selectedPaths.size < MAX_FILE_SELECTION && canSelectTavernFileForTrash(entry)) selectedPaths = selectedPaths + entry.relativePath
    }
    LaunchedEffect(state.fileBrowserPath) { actionMenu = null }
    LaunchedEffect(canModify) {
        if (!canModify) { actionMenu = null; selectionMode = false; selectedPaths = emptySet() }
    }
    ToolPaneHost(embedded, onClose) {
        if (trashOpen) {
            TavernTrashScreen(state, readTrash, onRestoreTrash, onBack = { trashOpen = false })
            return@ToolPaneHost
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        when { selectionMode -> { selectionMode = false; selectedPaths = emptySet() }
                            state.fileBrowserPath.isEmpty() -> onClose()
                            else -> onNavigate(state.fileBrowserPath.substringBeforeLast('/', "")) }
                    }, enabled = !state.fileBrowserLoading && !state.fileBrowserMutating) {
                        Icon(if (selectionMode) Icons.Outlined.Close else Icons.Outlined.ArrowBack, "뒤로")
                    }
                    Text(if (selectionMode) "${selectedPaths.size}개 선택" else "파일", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (selectionMode) {
                        val visiblePaths = visibleEntries.filter(::canSelectTavernFileForTrash).map { it.relativePath }.take(MAX_FILE_SELECTION).toSet()
                        val allSelected = visiblePaths.isNotEmpty() && selectedPaths.containsAll(visiblePaths)
                        if (canModify && visiblePaths.isNotEmpty()) V2TopBarAction(if (allSelected) "선택 해제" else "모두 선택", {
                            selectedPaths = if (allSelected) selectedPaths - visiblePaths else (selectedPaths + visiblePaths).take(MAX_FILE_SELECTION).toSet()
                            if (selectedPaths.isEmpty()) selectionMode = false
                        })
                    } else if (!state.fileBrowserMutating) {
                        TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                            tooltip = { PlainTooltip { Text("휴지통 열기") } }, state = rememberTooltipState()) {
                            IconButton(onClick = { trashOpen = true }, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "휴지통 열기")
                            }
                        }
                        Box {
                            IconButton(onClick = { moreMenu = true }) { Icon(Icons.Outlined.MoreVert, "파일 더보기") }
                            DropdownMenu(moreMenu, { moreMenu = false }) {
                                DropdownMenuItem(text = { Column {
                                    Text("Android 파일 앱에서 열기")
                                    Text("권장 파일 앱이 열려요.", style = MaterialTheme.typography.bodySmall)
                                } }, trailingIcon = { Icon(Icons.Outlined.ChevronRight, null) }, onClick = { moreMenu = false; onOpenDirectory() })
                                if (!state.fileBrowserLoading && !state.fileBrowserMutating) DropdownMenuItem(
                                    text = { Text("폴더 새로고침") }, leadingIcon = { Icon(Icons.Outlined.Refresh, null) },
                                    onClick = { moreMenu = false; onNavigate(state.fileBrowserPath) })
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val trail = rememberScrollState()
                    LaunchedEffect(state.fileBrowserPath, trail.maxValue) { trail.scrollTo(trail.maxValue) }
                    Row(Modifier.weight(1f).horizontalScroll(trail),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (state.fileBrowserPath.isEmpty() || state.fileBrowserMutating) {
                            Text("SillyTavern", Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                        } else V2LinkAction("SillyTavern", { onNavigate("") })
                        var prefix = ""
                        state.fileBrowserPath.split('/').filter(String::isNotBlank).forEach { segment ->
                            prefix = listOf(prefix, segment).filter(String::isNotBlank).joinToString("/")
                            val target = prefix
                            Text("/")
                            if (target == state.fileBrowserPath || state.fileBrowserMutating) Text(segment, Modifier.padding(horizontal = 12.dp))
                            else V2LinkAction(segment, { onNavigate(target) })
                        }
                    }
                }
                if (!selectionMode) FileLogSearchField(query, { query = it }, "이 폴더에서 찾기",
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    // 10dp outside the hit target + the link's 6dp label inset = 16dp to the field outline.
                    V2LinkAction(sort.label, { sortSheet = true }, Modifier.padding(end = 10.dp))
                }
                val toolbar: @Composable () -> Unit = {
                if (canEnter) Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        FileToolbarAction("새로 만들기", Icons.Outlined.Add, Modifier.fillMaxWidth()) {
                            openAction("파일·폴더 만들기") { actionMenu = FileActionMenu.CREATE }
                        }
                        DropdownMenu(expanded = actionMenu == FileActionMenu.CREATE && canModify,
                            onDismissRequest = { actionMenu = null }) {
                            DropdownMenuItem(text = { Text("새 파일") },
                                    leadingIcon = { Icon(Icons.Outlined.InsertDriveFile, null) }, trailingIcon = { Icon(Icons.Outlined.ChevronRight, null) }, enabled = canModify,
                                onClick = { actionMenu = null; newFile = true })
                            DropdownMenuItem(text = { Text("새 폴더") },
                                    leadingIcon = { Icon(Icons.Outlined.CreateNewFolder, null) }, trailingIcon = { Icon(Icons.Outlined.ChevronRight, null) }, enabled = canModify,
                                onClick = { actionMenu = null; newFolder = true })
                        }
                    }
                    VerticalDivider(Modifier.height(28.dp))
                    Box(Modifier.weight(1f)) {
                        FileToolbarAction("가져오기", Icons.Outlined.FileDownload, Modifier.fillMaxWidth()) {
                            openAction("파일·폴더 가져오기") { actionMenu = FileActionMenu.IMPORT }
                        }
                        DropdownMenu(expanded = actionMenu == FileActionMenu.IMPORT && canModify,
                            onDismissRequest = { actionMenu = null }) {
                                DropdownMenuItem(text = { Column { Text("파일 가져오기"); Text("Android 파일 앱이 열려요.", style = MaterialTheme.typography.bodySmall) } },
                                    leadingIcon = { Icon(Icons.Outlined.InsertDriveFile, null) }, trailingIcon = { Icon(Icons.Outlined.ChevronRight, null) }, enabled = canModify,
                                onClick = { actionMenu = null; onImport() })
                                DropdownMenuItem(text = { Column { Text("폴더 가져오기"); Text("Android 파일 앱이 열려요.", style = MaterialTheme.typography.bodySmall) } },
                                    leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) }, trailingIcon = { Icon(Icons.Outlined.ChevronRight, null) }, enabled = canModify,
                                onClick = { actionMenu = null; onImportFolder() })
                        }
                    }
                    if (visibleEntries.any(::canSelectTavernFileForTrash)) {
                        VerticalDivider(Modifier.height(28.dp))
                        FileToolbarAction("선택", Icons.Outlined.Checklist, Modifier.weight(1f)) {
                            openAction("파일 선택") { selectionMode = true; selected = null; onClosePreview() }
                        }
                    }
                  }
                }
                }
                if (state.environment.processRunning || state.environment.operationActive) {
                    Text(if (canEnter) "탐색은 그대로 할 수 있어요. 변경할 작업을 누르면 먼저 서버를 꺼요." else "서버·작업 실행 중에는 탐색만 가능합니다.",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
                if (state.fileBrowserError.isNotBlank() && !state.fileListReadFailed) {
                    Text(state.fileBrowserError, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (state.fileBrowserNotice.isNotBlank()) {
                    Text(state.fileBrowserNotice, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall)
                }
                val slowFolder = rememberProgressVisible(state.fileBrowserLoading, state.fileBrowserPath)
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(Modifier.weight(if (sideBySide && !selectionMode) 1.3f else 1f).fillMaxHeight().pullToRefresh(
                        isRefreshing = state.fileBrowserLoading, state = rememberPullToRefreshState(),
                        enabled = !state.fileBrowserLoading && !state.fileBrowserMutating && !selectionMode,
                        onRefresh = { onNavigate(state.fileBrowserPath) }),
                        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (slowFolder) item { Text("목록을 불러오는 중…", Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (state.fileListReadFailed) item {
                            Column(Modifier.fillMaxWidth().padding(vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("폴더를 불러오지 못했어요", style = MaterialTheme.typography.titleMedium)
                                Text(state.fileBrowserError, style = MaterialTheme.typography.bodySmall)
                                OutlinedButton({ onNavigate(state.fileBrowserPath) }) { Text("다시 시도") }
                            }
                        } else if (visibleEntries.isEmpty() && !state.fileBrowserLoading) item {
                            Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(if (appliedQuery.isBlank()) Icons.Outlined.FolderOpen else Icons.Outlined.Search, null)
                                Text(if (appliedQuery.isBlank()) "빈 폴더예요" else "검색 결과가 없어요", style = MaterialTheme.typography.titleMedium)
                                Text(if (appliedQuery.isBlank()) "새로 만들거나 가져와서 채울 수 있어요." else "이 폴더 안에서만 찾아요. 상위 폴더로 이동해 다시 찾아보세요.", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        items(visibleEntries, key = { it.relativePath }) { entry ->
                            Surface(Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp), color =
                                if (entry.relativePath in highlighted || entry.relativePath in selectedPaths) MaterialTheme.colorScheme.secondaryContainer
                                else if (sideBySide && selected?.relativePath == entry.relativePath) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface) {
                                CompositionLocalProvider(LocalViewConfiguration provides rowTouch) {
                                val selectable = canModify && canSelectTavernFileForTrash(entry)
                                Row(Modifier.fillMaxWidth().padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Row(Modifier.weight(1f).heightIn(min = 64.dp).semantics { if (selectionMode) this.selected = entry.relativePath in selectedPaths }
                                    .combinedClickable(enabled = !state.fileBrowserLoading && !state.fileBrowserMutating && (!selectionMode || selectable),
                                    onLongClickLabel = "선택", hapticFeedbackEnabled = false, onLongClick = if (!selectable) null else ({
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        if (selectionMode) toggleSelection(entry) else {
                                            selected = null; onClosePreview(); selectedPaths = setOf(entry.relativePath); selectionMode = true
                                        }
                                    }), onClick = {
                                    if (selectionMode) toggleSelection(entry)
                                    else if (entry.isDirectory) { selected = null; onClosePreview(); onNavigate(entry.relativePath) } else selectEntry(entry)
                                }).padding(start = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    androidx.compose.animation.AnimatedVisibility(selectionMode,
                                        enter = expandHorizontally(tween(if (reduced) 0 else 120)) + fadeIn(tween(if (reduced) 0 else 120)),
                                        exit = shrinkHorizontally(tween(if (reduced) 0 else 120)) + fadeOut(tween(if (reduced) 0 else 120))) {
                                        Checkbox(checked = entry.relativePath in selectedPaths, onCheckedChange = null, enabled = selectable)
                                    }
                                    if (!selectionMode) Icon(if (entry.isDirectory) Icons.Outlined.FolderOpen else Icons.Outlined.InsertDriveFile, null)
                                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                        Text(entry.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(listOf(if (entry.isDirectory) "폴더" else fileBytes(entry.sizeBytes), fileListDate(entry.modifiedAt)).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, fontFamily = V2Mono)
                                        if (entry.sensitive) Text("민감", color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.labelSmall)
                                    }
                                    if (!selectionMode && !state.fileBrowserLoading && !state.fileBrowserMutating)
                                        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp))
                                }
                                if (!selectionMode && !state.fileBrowserLoading && !state.fileBrowserMutating) {
                                    IconButton(onClick = { selectEntry(entry) }) {
                                        Icon(Icons.Outlined.MoreVert, "${entry.name} 작업")
                                    }
                                }
                                }
                                }
                            }
                        }
                    }
                    if (sideBySide && !selectionMode) {
                        val active = selected?.let { candidate -> state.fileBrowserEntries.firstOrNull { it.relativePath == candidate.relativePath && it.revision == candidate.revision } }
                        Surface(Modifier.weight(1f).padding(start = 0.dp, top = 16.dp, end = 16.dp, bottom = 16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(16.dp)) {
                            Crossfade(active, animationSpec = tween(if (reduced) 0 else 120), label = "파일 상세 전환") { shown ->
                            val active = shown
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (active == null) Text("목록에서 파일을 선택하면 이곳에서 미리보기와 파일 작업을 확인할 수 있어요.",
                                    style = MaterialTheme.typography.bodyMedium)
                                else {
                                    Text(active.name, style = MaterialTheme.typography.titleMedium)
                                    Text(listOf(if (active.isDirectory) "폴더" else fileBytes(active.sizeBytes), fileListDate(active.modifiedAt)).filter { it.isNotBlank() }.joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall, fontFamily = V2Mono)
                                    if (active.sensitive) Text("민감한 정보가 포함될 수 있어요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                    if (!active.isDirectory) {
                                        val current = preview?.takeIf { it.relativePath == active.relativePath }
                                        if (current != null) InlineFilePreview(current)
                                        else if (state.pendingFilePreviewPath == active.relativePath) V2BusyIndicator(Modifier.fillMaxWidth())
                                        else FilePreviewHint(active)
                                        if (active.sizeBytes > 65_536 || isTavernPng(active))
                                            Text("64 KiB 이하의 텍스트 파일만 편집할 수 있어요.", style = MaterialTheme.typography.bodySmall)
                                    }
                                    if (!active.isDirectory || canEnter) V2NavigationGroup {
                                        if (!active.isDirectory && !state.fileBrowserLoading && active.sizeBytes <= 65_536 && !isTavernPng(active))
                                            V2NavigationRow("텍스트 수정", { onEdit(active.relativePath) })
                                        if (canEnter) V2NavigationRow("이름 변경", { openAction("이름 변경") { renameTarget = active; selected = null; onClosePreview() } })
                                        if (!active.isDirectory) V2NavigationRow("다른 앱으로 열기", { externalFile = active }, description = "확인 후 선택한 파일 앱이 열려요.")
                                    }
                                    if (canEnter) V2DangerAction("휴지통으로 이동", { openAction("휴지통 이동 확인") { trashTarget = active; selected = null; onClosePreview() } })
                                }
                            }
                            }
                        }
                    }
                    }
                if (!state.fileBrowserMutating && !state.fileListReadFailed && WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) == 0) V2BottomActions {
                    if (!selectionMode) toolbar() else if (canModify && selectedPaths.isNotEmpty()) Button(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), onClick = {
                        val entries = selectedTavernFiles(state.fileBrowserEntries, selectedPaths)
                        if (entries.size == 1) { selectionMode = false; selectedPaths = emptySet(); onTrashMany(entries) }
                        else if (entries.isNotEmpty()) batchConfirmation = entries
                    },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                        Text("${selectedPaths.size}개 휴지통으로 이동")
                    }
                }
            }
        }
        selected?.takeUnless { sideBySide }?.let { entry ->
            val closeActions = { selected = null; onClosePreview() }
            V2BottomSheet(onClose = closeActions) {
                    Text(entry.name, style = MaterialTheme.typography.titleLarge)
                    Text(listOf(if (entry.isDirectory) "폴더" else fileBytes(entry.sizeBytes), fileListDate(entry.modifiedAt)).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, fontFamily = V2Mono)
                    if (entry.sensitive) Text("API 키 등 민감한 정보가 들어 있을 수 있어요.", color = MaterialTheme.colorScheme.error)
                    if (!entry.isDirectory) {
                        val current = preview?.takeIf { it.relativePath == entry.relativePath }
                        when { current != null -> InlineFilePreview(current)
                            state.pendingFilePreviewPath == entry.relativePath -> V2BusyIndicator(Modifier.fillMaxWidth())
                            else -> FilePreviewHint(entry)
                        }
                        if (state.fileBrowserError.isNotBlank()) Text(state.fileBrowserError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        Text("텍스트 편집은 64 KiB 이하의 UTF-8 파일을 지원합니다.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (!entry.isDirectory || canEnter) V2NavigationGroup {
                        if (!entry.isDirectory && !state.fileBrowserLoading && entry.sizeBytes <= 65_536 && !isTavernPng(entry))
                            V2NavigationRow("텍스트 수정", { closeActions(); onEdit(entry.relativePath) })
                        if (!entry.isDirectory) V2NavigationRow("다른 앱으로 파일 열기", { closeActions(); externalFile = entry }, description = "확인 후 선택한 파일 앱이 열려요.")
                        if (canEnter) V2NavigationRow("이름 변경", { openAction("이름 변경") { closeActions(); renameTarget = entry } })
                    }
                    if (canEnter) {
                        V2DangerAction("휴지통으로 이동", { openAction("휴지통 이동 확인") { closeActions(); trashTarget = entry } }, Modifier.fillMaxWidth())
                    }
            }
        }
        externalFile?.let { entry ->
            V2AlertDialog(onDismissRequest = { externalFile = null }, title = { Text("다른 앱으로 열까요?") },
                text = { Text("${entry.name} 파일에 읽기 권한을 부여합니다. API 키나 인증 정보가 포함될 수 있으므로 신뢰하는 앱을 선택하세요.") },
                confirmButton = { V2DialogAction(onClick = { externalFile = null; onOpenFile(entry.relativePath) }) { Text("앱 선택") } },
                dismissButton = { V2DialogAction(tone = V2DialogTone.Quiet, onClick = { externalFile = null }) { Text("취소") } })
        }
        if (newFolder) EntryNameDialog("새 폴더", "", state.fileBrowserEntries, directory = true, onDismiss = { newFolder = false }) {
            newFolder = false; onCreateFolder(it)
        }
        if (newFile) EntryNameDialog("새 파일", "", state.fileBrowserEntries, directory = false, onDismiss = { newFile = false }, nameHint = "예: memo.txt") {
            newFile = false; onCreateFile(it)
        }
        renameTarget?.let { entry -> EntryNameDialog("이름 변경", entry.name, state.fileBrowserEntries, entry.isDirectory, onDismiss = { renameTarget = null }) {
            renameTarget = null; onRename(entry.relativePath, it)
        } }
        trashTarget?.let { entry ->
            V2AlertDialog(onDismissRequest = { trashTarget = null }, title = { Text("휴지통으로 옮길까요?") },
                text = { Text("${entry.name}${if (entry.isDirectory) " 폴더와 내부의 모든 항목을" else " 파일을"} 설치 폴더에서 분리합니다. 영구 삭제하지 않고 Termux의 런처 휴지통에 보관하며 복구할 수 있습니다.") },
                confirmButton = { V2DialogAction(tone = V2DialogTone.Danger, enabled = canModify, onClick = { trashTarget = null; onTrash(entry.relativePath) }) { Text("휴지통으로 이동") } },
                dismissButton = { V2DialogAction(tone = V2DialogTone.Quiet, onClick = { trashTarget = null }) { Text("취소") } })
        }
        batchConfirmation?.let { entries ->
            V2AlertDialog(onDismissRequest = { batchConfirmation = null }, title = { Text("${entries.size}개 항목을 휴지통으로 옮길까요?") },
                text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("아래 항목만 순서대로 옮깁니다. 폴더 안의 내용도 포함됩니다. 실패하면 이미 옮긴 항목은 휴지통에 남으며 성공·실패 내역을 표시합니다.")
                    entries.forEach { Text("• ${it.name}${if (it.isDirectory) " (폴더)" else ""}") }
                } },
                confirmButton = { V2DialogAction(tone = V2DialogTone.Danger, enabled = canModify, onClick = {
                    batchConfirmation = null; selectionMode = false; selectedPaths = emptySet(); onTrashMany(entries)
                }) { Text("선택 항목 이동") } },
                dismissButton = { V2DialogAction(tone = V2DialogTone.Quiet, onClick = { batchConfirmation = null }) { Text("취소") } })
        }
        if (sortSheet) FileSortSheet(sort, onSelect = { sort = it; sortSheet = false }, onClose = { sortSheet = false })
        state.editingFile?.let { file -> TavernTextEditor(file, state, onSave, onCloseEditor) }
    }
}

private enum class FileActionMenu { CREATE, IMPORT }

@Composable
private fun FileToolbarAction(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.v2RowTap("file-toolbar:$label", role = Role.Button, click = onClick)
        .heightIn(min = 64.dp).padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, null)
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileSortSheet(current: TavernFileSort, onSelect: (TavernFileSort) -> Unit, onClose: () -> Unit) {
    V2BottomSheet(onClose = onClose) {
            Text("현재 폴더 정렬", style = MaterialTheme.typography.titleLarge)
            Text("폴더를 먼저 표시합니다. 하위 폴더를 추가로 검사하지 않습니다.", style = MaterialTheme.typography.bodyMedium)
            TavernFileSort.entries.forEach { sort ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(current == sort, role = Role.RadioButton, onClick = { onSelect(sort) }),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = current == sort, onClick = null)
                    Text(sort.label)
                }
            }
    }
}

@Composable
private fun FilePreviewHint(file: TavernFileEntry) {
    if (!file.supportsAutoPreview()) Text(if (file.sensitive) "민감한 파일 내용은 자동으로 표시하지 않아요."
        else "이 파일 형식은 미리보기를 지원하지 않아요.", style = MaterialTheme.typography.bodySmall)
}

// The bounded reader validates UTF-8, even for extensionless files such as README.
private val binaryExtensions = setOf("jpg", "jpeg", "webp", "gif", "bmp", "ico", "avif", "heic", "pdf",
    "zip", "tar", "gz", "7z", "rar", "apk", "mp3", "wav", "ogg", "m4a", "mp4", "webm", "mov",
    "woff", "woff2", "ttf", "otf", "wasm", "so", "bin", "model", "db", "sqlite", "p12", "pfx", "der")
private fun TavernFileEntry.supportsAutoPreview(): Boolean = !isDirectory && !sensitive &&
    name.substringAfterLast('.', "").lowercase(Locale.ROOT) !in binaryExtensions

@Composable
private fun previewBitmap(preview: TavernFilePreview): ImageBitmap? {
    // The preview never enters saveable state and has no save path to the file editor.
    val bitmap by produceState<ImageBitmap?>(null, preview.pngBytes) {
        value = null
        value = withContext(Dispatchers.Default) {
            preview.pngBytes?.let { bytes -> runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                check(bounds.outWidth in 1..512 && bounds.outHeight in 1..512)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull() }
        }
    }
    return bitmap
}

@Composable
private fun InlineFilePreview(preview: TavernFilePreview) {
    val image = previewBitmap(preview)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                preview.text != null -> SelectionContainer {
                    Text(preview.text, Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                        fontFamily = V2Mono, style = MaterialTheme.typography.bodySmall)
                }
                image != null -> Image(image, "${preview.relativePath} 미리보기", Modifier.fillMaxWidth().height(160.dp))
                else -> Text(preview.cardName ?: "이미지를 앱 안에서 표시할 수 없어요.", style = MaterialTheme.typography.bodySmall)
            }
            preview.cardDescription?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 5, overflow = TextOverflow.Ellipsis) }
            if (preview.truncated) Text("파일 앞부분만 표시했어요.", style = MaterialTheme.typography.labelSmall)
        }
    }
}


@Composable
private fun EntryNameDialog(title: String, initial: String, entries: List<TavernFileEntry>, directory: Boolean, onDismiss: () -> Unit, nameHint: String? = null,
    onConfirm: (String) -> Unit) {
    var name by rememberSaveable(initial) { mutableStateOf(initial) }
    val siblings = remember(entries) { entries.associateBy { it.name } }
    val collision = siblings[name]?.takeUnless { name == initial }
    val alternate = remember(name, siblings, directory) { if (collision == null) null else availableTavernName(name, siblings.keys, directory) }
    V2AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        val focus = androidx.compose.ui.platform.LocalFocusManager.current
        val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
        val reveal = remember { BringIntoViewRequester() }
        val ime = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current)
        val field: @Composable () -> Unit = {
            OutlinedTextField(value = name, onValueChange = { name = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("이름") },
            isError = collision != null || name.isNotEmpty() && !validTavernEntryName(name),
            placeholder = { nameHint?.let { Text(it) } })
        }
        val feedback: @Composable () -> Unit = {
            Column(Modifier.bringIntoViewRequester(reveal)) {
                if (collision != null) {
                    Text("같은 이름의 ${if (collision.isDirectory) "폴더가" else "파일이"} 있어요.",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    if (alternate != null) V2LinkAction("제안 이름 사용: $alternate", {
                        name = alternate; focus.clearFocus(); keyboard?.hide()
                    })
                } else if (name.isNotEmpty() && !validTavernEntryName(name))
                    Text("경로 기호 없이 255바이트 이하의 이름을 입력해 주세요.", color = MaterialTheme.colorScheme.error)
                else if (name == initial) Text("새 이름을 입력하면 확인할 수 있어요.", style = MaterialTheme.typography.bodySmall)
            }
        }
        BoxWithConstraints {
            if (maxWidth >= 440.dp) Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { field() }; Box(Modifier.weight(1f)) { feedback() }
            } else Column { field(); feedback() }
        }
        LaunchedEffect(collision, ime) {
            if (collision != null && ime > 0) {
                withFrameNanos { }; reveal.bringIntoView()
            }
        }
    }, confirmButton = { V2DialogAction(onClick = { onConfirm(name) }, enabled = validTavernEntryName(name) && name != initial && collision == null) { Text("확인") } },
        dismissButton = { V2DialogAction(tone = V2DialogTone.Quiet, onClick = onDismiss) { Text("취소") } })
}

@Composable
private fun TavernTextEditor(file: TavernTextFile, state: LauncherUiState, onSave: (String) -> Unit, onClose: () -> Unit) {
    // Deliberately not saveable: file contents may include credentials and must not enter saved state.
    val stop = rememberStopToContinue(state, file.relativePath to file.revision)
    var content by remember(file.relativePath, file.revision) { mutableStateOf(file.content) }
    var discard by remember { mutableStateOf(false) }
    val close = { if (content != file.content) discard = true else onClose() }
    // Keep the draft in memory, but don't cover the global progress sheet while saving.
    if (state.fileBrowserMutating) return
    Dialog(onDismissRequest = { if (!state.fileBrowserMutating) close() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().padding(8.dp),
            shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "파일 목록으로 돌아가기") }
                    Text(file.relativePath, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (stop != null && !state.fileBrowserLoading) V2TopBarAction("편집", { stop("열어둔 파일 편집") {} })
                    if (state.canModifyTavernFiles() && content != file.content) V2TopBarAction("저장", { onSave(content) })
                }
                Text("다른 곳에서 파일이 바뀌면 저장을 중단합니다. 수정 내용을 복사한 뒤 파일을 다시 열어 주세요.",
                    style = MaterialTheme.typography.bodySmall)
                if (state.fileBrowserError.isNotBlank()) {
                    Text(state.fileBrowserError, color = MaterialTheme.colorScheme.error)
                }
                OutlinedTextField(value = content, onValueChange = { if (it.toByteArray(Charsets.UTF_8).size <= 65_536) content = it },
                    modifier = Modifier.fillMaxWidth().weight(1f), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = V2Mono),
                    readOnly = !state.canModifyTavernFiles())
            }
        }
        if (discard) V2AlertDialog(onDismissRequest = { discard = false }, title = { Text("수정을 취소할까요?") },
            text = { Text("저장하지 않은 변경 내용은 사라집니다.") },
            confirmButton = { V2DialogAction(tone = V2DialogTone.Danger, onClick = { discard = false; onClose() }) { Text("변경 버리기") } },
            dismissButton = { V2DialogAction(tone = V2DialogTone.Quiet, onClick = { discard = false }) { Text("계속 수정") } })
    }
}


private fun fileBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 * 1024 -> String.format(Locale.KOREA, "%.1f GiB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024 * 1024 -> String.format(Locale.KOREA, "%.1f MiB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.KOREA, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}
