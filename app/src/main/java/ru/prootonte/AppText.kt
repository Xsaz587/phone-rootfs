package ru.prootonte

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text as MaterialText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextStyle

val LocalAppLanguage = staticCompositionLocalOf { "ru" }

@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontFamily: FontFamily? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    MaterialText(
        text = localizedAppText(text, LocalAppLanguage.current),
        modifier = modifier,
        color = color,
        fontFamily = fontFamily,
        style = style,
    )
}

internal fun localizedAppText(text: String, language: String): String {
    if (language != "en") return text
    translations[text]?.let { return it }
    Regex("^Шаг (\\d+) из 9$").matchEntire(text)?.let {
        return "Step ${it.groupValues[1]} of 9"
    }
    Regex("^Масштаб: (.+)%$").matchEntire(text)?.let {
        return "Scale: ${it.groupValues[1]}%"
    }
    Regex("^Скорость (.+)%$").matchEntire(text)?.let {
        return "Speed: ${it.groupValues[1]}%"
    }
    Regex("^Свободно: (.+) ГБ \\(рекомендуется не менее 12 ГБ\\)$").matchEntire(text)?.let {
        return "Free storage: ${it.groupValues[1]} GB (at least 12 GB recommended)"
    }
    Regex("^Ориентировочно: (.+) ГБ; фактический размер зависит от зеркала\\.$")
        .matchEntire(text)?.let {
            return "Estimated size: ${it.groupValues[1]} GB; actual size depends on the mirror."
        }
    Regex("^([A-Za-z]+) и (KDE Plasma|XFCE) установлены\\.$").matchEntire(text)?.let {
        return "${it.groupValues[1]} and ${it.groupValues[2]} are installed."
    }
    Regex("^Дистрибутив: (.+)\\. Компоненты: (.+)$").matchEntire(text)?.let {
        return "Distribution: ${it.groupValues[1]}. Components: ${it.groupValues[2]}"
    }
    Regex("^Рабочий стол · (.+)$").matchEntire(text)?.let {
        return "Desktop · ${localizedAppText(it.groupValues[1], language)}"
    }
    Regex("^Загрузка Debian: слой (\\d+)/(\\d+)$").matchEntire(text)?.let {
        return "Downloading Debian: layer ${it.groupValues[1]}/${it.groupValues[2]}"
    }
    Regex("^Распаковка Debian: слой (\\d+)/(\\d+)$").matchEntire(text)?.let {
        return "Extracting Debian: layer ${it.groupValues[1]}/${it.groupValues[2]}"
    }
    Regex("^ОЗУ: (.+) ГБ$").matchEntire(text)?.let {
        return "RAM: ${it.groupValues[1]} GB"
    }
    Regex("^Ошибка диагностики: (.+)$").matchEntire(text)?.let {
        return "Diagnostics error: ${it.groupValues[1]}"
    }
    Regex("^Не удалось экспортировать диагностику: (.+)$").matchEntire(text)?.let {
        return "Could not export diagnostics: ${it.groupValues[1]}"
    }
    Regex("^Ошибка установки (KDE Plasma|XFCE): (.+)$").matchEntire(text)?.let {
        return "Could not install ${it.groupValues[1]}: ${it.groupValues[2]}"
    }
    Regex("^Ошибка установки: (.+)$").matchEntire(text)?.let {
        return "Installation failed: ${it.groupValues[1]}"
    }
    Regex("^Загрузка (Ubuntu|Debian): слой (\\d+)/(\\d+)$").matchEntire(text)?.let {
        return "Downloading ${it.groupValues[1]}: layer ${it.groupValues[2]}/${it.groupValues[3]}"
    }
    Regex("^Сброс и перезапуск").matchEntire(text)?.let {
        return "Reset and restart"
    }
    Regex("^Подготовка загрузки (.+) ARM64$").matchEntire(text)?.let {
        return "Preparing ${it.groupValues[1]} ARM64 download"
    }
    Regex("^Подготовка установки (.+)$").matchEntire(text)?.let {
        return "Preparing ${it.groupValues[1]} installation"
    }
    Regex("^(.+) установлена$").matchEntire(text)?.let {
        return "${it.groupValues[1]} is installed"
    }
    Regex("^Контейнер восстановлен: (.+)$").matchEntire(text)?.let {
        return "Container restored: ${it.groupValues[1]}"
    }
    Regex("^Выполняется: (.+)$").matchEntire(text)?.let {
        return "Running: ${it.groupValues[1]}"
    }
    Regex("^Ошибка фоновой операции: (.+)$").matchEntire(text)?.let {
        return "Background operation failed: ${it.groupValues[1]}"
    }
    Regex("^Ошибка первичной настройки: (.+)$").matchEntire(text)?.let {
        return "Initial setup failed: ${it.groupValues[1]}"
    }
    Regex("^Ошибка команды: (.+)$").matchEntire(text)?.let {
        return "Command failed: ${it.groupValues[1]}"
    }
    Regex("^Не удалось запустить VNC: (.+)$").matchEntire(text)?.let {
        return "Could not start VNC: ${it.groupValues[1]}"
    }
    Regex("^Не удалось остановить VNC: (.+)$").matchEntire(text)?.let {
        return "Could not stop VNC: ${it.groupValues[1]}"
    }
    Regex("^Не удалось сбросить Plasma: (.+)$").matchEntire(text)?.let {
        return "Could not reset Plasma: ${it.groupValues[1]}"
    }
    Regex("^Максимум процессов контейнера: (.+)$").matchEntire(text)?.let {
        return "Maximum container processes: ${it.groupValues[1]}"
    }
    Regex("^Лимит памяти контейнера \\(RSS\\): (.+) МБ$").matchEntire(text)?.let {
        return "Container memory limit (RSS): ${it.groupValues[1]} MB"
    }
    Regex("^Приоритет nice: (.+) \\(меньше — выше\\)$").matchEntire(text)?.let {
        return "Nice priority: ${it.groupValues[1]} (lower is higher)"
    }
    Regex("^Контейнер работает$").matchEntire(text)?.let { return "Container is running" }
    Regex("^Ошибка: (.+)$").matchEntire(text)?.let { return "Error: ${it.groupValues[1]}" }
    Regex("^✓ (.+)$").matchEntire(text)?.let {
        return "✓ ${localizedAppText(it.groupValues[1], language)}"
    }
    return text
}

