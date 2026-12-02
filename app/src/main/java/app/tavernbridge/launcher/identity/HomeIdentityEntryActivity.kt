package app.tavernbridge.launcher.identity

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import app.tavernbridge.launcher.MainActivity

/** Home aliases can be disabled. Never use them as the base component of the actual app task. */
class HomeIdentityEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Build our own explicit intent: a launcher icon only opens the app, never forwards
        // third-party extras or URIs. Reuse its existing task without clearing its navigation.
        startActivity(Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
