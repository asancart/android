#!/usr/bin/env bash
# Runs the instrumented tests on the CI emulator and prints each test as it starts, so a hang names itself.
# After 10 minutes (they need about one) it prints the stacks of the app's process and fails.
set -uo pipefail
app=io.github.asancart.android.debug

# The SMS goes to the emulator's own SMS app, which stores it in the inbox for the re-scan test. Right after the
# boot the emulator can lose one, so it is sent four times over half a minute; the test waits for it.
for _ in 1 2 3 4; do adb emu sms send 9876543 Asancart-inbox-check-4821; sleep 10; done

adb logcat -c
adb logcat -v time -s TestRunner:I &
log=$!
trap 'kill "$log" 2>/dev/null' EXIT

timeout 600 ./gradlew --stacktrace :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.inboxSender=9876543 \
  -Pandroid.testInstrumentationRunnerArguments.inboxText=Asancart-inbox-check-4821
rc=$?
if [ "$rc" = 124 ]; then
  echo "::error::the instrumented tests didn't end in 10 minutes; the last test that started is in the log above"
  # The emulator image lets adb be root; everything has a limit, since the emulator itself may be what hangs.
  timeout 20 adb root; sleep 3
  pid=$(timeout 20 adb shell pidof "$app" | tr -d '\r')
  echo "process of the app: ${pid:-none}"
  if [ -n "$pid" ]; then
    timeout 60 adb shell "debuggerd -b $pid" | head -n 400
    timeout 30 adb shell "kill -3 $pid; sleep 3; cat /data/anr/traces.txt 2>/dev/null || cat /data/anr/trace_*" | head -n 600
  fi
fi
exit "$rc"
