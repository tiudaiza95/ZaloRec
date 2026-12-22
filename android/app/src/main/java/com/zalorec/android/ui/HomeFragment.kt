package com.zalorec.android.ui

import android.os.Bundle
import android.os.Build
import androidx.core.view.isVisible
import com.zalorec.android.service.ZaloCallAccessibilityService
import com.zalorec.android.util.CallLifecyclePolicy
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.zalorec.android.R
import com.zalorec.android.data.AppSettings
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.databinding.FragmentHomeBinding
import com.zalorec.android.databinding.ItemRecordingBinding
import com.zalorec.android.model.CallType
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.service.RecordingSessionController
import com.zalorec.android.service.RecordingUiState
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.PermissionHelper
import com.zalorec.android.util.ShareHelper

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: AppSettings
    private lateinit var repo: RecordingRepository
    private var recentJob: kotlinx.coroutines.Job? = null
    private var suppressSwitchEvents = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        settings = AppSettings(ctx)
        repo = RecordingRepository.defaultFor(ctx)

        syncSwitches()

        binding.switchHomeAuto.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            settings.autoRecordZalo = isChecked
            if (isChecked) {
                settings.bankSafePaused = false
                if (!PermissionHelper.hasMicPermission(ctx)) {
                    (activity as? MainActivity)?.requestCorePermissions()
                } else {
                    (activity as? MainActivity)?.ensureStandbyIfReady()
                }
            } else {
                CallRecordingService.stopStandby(ctx)
            }
            refreshPermissionCard()
            RecordingSessionController.state.value?.let(::renderRecorderState)
        }

        binding.switchHomeSpeaker.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            settings.autoSpeakerphone = isChecked
        }

        binding.btnFixMic.setOnClickListener {
            (activity as? MainActivity)?.requestCorePermissions()
        }
        binding.btnFixAccessibility.setOnClickListener {
            if (settings.bankSafePaused) {
                PermissionHelper.resumeFromBanking(ctx)
                Toast.makeText(ctx, "Chọn ZaloRec rồi gạt Bật để ghi âm lại", Toast.LENGTH_LONG).show()
            } else {
                PermissionHelper.openAccessibilitySettings(ctx)
            }
        }
        binding.btnBankPause.setOnClickListener {
            PermissionHelper.pauseForBanking(ctx)
            Toast.makeText(ctx, "Đã tắt ZaloRec — An toàn mở Ngân hàng & VNeID", Toast.LENGTH_LONG).show()
            refreshAll()
            view.postDelayed({ refreshAll() }, 350L)
        }
        binding.btnFixBattery.setOnClickListener {
            PermissionHelper.openBatterySettings(ctx)
        }
        binding.btnAppDetails.setOnClickListener {
            PermissionHelper.openAppDetailsSettings(ctx)
        }

        binding.btnMainRecord.setOnClickListener {
            if (RecordingSessionController.isRecordingNow()) {
                CallRecordingService.stopActiveRecording(ctx)
            } else {
                if (!PermissionHelper.hasMicPermission(ctx)) {
                    (activity as? MainActivity)?.requestCorePermissions()
                    return@setOnClickListener
                }
                CallRecordingService.startRecordingService(
                    context = ctx,
                    automatic = false,
                    callerName = "Ghi âm trực tiếp",
                    callType = CallType.MANUAL
                )
            }
        }

        RecordingSessionController.state.observe(viewLifecycleOwner) { ui ->
            renderRecorderState(ui)
            if (!ui.isRecording) refreshPermissionCard()
            val notice = listOf(ui.lastSavedNotice, ui.errorNotice).filter { it.isNotBlank() }.joinToString(" ")
            if (notice.isNotBlank()) {
                Toast.makeText(ctx, notice, Toast.LENGTH_LONG).show()
                RecordingSessionController.clearNotices()
                if (ui.lastSavedNotice.isNotBlank()) refreshRecentList()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    fun refreshAll() {
        if (!isAdded || _binding == null) return
        syncSwitches()
        refreshPermissionCard()
        RecordingSessionController.state.value?.let(::renderRecorderState)
        refreshRecentList()
    }

    private fun syncSwitches() {
        suppressSwitchEvents = true
        binding.switchHomeAuto.isChecked = settings.autoRecordZalo
        binding.switchHomeSpeaker.isChecked = settings.autoSpeakerphone
        suppressSwitchEvents = false
    }

    private fun refreshPermissionCard() {
        if (!isAdded || _binding == null) return
        val ctx = requireContext()
        val hasMic = PermissionHelper.hasMicPermission(ctx)
        val hasNotif = PermissionHelper.hasNotificationPermission(ctx)
        val connected = ZaloCallAccessibilityService.isServiceConnected
        val hasAcc = PermissionHelper.isAccessibilityEnabled(ctx)
        val bankPaused = settings.bankSafePaused && !connected
        val restricted = !bankPaused && !hasAcc && Build.VERSION.SDK_INT >= 33
        val ready = hasMic && hasNotif && connected
        val paused = !settings.autoRecordZalo && ready
        val bg = when {
            bankPaused || paused -> R.color.brand_blue_soft
            ready -> R.color.status_ready_bg
            else -> R.color.status_warn_bg
        }
        val fg = when {
            bankPaused || paused -> R.color.brand_blue_dark
            ready -> R.color.status_ready_fg
            else -> R.color.status_warn_fg
        }
        binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, bg))
        binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, fg))
        if (bankPaused) {
            binding.tvStatusTitle.text = "Đang tạm tắt — An toàn dùng Ngân hàng & VNeID"
            binding.tvStatusDesc.isVisible = true
            binding.tvStatusDesc.text =
                "Trợ năng đã tắt hoàn toàn. Dùng xong Ngân hàng / VNeID hãy bấm nút bên dưới để bật lại."
            binding.layoutMissingSteps.isVisible = true
            binding.btnFixMic.isVisible = false
            binding.btnAppDetails.isVisible = false
            binding.btnFixBattery.isVisible = false
            binding.btnBankPause.isVisible = false
            binding.btnFixAccessibility.isVisible = true
            binding.btnFixAccessibility.text = getString(R.string.btn_bank_resume)
            return
        }
        binding.tvStatusTitle.text = when {
            !hasAcc && CallLifecyclePolicy.needsAccessibility(Build.VERSION.SDK_INT, connected) ->
                "CHƯA BẬT TRỢ NĂNG — Chưa thể tự ghi Zalo"
            !hasMic -> "Cần quyền micro để ghi âm"
            !hasNotif -> "Bật thông báo để dừng ghi nhanh"
            !hasAcc -> "Bật Trợ năng để nhận diện cuộc gọi Zalo"
            !connected -> "Đang chờ kết nối Trợ năng ZaloRec"
            paused -> "Đã tắt tự ghi cuộc gọi Zalo"
            else -> "Đã sẵn sàng tự ghi & tự dừng cuộc gọi Zalo"
        }
        binding.tvStatusDesc.isVisible = restricted
        binding.tvStatusDesc.text = "Bấm dấu 3 chấm (⋮) góc trên phải → Cho phép cài đặt bị hạn chế"
        binding.btnFixMic.isVisible = !hasMic || !hasNotif
        binding.btnAppDetails.isVisible = restricted
        binding.btnFixAccessibility.isVisible = !connected
        binding.btnFixAccessibility.text = if (restricted) "Bước 2: Mở cài đặt Trợ năng"
            else getString(R.string.btn_fix_accessibility)
        binding.btnFixBattery.isVisible = ready && !PermissionHelper.isIgnoringBatteryOptimizations(ctx)
        binding.btnBankPause.isVisible = connected && ready
        binding.layoutMissingSteps.isVisible = !ready || binding.btnFixBattery.isVisible
    }

    private fun renderRecorderState(ui: RecordingUiState) {
        val ctx = requireContext()
        binding.tvRecBadge.isVisible = ui.isRecording
        binding.tvActiveCaller.isVisible = ui.isRecording
        binding.tvSourceHint.isVisible = ui.isRecording
        binding.cardStatus.isVisible = !ui.isRecording
        if (ui.isRecording) {
            binding.tvRecBadge.text = if (ui.isAutomatic) {
                "ĐANG TỰ ĐỘNG GHI CUỘC GỌI"
            } else {
                "ĐANG GHI ÂM THỦ CÔNG"
            }
            binding.tvRecBadge.setBackgroundColor(ContextCompat.getColor(ctx, R.color.status_rec_soft))
            binding.tvRecBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_rec_red))

            binding.tvActiveCaller.text = "${ui.callerName} • ${ui.callType.labelVi}"
            binding.tvTimer.text = CallTitleParser.formatTimerHms(ui.elapsedSec)
            binding.progressLevel.visibility = View.VISIBLE
            binding.progressLevel.progress = ui.amplitudePercent

            if (ui.osSilencedWarning) {
                binding.tvSourceHint.text =
                    "⚠ Android đang tắt tiếng micro do xung đột cuộc gọi. Hãy bật Trợ năng ZaloRec và loa ngoài."
                binding.tvSourceHint.setTextColor(ContextCompat.getColor(ctx, R.color.status_rec_red))
            } else if (ui.bluetoothWarning) {
                binding.tvSourceHint.setTextColor(ContextCompat.getColor(ctx, R.color.status_warn_fg))
                binding.tvSourceHint.text = "Tai nghe Bluetooth có thể làm tiếng bên kia nhỏ đi."
            } else {
                binding.tvSourceHint.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                binding.tvSourceHint.text = if (ui.silentWarning) {
                    "Hãy thử bật loa ngoài nếu tiếng bên kia quá nhỏ."
                } else "Bấm Dừng và lưu khi ghi xong."
            }

            binding.btnMainRecord.text = getString(R.string.btn_stop_save)
            binding.btnMainRecord.setBackgroundColor(ContextCompat.getColor(ctx, R.color.status_rec_red))
            binding.btnMainRecord.icon = ContextCompat.getDrawable(ctx, R.drawable.ic_stop)
        } else {
            binding.tvTimer.text = "00:00:00"
            binding.progressLevel.visibility = View.GONE
            binding.btnMainRecord.text = getString(R.string.btn_start_record)
            binding.btnMainRecord.setBackgroundColor(ContextCompat.getColor(ctx, R.color.brand_blue))
            binding.btnMainRecord.icon = ContextCompat.getDrawable(ctx, R.drawable.ic_mic)
        }
    }

    private fun refreshRecentList() {
        recentJob?.cancel()
        recentJob = viewLifecycleOwner.lifecycleScope.launch {
            val recent = withContext(Dispatchers.IO) {
                repo.listRecordings().filterNot { it.file == RecordingSessionController.currentFile() }.take(2)
            }
            showRecent(recent)
        }
    }

    private fun showRecent(recent: List<com.zalorec.android.model.RecordingItem>) {
        binding.containerRecent.removeAllViews()

        if (recent.isEmpty()) {
            binding.tvRecentHeader.visibility = View.GONE
            return
        }
        binding.tvRecentHeader.visibility = View.VISIBLE

        val inflater = LayoutInflater.from(requireContext())
        for (item in recent) {
            val cardBinding = ItemRecordingBinding.inflate(inflater, binding.containerRecent, false)
            cardBinding.bindDetails(item, showSize = false)
            cardBinding.btnItemMore.visibility = View.GONE

            cardBinding.root.setOnClickListener { PlayerBottomSheetDialog.open(parentFragmentManager, item) }
            cardBinding.btnItemPlay.setOnClickListener { PlayerBottomSheetDialog.open(parentFragmentManager, item) }
            cardBinding.btnItemShare.setOnClickListener {
                ShareHelper.shareAudioToZaloOrChooser(requireContext(), item)
            }
            cardBinding.btnItemStar.setOnClickListener {
                runCatching { repo.toggleFavorite(item) }.onFailure {
                    Toast.makeText(requireContext(), "Không lưu được thay đổi.", Toast.LENGTH_SHORT).show()
                }
                refreshRecentList()
            }
            binding.containerRecent.addView(cardBinding.root)
        }
    }

    override fun onDestroyView() {
        recentJob = null
        _binding = null
        super.onDestroyView()
    }
}
