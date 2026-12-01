package app.tavernbridge.launcher.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import app.tavernbridge.launcher.LauncherViewModel
import app.tavernbridge.launcher.model.*

@Composable
internal fun EncryptedBackupHost(state: LauncherUiState, viewModel: LauncherViewModel) {
    val transfer = state.encryptedBackup
    var sourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var destinationId by rememberSaveable { mutableStateOf<String?>(null) }
    val sourcePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        viewModel.selectEncryptedBackupSource(sourceId, uri); sourceId = null
    }
    val targetPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        viewModel.selectEncryptedBackupDestination(destinationId, uri); destinationId = null
    }
    LaunchedEffect(transfer?.id, transfer?.phase) {
        if (transfer != null) when (transfer.phase) {
            EncryptedBackupPhase.PICK_SOURCE -> if (viewModel.encryptedPickerOpened(transfer.id, true)) {
                sourceId = transfer.id
                runCatching { sourcePicker.launch(arrayOf("*/*")) }.onFailure { viewModel.cancelEncryptedBackup(); viewModel.showMessage("파일 선택 화면을 열지 못했습니다.") }
            }
            EncryptedBackupPhase.PICK_DESTINATION -> if (viewModel.encryptedPickerOpened(transfer.id, false)) {
                destinationId = transfer.id
                runCatching { targetPicker.launch("SillyTavern-${transfer.id.take(8)}.stbackup") }.onFailure { viewModel.cancelEncryptedBackup(); viewModel.showMessage("새 파일 저장 화면을 열지 못했습니다.") }
            }
            else -> Unit
        }
    }
    if (transfer == null || transfer.phase in setOf(EncryptedBackupPhase.PICK_SOURCE, EncryptedBackupPhase.SOURCE_OPEN,
            EncryptedBackupPhase.PICK_DESTINATION, EncryptedBackupPhase.DESTINATION_OPEN, EncryptedBackupPhase.RUNNING)) return
    EncryptedBackupDialog(transfer, state, { viewModel.cancelEncryptedBackup(transfer.id) },
        viewModel::submitEncryptedBackupPassword, { viewModel.continueAuthenticatedRestore(transfer.id, it) })
}

@Composable
internal fun EncryptedBackupDialog(transfer: EncryptedBackupState, state: LauncherUiState, cancel: () -> Unit,
    submit: (CharArray) -> Unit, consent: (AuthenticatedRestoreRoute) -> Unit) {
    // Deliberately NOT rememberSaveable: passwords never enter saved-instance state.
    var password by remember(transfer.id) { mutableStateOf("") }
    var again by remember(transfer.id) { mutableStateOf("") }
    val export = transfer.mode == EncryptedBackupMode.EXPORT
    val entering = transfer.phase == EncryptedBackupPhase.PASSWORD
    val inspectingSource = transfer.phase == EncryptedBackupPhase.CHECK_SOURCE
    val restoring = transfer.phase == EncryptedBackupPhase.RESTORE_CONFIRM
    val canSubmit = entering && password.isNotEmpty() && (!export || (password.length >= 12 && password == again && password.any { !it.isWhitespace() }))
    val checking = transfer.phase == EncryptedBackupPhase.CHECK_RESTORE
    val route = authenticatedRestoreRoute(state.environment.sillyTavernInstalled)
    val review = route == AuthenticatedRestoreRoute.REVIEW
    val close = { password = ""; again = ""; cancel() }
    V2AlertDialog(onDismissRequest = close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(when { inspectingSource -> "원본 ZIP 확인"; entering -> "백업 암호"; restoring || checking -> "인증 완료 · ZIP 전달 확인"; else -> "백업 처리 실패" }) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (inspectingSource) {
                Text("원본 ZIP을 열어 크기를 확인하고 있어요. 파일 앱이 크기를 알려주지 않으면 끝까지 읽어요. 저장 파일은 아직 만들지 않아요.")
            } else if (entering) {
                Text(if(export) "12자 이상 암호를 설정하세요. 암호는 저장하지 않으며 분실하면 복구할 수 없습니다." else "백업을 만들 때 사용한 암호를 입력하세요. 전체 인증을 통과하기 전에는 복원하지 않습니다.")
                OutlinedTextField(password, { if(it.length <= 1024) password = it }, label={Text("암호")}, singleLine=true,
                    visualTransformation=PasswordVisualTransformation(), keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password), modifier=Modifier.fillMaxWidth())
                if(export) OutlinedTextField(again, { if(it.length<=1024) again=it }, label={Text("암호 다시 입력")}, singleLine=true,
                    visualTransformation=PasswordVisualTransformation(), keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password), modifier=Modifier.fillMaxWidth())
                if (export && again.isNotEmpty() && password != again) SettingsCaption("두 암호를 같게 입력해 주세요.")
                if(!export) Text("지금은 앱 전용 저장소에서만 인증해요. Termux로 전달하기 전에 다시 묻습니다. 원본 외에 ZIP 두 개와 압축을 풀 공간이 필요해요.", style=MaterialTheme.typography.bodySmall)
            } else if(restoring || checking) {
                Text("지금은 앱 안에만 있어요. 동의하면 Termux가 읽을 수 있도록 공유 Download에 암호화되지 않은 임시 ZIP을 만들어요. 대화나 API 키가 들어 있을 수 있어요.")
                Text(if (review) "먼저 내용을 검토해요. 지원되는 자료는 기존 파일을 덮어쓰지 않고 합칠 수 있고, 교체는 별도로 확인해요."
                    else "기존 설치가 없어 합치기는 할 수 없어요. 유효한 전체 설치 ZIP만 새로 복원하며, 설치 폴더가 있으면 중단해요.")
                Text("공유 전 15분간 기다리거나 닫으면 앱 안의 사본을 정리해요. 공유 뒤에는 검토를 닫거나 작업이 끝나면 정리하지만, 비정상 종료 시 Download에 남을 수 있어요. 원본 암호화 파일은 그대로예요.", style=MaterialTheme.typography.bodySmall)
                if (checking) Text("공유하기 전에 Termux와 설치 상태를 확인하고 있어요.")
                else if (transfer.error.isNotBlank()) Text(transfer.error + " 인증한 파일은 앱 안에 있어요.", color = MaterialTheme.colorScheme.error)
            } else Text(transfer.error)
        } },
        confirmButton = {
            when {
                inspectingSource -> V2DialogAction(onClick = close) { Text("확인 중단") }
                canSubmit -> V2DialogAction(onClick = { val secret=password.toCharArray();password="";again="";submit(secret) }) { Text(if(export) "저장 위치 선택" else "복호화·인증") }
                restoring || checking -> V2DialogAction(enabled = !checking && !state.isWorking,
                    tone = if (review) V2DialogTone.Primary else V2DialogTone.Danger,
                    onClick = { consent(route) }) {
                    Text(if (review) "평문 ZIP 전달·검토" else "평문 ZIP 전달·새로 복원")
                }
                else -> V2DialogAction(onClick = close) { Text("확인") }
            }
        },
        dismissButton = {
            if (canSubmit || restoring || checking) V2DialogAction(tone = V2DialogTone.Quiet, onClick = close) {
                Text(if (restoring || checking) "전달하지 않고 닫기" else "닫기")
            }
        })
}
