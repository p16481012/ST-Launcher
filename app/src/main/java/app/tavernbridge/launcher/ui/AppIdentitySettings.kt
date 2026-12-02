package app.tavernbridge.launcher.ui

import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.tavernbridge.launcher.identity.AppIdentity
import app.tavernbridge.launcher.identity.AppIdentityManager
import app.tavernbridge.launcher.identity.IdentitySurfaces
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AppIdentitySettings() {
    val app = LocalContext.current.applicationContext
    AppIdentityPreference(read = { AppIdentityManager.current(app) },
        refresh = { IdentitySurfaces.refresh(app) }, save = { AppIdentityManager.select(app, it) })
}

private enum class IdentityResult { SAVED, SAVED_REFRESH_PENDING, NOT_SAVED }

private inline fun attempted(action: String, block: () -> Boolean): Boolean =
    try { block() } catch (e: Exception) {
        Log.w("AppIdentity", action, e)
        false
    }

@Composable
internal fun AppIdentityPreference(read: () -> AppIdentity, refresh: () -> Boolean, save: (AppIdentity) -> Boolean) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<AppIdentity?>(null) }
    var showChoices by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var refreshPending by rememberSaveable { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(showChoices) {
        loaded = false
        selected = withContext(Dispatchers.IO) {
            try { read() } catch (e: Exception) {
                Log.w("AppIdentity", "Could not read selected identity", e)
                null
            }
        }
        loaded = true
    }

    fun applyChoice(choice: AppIdentity, refreshOnly: Boolean = false) {
        if (saving) return
        failed = false
        saving = true
        scope.launch {
            // After the explicit tap, finish the switch and refresh even if the Settings UI is disposed.
            val result = withContext(NonCancellable + Dispatchers.IO) {
                when {
                    !refreshOnly && !attempted("Could not switch identity") { save(choice) } -> IdentityResult.NOT_SAVED
                    attempted("Could not refresh identity surfaces", refresh) -> IdentityResult.SAVED
                    else -> IdentityResult.SAVED_REFRESH_PENDING
                }
            }
            saving = false
            if (result == IdentityResult.NOT_SAVED) {
                failed = true
            } else {
                selected = choice
                showChoices = false
                refreshPending = result == IdentityResult.SAVED_REFRESH_PENDING
            }
        }
    }

    SettingsHeading("앱 표시")
    SettingsGroup {
        SettingsRow("앱 아이콘", value = selected?.title ?: if (loaded) "확인 필요" else "",
            caption = "홈 화면과 공유 메뉴에 표시할 모양을 골라요.", enabled = !saving, onClick = {
                failed = false
                showChoices = true
            })
    }
    if (refreshPending) {
        Text("선택은 저장했어요. 일부 홈 화면이나 알림은 다음에 열 때 바뀔 수 있어요.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        selected?.let { choice ->
            if (!saving) V2OutlineAction("표시 다시 적용", { applyChoice(choice, refreshOnly = true) })
        }
    }
    if (showChoices) V2BottomSheet(onClose = { showChoices = false }) {
        Text("앱 아이콘 선택", style = MaterialTheme.typography.titleLarge)
        SettingsCaption("하나를 누르면 홈 화면·공유 메뉴와 런처 알림·위젯·빠른 설정 타일이 함께 바뀌어요.")
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            val choices = listOf(AppIdentity.CLASSIC, AppIdentity.DEFAULT, AppIdentity.MEMO, AppIdentity.CALENDAR)
            choices.forEachIndexed { index, choice ->
                if (index > 0) SettingsDivider()
                Row(Modifier.fillMaxWidth()
                    .selectable(selected = choice == selected, enabled = loaded && !saving, role = Role.RadioButton) {
                        if (saving) return@selectable
                        if (choice == selected && !refreshPending) {
                            showChoices = false
                            return@selectable
                        }
                        applyChoice(choice, refreshOnly = choice == selected)
                    }.heightIn(min = 60.dp).padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    IdentityPreview(choice)
                    Text(choice.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    RadioButton(selected = choice == selected, onClick = null, enabled = loaded && !saving)
                }
            }
        }
        if (failed) Text("앱 아이콘을 바꾸지 못했어요. 다시 선택해 주세요.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
        SettingsCaption("홈 화면은 조금 늦게 바뀔 수 있어요. 최근 앱, Android 설정, 알림의 발신자, 위젯 추가 목록에는 원래 앱 이름이 보일 수 있어요. Termux 알림은 바뀌지 않아요.")
    }
}

@Composable
private fun IdentityPreview(choice: AppIdentity) {
    val resources = LocalResources.current
    val theme = LocalContext.current.theme
    val px = with(LocalDensity.current) { 40.dp.roundToPx() }
    // Adaptive icons are Drawables, not images that Compose painterResource can decode.
    val preview = remember(resources, theme, choice, px) {
        resources.getDrawable(choice.iconRes, theme).toBitmap(width = px, height = px).asImageBitmap()
    }
    Image(preview, contentDescription = null, modifier = Modifier.size(40.dp))
}
