package com.example.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.TextPadApp
import com.example.util.FormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class FileTransferService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private var lastNotificationTimeMillis = 0L

    private val transferManager: FileTransferManager
        get() = (application as TextPadApp).fileTransferManager

    private val notificationManager: NotificationManager
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        if (intent?.action == ACTION_CANCEL) {
            transferManager.cancelTransfer()
            return START_NOT_STICKY
        }

        val currentState = transferManager.state.value
        val initialNotification = buildProgressNotification(currentState)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID_PROGRESS, initialNotification, serviceType)

        if (!currentState.isActive) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (collectJob == null || collectJob?.isActive != true) {
            collectJob = serviceScope.launch {
                transferManager.state.collect { state ->
                    when {
                        state.isActive -> {
                            val now = System.currentTimeMillis()
                            if (now - lastNotificationTimeMillis >= 400L) {
                                lastNotificationTimeMillis = now
                                notificationManager.notify(
                                    NOTIFICATION_ID_PROGRESS,
                                    buildProgressNotification(state)
                                )
                            }
                        }

                        state.status == FileTransferStatus.COMPLETED ||
                            state.status == FileTransferStatus.CANCELLED ||
                            state.status == FileTransferStatus.FAILED -> {
                            ServiceCompat.stopForeground(
                                this@FileTransferService,
                                ServiceCompat.STOP_FOREGROUND_REMOVE
                            )
                            postResultNotification(state)
                            stopSelf()
                        }

                        state.status == FileTransferStatus.IDLE -> {
                            ServiceCompat.stopForeground(
                                this@FileTransferService,
                                ServiceCompat.STOP_FOREGROUND_REMOVE
                            )
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        collectJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = notificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.transfer_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.transfer_notification_channel_desc)
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(channel)
            }
        }
    }

    private fun buildProgressNotification(state: FileTransferState): Notification {
        val actionLabel = if (state.type == TransferOperationType.MOVE) {
            getString(R.string.transfer_title_move)
        } else {
            getString(R.string.transfer_title_copy)
        }
        val title = if (state.currentFileName.isNotBlank()) {
            "$actionLabel: ${state.currentFileName}"
        } else {
            actionLabel
        }

        val detail = when (state.status) {
            FileTransferStatus.PREPARING -> getString(R.string.transfer_status_preparing)
            FileTransferStatus.CANCELLING -> getString(R.string.transfer_status_cancelling)
            else -> {
                val bytesText = "${FormatUtils.formatFileSize(state.bytesTransferred)} / ${FormatUtils.formatFileSize(state.totalBytes)}"
                val speedText = "${FormatUtils.formatFileSize(state.speedBytesPerSec)}/s"
                val etaText = FileTransferManager.formatDurationShort(state.etaSeconds)
                "$bytesText • $speedText • $etaText"
            }
        }

        val subText = if (state.totalFiles > 0) {
            "${state.completedFiles}/${state.totalFiles} • ${state.progressPercent}%"
        } else {
            null
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_TRANSFER_PROGRESS, true)
        }
        val contentPi = PendingIntent.getActivity(
            this,
            1001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, FileTransferService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPi = PendingIntent.getService(
            this,
            1002,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val indeterminate = state.status == FileTransferStatus.PREPARING ||
            state.status == FileTransferStatus.CANCELLING ||
            (state.totalBytes <= 0L && state.totalFiles <= 0)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_content_copy)
            .setContentTitle(title)
            .setContentText(detail)
            .apply {
                if (subText != null) setSubText(subText)
            }
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, state.progressPercent, indeterminate)
            .setContentIntent(contentPi)
            .addAction(0, getString(R.string.btn_cancel), cancelPi)
            .build()
    }

    private fun postResultNotification(state: FileTransferState) {
        val isSuccess = state.status == FileTransferStatus.COMPLETED
        val title = when (state.status) {
            FileTransferStatus.COMPLETED -> if (state.type == TransferOperationType.MOVE) {
                "Move Complete"
            } else {
                "Copy Complete"
            }
            FileTransferStatus.CANCELLED -> "Transfer Cancelled"
            FileTransferStatus.FAILED -> "Transfer Failed"
            else -> return
        }
        val text = state.resultMessage ?: state.errorMessage ?: title
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            1003,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (isSuccess) R.drawable.ic_content_copy else R.drawable.ic_close)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .build()
        runCatching {
            notificationManager.notify(NOTIFICATION_ID_RESULT, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "textpad_file_transfer"
        private const val NOTIFICATION_ID_PROGRESS = 4401
        private const val NOTIFICATION_ID_RESULT = 4402
        const val ACTION_START = "com.example.transfer.ACTION_START"
        const val ACTION_CANCEL = "com.example.transfer.ACTION_CANCEL"

        fun start(context: Context) {
            val intent = Intent(context, FileTransferService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
