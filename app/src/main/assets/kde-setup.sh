#!/usr/bin/env bash
set -Eeuo pipefail

progress() {
    printf 'DESKTOP_PROGRESS:%s:%s\n' "$1" "$2"
}

export DEBIAN_FRONTEND=noninteractive
export NEEDRESTART_MODE=a

LINUX_USERNAME="${LINUX_USERNAME:-linux}"
LINUX_PASSWORD="${LINUX_PASSWORD:-}"
DESKTOP_ENV="${DESKTOP_ENV:-kde}"
KDE_FULL="${KDE_FULL:-true}"

progress 2 "Подготовка менеджера пакетов"
install -d /etc/apt/preferences.d /etc/apt/keyrings
dpkg --configure -a
apt-get -f install -y
cat >/etc/apt/preferences.d/no-snapd <<'EOF'
Package: snapd
Pin: version *
Pin-Priority: -1
EOF

if dpkg-query -W -f='${db:Status-Status}' snapd 2>/dev/null | grep -qx installed; then
    apt-get purge -y snapd
fi

progress 8 "Обновление индексов пакетов"
apt-get update

if [[ "${INSTALL_BROWSER:-true}" == "true" ]] && grep -q '^ID=ubuntu' /etc/os-release; then
    progress 15 "Настройка Firefox ESR без snap"
    apt-get install -y ca-certificates debian-archive-keyring
    update-ca-certificates
    test -s /usr/share/keyrings/debian-archive-keyring.gpg
    cat >/etc/apt/sources.list.d/debian-firefox-esr.list <<'EOF'
deb [arch=arm64 signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] https://deb.debian.org/debian bookworm main
EOF
    cat >/etc/apt/preferences.d/debian-firefox-esr <<'EOF'
Package: *
Pin: release o=Debian
Pin-Priority: 50

Package: firefox-esr
Pin: release o=Debian
Pin-Priority: 700
EOF
    apt-get update
fi

install_telegram=true
if [[ "${INSTALL_TELEGRAM:-true}" == "true" ]] && grep -q '^ID=ubuntu' /etc/os-release; then
    install_telegram=false
    progress 20 "Telegram Desktop apt-пакет несовместим с Ubuntu ARM64; пропускаю"
fi

case "$DESKTOP_ENV" in
    kde)
        if [[ "$KDE_FULL" == "true" ]]; then
            desktop_packages=(kde-full)
        else
            desktop_packages=(kde-plasma-desktop)
        fi
        desktop_name="KDE Plasma"
        ;;
    xfce)
        desktop_packages=(xfce4 xfce4-terminal)
        desktop_name="XFCE"
        ;;
    *)
        printf 'Unsupported desktop environment: %s\n' "$DESKTOP_ENV" >&2
        exit 2
        ;;
esac
progress 22 "Установка $desktop_name, VNC, Java и графических пакетов"
packages=(
    "${desktop_packages[@]}"
    tigervnc-standalone-server
    tigervnc-common
    dbus-x11
    fonts-noto-core
    fonts-noto-ui-core
    fonts-noto-color-emoji
    pulseaudio
    pulseaudio-utils
    socat
    ca-certificates
    mesa-utils
    libgl1-mesa-dri
    locales
    sudo
)
if [[ "${INSTALL_JAVA17:-true}" == "true" ]]; then packages+=(openjdk-17-jre); fi
if [[ "${INSTALL_JAVA21:-true}" == "true" ]]; then packages+=(openjdk-21-jre); fi
if [[ "${INSTALL_BROWSER:-true}" == "true" ]]; then packages+=(firefox-esr); fi
if [[ "${INSTALL_TELEGRAM:-true}" == "true" && "$install_telegram" == "true" ]]; then
    packages+=(telegram-desktop)
fi
if [[ "${INSTALL_PRISM:-false}" == "true" ]]; then packages+=(wget); fi
apt-get -o Dpkg::Use-Pty=0 install -y --no-install-recommends \
    "${packages[@]}"

