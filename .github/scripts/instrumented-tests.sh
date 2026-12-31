#!/usr/bin/env bash
# Runs the instrumented tests on the CI emulator and prints each test as it starts, so a hang names itself.
# After 10 minutes (they need under one) it prints the stacks of the app's process and fails. When not even the
# first test had started, adb hangs while it installs the app, which happens on API 24: then it tries once more.
set -uo pipefail
if [ "${GITHUB_ACTIONS:-}" != true ]; then
  echo "for CI only: this script ends every adb process of the machine" >&2; exit 2
fi
app=io.github.asancart.android.debug
started=$(mktemp)

# The SMS goes to the emulator's own SMS app, which stores it in the inbox for the re-scan test. Right after the
# boot the emulator can lose one, so it is sent four times over half a minute; the test waits for it.
for _ in 1 2 3 4; do timeout 20 adb emu sms send 9876543 Asancart-inbox-check-4821; sleep 10; done

run() {
  timeout 20 adb logcat -c
  adb logcat -v time -s TestRunner:I | grep --line-buffered -E "started: |finished: |failed: " | tee "$started" &
  timeout -k 20 "${LIMIT:-600}" ./gradlew --stacktrace :app:connectedDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.inboxSender=9876543 \
    -Pandroid.testInstrumentationRunnerArguments.inboxText=Asancart-inbox-check-4821
}

stacks() {
  # The emulator image lets adb be root; everything has a limit, since the emulator itself may be what hangs.
  timeout 20 adb root; sleep 3
  pid=$(timeout 20 adb shell pidof "$app" | tr -d '\r')
  echo "process of the app: ${pid:-none}"
  if [ -n "$pid" ]; then
    timeout 60 adb shell "debuggerd -b $pid" | head -n 400
    timeout 30 adb shell "kill -3 $pid; sleep 3; cat /data/anr/traces.txt 2>/dev/null || cat /data/anr/trace_*" | head -n 600
  fi
}

run; rc=$?
if [ "$rc" = 124 ] && ! grep -q "started: " "$started"; then
  echo "::warning::no test had started after 10 minutes: the installation hangs. Trying once more with a new adb server"
  adb devices; stacks
  pkill -x adb; timeout 60 ./gradlew --stop; sleep 2; timeout 60 adb start-server; timeout 60 adb wait-for-device
  run; rc=$?
fi
if [ "$rc" = 124 ]; then
  echo "::error::the instrumented tests didn't end in 10 minutes. The last test that started: $(grep "started: " "$started" | tail -n 1)"
  stacks
fi
# Else the pipe to the log would keep the step open.
pkill -x adb
exit "$rc"
