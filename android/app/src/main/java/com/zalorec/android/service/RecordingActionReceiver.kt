package com.zalorec.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles notification action taps (Stop & Save, Add Bookmark, Quick Record, Stop Standby)
 * from any screen or lockscreen state without hitting Android 8+/14+ background service limits.
 */
class RecordingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            CallRecordingService.ACTION_STOP -> CallRecordingService.stopActiveRecording(context)
            CallRecordingService.ACTION_BOOKMARK -> CallRecordingService.addBookmarkNow(context)
            CallRecordingService.ACTION_START_MANUAL -> CallRecordingService.triggerManualFromService(context)
            CallRecordingService.ACTION_STOP_STANDBY -> CallRecordingService.stopStandby(context)
        }
    }
}
