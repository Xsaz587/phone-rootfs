package ru.prootonte

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun LinuxHomeScreen(
    filesDir: File,
    nativeLibraryDir: String,
    autoStartDesktop: Boolean = false,
    onReinstall: () -> Unit = {},
    resolution: String = "1600x900",
    scale: Int = 100,
    distribution: String = "ubuntu",
    desktopEnvironment: String = DesktopEnvironment.KDE,
    language: String = "ru",
    onLanguageChange: (String) -> Unit = {},
    componentSummary: String = "KDE Plasma",
    configuredVncPassword: String = "",
    onVncPasswordChange: (String) -> Unit = {},
    controlMode: String = RemoteVncView.CONTROL_TOUCHPAD,
    cursorSpeedPercent: Int = 100,
    invertScroll: Boolean = false,
    onInputSettingsChange: (String, Int, Boolean) -> Unit = { _, _, _ -> },
    resourceLimits: ContainerResourceLimits = ContainerResourceLimits(),
    darkTheme: Boolean = false,
    graphicsMode: String = GraphicsDiagnostics.MODE_SOFTWARE,
    onGraphicsModeChange: (String) -> Unit = {},
    onResourceSettingsChange: (Int, Int, Int) -> Unit = { _, _, _ -> },
    onDarkThemeChange: (Boolean) -> Unit = {},
    onDisplaySettingsChange: (String, Int) -> Unit = { _, _ -> },
    onResetContainer: () -> Unit = {},
    onRestoredDistribution: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val serviceRunning by ContainerServiceState.running.collectAsState()
    val serviceStarting by ContainerServiceState.starting.collectAsState()
    val serviceError by ContainerServiceState.error.collectAsState()
    val initiallyInstalled = remember(filesDir) { RootfsInstaller.isInstalled(filesDir) }
    var status by remember {
        mutableStateOf(
            if (initiallyInstalled) "${distribution.replaceFirstChar { it.uppercase() }} установлена"
            else "Окружение не установлено",
        )
    }
    var progress by remember { mutableIntStateOf(0) }
    var installing by remember { mutableStateOf(false) }
    var installingDesktop by remember { mutableStateOf(false) }
    var desktopInstalled by remember(filesDir, desktopEnvironment) {
        mutableStateOf(DesktopInstaller.isInstalled(filesDir, desktopEnvironment))
    }
    var desktopProgress by remember { mutableIntStateOf(0) }
    var executing by remember { mutableStateOf(false) }
    var installed by remember { mutableStateOf(initiallyInstalled) }
    var bootstrapComplete by remember {
        mutableStateOf(RootfsBootstrapper.isConfigured(filesDir, distribution))
    }
    var command by remember { mutableStateOf("") }
    var terminalOutput by remember { mutableStateOf("") }
    var permissionStep by remember { mutableStateOf<Int?>(null) }
    var terminalSession by remember { mutableStateOf<ProotTerminalSession?>(null) }
    var desktopRunning by remember { mutableStateOf(false) }
    var showDesktop by remember { mutableStateOf(false) }
    var desktopActionBusy by remember { mutableStateOf(false) }
    var showVncPasswordDialog by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var showPhantomHelp by remember { mutableStateOf(false) }
    var showSessionFailure by remember { mutableStateOf(false) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var showPlasmaResetConfirmation by remember { mutableStateOf(false) }
    var occupiedBytes by remember { mutableStateOf<Long?>(null) }
    var occupiedBytesError by remember { mutableStateOf<String?>(null) }
    var graphicsReport by remember { mutableStateOf<GraphicsDiagnostics.Report?>(null) }
    var graphicsDiagnosticsError by remember { mutableStateOf<String?>(null) }
    var checkingGraphics by remember { mutableStateOf(false) }
    var resolutionDraft by remember(resolution) { mutableStateOf(resolution) }
    var scaleDraft by remember(scale) { mutableIntStateOf(scale) }
    var maxProcessesDraft by remember(resourceLimits) { mutableIntStateOf(resourceLimits.maxProcesses) }
    var ramLimitDraft by remember(resourceLimits) { mutableIntStateOf(resourceLimits.ramLimitMb) }
    var cpuNiceDraft by remember(resourceLimits) { mutableIntStateOf(resourceLimits.cpuNice) }
    var graphicsModeDraft by remember(graphicsMode) { mutableStateOf(graphicsMode) }
    var vncPassword by remember(configuredVncPassword) {
        mutableStateOf(configuredVncPassword)
    }
    var vncPasswordDraft by remember { mutableStateOf(vncPassword) }
    val outputScrollState = rememberScrollState()
    val scope = rememberCoroutineScope {
        CoroutineExceptionHandler { _, error ->
            if (error !is CancellationException) {
                Log.e(HOME_LOG_TAG, "Uncaught UI coroutine failure", error)
                status = "Ошибка фоновой операции: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    val backupLauncher = rememberLauncherForActivityResult(
        CreateDocument("application/gzip"),
    ) { uri ->
        if (uri != null) scope.launch {
            status = "Создание резервной копии"
            try {
                ContainerMaintenance.backup(context, filesDir, uri)
                status = "Резервная копия создана"
            } catch (error: Exception) {
                Log.e(HOME_LOG_TAG, "Backup failed", error)
                status = "Ошибка резервного копирования: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }
    val restoreLauncher = rememberLauncherForActivityResult(
        OpenDocument(),
    ) { uri ->
        if (uri != null) scope.launch {
            if (serviceRunning || serviceStarting) {
                status = "Остановите Linux перед восстановлением резервной копии"
                return@launch
            }
            status = "Восстановление контейнера"
            try {
                terminalSession?.close()
                terminalSession = null
                ContainerMaintenance.restore(context, filesDir, uri)
                val restoredDistro = RootfsInstaller.installedDistribution(filesDir) ?: "ubuntu"
                onRestoredDistribution(restoredDistro)
                installed = true
                desktopInstalled = DesktopInstaller.isInstalled(filesDir, desktopEnvironment)
                bootstrapComplete = false
                occupiedBytes = ContainerMaintenance.occupiedBytes(filesDir)
                status = "Контейнер восстановлен: ${restoredDistro.replaceFirstChar { it.uppercase() }}"
            } catch (error: Exception) {
                Log.e(HOME_LOG_TAG, "Restore failed", error)
                status = "Ошибка восстановления: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    fun appendOutput(line: String) {
        terminalOutput = (terminalOutput + line + "\n").takeLast(MAX_OUTPUT_LENGTH)
    }

    suspend fun runCommand(input: String): Int? {
        executing = true
        appendOutput("$ $input")
        status = "Выполняется: $input"
        var activeSession: ProotTerminalSession? = null
        try {
            val session = terminalSession?.takeIf { it.isAlive }
                ?: withContext(Dispatchers.IO) {
                    ProotTerminalSession.start(filesDir, nativeLibraryDir, resourceLimits)
                }.also { terminalSession = it }
            activeSession = session
            val exitCode = withContext(Dispatchers.IO) {
                session.execute(input) { line ->
                    withContext(Dispatchers.Main) { appendOutput(line) }
                }
            }
            appendOutput("[код завершения: $exitCode]")
            status = if (exitCode == 0) "Команда выполнена" else "Команда завершилась с кодом $exitCode"
            return exitCode
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(HOME_LOG_TAG, "Terminal command failed", error)
            status = "Ошибка команды: ${error.message ?: error.javaClass.simpleName}"
            appendOutput(status)
            if (activeSession?.isAlive == false) {
                activeSession.close()
                if (terminalSession === activeSession) terminalSession = null
            }
            return null
        } finally {
            executing = false
        }
    }

    suspend fun installRootfs() {
        installing = true
        status = "Подготовка загрузки ${distribution.replaceFirstChar { it.uppercase() }} ARM64"
        try {
            RootfsInstaller.install(filesDir, { update ->
                status = update.message
                update.percent?.let { progress = it }
            }, distribution)
            installed = true
            status = "${distribution.replaceFirstChar { it.uppercase() }} установлена"
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(HOME_LOG_TAG, "Rootfs installation failed", error)
            status = "Ошибка установки: ${error.message ?: error.javaClass.simpleName}"
        } finally {
            installing = false
        }
    }

    suspend fun bootstrap() {
        if (bootstrapComplete) return
        try {
            status = "Настройка DNS, источников APT и locale"
            withContext(Dispatchers.IO) {
                RootfsBootstrapper.configure(context, filesDir, distribution)
            }
            val exitCode = runCommand("apt update")
            if (exitCode != 0) {
                status = "Первичная настройка не завершена; повторите apt update"
                return
            }
            withContext(Dispatchers.IO) {
                RootfsBootstrapper.markConfigured(filesDir, distribution)
            }
            bootstrapComplete = true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(HOME_LOG_TAG, "Initial rootfs configuration failed", error)
            status = "Ошибка первичной настройки: ${error.message}"
        }
    }

    suspend fun installDesktop() {
        installingDesktop = true
        desktopProgress = 0
        val desktopName = if (desktopEnvironment == DesktopEnvironment.XFCE) "XFCE" else "KDE Plasma"
        status = "Подготовка установки $desktopName"
        try {
            DesktopInstaller.install(
                context = context,
                filesDir = filesDir,
                nativeLibraryDir = nativeLibraryDir,
                configuration = SetupWizardState(
                    desktopEnvironment = desktopEnvironment,
                    kdeFull = desktopEnvironment == DesktopEnvironment.KDE,
                ),
            ) { update ->
                withContext(Dispatchers.Main) {
                    desktopProgress = update.percent
                    status = update.message
                }
            }
            desktopInstalled = true
            status = "$desktopName установлена"
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(HOME_LOG_TAG, "$desktopEnvironment installation failed", error)
            status = "Ошибка установки $desktopName: ${error.message ?: error.javaClass.simpleName}"
        } finally {
            installingDesktop = false
        }
    }

    suspend fun startDesktop() {
        desktopActionBusy = true
        status = "Запуск рабочего стола"
        try {
            DesktopController.start(
                context,
                filesDir,
                nativeLibraryDir,
                vncPassword,
                resolution,
                resourceLimits,
                graphicsMode,
                desktopEnvironment,
            )
            desktopRunning = true
            showDesktop = true
            status = "Рабочий стол запущен"
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(HOME_LOG_TAG, "VNC desktop start failed", error)
            status = "Не удалось запустить VNC: ${error.message ?: error.javaClass.simpleName}"
        } finally {
            desktopActionBusy = false
        }
    }

    suspend fun stopDesktop() {
        desktopActionBusy = true
        try {
            DesktopController.stop(filesDir, nativeLibraryDir)
            desktopRunning = false
            showDesktop = false
            status = "Рабочий стол остановлен"
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(HOME_LOG_TAG, "VNC desktop stop failed", error)
            status = "Не удалось остановить VNC: ${error.message ?: error.javaClass.simpleName}"
        } finally {
            desktopActionBusy = false
        }
    }

    suspend fun resetPlasmaDesktop() {
        desktopActionBusy = true
        status = "Сброс конфигурации Plasma"
        try {
            DesktopController.stop(filesDir, nativeLibraryDir)
            desktopRunning = false
            showDesktop = false
            DesktopController.resetPlasmaConfiguration(filesDir, nativeLibraryDir)
            DesktopController.start(
                context,
                filesDir,
                nativeLibraryDir,
                vncPassword,
                resolution,
                resourceLimits,
                graphicsMode,
                desktopEnvironment,
            )
            desktopRunning = true
            showDesktop = true
            status = "Конфигурация Plasma сброшена; рабочий стол перезапущен"
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(HOME_LOG_TAG, "Plasma reset failed", error)
            status = "Не удалось сбросить Plasma: ${error.message ?: error.javaClass.simpleName}"
        } finally {
            desktopActionBusy = false
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        status = if (granted) "Уведомления разрешены" else "Уведомления не разрешены"
        permissionStep = 2
    }
    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        status = "Настройки разрешений обновлены"
    }

    LaunchedEffect(Unit) {
        if (!installed) installRootfs()
    }
    LaunchedEffect(serviceRunning, serviceError) {
        val startError = serviceError
        if (startError != null) {
            status = startError
            terminalSession?.close()
            terminalSession = null
        } else if (serviceRunning) {
            try {
                if (terminalSession == null || terminalSession?.isAlive == false) {
                    terminalSession = withContext(Dispatchers.IO) {
                        ProotTerminalSession.start(filesDir, nativeLibraryDir, resourceLimits)
                    }
                }
                if (bootstrapComplete) status = "Контейнер работает"
                else bootstrap()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                status = "Не удалось открыть Linux shell: ${error.message}"
            }
        } else {
            terminalSession?.close()
            terminalSession = null
        }
    }
    LaunchedEffect(autoStartDesktop, serviceRunning, bootstrapComplete) {
        if (autoStartDesktop && serviceRunning && bootstrapComplete && !desktopRunning) {
            startDesktop()
        }
    }
    DisposableEffect(terminalSession) {
        onDispose { terminalSession?.close() }
    }
    LaunchedEffect(permissionStep) {
        val step = permissionStep ?: return@LaunchedEffect
        val alreadyGranted = when (step) {
            1 -> Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            2 -> Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
            3 -> context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)
            else -> false
        }
        if (step >= 4) permissionStep = null
        else if (alreadyGranted) permissionStep = step + 1
    }
    LaunchedEffect(terminalOutput) {
        outputScrollState.animateScrollTo(outputScrollState.maxValue)
    }
    LaunchedEffect(serviceStarting) {
        if (serviceStarting) status = "Запуск фонового контейнера…"
    }
    LaunchedEffect(desktopRunning, desktopEnvironment) {
        if (desktopRunning && desktopEnvironment == DesktopEnvironment.KDE) {
            while (true) {
                kotlinx.coroutines.delay(15_000)
                try {
                    if (DesktopController.hasRepeatedPlasmaFailure(filesDir, nativeLibraryDir)) {
                        desktopRunning = false
                        showDesktop = false
                        showSessionFailure = true
                        status = "Plasma завершилась три раза подряд. Цикл перезапуска остановлен."
                        break
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.e(HOME_LOG_TAG, "Plasma failure check failed", error)
                }
            }
        }
    }
    LaunchedEffect(showSettings, installed) {
        if (showSettings && installed) {
            occupiedBytesError = null
            try {
                occupiedBytes = ContainerMaintenance.occupiedBytes(filesDir)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(HOME_LOG_TAG, "Failed to calculate container storage usage", error)
                occupiedBytes = null
                occupiedBytesError = error.message ?: error.javaClass.simpleName
            }
        }
        if (showSettings) {
            checkingGraphics = true
            try {
                graphicsReport = withContext(Dispatchers.IO) {
                    GraphicsDiagnostics.inspect(context, filesDir, nativeLibraryDir)
                }
                graphicsDiagnosticsError = null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(HOME_LOG_TAG, "Graphics diagnostics failed", error)
                graphicsDiagnosticsError = error.message ?: error.javaClass.simpleName
            } finally {
                checkingGraphics = false
            }
        }
    }

    if (showDesktop) {
        VncDesktopScreen(
            password = vncPassword,
            scalePercent = scale,
            controlMode = controlMode,
            cursorSpeedPercent = cursorSpeedPercent,
            invertScroll = invertScroll,
            onInputSettingsChange = onInputSettingsChange,
            onExit = { showDesktop = false },
            onStopDesktop = { stopDesktop() },
        )
    } else {
        Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        Text("Linux Container", style = MaterialTheme.typography.headlineSmall)
        Text(status)
        ContainerResourceWidget()

        if (installing) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text("$progress%")
        }
        if (installing || executing || installingDesktop) CircularProgressIndicator()
        if (installingDesktop) {
            LinearProgressIndicator(
                progress = { desktopProgress / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text("$desktopProgress%")
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (installed && !serviceRunning) {
                Button(
                    enabled = !serviceStarting && !installing && !installingDesktop && !executing,
                    onClick = {
                        try {
                            context.startForegroundService(
                                Intent(context, LinuxContainerService::class.java),
                            )
                            status = "Запуск фонового контейнера"
                        } catch (error: Exception) {
                            Log.e(HOME_LOG_TAG, "Linux service start failed", error)
                            status = "Не удалось запустить сервис: ${error.message}"
                        }
                    },
                ) {
                    Text(if (serviceStarting) "Запуск Linux…" else "Запустить Linux")
                }
            } else if (serviceRunning) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !executing,
                        onClick = {
                            context.startService(
                                Intent(context, LinuxContainerService::class.java)
                                    .setAction(LinuxContainerService.ACTION_STOP),
                            )
                        },
                    ) {
                        Text("Остановить Linux")
                    }
                    if (!bootstrapComplete) {
                        OutlinedButton(
                            enabled = !executing && terminalSession?.isAlive == true,
                            onClick = { scope.launch { bootstrap() } },
                        ) {
                            Text("Повторить apt update")
                        }
                    }
                }
            }
            OutlinedButton(onClick = { permissionStep = 0 }) {
                Text("Разрешения")
            }
        }
        OutlinedButton(
            enabled = !installing && !installingDesktop && !executing,
            onClick = onReinstall,
        ) {
            Text("Переустановка")
        }
        OutlinedButton(onClick = { showSettings = true }) {
            Text("Настройки и обслуживание")
        }
        OutlinedButton(
            enabled = !executing,
            onClick = {
                scope.launch {
                    try {
                        DiagnosticsExporter.share(context, filesDir, nativeLibraryDir)
                    } catch (error: Exception) {
                        Log.e(HOME_LOG_TAG, "Diagnostics export failed", error)
                        status = "Не удалось экспортировать диагностику: " +
                            (error.message ?: error.javaClass.simpleName)
                    }
                }
            },
        ) { Text("Экспорт диагностики") }

        if (installed && serviceRunning && bootstrapComplete && !desktopInstalled) {
            Button(
                enabled = !installingDesktop && !executing && !desktopActionBusy,
                onClick = { scope.launch { installDesktop() } },
            ) {
                Text(
                    when {
                        installingDesktop && desktopEnvironment == DesktopEnvironment.XFCE ->
                            "Установка XFCE…"
                        installingDesktop -> "Установка KDE…"
                        desktopEnvironment == DesktopEnvironment.XFCE -> "Установить XFCE"
                        else -> "Установить KDE Plasma"
                    },
                )
            }
        } else if (desktopInstalled) {
            Text(if (desktopEnvironment == DesktopEnvironment.XFCE) "XFCE установлена" else "KDE Plasma установлена")
        }
        if (installed && desktopInstalled && serviceRunning && bootstrapComplete) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (desktopRunning) {
                    OutlinedButton(
                        enabled = !desktopActionBusy,
                        onClick = { showDesktop = true },
                    ) {
                        Text("Открыть рабочий стол")
                    }
                    Button(
                        enabled = !desktopActionBusy,
                        onClick = { scope.launch { stopDesktop() } },
                    ) {
                        Text("Остановить рабочий стол")
                    }
                } else {
                    Button(
                        enabled = !desktopActionBusy,
                        onClick = { scope.launch { startDesktop() } },
                    ) {
                        Text("Запустить рабочий стол")
                    }
                }
                OutlinedButton(
                    enabled = !desktopRunning && !desktopActionBusy,
                    onClick = {
                        vncPasswordDraft = vncPassword
                        showVncPasswordDialog = true
                    },
                ) {
                    Text("Пароль VNC")
                }
            }
        }

        if (!installed && !installing) {
            Button(onClick = { scope.launch { installRootfs() } }) {
                Text("Повторить установку")
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF101418))
                .verticalScroll(outputScrollState)
                .padding(10.dp),
        ) {
            Text(
                text = terminalOutput.ifEmpty { "Терминал готов" },
                color = Color(0xFFE2E8F0),
                fontFamily = FontFamily.Monospace,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(
                value = command,
                onValueChange = { command = it },
                modifier = Modifier.weight(1f),
                enabled = serviceRunning && terminalSession?.isAlive == true && !executing,
                singleLine = true,
                label = { Text("Команда Linux") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        val input = command.trim()
                        if (input.isNotEmpty() && serviceRunning && !executing) {
                            command = ""
                            scope.launch { runCommand(input) }
                        }
                    },
                ),
            )
            Button(
                enabled = serviceRunning && terminalSession?.isAlive == true &&
                    !executing && command.isNotBlank(),
                onClick = {
                    val input = command.trim()
                    command = ""
                    scope.launch { runCommand(input) }
                },
            ) {
                Text("Выполнить")
            }
        }
        }
    }

    val step = permissionStep
    if (!showDesktop && step != null && step < 4) {
        val (title, message, actionLabel) = when (step) {
            0 -> Triple(
                "Интернет",
                "Доступ в интернет нужен для загрузки Ubuntu и работы apt. Разрешение INTERNET предоставляется Android автоматически.",
                "Понятно",
            )
            1 -> Triple(
                "Уведомления",
                "Разрешите уведомления, чтобы видеть работающий контейнер и управлять им из уведомления.",
                "Разрешить",
            )
            2 -> Triple(
                "Доступ ко всем файлам",
                "Разрешение нужно для доступа Linux к общему хранилищу Android.",
                "Открыть настройки",
            )
            else -> Triple(
                "Работа в фоне",
                "Исключение из оптимизации батареи помогает не останавливать Linux в фоне.",
                "Открыть настройки",
            )
        }
        AlertDialog(
            onDismissRequest = { permissionStep = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(
                    onClick = {
                        when (step) {
                            0 -> permissionStep = 1
                            1 -> notificationPermissionLauncher.launch(
                                Manifest.permission.POST_NOTIFICATIONS,
                            )
                            2 -> {
                                permissionStep = 3
                                try {
                                    settingsLauncher.launch(
                                        Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:${context.packageName}"),
                                        ),
                                    )
                                } catch (error: ActivityNotFoundException) {
                                    Log.e(HOME_LOG_TAG, "File access settings unavailable", error)
                                    status = "Настройки доступа к файлам недоступны"
                                }
                            }
                            else -> {
                                permissionStep = 4
                                try {
                                    settingsLauncher.launch(
                                        Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}"),
                                        ),
                                    )
                                } catch (error: ActivityNotFoundException) {
                                    Log.e(HOME_LOG_TAG, "Battery settings unavailable", error)
                                    status = "Настройки батареи недоступны"
                                }
                            }
                        }
                    },
                ) {
                    Text(actionLabel)
                }
            },
            dismissButton = {
                TextButton(onClick = { permissionStep = null }) {
                    Text("Позже")
                }
            },
        )
    }
    if (!showDesktop && showVncPasswordDialog) {
        AlertDialog(
            onDismissRequest = { showVncPasswordDialog = false },
            title = { Text("Пароль VNC") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Пустое поле отключает пароль. Пароль VNC: 6–8 печатных ASCII-символов.")
                    OutlinedTextField(
                        value = vncPasswordDraft,
                        onValueChange = { vncPasswordDraft = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("Пароль рабочего стола") },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        try {
                            VncClient.validatePassword(vncPasswordDraft)
                            vncPassword = vncPasswordDraft
                            onVncPasswordChange(vncPasswordDraft)
                            showVncPasswordDialog = false
                        } catch (error: IllegalArgumentException) {
                            Log.e(HOME_LOG_TAG, "Invalid VNC password", error)
                            status = error.message ?: "Недопустимый пароль VNC"
                        }
                    },
                ) {
                    Text("Сохранить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showVncPasswordDialog = false }) {
                    Text("Отмена")
                }
            },
        )
    }
    if (!showDesktop && showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Настройки и обслуживание") },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Дистрибутив: ${distribution.replaceFirstChar { it.uppercase() }}. " +
                            "Компоненты: $componentSummary",
                    )
                    Text("Язык интерфейса")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onLanguageChange("ru") }) {
                            Text(if (language == "ru") "✓ Русский" else "Русский")
                        }
                        OutlinedButton(onClick = { onLanguageChange("en") }) {
                            Text(if (language == "en") "✓ English" else "English")
                        }
                    }
                    Text("Графика")
                    GraphicsModeRow(
                        label = "Программная (llvmpipe)",
                        selected = graphicsModeDraft == GraphicsDiagnostics.MODE_SOFTWARE,
                        onClick = {
                            graphicsModeDraft = GraphicsDiagnostics.MODE_SOFTWARE
                            onGraphicsModeChange(GraphicsDiagnostics.MODE_SOFTWARE)
                        },
                    )
                    Text(
                        graphicsDiagnosticsError?.let { "Ошибка диагностики: $it" }
                            ?: graphicsReport?.let(::graphicsSummary)
                            ?: if (checkingGraphics) "Определение GPU…"
                            else "Диагностика ещё не выполнена",
                    )
                    OutlinedButton(
                        enabled = !checkingGraphics,
                        onClick = {
                            scope.launch {
                                checkingGraphics = true
                                try {
                                    graphicsReport = withContext(Dispatchers.IO) {
                                        GraphicsDiagnostics.inspect(context, filesDir, nativeLibraryDir)
                                    }
                                    graphicsDiagnosticsError = null
                                    status = "Диагностика графики обновлена"
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    Log.e(HOME_LOG_TAG, "Graphics diagnostics refresh failed", error)
                                    graphicsDiagnosticsError =
                                        error.message ?: error.javaClass.simpleName
                                } finally {
                                    checkingGraphics = false
                                }
                            }
                        },
                    ) { Text("Проверить графику") }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                try {
                                    DiagnosticsExporter.share(context, filesDir, nativeLibraryDir)
                                } catch (error: Exception) {
                                    Log.e(HOME_LOG_TAG, "Diagnostics export failed", error)
                                    status = "Не удалось экспортировать диагностику: " +
                                        (error.message ?: error.javaClass.simpleName)
                                }
                            }
                        },
                    ) { Text("Экспорт диагностики") }
                    if (desktopEnvironment == DesktopEnvironment.KDE) {
                        OutlinedButton(
                            enabled = desktopInstalled && serviceRunning && !desktopActionBusy &&
                                !executing,
                            onClick = { showPlasmaResetConfirmation = true },
                        ) { Text("Сбросить рабочий стол Plasma") }
                    }
                    OutlinedButton(
                        onClick = {
                            showSettings = false
                            onReinstall()
                        },
                    ) { Text("Изменить дистрибутив и компоненты в мастере") }

                    Text("Разрешение рабочего стола")
                    OutlinedTextField(
                        value = resolutionDraft,
                        onValueChange = { resolutionDraft = it },
                        label = { Text("Ширина x высота") },
                        singleLine = true,
                    )
                    Text("Масштаб: $scaleDraft%")
                    Slider(
                        value = scaleDraft.toFloat(),
                        onValueChange = { scaleDraft = it.toInt().coerceIn(50, 150) },
                        valueRange = 50f..150f,
                        steps = 9,
                    )
                    OutlinedButton(
                        onClick = {
                            val dimensions = resolutionDraft.split('x').mapNotNull(String::toIntOrNull)
                            if (dimensions.size == 2 &&
                                dimensions[0] in 800..3840 &&
                                dimensions[1] in 480..2160
                            ) {
                                onDisplaySettingsChange(resolutionDraft, scaleDraft)
                                status = "Настройки экрана сохранены"
                            } else {
                                status = "Укажите корректное разрешение, например 1600x900"
                            }
                        },
                    ) { Text("Сохранить настройки экрана") }

                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(
                            checked = darkTheme,
                            onCheckedChange = onDarkThemeChange,
                        )
                        Text("Тёмная тема")
                    }

                    Text("Лимиты для новых PRoot-сессий")
                    Text("Максимум процессов контейнера: $maxProcessesDraft")
                    Slider(
                        value = maxProcessesDraft.toFloat(),
                        onValueChange = {
                            maxProcessesDraft = it.toInt().coerceIn(
                                ContainerResourceLimits.MIN_PROCESSES,
                                ContainerResourceLimits.MAX_PROCESSES,
                            )
                        },
                        valueRange = ContainerResourceLimits.MIN_PROCESSES.toFloat()..
                            ContainerResourceLimits.MAX_PROCESSES.toFloat(),
                        steps = 15,
                    )
                    Text("Лимит памяти контейнера (RSS): $ramLimitDraft МБ")
                    Slider(
                        value = ramLimitDraft.toFloat(),
                        onValueChange = {
                            ramLimitDraft = it.toInt().coerceIn(
                                ContainerResourceLimits.MIN_RAM_MB,
                                ContainerResourceLimits.MAX_RAM_MB,
                            )
                        },
                        valueRange = ContainerResourceLimits.MIN_RAM_MB.toFloat()..
                            ContainerResourceLimits.MAX_RAM_MB.toFloat(),
                        steps = 15,
                    )
                    Text("Приоритет nice: $cpuNiceDraft (меньше — выше)")
                    Slider(
                        value = cpuNiceDraft.toFloat(),
                        onValueChange = { cpuNiceDraft = it.toInt().coerceIn(0, 19) },
                        valueRange = 0f..19f,
                        steps = 18,
                    )
                    OutlinedButton(
                        onClick = {
                            onResourceSettingsChange(maxProcessesDraft, ramLimitDraft, cpuNiceDraft)
                            status = "Лимиты сохранены; новые сессии запустятся с ними"
                        },
                    ) { Text("Сохранить лимиты") }
                    Text(
                        "Watchdog отслеживает процессы контейнера и их RSS; при превышении " +
                            "предупредит и через несколько секунд завершит самый тяжёлый процесс. " +
                            "ulimit -u/-v не применяется: в PRoot он ограничил бы также потоки Android-приложения.",
                    )

                    Text(
                        occupiedBytesError?.let {
                            "Не удалось подсчитать размер контейнера: $it"
                        } ?: "Занято контейнером: " +
                            (occupiedBytes?.let(::formatBytes) ?: "подсчёт…"),
                    )
                    Text("Архив не шифруется; храните его в безопасном месте.")
                    OutlinedButton(
                        enabled = !serviceRunning && !serviceStarting && installed,
                        onClick = { backupLauncher.launch("linux-container-backup.tar.gz") },
                    ) { Text("Создать резервную копию") }
                    OutlinedButton(
                        enabled = !serviceRunning && !serviceStarting,
                        onClick = {
                            restoreLauncher.launch(
                                arrayOf("application/gzip", "application/x-gzip", "application/octet-stream"),
                            )
                        },
                    ) { Text("Восстановить из tar.gz") }
                    if (serviceRunning || serviceStarting) {
                        Text("Остановите контейнер для резервного копирования или восстановления.")
                    }
                    OutlinedButton(
                        enabled = serviceRunning && !executing,
                        onClick = {
                            scope.launch {
                                if (runCommand("apt-get clean") == 0) {
                                    occupiedBytes = ContainerMaintenance.occupiedBytes(filesDir)
                                }
                            }
                        },
                    ) { Text("Очистить кэш APT") }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        OutlinedButton(onClick = { showPhantomHelp = true }) {
                            Text("Phantom Process Killer")
                        }
                    }
                    OutlinedButton(onClick = { showAbout = true }) {
                        Text("О приложении и ограничениях Android")
                    }
                    OutlinedButton(
                        enabled = !serviceRunning && !serviceStarting && !installing && !executing,
                        onClick = { showResetConfirmation = true },
                    ) { Text("Сбросить контейнер") }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettings = false }) { Text("Закрыть") }
            },
        )
    }
    if (!showDesktop && showResetConfirmation) {
        AlertDialog(
            onDismissRequest = { showResetConfirmation = false },
            title = { Text("Сбросить контейнер?") },
            text = {
                Text("Будут удалены rootfs, KDE и загруженные файлы установки. Настройки мастера сохранятся.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetConfirmation = false
                        scope.launch {
                            try {
                                terminalSession?.close()
                                terminalSession = null
                                ContainerMaintenance.reset(filesDir)
                                installed = false
                                desktopInstalled = false
                                bootstrapComplete = false
                                occupiedBytes = 0
                                status = "Контейнер сброшен"
                                onResetContainer()
                            } catch (error: Exception) {
                                Log.e(HOME_LOG_TAG, "Container reset failed", error)
                                status = "Не удалось сбросить контейнер: ${error.message}"
                            }

                        }
                    },
                ) { Text("Сбросить") }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirmation = false }) { Text("Отмена") }
            },
        )
    }
    if (!showDesktop && showPlasmaResetConfirmation) {
        AlertDialog(
            onDismissRequest = { showPlasmaResetConfirmation = false },
            title = { Text("Сбросить рабочий стол Plasma?") },
            text = {
                Text(
                    "Удалятся только настройки панелей и оболочки Plasma. " +
                        "При следующем запуске Plasma создаст стандартную раскладку.",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !desktopActionBusy,
                    onClick = {
                        showPlasmaResetConfirmation = false
                        scope.launch { resetPlasmaDesktop() }
                    },
                ) { Text("Сбросить и перезапустить") }
            },
            dismissButton = {
                TextButton(onClick = { showPlasmaResetConfirmation = false }) {
                    Text("Отмена")
                }
            },
        )
    }
    if (!showDesktop && showPhantomHelp) {
        AlertDialog(
            onDismissRequest = { showPhantomHelp = false },
            title = { Text("Ограничения фоновых процессов Android") },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (Build.VERSION.SDK_INT >= 34) {
                            "Android 12+ может завершать дочерние процессы контейнера. " +
                                "Для Android 14+ откройте Параметры разработчика и включите " +
                                "«Отключить ограничения дочерних процессов». Альтернатива через adb:"
                        } else {
                            "Android 12+ может завершать дочерние процессы контейнера. " +
                                "Подключите устройство к adb и выполните команду:"
                        } + "\n\nsettings put global settings_enable_monitor_phantom_procs false",
                    )
                    Text(
                        "Для Honor/Huawei/Xiaomi дополнительно разрешите автозапуск и фоновую " +
                            "активность приложения. На других устройствах используйте общие настройки приложения.",
                    )
                    OutlinedButton(
                        onClick = { openBatteryOptimizationSettings(context) },
                    ) { Text("Исключить из оптимизации батареи") }
                    OutlinedButton(
                        onClick = {
                            openVendorBackgroundSettings(context) {
                                status = it
                            }
                        },
                    ) { Text("Автозапуск и фоновая активность") }
                    OutlinedButton(
                        onClick = { openApplicationSettings(context) },
                    ) { Text("Открыть настройки приложения") }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText(
                                "ADB command",
                                "settings put global settings_enable_monitor_phantom_procs false",
                            ),
                        )
                        status = "Команда скопирована"
                        showPhantomHelp = false
                    },
                ) { Text("Скопировать команду") }
            },
            dismissButton = {
                TextButton(onClick = { showPhantomHelp = false }) { Text("Закрыть") }
            },
        )
    }
    if (!showDesktop && showAbout) {
        AlertDialog(
            onDismissRequest = { showAbout = false },
            title = { Text("О приложении") },
            text = {
                Text(
                    "Linux Container запускает ARM64 Linux через PRoot. Ограничения Android:\n" +
                        "• PRoot не предоставляет настоящих root-привилегий и ядро Linux.\n" +
                        "• Snap, systemd и некоторые сервисы, требующие kernel namespaces, не работают.\n" +
                        "• Android может останавливать фоновые процессы и ограничивать память/CPU.\n" +
                        "• Графический рабочий стол использует программный рендеринг Mesa; " +
                        "производительность ниже нативного Linux.\n" +
                        "• Доступ к файлам Android зависит от системных разрешений и ограничений scoped storage.",
                )
            },
            confirmButton = {
                TextButton(onClick = { showAbout = false }) { Text("Закрыть") }
            },
        )
    }
    if (!showDesktop && showSessionFailure) {
        AlertDialog(
            onDismissRequest = { showSessionFailure = false },
            title = { Text("Рабочий стол не запустился") },
            text = {
                Text(
                    "Plasma завершилась три раза подряд. Автоматические перезапуски остановлены. " +
                        "Экспортируйте диагностику и отправьте архив для разбора.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSessionFailure = false
                        scope.launch {
                            try {
                                DiagnosticsExporter.share(context, filesDir, nativeLibraryDir)
                            } catch (error: Exception) {
                                Log.e(HOME_LOG_TAG, "Diagnostics export failed", error)
                                status = "Не удалось экспортировать диагностику: " +
                                    (error.message ?: error.javaClass.simpleName)
                            }
                        }
                    },
                ) { Text("Экспорт диагностики") }
            },
            dismissButton = {
                TextButton(onClick = { showSessionFailure = false }) { Text("Закрыть") }
            },
        )
    }
}

