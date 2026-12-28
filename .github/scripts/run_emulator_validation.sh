#!/bin/sh
set -eu

if [ "$#" -ne 2 ]; then
  echo "Usage: $0 <apk_path> <out_dir>" >&2
  exit 2
fi

APK_PATH="$1"
OUT_DIR="$2"

touch "${BOOT_MONITOR_STOP:-/tmp/boot-monitor.stop}"
mkdir -p "$OUT_DIR"

ACCEL_LOG="$OUT_DIR/emulator-accel-check.txt"
HOST_LOG="$OUT_DIR/host-kvm.txt"

if [ -z "$APK_PATH" ] || [ ! -r "$APK_PATH" ]; then
  printf '%s\n' "--- Post-install emulator version & accel-check ---" "ERROR: APK path is missing or unreadable: ${APK_PATH:-<empty>}" > "$ACCEL_LOG"
  cat "$ACCEL_LOG" >&2
  cat "$ACCEL_LOG" >> "$HOST_LOG"
  exit 2
fi

if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "$ANDROID_HOME" ]; then
  printf '%s\n' "--- Post-install emulator version & accel-check ---" "ERROR: ANDROID_HOME is unset or missing directory: ${ANDROID_HOME:-<unset>}" "accel-check exit_code=127" > "$ACCEL_LOG"
  cat "$ACCEL_LOG" >&2
  cat "$ACCEL_LOG" >> "$HOST_LOG"
  exit 127
fi

EMU_BIN="$ANDROID_HOME/emulator/emulator"
ACCEL_RC=0

if [ -x "$EMU_BIN" ]; then
  printf '%s\n' "--- Post-install emulator version & accel-check ---" > "$ACCEL_LOG"
  "$EMU_BIN" -version > "${ACCEL_LOG}.ver" 2>&1 || true
  head -n 10 "${ACCEL_LOG}.ver" >> "$ACCEL_LOG" || true
  rm -f "${ACCEL_LOG}.ver"
  "$EMU_BIN" -accel-check >> "$ACCEL_LOG" 2>&1 || ACCEL_RC=$?
else
  printf '%s\n' "--- Post-install emulator version & accel-check ---" "Emulator binary missing at $EMU_BIN" > "$ACCEL_LOG"
  ACCEL_RC=127
fi

printf 'accel-check exit_code=%s\n' "$ACCEL_RC" >> "$ACCEL_LOG"
cat "$ACCEL_LOG"
cat "$ACCEL_LOG" >> "$HOST_LOG"
echo "Acceleration check exit code: $ACCEL_RC"

if [ "$ACCEL_RC" -ne 0 ]; then
  echo "::error::Emulator hardware acceleration check failed after installation (exit_code=$ACCEL_RC)"
  exit "$ACCEL_RC"
fi

exec python3 .github/scripts/widget_emulator_validate.py "$APK_PATH" "$OUT_DIR"
