#!/usr/bin/env bash
# Notifications::schedule() across a REAL device restart, on an emulator or a
# device with adb. Needs the instrumentation APK (gradlew -p android assembleDebugAndroidTest).
#
#   1. ScheduledNotificationsRebootTest (-e pamRebootPhase arm) records three schedules:
#      "overdue" (due while the device restarts), "future" (due minutes after it is back)
#      and "cancelled" (cancelled before the restart).
#   2. Restart (svc power reboot, as from the power menu). Without the app being opened:
#      - overdue is shown once, right after BOOT_COMPLETED, and its record is gone;
#      - future is recorded, not shown before its time, then shown by its re-armed alarm;
#      - cancelled is never shown and has no record.
#   3. Restart again: nothing comes back, no record is left.
#
# Everything after the first step is read from the shell (dumpsys notification, the
# records file through run-as), so no instrumentation restarts or force-stops the app.
set -euo pipefail

PKG=dev.pam.notifications.test
APK=${APK:-android/build/outputs/apk/androidTest/debug/pam-native-notifications-android-debug-androidTest.apk}
OVERDUE_SECONDS=${OVERDUE_SECONDS:-15}
FUTURE_SECONDS=${FUTURE_SECONDS:-240}
# String.hashCode() of the ids in ScheduledNotificationsRebootTest: the notification ids.
OVERDUE_ID=718621653
FUTURE_ID=-650596370
CANCELLED_ID=344806214
OUT=${OUT:-android/build/reports/reboot-scenario}
mkdir -p "$OUT"

failures=0
log() { printf '%s %s\n' "$(date -u +%H:%M:%S)" "$*" | tee -a "$OUT/scenario.log"; }
check() { # description, command...
    local what=$1; shift
    if "$@"; then log "PASS $what"; else log "FAIL $what"; failures=$((failures + 1)); fi
}
inconclusive() { log "INCONCLUSIVE $*"; exit 3; }

