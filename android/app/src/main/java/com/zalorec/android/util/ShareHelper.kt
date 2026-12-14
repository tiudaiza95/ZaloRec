package com.zalorec.android.util

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import com.zalorec.android.model.RecordingItem

object ShareHelper {

    fun shareAudioToZaloOrChooser(context: Context, item: RecordingItem) {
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
            type = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.file.extension.lowercase()) ?: "audio/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, caption)
            putExtra(Intent.EXTRA_TEXT, caption)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        if (PermissionHelper.isZaloInstalled(context)) {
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
}
