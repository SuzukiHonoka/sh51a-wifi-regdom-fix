#!/usr/bin/env bash
# enable_5ghz_softap.sh — make the SH-51A hotspot offer 5 GHz, persistently,
# without touching a single partition.
#
# Sharp's immutable product overlay com.android.wifi.resources.sharp.commonall
# pins R.bool.config_wifi5ghzSupport = false, so ApConfigUtil refuses to bring the
# soft AP up on 5 GHz.  A fabricated RRO owned by "android" (not by com.android.shell,
# which OverlayManagerService deletes on every boot) flips that one boolean, and
# WifiManager.setSoftApConfiguration() then moves the saved hotspot to band 5 GHz.
#
# Two separate steps, because the wifi service resolves its resources once, at
# process start:  apply  ->  reboot  ->  band.
#
# Usage:
#   ./scripts/enable_5ghz_softap.sh build              # compile the dex (host)
#   ./scripts/enable_5ghz_softap.sh apply              # register + enable the overlay
#   ./scripts/enable_5ghz_softap.sh band [channel]     # after a reboot; 0 = ACS
#   ./scripts/enable_5ghz_softap.sh status             # overlay + saved band, no secrets
#   ./scripts/enable_5ghz_softap.sh revert             # unregister the overlay
#
# Environment overrides:
#   ADB="adb"                     # custom adb binary or "adb -s <serial>"
#   ROOT_MODE="auto"              # auto | magisk | sud
#   JAVA_HOME=/opt/homebrew/opt/openjdk@25
#   D8=<path to build-tools>/d8
#
# What it never does: partition writes, firmware edits, bootloader operations,
# reboots behind your back, starting a test hotspot, or printing SSID/passphrase.

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
ADB="${ADB:-adb}"
ROOT_MODE="${ROOT_MODE:-auto}"

SRC="$HERE/src/Enable5GhzSoftAp.java"
BUILD="$HERE/build"
JAR="$BUILD/enable5ghz.jar"
DEX="$BUILD/Enable5GhzSoftAp.dex"

DEV_DEX=/data/local/tmp/enable5ghz.dex
DEV_RUN=/data/local/tmp/enable5ghz-run.sh

usage() {
  cat <<'EOF'
Usage:
  enable_5ghz_softap.sh build            compile scripts/src/Enable5GhzSoftAp.java -> scripts/build/Enable5GhzSoftAp.dex
  enable_5ghz_softap.sh apply            register + enable android:Enable5GhzSoftAp (needs root)
  enable_5ghz_softap.sh band [channel]   set saved hotspot to 5 GHz (needs root)
                                         channel omitted/0 = ACS, which the framework
                                         widens to 2.4+5 GHz; pass a 5 GHz channel
                                         (36, 40, 44, 48, 52..64, 149..165) to pin it
  enable_5ghz_softap.sh status           overlay presence/enabled + saved band/channel (no SSID, no passphrase)
  enable_5ghz_softap.sh revert           unregister the overlay (needs root)

Order matters: apply, then reboot (the wifi service caches its resources at start),
then band.  Rebooting is left to you on purpose.
EOF
}

check_device() {
  if ! $ADB get-state >/dev/null 2>&1; then
    echo "Error: no ADB device connected." >&2
    exit 1
  fi
}

find_jdk() {
  local candidate
  for candidate in "${JAVA_HOME:-}" /opt/homebrew/opt/openjdk@25 /opt/homebrew/opt/openjdk@27 /opt/homebrew/opt/openjdk; do
    [ -n "$candidate" ] && [ -x "$candidate/bin/javac" ] && { echo "$candidate"; return 0; }
  done
  if command -v javac >/dev/null 2>&1 && javac -version >/dev/null 2>&1; then
    dirname "$(dirname "$(command -v javac)")"
    return 0
  fi
  return 1
}

