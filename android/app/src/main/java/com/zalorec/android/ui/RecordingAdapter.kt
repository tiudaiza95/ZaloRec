package com.zalorec.android.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.zalorec.android.R
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.databinding.ItemRecordingBinding
import com.zalorec.android.model.RecordingItem
import com.zalorec.android.util.CallTitleParser

class RecordingAdapter(
    private val onPlayClick: (RecordingItem) -> Unit,
    private val onShareClick: (RecordingItem) -> Unit,
    private val onStarClick: (RecordingItem) -> Unit,
    private val onMoreClick: (RecordingItem, View) -> Unit
) : RecyclerView.Adapter<RecordingAdapter.ViewHolder>() {

    private var items: List<RecordingItem> = emptyList()

    fun submitList(newItems: List<RecordingItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemRecordingBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(private val binding: ItemRecordingBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: RecordingItem) {
            binding.tvItemCaller.text = item.callerName
            val durStr = CallTitleParser.formatDuration(item.durationSec)
            val sizeStr = RecordingRepository.formatSize(item.sizeBytes)
            binding.tvItemMeta.text = "${item.startedAt} • $durStr • $sizeStr"

            binding.btnItemStar.setImageResource(
                if (item.favorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )

            val badges = buildList {
                add(item.callType.labelVi)
                if (item.favorite) add("★ Quan trọng")
                if (item.timestamps.isNotEmpty()) add("🚩 ${item.timestamps.size} mốc")
                if (item.hasAi) add("✨ Đã tóm tắt AI")
                if (item.silentWarning) add("⚠ Âm nhỏ")
            }
            binding.tvItemBadges.text = badges.joinToString("  •  ")

            val preview = item.summary.ifBlank { item.note }.trim()
            if (preview.isNotEmpty()) {
                binding.tvItemPreview.visibility = View.VISIBLE
                binding.tvItemPreview.text = preview
            } else {
                binding.tvItemPreview.visibility = View.GONE
            }

            binding.root.setOnClickListener { onPlayClick(item) }
            binding.btnItemPlay.setOnClickListener { onPlayClick(item) }
            binding.btnItemShare.setOnClickListener { onShareClick(item) }
            binding.btnItemStar.setOnClickListener { onStarClick(item) }
            binding.btnItemMore.setOnClickListener { onMoreClick(item, it) }
        }
    }
}
