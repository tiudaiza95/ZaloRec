package com.zalorec.android

import com.zalorec.android.service.acceptsWidgetPause
import com.zalorec.android.service.widgetStyle
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ZaloRecWidgetTest {
    @Test fun stalePauseAndRefreshTapsNeverReverseState() {
        for (mode in PauseMode.entries) {
            assertEquals(mode == PauseMode.ON || mode == PauseMode.INACTIVE,
                acceptsWidgetPause(PauseAction.PAUSE.name, mode))
            assertFalse(acceptsWidgetPause(PauseAction.WAIT.name, mode))
            assertFalse(acceptsWidgetPause(PauseAction.RESUME.name, mode))
            assertFalse(acceptsWidgetPause(PauseAction.REVIEW.name, mode))
            assertFalse(acceptsWidgetPause(null, mode))
        }
    }

    @Test fun onlyConfirmedStatesHaveDefinitiveLabels() {
        for (mode in PauseMode.entries) {
            val style = mode.widgetStyle()
            assertEquals(mode == PauseMode.ON, style.label == R.string.widget_on)
            assertEquals(mode == PauseMode.OFF, style.label == R.string.widget_off)
            assertEquals(mode == PauseMode.ON, style.background == R.drawable.widget_on)
            assertEquals(mode in listOf(PauseMode.CHECK_SETTINGS, PauseMode.INACTIVE, PauseMode.STOPPING),
                style.background == R.drawable.widget_warning)
        }
    }
}
