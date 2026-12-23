package com.zalorec.android

import android.Manifest
import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import com.zalorec.android.data.AppSettings
import com.zalorec.android.model.CallType
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.service.RecordingSessionController
import com.zalorec.android.service.VoipAudioMonitor
import com.zalorec.android.service.ZaloCallAccessibilityService
import com.zalorec.android.service.ZaloRecWidget
import com.zalorec.android.ui.ResumeActivity
import com.zalorec.android.ui.MainActivity
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseMode
import com.zalorec.android.util.PermissionHelper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.io.File

/** Exercise Android lifecycle boundaries without touching an attached phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35])
class BankPauseIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val component get() = ComponentName(app, ZaloCallAccessibilityService::class.java)

    @Before fun initialize() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        listService(false)
    }

    private fun listService(enabled: Boolean) {
        val other = "org.other/.Service"
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            if (enabled) "$other:${component.flattenToShortString()}" else other)
    }

    private fun connect(service: ZaloCallAccessibilityService) {
        // The framework normally calls this protected method through its binder.
        ZaloCallAccessibilityService::class.java.getDeclaredMethod("onServiceConnected").apply {
            isAccessible = true
            invoke(service)
        }
    }

    @Test fun noFalseOffBeforeBothSettingsAndServiceAreDown() {
        listService(true)
        val bound = Robolectric.buildService(ZaloCallAccessibilityService::class.java).create()
        connect(bound.get())
        assertEquals(PauseMode.ON, PermissionHelper.pauseMode(app))
        assertTrue(VoipAudioMonitor.isAttached())
        PermissionHelper.pauseForBanking(app)
        assertTrue(AppSettings(app).bankSafePaused)
        assertFalse(VoipAudioMonitor.isAttached())
        assertEquals(PauseMode.STOPPING, PermissionHelper.pauseMode(app))
        listService(false)
        assertEquals(PauseMode.STOPPING, PermissionHelper.pauseMode(app))
        bound.get().onUnbind(Intent())
        bound.destroy()
        assertEquals(PauseMode.OFF, PermissionHelper.pauseMode(app))
        assertTrue(AppSettings(app).disabledConfirmed)
        assertFalse(RecordingSessionController.hasCaptureResources())
        assertFalse(CallRecordingService.isServiceRunning)
    }

    @Test fun delayedBindAndStaleSettingsCannotUnpauseOrStartTheMonitor() {
        listService(true)
        PermissionHelper.pauseForBanking(app)
        val late = Robolectric.buildService(ZaloCallAccessibilityService::class.java).create()
        connect(late.get())
        assertTrue(AppSettings(app).bankSafePaused)
        assertFalse(VoipAudioMonitor.isAttached())
        late.destroy()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertEquals(PauseMode.CHECK_SETTINGS, PermissionHelper.pauseMode(app))
        listService(false)
        assertEquals(PauseMode.OFF, PermissionHelper.pauseMode(app))
    }

    @Test fun cancelledResumeKeepsLatchUntilSystemEnableAndBind() {
        PermissionHelper.pauseForBanking(app)
        val intent = Intent(app, ResumeActivity::class.java).setAction(PauseAction.RESUME.name)
        Robolectric.buildActivity(ResumeActivity::class.java, intent).create()
        val launched = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, launched.action)
        assertEquals(component.flattenToString(), launched.getStringExtra(":settings:fragment_args_key"))
        assertTrue(AppSettings(app).bankSafePaused)
        assertEquals(PauseMode.OFF, PermissionHelper.pauseMode(app))
        CallRecordingService.startStandby(app)
        assertNull(shadowOf(app).nextStartedService)
        listService(true)
        assertTrue(AppSettings(app).bankSafePaused)
        val bound = Robolectric.buildService(ZaloCallAccessibilityService::class.java).create()
        connect(bound.get())
        assertFalse(AppSettings(app).bankSafePaused)
        assertTrue(AppSettings(app).autoRecordZalo)
        assertEquals(PauseMode.ON, PermissionHelper.pauseMode(app))
        // A stale widget or tile intent must not open Settings again.
        Robolectric.buildActivity(ResumeActivity::class.java, intent).create()
        assertNull(shadowOf(app).nextStartedActivity)
        listService(false)
        bound.destroy()
        assertEquals(PauseMode.OFF, PermissionHelper.pauseMode(app))
        assertTrue(AppSettings(app).bankSafePaused)
    }

    @Test fun standbyAndQueuedManualStartsCannotSurvivePause() {
        val controller = Robolectric.buildService(CallRecordingService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(CallRecordingService.ACTION_START_STANDBY), 0, 1)
        assertTrue(RecordingSessionController.isStandbyActiveNow())
        assertTrue(VoipAudioMonitor.isAttached())
        PermissionHelper.pauseForBanking(app)
        assertFalse(RecordingSessionController.isStandbyActiveNow())
        assertFalse(VoipAudioMonitor.isAttached())
        service.onStartCommand(Intent(CallRecordingService.ACTION_START), 0, 2)
        service.onStartCommand(Intent(CallRecordingService.ACTION_START_STANDBY), 0, 3)
        assertFalse(RecordingSessionController.hasCaptureResources())
        assertFalse(VoipAudioMonitor.isAttached())
        controller.destroy()
        assertEquals(PauseMode.OFF, PermissionHelper.pauseMode(app))
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
    }

    @Test fun systemSwitchOffCanArriveAfterUnbindWithoutRestoringStandby() {
        listService(true)
        RecordingSessionController.setStandbyActive(true)
        val bound = Robolectric.buildService(ZaloCallAccessibilityService::class.java).create()
        connect(bound.get())
        bound.get().onUnbind(Intent())
        bound.destroy()
        CallRecordingService.startStandby(app)
        assertNull(shadowOf(app).nextStartedService)
        listService(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(PauseMode.OFF, PermissionHelper.pauseMode(app))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun homeResumeAndSettingsCannotStartStandbyWhenPaused() {
        AppSettings(app).lastUpdateCheckMs = System.currentTimeMillis()
        PermissionHelper.pauseForBanking(app)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        activity.ensureStandbyIfReady()
        assertEquals("ĐANG TẮT", activity.findViewById<TextView>(R.id.tvStatusTitle).text.toString())
        assertFalse(activity.findViewById<android.view.View>(R.id.swAutoRecord).isEnabled)
        assertNull(shadowOf(app).nextStartedService)
        activity.findViewById<Button>(R.id.btnToggle).performClick()
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(app).nextStartedActivity.action)
        controller.pause().resume()
        assertTrue(AppSettings(app).bankSafePaused)
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().stop().destroy()
    }

    @Test fun pauseSavesAShortSegmentAndReleasesCaptureBeforeDisconnect() {
        listService(true)
        val bound = Robolectric.buildService(ZaloCallAccessibilityService::class.java).create()
        connect(bound.get())
        val started = RecordingSessionController.startRecording(bound.get(), true, "Test", CallType.VOICE)
        assertTrue(started.exceptionOrNull().toString(), started.isSuccess)
        // ShadowMediaRecorder captures no real audio. Supply a stand-in for the finalized file.
        val file = requireNotNull(RecordingSessionController.currentFile())
        file.writeBytes(ByteArray(1024))
        assertTrue(RecordingSessionController.hasCaptureResources())
        PermissionHelper.pauseForBanking(app)
        assertFalse(RecordingSessionController.isRecordingNow())
        assertFalse(RecordingSessionController.hasCaptureResources())
        assertFalse(VoipAudioMonitor.isAttached())
        assertTrue(file.isFile)
        assertTrue(File(file.path + ".json").isFile)
        listService(false)
        bound.destroy()
        assertEquals(PauseMode.OFF, PermissionHelper.pauseMode(app))
    }

    @Test fun widgetReflectsBindingAndPauseAndOnlyOpensSettingsOnResume() {
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val id = manager.createWidget(ZaloRecWidget::class.java, R.layout.widget_zalorec)
        fun button() = manager.getViewFor(id).findViewById<Button>(R.id.widgetToggle)
        listService(true)
        val bound = Robolectric.buildService(ZaloCallAccessibilityService::class.java).create()
        connect(bound.get())
        assertEquals(app.getString(R.string.widget_on), button().text.toString())
        ZaloRecWidget().onReceive(app, Intent(PauseAction.PAUSE.name))
        assertEquals(app.getString(R.string.widget_stopping), button().text.toString())
        listService(false)
        bound.destroy()
        assertEquals(app.getString(R.string.widget_off), button().text.toString())
        button().performClick()
        assertEquals(PauseAction.RESUME.name, shadowOf(app).nextStartedActivity.action)
        assertTrue(AppSettings(app).bankSafePaused)
    }
}
