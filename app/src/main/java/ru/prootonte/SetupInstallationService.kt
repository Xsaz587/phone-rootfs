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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import java.io.IOException

class SetupInstallationService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repository by lazy { SetupWizardRepository(applicationContext) }
    @Volatile private var installJob: Job? = null
    @Volatile private var activeProcess: Process? = null
    @Volatile private var stopRequested = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Установка Linux",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRequested = true
            activeProcess?.destroy()
            installJob?.cancel()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        if (installJob?.isActive != true) {
            if (wakeLock?.isHeld != true) acquireWakeLock()
            installJob = serviceScope.launch { installEnvironment() }
        }
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeProcess?.destroy()
        installJob?.cancel()
        releaseWakeLock()
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private suspend fun installEnvironment() {
        try {
            stopRequested = false
            val configuration = repository.state.first()
            if (configuration.installationComplete) return
            repository.update {
                it.copy(
                    installationStarted = true,
                    installationComplete = false,
                    currentTask = it.currentTask.ifBlank { "Подготовка установки" },
                )
            }
            check(configuration.username.matches(Regex("[a-z_][a-z0-9_-]{0,31}"))) {
                "Недопустимое имя пользователя"
            }
            check(configuration.username != "root") {
                "Имя root зарезервировано; выберите отдельного пользователя с sudo"
            }
            check(
                configuration.password.length >= 8 &&
                    configuration.password.none { it == ':' || it == '\n' || it == '\r' || it == '\u0000' },
            ) {
                "Пароль Linux должен содержать не менее 8 символов и не содержать : или перевод строки"
            }
            VncClient.validatePassword(configuration.vncPassword)

            updateProgress(2, "Проверка ARM64 и rootfs")
            RootfsInstaller.install(filesDir, { progress ->
                val mapped = progress.percent?.let { (it * 55 / 100).coerceIn(0, 55) }
                runBlocking { updateProgress(mapped ?: 5, progress.message, progress.message) }
            }, configuration.distribution)

            updateProgress(58, "Настройка DNS, источников APT и locale")
            RootfsBootstrapper.configure(this, filesDir, configuration.distribution)
            runRootCommand(
                listOf(
                    "/usr/bin/env", "-i",
                    "HOME=/root",
                    "USER=root",
                    "LOGNAME=root",
                    "SHELL=/bin/bash",
                    "TERM=xterm-256color",
                    "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                    "LANG=C.UTF-8",
                    "TZ=Etc/UTC",
                    "DEBIAN_FRONTEND=noninteractive",
                    "/bin/bash", "-lc",
                    "dpkg --configure -a && apt-get -f install -y && " +
                        "apt-get update && apt-get install -y sudo locales && " +
                        "locale-gen en_US.UTF-8 && update-locale LANG=en_US.UTF-8",
                ),
                "Обновление пакетов и настройка пользователя",
                58,
                68,
            )
            val userSetup =
                "if ! id ${shellQuote(configuration.username)} >/dev/null 2>&1; then " +
                    "useradd --create-home --shell /bin/bash ${shellQuote(configuration.username)}; fi; " +
                    "usermod -aG sudo ${shellQuote(configuration.username)}; " +
                    "printf '%s\\n' ${shellQuote("${configuration.username}:${configuration.password}")} | chpasswd"
            runRootCommand(
                listOf(
                    "/usr/bin/env", "-i",
                    "HOME=/root",
                    "USER=root",
                    "LOGNAME=root",
                    "SHELL=/bin/bash",
                    "TERM=xterm-256color",
                    "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                    "LANG=C.UTF-8",
                    "TZ=Etc/UTC",
                    "/bin/bash", "-lc", userSetup,
                ),
                "Создание пользователя",
                68,
                72,
            )
            RootfsBootstrapper.markConfigured(filesDir, configuration.distribution)

            val desktopName = if (configuration.desktopEnvironment == DesktopEnvironment.XFCE) {
                "XFCE"
            } else {
                "KDE Plasma"
            }
            updateProgress(74, "Установка $desktopName и компонентов")
            DesktopInstaller.install(
                context = this,
                filesDir = filesDir,
                nativeLibraryDir = applicationInfo.nativeLibraryDir,
                configuration = configuration,
                onProcess = { activeProcess = it },
            ) { progress ->
                val mapped = (74 + progress.percent * 25 / 100).coerceIn(74, 99)
                updateProgress(mapped, progress.message, progress.message)
            }
            repository.update {
                it.copy(
                    installationStarted = false,
                    installationComplete = true,
                    installProgress = 100,
                    currentTask = "Установка завершена",
                    installLog = appendLog(it.installLog, "Установка завершена"),
                    step = 8,
                )
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                repository.update {
                    it.copy(
                        installationStarted = false,
                        currentTask = "Установка приостановлена; нажмите «Продолжить»",
                        installLog = appendLog(it.installLog, "Установка приостановлена"),
                    )
                }
            }
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Installation failed", error)
            withContext(NonCancellable) {
                repository.update {
                    it.copy(
                        installationStarted = false,
                        installationComplete = false,
                        currentTask = if (stopRequested) {
                            "Установка приостановлена; нажмите «Продолжить»"
                        } else {
                            "Ошибка: ${error.message ?: error.javaClass.simpleName}"
                        },
                        installLog = appendLog(
                            it.installLog,
                            if (stopRequested) {
                                "Установка приостановлена"
                            } else {
                                "Ошибка: ${error.message ?: error.javaClass.simpleName}\n" +
                                    error.stackTraceToString()
                            },
                        ),
                    )
                }
            }
        } finally {
            activeProcess = null
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun runRootCommand(
        command: List<String>,
        title: String,
        startPercent: Int,
        endPercent: Int,
    ) {
        val process = ProotRunner.start(filesDir, applicationInfo.nativeLibraryDir, command)
        activeProcess = process
        val recentOutput = ArrayDeque<String>()
        try {
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (recentOutput.size == MAX_ERROR_LINES) recentOutput.removeFirst()
                    recentOutput.addLast(line)
                    val progress = if (line.contains("Get:") || line.contains("Hit:")) {
                        (startPercent + recentOutput.size.coerceAtMost(10)).coerceAtMost(endPercent)
                    } else {
                        startPercent
                    }
                    updateProgress(progress, title, line)
                }
            }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw IOException("$title завершилось с кодом $exitCode:\n${recentOutput.joinToString("\n")}")
            }
        } finally {
            activeProcess = null
            if (process.isAlive) process.destroy()
        }
    }

    private suspend fun updateProgress(percent: Int, task: String, logLine: String? = null) {
        repository.update { state ->
            state.copy(
                installProgress = maxOf(state.installProgress, percent.coerceIn(0, 100)),
                currentTask = task,
                installLog = logLine?.let { appendLog(state.installLog, it) } ?: state.installLog,
            )
        }
    }

    private fun startForegroundCompat() {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, SetupInstallationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Установка Linux")
            .setContentText("Окружение устанавливается")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Остановить", stopIntent)
            .addAction(android.R.drawable.ic_menu_view, "Открыть", openIntent)
            .build()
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

    private fun acquireWakeLock() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:Install")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private fun appendLog(current: String, line: String): String =
        (current + line + "\n").takeLast(MAX_LOG_CHARS)

    companion object {
        const val ACTION_INSTALL = "ru.prootonte.action.INSTALL_ENVIRONMENT"
        const val ACTION_STOP = "ru.prootonte.action.STOP_INSTALLATION"
        private const val TAG = "SetupInstallationService"
        private const val CHANNEL_ID = "linux_installation"
        private const val NOTIFICATION_ID = 1010
        private const val MAX_ERROR_LINES = 30
        private const val MAX_LOG_CHARS = 65_536
    }
}
