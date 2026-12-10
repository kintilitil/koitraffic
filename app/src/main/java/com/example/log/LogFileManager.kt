package com.example.log

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.model.LogFileItem
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Manages recorded traffic-*.log files inside the app's private files directory.
 */
object LogFileManager {

    fun listLogFiles(context: Context, activeFileName: String?): List<LogFileItem> {
        val dir = context.filesDir
        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith("traffic-") && file.name.endsWith(".log")
        } ?: return emptyList()

        return files
            .sortedByDescending { it.lastModified() }
            .map { file ->
                LogFileItem(
                    fileName = file.name,
                    filePath = file.absolutePath,
                    sizeBytes = file.length(),
                    lastModifiedMillis = file.lastModified(),
                    isActiveRecording = file.name == activeFileName
                )
            }
    }

    fun deleteLogFile(filePath: String): Boolean {
        val file = File(filePath)
        return file.exists() && file.delete()
    }

    /**
     * Copies a log file into the public Downloads directory on Android 10+ (API 29+)
     * via MediaStore without requiring any storage permissions.
     * On Android 8-9 (API 26-28), returns null so the caller can launch SAF CreateDocument.
     */
    fun copyToDownloadsMediaStore(context: Context, sourceFile: File): Result<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result.failure(UnsupportedOperationException("SAF_REQUIRED"))
        }
        return try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, sourceFile.name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return Result.failure(IOException("Gagal membuat entri MediaStore Downloads"))

            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                }
            } ?: return Result.failure(IOException("Gagal membuka stream tujuan"))

            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            Result.success(sourceFile.name)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun formatByteSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(java.util.Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
