package com.zalorec.android.ui

import androidx.annotation.StringRes
import com.zalorec.android.R
import com.zalorec.android.util.PauseMode

internal enum class HomeAction(@param:StringRes val label: Int) {
    PAUSE(R.string.btn_bank_pause),
    RESUME(R.string.btn_bank_resume),
    ENABLE(R.string.home_enable),
    WAIT(R.string.home_wait),
    ACCESSIBILITY(R.string.btn_fix_accessibility),
    MICROPHONE(R.string.home_allow_mic),
    NOTIFICATIONS(R.string.home_allow_notifications)
}

/** A missing permission must never replace Pause while a service could still be running. */
internal data class HomeStatus(
    @param:StringRes val title: Int,
    @param:StringRes val detail: Int,
    val primary: HomeAction,
    val secondary: HomeAction? = null,
    val showRecorder: Boolean = false
) {
    fun accepts(action: HomeAction): Boolean =
        action != HomeAction.WAIT && (action == primary || action == secondary)
}

internal fun homeStatus(
    mode: PauseMode,
    hasMic: Boolean,
    hasNotifications: Boolean,
    autoRecord: Boolean,
    accessibilityEnabled: Boolean
): HomeStatus = when (mode) {
    PauseMode.ON -> HomeStatus(
        R.string.home_on, R.string.switch_home_auto, HomeAction.PAUSE,
        secondary = if (hasNotifications) null else HomeAction.NOTIFICATIONS,
        showRecorder = true
    )
    PauseMode.OFF -> HomeStatus(R.string.home_off, R.string.home_off_detail, HomeAction.RESUME)
    PauseMode.STOPPING -> HomeStatus(R.string.home_stopping, R.string.home_stopping_detail, HomeAction.WAIT)
    PauseMode.CHECK_SETTINGS -> HomeStatus(R.string.home_check, R.string.home_check_detail, HomeAction.ACCESSIBILITY)
    PauseMode.SETUP -> HomeStatus(
        R.string.home_setup,
        if (hasMic) R.string.home_setup_accessibility else R.string.home_setup_mic,
        if (hasMic) HomeAction.ENABLE else HomeAction.MICROPHONE,
        showRecorder = hasMic
    )
    PauseMode.INACTIVE -> HomeStatus(
        R.string.home_setup,
        when {
            !hasMic -> R.string.home_setup_mic
            !autoRecord -> R.string.home_auto_disabled
            !accessibilityEnabled -> R.string.home_setup_accessibility
            else -> R.string.home_unbound
        },
        HomeAction.PAUSE,
        secondary = when {
            !hasMic -> HomeAction.MICROPHONE
            !autoRecord -> null
            else -> HomeAction.ACCESSIBILITY
        },
        showRecorder = true
    )
}
