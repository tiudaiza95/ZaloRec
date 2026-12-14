package com.zalorec.android.ui

import android.content.DialogInterface
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.R
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.databinding.DialogPlayerBinding
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.util.CallTitleParser
import com.zalorec.android.util.ShareHelper
import java.io.File

class PlayerBottomSheetDialog : BottomSheetDialogFragment() {

    private var _binding: DialogPlayerBinding? = null
    private val binding get() = _binding!!

    private lateinit var repo: RecordingRepository
    private var currentItem: RecordingItem? = null
    private var mediaPlayer: MediaPlayer? = null
    private var isPrepared = false
    private var userSeeking = false
    private val handler = Handler(Looper.getMainLooper())
    private var resumeMs = 0
    private var autoPlay = true

    private val progress = object : Runnable {
        override fun run() {
            withPlayer { mp ->
                if (!userSeeking) showPosition(mp.currentPosition)
                if (mp.isPlaying) handler.postDelayed(this, 250L)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?): View {
        _binding = DialogPlayerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, saved: Bundle?) {
        repo = RecordingRepository.defaultFor(requireContext())
        val path = saved?.getString(PATH) ?: arguments?.getString(PATH).orEmpty()
        val item = repo.findByFile(File(path))
        if (item == null) {
            Toast.makeText(requireContext(), "Không tìm thấy bản ghi.", Toast.LENGTH_SHORT).show()
            dismissAllowingStateLoss()
            return
        }
        resumeMs = saved?.getInt(POSITION) ?: 0
        autoPlay = saved == null
        bindItem(item)
        binding.btnPlayPause.setOnClickListener { withPlayer { play(it, !it.isPlaying) } }
        binding.btnBack10.setOnClickListener { withPlayer { seek(it, it.currentPosition - 10_000) } }
        binding.btnFwd10.setOnClickListener { withPlayer { seek(it, it.currentPosition + 10_000) } }
        binding.seekBarPlayer.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { userSeeking = true }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser) binding.tvPosTime.text = CallTitleParser.formatDuration(value / 1000.0)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                userSeeking = false
                withPlayer { seek(it, bar.progress) }
            }
        })
        binding.btnPlayerStar.setOnClickListener { changeItem { repo.toggleFavorite(it) } }
        binding.btnShareAudio.setOnClickListener {
            currentItem?.let { ShareHelper.shareAudioToZaloOrChooser(requireContext(), it) }
        }
        binding.btnRenameRec.setOnClickListener {
            val current = currentItem ?: return@setOnClickListener
            RenameCallerDialog.show(requireContext(), viewLifecycleOwner, current.callerName) { name ->
                // The prepared player holds an open descriptor that survives renaming.
                changeItem { repo.renameRecording(it, name) }
            }
        }
        binding.btnDeleteRec.setOnClickListener {
            val current = currentItem ?: return@setOnClickListener
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Xóa vĩnh viễn bản ghi?")
                .setMessage("Bạn sẽ không thể khôi phục bản ghi “" + current.callerName + "”.")
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Xóa") { _, _ ->
                    if (runCatching { repo.deleteRecording(current) }.getOrDefault(false)) {
                        releasePlayer()
                        notifyChange()
                        dismissAllowingStateLoss()
                    } else storageError()
                }.create().showUntilDestroyed(viewLifecycleOwner)
        }
    }

    private fun bindItem(item: RecordingItem) {
        currentItem = item
        binding.tvPlayerCaller.text = item.callerName
        binding.tvPlayerSubtitle.text = item.callLabel + " • " + CallTitleParser.formatRecordingTime(item.startedAt)
        binding.btnPlayerStar.setImageResource(if (item.favorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline)
        binding.btnPlayerStar.contentDescription = if (item.favorite) "Bỏ gắn sao" else "Gắn sao"
        if (!isPrepared) binding.tvTotalTime.text = CallTitleParser.formatDuration(item.durationSec)
    }

    private fun changeItem(change: (RecordingItem) -> RecordingItem) {
        val item = currentItem ?: return
        runCatching { change(item) }.onSuccess {
            bindItem(it)
            notifyChange()
        }.onFailure { storageError() }
    }

    private fun storageError() {
        Toast.makeText(requireContext(), "Không lưu được thay đổi. Hãy kiểm tra bộ nhớ.", Toast.LENGTH_LONG).show()
    }

    private fun notifyChange() = parentFragmentManager.setFragmentResult(CHANGED, Bundle())

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.state = BottomSheetBehavior.STATE_EXPANDED
        val item = currentItem ?: return
        enableControls(false)
        try {
            val mp = MediaPlayer()
            mediaPlayer = mp
            mp.setOnErrorListener { player, _, _ ->
                if (player === mediaPlayer) playbackError()
                true
            }
            mp.setOnPreparedListener { player ->
                if (player !== mediaPlayer || _binding == null) return@setOnPreparedListener
                isPrepared = true
                enableControls(true)
                withPlayer {
                    binding.seekBarPlayer.max = it.duration.coerceAtLeast(1)
                    binding.tvTotalTime.text = CallTitleParser.formatDuration(it.duration / 1000.0)
                    if (resumeMs > 0) seek(it, resumeMs)
                    if (autoPlay) play(it, true) else updateButton(false)
                    autoPlay = false
                }
            }
            mp.setOnCompletionListener { player ->
                if (player !== mediaPlayer || _binding == null) return@setOnCompletionListener
                handler.removeCallbacks(progress)
                showPosition(0)
                updateButton(false)
            }
            mp.setDataSource(item.file.absolutePath)
            mp.prepareAsync()
        } catch (_: Exception) {
            playbackError()
        }
    }

    private fun enableControls(enabled: Boolean) {
        binding.btnPlayPause.isEnabled = enabled
        binding.btnBack10.isEnabled = enabled
        binding.btnFwd10.isEnabled = enabled
        binding.seekBarPlayer.isEnabled = enabled
    }

    private fun withPlayer(action: (MediaPlayer) -> Unit) {
        val mp = mediaPlayer ?: return
        if (!isPrepared || _binding == null) return
        try { action(mp) } catch (_: Exception) { playbackError() }
    }

    private fun play(mp: MediaPlayer, start: Boolean) {
        handler.removeCallbacks(progress)
        if (start) {
            mp.start()
            handler.post(progress)
        } else mp.pause()
        updateButton(start)
    }

    private fun updateButton(playing: Boolean) {
        binding.btnPlayPause.text = if (playing) "Tạm dừng" else "Phát"
        binding.btnPlayPause.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun seek(mp: MediaPlayer, ms: Int) {
        val target = ms.coerceIn(0, binding.seekBarPlayer.max)
        mp.seekTo(target)
        showPosition(target)
    }

    private fun showPosition(ms: Int) {
        binding.seekBarPlayer.progress = ms
        binding.tvPosTime.text = CallTitleParser.formatDuration(ms / 1000.0)
    }

    private fun playbackError() {
        releasePlayer()
        if (_binding == null) return
        enableControls(false)
        binding.btnPlayPause.text = "Không phát được bản ghi"
    }

    private fun releasePlayer() {
        handler.removeCallbacks(progress)
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        isPrepared = false
        userSeeking = false
        try {
            mp.setOnPreparedListener(null)
            mp.setOnCompletionListener(null)
            mp.setOnErrorListener(null)
        } finally {
            mp.release()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PATH, currentItem?.file?.absolutePath)
        outState.putInt(POSITION, _binding?.seekBarPlayer?.progress ?: resumeMs)
    }

    override fun onStop() {
        resumeMs = _binding?.seekBarPlayer?.progress ?: resumeMs
        autoPlay = false
        releasePlayer()
        super.onStop()
    }

    override fun onDismiss(dialog: DialogInterface) {
        releasePlayer()
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        releasePlayer()
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val CHANGED = "recordings_changed"
        private const val PATH = "arg_file_path"
        private const val POSITION = "position"

        fun open(manager: androidx.fragment.app.FragmentManager, item: RecordingItem) {
            if (manager.isStateSaved || manager.findFragmentByTag("player") != null) return
            PlayerBottomSheetDialog().apply {
                arguments = Bundle().apply { putString(PATH, item.file.absolutePath) }
            }.showNow(manager, "player")
        }
    }
}