private fun openBatteryOptimizationSettings(context: android.content.Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        .setData(Uri.parse("package:${context.packageName}"))
    try {
        context.startActivity(intent)
    } catch (error: ActivityNotFoundException) {
        openApplicationSettings(context)
    }
}

private fun openApplicationSettings(context: android.content.Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}")),
    )
}

private fun openVendorBackgroundSettings(
    context: android.content.Context,
    reportStatus: (String) -> Unit,
) {
    val manufacturer = Build.MANUFACTURER.lowercase()
    val vendorIntents = when {
        manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ->
            listOf(Intent().setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ))
        manufacturer.contains("honor") -> listOf(
            Intent().setClassName(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            Intent().setClassName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
        )
        manufacturer.contains("huawei") ->
            listOf(Intent().setClassName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ))
        else -> emptyList()
    }
    for (intent in vendorIntents) {
        try {
            context.startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
            // Try the next known activity before falling back to app details.
        }
    }
    reportStatus("Экран автозапуска недоступен; открыты настройки приложения")
    openApplicationSettings(context)
}

@Composable
private fun GraphicsModeRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label)
    }
}

private fun graphicsSummary(report: GraphicsDiagnostics.Report): String = buildString {
    append("GPU: ")
    append(report.renderer ?: "не определён")
    report.vendor?.let { append(" ($it)") }
    append('\n')
    append(
        report.vulkanVersion?.let {
            "Vulkan: ${it shr 22}.${(it shr 12) and 0x3ff}.${it and 0xfff}"
        } ?: "Vulkan: нет данных",
    )
    report.vulkanLevel?.let { append(", уровень $it") }
    append('\n')
    append(
        when (report.kgslAccessibleFromProot) {
            true -> "KGSL /dev/kgsl-3d0 доступен из PRoot"
            false -> "KGSL /dev/kgsl-3d0 недоступен из PRoot"
            null -> "Доступ KGSL из PRoot не проверен"
        },
    )
    if (report.renderer?.contains("Adreno", ignoreCase = true) == true &&
        report.kgslAccessibleFromProot == true
    ) {
        append("\nTurnip/Zink возможен как экспериментальный путь; драйвер не включён.")
    }
    if (!report.virglServerBundled) {
        append("\nVirGL/ANGLE серверные библиотеки не включены в APK; используется llvmpipe.")
    }
    report.eglError?.let { append("\nОшибка EGL/GLES: $it") }
    report.kgslCheckError?.let { append("\nОшибка проверки KGSL: $it") }
}

private const val MAX_OUTPUT_LENGTH = 40_000
private const val HOME_LOG_TAG = "LinuxHomeScreen"

private fun formatBytes(bytes: Long): String =
    if (bytes >= 1024L * 1024 * 1024) "%.2f ГБ".format(bytes / (1024.0 * 1024 * 1024))
    else "%.0f МБ".format(bytes / (1024.0 * 1024))
