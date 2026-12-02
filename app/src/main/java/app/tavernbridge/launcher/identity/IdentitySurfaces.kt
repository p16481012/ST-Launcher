package app.tavernbridge.launcher.identity

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import android.util.Log
import app.tavernbridge.launcher.data.BackupJobs
import app.tavernbridge.launcher.entry.LauncherShortcutInstaller
import app.tavernbridge.launcher.entry.LauncherTileService
import app.tavernbridge.launcher.entry.LauncherWidgetProvider

/** Repaint only. Never create shortcuts/widgets/alerts or dispatch an entry action. */
internal object IdentitySurfaces {
    fun refresh(context: Context): Boolean {
        val app = context.applicationContext
        var updated = true
        fun attempt(surface: String, block: () -> Unit) {
            try {
                block()
            } catch (e: RuntimeException) {
                updated = false
                Log.w("IdentitySurfaces", "Could not refresh $surface", e)
            }
        }
        attempt("notifications") { BackupJobs.refreshAppearance(app) }
        attempt("widgets") { LauncherWidgetProvider.refresh(app) }
        attempt("shortcuts") { if (!LauncherShortcutInstaller(app).refreshPinned()) updated = false }
        attempt("tile") { TileService.requestListeningState(app, ComponentName(app, LauncherTileService::class.java)) }
        return updated
    }
}