if [[ "${INSTALL_PRISM:-false}" == "true" ]]; then
    progress 81 "Загрузка PrismLauncher для ARM64"
    prism_appimage=/opt/PrismLauncher-aarch64.AppImage
    prism_url=https://github.com/PrismLauncher/PrismLauncher/releases/download/12.0.0/PrismLauncher-Linux-aarch64.AppImage
    prism_sha256=0a9e5abb2869155f76f9a54c272593816710d747ee2939c4384f63c5706b9a4d
    wget -O "$prism_appimage" "$prism_url"
    printf '%s  %s\n' "$prism_sha256" "$prism_appimage" | sha256sum -c -
    chmod 0755 "$prism_appimage"
    cat >/usr/local/bin/prismlauncher <<'EOF'
#!/bin/sh
exec /opt/PrismLauncher-aarch64.AppImage --appimage-extract-and-run "$@"
EOF
    chmod 0755 /usr/local/bin/prismlauncher
fi

progress 82 "Настройка VNC, Plasma и программного OpenGL"
install -d /root/.vnc /root/.config /root/.local/bin

install -m 0755 /root/.kde-stop-desktop.sh /usr/local/bin/stop-kde-desktop
if [[ "$DESKTOP_ENV" == "kde" ]]; then
    install -m 0755 /root/.kde-session-watchdog.sh /usr/local/bin/kde-session-watchdog
fi

if [[ "$DESKTOP_ENV" == "xfce" ]]; then
cat >/root/.vnc/xstartup <<'EOF'
#!/bin/sh
exec >>"$HOME/.vnc/session.log" 2>&1
unset SESSION_MANAGER
unset DBUS_SESSION_BUS_ADDRESS
export LIBGL_ALWAYS_SOFTWARE=1
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=XFCE
exec dbus-launch --exit-with-session startxfce4
EOF
else
cat >/root/.vnc/xstartup <<'EOF'
#!/bin/sh
exec >>"$HOME/.vnc/session.log" 2>&1
unset SESSION_MANAGER
unset DBUS_SESSION_BUS_ADDRESS
export LIBGL_ALWAYS_SOFTWARE=1
export MESA_GL_VERSION_OVERRIDE=4.5
export XDG_SESSION_TYPE=x11

mkdir -p "$HOME/.config"
printf '[Basic Settings]\nIndexing-Enabled=false\n' >"$HOME/.config/baloofilerc"

if command -v kwriteconfig6 >/dev/null 2>&1; then
    kwriteconfig6 --file kwinrc --group Compositing --key Enabled false
    kwriteconfig6 --file kwinrc --group KDE --key AnimationDurationFactor 0
elif command -v kwriteconfig5 >/dev/null 2>&1; then
    kwriteconfig5 --file kwinrc --group Compositing --key Enabled false
    kwriteconfig5 --file kwinrc --group KDE --key AnimationDurationFactor 0
fi

exec dbus-launch --exit-with-session /bin/bash /usr/local/bin/kde-session-watchdog
EOF
fi
chmod 0755 /root/.vnc/xstartup

install -m 0755 /root/.kde-start-desktop.sh /usr/local/bin/start-kde-desktop

cat >/usr/local/bin/select-java-17 <<'EOF'
#!/usr/bin/env bash
set -Eeuo pipefail
java_path="$(update-alternatives --list java | grep '/java-17-openjdk-arm64/bin/java$' | head -n1)"
test -n "$java_path"
update-alternatives --set java "$java_path"
EOF
chmod 0755 /usr/local/bin/select-java-17

cat >/usr/local/bin/select-java-21 <<'EOF'
#!/usr/bin/env bash
set -Eeuo pipefail
java_path="$(update-alternatives --list java | grep '/java-21-openjdk-arm64/bin/java$' | head -n1)"
test -n "$java_path"
update-alternatives --set java "$java_path"
EOF
chmod 0755 /usr/local/bin/select-java-21

if [[ "$LINUX_USERNAME" != "root" ]] && ! id "$LINUX_USERNAME" >/dev/null 2>&1; then
    useradd --create-home --shell /bin/bash "$LINUX_USERNAME"
fi
if [[ "$LINUX_USERNAME" != "root" ]]; then
    usermod -aG sudo "$LINUX_USERNAME"
    if [[ -n "$LINUX_PASSWORD" ]]; then
        printf '%s:%s\n' "$LINUX_USERNAME" "$LINUX_PASSWORD" | chpasswd
    fi
fi

install -d /root/.local/share
printf '%s desktop installation complete\n' "$desktop_name" \
    >"/root/.local/share/.$DESKTOP_ENV-desktop-installed"
progress 100 "$desktop_name и рабочий стол установлены"
