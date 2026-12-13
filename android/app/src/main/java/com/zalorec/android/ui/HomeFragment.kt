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

        binding.switchHomeSpeaker.isChecked = settings.autoSpeakerphone
        binding.switchHomeSpeaker.setOnCheckedChangeListener { _, isChecked ->
            settings.autoSpeakerphone = isChecked
        }

        binding.btnFixMic.setOnClickListener {
            (activity as? MainActivity)?.requestCorePermissions()
        }
        binding.btnFixAccessibility.setOnClickListener {
            PermissionHelper.openAccessibilitySettings(ctx)
        }
        binding.btnFixBattery.setOnClickListener {
            PermissionHelper.requestIgnoreBatteryOptimizations(ctx)
        }
        binding.btnOpenGuide.setOnClickListener {
            SetupGuideDialog.show(ctx)
        }

        binding.btnMainRecord.setOnClickListener {
            if (RecordingSessionController.isRecordingNow()) {
                CallRecordingService.stopEverything(ctx)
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
        if (isAdded && _binding != null) {
            binding.switchHomeSpeaker.isChecked = settings.autoSpeakerphone
            refreshPermissionCard()
            refreshRecentList()
        }
    }

    fun refreshAll() {
        if (!isAdded || _binding == null) return
        binding.switchHomeSpeaker.isChecked = settings.autoSpeakerphone
        refreshPermissionCard()
        refreshRecentList()
    }

    private fun refreshPermissionCard() {
        val ctx = requireContext()
        val hasMic = PermissionHelper.hasMicPermission(ctx)
        val hasNotif = PermissionHelper.hasNotificationPermission(ctx)
        val hasAcc = PermissionHelper.isAccessibilityEnabled(ctx)
        val hasBat = PermissionHelper.isIgnoringBatteryOptimizations(ctx)

        if (hasMic && hasNotif && hasAcc && hasBat) {
            binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.status_ready_bg))
            binding.tvStatusTitle.text = getString(R.string.status_ready_title)
            binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, R.color.status_ready_fg))
            binding.tvStatusDesc.text = getString(R.string.status_ready_desc)
            binding.layoutMissingSteps.visibility = View.GONE
        } else {
            binding.cardStatus.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.status_warn_bg))
            binding.tvStatusTitle.text = getString(R.string.status_setup_needed_title)
            binding.tvStatusTitle.setTextColor(ContextCompat.getColor(ctx, R.color.status_warn_fg))
            binding.tvStatusDesc.text = getString(R.string.status_setup_needed_desc)
            binding.layoutMissingSteps.visibility = View.VISIBLE

            binding.btnFixMic.visibility = if (hasMic && hasNotif) View.GONE else View.VISIBLE
            binding.btnFixAccessibility.visibility = if (hasAcc) View.GONE else View.VISIBLE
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

            binding.tvSourceHint.text = when {
                ui.silentWarning -> "Mẹo: Nếu loa nhỏ hoặc mất tiếng bên kia, hãy bật loa ngoài."
                ui.bookmarkCount > 0 -> "Nguồn thu: ${ui.audioSourceLabel} • Đã đánh dấu ${ui.bookmarkCount} mốc"
                else -> "Nguồn thu: ${ui.audioSourceLabel}"
            }

            binding.btnMainRecord.text = getString(R.string.btn_stop_save)
            binding.btnMainRecord.setBackgroundColor(ContextCompat.getColor(ctx, R.color.status_rec_red))
            binding.btnMainRecord.icon = ContextCompat.getDrawable(ctx, R.drawable.ic_stop)
            binding.btnBookmarkLive.visibility = View.VISIBLE
        } else {
            binding.tvRecBadge.text = "CHẾ ĐỘ CHỜ CUỘC GỌI ZALO"
            binding.tvRecBadge.setBackgroundColor(ContextCompat.getColor(ctx, R.color.brand_blue_soft))
            binding.tvRecBadge.setTextColor(ContextCompat.getColor(ctx, R.color.brand_blue_dark))

            binding.tvActiveCaller.text = "Sẵn sàng ghi âm"
            binding.tvTimer.text = "00:00:00"
            binding.progressLevel.visibility = View.GONE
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
            cardBinding.tvItemBadges.text = item.callType.labelVi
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
