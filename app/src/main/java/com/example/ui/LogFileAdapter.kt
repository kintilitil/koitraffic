package com.example.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemLogFileBinding
import com.example.log.LogFileManager
import com.example.model.LogFileItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class LogFileAdapter(
    private val onShare: (LogFileItem) -> Unit,
    private val onCopyToDownloads: (LogFileItem) -> Unit,
    private val onDelete: (LogFileItem) -> Unit
) : ListAdapter<LogFileItem, LogFileAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemLogFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val binding: ItemLogFileBinding) : RecyclerView.ViewHolder(binding.root) {
        private val dateFormat = SimpleDateFormat("dd MMM yyyy HH:mm", Locale("id", "ID")).apply {
            timeZone = TimeZone.getTimeZone("Asia/Jakarta")
        }

        fun bind(item: LogFileItem) {
            binding.tvLogFileName.text = item.fileName
            val sizeLabel = LogFileManager.formatByteSize(item.sizeBytes)
            val dateLabel = dateFormat.format(Date(item.lastModifiedMillis))
            binding.tvLogMeta.text = "$sizeLabel • $dateLabel"

            binding.tvActiveBadge.visibility = if (item.isActiveRecording) View.VISIBLE else View.GONE
            binding.btnDeleteLog.isEnabled = !item.isActiveRecording
            binding.btnDeleteLog.alpha = if (item.isActiveRecording) 0.35f else 1.0f

            binding.btnShareLog.setOnClickListener { onShare(item) }
            binding.btnDownloadLog.setOnClickListener { onCopyToDownloads(item) }
            binding.btnDeleteLog.setOnClickListener { onDelete(item) }
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<LogFileItem>() {
            override fun areItemsTheSame(oldItem: LogFileItem, newItem: LogFileItem): Boolean {
                return oldItem.filePath == newItem.filePath
            }

            override fun areContentsTheSame(oldItem: LogFileItem, newItem: LogFileItem): Boolean {
                return oldItem == newItem
            }
        }
    }
}
