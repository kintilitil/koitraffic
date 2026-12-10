package com.example.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemPacketLogBinding
import com.example.model.Direction
import com.example.model.LoggedPacketItem

class PacketLogAdapter : ListAdapter<LoggedPacketItem, PacketLogAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemPacketLogBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ViewHolder(private val binding: ItemPacketLogBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: LoggedPacketItem) {
            val ctx = binding.root.context
            binding.tvPacketTime.text = item.shortTime
            binding.tvDirection.text = item.direction.tag
            binding.tvOpcode.text = "op:${item.opcode.toInt()}"
            binding.tvLabel.text = item.label
            binding.tvHexPreview.text = item.hexPreview

            val dirColor = if (item.direction == Direction.CLIENT_TO_SERVER) {
                ContextCompat.getColor(ctx, R.color.accent_cyan)
            } else {
                ContextCompat.getColor(ctx, R.color.accent_amber)
            }
            binding.tvDirection.setTextColor(dirColor)
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<LoggedPacketItem>() {
            override fun areItemsTheSame(oldItem: LoggedPacketItem, newItem: LoggedPacketItem): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: LoggedPacketItem, newItem: LoggedPacketItem): Boolean {
                return oldItem == newItem
            }
        }
    }
}
