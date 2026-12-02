package app.tavernbridge.launcher.entry

import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import app.tavernbridge.launcher.identity.AppIdentity
import app.tavernbridge.launcher.identity.AppIdentityManager

enum class PinShortcutResult { REQUESTED, UNSUPPORTED, FAILED }

class LauncherShortcutInstaller(private val context: Context) {
    private fun id(action: LauncherEntryAction) = "st-launcher-${action.name.lowercase()}"

    internal fun shortcut(action: LauncherEntryAction, identity: AppIdentity): ShortcutInfo {
        val label = action.label(context, identity)
        val shownLabel = if (identity.discreet) "${identity.title} $label" else label
        val builder = ShortcutInfo.Builder(context, id(action))
            .setShortLabel(shownLabel)
            .setLongLabel(shownLabel)
            .setIcon(Icon.createWithResource(context, identity.iconRes))
            .setIntent(LauncherEntryIntents.entryIntent(context, action))
        // Move pinned shortcuts' launcher association to the newly enabled MAIN alias,
        // not their stable destination (which requires an in-app confirmation).
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.let(builder::setActivity)
        return builder.build()
    }

    internal fun refreshPinned(): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return true
        val pinned = manager.pinnedShortcuts.filterNot { it.isImmutable }.map { it.id }.toSet()
        val identity = AppIdentityManager.current(context)
        val updates = LauncherEntryAction.entries.filter { id(it) in pinned }.map { shortcut(it, identity) }
        return updates.isEmpty() || manager.updateShortcuts(updates)
    }

    /** REQUESTED means Android received the request, not that the user pinned the shortcut. */
    fun requestPin(action: LauncherEntryAction): PinShortcutResult = try {
        val manager = context.getSystemService(ShortcutManager::class.java)
        if (manager?.isRequestPinShortcutSupported != true) {
            PinShortcutResult.UNSUPPORTED
        } else {
            val shortcut = shortcut(action, AppIdentityManager.current(context))
            if (manager.requestPinShortcut(shortcut, null)) PinShortcutResult.REQUESTED else PinShortcutResult.FAILED
        }
    } catch (_: RuntimeException) {
        PinShortcutResult.FAILED
    }
}
