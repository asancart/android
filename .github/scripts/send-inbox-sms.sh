#!/usr/bin/env bash
# send-inbox-sms.sh <sender> <text>: puts an SMS into the running emulator's inbox and waits until it is there.
# Right after the boot the emulator answers OK to "sms send" and can still lose the SMS, so it is sent again.
set -uo pipefail
sender=$1 text=$2
for try in 1 2 3 4 5 6; do
  adb emu sms send "$sender" "$text"
  for _ in $(seq 1 10); do
    sleep 2
    if adb shell content query --uri content://sms/inbox --projection body 2>&1 | grep -qF "$text"; then
      echo "the SMS is in the inbox (sent $try times)"
      exit 0
    fi
  done
  echo "not in the inbox 20 s after try $try"
done
echo "::error::the emulator didn't put the SMS into its inbox in 2 minutes, sent $try times; the inbox answered:"
adb shell content query --uri content://sms/inbox --projection body 2>&1 | tail -5
exit 1
