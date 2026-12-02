package app.tavernbridge.launcher.identity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlin.concurrent.thread

/** Redraw existing widgets and shortcuts when an old install upgrades to the new default artwork. */
class IdentityPackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        thread(name = "identity-update") {
            try {
                IdentitySurfaces.refresh(app)
            } catch (error: RuntimeException) {
                Log.w("IdentityUpdate", "Could not refresh launcher surfaces", error)
            } finally {
                pending.finish()
            }
        }
    }
}
