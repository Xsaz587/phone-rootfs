package ru.prootonte

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.util.Base64

private val Context.setupWizardDataStore by preferencesDataStore(name = "setup_wizard")

object DesktopEnvironment {
    const val KDE = "kde"
    const val XFCE = "xfce"
}

data class SetupWizardState(
    val completed: Boolean = false,
    val step: Int = 0,
    val language: String = "ru",
    val distribution: String = "ubuntu",
    val desktopEnvironment: String = DesktopEnvironment.KDE,
    val kdeFull: Boolean = true,
    val java17: Boolean = true,
    val java21: Boolean = true,
    val telegram: Boolean = true,
    val browser: Boolean = true,
    val prismLauncher: Boolean = false,
    val username: String = "linux",
    val password: String = "",
    val vncPassword: String = "",
    val resolution: String = "1600x900",
    val scale: Int = 100,
    val controlMode: String = "touchpad",
    val cursorSpeedPercent: Int = 100,
    val invertScroll: Boolean = false,
    val maxProcesses: Int = 256,
    val ramLimitMb: Int = 2048,
    val cpuNice: Int = 0,
    val graphicsMode: String = GraphicsDiagnostics.MODE_SOFTWARE,
    val darkTheme: Boolean = false,
    val installationStarted: Boolean = false,
    val installationComplete: Boolean = false,
    val installProgress: Int = 0,
    val currentTask: String = "",
    val installLog: String = "",
)

class SetupWizardRepository(context: Context) {
    private val store = context.setupWizardDataStore

    val state: Flow<SetupWizardState> = store.data.map(::readState)

    suspend fun update(transform: (SetupWizardState) -> SetupWizardState) {
        store.edit { preferences ->
            writeState(preferences, transform(readState(preferences)))
        }
    }

    private fun readState(preferences: Preferences) = SetupWizardState(
        completed = preferences[COMPLETED] ?: false,
        step = (preferences[STEP] ?: 0).coerceIn(0, LAST_STEP),
        language = preferences[LANGUAGE] ?: "ru",
        distribution = preferences[DISTRIBUTION] ?: "ubuntu",
        desktopEnvironment = preferences[DESKTOP_ENVIRONMENT]
            ?.takeIf { it == DesktopEnvironment.KDE || it == DesktopEnvironment.XFCE }
            ?: DesktopEnvironment.KDE,
        kdeFull = preferences[KDE_FULL] ?: true,
        java17 = preferences[JAVA_17] ?: true,
        java21 = preferences[JAVA_21] ?: true,
        telegram = preferences[TELEGRAM] ?: true,
        browser = preferences[BROWSER] ?: true,
        prismLauncher = preferences[PRISM_LAUNCHER] ?: false,
        username = preferences[USERNAME] ?: "linux",
        password = preferences[PASSWORD]?.let(WizardSecretStorage::decrypt).orEmpty(),
        vncPassword = preferences[VNC_PASSWORD]?.let(WizardSecretStorage::decrypt).orEmpty(),
        resolution = preferences[RESOLUTION] ?: "1600x900",
        scale = preferences[SCALE] ?: 100,
        controlMode = preferences[CONTROL_MODE] ?: "touchpad",
        cursorSpeedPercent = (preferences[CURSOR_SPEED] ?: 100).coerceIn(25, 300),
        invertScroll = preferences[INVERT_SCROLL] ?: false,
        maxProcesses = (preferences[MAX_PROCESSES] ?: 256).coerceIn(64, 1024),
        ramLimitMb = (preferences[RAM_LIMIT_MB] ?: 2048).coerceIn(512, 8192),
        cpuNice = (preferences[CPU_NICE] ?: 0).coerceIn(0, 19),
        graphicsMode = GraphicsDiagnostics.MODE_SOFTWARE,
        darkTheme = preferences[DARK_THEME] ?: false,
        installationStarted = preferences[INSTALLATION_STARTED] ?: false,
        installationComplete = preferences[INSTALLATION_COMPLETE] ?: false,
        installProgress = (preferences[INSTALL_PROGRESS] ?: 0).coerceIn(0, 100),
        currentTask = preferences[CURRENT_TASK] ?: "",
        installLog = preferences[INSTALL_LOG] ?: "",
    )

