#!/usr/bin/env bash
# set_wifi_default_cc.sh — Inspect, set, or revert Android's persistent wifi_default_country_code
# on Sharp AQUOS R5G (DOCOMO SH-51A, Android 12 / S3290 / 03.00.06).
#
# Uses IWifiManager.setDefaultCountryCode(String) (binder transaction 37 on Android 12).
# Writes ONLY to /data/misc/apexdata/com.android.wifi/WifiConfigStore.xml via Android's own API.
# Zero partition writes, zero firmware edits, persists across reboots without needing root again.
#
# Usage:
#   ./scripts/set_wifi_default_cc.sh inspect
#   ./scripts/set_wifi_default_cc.sh set NZ        # All 13 2.4 GHz + all 25 5 GHz channels
#   ./scripts/set_wifi_default_cc.sh revert        # Restore default to "00"
#
# Environment overrides:
#   ADB="adb"                          # custom adb binary or "adb -s <serial>"
#   ROOT_MODE="auto"                   # auto | magisk | sud
#   TX_SET_DEFAULT_CC=37               # IWifiManager.TRANSACTION_setDefaultCountryCode (Android 12)

set -euo pipefail

ADB="${ADB:-adb}"
ROOT_MODE="${ROOT_MODE:-auto}"
TX_SET_DEFAULT_CC="${TX_SET_DEFAULT_CC:-37}"

usage() {
  cat <<'EOF'
Usage:
  set_wifi_default_cc.sh inspect
  set_wifi_default_cc.sh set <CC>    (2-letter uppercase ISO code, e.g. NZ, HK, SG, US, CN)
  set_wifi_default_cc.sh revert      (sets default back to 00)

Recommended all-channel fallback codes (verified against SH-51A regdb.bin & kernel db.txt):
  NZ  - 2.4 GHz ch 1-13 (30 dBm) + 5 GHz all 25 channels (36-64, 100-144 DFS@160MHz, 149-165)
  HK  - 2.4 GHz ch 1-13 (20 dBm) + 5 GHz all 25 channels (36-64, 100-144 DFS@160MHz, 149-165)
  SG  - 2.4 GHz ch 1-13 (20 dBm) + 5 GHz all 25 channels (36-64, 100-144 DFS@160MHz, 149-165)
  US  - 2.4 GHz ch 1-11 (30 dBm) + 5 GHz all 25 channels (drops 2.4 GHz ch 12-13)
EOF
}

check_device() {
  if ! $ADB get-state >/dev/null 2>&1; then
    echo "Error: no ADB device connected." >&2
    exit 1
  fi
}

inspect_state() {
  echo "=== Active Wi-Fi Country Code (cmd wifi) ==="
  $ADB shell 'cmd wifi get-country-code' || true
  echo ""
  echo "=== WifiCountryCode State (dumpsys wifi) ==="
  $ADB shell 'dumpsys wifi | grep -E "^(mRevertCountryCodeOnCellularLoss|DefaultCountryCode|mDriverCountryCode|mTelephonyCountryCode|mOverrideCountryCode)"' || true
  echo ""
  echo "=== Relevant System Properties ==="
  $ADB shell 'getprop | grep -E "ro\.boot\.wificountrycode|gsm\.operator\.iso-country|gsm\.sim\.operator\.iso-country"' || true
}

run_service_call() {
  local cc="$1"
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

  echo "Using root mode: $mode (binder tx=$TX_SET_DEFAULT_CC, country=$cc)"
  case "$mode" in
    magisk)
      $ADB shell "su -c '/system/bin/service call wifi ${TX_SET_DEFAULT_CC} s16 ${cc}'"
      ;;
    sud)
      # sud runs in u:r:kernel:s0, which servicemanager denies for wifi_service;
      # transition to u:r:shell:s0 (still uid 0) via ctxrun so binder find succeeds.
      $ADB shell "/data/local/tmp/su -c '/data/local/tmp/ctxrun u:r:shell:s0 /system/bin/service call wifi ${TX_SET_DEFAULT_CC} s16 ${cc}'"
      ;;
    *)
      echo "Error: unknown ROOT_MODE=$mode (use auto, magisk, or sud)" >&2
      exit 1
      ;;
  esac
}

cmd="${1:-}"
case "$cmd" in
  inspect)
    check_device
    inspect_state
    ;;
  set)
    cc="${2:-}"
    if [[ ! "$cc" =~ ^[A-Z]{2}$ ]]; then
      echo "Error: country code must be 2 uppercase ASCII letters (e.g. NZ, HK, SG, US, CN)." >&2
      exit 1
    fi
    check_device
    run_service_call "$cc"
    sleep 1
    inspect_state
    ;;
  revert)
    check_device
    run_service_call "00"
    sleep 1
    inspect_state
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
