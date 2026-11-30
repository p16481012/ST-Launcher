package app.tavernbridge.launcher.data

/** Private receipt keyed by our MediaStore item URI. Ordinary older records keep their original TTL. */
internal data class TransferCleanupReceipt(val time: Long, val name: String, val phase: String = "", val process: String = "") {
    fun forReader(nonce: String, finished: Boolean) =
        copy(phase = if (finished) "reviewed" else "handoff", process = nonce)

    fun encode() = if (phase.isEmpty()) "$time|$name" else "$time|$name|$phase|$process"

    // Called only following a verified doctor/idle reply. A preview can be left on screen
    // indefinitely in this process, even when no Termux operation is running.
    fun abandoned(now: Long, currentProcess: String): Boolean {
        if (phase.isNotEmpty() && process == currentProcess) return false
        if (phase == "reviewed") return true // a previous process received a terminal preview reply
        return time <= now && now - time >= 24 * 60 * 60_000L
    }

    companion object {
        private val nonce = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val namePattern = Regex("SillyTavern-(?:Import-$nonce\\.zip|File-$nonce\\.tmp|Probe-$nonce\\.txt)")
        fun parse(raw: String?): TransferCleanupReceipt? {
            val parts = raw?.split('|') ?: return null
            if (parts.size != 2 && parts.size != 4 || !parts[1].matches(namePattern)) return null
            val time = parts[0].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            if (parts.size == 2) return TransferCleanupReceipt(time, parts[1])
            if (!parts[1].startsWith("SillyTavern-Import-") || parts[2] !in setOf("reviewed","handoff") || !parts[3].matches(nonce)) return null
            return TransferCleanupReceipt(time, parts[1], parts[2], parts[3])
        }
    }
}