device_ms() { echo $(( $(adb shell date +%s | tr -d '\r') * 1000 )); }
# Never end a pipeline with `grep -q` here: it exits at the first match, the producer
# gets SIGPIPE and, under pipefail, a notification that is shown reads as missing.
# Read the whole dump, and fail both checks when dumpsys itself fails.
notifications() { adb shell dumpsys notification --noredact | tr -d '\r'; }
posted() { local dump; dump=$(notifications) || return 1; [[ $dump == *"|$PKG|$1|"* ]]; }
not_posted() { local dump; dump=$(notifications) || return 1; [[ $dump != *"|$PKG|$1|"* ]]; }
records() { adb shell run-as "$PKG" cat shared_prefs/pam-native-notification-schedule.xml 2>/dev/null | tr -d '\r' || true; }
recorded() { local xml; xml=$(records); [[ $xml == *"name=\"$1\""* ]]; }
not_recorded() { ! recorded "$1"; }
await() { # seconds, command...
    local deadline=$(( $(date +%s) + $1 )); shift
    until "$@"; do [ "$(date +%s)" -lt "$deadline" ] || return 1; sleep 2; done
}
# Diagnostics: the package's stopped state and the receivers the system resolves for
# BOOT_COMPLETED, kept next to the scenario log (a stopped package gets no BOOT_COMPLETED).
package_state() { # label
    adb shell dumpsys package "$PKG" | tr -d '\r' >"$OUT/package-$1.txt" || true
    adb shell cmd package query-receivers --brief -a android.intent.action.BOOT_COMPLETED "$PKG" \
        | tr -d '\r' >"$OUT/boot-receivers-$1.txt" 2>&1 || true
    log "package $1: $(grep -m1 -oE 'stopped=(true|false)' "$OUT/package-$1.txt" || echo 'stopped=?'), BOOT_COMPLETED receivers: $(grep -c ScheduledNotificationsRestoreReceiver "$OUT/boot-receivers-$1.txt" || true)"
}
# Also printed to the job log: the report artifact cannot always be downloaded
# (a duplicate entry in its zip), and these lines decide harness vs plugin.
diagnose() { # label
    adb logcat -d >"$OUT/logcat-$1.txt" || true
    {
        echo "--- diagnose $1"
        echo "control broadcast: $(tr '\n' ' ' <"$OUT/control-broadcast.txt" 2>/dev/null)"
        adb shell dumpsys package "$PKG" | tr -d '\r' | { grep -E 'stopped=|POST_NOTIFICATIONS|targetSdk' || true; } | sed 's/^ */  /'
        echo "appops POST_NOTIFICATION: $(adb shell cmd appops get "$PKG" POST_NOTIFICATION | tr -d '\r')"
        echo "records: $(records | { grep -oE 'name="[^"]+"' || true; } | tr '\n' ' ')"
        echo "notifications of $PKG in dumpsys:"
        adb shell dumpsys notification --noredact | tr -d '\r' | { grep -F "$PKG" || echo '  (none)'; } | sed 's/^ */  /' | head -20
        echo "logcat lines of $PKG, NotificationService and crashes:"
        grep -E "$PKG|NotificationService|PamNotification|AndroidRuntime|BOOT_COMPLETED" "$OUT/logcat-$1.txt" \
            | grep -vE 'PackageParsing|IconCache|AppsFilter|dexopt|StorageManagerService' | tail -80 || true
    } 2>&1 | tee -a "$OUT/scenario.log"
}
# Does posted() see a notification at all? The shell posts one with a known key.
detector_check() {
    adb shell cmd notification post -t 'QA detector' qa-detector 'detector check' >/dev/null 2>&1 || true
    local dump; dump=$(notifications || true)
    if [[ $dump == *'|com.android.shell|'* ]]; then
        log "DETECTOR a shell notification is listed with a |pkg|id| key: posted() can see notifications"
    else
        log "DETECTOR a shell notification is NOT found by the |pkg|...| pattern: posted() is blind"
    fi
    adb shell dumpsys notification --noredact | tr -d '\r' | { grep -m2 -F 'key=0|com.android.shell' || true; } | tee -a "$OUT/scenario.log"
}
boot_id() { adb shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r' || true; }
went_down() { # boot id before
    ! adb shell true >/dev/null 2>&1 || [ "$(boot_id)" != "$1" ]
}
booted_again() { # boot id before
    local now; now=$(boot_id)
    [ -n "$now" ] && [ "$now" != "$1" ] \
        && [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]
}
# A restart as the user does it: through the framework's shutdown, which writes the
# package settings to disk. `adb reboot` restarts from init without it, and the package
# comes back with the stopped state written by the install and the instrumentation's
# force-stop, so the system skips it for BOOT_COMPLETED (#508, run 48509236898).
reboot_device() {
    local before; before=$(boot_id)
    adb shell svc power reboot pam-reboot-scenario >/dev/null 2>&1 || true
    if await 90 went_down "$before"; then
        log "restarting through the framework (svc power reboot)"
    else
        log "svc power reboot did not restart the device in 90 s: adb reboot (no framework shutdown)"
        adb reboot
    fi
    adb wait-for-device
    await 300 booted_again "$before" || inconclusive "the device did not finish booting in 300 s"
    # Standby buckets defer alarms of apps nobody opened recently; the test app never is.
    adb shell am set-standby-bucket "$PKG" active >/dev/null 2>&1 || true
}

adb install -r -t -g "$APK" >/dev/null
armed=$(device_ms)
overdue_at=$((armed + OVERDUE_SECONDS * 1000))
future_at=$((armed + FUTURE_SECONDS * 1000))
adb shell am instrument -w -r \
    -e class dev.pam.notifications.ScheduledNotificationsRebootTest \
    -e pamRebootPhase arm -e armedAt "$armed" \
    -e overdueSeconds "$OVERDUE_SECONDS" -e futureSeconds "$FUTURE_SECONDS" \
    "$PKG/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' >"$OUT/arm.txt"
grep -q '^OK (1 test)' "$OUT/arm.txt" || { cat "$OUT/arm.txt"; log "FAIL the arm step"; exit 1; }
records >"$OUT/records-armed.xml"
check "overdue and future are recorded before the restart" sh -c "grep -qF 'name=\"qa-reboot-overdue\"' '$OUT/records-armed.xml' && grep -qF 'name=\"qa-reboot-future\"' '$OUT/records-armed.xml'"
# Out of the stopped state (as a real app the user opened), so BOOT_COMPLETED reaches it.
adb shell am start -W -n "$PKG/dev.pam.notifications.HarnessLauncherActivity" | tr -d '\r' >"$OUT/start.txt" || true
check "the app was opened once (am start)" grep -q '^Status: ok' "$OUT/start.txt"
package_state before
adb shell input keyevent KEYCODE_HOME
[ "$(device_ms)" -lt $((overdue_at - 3000)) ] || inconclusive "arming took longer than ${OVERDUE_SECONDS} s"

log "restart 1 (overdue due in $(( (overdue_at - $(device_ms)) / 1000 )) s)"
adb logcat -c || true
reboot_device
booted=$(device_ms)
[ "$booted" -gt "$overdue_at" ] || inconclusive "the device was back before the overdue one came due"
[ "$booted" -lt $((future_at - 60000)) ] || inconclusive "boot took too long for the future one (raise FUTURE_SECONDS)"
log "booted; future due in $(( (future_at - booted) / 1000 )) s"

package_state booted
adb logcat -d >"$OUT/logcat-boot1-early.txt" || true
if ! await 120 posted "$OVERDUE_ID"; then
    log "FAIL overdue is shown after the restart, without opening the app"
    failures=$((failures + 1))
    # Control, not counted: is the receiver itself able to restore when the broadcast
    # reaches it? Only root may send BOOT_COMPLETED (emulator images without Play allow it).
    if adb root >/dev/null 2>&1 && adb wait-for-device && sleep 3 \
        && adb shell am broadcast -a android.intent.action.BOOT_COMPLETED \
            -n "$PKG/dev.pam.notifications.ScheduledNotificationsRestoreReceiver" | tr -d '\r' >"$OUT/control-broadcast.txt"; then
        if await 30 posted "$OVERDUE_ID"; then
            log "CONTROL a root BOOT_COMPLETED sent straight to the receiver shows overdue: the receiver works, the system did not deliver the boot broadcast"
        else
            log "CONTROL a root BOOT_COMPLETED sent straight to the receiver does NOT show overdue: the receiver/restore is broken"
        fi
        records >"$OUT/records-control.xml"
        diagnose control
        detector_check
    else
        log "CONTROL not run (adb root unavailable)"
    fi
else
    log "PASS overdue is shown after the restart, without opening the app"
fi
check "overdue's record is gone" not_recorded qa-reboot-overdue
check "future is still recorded" recorded qa-reboot-future
check "future is not shown before its time" not_posted "$FUTURE_ID"
check "cancelled is not shown" not_posted "$CANCELLED_ID"
check "cancelled has no record" not_recorded qa-reboot-cancelled
records >"$OUT/records-booted.xml"
adb shell dumpsys alarm | tr -d '\r' | grep -F "$PKG" >"$OUT/alarms-booted.txt" || true

until [ "$(device_ms)" -ge $((future_at - 5000)) ]; do sleep 5; done
check "future still not shown 5 s before its time" not_posted "$FUTURE_ID"
# setAndAllowWhileIdle is inexact: up to 3/4 of the remaining delay late.
if await $((FUTURE_SECONDS + 60)) posted "$FUTURE_ID"; then
    log "PASS future is shown by its re-armed alarm"
    log "future shown $(( ($(device_ms) - future_at) / 1000 )) s after its time"
else
    log "FAIL future is shown by its re-armed alarm"
    failures=$((failures + 1))
    diagnose future
fi
check "future's record is gone once shown" await 10 not_recorded qa-reboot-future
adb logcat -d >"$OUT/logcat-boot1.txt" || true

log "restart 2"
reboot_device
sleep 60
check "nothing is shown again after a second restart (overdue)" not_posted "$OVERDUE_ID"
check "nothing is shown again after a second restart (future)" not_posted "$FUTURE_ID"
check "nothing is shown after a second restart (cancelled)" not_posted "$CANCELLED_ID"
records >"$OUT/records-boot2.xml"
check "no record is left" sh -c "! grep -qF 'qa-reboot-' '$OUT/records-boot2.xml'"
adb logcat -d >"$OUT/logcat-boot2.txt" || true
if grep -E 'FATAL EXCEPTION|AndroidRuntime: Process: dev.pam' "$OUT"/logcat-boot*.txt >/dev/null; then
    log "FAIL a crash in logcat"; failures=$((failures + 1))
fi

log "failures: $failures"
[ "$failures" -eq 0 ]
