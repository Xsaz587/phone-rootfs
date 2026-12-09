#!/usr/bin/env bash
# Supervisor for the Plasma session inside the VNC X display (started by ~/.vnc/xstartup).
# Goals: never run two plasmashell/kwin at once (that causes flicker), render Qt Quick
# in software, guarantee a panel exists, and leave useful diagnostics.
set -Euo pipefail

VNC_DIR=/root/.vnc
SESSION_LOG="$VNC_DIR/session.log"
SHELL_LOG="$VNC_DIR/plasmashell.log"
DIAG_FILE="$VNC_DIR/plasma-diagnostics.txt"
APPLETS_RC=/root/.config/plasma-org.kde.plasma.desktop-appletsrc
GRACE_SECONDS=100          # startplasma-x11 gets this long to bring everything up itself
MAX_SHELL_STARTS=3
MAX_KWIN_STARTS=3
SHELL_STABLE_SECONDS=25    # plasmashell must live this long before we judge the panel

log() { printf '[watchdog %s] %s\n' "$(date +%T)" "$*" >>"$SESSION_LOG"; }

# --- Environment: software rendering for Qt Quick, no GL surprises ---------------
# Xvnc has no DRI, so plasmashell must not try to open a GPU/GLX scene graph.
unset MESA_GL_VERSION_OVERRIDE
export QT_QUICK_BACKEND=software
export QT_XCB_GL_INTEGRATION=none
export QSG_RENDER_LOOP=basic
export KDE_FULL_SESSION=true
export XDG_CURRENT_DESKTOP=KDE
export XDG_SESSION_TYPE=x11

# Plasma sources these scripts itself, so every component it launches gets the same env.
install -d /root/.config/plasma-workspace/env
cat >/root/.config/plasma-workspace/env/10-software-render.sh <<'ENVEOF'
export QT_QUICK_BACKEND=software
export QT_XCB_GL_INTEGRATION=none
export QSG_RENDER_LOOP=basic
ENVEOF

# --- Helpers ------------------------------------------------------------------
pid_of() { pgrep -u "$(id -u)" -x "$1" | head -n1; }

plasma_eval() {
    local script="$1" tool
    for tool in qdbus qdbus-qt5 qdbus6 qdbus-qt6; do
        if command -v "$tool" >/dev/null 2>&1; then
            "$tool" org.kde.plasmashell /PlasmaShell org.kde.PlasmaShell.evaluateScript "$script" \
                >>"$SESSION_LOG" 2>&1
            return $?
        fi
    done
    if command -v gdbus >/dev/null 2>&1; then
        gdbus call --session --dest org.kde.plasmashell --object-path /PlasmaShell \
            --method org.kde.PlasmaShell.evaluateScript "$script" >>"$SESSION_LOG" 2>&1
        return $?
    fi
    log "No qdbus/gdbus available, cannot create the panel through scripting"
    return 1
}

panel_in_config() { [ -s "$APPLETS_RC" ] && grep -q 'plugin=org.kde.panel' "$APPLETS_RC"; }

panel_running() {
    local tool result
    for tool in qdbus qdbus-qt5 qdbus6 qdbus-qt6; do
        if command -v "$tool" >/dev/null 2>&1; then
            result=$("$tool" org.kde.plasmashell /PlasmaShell \
                org.kde.PlasmaShell.evaluateScript 'panelIds.length' 2>>"$SESSION_LOG") || continue
            [[ "$result" =~ (^|[^0-9])[1-9][0-9]*([^0-9]|$) ]] && return 0
            return 1
        fi
    done
    if command -v gdbus >/dev/null 2>&1; then
        result=$(gdbus call --session --dest org.kde.plasmashell --object-path /PlasmaShell \
            --method org.kde.PlasmaShell.evaluateScript 'panelIds.length' 2>>"$SESSION_LOG") || return 1
        [[ "$result" =~ (^|[^0-9])[1-9][0-9]*([^0-9]|$) ]] && return 0
    fi
    return 1
}

create_default_panel() {
    log "Panel missing, creating a default bottom panel through plasma scripting"
    plasma_eval '
        if (panelIds.length === 0) {
            var panel = new Panel;
            panel.location = "bottom";
            panel.height = 2 * gridUnit;
            panel.addWidget("org.kde.plasma.kickoff");
            panel.addWidget("org.kde.plasma.icontasks");
            panel.addWidget("org.kde.plasma.systemtray");
            panel.addWidget("org.kde.plasma.digitalclock");
            panel.addWidget("org.kde.plasma.showdesktop");
        }
    ' || log "Panel creation script failed"
}

disable_compositing() {
    log "kwin keeps restarting, disabling compositing without replacing KWin"
    local tool
    for tool in kwriteconfig6 kwriteconfig5; do
        if command -v "$tool" >/dev/null 2>&1; then
            "$tool" --file kwinrc --group Compositing --key Enabled false
            break
        fi
    done
    for tool in qdbus6 qdbus-qt6 qdbus qdbus-qt5; do
        if command -v "$tool" >/dev/null 2>&1; then
            "$tool" org.kde.KWin /KWin reconfigure >>"$SESSION_LOG" 2>&1 || true
            break
        fi
    done
}

