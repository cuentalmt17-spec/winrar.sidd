package com.siddhartha.winrar

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.siddhartha.winrar.databinding.ItemFileBinding

class FileAdapter(
    private val onFolderClick: (FileItem) -> Unit,
    private val onSelectionChanged: () -> Unit
) : RecyclerView.Adapter<FileAdapter.ViewHolder>() {

    private var items: List<FileItem> = emptyList()

    fun submitList(newItems: List<FileItem>) {
        items = newItems
        notifyDataSetChanged()
        onSelectionChanged()
    }

    fun getSelectedItems(): List<FileItem> = items.filter { it.isSelected }

    fun toggleSelectAll() {
        val selectable = items.filter { it.category != FileCategory.FOLDER }
        if (selectable.isEmpty()) return
        val allSelected = selectable.all { it.isSelected }
        selectable.forEach { it.isSelected = !allSelected }
        notifyDataSetChanged()
        onSelectionChanged()
    }

    inner class ViewHolder(val binding: ItemFileBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            tvFileName.text = item.name
            tvFileMeta.text = item.meta

            when (item.category) {
                FileCategory.FOLDER -> {
                    tvBadge.text = "DIR"
                    cbSelect.visibility = View.GONE
                    rootItem.setBackgroundResource(R.drawable.bg_card)
                    rootItem.setOnClickListener { onFolderClick(item) }
                }
                FileCategory.ARCHIVE -> {
                    tvBadge.text = "ZIP"
                    cbSelect.visibility = View.VISIBLE
                    cbSelect.isChecked = item.isSelected
                    rootItem.setBackgroundResource(if (item.isSelected) R.drawable.bg_card_selected else R.drawable.bg_card)
                    rootItem.setOnClickListener {
                        item.isSelected = !item.isSelected
                        notifyItemChanged(position)
                        onSelectionChanged()
                    }
                }
                FileCategory.SPLIT_FIRST -> {
                    tvBadge.text = "PART"
                    cbSelect.visibility = View.VISIBLE
                    cbSelect.isChecked = item.isSelected
                    rootItem.setBackgroundResource(if (item.isSelected) R.drawable.bg_card_selected else R.drawable.bg_card)
                    rootItem.setOnClickListener {
                        item.isSelected = !item.isSelected
                        notifyItemChanged(position)
                        onSelectionChanged()
                    }
                }
                FileCategory.VIDEO_OR_FILE -> {
                    tvBadge.text = item.file.extension.uppercase().take(4).ifBlank { "FILE" }
                    cbSelect.visibility = View.VISIBLE
                    cbSelect.isChecked = item.isSelected
                    rootItem.setBackgroundResource(if (item.isSelected) R.drawable.bg_card_selected else R.drawable.bg_card)
                    rootItem.setOnClickListener {
                        item.isSelected = !item.isSelected
                        notifyItemChanged(position)
                        onSelectionChanged()
                    }
                }
            }
        }
    }
}
