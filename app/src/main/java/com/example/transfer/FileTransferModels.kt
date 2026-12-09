package com.example.transfer

import com.example.model.BrowserLocation

enum class TransferOperationType {
    COPY,
    MOVE
}

enum class FileTransferStatus {
    IDLE,
    PREPARING,
    RUNNING,
    CANCELLING,
    COMPLETED,
    CANCELLED,
    FAILED
}

data class FileTransferState(
    val operationId: Long = 0L,
    val type: TransferOperationType = TransferOperationType.COPY,
    val destinationDisplayPath: String = "",
    val destinationLocation: BrowserLocation? = null,
    val totalFiles: Int = 0,
    val completedFiles: Int = 0,
    val currentFileName: String = "",
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val isHiddenInBackground: Boolean = false,
    val status: FileTransferStatus = FileTransferStatus.IDLE,
    val resultMessage: String? = null,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = status == FileTransferStatus.PREPARING ||
            status == FileTransferStatus.RUNNING ||
            status == FileTransferStatus.CANCELLING

    val remainingFiles: Int
        get() = (totalFiles - completedFiles).coerceAtLeast(0)

    val progressPercent: Int
        get() = when {
            status == FileTransferStatus.COMPLETED -> 100
            totalBytes > 0L -> ((bytesTransferred * 100L) / totalBytes).toInt().coerceIn(0, 100)
            totalFiles > 0 -> ((completedFiles * 100) / totalFiles).coerceIn(0, 100)
            else -> 0
        }

    val shouldShowDialog: Boolean
        get() = isActive && !isHiddenInBackground

    val shouldShowBanner: Boolean
        get() = isActive && isHiddenInBackground
}

data class TransferCompletionEvent(
    val operationId: Long,
    val type: TransferOperationType,
    val status: FileTransferStatus,
    val message: String,
    val destinationLocation: BrowserLocation?
)