private val translations = mapOf(
    "Первоначальная настройка" to "Initial setup",
    "Язык интерфейса" to "Interface language",
    "Русский" to "Russian",
    "✓ Русский" to "✓ Russian",
    "English" to "English",
    "Разрешения и фон" to "Permissions and background activity",
    "Интернет: доступ предоставлен автоматически и нужен для загрузки rootfs и пакетов." to
        "Internet access is granted automatically and is required to download the root filesystem and packages.",
    "Настройки приложения открылись автоматически. Включите доступные разрешения и вернитесь сюда." to
        "App settings opened automatically. Enable the available permissions, then return here.",
    "Уведомления" to "Notifications",
    "Доступ ко всем файлам" to "Access to all files",
    "Исключение из оптимизации батареи" to "Exclude from battery optimization",
    "Кнопки ниже открывают специальные системные настройки файлов и батареи." to
        "The buttons below open the relevant system settings for file access and battery use.",
    "Проверка устройства" to "Device check",
    "поддерживается" to "supported",
    "нужна ARM64" to "ARM64 required",
    "не удалось определить" to "could not be determined",
    "Внимание: устройство может не справиться с KDE или установкой пакетов." to
        "Warning: this device may not handle KDE or package installation reliably.",
    "Не удалось проверить свободное место. Проверьте хранилище вручную." to
        "Could not check free storage. Please check it manually.",
    "Во время установки рекомендуется подключить зарядное устройство." to
        "Connect the charger before installing.",
    "Дистрибутив" to "Distribution",
    "ARM64 rootfs будет загружен и распакован в каталог приложения." to
        "The ARM64 root filesystem will be downloaded and extracted into app storage.",
    "Смена дистрибутива заменит текущий rootfs." to
        "Changing the distribution replaces the current root filesystem.",
    "Компоненты и примерный размер" to "Desktop and optional components",
    "Рабочая среда" to "Desktop environment",
    "✓ Ubuntu 24.04" to "✓ Ubuntu 24.04",
    "✓ Debian 12" to "✓ Debian 12",
    "✓ Тачпад" to "✓ Touchpad",
    "✓ Прямое касание" to "✓ Direct touch",
    "KDE Plasma — полный (~5 ГБ)" to "KDE Plasma — full (~5 GB)",
    "KDE Plasma — минимум (~2,5 ГБ)" to "KDE Plasma — minimal (~2.5 GB)",
    "XFCE — лёгкий рабочий стол" to "XFCE — lightweight desktop",
    "Java 17 (~300 МБ)" to "Java 17 (~300 MB)",
    "Java 21 (~300 МБ)" to "Java 21 (~300 MB)",
    "Telegram (~250 МБ)" to "Telegram (~250 MB)",
    "Firefox ESR (~300 МБ)" to "Firefox ESR (~300 MB)",
    "PrismLauncher (из репозитория, размер зависит от зависимостей)" to
        "PrismLauncher (from the repository; size depends on dependencies)",
    "Пользователь и пароли" to "User and passwords",
    "Имя пользователя" to "Username",
    "Пароль Linux / sudo (не менее 8 символов)" to "Linux / sudo password (at least 8 characters)",
    "Пароль VNC (6–8 ASCII-символов)" to "VNC password (6–8 ASCII characters)",
    "Экран и управление" to "Display and input",
    "Разрешение, например 1600x900" to "Resolution, for example 1600x900",
    "Тачпад" to "Touchpad",
    "Прямое касание" to "Direct touch",
    "Установка завершена" to "Installation complete",
    "Установка окружения" to "Installing the environment",
    "Готово к установке" to "Ready to install",
    "Начать установку" to "Start installation",
    "Продолжить установку" to "Resume installation",
    "Показать журнал" to "Show log",
    "Готово" to "Done",
    "Запустить рабочий стол" to "Start desktop",
    "Назад" to "Back",
    "Далее" to "Next",
    "Проверка данных" to "Check your details",
    "Понятно" to "OK",
    "Журнал установки" to "Installation log",
    "Журнал пока пуст." to "The log is empty.",
    "Заменить установленный Linux?" to "Replace the installed Linux environment?",
    "Для смены дистрибутива существующий rootfs будет заменён. Сохраните нужные данные перед продолжением." to
        "Changing the distribution replaces the current root filesystem. Back up any files you need first.",
    "Продолжить" to "Continue",
    "Отмена" to "Cancel",
    "Настройки разрешений" to "Permission settings",
    "разрешено" to "granted",
    "не разрешено" to "not granted",
    "Разрешить" to "Allow",
    "Linux Container" to "Linux Container",
    "Окружение не установлено" to "Environment is not installed",
    "Запуск Linux…" to "Starting Linux…",
    "Запуск фонового контейнера" to "Starting the background container",
    "Запуск фонового контейнера…" to "Starting the background container…",
    "Контейнер работает" to "Container is running",
    "Запустить Linux" to "Start Linux",
    "Остановить Linux" to "Stop Linux",
    "Повторить apt update" to "Retry apt update",
    "Разрешения" to "Permissions",
    "Переустановка" to "Reinstall",
    "Настройки и обслуживание" to "Settings and maintenance",
    "Экспорт диагностики" to "Export diagnostics",
    "Установка KDE…" to "Installing KDE…",
    "Установка XFCE…" to "Installing XFCE…",
    "Установить KDE Plasma" to "Install KDE Plasma",
    "Установить XFCE" to "Install XFCE",
    "KDE Plasma установлена" to "KDE Plasma is installed",
    "XFCE установлена" to "XFCE is installed",
    "Открыть рабочий стол" to "Open desktop",
    "Остановить рабочий стол" to "Stop desktop",
    "Пароль VNC" to "VNC password",
    "Повторить установку" to "Retry installation",
    "Терминал готов" to "Terminal ready",
    "Графика" to "Graphics",
    "Программная (llvmpipe)" to "Software rendering (llvmpipe)",
    "Определение GPU…" to "Detecting GPU…",
    "Диагностика ещё не выполнена" to "Diagnostics have not been run",
    "Команда Linux" to "Linux command",
    "Выполнить" to "Run",
    "Проверить графику" to "Check graphics",
    "Сбросить рабочий стол Plasma" to "Reset Plasma desktop",
    "Изменить дистрибутив и компоненты в мастере" to "Change distribution and components",
    "Разрешение рабочего стола" to "Desktop resolution",
    "Ширина x высота" to "Width x height",
    "Сохранить настройки экрана" to "Save display settings",
    "Тёмная тема" to "Dark theme",
    "Лимиты для новых PRoot-сессий" to "Limits for new PRoot sessions",
    "Сохранить лимиты" to "Save limits",
    "Создать резервную копию" to "Create backup",
    "Восстановить из tar.gz" to "Restore from tar.gz",
    "Очистить кэш APT" to "Clear APT cache",
    "Phantom Process Killer" to "Phantom Process Killer",
    "О приложении и ограничениях Android" to "About and Android limitations",
    "Сбросить контейнер" to "Reset container",
    "Закрыть" to "Close",
    "Сбросить контейнер?" to "Reset the container?",
    "Сбросить" to "Reset",
    "Сбросить рабочий стол Plasma?" to "Reset the Plasma desktop?",
    "Сбросить и перезапустить" to "Reset and restart",
    "Ограничения фоновых процессов Android" to "Android background process limits",
    "Исключить из оптимизации батареи" to "Exclude from battery optimization",
    "Автозапуск и фоновая активность" to "Autostart and background activity",
    "Открыть настройки приложения" to "Open app settings",
    "Скопировать команду" to "Copy command",
    "Рабочий стол не запустился" to "The desktop did not start",
    "Уведомления разрешены" to "Notifications allowed",
    "Уведомления не разрешены" to "Notifications not allowed",
    "Рабочий стол запущен" to "Desktop started",
    "Рабочий стол остановлен" to "Desktop stopped",
    "Создание резервной копии" to "Creating backup",
    "Резервная копия создана" to "Backup created",
    "Восстановление контейнера" to "Restoring container",
    "Контейнер сброшен" to "Container reset",
    "Настройки разрешений обновлены" to "Permission settings updated",
    "Первичная настройка не завершена; повторите apt update" to
        "Initial setup is incomplete; retry apt update",
    "Сброс конфигурации Plasma" to "Resetting Plasma configuration",
    "Лимиты сохранены; новые сессии запустятся с ними" to
        "Limits saved; new sessions will use them",
    "Настройки экрана сохранены" to "Display settings saved",
    "Диагностика графики обновлена" to "Graphics diagnostics updated",
    "Занято контейнером: подсчёт…" to "Container storage: calculating…",
    "Интернет" to "Internet",
    "Открыть настройки" to "Open settings",
    "Позже" to "Later",
    "Сохранить" to "Save",
    "Пароль рабочего стола" to "Desktop password",
    "Архив не шифруется; храните его в безопасном месте." to
        "The archive is not encrypted; store it somewhere safe.",
    "Остановите контейнер для резервного копирования или восстановления." to
        "Stop the container before backing up or restoring.",
    "Пароль VNC: 6–8 печатных ASCII-символов." to "VNC password: 6–8 printable ASCII characters.",
    "Настройки" to "Settings",
    "Клавиши" to "Keys",
    "Свернуть" to "Minimize",
    "Показать клавиатуру" to "Show keyboard",
    "Скрыть клавиатуру" to "Hide keyboard",
    "Остановить" to "Stop",
    "Инвертировать прокрутку" to "Invert scrolling",
    "Текст для Linux" to "Text to send to Linux",
    "Пауза кадров" to "Frame update paused",
)