write_diagnostics() {
    {
        echo "== $(date) =="
        echo "DISPLAY=${DISPLAY:-} QT_QUICK_BACKEND=$QT_QUICK_BACKEND"
        echo "kwin pid changes: $kwin_changes, plasmashell pid changes: $shell_changes, plasmashell starts by watchdog: $shell_starts"
        echo "panel in config: $(panel_in_config && echo yes || echo no), panel running: $(panel_running && echo yes || echo no), panel create attempts: $panel_attempts"
        echo "-- processes"
        pgrep -a -u "$(id -u)" -f 'plasmashell|kwin_x11|startplasma|kactivitymanagerd|kded' || true
        echo "-- plasmashell.log (last 40 lines)"
        tail -n 40 "$SHELL_LOG" 2>/dev/null || true
        echo "-- session.log (last 25 lines)"
        tail -n 25 "$SESSION_LOG" 2>/dev/null || true
    } >"$DIAG_FILE" 2>&1
}

# --- Main ---------------------------------------------------------------------
: >"$SHELL_LOG"
kwin_changes=0; shell_changes=0; shell_starts=0; shell_failures=0; panel_attempts=0
kwin_starts=0; panel_verified=0
last_kwin=""; last_shell=""; shell_alive_since=0; compositing_disabled=0
last_shell_start=-1000; last_kwin_start=-1000

log "Session starting (QT_QUICK_BACKEND=$QT_QUICK_BACKEND)"
startplasma-x11 &
session_pid=$!
start_time=$SECONDS

while kill -0 "$session_pid" 2>/dev/null; do
    sleep 5
    now=$((SECONDS - start_time))
    kw=$(pid_of kwin_x11); sh=$(pid_of plasmashell)

    # Count pid changes: this is what "flickering" looks like from the inside.
    if [ -n "$kw" ] && [ "$kw" != "$last_kwin" ]; then
        [ -n "$last_kwin" ] && { kwin_changes=$((kwin_changes + 1)); log "kwin_x11 pid changed ($last_kwin -> $kw), change #$kwin_changes"; }
        last_kwin=$kw
    fi
    if [ -n "$sh" ] && [ "$sh" != "$last_shell" ]; then
        [ -n "$last_shell" ] && { shell_changes=$((shell_changes + 1)); log "plasmashell pid changed ($last_shell -> $sh), change #$shell_changes"; }
        last_shell=$sh
        shell_alive_since=$now
    fi
    [ -z "$sh" ] && shell_alive_since=0
    if [ -n "$sh" ] && [ "$shell_alive_since" -gt 0 ] \
        && [ $((now - shell_alive_since)) -ge 60 ]; then
        shell_failures=0
    fi
    if [ -z "$sh" ] && [ "$last_shell_start" -ge 0 ] \
        && [ $((now - last_shell_start)) -ge 30 ]; then
        shell_failures=$((shell_failures + 1))
        last_shell_start=$now
    fi

    if [ "$now" -ge "$GRACE_SECONDS" ]; then
        # Only start things that are really missing; never --replace a running one.
        if [ -z "$kw" ] && [ "$kwin_starts" -lt "$MAX_KWIN_STARTS" ] \
            && [ $((now - last_kwin_start)) -ge 20 ]; then
            kwin_starts=$((kwin_starts + 1)); last_kwin_start=$now
            log "kwin_x11 not running, starting it (attempt $kwin_starts/$MAX_KWIN_STARTS)"
            kwin_x11 --replace >>"$SESSION_LOG" 2>&1 &
        elif [ "$kwin_changes" -ge 3 ] && [ "$compositing_disabled" -eq 0 ]; then
            compositing_disabled=1
            disable_compositing
        fi
        if { [ -z "$sh" ] && [ "$shell_failures" -ge 3 ]; } ||
            { [ -z "$kw" ] && [ "$kwin_starts" -ge "$MAX_KWIN_STARTS" ] &&
                [ $((now - last_kwin_start)) -ge 20 ]; }; then
            log "PLASMA_SESSION_FAILED_3: plasmashell failed three consecutive starts; stopping restart loop"
            write_diagnostics
            kill "$session_pid" 2>/dev/null || true
            break
        fi
        if [ -z "$sh" ] && [ "$shell_starts" -lt "$MAX_SHELL_STARTS" ] \
            && [ $((now - last_shell_start)) -ge 20 ]; then
            shell_starts=$((shell_starts + 1)); last_shell_start=$now
            log "plasmashell not running, starting it (attempt $shell_starts/$MAX_SHELL_STARTS)"
            plasmashell >>"$SHELL_LOG" 2>&1 &
        fi
    fi

    # Panel guarantee: judge only after plasmashell has been stable for a while.
    if [ -n "$sh" ] && [ "$shell_alive_since" -gt 0 ] \
        && [ $((now - shell_alive_since)) -ge "$SHELL_STABLE_SECONDS" ] \
        && [ "$panel_verified" -eq 0 ]; then
        if panel_running; then
            panel_verified=1
        elif [ "$panel_attempts" -lt 3 ]; then
            panel_attempts=$((panel_attempts + 1))
            create_default_panel
            sleep 5
        fi
    fi

    # Diagnostics every ~30 seconds for the first few minutes, then occasionally.
    if [ $((now % 30)) -lt 5 ] && { [ "$now" -lt 300 ] || [ $((now % 120)) -lt 5 ]; }; then
        write_diagnostics
    fi
done

log "startplasma-x11 exited"
write_diagnostics
wait "$session_pid"
