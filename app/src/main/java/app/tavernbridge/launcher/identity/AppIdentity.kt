package app.tavernbridge.launcher.identity

import androidx.annotation.DrawableRes
import app.tavernbridge.launcher.R

enum class AppIdentity(
    val title: String,
    @get:DrawableRes val iconRes: Int,
    @get:DrawableRes val smallIconRes: Int,
    val discreet: Boolean,
    internal val aliasPrefix: String,
) {
    CLASSIC("클래식", R.mipmap.ic_identity_classic, R.drawable.ic_identity_classic_mono, false, "Classic"),
    DEFAULT("기본", R.mipmap.ic_identity_default, R.drawable.ic_identity_default_mono, false, "Default"),
    MEMO("메모장", R.mipmap.ic_identity_memo, R.drawable.ic_identity_memo_mono, true, "Memo"),
    CALENDAR("캘린더", R.mipmap.ic_identity_calendar, R.drawable.ic_identity_calendar_mono, true, "Calendar"),
}
