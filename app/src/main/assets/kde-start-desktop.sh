#!/bin/sh
set -eu
unset PULSE_SERVER
unset VNC_TEST_XTERM
export LIBGL_ALWAYS_SOFTWARE=1
export MESA_GL_VERSION_OVERRIDE=4.5
install -d -m 0700 /run/user/$(id -u)
export XDG_RUNTIME_DIR="/run/user/$(id -u)"

/usr/local/bin/stop-kde-desktop

host_name="$(hostname)"
if ! grep -Fq " $host_name" /etc/hosts; then
    printf '127.0.1.1 %s\n' "$host_name" >>/etc/hosts
fi

audio_ready=false
if pgrep -u "$(id -u)" -x pulseaudio >/dev/null ||
    pulseaudio --start --exit-idle-time=-1; then
    audio_ready=true
else
    printf '%s\n' "Audio unavailable: PulseAudio did not start in this PRoot session" >&2
fi

if [ "$audio_ready" = "true" ]; then
    if ! pactl list short modules | grep -q module-native-protocol-tcp; then
        if ! pactl load-module module-native-protocol-tcp port=4713 listen=127.0.0.1 auth-anonymous=1; then
            printf '%s\n' "Audio unavailable: TCP protocol module failed" >&2
            audio_ready=false
        fi
    fi
fi

if [ "$audio_ready" = "true" ]; then
    if ! pactl list short sinks | grep -q android_output; then
        if ! pactl load-module module-null-sink sink_name=android_output sink_properties=device.description=AndroidAudio; then
            printf '%s\n' "Audio unavailable: null sink creation failed" >&2
            audio_ready=false
        fi
    fi
fi

if [ "$audio_ready" = "true" ]; then
    if ! pactl set-default-sink android_output; then
        printf '%s\n' "Audio unavailable: could not select the Android audio sink" >&2
        audio_ready=false
    fi
fi

if [ "$audio_ready" = "true" ]; then
    if ! pgrep -u "$(id -u)" -x parec >/dev/null; then
        (parec --raw --rate=44100 --format=s16le --channels=2 --device=android_output.monitor \
            | socat - TCP:127.0.0.1:4714) >/dev/null 2>&1 &
    fi
    export PULSE_SERVER=tcp:127.0.0.1:4713
else
    unset PULSE_SERVER
fi

if [ -s /root/.vnc/passwd ]; then
    vncserver :1 -localhost yes -geometry "${KDE_VNC_GEOMETRY:-1600x900}" \
        -depth 24 -SecurityTypes VncAuth -PasswordFile /root/.vnc/passwd
else
    vncserver :1 -localhost yes -geometry "${KDE_VNC_GEOMETRY:-1600x900}" \
        -depth 24 -SecurityTypes None
fi

touch /root/.vnc/session.log
