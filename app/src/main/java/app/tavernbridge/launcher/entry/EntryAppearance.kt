package app.tavernbridge.launcher.entry

import android.content.Context
import app.tavernbridge.launcher.R
import app.tavernbridge.launcher.identity.AppIdentity

internal fun AppIdentity.displayName(context: Context) = if (discreet) title else context.getString(R.string.app_name)

/** Only the wording changes. Every entry still opens the same in-app confirmation. */
internal fun LauncherEntryAction.label(context: Context, identity: AppIdentity): String =
    if (identity.discreet) when (this) {
        LauncherEntryAction.START -> "시작"
        LauncherEntryAction.STOP -> "종료"
        LauncherEntryAction.OPEN -> "열기"
    } else context.getString(when (this) {
        LauncherEntryAction.START -> R.string.entry_start
        LauncherEntryAction.STOP -> R.string.entry_stop
        LauncherEntryAction.OPEN -> R.string.entry_open
    })
