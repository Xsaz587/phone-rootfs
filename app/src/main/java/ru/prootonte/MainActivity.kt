package ru.prootonte

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import android.content.Intent
import android.widget.Toast
import android.util.Log
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val repository = remember { SetupWizardRepository(applicationContext) }
            val setupState by repository.state.collectAsState(initial = null)
            val scope = rememberCoroutineScope {
                CoroutineExceptionHandler { _, error ->
                    if (error !is CancellationException) {
                        Log.e(TAG, "Uncaught activity coroutine failure", error)
                        Toast.makeText(
                            this@MainActivity,
                            "Ошибка фоновой операции: " +
                                (error.message ?: error.javaClass.simpleName),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            var launchDesktopAfterSetup by remember { mutableStateOf(false) }
            var splashVisible by remember { mutableStateOf(true) }
            LaunchedEffect(Unit) {
                delay(120)
                splashVisible = false
            }
            val splashProgress by animateFloatAsState(
                targetValue = if (splashVisible) 0f else 1f,
                animationSpec = tween(durationMillis = 950),
                label = "logo-splash",
            )
            CompositionLocalProvider(LocalAppLanguage provides (setupState?.language ?: "ru")) {
                MaterialTheme(
                    colorScheme = if (setupState?.darkTheme == true) {
                        darkColorScheme()
                    } else {
                        lightColorScheme()
                    },
                ) {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) {
                            val state = setupState
                            if (state == null) {
                                CircularProgressIndicator()
                            } else if (!state.completed) {
                                SetupWizardScreen(
                                    filesDir = filesDir,
                                    repository = repository,
                                    onLaunchDesktop = {
                                        scope.launch {
                                            try {
                                                repository.update {
                                                    it.copy(completed = true, step = 8)
                                                }
                                                startForegroundService(
                                                    Intent(
                                                        this@MainActivity,
                                                        LinuxContainerService::class.java,
                                                    ),
                                                )
                                                launchDesktopAfterSetup = true
                                            } catch (error: Exception) {
                                                Log.e(TAG, "Failed to start desktop after setup", error)
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "Не удалось запустить рабочий стол: ${error.message}",
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }
                                    },
                                )
                            } else {
                                LinuxHomeScreen(
                                    filesDir = filesDir,
                                    nativeLibraryDir = applicationInfo.nativeLibraryDir,
                                    autoStartDesktop = launchDesktopAfterSetup,
                                    resolution = state.resolution,
                                    scale = state.scale,
                                    distribution = state.distribution,
                                    desktopEnvironment = state.desktopEnvironment,
                                    language = state.language,
                                    onLanguageChange = { language ->
                                        scope.launch {
                                            repository.update { it.copy(language = language) }
                                        }
                                    },
                                    componentSummary = buildList {
                                        add(
                                            when (state.desktopEnvironment) {
                                                DesktopEnvironment.XFCE -> "XFCE"
                                                else -> if (state.kdeFull) "KDE full" else "KDE minimum"
                                            },
                                        )
                                        if (state.java17) add("Java 17")
                                        if (state.java21) add("Java 21")
                                        if (state.telegram) add("Telegram")
                                        if (state.browser) add("Firefox ESR")
                                        if (state.prismLauncher) add("PrismLauncher")
                                    }.joinToString(),
                                    controlMode = state.controlMode,
                                    cursorSpeedPercent = state.cursorSpeedPercent,
                                    invertScroll = state.invertScroll,
                                    resourceLimits = ContainerResourceLimits(
                                        state.maxProcesses,
                                        state.ramLimitMb,
                                        state.cpuNice,
                                    ),
                                    darkTheme = state.darkTheme,
                                    graphicsMode = state.graphicsMode,
                                    onGraphicsModeChange = { mode ->
                                        scope.launch {
                                            repository.update { it.copy(graphicsMode = mode) }
                                        }
                                    },
                                    onResourceSettingsChange = { processes, ram, nice ->
                                        scope.launch {
                                            repository.update {
                                                it.copy(
                                                    maxProcesses = processes,
                                                    ramLimitMb = ram,
                                                    cpuNice = nice,
                                                )
                                            }
                                        }
                                    },
                                    onDarkThemeChange = { enabled ->
                                        scope.launch { repository.update { it.copy(darkTheme = enabled) } }
                                    },
                                    onDisplaySettingsChange = { screenResolution, screenScale ->
                                        scope.launch {
                                            repository.update {
                                                it.copy(resolution = screenResolution, scale = screenScale)
                                            }
                                        }
                                    },
                                    onResetContainer = {
                                        launchDesktopAfterSetup = false
                                        scope.launch {
                                            repository.update {
                                                it.copy(
                                                    completed = false,
                                                    step = 0,
                                                    installationStarted = false,
                                                    installationComplete = false,
                                                    installProgress = 0,
                                                    currentTask = "",
                                                )
                                            }
                                        }
                                    },
                                    onRestoredDistribution = { restoredDistribution ->
                                        scope.launch {
                                            repository.update {
                                                it.copy(distribution = restoredDistribution)
                                            }
                                        }
                                    },
                                    onInputSettingsChange = { mode, speed, invert ->
                                        scope.launch {
                                            repository.update {
                                                it.copy(
                                                    controlMode = mode,
                                                    cursorSpeedPercent = speed,
                                                    invertScroll = invert,
                                                )
                                            }
                                        }
                                    },
                                    configuredVncPassword = state.vncPassword,
                                    onVncPasswordChange = { password ->
                                        scope.launch {
                                            repository.update { it.copy(vncPassword = password) }
                                        }
                                    },
                                    onReinstall = {
                                        launchDesktopAfterSetup = false
                                        scope.launch {
                                            repository.update {
                                                it.copy(
                                                    completed = false,
                                                    step = 0,
                                                    installationStarted = false,
                                                    installationComplete = false,
                                                    installProgress = 0,
                                                    currentTask = "",
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                            if (splashProgress < 1f) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        painter = painterResource(R.drawable.app_logo),
                                        contentDescription = "Linux Container",
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier
                                            .size(184.dp)
                                            .graphicsLayer {
                                                val scale = 0.8f + splashProgress * 3.2f
                                                scaleX = scale
                                                scaleY = scale
                                                alpha = 1f - splashProgress
                                            },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
