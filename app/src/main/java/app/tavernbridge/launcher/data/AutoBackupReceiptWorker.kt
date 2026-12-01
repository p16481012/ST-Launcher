package app.tavernbridge.launcher.data

import android.app.NotificationManager
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.tavernbridge.launcher.model.BackupRequestCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One short read per invocation. Even after process death, never starts a backup.
 * Storage retention requires a verified receipt and remains separate from observing failure. */
class AutoBackupReceiptWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c,p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val c = applicationContext
        val s = BackupJobState(c)
        val id = inputData.getString("id") ?: return@withContext Result.success()
        val pending = BackupRequestCodec.decode(s.prefs.getString("pending",null))?.takeIf { it.id == id }
        val candidate = s.prefs.getString("prune_after",null)
        if (pending == null && candidate?.substringBefore('|') != id) return@withContext Result.success()
        val repo = LauncherRepository(c)
        val age = (System.currentTimeMillis() - s.prefs.getLong("handoff_at",0)).coerceAtLeast(0)
        suspend fun terminal(kind:String, code:String, clear:Boolean = true) = BackupJobState.receiptGate.withLock {
            if (BackupRequestCodec.decode(s.prefs.getString("pending",null))?.id == id) {
                if (clear || s.prefs.getString("deferred_observation",null) != id) {
                    BackupJobs.record(c,s,kind,if(code.isEmpty()) "" else JobPolicy.failureDetail(code),code,clear)
                    if (!clear) s.prefs.edit().putString("deferred_observation",id).apply()
                }
            }
        }
        suspend fun observeLater(): Result {
            if (age < JobPolicy.OBSERVE_LIMIT) return Result.retry()
            // Could not read Termux: keep the UUID even after the observer budget.
            // A subsequent launcher visit or periodic run can still verify the ZIP.
            terminal("failed","AUTO_UNCONFIRMED",clear=false)
            return Result.success()
        }
        try {
            withTimeoutOrNull(120_000) {
                val env = repo.inspect()
                if (pending != null) {
                    val checked = BackupJobs.recoverPublished(c,repo,pending)
                    if (checked?.done == null) {
                        if (checked?.status == "unavailable") return@withTimeoutOrNull observeLater()
                        val p = if (env.operationActive && checked?.status == "running") repo.readProgress(true) else null
                        val processing = p?.backupRequestId == id && p.status == "running"
                        val outcome = JobPolicy.observed(checked?.status.orEmpty(),if (processing) 0L else age)
                        if (outcome != null) {
                            terminal(outcome.first,outcome.second)
                            return@withTimeoutOrNull Result.success()
                        }
                        // Only show measured progress belonging to this exact UUID.
                        if (p?.backupRequestId == id && p.measuredPercent != null)
                            BackupJobs.notify(c,2132,BackupJobs.AUTO,"자동 백업 중","${p.measuredPercent}% · Termux에서 진행 중이에요.")
                        return@withTimeoutOrNull Result.retry()
                    }
                }
                val token = s.prefs.getString("prune_after",null)
                if (token?.substringBefore('|') == id) {
                    val newest = JobPolicy.receipt("backup_receipt="+token.substringAfter('|'))
                    if (newest != null && s.enabled) prune(repo,s,c,newest)
                    BackupJobState.receiptGate.withLock {
                        if (s.prefs.getString("prune_after",null)==token) s.prefs.edit().remove("prune_after").apply()
                    }
                }
                Result.success()
            } ?: observeLater()
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            observeLater()
        }.let { result ->
            if (result == Result.success()) c.getSystemService(NotificationManager::class.java)?.cancel(2132)
            result
        }
    }
    private suspend fun prune(repo: LauncherRepository, s: BackupJobState, c: Context, newest: Pair<String,String>) {
        val archives = repo.listBackups()
        val notes = BackupMetadataStore(c,"termux:~/storage/downloads")
        BackupJobState.annotationGate.withLock {
            if (!s.enabled || archives.none { it.fileName == newest.first && it.revision == newest.second }) return
            val victims = JobPolicy.prune(archives,s.receipts(),notes.loadAll(archives.map { it.fileName }),s.keep)
            if (victims.isNotEmpty() && victims.size <= 200 && victims.none { it.fileName == newest.first } && repo.deleteBackupsChecked(victims,newest).isSuccess) {
                val ed = s.prefs.edit()
                victims.forEach { ed.remove("auto:" + it.fileName) }
                ed.apply()
            }
        }
    }
}
