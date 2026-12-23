package com.zalorec.android.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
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
import com.zalorec.android.util.PauseMode
import com.zalorec.android.util.PermissionHelper
import com.zalorec.android.util.ShareHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private lateinit var settings: AppSettings
    private lateinit var repo: RecordingRepository
    private var recentJob: kotlinx.coroutines.Job? = null
    private var displayedStatus: HomeStatus? = null
    private var displayedRecording: Boolean? = null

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

        refreshStatus()
        binding.btnToggle.setOnClickListener { displayedStatus?.primary?.let(::performAction) }
        binding.btnFixPermission.setOnClickListener { displayedStatus?.secondary?.let(::performAction) }
        binding.btnMainRecord.setOnClickListener {
            // Never interpret an outdated Stop button as a request to start a new session.
            refreshStatus()
            if (displayedStatus?.showRecorder != true || settings.bankSafePaused) return@setOnClickListener
            val recording = RecordingSessionController.isRecordingNow()
            if (recording != displayedRecording) return@setOnClickListener
            if (recording) {
                CallRecordingService.stopActiveRecording(ctx)
            } else if (!PermissionHelper.hasMicPermission(ctx)) {
                (activity as? MainActivity)?.requestCorePermissions()
            } else {
                CallRecordingService.startRecordingService(
                    context = ctx,
                    automatic = false,
                    callerName = "Ghi âm trực tiếp",
                    callType = CallType.MANUAL
                )
            }
        }

        RecordingSessionController.state.observe(viewLifecycleOwner) { ui ->
            // The 250 ms meter tick only needs to update recording information.
            if (!ui.isRecording || displayedRecording != ui.isRecording) refreshStatus()
            renderRecorderState(ui)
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
        refreshStatus()
        RecordingSessionController.state.value?.let(::renderRecorderState)
        refreshRecentList()
    }

    private fun performAction(action: HomeAction) {
        // Recheck after a change from the system settings, widget or tile.
        refreshStatus()
        if (displayedStatus?.accepts(action) != true) return
        val ctx = requireContext()
        when (action) {
            HomeAction.PAUSE -> PermissionHelper.pauseForBanking(ctx)
            HomeAction.RESUME, HomeAction.ENABLE -> PermissionHelper.resumeFromBanking(ctx)
            HomeAction.ACCESSIBILITY -> PermissionHelper.openAccessibilitySettings(ctx)
            HomeAction.MICROPHONE, HomeAction.NOTIFICATIONS -> (activity as? MainActivity)?.requestCorePermissions()
            HomeAction.WAIT -> return
        }
        refreshStatus()
    }

    fun refreshStatus() {
        if (!isAdded || _binding == null) return
        val ctx = requireContext()
        val mode = PermissionHelper.pauseMode(ctx)
        val status = homeStatus(
            mode = mode,
            hasMic = PermissionHelper.hasMicPermission(ctx),
            hasNotifications = PermissionHelper.hasNotificationPermission(ctx),
            autoRecord = settings.autoRecordZalo,
            accessibilityEnabled = mode == PauseMode.INACTIVE && PermissionHelper.isAccessibilityEnabled(ctx)
        )
        if (status == displayedStatus) return
        displayedStatus = status

        val (background, foreground) = when (mode) {
            PauseMode.ON -> R.color.status_ready_bg to R.color.status_ready_fg
            PauseMode.OFF -> R.color.brand_blue_soft to R.color.brand_blue_dark
            else -> R.color.status_warn_bg to R.color.status_warn_fg
        }
        binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, background))
        binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, foreground))
        binding.tvStatusTitle.setText(status.title)
        binding.tvStatusDesc.setText(status.detail)
        binding.btnToggle.setText(status.primary.label)
        binding.btnToggle.isEnabled = status.primary != HomeAction.WAIT
        binding.tvResumeHint.isVisible = mode == PauseMode.OFF
        binding.btnFixPermission.isVisible = status.secondary != null
        status.secondary?.let { binding.btnFixPermission.setText(it.label) }
        binding.cardRecorder.isVisible = status.showRecorder
    }

    private fun renderRecorderState(ui: RecordingUiState) {
        val ctx = requireContext()
        if (displayedRecording != ui.isRecording) {
            displayedRecording = ui.isRecording
            binding.tvRecBadge.isVisible = ui.isRecording
            binding.tvActiveCaller.isVisible = ui.isRecording
            binding.tvSourceHint.isVisible = ui.isRecording
            binding.tvTimer.isVisible = ui.isRecording
            binding.progressLevel.isVisible = ui.isRecording
            val color = ContextCompat.getColor(ctx, if (ui.isRecording) R.color.status_rec_red_dark else R.color.brand_blue)
            binding.btnMainRecord.setText(if (ui.isRecording) R.string.btn_stop_save else R.string.home_manual)
            binding.btnMainRecord.setTextColor(color)
            binding.btnMainRecord.iconTint = ColorStateList.valueOf(color)
            binding.btnMainRecord.setIconResource(if (ui.isRecording) R.drawable.ic_stop else R.drawable.ic_mic)
        }
        if (!ui.isRecording) return
        binding.tvRecBadge.text = if (ui.isAutomatic) "ĐANG TỰ ĐỘNG GHI CUỘC GỌI" else "ĐANG GHI ÂM THỦ CÔNG"
        binding.tvActiveCaller.text = "${ui.callerName} • ${ui.callType.labelVi}"
        binding.tvTimer.text = CallTitleParser.formatTimerHms(ui.elapsedSec)
        binding.progressLevel.progress = ui.amplitudePercent
        val (hint, color) = when {
            ui.osSilencedWarning -> "Android đang chặn tiếng micro." to R.color.status_rec_red_dark
            ui.bluetoothWarning -> "Tai nghe Bluetooth có thể làm tiếng bên kia nhỏ đi." to R.color.status_warn_fg
            ui.speakerHint -> "Muốn thu tiếng bên kia, hãy bật loa ngoài trong Zalo." to R.color.status_warn_fg
            ui.silentWarning -> "Hãy thử bật loa ngoài nếu tiếng bên kia quá nhỏ." to R.color.text_muted
            else -> "Bấm Dừng và lưu khi ghi xong." to R.color.text_muted
        }
        binding.tvSourceHint.text = hint
        binding.tvSourceHint.setTextColor(ContextCompat.getColor(ctx, color))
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
        displayedStatus = null
        displayedRecording = null
        recentJob = null
        _binding = null
        super.onDestroyView()
    }
}
