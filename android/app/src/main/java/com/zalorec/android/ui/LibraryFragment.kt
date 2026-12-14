package com.zalorec.android.ui

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
    private var reloadJob: Job? = null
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
                PlayerBottomSheetDialog.open(parentFragmentManager, item)
            },
            onShareClick = { item ->
                ShareHelper.shareAudioToZaloOrChooser(requireContext(), item)
            },
            onStarClick = { item ->
                runCatching { repo.toggleFavorite(item) }.onFailure { showStorageError() }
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
            if (st.lastSavedNotice.isNotEmpty()) {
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
        reloadJob?.cancel()
        reloadJob = viewLifecycleOwner.lifecycleScope.launch {
            allItems = withContext(Dispatchers.IO) {
                repo.listRecordings().filterNot { it.file == RecordingSessionController.currentFile() }
            }
            applyFilter()
        }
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
        popup.menu.add(0, 1, 0, "Nghe lại")
        popup.menu.add(0, 2, 1, "Đổi tên")
        popup.menu.add(0, 3, 2, "Xóa bản ghi")
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                1 -> PlayerBottomSheetDialog.open(parentFragmentManager, item)
                2 -> promptRename(item)
                3 -> confirmDelete(item)
            }
            true
        }
        popup.show()
    }

    private fun promptRename(item: RecordingItem) {
        RenameCallerDialog.show(requireContext(), viewLifecycleOwner, item.callerName) { newName ->
            runCatching { repo.renameRecording(item, newName) }.onFailure { showStorageError() }
            reloadRecordings()
        }
    }

    private fun confirmDelete(item: RecordingItem) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Xóa bản ghi âm này?")
            .setMessage("Bản ghi \"${item.callerName}\" sẽ bị xóa vĩnh viễn khỏi máy.")
            .setPositiveButton("XÓA BẢN GHI") { _, _ ->
                if (!runCatching { repo.deleteRecording(item) }.getOrDefault(false)) showStorageError()
                reloadRecordings()
            }
            .setNegativeButton("Hủy bỏ", null)
            .create().showUntilDestroyed(viewLifecycleOwner)
    }

    private fun showStorageError() {
        Toast.makeText(requireContext(), "Không lưu được thay đổi. Hãy kiểm tra bộ nhớ.", Toast.LENGTH_LONG).show()
    }

    override fun onDestroyView() {
        binding.rvRecordings.adapter = null
        reloadJob = null
        _binding = null
        super.onDestroyView()
    }
}
