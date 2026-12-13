package com.zalorec.android.ui

import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.R
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.databinding.FragmentLibraryBinding
import com.zalorec.android.model.LibraryFilter
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.service.RecordingSessionController
import com.zalorec.android.util.ShareHelper

class LibraryFragment : Fragment() {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!

    private lateinit var repo: RecordingRepository
    private lateinit var adapter: RecordingAdapter
    private var allItems: List<RecordingItem> = emptyList()
    private var currentFilter: LibraryFilter = LibraryFilter.ALL

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        repo = RecordingRepository.defaultFor(requireContext())

        adapter = RecordingAdapter(
            onPlayClick = { item ->
                PlayerBottomSheetDialog.newInstance(item) { reloadRecordings() }
                    .show(parentFragmentManager, "player")
            },
            onShareClick = { item ->
                ShareHelper.shareAudioToZaloOrChooser(requireContext(), item, preferZalo = true)
            },
            onStarClick = { item ->
                repo.toggleFavorite(item)
                reloadRecordings()
            },
            onMoreClick = { item, anchor ->
                showMoreMenu(item, anchor)
            }
        )

        binding.rvRecordings.layoutManager = LinearLayoutManager(requireContext())
        binding.rvRecordings.adapter = adapter

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            currentFilter = when (checkedIds.firstOrNull()) {
                R.id.chipVideo -> LibraryFilter.VIDEO
                R.id.chipVoice -> LibraryFilter.VOICE
                R.id.chipFavorite -> LibraryFilter.FAVORITE
                else -> LibraryFilter.ALL
            }
            applyFilter()
        }

        RecordingSessionController.state.observe(viewLifecycleOwner) { st ->
            if (!st.isRecording && st.lastSavedItem != null) {
                reloadRecordings()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        reloadRecordings()
    }

    fun reloadRecordings() {
        if (!isAdded || _binding == null) return
        allItems = repo.listRecordings()
        applyFilter()
    }

    private fun applyFilter() {
        val q = binding.etSearch.text?.toString().orEmpty()
        val filtered = repo.filterAndSearch(allItems, q, currentFilter)
        adapter.submitList(filtered)

        val totalSize = RecordingRepository.formatSize(filtered.sumOf { it.sizeBytes })
        binding.tvSummaryCount.text = "${filtered.size} bản ghi • $totalSize"
        binding.tvEmptyLibrary.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.rvRecordings.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showMoreMenu(item: RecordingItem, anchor: View) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add(0, 1, 0, "Nghe, xem ghi chú & Tóm tắt AI")
        popup.menu.add(0, 2, 1, "Đổi tên người gọi")
        popup.menu.add(0, 3, 2, "Gửi biên bản cuộc gọi")
        popup.menu.add(0, 4, 3, "Lưu bản sao vào thư mục Nhạc")
        popup.menu.add(0, 5, 4, "Xóa bản ghi")
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                1 -> PlayerBottomSheetDialog.newInstance(item) { reloadRecordings() }
                    .show(parentFragmentManager, "player")
                2 -> promptRename(item)
                3 -> ShareHelper.shareMinutesText(requireContext(), repo, item)
                4 -> {
                    val uri = RecordingRepository.exportToPublicMusic(requireContext(), item)
                    Toast.makeText(
                        requireContext(),
                        if (uri != null) "Đã lưu vào thư mục Music/ZaloRec trên máy." else "Không xuất được ra thư mục Nhạc.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                5 -> confirmDelete(item)
            }
            true
        }
        popup.show()
    }

    private fun promptRename(item: RecordingItem) {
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
                    repo.renameRecording(item, newName)
                    reloadRecordings()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun confirmDelete(item: RecordingItem) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Xóa bản ghi âm này?")
            .setMessage("Bản ghi \"${item.callerName}\" sẽ bị xóa vĩnh viễn khỏi máy.")
            .setPositiveButton("XÓA BẢN GHI") { _, _ ->
                repo.deleteRecording(item)
                reloadRecordings()
            }
            .setNegativeButton("Hủy bỏ", null)
            .show()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
