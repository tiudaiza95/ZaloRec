package com.zalorec.android.ui

import android.os.Bundle
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import com.zalorec.android.service.DiagnosticLog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.BuildConfig
import com.zalorec.android.data.AppSettings
import com.zalorec.android.databinding.FragmentSettingsBinding
import com.zalorec.android.model.AudioSourceOption
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.update.AppUpdater
import com.zalorec.android.update.UpdateCheckResult
import com.zalorec.android.util.PermissionHelper
import com.zalorec.android.util.PauseSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: AppSettings
    private var suppressSwitch = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        settings = AppSettings(ctx)

        bindControls()
    }

    override fun onResume() {
        super.onResume()
        refreshSummaries()
    }

    private fun bindControls() {
        syncSwitches()

        binding.swAutoRecord.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (settings.bankSafePaused) {
                syncSwitches()
                return@setOnCheckedChangeListener
            }
            settings.autoRecordZalo = checked
            val ctx = requireContext()
            if (checked) {
                if (PermissionHelper.hasMicPermission(ctx)) {
                    (activity as? MainActivity)?.ensureStandbyIfReady()
                } else {
                    (activity as? MainActivity)?.requestCorePermissions()
                }
            } else {
                CallRecordingService.stopStandby(ctx)
            }
            PauseSync.changed(ctx)
        }
        binding.swAutoSpeaker.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            settings.autoSpeakerphone = checked
        }
        binding.swIgnoreShort.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            settings.ignoreShortCalls = checked
        }
        binding.btnRetention.setOnClickListener { pickRetentionDays() }
        binding.btnAudioSource.setOnClickListener { pickAudioSource() }
        binding.btnShowSetupGuide.setOnClickListener { SetupGuideDialog.show(requireContext(), viewLifecycleOwner) }
        binding.btnCheckUpdate.setOnClickListener { checkForUpdatesNow() }
        val context = requireContext()
        DiagnosticLog.init(context.filesDir)
        binding.btnViewLog.setOnClickListener {
            val text = DiagnosticLog.read()
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle("Nhật ký kỹ thuật")
                .setMessage(text.ifBlank { "Chưa có sự kiện." })
                .setNegativeButton("Đóng", null)
            if (text.isNotBlank()) dialog.setPositiveButton("Sao chép") { _, _ ->
                val copied = runCatching {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("ZaloRec", text))
                }.isSuccess
                Toast.makeText(context, if (copied) "Đã sao chép nhật ký" else "Không thể sao chép",
                    Toast.LENGTH_SHORT).show()
            }
            dialog.create().showUntilDestroyed(viewLifecycleOwner)
        }
        binding.btnClearLog.setOnClickListener {
            MaterialAlertDialogBuilder(context)
                .setTitle("Xóa toàn bộ nhật ký kỹ thuật?")
                .setMessage("Các bản ghi âm vẫn được giữ nguyên.")
                .setPositiveButton("Xóa") { _, _ ->
                    DiagnosticLog.clear()
                    Toast.makeText(context, "Đã xóa nhật ký", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Hủy", null)
                .create().showUntilDestroyed(viewLifecycleOwner)
        }

    }

    private fun checkForUpdatesNow() {
        val act = activity ?: return
        val manifestUrl = BuildConfig.DEFAULT_UPDATE_URL
        binding.btnCheckUpdate.isEnabled = false
        binding.tvUpdateCheckStatus.text = "Đang kiểm tra bản mới..."

        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val check = AppUpdater.checkForUpdate(manifestUrl, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)
                if (check is UpdateCheckResult.UpToDate) {
                    runCatching { AppUpdater.cleanupStaleUpdates(act.applicationContext) }
                }
                check
            }
            if (!isAdded || _binding == null || act.isFinishing || act.isDestroyed) return@launch
            binding.btnCheckUpdate.isEnabled = true
            if (result !is UpdateCheckResult.Error) settings.lastUpdateCheckMs = System.currentTimeMillis()

            when (result) {
                is UpdateCheckResult.UpToDate -> {
                    binding.tvUpdateCheckStatus.text = "Bạn đang dùng phiên bản mới nhất v${result.currentVersion}."
                }
                is UpdateCheckResult.UpdateAvailable -> {
                    binding.tvUpdateCheckStatus.text = "Có phiên bản mới v${result.release.version}!"
                    UpdateDialogHelper.show(act, viewLifecycleOwner, manifestUrl, result.release, result.resolvedApkUrl)
                }
                is UpdateCheckResult.Error -> {
                    binding.tvUpdateCheckStatus.text = result.message
                }
            }
        }
    }

    private fun syncSwitches() {
        suppressSwitch = true
        binding.swAutoRecord.isEnabled = !settings.bankSafePaused
        binding.swAutoRecord.isChecked = !settings.bankSafePaused && settings.autoRecordZalo
        binding.swAutoRecord.text = if (settings.bankSafePaused) "Đang tạm tắt. Bật lại ở màn hình Ghi âm."
            else getString(com.zalorec.android.R.string.switch_home_auto)
        binding.swAutoSpeaker.isChecked = settings.autoSpeakerphone
        binding.swIgnoreShort.isChecked = settings.ignoreShortCalls
        suppressSwitch = false
    }

    fun refreshSummaries() {
        if (!isAdded || _binding == null) return
        syncSwitches()
        binding.swIgnoreShort.text = "Bỏ qua cuộc gọi dưới ${settings.minCallSeconds} giây"
        binding.btnRetention.text = "Tự dọn bản ghi cũ: ${formatRetention(settings.retentionDays)}"
        binding.btnAudioSource.text = "Nguồn thu âm: ${settings.audioSource.labelVi}"
        binding.tvCurrentVersionInfo.text = "ZaloRec v${BuildConfig.VERSION_NAME}"

        val ctx = requireContext()
        val mic = if (PermissionHelper.hasMicPermission(ctx)) "✅ Đã bật" else "❌ Chưa bật"
        val acc = if (PermissionHelper.isAccessibilityEnabled(ctx)) "✅ Đã bật" else "❌ Chưa bật (Nên bật để không bị tắt tiếng)"
        val notif = if (PermissionHelper.hasNotificationPermission(ctx)) "✅ Đã bật" else "❌ Chưa bật"
        val bat = if (PermissionHelper.isIgnoringBatteryOptimizations(ctx)) "✅ Đã tắt tối ưu pin" else "⚠ Nên tắt tối ưu pin"
        binding.tvPermissionSummary.text =
            "• Quyền Micro: $mic\n• Trợ năng thu âm Zalo: $acc\n• Quyền Thông báo: $notif\n• Chạy nền ổn định: $bat"

    }

    private fun pickRetentionDays() {
        val values = intArrayOf(0, 30, 60, 90)
        val labels = values.map { formatRetention(it) }.toTypedArray()
        val currentIdx = values.indexOf(settings.retentionDays).let { if (it >= 0) it else 0 }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Tự dọn bản ghi cũ (luôn giữ mục ★ Quan trọng)")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                settings.retentionDays = values[which]
                refreshSummaries()
                dialog.dismiss()
            }
            .setNegativeButton("Đóng", null)
            .create().showUntilDestroyed(viewLifecycleOwner)
    }

    private fun pickAudioSource() {
        val options = AudioSourceOption.entries.toTypedArray()
        val labels = options.map { it.labelVi }.toTypedArray()
        val currentIdx = options.indexOf(settings.audioSource).coerceAtLeast(0)

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Chọn nguồn thu âm (Thử 'Micro thô' nếu mất tiếng bên kia)")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                settings.audioSource = options[which]
                refreshSummaries()
                dialog.dismiss()
            }
            .setNegativeButton("Đóng", null)
            .create().showUntilDestroyed(viewLifecycleOwner)
    }

    private fun formatRetention(days: Int): String {
        return if (days <= 0) "Giữ mãi mãi" else "Sau $days ngày"
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
