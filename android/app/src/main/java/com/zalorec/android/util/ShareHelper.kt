package com.zalorec.android.util

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.model.RecordingItem

object ShareHelper {

    fun shareAudioToZaloOrChooser(context: Context, item: RecordingItem, preferZalo: Boolean = true) {
        if (!item.file.isFile) {
            Toast.makeText(context, "Không tìm thấy file ghi âm.", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", item.file)
        } catch (e: Exception) {
            Toast.makeText(context, "Không thể tạo liên kết chia sẻ file.", Toast.LENGTH_SHORT).show()
            return
        }

        val caption = "Ghi âm cuộc gọi Zalo: ${item.callerName} (${CallTitleParser.formatDuration(item.durationSec)})"
        val baseIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, caption)
            putExtra(Intent.EXTRA_TEXT, caption)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        if (preferZalo && PermissionHelper.isZaloInstalled(context)) {
            val zaloIntent = Intent(baseIntent).apply {
                setPackage("com.zing.zalo")
            }
            try {
                context.startActivity(zaloIntent)
                return
            } catch (_: Exception) {
                // Fall back to system chooser if Zalo rejects direct audio intent
            }
        }

        try {
            context.startActivity(Intent.createChooser(baseIntent, "Gửi file ghi âm qua..."))
        } catch (_: Exception) {
            Toast.makeText(context, "Không tìm thấy ứng dụng để gửi file.", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareMinutesText(context: Context, repo: RecordingRepository, item: RecordingItem) {
        val text = repo.formatCallMinutes(item)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Biên bản cuộc gọi: ${item.callerName}")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        if (PermissionHelper.isZaloInstalled(context)) {
            val zaloIntent = Intent(intent).apply { setPackage("com.zing.zalo") }
            try {
                context.startActivity(zaloIntent)
                return
            } catch (_: Exception) {
            }
        }
        context.startActivity(Intent.createChooser(intent, "Gửi biên bản cuộc gọi qua..."))
    }
}
