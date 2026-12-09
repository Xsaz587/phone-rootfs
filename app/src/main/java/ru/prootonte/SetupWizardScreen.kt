package ru.prootonte

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.PowerManager
import android.provider.Settings
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import java.io.File

@Composable
fun SetupWizardScreen(
    filesDir: File,
    repository: SetupWizardRepository,
    onLaunchDesktop: (SetupWizardState) -> Unit,
) {
    val context = LocalContext.current
    val state by repository.state.collectAsState(initial = SetupWizardState())
    val navController = rememberNavController()
    val currentEntry by navController.currentBackStackEntryAsState()
    val scope = rememberCoroutineScope()
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showInstallLog by remember { mutableStateOf(false) }
    var confirmDistroReplacement by remember { mutableStateOf(false) }

    fun navigateTo(
        step: Int,
        current: Int,
        draftState: SetupWizardState? = null,
    ) {
        scope.launch {
            repository.update { currentState ->
                currentState.copy(
                    step = step,
                    username = draftState?.username ?: currentState.username,
                    password = draftState?.password ?: currentState.password,
                    vncPassword = draftState?.vncPassword ?: currentState.vncPassword,
                    resolution = draftState?.resolution ?: currentState.resolution,
                    scale = draftState?.scale ?: currentState.scale,
                )
            }
        }
        navController.navigate("setup/$step") {
            popUpTo("setup/$current") { inclusive = true }
            launchSingleTop = true
        }
    }

    LaunchedEffect(Unit) {
        val restoredStep = repository.state.first().step
        if (restoredStep != 0) {
            navController.navigate("setup/$restoredStep") {
                popUpTo(navController.graph.startDestinationId) { inclusive = true }
                launchSingleTop = true
            }
        }
    }
    LaunchedEffect(state.installationComplete, currentEntry) {
        val displayedStep = currentEntry?.arguments?.getInt("step")
        if (state.installationComplete && displayedStep == 7) {
            navigateTo(8, 7)
        }
    }

    NavHost(
        navController = navController,
        startDestination = "setup/${state.step}",
    ) {
        composable(
            route = "setup/{step}",
            arguments = listOf(navArgument("step") { type = NavType.IntType }),
        ) { entry ->
            val step = entry.arguments?.getInt("step") ?: state.step
            WizardPage(
                context = context,
                filesDir = filesDir,
                state = state,
                step = step,
                onUpdate = { update -> scope.launch { repository.update(update) } },
                onPrevious = { draft ->
                    if (step > 0 && step < 8) navigateTo(step - 1, step, draft)
                },
                onNext = { draft ->
                    if (step == 7 && state.installationComplete) {
                        navigateTo(8, step, draft)
                    } else if (step == 3) {
                        val existingDistro = RootfsInstaller.installedDistribution(filesDir)
                        if (existingDistro != null && existingDistro != draft.distribution) {
                            confirmDistroReplacement = true
                        } else {
                            navigateTo(4, step, draft)
                        }
                    } else if (step == 5) {
                        val usernameValid = draft.username != "root" &&
                            draft.username.matches(Regex("[a-z_][a-z0-9_-]{0,31}"))
                        val vncValid = draft.vncPassword.isNotEmpty() &&
                            runCatching { VncClient.validatePassword(draft.vncPassword) }.isSuccess
                        when {
                            !usernameValid -> errorMessage =
                                "Имя пользователя: латиница, цифры, дефис или _, начиная с буквы/_."
                            draft.password.length < 8 || draft.password.any {
                                it == ':' || it == '\n' || it == '\r' || it == '\u0000'
                            } -> errorMessage =
                                "Пароль Linux должен содержать не менее 8 символов и не содержать : или перевод строки."
                            !vncValid -> errorMessage = "Пароль VNC должен содержать 6–8 ASCII-символов."
                            else -> navigateTo(6, step, draft)
                        }
                    } else if (step == 6) {
                        val dimensions = draft.resolution.split('x')
                            .mapNotNull { it.toIntOrNull() }
                        if (dimensions.size != 2 ||
                            dimensions[0] !in 800..3840 ||
                            dimensions[1] !in 480..2160
                        ) {
                            errorMessage = "Укажите ширину 800–3840 и высоту 480–2160, например 1600x900."
                        } else {
                            navigateTo(7, step, draft)
                        }
                    } else if (step < 7) {
                        navigateTo(step + 1, step, draft)
                    }
                },
                onStartInstallation = {
                    scope.launch {
                        try {
                            repository.update {
                                it.copy(
                                    installationStarted = true,
                                    installationComplete = false,
                                    currentTask = it.currentTask.ifBlank { "Запуск установки" },
                                    step = 7,
                                )
                            }
                            context.startForegroundService(
                                Intent(context, SetupInstallationService::class.java)
                                    .setAction(SetupInstallationService.ACTION_INSTALL),
                            )
                        } catch (error: Exception) {
                            Log.e(TAG, "Failed to start installation service", error)
                            errorMessage = "Не удалось запустить установку: ${error.message}"
                        }
                    }
                },
                onShowLog = { showInstallLog = true },
                onLaunchDesktop = { onLaunchDesktop(state) },
            )
        }
    }

    errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            title = { Text("Проверка данных") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { errorMessage = null }) { Text("Понятно") }
            },
        )
    }
    if (showInstallLog) {
        AlertDialog(
            onDismissRequest = { showInstallLog = false },
            title = { Text("Журнал установки") },
            text = {
                Text(
                    state.installLog.ifBlank { "Журнал пока пуст." },
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { showInstallLog = false }) { Text("Закрыть") }
            },
        )
    }
    if (confirmDistroReplacement) {
        AlertDialog(
            onDismissRequest = { confirmDistroReplacement = false },
            title = { Text("Заменить установленный Linux?") },
            text = {
                Text(
                    "Для смены дистрибутива существующий rootfs будет заменён. " +
                        "Сохраните нужные данные перед продолжением.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDistroReplacement = false
                        navigateTo(4, 3)
                    },
                ) { Text("Продолжить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDistroReplacement = false }) {
                    Text("Отмена")
                }
            },
        )
    }
}

