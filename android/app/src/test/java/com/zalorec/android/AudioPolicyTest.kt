package com.zalorec.android

import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.os.Build
import com.zalorec.android.audio.AudioCaptureEngine
import com.zalorec.android.model.AudioSourceOption
import com.zalorec.android.util.SilenceRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPolicyTest {

    @Test
    fun rawSourceSilencedForTwoInteractiveSecondsRetriesVoiceRecognitionOnce() {
        val voice = MediaRecorder.AudioSource.VOICE_RECOGNITION
        val mic = MediaRecorder.AudioSource.MIC
        val voip = MediaRecorder.AudioSource.VOICE_COMMUNICATION
        val raw = MediaRecorder.AudioSource.UNPROCESSED
        fun order(option: AudioSourceOption) = AudioCaptureEngine.buildSourcePriority(option).map { it.first }
        assertEquals(listOf(raw, voice, mic, voip), order(AudioSourceOption.UNPROCESSED))
        val recovery = SilenceRecovery(true)
        assertTrue(recovery.update(0L, true, true).logSilence)
        assertFalse(recovery.beginRetry(1_999L, true, true))
        assertTrue(recovery.beginRetry(2_000L, true, true))
        assertEquals(listOf(voice, mic, voip), order(AudioCaptureEngine.RECOVERY_SOURCE))
        recovery.update(2_500L, true, true)
        assertFalse(recovery.beginRetry(4_500L, true, true))
        assertTrue(recovery.hadWarning)
    }

    @Test
    fun bleBroadcastCountsAsBluetoothStartingWithApi33() {
        assertFalse(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_BLE_BROADCAST, 32))
        assertTrue(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_BLE_BROADCAST, 33))
    }

    @Test
    fun doesNotForceSpeakerOverHearingAidsOrUsbAudio() {
        assertTrue(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_HEARING_AID, 28))
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_BLE_SPEAKER, 31))
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE, 24))
        assertFalse(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_HEARING_AID, 27))
    }

    @Test
    fun headsetAndBluetoothDetectionCoversAllRelevantDeviceTypes() {
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET, Build.VERSION_CODES.N))
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, Build.VERSION_CODES.N))
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, Build.VERSION_CODES.N))
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, Build.VERSION_CODES.N))
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET, Build.VERSION_CODES.O))
        assertTrue(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET, Build.VERSION_CODES.S))

        assertFalse(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertFalse(AudioCaptureEngine.isHeadsetOrBluetoothDeviceType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))

        assertTrue(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, Build.VERSION_CODES.N))
        assertTrue(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, Build.VERSION_CODES.N))
        assertTrue(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET, Build.VERSION_CODES.S))
        assertFalse(AudioCaptureEngine.isBluetoothDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }

    @Test
    fun sourcePriorityRespectsUserSelectionWithSafeFallbacks() {
        assertEquals(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            AudioCaptureEngine.buildSourcePriority(AudioSourceOption.AUTO).first().first
        )
        assertEquals(
            MediaRecorder.AudioSource.UNPROCESSED,
            AudioCaptureEngine.buildSourcePriority(AudioSourceOption.UNPROCESSED).first().first
        )
        assertEquals(
            MediaRecorder.AudioSource.MIC,
            AudioCaptureEngine.buildSourcePriority(AudioSourceOption.MIC).first().first
        )
        assertEquals(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            AudioCaptureEngine.buildSourcePriority(AudioSourceOption.VOICE_COMMUNICATION).first().first
        )
        assertEquals(
            MediaRecorder.AudioSource.CAMCORDER,
            AudioCaptureEngine.buildSourcePriority(AudioSourceOption.CAMCORDER).first().first
        )
        assertEquals(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            AudioCaptureEngine.buildSourcePriority(AudioSourceOption.UNPROCESSED)[1].first
        )
    }
}
