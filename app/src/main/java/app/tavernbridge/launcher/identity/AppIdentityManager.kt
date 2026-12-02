package app.tavernbridge.launcher.identity

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi

/** Enabled component overrides persist across process restarts and app updates. No backed-up preference
 * can advertise an identity that was never actually installed on the new device. */
object AppIdentityManager {
    private var cached: AppIdentity? = null

    @Synchronized
    fun current(context: Context): AppIdentity = cached ?: readCurrent(context)

    internal fun readCurrent(context: Context): AppIdentity {
        return try {
            val aliases = SystemAliases(context)
            val visible = aliases.snapshot()
            val best = chooseIdentity(visible)
            // Only a legacy (pre-33) process interruption or an external override can leave a
            // mixed pair. Reconcile on cold start, not on every Compose redraw/notification.
            if (aliases.apply(visible, best)) cached = best
            best
        } catch (_: RuntimeException) {
            AppIdentity.DEFAULT
        }
    }

    @Synchronized
    fun select(context: Context, choice: AppIdentity): Boolean {
        cached = null
        return try {
            val aliases = SystemAliases(context)
            val before = aliases.snapshot()
            if (aliases.apply(before, choice)) {
                cached = choice
                true
            } else {
                // Legacy changes are individual Binder calls. Re-enable the former pair first if
                // the operation failed; never disable the last working launcher as a rollback.
                if (Build.VERSION.SDK_INT < 33) aliases.apply(aliases.snapshot(), chooseIdentity(before))
                false
            }
        } catch (_: RuntimeException) {
            false
        }
    }
}

internal data class IdentityAlias(val identity: AppIdentity, val share: Boolean) {
    val manifestEnabled get() = identity == AppIdentity.DEFAULT
    val className get() = "app.tavernbridge.launcher.identity." + identity.aliasPrefix + if (share) "Share" else "Home"
}

private val allAliases = AppIdentity.entries.flatMap { listOf(IdentityAlias(it, false), IdentityAlias(it, true)) }

internal fun chooseIdentity(visible: Map<IdentityAlias, Boolean>): AppIdentity {
    // On a broken installation, prefer a complete pair. If two pairs are complete after process
    // death, keep a discreet pair rather than reveal the branded name.
    val priority = AppIdentity.entries.sortedBy { if (it.discreet) 0 else 1 }
    fun active(id: AppIdentity, share: Boolean) = visible[IdentityAlias(id, share)] == true
    return priority.firstOrNull { active(it, false) && active(it, true) }
        ?: priority.firstOrNull { active(it, false) }
        ?: priority.firstOrNull { active(it, true) }
        ?: AppIdentity.DEFAULT
}

internal fun aliasChanges(visible: Map<IdentityAlias, Boolean>, choice: AppIdentity): List<IdentityAlias> =
    allAliases.filter { visible.getValue(it) != (it.identity == choice) }.sortedBy { it.identity != choice }

private class SystemAliases(context: Context) {
    private val pm = context.packageManager
    private val pkg = context.packageName

    fun snapshot() = allAliases.associateWith {
        when (pm.getComponentEnabledSetting(component(it))) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> it.manifestEnabled
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }
    }

    private fun component(alias: IdentityAlias) = ComponentName(pkg, alias.className)

    fun apply(visible: Map<IdentityAlias, Boolean>, choice: AppIdentity): Boolean {
        val changes = aliasChanges(visible, choice).map { alias ->
            val enable = alias.identity == choice
            val state = when {
                enable == alias.manifestEnabled -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                enable -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            component(alias) to state
        }
        if (changes.isEmpty()) return true
        return try {
            if (Build.VERSION.SDK_INT >= 33) applyAtomic(changes)
            else changes.forEach { (component, state) ->
                pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    @RequiresApi(33)
    private fun applyAtomic(changes: List<Pair<ComponentName, Int>>) {
        pm.setComponentEnabledSettings(changes.map { (component, state) ->
            PackageManager.ComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
        })
    }
}
