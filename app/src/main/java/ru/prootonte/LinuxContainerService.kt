package ru.prootonte

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class LinuxContainerService : Service() {
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e(TAG, "Uncaught background coroutine failure", error)
        ContainerServiceState.error.value =
            "Ошибка фоновой задачи: ${error.message ?: error.javaClass.simpleName}"
    }
    private val serviceScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)
    private val audioReceiver = PcmAudioReceiver()
    private val repository by lazy { SetupWizardRepository(applicationContext) }
    @Volatile
    private var containerProcess: Process? = null
    @Volatile
    private var starting = false
    @Volatile
    private var stopRequested = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var watchdogJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioReceiver.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopContainer()
            return START_NOT_STICKY
        }

        try {
            ContainerServiceState.error.value = null
            startForegroundCompat()
            if (containerProcess == null && !starting) {
                starting = true
                stopRequested = false
                ContainerServiceState.starting.value = true
                serviceScope.launch {
                    var process: Process? = null
                    try {
                        val settings = repository.state.first()
                        val limits = ContainerResourceLimits(
                            settings.maxProcesses,
                            settings.ramLimitMb,
                            settings.cpuNice,
                        )
                        process = ProotRunner.start(
                            filesDir = filesDir,
                            nativeLibraryDir = applicationInfo.nativeLibraryDir,
                            guestCommand = ProotRunner.keepAliveCommand(),
                            resourceLimits = limits,
                        )
                        currentCoroutineContext().ensureActive()
                        containerProcess = process
                        acquireWakeLock()
                        ContainerServiceState.running.value = true
                        starting = false
                        ContainerServiceState.starting.value = false
                        watchdogJob?.cancel()
                        watchdogJob = serviceScope.launch { monitorResources() }
                        val exitCode = process.waitFor()
                        Log.i(TAG, "Container process exited with code $exitCode")
                        if (exitCode != 0 && !stopRequested) {
                            val output = process.inputStream.bufferedReader().use { it.readText() }
                                .takeLast(MAX_PROCESS_ERROR_LENGTH)
                            ContainerServiceState.error.value =
                                "Linux container process exited with code $exitCode" +
                                    output.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty()
                        }
                        if (containerProcess === process) stopSelf()
                    } catch (error: CancellationException) {
                        process?.let {
                            if (it.isAlive) it.destroy()
                            if (it.isAlive) it.destroyForcibly()
                        }
                        throw error
                    } catch (error: Exception) {
                        Log.e(TAG, "Failed to start PRoot", error)
                        process?.let {
                            if (it.isAlive) it.destroy()
                            if (it.isAlive) it.destroyForcibly()
                        }
                        containerProcess = null
                        starting = false
                        ContainerServiceState.starting.value = false
                        watchdogJob?.cancel()
                        watchdogJob = null
                        ContainerServiceState.running.value = false
                        ContainerServiceState.resources.value = ContainerResourceSnapshot()
                        ContainerServiceState.warning.value = null
                        ContainerServiceState.error.value =
                            "Не удалось запустить контейнер: ${error.message ?: error.javaClass.simpleName}"
                        releaseWakeLock()
                        stopSelf()
                    }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Failed to start PRoot", error)
            ContainerServiceState.error.value =
                "Не удалось запустить контейнер: ${error.message ?: error.javaClass.simpleName}"
            stopSelf()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        DesktopController.forceStop()
        containerProcess?.let { process ->
            if (process.isAlive) process.destroy()
            if (process.isAlive) process.destroyForcibly()
        }
        containerProcess = null
        starting = false
        ContainerServiceState.starting.value = false
        watchdogJob?.cancel()
        watchdogJob = null
        ContainerServiceState.running.value = false
        ContainerServiceState.resources.value = ContainerResourceSnapshot()
        ContainerServiceState.warning.value = null
        releaseWakeLock()
        audioReceiver.close()
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        contentText: String = getString(R.string.container_notification_text),
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            OPEN_REQUEST_CODE,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            Intent(this, LinuxContainerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.container_notification_title))
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.stop), stopIntent)
            .addAction(android.R.drawable.ic_menu_view, getString(R.string.open), openIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.container_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        val manager = getSystemService(PowerManager::class.java)
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:Container")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun stopContainer() {
        stopRequested = true
        containerProcess?.destroy()
        watchdogJob?.cancel()
        watchdogJob = null
        starting = false
        ContainerServiceState.starting.value = false
        ContainerServiceState.running.value = false
        ContainerServiceState.resources.value = ContainerResourceSnapshot()
        ContainerServiceState.warning.value = null
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun monitorResources() {
        val monitor = ContainerResourceMonitor()
        var overLimitSamples = 0
        while (currentCoroutineContext().isActive && containerProcess?.isAlive == true) {
            delay(RESOURCE_SAMPLE_INTERVAL_MS)
            val snapshot = monitor.sample()
            ContainerServiceState.resources.value = snapshot
            val settings = repository.state.first()
            val memoryLimit = settings.ramLimitMb * 1024L * 1024L
            val exceeded = snapshot.processCount > settings.maxProcesses ||
                snapshot.memoryBytes > memoryLimit
            if (!exceeded) {
                overLimitSamples = 0
                if (ContainerServiceState.warning.value != null) {
                    ContainerServiceState.warning.value = null
                    updateResourceNotification(null)
                }
                continue
            }
            overLimitSamples++
            if (overLimitSamples == 1) {
                ContainerServiceState.warning.value =
                    "Превышен лимит процессов или памяти; завершение самого тяжёлого процесса через 5 секунд."
                updateResourceNotification(ContainerServiceState.warning.value)
            } else {
                val pid = snapshot.heaviestPid
                if (pid != null) {
                    android.os.Process.killProcess(pid)
                    ContainerServiceState.warning.value =
                        "Процесс $pid завершён watchdog из-за превышения лимита ресурсов."
                } else {
                    ContainerServiceState.warning.value =
                        "Превышен лимит ресурсов, но процесс для завершения не найден."
                }
                updateResourceNotification(ContainerServiceState.warning.value)
                overLimitSamples = 0
            }
        }
    }

    private fun updateResourceNotification(message: String?) {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(message ?: getString(R.string.container_notification_text)),
        )
    }

    companion object {
        const val ACTION_STOP = "ru.prootonte.action.STOP_CONTAINER"
        private const val TAG = "LinuxContainerService"
        private const val CHANNEL_ID = "linux_container"
        private const val NOTIFICATION_ID = 1001
        private const val OPEN_REQUEST_CODE = 1002
        private const val STOP_REQUEST_CODE = 1003
        private const val RESOURCE_SAMPLE_INTERVAL_MS = 5_000L
        private const val MAX_PROCESS_ERROR_LENGTH = 2_000
    }
}
