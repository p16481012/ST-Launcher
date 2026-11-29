package app.tavernbridge.launcher.termux

/** Display only public reason codes, never process environments, paths or tokens. */
internal fun pcMergeCleanupDetail(code: String?): String? = when (code) {
    "writer_active" -> "이전 작업의 쓰기 프로세스가 아직 실행 중이에요."
    "process_unverified" -> "이전 작업이 파일 쓰기를 끝냈는지 아직 확인할 수 없어요."
    "writer_record" -> "이전 작업의 쓰기 기록을 확인할 수 없어요."
    "receipt_unverified" -> "정리에 필요한 완료 기록을 확인할 수 없어요."
    "cleanup_io" -> "임시 파일 정리를 디스크에 반영하지 못했어요."
    "recovery_unverified" -> "이전 작업의 복구 상태를 확인할 수 없어요."
    "server_running" -> "서버가 실행 중이라 정리를 미뤘어요."
    "recovery_records" -> "먼저 확인해야 할 복구 기록이 있어요."
    else -> null
}

internal fun committedPcMergeMessage(added: Int, fields: Map<String,String>): String {
    val summary = "파일 ${added}개를 추가했어요."
    if (fields["cleanup_pending"] != "1") return "$summary 기존 파일은 덮어쓰지 않았어요."
    val reason = pcMergeCleanupDetail(fields["pc_cleanup_reason"]) ?: "안전을 확인한 뒤 임시 파일을 정리해요."
    return "$summary 합치기는 완료됐고 정리만 남았어요. $reason ZIP을 다시 가져올 필요는 없어요."
}
