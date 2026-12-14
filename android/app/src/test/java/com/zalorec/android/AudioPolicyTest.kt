package com.zalorec.android

import android.media.AudioDeviceInfo
import android.os.Build
import com.zalorec.android.audio.AudioCaptureEngine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPolicyTest {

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
}
