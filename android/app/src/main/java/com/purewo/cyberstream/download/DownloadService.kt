package com.purewo.cyberstream.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import com.purewo.cyberstream.CyberApplication
import com.purewo.cyberstream.MainActivity
import com.purewo.cyberstream.R
import com.purewo.cyberstream.ui.formatBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 下载期间保持进程和网络可用。传输本身由 [DownloadCenter] 执行，这里只负责保活与通知。 */
@androidx.annotation.OptIn(UnstableApi::class)
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val center get() = (application as CyberApplication).container.downloads
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastStartId = 0
    private var pending = emptySet<String>()

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, "下载进度", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
        }
        scope.launch {
            center.items.collect { items ->
                refresh(items)
                // 系统会丢弃过于频繁的通知更新。
                delay(1_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, progress(center.items.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (error: IllegalStateException) {
            // Android 12+ 在后台不允许启动前台服务，回到应用后会再次尝试。
            Log.w(TAG, "Foreground start rejected: ${error.javaClass.simpleName}")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PAUSE_ALL) center.pauseAll()
        refresh(center.items.value)
        return START_NOT_STICKY
    }

    /** Android 15 起 dataSync 服务每天最多运行 6 小时，超时未停止会被系统判定为崩溃。 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        center.close()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun refresh(items: List<DownloadItem>) {
        items.filter { it.completed && it.id in pending }.forEach(::announce)
        pending = items.filter { it.active }.mapTo(HashSet()) { it.id }
        hold(items.any { it.status == DownloadStatus.Running })
        if (pending.isNotEmpty() && center.open.value) {
            notifications.notify(NOTIFICATION, progress(items))
        } else if (lastStartId > 0) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(lastStartId)
        }
    }

    /** 锁屏后防止 CPU 休眠和 Wi-Fi 降速。没有任务传输时立即释放。 */
    @Suppress("DEPRECATION")
    private fun hold(active: Boolean) {
        val wake = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CyberStream:download").apply { setReferenceCounted(false) }.also { wakeLock = it }
        val wifi = wifiLock ?: (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CyberStream:download").apply { setReferenceCounted(false) }.also { wifiLock = it }
        if (active) {
            if (!wake.isHeld) wake.acquire()
            if (!wifi.isHeld) wifi.acquire()
        } else {
            if (wake.isHeld) wake.release()
            if (wifi.isHeld) wifi.release()
        }
    }

    private fun progress(items: List<DownloadItem>): Notification {
        val active = items.filter { it.active }
        val running = active.filter { it.status == DownloadStatus.Running }
        val percent = overallPercent(running)
        val total = if (percent != null) formatBytes(running.sumOf { it.total }) else "未知大小"
        val downloaded = running.sumOf { it.downloaded }
        val title = when {
            running.size == 1 -> "正在下载 ${running.single().displayTitle}"
            running.isNotEmpty() -> "正在下载 ${running.size} 个视频"
            else -> "下载等待中"
        }
        val text = if (running.isEmpty()) active.firstOrNull()?.note ?: "准备下载"
        else "${formatBytes(running.sumOf { it.bytesPerSecond })}/s · ${formatBytes(downloaded)} / $total"
        return builder().setContentTitle(title).setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(100, percent ?: 0, percent == null)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0, "全部暂停",
                PendingIntent.getService(
                    this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_PAUSE_ALL), PendingIntent.FLAG_IMMUTABLE,
                ),
            ).build()
    }

    private fun announce(item: DownloadItem) = notifications.notify(
        item.id, COMPLETED, builder().setContentTitle("下载完成").setContentText(item.displayTitle).setAutoCancel(true).build(),
    )

    private fun builder() = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
            ),
        )

    override fun onDestroy() {
        hold(false)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CyberStreamDownload"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION = 41
        private const val COMPLETED = 42
        private const val ACTION_PAUSE_ALL = "com.purewo.cyberstream.download.PAUSE_ALL"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Service start rejected: ${error.javaClass.simpleName}")
            }
        }
    }
}
