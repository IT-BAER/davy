package com.davy.ui.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.davy.R
import timber.log.Timber

/**
 * Helper for showing notifications for background errors.
 * Integrates with AppError to display user-friendly error notifications.
 */
object NotificationHelper {
    
    private const val CHANNEL_ID_SYNC_ERRORS = "sync_errors"
    private const val CHANNEL_NAME_SYNC_ERRORS = "Sync Errors"
    
    // Track recent notifications to prevent duplicates
    private val recentNotifications = mutableMapOf<String, Long>()
    private const val NOTIFICATION_COOLDOWN_MS = 30000L // 30 seconds
    private val certificateNotified = mutableMapOf<String, Long>()
    private const val CERTIFICATE_COOLDOWN_MS = 6 * 60 * 60 * 1000L
    
    /**
     * Ensure notification channel is created (required for Android 8.0+)
     */
    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID_SYNC_ERRORS,
                CHANNEL_NAME_SYNC_ERRORS,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications for sync errors and authentication issues"
            }
            
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }
    
    /**
     * Show notification for an AppError during background sync.
     * 
     * @param context Application context
     * @param error The AppError to display
     * @param accountName Optional account name to include in notification
     * @param accountId Optional account ID to open settings when notification is tapped
     */
    fun showErrorNotification(
        context: Context,
        error: AppError,
        accountName: String? = null,
        accountId: Long? = null
    ) {
        // Ensure channel exists
        createNotificationChannels(context)
        
        // Log the error
        error.log("NotificationHelper")
        
        // Check for duplicate notifications (deduplication)
        // Use accountId if available, otherwise fallback to accountName
        val notificationKey = if (accountId != null) {
            "${error.javaClass.simpleName}:account_$accountId"
        } else {
            "${error.javaClass.simpleName}:$accountName"
        }
        val now = System.currentTimeMillis()
        recentNotifications[notificationKey]?.let { lastTime ->
            if (now - lastTime < NOTIFICATION_COOLDOWN_MS) {
                Timber.d("Skipping duplicate notification: $notificationKey")
                return
            }
        }
        recentNotifications[notificationKey] = now
        
        // Clean up old entries (older than 5 minutes)
        recentNotifications.entries.removeIf { now - it.value > 300000 }
        
        // Build notification title and text
        val title = when (error) {
            is AppError.AuthenticationFailed -> "Authentication Failed"
            is AppError.NetworkError -> "Network Error"
            is AppError.ServerUnreachable -> "Server Unreachable"
            is AppError.SyncFailed -> "Sync Failed"
            else -> "Error"
        }
        
        val text = buildString {
            if (accountName != null) {
                append("Account: $accountName\n")
            }
            append(error.message)
        }
        
        // Check notification permission (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                Timber.w("Notification permission not granted, cannot show error notification")
                return
            }
        }
        
        // Create pending intent to open account settings when tapped
        val intent = if (accountId != null) {
            Intent(context, Class.forName("com.davy.ui.MainActivity")).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", "account/$accountId/settings")
            }
        } else {
            Intent(context, Class.forName("com.davy.ui.MainActivity")).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        
        val pendingIntent = PendingIntent.getActivity(
            context,
            accountId?.toInt() ?: 0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        // Build and show notification
        val notificationId = accountId?.toInt() ?: error.javaClass.simpleName.hashCode()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_SYNC_ERRORS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        
        try {
            NotificationManagerCompat.from(context).notify(
                notificationId,
                notification
            )
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to show notification due to missing permission")
        }
    }
    
    /**
     * A server certificate DAVy does not trust blocks the account (trust on first use).
     * Tapping opens the account settings, where the user reviews and accepts or rejects it.
     */
    fun showCertificateNotification(
        context: Context,
        accountId: Long,
        accountName: String,
        host: String,
        newFingerprint: String,
        previousFingerprint: String?
    ) {
        createNotificationChannels(context)
        val key = "$accountId:$newFingerprint"
        val now = System.currentTimeMillis()
        synchronized(certificateNotified) {
            certificateNotified[key]?.let { if (now - it < CERTIFICATE_COOLDOWN_MS) return }
            certificateNotified[key] = now
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Timber.w("Notification permission not granted, cannot show certificate notification")
            return
        }

        val title = context.getString(
            if (previousFingerprint != null) R.string.certificate_changed_title else R.string.certificate_untrusted_title
        )
        val text = buildString {
            append(context.getString(R.string.certificate_notification_text, accountName, host))
            if (previousFingerprint != null) {
                append("\n").append(context.getString(R.string.certificate_old_fingerprint, previousFingerprint))
            }
            append("\n").append(context.getString(R.string.certificate_new_fingerprint, newFingerprint))
        }
        val intent = Intent(context, Class.forName("com.davy.ui.MainActivity")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("navigate_to", "account/$accountId/settings")
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            ("certificate$accountId").hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_SYNC_ERRORS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(("certificate$accountId").hashCode(), notification)
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to show certificate notification")
        }
    }

    /**
     * A file event the user must know about: a save that went to a conflict copy (D11), or an
     * upload that failed for good and is kept on the device. [tag] keeps one notification per file.
     */
    fun showFileNotification(context: Context, tag: String, title: String, text: String) {
        createNotificationChannels(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Timber.w("Notification permission not granted, cannot show file notification")
            return
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_SYNC_ERRORS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(tag, tag.hashCode(), notification)
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to show file notification")
        }
    }

    /**
     * Show notification for HTTP status code errors (like 401, 404, 500).
     */
    fun showHttpErrorNotification(
        context: Context,
        statusCode: Int,
        accountName: String? = null,
        accountId: Long? = null,
        isCloudflareBlock: Boolean = false
    ) {
        val error = when {
            isCloudflareBlock -> AppError.CloudflareBlocked()
            statusCode == 401 || statusCode == 403 -> AppError.AuthenticationFailed(
                "Authentication failed for ${accountName ?: "account"}. Please check your credentials."
            )
            statusCode == 404 -> AppError.ServerUnreachable(
                "Server not found (HTTP 404). Please check the server URL."
            )
            statusCode == 500 || statusCode == 502 || statusCode == 503 -> AppError.ServerUnreachable(
                "Server error (HTTP $statusCode). The server may be temporarily unavailable."
            )
            else -> AppError.SyncFailed(
                "Sync operation failed with HTTP $statusCode"
            )
        }
        
        showErrorNotification(context, error, accountName, accountId)
    }
}
