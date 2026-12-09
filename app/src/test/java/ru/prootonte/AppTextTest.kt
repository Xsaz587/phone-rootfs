package ru.prootonte

import org.junit.Assert.assertEquals
import org.junit.Test

class AppTextTest {
    @Test
    fun translatesEnglishUiAndKeepsRussianUiUnchanged() {
        assertEquals("Settings", localizedAppText("Настройки", "en"))
        assertEquals("Настройки", localizedAppText("Настройки", "ru"))
    }

    @Test
    fun translatesDynamicUiText() {
        assertEquals("Step 3 of 9", localizedAppText("Шаг 3 из 9", "en"))
        assertEquals("Ubuntu is installed", localizedAppText("Ubuntu установлена", "en"))
    }
}
