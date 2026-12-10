package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.SettingsRepository
import com.example.log.TrafficLogger
import com.example.net.PacketParser
import com.example.net.TcpForwarder
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local non-root VpnService that establishes a TUN interface (10.0.0.2/32),
 * reads IPv4 packets in a background thread, forwards all traffic via TcpForwarder,
 * and logs decoded game protocol frames to a session-unique traffic-*.log file.
 *
 * Battery note: no PowerManager.WakeLock is acquired; keeping the service in the
 * foreground with an active TUN read loop allows capture to continue across screen-off
 * without draining battery via an explicit CPU wake lock.
 */
class VpnCaptureService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunOutput: FileOutputStream? = null
    private val tunWriteLock = Any()
    private var forwarder: TcpForwarder? = null
    private var logger: TrafficLogger? = null
    private var tunReaderThread: Thread? = null

    private val isRunning = AtomicBoolean(false)
    private var lastNotificationUpdateMs = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            return START_NOT_STICKY
        }

        if (isRunning.get()) {
            return START_STICKY
        }

        startCapture()
        return START_STICKY
    }

    override fun onRevoke() {
        stopCapture()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    private fun startCapture() {
        createNotificationChannel()

        val settings = SettingsRepository(this).loadSettings()
        val trafficLogger = TrafficLogger(filesDir) { item, entryBytes ->
            CaptureStateHolder.onPacketLogged(item, entryBytes)
            maybeUpdateNotification()
        }
        logger = trafficLogger

        val initialNotification = buildNotification(
            fileName = trafficLogger.logFile.name,
            packetCount = 0L
        )
        startForegroundCompat(initialNotification)

        val builder = Builder()
            .setSession("Traffic Recorder")
            .addAddress("10.0.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("8.8.8.8")
            .setMtu(1500)

        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        val tunFd = try {
            builder.establish()
        } catch (_: Exception) {
            null
        }

        if (tunFd == null) {
            trafficLogger.close()
            logger = null
            CaptureStateHolder.onRecordingStopped(getString(R.string.msg_vpn_start_failed))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        vpnInterface = tunFd
        val output = FileOutputStream(tunFd.fileDescriptor)
        tunOutput = output

        val tcpForwarder = TcpForwarder(
            vpnService = this,
            settings = settings,
            logger = trafficLogger,
            writeToTun = { rawPacket -> writePacketToTun(rawPacket) }
        )
        forwarder = tcpForwarder
        tcpForwarder.start()

        isRunning.set(true)
        CaptureStateHolder.onRecordingStarted(trafficLogger.logFile.name)

        tunReaderThread = Thread({
            runTunReadLoop(tunFd, tcpForwarder)
        }, "VpnTunReader").apply {
            start()
        }
    }

    private fun runTunReadLoop(tunFd: ParcelFileDescriptor, tcpForwarder: TcpForwarder) {
        val input = FileInputStream(tunFd.fileDescriptor)
        val buffer = ByteArray(32767)
        try {
            while (isRunning.get()) {
                val length = input.read(buffer)
                if (length < 0) break
                if (length == 0) continue

                val parsed = PacketParser.parse(buffer, length)
                if (parsed != null) {
                    tcpForwarder.enqueuePacket(parsed)
                }
            }
        } catch (_: IOException) {
            // Normal when ParcelFileDescriptor is closed on stopCapture()
        } finally {
            if (isRunning.get()) {
                stopCapture()
            }
        }
    }

    private fun writePacketToTun(rawPacket: ByteArray) {
        val output = tunOutput ?: return
        synchronized(tunWriteLock) {
            try {
                output.write(rawPacket)
            } catch (_: IOException) {
            }
        }
    }

    private fun stopCapture() {
        if (!isRunning.compareAndSet(true, false)) {
            cleanupResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        cleanupResources()
        CaptureStateHolder.onRecordingStopped()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupResources() {
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
        tunOutput = null

        try {
            tunReaderThread?.interrupt()
        } catch (_: Exception) {
        }
        tunReaderThread = null

        try {
            forwarder?.stop()
        } catch (_: Exception) {
        }
        forwarder = null

        try {
            logger?.close()
        } catch (_: Exception) {
        }
        logger = null
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun maybeUpdateNotification() {
        val now = System.currentTimeMillis()
        if (now - lastNotificationUpdateMs < 1000L) return
        lastNotificationUpdateMs = now

        val state = CaptureStateHolder.uiState.value
        val fileName = state.activeFileName ?: return
        val notification = buildNotification(fileName, state.packetCount)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(fileName: String, packetCount: Long): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VpnCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_capture)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text_format, fileName, packetCount))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notif_action_stop),
                stopIntent
            )
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.example.vpn.ACTION_START"
        const val ACTION_STOP = "com.example.vpn.ACTION_STOP"
        private const val CHANNEL_ID = "vpn_traffic_capture"
        private const val NOTIFICATION_ID = 1001
    }
}
