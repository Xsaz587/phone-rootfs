package ru.prootonte

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object GraphicsDiagnostics {
    data class Report(
        val renderer: String?,
        val vendor: String?,
        val vulkanVersion: Int?,
        val vulkanLevel: Int?,
        val kgslAccessibleFromProot: Boolean?,
        val kgslCheckError: String?,
        val virglServerBundled: Boolean,
        val eglError: String?,
    )

    suspend fun inspect(
        context: Context,
        filesDir: File,
        nativeLibraryDir: String,
    ): Report = withContext(Dispatchers.IO) {
        val (vendor, renderer, eglError) = readGlInfo()
        val features = context.packageManager.systemAvailableFeatures
        val vulkanVersion = features.firstOrNull {
            it.name == VULKAN_VERSION_FEATURE
        }?.version
        val vulkanLevel = features.firstOrNull {
            it.name == VULKAN_LEVEL_FEATURE
        }?.version
        val (kgslAccessible, kgslError) = checkKgslFromProot(filesDir, nativeLibraryDir)
        Report(
            renderer = renderer,
            vendor = vendor,
            vulkanVersion = vulkanVersion,
            vulkanLevel = vulkanLevel,
            kgslAccessibleFromProot = kgslAccessible,
            kgslCheckError = kgslError,
            virglServerBundled = false,
            eglError = eglError,
        )
    }

    private fun readGlInfo(): Triple<String?, String?, String?> {
        var display = EGL14.EGL_NO_DISPLAY
        var surface = EGL14.EGL_NO_SURFACE
        var glContext = EGL14.EGL_NO_CONTEXT
        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) {
                "eglGetDisplay failed: 0x${EGL14.eglGetError().toString(16)}"
            }
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) {
                "eglInitialize failed: 0x${EGL14.eglGetError().toString(16)}"
            }
            val config = chooseConfig(display)
            surface = EGL14.eglCreatePbufferSurface(
                display,
                config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0,
            )
            check(surface != EGL14.EGL_NO_SURFACE) {
                "eglCreatePbufferSurface failed: 0x${EGL14.eglGetError().toString(16)}"
            }
            glContext = EGL14.eglCreateContext(
                display,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0,
            )
            check(glContext != EGL14.EGL_NO_CONTEXT) {
                "eglCreateContext failed: 0x${EGL14.eglGetError().toString(16)}"
            }
            check(EGL14.eglMakeCurrent(display, surface, surface, glContext)) {
                "eglMakeCurrent failed: 0x${EGL14.eglGetError().toString(16)}"
            }
            val vendor = GLES20.glGetString(GLES20.GL_VENDOR)
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER)
            Triple(vendor, renderer, null)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to query EGL/GLES renderer", error)
            Triple(null, null, error.message ?: error.javaClass.simpleName)
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (glContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, glContext)
                EGL14.eglTerminate(display)
            }
        }
    }

    private fun chooseConfig(display: android.opengl.EGLDisplay): EGLConfig {
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) &&
            count[0] > 0
        ) {
            "eglChooseConfig failed: 0x${EGL14.eglGetError().toString(16)}"
        }
        return checkNotNull(configs[0]) { "EGL did not return a compatible config" }
    }

    private fun checkKgslFromProot(
        filesDir: File,
        nativeLibraryDir: String,
    ): Pair<Boolean?, String?> {
        if (!RootfsInstaller.isInstalled(filesDir)) {
            return null to "Контейнер Linux ещё не установлен"
        }
        val process = try {
            ProotRunner.start(
                filesDir = filesDir,
                nativeLibraryDir = nativeLibraryDir,
                guestCommand = ProotRunner.bashCommand(
                    "-c",
                    "test -r /dev/kgsl-3d0 && test -w /dev/kgsl-3d0",
                ),
            )
        } catch (error: Exception) {
            Log.e(TAG, "Unable to check KGSL access in PRoot", error)
            return null to (error.message ?: error.javaClass.simpleName)
        }
        return try {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode == 0) true to null
            else false to if (output.isBlank()) null else output.takeLast(MAX_ERROR_LENGTH)
        } catch (error: Exception) {
            Log.e(TAG, "KGSL access check failed", error)
            null to (error.message ?: error.javaClass.simpleName)
        } finally {
            if (process.isAlive) process.destroy()
        }
    }

    const val MODE_SOFTWARE = "software"

    private const val TAG = "GraphicsDiagnostics"
    private const val VULKAN_VERSION_FEATURE = "android.hardware.vulkan.version"
    private const val VULKAN_LEVEL_FEATURE = "android.hardware.vulkan.level"
    private const val MAX_ERROR_LENGTH = 2_000
}
