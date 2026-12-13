package com.zalorec.android.ui

import android.content.DialogInterface
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.R
import com.zalorec.android.ai.GeminiAiClient
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.databinding.DialogPlayerBinding
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.security.SecretStore
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.ShareHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class PlayerBottomSheetDialog : BottomSheetDialogFragment() {

    private var _binding: DialogPlayerBinding? = null
    private val binding get() = _binding!!

    private lateinit var repo: RecordingRepository
    private var currentItem: RecordingItem? = null
    private var mediaPlayer: MediaPlayer? = null
    private var isPrepared = false
    private var userSeeking = false
    private val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
    private var speedIndex = 0

    var onLibraryMutated: (() -> Unit)? = null

    private val progressHandler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            val b = _binding
            if (mp != null && isPrepared && b != null) {
                try {
                    val posMs = mp.currentPosition
                    if (!userSeeking) {
                        b.seekBarPlayer.progress = posMs
                        b.tvPosTime.text = CallTitleParser.formatDuration(posMs / 1000.0)
                    }
                    if (mp.isPlaying) {
                        progressHandler.postDelayed(this, 250L)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogPlayerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.setOnShowListener { dlg ->
            val sheet = (dlg as? BottomSheetDialog)
                ?.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                BottomSheetBehavior.from(it).state = BottomSheetBehavior.STATE_EXPANDED
            }
        }

        val ctx = requireContext()
        repo = RecordingRepository.defaultFor(ctx)
        val path = arguments?.getString(ARG_FILE_PATH).orEmpty()
        val item = repo.findByFile(File(path))
        if (item == null) {
            Toast.makeText(ctx, "Không tìm thấy file ghi âm.", Toast.LENGTH_SHORT).show()
            dismissAllowingStateLoss()
            return
        }
        currentItem = item

        bindItemDetails(item)
        setupMediaPlayer(item)
        wireActions()
    }

    private fun bindItemDetails(item: RecordingItem) {
        binding.tvPlayerCaller.text = item.callerName
        val durStr = CallTitleParser.formatDuration(item.durationSec)
        binding.tvPlayerSubtitle.text = "${item.callType.labelVi} • ${item.startedAt} • $durStr"
        binding.btnPlayerStar.setImageResource(
            if (item.favorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
        )
        binding.etPlayerNote.setText(item.note)
        binding.tvTotalTime.text = durStr

        renderBookmarks(item)
        renderAiText(item)
    }

    private fun renderBookmarks(item: RecordingItem) {
        val marks = item.timestamps
        if (marks.isEmpty()) {
            binding.tvBookmarksHeader.visibility = View.GONE
            binding.chipGroupBookmarks.visibility = View.GONE
            return
        }
        binding.tvBookmarksHeader.visibility = View.VISIBLE
        binding.chipGroupBookmarks.visibility = View.VISIBLE
        binding.chipGroupBookmarks.removeAllViews()

        for (mark in marks) {
            val chip = Chip(requireContext()).apply {
                text = "${CallTitleParser.formatDuration(mark.timeSec)} — ${mark.label}"
                isClickable = true
                setOnClickListener {
                    seekToSeconds(mark.timeSec)
                }
            }
            binding.chipGroupBookmarks.addView(chip)
        }
    }

    private fun renderAiText(item: RecordingItem) {
        if (!item.hasAi) {
            binding.tvAiOutput.visibility = View.GONE
            return
        }
        binding.tvAiOutput.visibility = View.VISIBLE
        val sb = StringBuilder()
        if (item.summary.isNotBlank()) {
            sb.append("TÓM TẮT CUỘC GỌI:\n").append(item.summary).append("\n\n")
        }
        if (item.transcription.isNotBlank()) {
            sb.append("CHÉP LỜI CHI TIẾT:\n").append(item.transcription)
        }
        binding.tvAiOutput.text = sb.toString().trim()
    }

    private fun setupMediaPlayer(item: RecordingItem) {
        isPrepared = false
        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            mp.setDataSource(item.file.absolutePath)
            mp.setOnPreparedListener { player ->
                isPrepared = true
                val durMs = player.duration.coerceAtLeast(1000)
                binding.seekBarPlayer.max = durMs
                binding.tvTotalTime.text = CallTitleParser.formatDuration(durMs / 1000.0)
                togglePlayPause(startNow = true)
            }
            mp.setOnCompletionListener {
                progressHandler.removeCallbacks(progressRunnable)
                binding.seekBarPlayer.progress = 0
                binding.tvPosTime.text = "00:00"
                updatePlayButton(false)
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            Toast.makeText(requireContext(), "Không thể phát file âm thanh này.", Toast.LENGTH_SHORT).show()
        }

        binding.seekBarPlayer.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvPosTime.text = CallTitleParser.formatDuration(progress / 1000.0)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                if (isPrepared) {
                    mediaPlayer?.seekTo(seekBar?.progress ?: 0)
                }
            }
        })
    }

    private fun wireActions() {
        binding.btnPlayPause.setOnClickListener {
            togglePlayPause(startNow = null)
        }

        binding.btnBack10.setOnClickListener {
            val mp = mediaPlayer ?: return@setOnClickListener
            if (!isPrepared) return@setOnClickListener
            val target = (mp.currentPosition - 10_000).coerceAtLeast(0)
            mp.seekTo(target)
            binding.seekBarPlayer.progress = target
            binding.tvPosTime.text = CallTitleParser.formatDuration(target / 1000.0)
        }

        binding.btnFwd10.setOnClickListener {
            val mp = mediaPlayer ?: return@setOnClickListener
            if (!isPrepared) return@setOnClickListener
            val target = (mp.currentPosition + 10_000).coerceAtMost(mp.duration)
            mp.seekTo(target)
            binding.seekBarPlayer.progress = target
            binding.tvPosTime.text = CallTitleParser.formatDuration(target / 1000.0)
        }

        binding.btnSpeed.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val spd = speeds[speedIndex]
            binding.btnSpeed.text = "Tốc độ: ${spd}x"
            val mp = mediaPlayer
            if (mp != null && isPrepared) {
                try {
                    val wasPlaying = mp.isPlaying
                    mp.playbackParams = PlaybackParams().setSpeed(spd)
                    if (!wasPlaying) mp.pause()
                } catch (_: Exception) {
                }
            }
        }

        binding.btnPlayerStar.setOnClickListener {
            val item = currentItem ?: return@setOnClickListener
            val updated = repo.toggleFavorite(item)
            currentItem = updated
            bindItemDetails(updated)
            onLibraryMutated?.invoke()
        }

        binding.btnMarkHere.setOnClickListener {
            val item = currentItem ?: return@setOnClickListener
            val posSec = if (isPrepared) ((mediaPlayer?.currentPosition ?: 0) / 1000.0) else 0.0
            val updated = repo.addTimestamp(item, posSec, "Mốc ${CallTitleParser.formatDuration(posSec)}")
            currentItem = updated
            renderBookmarks(updated)
            onLibraryMutated?.invoke()
            Toast.makeText(requireContext(), "Đã đánh dấu mốc tại ${CallTitleParser.formatDuration(posSec)}", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveNote.setOnClickListener {
            val item = currentItem ?: return@setOnClickListener
            val noteText = binding.etPlayerNote.text?.toString().orEmpty()
            val updated = repo.updateNote(item, noteText)
            currentItem = updated
            onLibraryMutated?.invoke()
            Toast.makeText(requireContext(), "Đã lưu ghi chú.", Toast.LENGTH_SHORT).show()
        }

        binding.btnAnalyzeAi.setOnClickListener {
            runAiAnalysis()
        }

        binding.btnShareAudio.setOnClickListener {
            val item = currentItem ?: return@setOnClickListener
            ShareHelper.shareAudioToZaloOrChooser(requireContext(), item, preferZalo = true)
        }

        binding.btnShareMinutes.setOnClickListener {
            val item = currentItem ?: return@setOnClickListener
            ShareHelper.shareMinutesText(requireContext(), repo, item)
        }

        binding.btnRenameRec.setOnClickListener {
            promptRename()
        }

        binding.btnDeleteRec.setOnClickListener {
            confirmDelete()
        }
    }

    private fun togglePlayPause(startNow: Boolean?) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val shouldPlay = startNow ?: !mp.isPlaying
        if (shouldPlay) {
            try {
                val spd = speeds[speedIndex]
                if (spd != 1.0f) {
                    mp.playbackParams = PlaybackParams().setSpeed(spd)
                }
                mp.start()
                updatePlayButton(true)
                progressHandler.removeCallbacks(progressRunnable)
                progressHandler.post(progressRunnable)
            } catch (_: Exception) {
            }
        } else {
            if (mp.isPlaying) {
                mp.pause()
            }
            progressHandler.removeCallbacks(progressRunnable)
            updatePlayButton(false)
        }
    }

    private fun seekToSeconds(sec: Double) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val targetMs = (sec * 1000.0).toInt().coerceIn(0, mp.duration)
        mp.seekTo(targetMs)
        binding.seekBarPlayer.progress = targetMs
        binding.tvPosTime.text = CallTitleParser.formatDuration(targetMs / 1000.0)
        if (!mp.isPlaying) togglePlayPause(startNow = true)
    }

    private fun updatePlayButton(playing: Boolean) {
        if (playing) {
            binding.btnPlayPause.text = "TẠM DỪNG"
            binding.btnPlayPause.icon = ContextCompat.getDrawable(requireContext(), R.drawable.ic_pause)
        } else {
            binding.btnPlayPause.text = "NGHE"
            binding.btnPlayPause.icon = ContextCompat.getDrawable(requireContext(), R.drawable.ic_play)
        }
    }

    private fun runAiAnalysis() {
        val item = currentItem ?: return
        val ctx = requireContext()
        val apiKey = SecretStore(ctx).loadGeminiApiKey()
        if (apiKey.isBlank()) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Chưa nhập khóa Gemini AI")
                .setMessage("Để tóm tắt và chép lời cuộc gọi bằng AI, hãy nhờ con hoặc vào mục Cài đặt → Trợ lý AI Gemini để nhập API Key.")
                .setPositiveButton("Đã hiểu", null)
                .show()
            return
        }

        binding.btnAnalyzeAi.isEnabled = false
        binding.progressAi.visibility = View.VISIBLE
        binding.btnAnalyzeAi.text = "AI đang nghe và chép lời..."

        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                GeminiAiClient.analyzeRecording(apiKey, item.file, item.callerName, item.callType)
            }
            if (!isAdded || _binding == null) return@launch
            binding.progressAi.visibility = View.GONE
            binding.btnAnalyzeAi.isEnabled = true
            binding.btnAnalyzeAi.text = "Tóm tắt & Chép lời bằng AI"

            result.onSuccess { ai ->
                val updated = repo.saveAiResult(item, ai.summary, ai.transcription)
                currentItem = updated
                renderAiText(updated)
                onLibraryMutated?.invoke()
                Toast.makeText(ctx, "Đã tóm tắt & chép lời xong (${ai.modelUsed})", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Không phân tích được lúc này")
                    .setMessage(err.message ?: "Vui lòng kiểm tra kết nối mạng và API Key.")
                    .setPositiveButton("Đóng", null)
                    .show()
            }
        }
    }

    private fun promptRename() {
        val item = currentItem ?: return
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(item.callerName)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            textSize = 18f
            setPadding(40, 24, 40, 24)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Đổi tên người gọi")
            .setView(input)
            .setPositiveButton("Lưu tên mới") { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (newName.isNotEmpty()) {
                    val wasPlaying = mediaPlayer?.isPlaying == true
                    mediaPlayer?.release()
                    mediaPlayer = null
                    val updated = repo.renameRecording(item, newName)
                    currentItem = updated
                    bindItemDetails(updated)
                    setupMediaPlayer(updated)
                    if (!wasPlaying) updatePlayButton(false)
                    onLibraryMutated?.invoke()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun confirmDelete() {
        val item = currentItem ?: return
        val ctx = requireContext()
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Xóa bản ghi âm này?")
            .setMessage("Bản ghi \"${item.callerName}\" sẽ bị xóa khỏi điện thoại và không thể khôi phục.")
            .setPositiveButton("XÓA BẢN GHI") { _, _ ->
                mediaPlayer?.release()
                mediaPlayer = null
                repo.deleteRecording(item)
                onLibraryMutated?.invoke()
                dismissAllowingStateLoss()
            }
            .setNegativeButton("Hủy bỏ", null)
            .show()
    }

    override fun onDismiss(dialog: DialogInterface) {
        progressHandler.removeCallbacks(progressRunnable)
        runCatching {
            if (mediaPlayer?.isPlaying == true) mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        progressHandler.removeCallbacks(progressRunnable)
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_FILE_PATH = "arg_file_path"

        fun newInstance(item: RecordingItem, onMutated: (() -> Unit)? = null): PlayerBottomSheetDialog {
            return PlayerBottomSheetDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_FILE_PATH, item.file.absolutePath)
                }
                onLibraryMutated = onMutated
            }
        }
    }
}
