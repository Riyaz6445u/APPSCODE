package com.example.installer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed class InstallSessionEvent {
    data class PendingUserAction(val sessionId: Int, val confirmIntent: Intent) : InstallSessionEvent()
    data class Completed(
        val sessionId: Int,
        val packageName: String?,
        val success: Boolean,
        val message: String
    ) : InstallSessionEvent()
}

object InstallStatusBus {
    private val _events = MutableSharedFlow<InstallSessionEvent>(
        replay = 8,
        extraBufferCapacity = 16
    )
    val events: SharedFlow<InstallSessionEvent> = _events.asSharedFlow()

    fun emit(event: InstallSessionEvent) {
        _events.tryEmit(event)
    }
}

class InstallStatusReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_INSTALL_STATUS = "com.example.installer.ACTION_INSTALL_STATUS"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val pkgName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    InstallStatusBus.emit(InstallSessionEvent.PendingUserAction(sessionId, confirmIntent))
                } else {
                    InstallStatusBus.emit(
                        InstallSessionEvent.Completed(
                            sessionId,
                            pkgName,
                            false,
                            "System confirmation prompt unavailable."
                        )
                    )
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                val label = pkgName ?: "Application"
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(
                        sessionId,
                        pkgName,
                        true,
                        "Installed $label successfully."
                    )
                )
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(
                        sessionId,
                        pkgName,
                        false,
                        "Installation was cancelled."
                    )
                )
            }

            PackageInstaller.STATUS_FAILURE_BLOCKED -> {
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(
                        sessionId,
                        pkgName,
                        false,
                        "Installation blocked by device policy or security settings."
                    )
                )
            }

            PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(
                        sessionId,
                        pkgName,
                        false,
                        "Package conflicts with an already installed app (signature or version mismatch)."
                    )
                )
            }

            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(
                        sessionId,
                        pkgName,
                        false,
                        "Package is incompatible with this device or Android version."
                    )
                )
            }

            PackageInstaller.STATUS_FAILURE_INVALID -> {
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(
                        sessionId,
                        pkgName,
                        false,
                        "Invalid or corrupted APK package."
                    )
                )
            }

            PackageInstaller.STATUS_FAILURE_STORAGE -> {
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(
                        sessionId,
                        pkgName,
                        false,
                        "Insufficient storage space to install package."
                    )
                )
            }

            else -> {
                val msg = rawMessage?.takeIf { it.isNotBlank() } ?: "Installation failed (code $status)."
                InstallStatusBus.emit(
                    InstallSessionEvent.Completed(sessionId, pkgName, false, msg)
                )
            }
        }
    }
}