@Composable
private fun WizardPage(
    context: Context,
    filesDir: File,
    state: SetupWizardState,
    step: Int,
    onUpdate: ((SetupWizardState) -> SetupWizardState) -> Unit,
    onPrevious: (SetupWizardState) -> Unit,
    onNext: (SetupWizardState) -> Unit,
    onStartInstallation: () -> Unit,
    onShowLog: () -> Unit,
    onLaunchDesktop: () -> Unit,
) {
    var permissionRefresh by remember { mutableIntStateOf(0) }
    var permissionError by remember { mutableStateOf<String?>(null) }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { permissionRefresh++ }
    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { permissionRefresh++ }
    var screenSize by remember(state.resolution) { mutableStateOf(state.resolution) }
    var usernameDraft by remember(state.username) { mutableStateOf(state.username) }
    var passwordDraft by remember(state.password) { mutableStateOf(state.password) }
    var vncPasswordDraft by remember(state.vncPassword) { mutableStateOf(state.vncPassword) }
    var scaleDraft by remember(state.scale) { mutableIntStateOf(state.scale) }
    val draftState = when (step) {
        5 -> state.copy(
            username = usernameDraft,
            password = passwordDraft,
            vncPassword = vncPasswordDraft,
        )
        6 -> state.copy(resolution = screenSize, scale = scaleDraft)
        else -> state
    }
    val freeBytes = remember(filesDir) {
        try {
            StatFs(filesDir.absolutePath).availableBytes
        } catch (error: Exception) {
            Log.e(TAG, "Failed to inspect available storage", error)
            null
        }
    }
    val ramBytes = remember(context) {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        info.totalMem
    }
    val charging = remember(context) {
        context.getSystemService(BatteryManager::class.java).isCharging
    }
    val notificationGranted = remember(permissionRefresh) {
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
    val allFilesGranted = remember(permissionRefresh) {
        Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
    }
    val batteryExempt = remember(permissionRefresh) {
        context.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)
    }

    BackHandler(step > 0 && step < 8) {
        onPrevious(draftState)
    }

    LaunchedEffect(step) {
        if (step == 1) {
            try {
                settingsLauncher.launch(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}"),
                    ),
                )
            } catch (error: ActivityNotFoundException) {
                Log.e(TAG, "Application settings are unavailable", error)
                permissionError = error.message ?: "Не удалось открыть настройки приложения"
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Первоначальная настройка", style = MaterialTheme.typography.headlineSmall)
        Text("Шаг ${step + 1} из 9")
        LinearProgressIndicator(
            progress = { (step + 1) / 9f },
            modifier = Modifier.fillMaxWidth(),
        )

        when (step) {
            0 -> {
                Text("Язык интерфейса")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onUpdate { it.copy(language = "ru") } }) {
                        Text(if (state.language == "ru") "✓ Русский" else "Русский")
                    }
                    OutlinedButton(onClick = { onUpdate { it.copy(language = "en") } }) {
                        Text(if (state.language == "en") "✓ English" else "English")
                    }
                }
            }
            1 -> {
                Text("Разрешения и фон")
                Text("Интернет: доступ предоставлен автоматически и нужен для загрузки rootfs и пакетов.")
                Text("Настройки приложения открылись автоматически. Включите доступные разрешения и вернитесь сюда.")
                permissionAction(
                    "Уведомления",
                    notificationGranted,
                ) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                permissionAction(
                    "Доступ ко всем файлам",
                    allFilesGranted,
                ) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        runCatching {
                            launchSettings(
                                settingsLauncher,
                                context,
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            )
                        }.onFailure {
                            Log.e(TAG, "Failed to open file access settings", it)
                            permissionError = it.message ?: "Не удалось открыть настройки доступа"
                        }
                    }
                }
                permissionAction(
                    "Исключение из оптимизации батареи",
                    batteryExempt,
                ) {
                    runCatching {
                        launchSettings(
                            settingsLauncher,
                            context,
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        )
                    }.onFailure {
                        Log.e(TAG, "Failed to open battery settings", it)
                        permissionError = it.message ?: "Не удалось открыть настройки батареи"
                    }
                }
                Text("Кнопки ниже открывают специальные системные настройки файлов и батареи.")
            }
            2 -> {
                Text("Проверка устройства")
                val arm64 = Build.SUPPORTED_ABIS.contains("arm64-v8a")
                Text("Архитектура: ${Build.SUPPORTED_ABIS.joinToString()} — ${if (arm64) "поддерживается" else "нужна ARM64"}")
                Text(
                    "Свободно: ${freeBytes?.let { "${it / GIB} ГБ" } ?: "не удалось определить"} " +
                        "(рекомендуется не менее 12 ГБ)",
                )
                Text("ОЗУ: ${ramBytes / GIB} ГБ")
                if (!arm64 || freeBytes == null || freeBytes < 12 * GIB || ramBytes < 4 * GIB) {
                    Text(
                        "Внимание: устройство может не справиться с KDE или установкой пакетов.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (freeBytes == null) {
                    Text(
                        "Не удалось проверить свободное место. Проверьте хранилище вручную.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text("Во время установки рекомендуется подключить зарядное устройство.")
            }
            3 -> {
                Text("Дистрибутив")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onUpdate { it.copy(distribution = "ubuntu") } }) {
                        Text(if (state.distribution == "ubuntu") "✓ Ubuntu 24.04" else "Ubuntu 24.04")
                    }
                    OutlinedButton(onClick = { onUpdate { it.copy(distribution = "debian") } }) {
                        Text(if (state.distribution == "debian") "✓ Debian 12" else "Debian 12")
                    }
                }
                Text("ARM64 rootfs будет загружен и распакован в каталог приложения.")
                val installedDistro = RootfsInstaller.installedDistribution(filesDir)
                if (installedDistro != null && installedDistro != state.distribution) {
                    Text(
                        "Смена дистрибутива заменит текущий rootfs.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            4 -> {
                Text("Компоненты и примерный размер")
                Text("Рабочая среда")
                componentChoice(
                    "KDE Plasma — полный (~5 ГБ)",
                    state.desktopEnvironment == DesktopEnvironment.KDE && state.kdeFull,
                ) {
                    onUpdate {
                        it.copy(desktopEnvironment = DesktopEnvironment.KDE, kdeFull = true)
                    }
                }
                componentChoice(
                    "KDE Plasma — минимум (~2,5 ГБ)",
                    state.desktopEnvironment == DesktopEnvironment.KDE && !state.kdeFull,
                ) {
                    onUpdate {
                        it.copy(desktopEnvironment = DesktopEnvironment.KDE, kdeFull = false)
                    }
                }
                componentChoice(
                    "XFCE — лёгкий рабочий стол",
                    state.desktopEnvironment == DesktopEnvironment.XFCE,
                ) {
                    onUpdate { it.copy(desktopEnvironment = DesktopEnvironment.XFCE) }
                }
                componentChoice("Java 17 (~300 МБ)", state.java17) {
                    onUpdate { it.copy(java17 = !it.java17) }
                }
                componentChoice("Java 21 (~300 МБ)", state.java21) {
                    onUpdate { it.copy(java21 = !it.java21) }
                }
                componentChoice("Telegram (~250 МБ)", state.telegram) {
                    onUpdate { it.copy(telegram = !it.telegram) }
                }
                componentChoice("Firefox ESR (~300 МБ)", state.browser) {
                    onUpdate { it.copy(browser = !it.browser) }
                }
                componentChoice("PrismLauncher (из репозитория, размер зависит от зависимостей)", state.prismLauncher) {
                    onUpdate { it.copy(prismLauncher = !it.prismLauncher) }
                }
                val estimate = (if (state.desktopEnvironment == DesktopEnvironment.XFCE) 1.8 else 2.5) +
                    (if (state.desktopEnvironment == DesktopEnvironment.KDE && state.kdeFull) 2.5 else 0.0) +
                    (if (state.java17) 0.3 else 0.0) +
                    (if (state.java21) 0.3 else 0.0) +
                    (if (state.telegram) 0.25 else 0.0) +
                    (if (state.browser) 0.3 else 0.0) +
                    (if (state.prismLauncher) 0.6 else 0.0)
                Text("Ориентировочно: ${"%.1f".format(estimate)} ГБ; фактический размер зависит от зеркала.")
            }
            5 -> {
                Text("Пользователь и пароли")
                OutlinedTextField(
                    value = usernameDraft,
                    onValueChange = { usernameDraft = it },
                    label = { Text("Имя пользователя") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = passwordDraft,
                    onValueChange = { passwordDraft = it },
                    label = { Text("Пароль Linux / sudo (не менее 8 символов)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = vncPasswordDraft,
                    onValueChange = { vncPasswordDraft = it },
                    label = { Text("Пароль VNC (6–8 ASCII-символов)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
            }
            6 -> {
                Text("Экран и управление")
                OutlinedTextField(
                    value = screenSize,
                    onValueChange = { screenSize = it },
                    label = { Text("Разрешение, например 1600x900") },
                    singleLine = true,
                )
                Text("Масштаб: $scaleDraft%")
                Slider(
                    value = scaleDraft.toFloat(),
                    onValueChange = { scaleDraft = it.toInt() },
                    valueRange = 50f..150f,
                    steps = 9,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onUpdate { it.copy(controlMode = "touchpad") } }) {
                        Text(if (state.controlMode == "touchpad") "✓ Тачпад" else "Тачпад")
                    }
                    OutlinedButton(onClick = { onUpdate { it.copy(controlMode = "direct") } }) {
                        Text(if (state.controlMode == "direct") "✓ Прямое касание" else "Прямое касание")
                    }
                }
            }
            7 -> {
                Text(if (state.installationComplete) "Установка завершена" else "Установка окружения")
                if (!charging) {
                    Text(
                        "Устройство не подключено к зарядке. Рекомендуется подключить питание перед продолжением.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(state.currentTask.ifBlank { "Готово к установке" })
                LinearProgressIndicator(
                    progress = { state.installProgress / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("${state.installProgress}%")
                if (state.installationComplete) {
                    Button(onClick = { onNext(draftState) }) { Text("Далее") }
                } else {
                    Button(onClick = onStartInstallation) {
                        Text(if (state.installationStarted) "Продолжить установку" else "Начать установку")
                    }
                }
                OutlinedButton(onClick = onShowLog) { Text("Показать журнал") }
            }
            8 -> {
                Text("Готово", style = MaterialTheme.typography.headlineSmall)
                val desktopName = if (state.desktopEnvironment == DesktopEnvironment.XFCE) {
                    "XFCE"
                } else {
                    "KDE Plasma"
                }
                Text("${state.distribution.replaceFirstChar { it.uppercase() }} и $desktopName установлены.")
                Button(onClick = onLaunchDesktop) { Text("Запустить рабочий стол") }
            }
        }

        if (step < 7) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (step > 0) OutlinedButton(onClick = { onPrevious(draftState) }) { Text("Назад") }
                else Text("")
                Button(onClick = { onNext(draftState) }) { Text("Далее") }
            }
        }
    }
    permissionError?.let { message ->
        AlertDialog(
            onDismissRequest = { permissionError = null },
            title = { Text("Настройки разрешений") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { permissionError = null }) { Text("Понятно") }
            },
        )
    }
}

@Composable
private fun permissionAction(title: String, granted: Boolean, action: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("$title: ${if (granted) "разрешено" else "не разрешено"}")
        OutlinedButton(onClick = action, enabled = !granted) {
            Text(if (granted) "Готово" else "Разрешить")
        }
    }
}

@Composable
private fun componentChoice(label: String, checked: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = { onClick() })
        Text(label, modifier = Modifier.padding(top = 12.dp))
    }
}

private fun launchSettings(
    launcher: androidx.activity.compose.ManagedActivityResultLauncher<Intent, androidx.activity.result.ActivityResult>,
    context: Context,
    action: String,
) {
    try {
        launcher.launch(
            Intent(action, Uri.parse("package:${context.packageName}")),
        )
    } catch (error: ActivityNotFoundException) {
        Log.e(TAG, "Permission settings are unavailable", error)
        throw IllegalStateException("Системный экран разрешений недоступен", error)
    }
}

private const val GIB = 1024L * 1024L * 1024L
private const val TAG = "SetupWizardScreen"
