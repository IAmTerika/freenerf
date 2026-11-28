package dev.freenerf.app.net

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
import androidx.core.content.ContextCompat
import dev.freenerf.app.FreeNerfApp
import dev.freenerf.app.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class FreeLlmKeepAliveService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pingJob: Job? = null
    private var activeEndpoint: String? = null
    private var activeIntervalMinutes: Int? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            pingJob?.cancel()
            activeEndpoint = null
            activeIntervalMinutes = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val settings = (application as FreeNerfApp).container.settings.value
        if (!settings.keepFreeLlmServerWarm) {
            pingJob?.cancel()
            activeEndpoint = null
            activeIntervalMinutes = null
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val baseUrl = intent?.getStringExtra(EXTRA_BASE_URL)
            ?: settings.effectiveBaseUrl("freellmapi")
        val intervalMinutes = intent
            ?.getIntExtra(EXTRA_INTERVAL_MINUTES, settings.keepAliveIntervalMinutes)
            ?.coerceIn(1, 60)
            ?: settings.keepAliveIntervalMinutes.coerceIn(1, 60)
        val probeUrl = try {
            KeepAliveEndpoint.modelsUrl(baseUrl)
        } catch (error: IllegalArgumentException) {
            pingJob?.cancel()
            activeEndpoint = null
            activeIntervalMinutes = null
            startAsForeground(notification("Invalid FreeLLMAPI URL"))
            updateNotification("Check the FreeLLMAPI base URL in Settings")
            stopSelf(startId)
            return START_NOT_STICKY
        } catch (error: java.net.URISyntaxException) {
            pingJob?.cancel()
            activeEndpoint = null
            activeIntervalMinutes = null
            startAsForeground(notification("Invalid FreeLLMAPI URL"))
            updateNotification(error.message ?: "Check the FreeLLMAPI base URL in Settings")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (
            pingJob?.isActive == true &&
            activeEndpoint == probeUrl.toString() &&
            activeIntervalMinutes == intervalMinutes
        ) {
            return START_STICKY
        }

        startAsForeground(notification("Connecting to FreeLLMAPI…"))
        activeEndpoint = probeUrl.toString()
        activeIntervalMinutes = intervalMinutes
        pingJob?.cancel()
        pingJob = serviceScope.launch {
            while (isActive) {
                val status = try {
                    checkServer(probeUrl, intervalMinutes)
                } catch (error: IOException) {
                    "Could not reach server; retrying in $intervalMinutes minutes"
                } catch (error: CancellationException) {
                    throw error
                }
                updateNotification(status)
                delay(intervalMinutes * 60 * 1000L)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pingJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        super.onTimeout(startId, fgsType)
    }

    private fun startAsForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notification(message: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("FreeNerf · Keep server warm")
            .setContentText(message)
            .setContentIntent(openApp)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(message: String) {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, notification(message))
        } catch (_: SecurityException) {
            // Foreground-service notification remains visible in system controls.
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "FreeLLMAPI keep-alive",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Status for the optional FreeLLMAPI server keep-alive"
            setShowBadge(false)
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun checkServer(url: URL, intervalMinutes: Int): String {
        val connection = url.openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = REQUEST_TIMEOUT_MS
            connection.readTimeout = REQUEST_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            val statusCode = connection.responseCode
            when (statusCode) {
                in 200..499 ->
                    "Server reached · HTTP $statusCode · next check in $intervalMinutes min"
                else -> "Server returned HTTP $statusCode · retrying in $intervalMinutes min"
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val ACTION_STOP = "dev.freenerf.app.action.STOP_SERVER_KEEP_ALIVE"
        private const val EXTRA_BASE_URL = "base_url"
        private const val EXTRA_INTERVAL_MINUTES = "interval_minutes"
        private const val CHANNEL_ID = "freellmapi_keep_alive"
        private const val NOTIFICATION_ID = 4102
        private const val REQUEST_TIMEOUT_MS = 15_000

        fun setEnabled(
            context: Context,
            enabled: Boolean,
            baseUrl: String,
            intervalMinutes: Int = 10,
        ) {
            val intent = Intent(context, FreeLlmKeepAliveService::class.java)
            if (enabled) {
                intent.putExtra(EXTRA_BASE_URL, baseUrl)
                intent.putExtra(EXTRA_INTERVAL_MINUTES, intervalMinutes.coerceIn(1, 60))
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.stopService(intent)
            }
        }
    }
}