    private fun writeState(preferences: androidx.datastore.preferences.core.MutablePreferences, state: SetupWizardState) {
        preferences[COMPLETED] = state.completed
        preferences[STEP] = state.step.coerceIn(0, LAST_STEP)
        preferences[LANGUAGE] = state.language
        preferences[DISTRIBUTION] = state.distribution
        preferences[DESKTOP_ENVIRONMENT] = state.desktopEnvironment
        preferences[KDE_FULL] = state.kdeFull
        preferences[JAVA_17] = state.java17
        preferences[JAVA_21] = state.java21
        preferences[TELEGRAM] = state.telegram
        preferences[BROWSER] = state.browser
        preferences[PRISM_LAUNCHER] = state.prismLauncher
        preferences[USERNAME] = state.username
        preferences[PASSWORD] = WizardSecretStorage.encrypt(state.password)
        preferences[VNC_PASSWORD] = WizardSecretStorage.encrypt(state.vncPassword)
        preferences[RESOLUTION] = state.resolution
        preferences[SCALE] = state.scale
        preferences[CONTROL_MODE] = state.controlMode
        preferences[CURSOR_SPEED] = state.cursorSpeedPercent.coerceIn(25, 300)
        preferences[INVERT_SCROLL] = state.invertScroll
        preferences[MAX_PROCESSES] = state.maxProcesses.coerceIn(64, 1024)
        preferences[RAM_LIMIT_MB] = state.ramLimitMb.coerceIn(512, 8192)
        preferences[CPU_NICE] = state.cpuNice.coerceIn(0, 19)
        preferences[GRAPHICS_MODE] = state.graphicsMode
        preferences[DARK_THEME] = state.darkTheme
        preferences[INSTALLATION_STARTED] = state.installationStarted
        preferences[INSTALLATION_COMPLETE] = state.installationComplete
        preferences[INSTALL_PROGRESS] = state.installProgress.coerceIn(0, 100)
        preferences[CURRENT_TASK] = state.currentTask
        preferences[INSTALL_LOG] = state.installLog.takeLast(MAX_LOG_CHARS)
    }

    private object WizardSecretStorage {
        private const val KEY_ALIAS = "setup-wizard-secrets"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        fun encrypt(value: String): String {
            if (value.isEmpty()) return ""
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            return Base64.encodeToString(payload, Base64.NO_WRAP)
        }

        fun decrypt(value: String): String {
            if (value.isEmpty()) return ""
            val payload = Base64.decode(value, Base64.NO_WRAP)
            check(payload.size > GCM_IV_LENGTH) { "Повреждены сохранённые данные мастера" }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, payload, 0, GCM_IV_LENGTH),
            )
            return cipher.doFinal(payload, GCM_IV_LENGTH, payload.size - GCM_IV_LENGTH)
                .toString(Charsets.UTF_8)
        }

        private fun secretKey(): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generator.generateKey()
        }

        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_LENGTH_BITS = 128
    }

    private companion object {
        const val LAST_STEP = 8
        const val MAX_LOG_CHARS = 16_000
        val COMPLETED = booleanPreferencesKey("completed")
        val STEP = intPreferencesKey("step")
        val LANGUAGE = stringPreferencesKey("language")
        val DISTRIBUTION = stringPreferencesKey("distribution")
        val DESKTOP_ENVIRONMENT = stringPreferencesKey("desktop_environment")
        val KDE_FULL = booleanPreferencesKey("kde_full")
        val JAVA_17 = booleanPreferencesKey("java_17")
        val JAVA_21 = booleanPreferencesKey("java_21")
        val TELEGRAM = booleanPreferencesKey("telegram")
        val BROWSER = booleanPreferencesKey("browser")
        val PRISM_LAUNCHER = booleanPreferencesKey("prism_launcher")
        val USERNAME = stringPreferencesKey("username")
        val PASSWORD = stringPreferencesKey("password")
        val VNC_PASSWORD = stringPreferencesKey("vnc_password")
        val RESOLUTION = stringPreferencesKey("resolution")
        val SCALE = intPreferencesKey("scale")
        val CONTROL_MODE = stringPreferencesKey("control_mode")
        val CURSOR_SPEED = intPreferencesKey("cursor_speed_percent")
        val INVERT_SCROLL = booleanPreferencesKey("invert_scroll")
        val MAX_PROCESSES = intPreferencesKey("max_processes")
        val RAM_LIMIT_MB = intPreferencesKey("ram_limit_mb")
        val CPU_NICE = intPreferencesKey("cpu_nice")
        val GRAPHICS_MODE = stringPreferencesKey("graphics_mode")
        val DARK_THEME = booleanPreferencesKey("dark_theme")
        val INSTALLATION_STARTED = booleanPreferencesKey("installation_started")
        val INSTALLATION_COMPLETE = booleanPreferencesKey("installation_complete")
        val INSTALL_PROGRESS = intPreferencesKey("install_progress")
        val CURRENT_TASK = stringPreferencesKey("current_task")
        val INSTALL_LOG = stringPreferencesKey("install_log")
    }
}
