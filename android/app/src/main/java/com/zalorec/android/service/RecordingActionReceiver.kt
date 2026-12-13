package com.zalorec.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles notification action taps (Stop & Save, Add Bookmark) from any screen/lockscreen state
 * via BroadcastReceiver so Android 8+/14+ never rejects background service starts.
 */
class RecordingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            CallRecordingService.ACTION_STOP -> CallRecordingService.stopEverything(context)
            CallRecordingService.ACTION_BOOKMARK -> CallRecordingService.addBookmarkNow(context)
        }
    }
}
