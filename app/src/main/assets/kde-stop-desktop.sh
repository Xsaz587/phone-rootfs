#!/bin/sh
set -eu

uid="$(id -u)"
processes="startplasma-x11 plasmashell kwin_x11 kactivitymanagerd dbus-daemon"

for process in $processes; do
    pkill -TERM -u "$uid" -x "$process" 2>/dev/null || true
done
sleep 2
for process in $processes; do
    pkill -KILL -u "$uid" -x "$process" 2>/dev/null || true
done

vnc_sessions="$(vncserver -list)"
case "$vnc_sessions" in
    *:1*) vncserver -kill :1 ;;
esac

rm -f /tmp/.X1-lock /tmp/.X11-unix/X1
