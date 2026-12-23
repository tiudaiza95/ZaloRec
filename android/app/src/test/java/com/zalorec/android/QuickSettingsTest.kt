package com.zalorec.android

import android.app.PendingIntent
import android.content.ComponentName
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.zalorec.android.data.AppSettings
import com.zalorec.android.service.ZaloCallAccessibilityService
import com.zalorec.android.service.ZaloRecTileService
import com.zalorec.android.ui.ResumeActivity
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseMode
import com.zalorec.android.util.PermissionHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowTileService
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35])
class QuickSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val sent = mutableListOf<PendingIntent>()

    // Robolectric has no SystemUI. Capture the actual Android framework's IQSService dispatch.
    private fun createTile(locked: Boolean): ZaloRecTileService {
        val tile = Robolectric.buildService(ZaloRecTileService::class.java).create().get()
        val field = TileService::class.java.getDeclaredField("mService").apply { isAccessible = true }
        field.set(tile, Proxy.newProxyInstance(field.type.classLoader, arrayOf(field.type)) { _, method, args ->
            if (method.name == "startActivity") sent.add(args.filterIsInstance<PendingIntent>().single())
            null
        })
        Shadow.extract<ShadowTileService>(tile).setLocked(locked)
        tile.onStartListening()
        return tile
    }

    @Test fun unlockedResumesByImmutableActivityIntent() = assertResume(false)
    @Test fun lockedResumesOnlyAfterRobolectricUnlock() = assertResume(true)

    private fun assertResume(locked: Boolean) {
        PermissionHelper.pauseForBanking(app)
        val tile = createTile(locked)
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
        assertEquals(PauseMode.OFF.tileLabel, tile.qsTile.subtitle)
        assertEquals(locked, tile.isLocked)
        tile.onClick()
        assertFalse(tile.isLocked)
        val target = sent.single()
        assertTrue(target.isImmutable)
        assertTrue(target.isActivity)
        target.send()
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(ComponentName(app, ResumeActivity::class.java), intent.component)
        assertEquals(PauseAction.RESUME.name, intent.action)
        assertTrue(AppSettings(app).bankSafePaused)
    }

    @Test fun staleUnlockedActionCannotStartResumeActivity() {
        val tile = createTile(true)
        assertEquals(PauseMode.SETUP.tileLabel, tile.qsTile.subtitle)
        val component = ComponentName(app, ZaloCallAccessibilityService::class.java)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            component.flattenToShortString())
        tile.onClick()
        assertTrue(sent.isEmpty())
        assertFalse(AppSettings(app).bankSafePaused)
        assertEquals(PauseMode.INACTIVE.tileLabel, tile.qsTile.subtitle)
        tile.onClick()
        assertTrue(sent.isEmpty())
        assertTrue(AppSettings(app).bankSafePaused)
        assertEquals(PauseMode.STOPPING.tileLabel, tile.qsTile.subtitle)
    }
}
