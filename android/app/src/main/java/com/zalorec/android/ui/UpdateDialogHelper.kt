package com.zalorec.android.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.databinding.DialogUpdateBinding
import com.zalorec.android.update.AppReleaseInfo
import com.zalorec.android.update.AppUpdater
import com.zalorec.android.update.UpdateInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object UpdateDialogHelper {

    fun show(
        activity: Activity,
        lifecycleOwner: LifecycleOwner,
        manifestUrl: String,
        release: AppReleaseInfo,
        resolvedApkUrl: String
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val binding = DialogUpdateBinding.inflate(LayoutInflater.from(activity))
        binding.tvUpdateTitle.text = "Đã có phiên bản mới v${release.version}"
        binding.tvUpdateNotes.text = release.notes.ifBlank {
            "Bản cập nhật mới giúp ghi âm Zalo ổn định hơn và sửa lỗi."
        }
        binding.btnUpdateLater.visibility = if (release.forceUpdate) View.GONE else View.VISIBLE

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setCancelable(!release.forceUpdate)
            .create()

        var download: kotlinx.coroutines.Job? = null

        binding.btnUpdateLater.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnUpdateAction.setOnClickListener {
            binding.btnUpdateAction.isEnabled = false
            binding.btnUpdateAction.text = "ĐANG TẢI..."
            binding.progressUpdate.visibility = View.VISIBLE
            binding.progressUpdate.progress = 0
            binding.tvUpdateStatus.visibility = View.VISIBLE
            binding.tvUpdateStatus.text = "Đang tải bản cập nhật v${release.version}..."

            download = lifecycleOwner.lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    val job = coroutineContext[kotlinx.coroutines.Job]
                    AppUpdater.downloadVerifiedApk(
                        context = activity.applicationContext,
                        manifestUrl = manifestUrl,
                        apkUrl = resolvedApkUrl,
                        expectedSha256 = release.apkSha256
                    ) { pct ->
                        if (job?.isActive == false) throw kotlinx.coroutines.CancellationException()
                        activity.runOnUiThread {
                            if (dialog.isShowing) {
                                binding.progressUpdate.progress = pct
                                binding.tvUpdateStatus.text = "Đang tải: $pct%"
                            }
                        }
                    }
                }
                if (!dialog.isShowing) return@launch
                res.onSuccess { file ->
                    binding.btnUpdateAction.isEnabled = true
                    binding.btnUpdateAction.text = "CÀI ĐẶT NGAY"
                    launchInstall(activity, binding, file)
                }.onFailure { err ->
                    binding.btnUpdateAction.isEnabled = true
                    binding.btnUpdateAction.text = "THỬ LẠI"
                    binding.tvUpdateStatus.text = err.message ?: "Tải bản cập nhật thất bại."
                }
            }
        }

        dialog.showUntilDestroyed(lifecycleOwner) { download?.cancel() }
    }

    private fun launchInstall(activity: Activity, binding: DialogUpdateBinding, apkFile: File) {
        try {
            val launched = UpdateInstaller.launchApkInstall(activity, apkFile)
            binding.tvUpdateStatus.visibility = View.VISIBLE
            binding.tvUpdateStatus.text = if (launched) {
                "Vui lòng bấm 'Cài đặt' / 'Cập nhật' trên màn hình Android."
            } else {
                "Hãy bật 'Cho phép từ nguồn này' trong Cài đặt rồi quay lại bấm CÀI ĐẶT NGAY."
            }
        } catch (_: Exception) {
            binding.tvUpdateStatus.visibility = View.VISIBLE
            binding.tvUpdateStatus.text = "Không mở được trình cài đặt APK. Hãy thử lại."
        }
    }
}
