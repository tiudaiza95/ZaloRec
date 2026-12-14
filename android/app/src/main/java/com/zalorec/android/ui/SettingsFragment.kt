package com.zalorec.android.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.BuildConfig
import com.zalorec.android.ai.GeminiAiClient
import com.zalorec.android.data.AppSettings
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.databinding.FragmentSettingsBinding
import com.zalorec.android.model.AudioSourcePref
import com.zalorec.android.security.SecretStore
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.update.AppUpdater
import com.zalorec.android.update.UpdateCheckResult
import com.zalorec.android.util.PermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: AppSettings
    private lateinit var secrets: SecretStore
    private lateinit var repo: RecordingRepository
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
        secrets = SecretStore(ctx)
        repo = RecordingRepository.defaultFor(ctx)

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
            settings.autoRecordZalo = checked
            val ctx = requireContext()
            if (checked) {
                if (PermissionHelper.hasMicPermission(ctx)) {
                    CallRecordingService.startStandby(ctx)
                } else {
                    (activity as? MainActivity)?.requestCorePermissions()
                }
            } else {
                CallRecordingService.stopStandby(ctx)
            }
        }
        binding.swAutoSpeaker.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            settings.autoSpeakerphone = checked
        }
        binding.swIgnoreShort.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            settings.ignoreShortCalls = checked
        }
        binding.swVibrate.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            settings.vibrateFeedback = checked
        }

        binding.btnAudioSource.setOnClickListener { pickAudioSource() }
        binding.btnRetention.setOnClickListener { pickRetentionDays() }
        binding.btnShowSetupGuide.setOnClickListener { SetupGuideDialog.show(requireContext()) }
        binding.btnCheckUpdate.setOnClickListener { checkForUpdatesNow() }

        val savedKey = secrets.loadGeminiApiKey()
        if (savedKey.isNotEmpty()) {
            binding.etGeminiKey.setText(savedKey)
            binding.tvKeyStatus.text = "Đã lưu khóa AI an toàn trên máy (mã hóa AES-256)."
        } else {
            binding.tvKeyStatus.text = "Chưa nhập khóa Gemini AI (không bắt buộc để ghi âm)."
        }

        binding.btnSaveKey.setOnClickListener {
            val raw = binding.etGeminiKey.text?.toString().orEmpty().trim()
            if (raw.isEmpty()) {
                secrets.clearGeminiApiKey()
                binding.tvKeyStatus.text = "Đã xóa khóa Gemini AI."
                Toast.makeText(requireContext(), "Đã xóa khóa AI.", Toast.LENGTH_SHORT).show()
            } else {
                val ok = secrets.saveGeminiApiKey(raw)
                binding.tvKeyStatus.text = if (ok) {
                    "Đã mã hóa và lưu khóa AI thành công."
                } else {
                    "Không lưu được khóa trên thiết bị này."
                }
            }
        }

        binding.btnTestKey.setOnClickListener {
            val raw = binding.etGeminiKey.text?.toString().orEmpty().trim()
                .ifEmpty { secrets.loadGeminiApiKey() }
            if (raw.isEmpty()) {
                Toast.makeText(requireContext(), "Vui lòng nhập API Key trước.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnTestKey.isEnabled = false
            binding.tvKeyStatus.text = "Đang kiểm tra kết nối Gemini..."
            viewLifecycleOwner.lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) { GeminiAiClient.testApiKey(raw) }
                if (!isAdded || _binding == null) return@launch
                binding.btnTestKey.isEnabled = true
                binding.tvKeyStatus.text = res.fold(
                    onSuccess = { it },
                    onFailure = { "Kiểm tra thất bại: ${it.message}" }
                )
            }
        }
    }

    private fun checkForUpdatesNow() {
        val act = activity ?: return
        val manifestUrl = settings.customUpdateUrl.ifBlank { BuildConfig.DEFAULT_UPDATE_URL }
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
            if (!isAdded || _binding == null) return@launch
            binding.btnCheckUpdate.isEnabled = true
            settings.lastUpdateCheckMs = System.currentTimeMillis()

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
        binding.swAutoRecord.isChecked = settings.autoRecordZalo
        binding.swAutoSpeaker.isChecked = settings.autoSpeakerphone
        binding.swIgnoreShort.isChecked = settings.ignoreShortCalls
        binding.swVibrate.isChecked = settings.vibrateFeedback
        suppressSwitch = false
    }

    fun refreshSummaries() {
        if (!isAdded || _binding == null) return
        syncSwitches()
        binding.btnAudioSource.text = "Nguồn thu âm: ${settings.audioSourcePref.labelVi}"
        binding.btnRetention.text = "Tự dọn bản ghi cũ: ${formatRetention(settings.retentionDays)}"
        binding.tvCurrentVersionInfo.text = "Phiên bản hiện tại: v${BuildConfig.VERSION_NAME} (Mã ${BuildConfig.VERSION_CODE})"

        val ctx = requireContext()
        val mic = if (PermissionHelper.hasMicPermission(ctx)) "✅ Đã bật" else "❌ Chưa bật"
        val acc = if (PermissionHelper.isAccessibilityEnabled(ctx)) "✅ Đã bật" else "❌ Chưa bật (Nên bật để không bị tắt tiếng)"
        val notif = if (PermissionHelper.hasNotificationPermission(ctx)) "✅ Đã bật" else "❌ Chưa bật"
        val bat = if (PermissionHelper.isIgnoringBatteryOptimizations(ctx)) "✅ Đã tắt tối ưu pin" else "⚠ Nên tắt tối ưu pin"
        binding.tvPermissionSummary.text =
            "• Quyền Micro: $mic\n• Trợ năng thu âm Zalo: $acc\n• Quyền Thông báo: $notif\n• Chạy nền ổn định: $bat"

        val totalSize = RecordingRepository.formatSize(repo.totalStorageBytes())
        binding.tvAppFooter.text = "ZaloRec Android v${BuildConfig.VERSION_NAME} • Dung lượng bản ghi: $totalSize"
    }

    private fun pickAudioSource() {
        val options = AudioSourcePref.entries.toTypedArray()
        val labels = options.map { "${it.labelVi}\n(${it.descVi})" }.toTypedArray()
        val currentIdx = options.indexOf(settings.audioSourcePref).coerceAtLeast(0)

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Chọn nguồn thu âm")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                settings.audioSourcePref = options[which]
                refreshSummaries()
                dialog.dismiss()
            }
            .setNegativeButton("Đóng", null)
            .show()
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
            .show()
    }

    private fun formatRetention(days: Int): String {
        return if (days <= 0) "Giữ mãi mãi" else "Sau $days ngày"
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
