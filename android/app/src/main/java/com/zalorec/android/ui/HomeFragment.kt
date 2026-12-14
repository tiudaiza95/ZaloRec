package com.zalorec.android.ui

import android.os.Bundle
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
                if (!PermissionHelper.hasMicPermission(ctx)) {
                    (activity as? MainActivity)?.requestCorePermissions()
                } else if (!PermissionHelper.isAccessibilityEnabled(ctx)) {
                    CallRecordingService.startStandby(ctx)
                }
            } else {
                CallRecordingService.stopStandby(ctx)
            }
            refreshPermissionCard()
        }

        binding.switchHomeSpeaker.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            settings.autoSpeakerphone = isChecked
        }

        binding.btnFixMic.setOnClickListener {
            (activity as? MainActivity)?.requestCorePermissions()
        }
        binding.btnFixAccessibility.setOnClickListener {
            PermissionHelper.openAccessibilitySettings(ctx)
        }
        binding.btnFixBattery.setOnClickListener {
            PermissionHelper.openBatterySettings(ctx)
        }
        binding.btnOpenGuide.setOnClickListener {
            SetupGuideDialog.show(ctx)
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

        binding.btnBookmarkLive.setOnClickListener {
            CallRecordingService.addBookmarkNow(ctx)
            Toast.makeText(ctx, "Đã đánh dấu mốc quan trọng!", Toast.LENGTH_SHORT).show()
        }

        RecordingSessionController.state.observe(viewLifecycleOwner) { ui ->
            renderRecorderState(ui)
            refreshPermissionCard()
            if (ui.lastSavedNotice.isNotBlank()) {
                Toast.makeText(ctx, ui.lastSavedNotice, Toast.LENGTH_LONG).show()
                RecordingSessionController.clearNotices()
                refreshRecentList()
            } else if (ui.errorNotice.isNotBlank()) {
                Toast.makeText(ctx, ui.errorNotice, Toast.LENGTH_LONG).show()
                RecordingSessionController.clearNotices()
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
        val hasAcc = PermissionHelper.isAccessibilityEnabled(ctx)
        val hasBat = PermissionHelper.isIgnoringBatteryOptimizations(ctx)

        if (!hasMic || !hasNotif) {
            binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.status_warn_bg))
            binding.tvStatusTitle.text = getString(R.string.status_setup_needed_title)
            binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, R.color.status_warn_fg))
            binding.tvStatusDesc.text = getString(R.string.status_setup_needed_desc)
            binding.layoutMissingSteps.visibility = View.VISIBLE
            binding.btnFixMic.visibility = View.VISIBLE
            binding.btnFixAccessibility.visibility = if (hasAcc) View.GONE else View.VISIBLE
            binding.btnFixBattery.visibility = if (hasBat) View.GONE else View.VISIBLE
        } else if (!hasAcc) {
            binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.status_warn_bg))
            binding.tvStatusTitle.text = "Cần bật Trợ năng để thu được tiếng cuộc gọi"
            binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, R.color.status_warn_fg))
            binding.tvStatusDesc.text =
                "Android 10–16 sẽ tắt tiếng cuộc gọi Zalo nếu chưa bật Trợ năng ZaloRec. Nếu nút gạt bị mờ xám, hãy xem hướng dẫn bên dưới."
            binding.layoutMissingSteps.visibility = View.VISIBLE
            binding.btnFixMic.visibility = View.GONE
            binding.btnFixAccessibility.visibility = View.VISIBLE
            binding.btnFixBattery.visibility = if (hasBat) View.GONE else View.VISIBLE
        } else if (settings.autoRecordZalo) {
            binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.status_ready_bg))
            binding.tvStatusTitle.text = "Sẵn sàng tự động ghi âm Zalo"
            binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, R.color.status_ready_fg))
            binding.tvStatusDesc.text =
                "Đã bật Trợ năng thu âm đồng thời. Khi cuộc gọi Zalo bắt đầu nói chuyện, máy sẽ tự ghi rõ tiếng và tự dừng khi cúp máy."
            binding.layoutMissingSteps.visibility = if (hasBat) View.GONE else View.VISIBLE
            binding.btnFixMic.visibility = View.GONE
            binding.btnFixAccessibility.visibility = View.GONE
            binding.btnFixBattery.visibility = if (hasBat) View.GONE else View.VISIBLE
        } else {
            binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.brand_blue_soft))
            binding.tvStatusTitle.text = getString(R.string.status_standby_paused_title)
            binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, R.color.brand_blue_dark))
            binding.tvStatusDesc.text = getString(R.string.status_standby_paused_desc)
            binding.layoutMissingSteps.visibility = if (hasBat) View.GONE else View.VISIBLE
            binding.btnFixMic.visibility = View.GONE
            binding.btnFixAccessibility.visibility = View.GONE
            binding.btnFixBattery.visibility = if (hasBat) View.GONE else View.VISIBLE
        }
    }

    private fun renderRecorderState(ui: RecordingUiState) {
        val ctx = requireContext()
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
                binding.tvSourceHint.text = if (ui.bookmarkCount > 0) {
                    "🎧 Đang dùng tai nghe Bluetooth — có thể chỉ thu rõ giọng phía máy mình • ${ui.bookmarkCount} mốc"
                } else {
                    "🎧 Đang dùng tai nghe Bluetooth — có thể chỉ thu rõ giọng phía máy mình."
                }
            } else {
                binding.tvSourceHint.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                binding.tvSourceHint.text = when {
                    ui.silentWarning -> "Mẹo: Nếu loa nhỏ hoặc mất tiếng bên kia, hãy bật loa ngoài."
                    ui.bookmarkCount > 0 -> "Nguồn thu: ${ui.audioSourceLabel} • Đã đánh dấu ${ui.bookmarkCount} mốc"
                    else -> "Nguồn thu: ${ui.audioSourceLabel}"
                }
            }

            binding.btnMainRecord.text = getString(R.string.btn_stop_save)
            binding.btnMainRecord.setBackgroundColor(ContextCompat.getColor(ctx, R.color.status_rec_red))
            binding.btnMainRecord.icon = ContextCompat.getDrawable(ctx, R.drawable.ic_stop)
            binding.btnBookmarkLive.visibility = View.VISIBLE
        } else {
            binding.tvRecBadge.text = if (PermissionHelper.isAccessibilityEnabled(ctx) || ui.isStandbyActive) {
                "CHẾ ĐỘ CHỜ CUỘC GỌI ZALO"
            } else {
                "CHẾ ĐỘ GHI THỦ CÔNG"
            }
            binding.tvRecBadge.setBackgroundColor(ContextCompat.getColor(ctx, R.color.brand_blue_soft))
            binding.tvRecBadge.setTextColor(ContextCompat.getColor(ctx, R.color.brand_blue_dark))

            binding.tvActiveCaller.text = "Sẵn sàng ghi âm"
            binding.tvTimer.text = "00:00:00"
            binding.progressLevel.visibility = View.GONE
            binding.tvSourceHint.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            binding.tvSourceHint.text = "Hoặc bấm nút bên dưới để ghi âm ngay lập tức"

            binding.btnMainRecord.text = getString(R.string.btn_start_record)
            binding.btnMainRecord.setBackgroundColor(ContextCompat.getColor(ctx, R.color.brand_blue))
            binding.btnMainRecord.icon = ContextCompat.getDrawable(ctx, R.drawable.ic_mic)
            binding.btnBookmarkLive.visibility = View.GONE
        }
    }

    private fun refreshRecentList() {
        val recent = repo.listRecordings().take(2)
        binding.containerRecent.removeAllViews()

        if (recent.isEmpty()) {
            binding.tvRecentHeader.visibility = View.GONE
            return
        }
        binding.tvRecentHeader.visibility = View.VISIBLE

        val inflater = LayoutInflater.from(requireContext())
        for (item in recent) {
            val cardBinding = ItemRecordingBinding.inflate(inflater, binding.containerRecent, false)
            cardBinding.tvItemCaller.text = item.callerName
            cardBinding.tvItemMeta.text = "${item.startedAt} • ${CallTitleParser.formatDuration(item.durationSec)}"
            cardBinding.tvItemBadges.text = if (item.silentWarning) {
                "${item.callType.labelVi} • ⚠ Tiếng nhỏ/bị chặn"
            } else {
                item.callType.labelVi
            }
            cardBinding.btnItemStar.setImageResource(
                if (item.favorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
            cardBinding.btnItemMore.visibility = View.GONE

            cardBinding.root.setOnClickListener {
                PlayerBottomSheetDialog.newInstance(item) { refreshRecentList() }
                    .show(parentFragmentManager, "player")
            }
            cardBinding.btnItemPlay.setOnClickListener {
                PlayerBottomSheetDialog.newInstance(item) { refreshRecentList() }
                    .show(parentFragmentManager, "player")
            }
            cardBinding.btnItemShare.setOnClickListener {
                ShareHelper.shareAudioToZaloOrChooser(requireContext(), item, preferZalo = true)
            }
            cardBinding.btnItemStar.setOnClickListener {
                repo.toggleFavorite(item)
                refreshRecentList()
            }
            binding.containerRecent.addView(cardBinding.root)
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
