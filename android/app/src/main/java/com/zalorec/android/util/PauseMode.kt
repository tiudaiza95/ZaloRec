package com.zalorec.android.util

enum class PauseAction { PAUSE, RESUME, WAIT, REVIEW }

enum class PauseMode(val action: PauseAction, val tileLabel: String) {
    ON(PauseAction.PAUSE, "Đang bật"),
    OFF(PauseAction.RESUME, "Đang tắt"),
    STOPPING(PauseAction.WAIT, "Đang dừng…"),
    CHECK_SETTINGS(PauseAction.REVIEW, "Kiểm tra Trợ năng"),
    SETUP(PauseAction.RESUME, "Cần thiết lập"),
    INACTIVE(PauseAction.PAUSE, "Chạm để tạm tắt")
}

internal enum class ConnectionDecision { ACCEPT, DISABLE, RESUME }

/** The settings entry and the live binding can disappear in either order. */
internal object PausePolicy {
    fun resolve(
        paused: Boolean, listed: Boolean?, connected: Boolean, busy: Boolean,
        hasMic: Boolean, auto: Boolean, waiting: Boolean
    ): PauseMode = when {
        paused && listed == false && !connected && !busy -> PauseMode.OFF
        paused && waiting -> PauseMode.STOPPING
        paused -> PauseMode.CHECK_SETTINGS
        connected && listed == true && hasMic && auto -> PauseMode.ON
        connected || busy || listed != false -> PauseMode.INACTIVE
        else -> PauseMode.SETUP
    }

    // A confirmed OFF followed by a fresh system enable and a bind is required.
    // Opening Settings and backing out, reboot, and a late bind are insufficient.
    fun onBind(paused: Boolean, confirmedOff: Boolean, listed: Boolean?): ConnectionDecision = when {
        !paused -> ConnectionDecision.ACCEPT
        confirmedOff && listed == true -> ConnectionDecision.RESUME
        else -> ConnectionDecision.DISABLE
    }

    fun actionAfterUnlock(request: PauseAction, current: PauseMode): PauseAction =
        if (request == current.action) request else PauseAction.WAIT
}
