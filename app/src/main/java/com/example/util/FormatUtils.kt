package com.example.util

import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FormatUtils {

    private val dateFormat = ThreadLocal.withInitial {
        SimpleDateFormat("dd-MM-yyyy HH:mm", Locale.getDefault())
    }

    private val dateTimeSecondsFormat = ThreadLocal.withInitial {
        SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.getDefault())
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.1f GB", gb)
    }

    fun formatFileSizeDetailed(bytes: Long): String {
        val exact = NumberFormat.getIntegerInstance(Locale.getDefault()).format(bytes)
        return "${formatFileSize(bytes)} ($exact bytes)"
    }

    fun formatDate(millis: Long): String {
        if (millis <= 0L) return "—"
        return dateFormat.get()?.format(Date(millis)) ?: "—"
    }

    fun formatDateWithSeconds(millis: Long): String {
        if (millis <= 0L) return "Unavailable"
        return dateTimeSecondsFormat.get()?.format(Date(millis)) ?: "Unavailable"
    }
}