find_d8() {
  local candidate sdk
  if [ -n "${D8:-}" ] && [ -x "${D8}" ]; then echo "$D8"; return 0; fi
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk"; do
    [ -n "$sdk" ] || continue
    candidate=$(ls -1d "$sdk"/build-tools/*/d8 2>/dev/null | sort -V | tail -1 || true)
    [ -n "$candidate" ] && [ -x "$candidate" ] && { echo "$candidate"; return 0; }
  done
  return 1
}

find_android_jar() {
  local sdk
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk"; do
    [ -n "$sdk" ] || continue
    ls -1 "$sdk"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1 && return 0
  done
  return 1
}

do_build() {
  local jdk d8 android_jar
  jdk=$(find_jdk) || { echo "Error: no JDK with javac found; set JAVA_HOME." >&2; exit 1; }
  d8=$(find_d8) || { echo "Error: no d8 found; set D8 or ANDROID_HOME." >&2; exit 1; }
  android_jar=$(find_android_jar || true)

  echo "javac: $jdk"
  echo "d8:    $d8"
  rm -rf "$BUILD"
  mkdir -p "$BUILD/classes"

  # javac only needs the JDK here: the helper reaches the framework exclusively
  # through reflection, so nothing Android-specific is compiled against.
  "$jdk/bin/javac" --release 11 -Xlint:-options -d "$BUILD/classes" "$SRC"
  "$jdk/bin/jar" cf "$JAR" -C "$BUILD/classes" .

  local lib=()
  [ -n "$android_jar" ] && lib=(--lib "$android_jar")
  JAVA_HOME="$jdk" "$d8" --min-api 31 "${lib[@]}" --output "$BUILD" "$JAR"
  mv "$BUILD/classes.dex" "$DEX"
  rm -rf "$BUILD/classes" "$JAR"
  echo "dex:   $DEX ($(wc -c < "$DEX" | tr -d ' ') bytes)"
}

ensure_dex() {
  [ -f "$DEX" ] || do_build
}

root_mode() {
  local mode="$ROOT_MODE"
  if [ "$mode" = "auto" ]; then
    if $ADB shell 'su -c id' >/dev/null 2>&1; then
      mode="magisk"
    elif $ADB shell '/data/local/tmp/su -c id' >/dev/null 2>&1; then
      mode="sud"
    else
      echo "Error: no active root channel found." >&2
      echo "Start temporary root first (e.g. /data/local/tmp/root.sh -d, or grant Shell in Magisk Manager)." >&2
      exit 1
    fi
  fi
  echo "$mode"
}

push_runtime() {
  ensure_dex
  $ADB push "$DEX" "$DEV_DEX" >/dev/null
  $ADB shell "chmod 644 $DEV_DEX"

  # app_process keeps the uid of its parent, so this wrapper is what actually
  # runs as root.  ANDROID_ROOT/ANDROID_DATA are set explicitly because the su
  # implementations on this device do not always pass the adb environment down.
  cat > "$BUILD/run.sh" <<'WRAPPER'
#!/system/bin/sh
ANDROID_ROOT=/system
ANDROID_DATA=/data
CLASSPATH=/data/local/tmp/enable5ghz.dex
export ANDROID_ROOT ANDROID_DATA CLASSPATH
exec /system/bin/app_process /system/bin Enable5GhzSoftAp "$@"
WRAPPER
  $ADB push "$BUILD/run.sh" "$DEV_RUN" >/dev/null
  $ADB shell "chmod 755 $DEV_RUN"
  rm -f "$BUILD/run.sh"
}

run_as_root() {
  local mode
  mode=$(root_mode)
  case "$mode" in
    magisk)
      $ADB shell "su -c '$DEV_RUN $*'"
      ;;
    sud)
      # sud lives in u:r:kernel:s0, which servicemanager denies for the overlay
      # and wifi services; ctxrun moves the same uid 0 into u:r:shell:s0.
      $ADB shell "/data/local/tmp/su -c '/data/local/tmp/ctxrun u:r:shell:s0 $DEV_RUN $*'"
      ;;
    *)
      echo "Error: unknown ROOT_MODE=$mode (use auto, magisk, or sud)" >&2
      exit 1
      ;;
  esac
}

show_gate() {
  echo ""
  echo "=== resolved resource (cmd overlay lookup) ==="
  $ADB shell 'cmd overlay lookup com.android.wifi.resources com.android.wifi.resources:bool/config_wifi5ghzSupport' || true
  echo "=== our overlay (cmd overlay list) ==="
  $ADB shell 'cmd overlay list | grep -i Enable5GhzSoftAp' || echo "(not listed)"
  echo "=== country code ==="
  $ADB shell 'cmd wifi get-country-code' || true
}

cmd="${1:-}"
case "$cmd" in
  build)
    do_build
    ;;
  apply)
    check_device
    push_runtime
    run_as_root overlay
    show_gate
    cat <<'EOF'

The boolean now resolves to true, but the running wifi process cached the old
value at boot.  Reboot, then run:  enable_5ghz_softap.sh band
EOF
    ;;
  band)
    check_device
    push_runtime
    run_as_root band "${2:-0}"
    ;;
  status)
    check_device
    ensure_dex
    push_runtime >/dev/null
    if $ADB shell '/data/local/tmp/su -c id' >/dev/null 2>&1 || $ADB shell 'su -c id' >/dev/null 2>&1; then
      run_as_root status
    else
      echo "(no root channel; overlay state only)"
      $ADB shell 'cmd overlay lookup com.android.wifi.resources com.android.wifi.resources:bool/config_wifi5ghzSupport' || true
      $ADB shell 'cmd overlay list | grep -i Enable5GhzSoftAp' || echo "(not listed)"
    fi
    show_gate
    ;;
  revert)
    check_device
    push_runtime
    run_as_root revert
    show_gate
    echo ""
    echo "Reboot to hand the wifi service back the sharp.commonall value."
    ;;
  -h|--help|"")
    usage
    exit 0
    ;;
  *)
    echo "Unknown command: $cmd" >&2
    usage
    exit 1
    ;;
esac
