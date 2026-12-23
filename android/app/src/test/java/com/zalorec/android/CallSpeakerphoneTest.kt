package com.zalorec.android

import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.zalorec.android.audio.CallSpeakerphone
import com.zalorec.android.audio.CallSpeakerphone.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSpeakerphoneTest {
    private val ear = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
    private val loud = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    private val builtIns = listOf(ear, loud)

    private fun route(
        current: Int? = ear, legacy: Boolean = false, outputs: List<Int> = builtIns,
        available: List<Int> = builtIns, mode: Int = AudioManager.MODE_IN_COMMUNICATION, sdk: Int = 36
    ) = CallSpeakerphone.classify(sdk, mode, outputs, available, current, legacy)

    @Test fun onOrUnknownIsNeverTreatedAsOff() {
        assertEquals(Route.EARPIECE, route())
        assertEquals(Route.SPEAKER, route(loud))
        assertEquals(Route.SPEAKER, route(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE))
        assertEquals(Route.SPEAKER, route(legacy = true))
        assertEquals(Route.BLOCKED, route(null))
        assertEquals(Route.BLOCKED, route(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(Route.BLOCKED, route(outputs = emptyList()))
        assertEquals(Route.BLOCKED, route(outputs = listOf(loud)))
        assertEquals(Route.BLOCKED, route(available = emptyList()))
        assertEquals(Route.BLOCKED, route(mode = AudioManager.MODE_IN_CALL))
        assertEquals(Route.BLOCKED, route(mode = AudioManager.MODE_NORMAL))
        assertEquals(Route.EARPIECE, route(null, sdk = 24, available = emptyList()))
        assertEquals(Route.SPEAKER, route(null, legacy = true, sdk = 30, available = emptyList()))
    }

    @Test fun eitherInventoryCanVetoRoutingEvenWhileEarpieceIsStillActive() {
        listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST,
            AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_UNKNOWN
        ).forEach { type ->
            assertEquals("output $type", Route.BLOCKED, route(outputs = builtIns + type))
            assertEquals("available $type", Route.BLOCKED, route(available = builtIns + type))
        }
    }

    private var nextRoute = Route.EARPIECE
    private var enabled = true
    private var accepted = true
    private var requests = 0
    private var releases = 0
    private val results = mutableListOf<Boolean>()
    private fun call() = CallSpeakerphone(0, { enabled }, { nextRoute },
        { requests++; accepted }, { releases++ }, { results.add(it) })

    @Test fun neverClearsSpeakerphoneOwnedByZaloOrTheUser() {
        val call = call()
        assertFalse(call.update(1_499L, true))
        nextRoute = Route.SPEAKER
        assertFalse(call.update(1_500L, true))
        nextRoute = Route.EARPIECE
        assertFalse(call.update(3_000L, true))
        call.close()
        assertEquals(0, requests)
        assertEquals(0, releases)
        assertTrue(results.isEmpty())
    }

    @Test fun noRequestWithoutReliableRouteConsentAndCallEvidence() {
        nextRoute = Route.BLOCKED
        assertFalse(call().update(1_500L, true))
        nextRoute = Route.EARPIECE
        assertFalse(call().update(1_500L, false))
        enabled = false
        assertFalse(call().update(1_500L, true))
        val unavailable = CallSpeakerphone(0, { true }, { error("unavailable") },
            { requests++; true }, { releases++ })
        assertFalse(unavailable.update(1_500L, true))
        assertEquals(0, requests)
        assertEquals(0, releases)
    }

    @Test fun asyncAcceptanceWaitsAndUserSwitchBackIsFinal() {
        val call = call()
        assertFalse(call.update(1_500L, true))
        assertFalse(call.update(2_499L, true))
        assertEquals(1, requests)
        assertTrue(results.isEmpty())
        nextRoute = Route.SPEAKER
        assertFalse(call.update(2_500L, true))
        assertFalse(call.update(3_500L, true))
        assertEquals(0, releases)
        nextRoute = Route.EARPIECE
        assertFalse(call.update(4_500L, true))
        assertFalse(call.update(6_000L, true))
        call.close()
        assertEquals(1, releases)
        assertEquals(1, requests)
        assertEquals(listOf(true), results)
    }

    @Test fun headsetConnectionCancelsAnOutstandingRequestWithoutHint() {
        val call = call()
        call.update(1_500L, true)
        nextRoute = Route.BLOCKED
        assertFalse(call.update(2_500L, true))
        nextRoute = Route.EARPIECE
        assertFalse(call.update(5_000L, true))
        assertEquals(1, requests)
        assertEquals(1, releases)
        assertTrue(results.isEmpty())
    }

    @Test fun ineffectiveRequestIsWithdrawnAndShowsOnlyManualHint() {
        val call = call()
        assertFalse(call.update(1_500L, true))
        assertTrue(call.update(2_500L, true))
        assertTrue(call.update(2_750L, true))
        assertTrue(call.update(3_500L, true))
        assertEquals(1, releases)
        nextRoute = Route.SPEAKER
        assertFalse(call.update(4_500L, true))
        call.close()
        assertEquals(1, requests)
        assertEquals(1, releases)
        assertEquals(listOf(false), results)
    }

    @Test fun rejectedRequestNeverTriggersLegacyRoutingOrRelease() {
        accepted = false
        val call = call()
        call.update(1_500L, true)
        assertTrue(call.update(2_500L, true))
        enabled = false
        assertFalse(call.update(3_500L, true))
        call.close()
        assertEquals(1, requests)
        assertEquals(0, releases)
        assertEquals(listOf(false), results)
    }

    @Test fun stopDuringPendingRequestReleasesExactlyOnceAndIgnoresLateTicks() {
        val call = call()
        call.update(1_500L, true)
        call.close()
        call.close()
        assertFalse(call.update(2_500L, true))
        assertEquals(1, requests)
        assertEquals(1, releases)
        assertTrue(results.isEmpty())
    }
}
