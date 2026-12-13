# Sharp AQUOS R5G (DOCOMO SH-51A) — 5 GHz Wi-Fi Restricted Channel & Default Country Code (`00`) Fix

Root-cause analysis of QCA6390 Wi-Fi regulatory restrictions on the NTT DOCOMO **SH-51A (AQUOS R5G)** and a **persistent, partition-safe fix** for discovering 5 GHz Wi-Fi channels (UNII-3 ch 149–165 and UNII-2e ch 100–144) when no SIM card is inserted or cellular service is unavailable — without unlocking the bootloader, flashing partitions, or modifying firmware images.

The same firmware blocks the **hotspot** from using 5 GHz for a separate reason (an immutable Sharp resource overlay plus a compiled-out Settings picker). That half is documented in [Second Restriction: the Hotspot Refuses to Use 5 GHz](#second-restriction-the-hotspot-refuses-to-use-5-ghz), and it is fixed the same way: `/data`-only, one temporary root, surviving reboots.

Tested on:
- **Model:** `DOCOMO/SH-51A/SH-51A:12/S3290/03.00.06:user/release-keys` (`Banagher`)
- **WLAN Chipset / Driver / FW:** Qualcomm **QCA6390** (`qca_cld3_qca6390.ko` v`5.2.022.5U`, `FW:1.0.1.0.1094.0`, `bdwlan.e17`, `regdb.bin`)
- **Cellular Modem:** External Qualcomm **SDX55M** (separate from WLAN)

> [!WARNING]
> **No EDL recovery path exists on SH-51A.** Do **not** remount or write `/vendor/firmware_mnt` (`/dev/block/sde28`), `/vendor`, or any raw `/dev/block/*` partition on a locked bootloader. The recommended fix below only uses Android's official `IWifiManager.setDefaultCountryCode()` API, writing a single key into `/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml`.

---

## Root Cause Analysis

### 1. Not a Cellular Modem or RF Hardware Issue
- **Cellular modem (SDX55M) is not blocking Wi-Fi:** Wi-Fi runs on a separate PCIe **QCA6390** chipset. The cellular modem's only role is supplying the telephony ISO country code (`gsm.operator.iso-country`) to Android's `WifiCountryCode` service when a SIM is registered on a network.
- **Board calibration (`bdwlan.e17`) is full-band:** Inspecting `/vendor/firmware_mnt/image/qca6390/bdwlan.e17` (see [dumps/bdwlan_e17_5g_ctl.txt](dumps/bdwlan_e17_5g_ctl.txt)) confirms `regDmn[0] = 0x0060` (world, not Japan-locked) and non-zero 5 GHz CTL TX power across all 11 band edges from **5180 MHz (ch 36)** through **5825 MHz (ch 165)**.

### 2. Why 5 GHz Restricted Channels Disappear Without a SIM (or on Cellular Loss)
Three Sharp customizations combine to lock the phone into **Japan's 5 GHz channel map** whenever cellular country detection is absent:

1. **Sharp rewrote fallback country `"00"` in `/vendor/firmware_mnt/image/qca6390/regdb.bin` to mirror Japan (`JP`):**
   - Stock `ro.boot.wificountrycode = 00`.
   - In Sharp's `regdb.bin` (decoded in [dumps/regdb_decoded_summary.txt](dumps/regdb_decoded_summary.txt)), country `"00"` (`cc=4101`, `pair=0x006d`, `dmn5=48`) only permits:
     - `5170–5250 MHz` (`NO_OUTDOOR`, ch 36–48)
     - `5250–5330 MHz` (`NO_OUTDOOR|DFS`, ch 52–64)
     - `5490–5730 MHz` (`DFS`, ch 100–144)
     - **`5735–5835 MHz` (ch 149–165, UNII-3) is completely omitted** — identical to `JP` (`pair=0x00e1`, `dmn5=45`), whereas Qualcomm's true 4-band world domain (`02`, `pair=0x006f`, `dmn5=50`) includes all four 5 GHz bands.
   - Live `wificond` proof on boot before telephony registers (full sanitized log in [dumps/wificond_regdom_logs.txt](dumps/wificond_regdom_logs.txt)):
     ```text
     I wificond: 5Ghz non-DFS frequencies:
     I wificond: 5Ghz DFS frequencies: 5180 5200 5220 5240 5260 5280 5300 5320 5500 5520 5540 5560 5580 5600 5620 5640 5660 5680 5700 5720
     ```
     Notice `5745–5825 MHz` (ch 149–165) are completely absent.

2. **`WifiOverlay-common.apk` reverts to `"00"` on cellular loss:**
   - `config_wifi_revert_country_code_on_cellular_loss = true` (`mRevertCountryCodeOnCellularLoss: true`).
   - Whenever no SIM is inserted, Airplane Mode is enabled, or cellular signal temporarily drops to "No Service" while Wi-Fi is idle, `WifiCountryCode` reverts `wlan0` back to `"00"` and stops scanning ch 149–165.

3. **`WCNSS_qcom_cfg.ini` disables 802.11d beacon country learning:**
   - `g11dSupportEnabled=0` and `gCountryCodePriority=1` (see [dumps/WCNSS_qcom_cfg_reg.ini](dumps/WCNSS_qcom_cfg_reg.ini)).
   - Without a SIM, the driver will never adopt a country code from nearby AP beacons and remains stuck in Sharp's JP-like `"00"`.

### 3. Additional Country-Specific Findings in Sharp's `regdb.bin`
Comparing Sharp's `regdb.bin` against the stock Qualcomm regulatory table compiled into `qca_cld3_qca6390.ko` (see [dumps/regdb_vs_stock_driver.diff](dumps/regdb_vs_stock_driver.diff)):

| Country | 2.4 GHz in Sharp `regdb.bin` | 5 GHz in Sharp `regdb.bin` | Notes |
| --- | --- | --- | --- |
| **`00`** (OEM boot default) | ch 1–11 | 36–64, 100–144 (all passive/DFS) | **Sharp customized to mirror `JP`; ch 149–165 blocked** |
| **`JP`** | ch 1–14 | 36–64, 100–144 (DFS @160 MHz) | Standard Japan (no ch 149–165) |
| **`CN`** | ch 1–13 | 36–48, 52–64 (DFS), 149–165 (@80 MHz) | Standard China SRRC (ch 149–165 work; **ch 100–144 disabled**) |
| **`GB`/`DE`/EU (61 ETSI)** + `RU`/`SA`/`UA` | ch 1–13 | 36–64, 100–140 (DFS @160 MHz) | **Sharp stripped `5735–5875` (ch 149–165) & ch 144** vs stock driver |
| **`US` / `TW`** | ch 1–11 (30 dBm) | **All 25 channels** (36–64, 100–144 DFS@160, 149–165) | Drops 2.4 GHz ch 12–13 |
| **`HK` / `SG`** | ch 1–13 (20 dBm) | **All 25 channels** (36–64, 100–144 DFS@160, 149–165) | Full 2.4 GHz + full 5 GHz |
| **`NZ`** | **ch 1–13 (30 dBm)** | **All 25 channels** (36–64, 100–144 DFS@160, 149–165) | **Full 2.4 GHz (30 dBm) + full 5 GHz (24–30 dBm), no `NO-OUTDOOR`** |

---

## How the Persistent Fix Works

Disassembling `com.android.server.wifi.WifiCountryCode.pickCountryCode()` in Android 12's `/apex/com.android.wifi/javalib/service-wifi.jar` reveals the exact priority chain:

```java
// WifiSettingsConfigStore:
WIFI_DEFAULT_COUNTRY_CODE = new Key<>("wifi_default_country_code",
    WifiCountryCode.getOemDefaultCountryCode()); // "ro.boot.wificountrycode" -> "00"

// WifiCountryCode.pickCountryCode():
if (mOverrideCountryCode != null)  return mOverrideCountryCode;
if (mTelephonyCountryCode != null) return mTelephonyCountryCode;
return mSettingsConfigStore.get(WIFI_DEFAULT_COUNTRY_CODE);
```

And `IWifiManager.setDefaultCountryCode(String countryCode)` (binder transaction **`37`** on Android 12 / `service-wifi.jar`):
- Requires `android.permission.MANAGE_WIFI_COUNTRY_CODE` (automatically satisfied by `uid 0`).
- Writes `<string name="wifi_default_country_code">NZ</string>` into `/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml`.
- **Persists across reboots without needing temporary root again.**
- **Does not break SIM-based country switching:** whenever a SIM is registered, `mTelephonyCountryCode` still takes precedence; whenever no SIM is inserted or cellular service drops, Android falls back to `NZ` instead of Sharp's JP-restricted `00`.

### Why `NZ` instead of `"02"` or `"US"`?
- Linux `cfg80211` (`is_an_alpha2()` in `net/wireless/reg.c`) only accepts `"00"` or two ASCII letters (`A–Z`), so `regdb.bin`'s `"02"` is rejected by `nl80211`.
- `US` drops 2.4 GHz channels 12 and 13.
- **`NZ`** (verified identically in both Sharp's `regdb.bin` and the kernel's compiled-in `net/wireless/db.txt`) enables **all 13 2.4 GHz channels (1–13, 30 dBm)** and **all 25 5 GHz channels (36–48 active, 52–64 DFS, 100–144 DFS @160 MHz, 149–165 active at 30 dBm)** with no `NO-OUTDOOR` restriction. (`HK` and `SG` also enable all 13 + 25 channels, with 20 dBm on 2.4 GHz.)

---

## Step-by-Step Instructions

### Prerequisites
- Host machine with `adb` (and Python 3 if you want to run `scripts/inspect_regdb.py` on your own extracted firmware files).
- Temporary per-boot root on SH-51A (either bootless Magisk with Shell `uid 2000` granted, or `sud` + `ctxrun` from the GhostLock S3290 root chain).

### 1. Inspect current Wi-Fi country code state (read-only, no root needed)
```bash
./scripts/set_wifi_default_cc.sh inspect
```
Stock output:
```text
Wifi Country Code = CN          # (or 00 if no SIM)
mRevertCountryCodeOnCellularLoss: true
DefaultCountryCode(system property): 00
DefaultCountryCode(config store): 00
mDriverCountryCode: CN
mTelephonyCountryCode: CN
mOverrideCountryCode: null
```

### 2. Set the persistent default country code (`NZ`)
With temporary root active:
```bash
./scripts/set_wifi_default_cc.sh set NZ
```
Or run the underlying binder call directly on the device:
- **Via Magisk `su`:**
  ```bash
  adb shell "su -c '/system/bin/service call wifi 37 s16 NZ'"
  ```
- **Via GhostLock `sud` + `ctxrun`** (`sud` runs in `u:r:kernel:s0`, which `servicemanager` denies for `wifi_service`, so `ctxrun` transitions to `u:r:shell:s0` while keeping `uid 0`):
  ```bash
  adb shell "/data/local/tmp/su -c '/data/local/tmp/ctxrun u:r:shell:s0 /system/bin/service call wifi 37 s16 NZ'"
  ```

Expected result (`Result: Parcel(00000000 '....')`):
```text
DefaultCountryCode(system property): 00
DefaultCountryCode(config store): NZ
```
And `/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml` now contains:
```xml
<string name="wifi_default_country_code">NZ</string>
```

### 3. Reboot and verify (no root needed after reboot)
```bash
adb reboot
# After boot (with no SIM inserted, or in Airplane Mode with Wi-Fi enabled):
./scripts/set_wifi_default_cc.sh inspect
```
`DefaultCountryCode(config store)` remains `NZ`, and `cmd wifi get-country-code` reports `NZ` when no SIM is active.

### Revert to Stock (`00`)
```bash
./scripts/set_wifi_default_cc.sh revert
```

---

## Second Restriction: the Hotspot Refuses to Use 5 GHz

Fixing the country code makes 5 GHz **clients** work, but the **access point** stays on 2.4 GHz. That is a different gate, in a different layer, and it is also fixable without touching a partition.

### Symptom

- The Settings hotspot page has no "AP band" picker on this model, so the hotspot always comes up on 2.4 GHz.
- Starting it explicitly on 5 GHz fails and logs:
  ```text
  WifiApConfigUtil: Can not start softAp with 5GHz band, not supported.
  ```

### Root cause: two independent gates

**1. A framework resource, pinned by a second Sharp overlay**

`ApConfigUtil.isSoftAp5GhzSupported()` reads `R.bool.config_wifi5ghzSupport` from the `com.android.wifi.resources` package. On this device that package resolves to `false`, because:

| Overlay | Path | Priority | `config_wifi5ghzSupport` |
| --- | --- | --- | --- |
| `com.android.wifi.resources.sharp.commonall` | `/product` (Sharp) | **1000** | `false` |
| `com.android.wifi.resources.overlay.common` | `/product` (AOSP `WifiResCommon_Sys`) | 0 | `true` |
| AOSP `ServiceWifiResources` default | — | — | `false` |

The Sharp overlay wins, and it is `mIsMutable=false`, so `cmd overlay disable` cannot turn it off. Disabling it wholesale is not the fix either: it also carries 6 GHz support, `config_wifi_revert_country_code_on_cellular_loss`, SAE soft-AP support and the scan/RSSI arrays. `config_wifiSoftap5ghzSupported` stays `true` and is simply not consulted by `ApConfigUtil`.

The wifi service reads the boolean once, when its process starts, so nothing short of a reboot makes a new value visible to it.

**2. The Settings band picker is compiled shut for this model**

`WifiTetherApBandPreferenceController.isAvailable()` in `Settings-sharp-release.apk` switches on `ro.sh.devd`. Only `sd0a0`, `se0a0`, `se0m0` (and two others) are handled; this device reports `sd095`, which falls through to `false`, so the `ListPreference` is removed from the page. No resource overlay can unhide it, and `resetprop ro.sh.devd=...` would only last until the next boot and would also change what other Sharp apps do. The band is therefore set through the API instead (see below).

### Why `cmd overlay fabricate` looks like it works and then doesn't

`cmd overlay fabricate` is the obvious tool, and it does make `cmd overlay lookup` report `true` — until the next reboot, when the overlay is silently gone:

- `OverlayManagerShellCommand.runFabricate()` **hardcodes** the owning package to `com.android.shell`;
- `OverlayManagerService`'s constructor then runs, at every boot:
  ```java
  settings.removeIf(oi -> oi.isFabricated && SHELL_PKG.equals(oi.packageName));
  ```
  with `SHELL_PKG = "com.android.shell"`. Every shell-owned fabricated overlay is deleted during boot.

`OverlayManagerService.executeRequest()` skips the package-ownership check when the caller is **uid 0**, so a root process may register the same fabricated overlay under a package that is not filtered — `android`, which always exists. That overlay survives reboots.

### What the fix does

`scripts/src/Enable5GhzSoftAp.java` is a ~330-line helper that runs under `app_process` as uid 0 and talks to `IOverlayManager` / `IWifiManager` through reflection (with a hidden-API exemption), so it dexes against the JDK alone and bundles none of the framework:

1. **`overlay`** — builds `FabricatedOverlay("android", "Enable5GhzSoftAp", "com.android.wifi.resources")`, sets the overlayable `WifiCustomization`, sets `com.android.wifi.resources:bool/config_wifi5ghzSupport` to `TYPE_INT_BOOLEAN 1`, and registers **and enables** it in a single `OverlayManagerTransaction` (so a crash cannot leave a registered-but-disabled overlay behind).
2. **`band [channel]`** — reads the saved `SoftApConfiguration`, rewrites only the band/channel fields through the copy constructor, and writes it back with `IWifiManager.setSoftApConfiguration()`. SSID, passphrase, security type and every other field are carried over untouched and never printed.
3. **`status`** / **`revert`** — read back or unregister the overlay.

Everything it writes lives under `/data`: the overlay-manager store and `WifiConfigStoreSoftAp.xml`. No partition is written, no firmware is edited, the bootloader is never involved. Root is needed **once**, for the registration; after the reboot the overlay and the band persist on their own, so hotspot 5 GHz no longer depends on having root on that boot.

### Order matters

The wifi service caches `config_wifi5ghzSupport` at process start, so the two steps cannot be merged:

```bash
./scripts/enable_5ghz_softap.sh build      # host: javac + d8 -> scripts/build/Enable5GhzSoftAp.dex
./scripts/enable_5ghz_softap.sh apply      # root once: register + enable the overlay
adb reboot                                 # wifi service now sees config_wifi5ghzSupport = true
./scripts/enable_5ghz_softap.sh band 36    # move the saved hotspot to 5 GHz, channel 36
./scripts/enable_5ghz_softap.sh status     # overlay state + band, no SSID/passphrase
```

`apply` needs an active root channel (`ROOT_MODE=auto` picks Magisk `su` if present, otherwise `sud` + `ctxrun u:r:shell:s0`). It never reboots on its own.

### Band semantics on this build (measured, not assumed)

`WifiApConfigStore.sanitizePersistentApConfig()` normalises what is saved, and the result is verifiable in `/data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml`:

| You pass | `BandChannelMap` stored | Log |
| --- | --- | --- |
| `band 36` (explicit 5 GHz channel) | `Band = 2` (`BAND_5GHZ`), `Channel = 36` | — |
| `band 0` / `band` (ACS) | `Band = 3` (`BAND_2GHZ \| BAND_5GHZ`), `Channel = 0` | `WifiApConfigStore: Supplied ap config band without 2.4G, add allowing for 2.4GHz` |

So a 5 GHz-only configuration with ACS is widened by the framework to "both bands", presumably so the AP can fall back to 2.4 GHz if the driver cannot find a usable 5 GHz channel. **Passing an explicit channel is what pins the hotspot to 5 GHz**, which is why the example above uses `band 36` rather than a bare `band`.

Valid 5 GHz channels for `band <n>`: `36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144, 149, 153, 157, 161, 165`. Which of them the driver will actually accept still depends on the active country code (see the table above): with the SIM in, `CN` allows 36–48, 52–64 and 149–165 but blocks 100–144; without a SIM the default `NZ` allows all 25.

### How to verify the band the AP actually came up on

The Settings UI shows no band and no channel, and `WifiConfigStoreSoftAp.xml` only records what was *requested*. The authoritative answer is hostapd's own log, because with `hw_mode=any` / `channel=0` the ACS runs in the driver and reports its choice back:

```bash
adb logcat -d -b all | grep ' I hostapd' | grep -iE 'ACS|freq=|AP-ENABLED'
```

Measured on this device (`Band = 3`, `Channel = 0`, SIM in, country code `CN`), hotspot started from Settings:

```text
I hostapd : ACS: Offloading to driver
I hostapd : nl80211: ACS Results: PFreq: 5745 SFreq: 5765 BW: 80 VHT0: 155 VHT1: 0 HW_MODE: 2 EDMGCH: 0
I hostapd : wlan0: ACS-COMPLETED freq=5745 channel=149
I hostapd : wlan0: interface state HT_SCAN->ENABLED
I hostapd : wlan0: AP-ENABLED
I hostapd : wlan0: IEEE 802.11 driver had channel switch: freq=5745, ht=1, vht_ch=0x0, offset=1, width=3 (80 MHz), cf1=5775, cf2=0
```

How to read it: `HW_MODE: 2` is `HOSTAPD_MODE_IEEE80211A` (5 GHz), `freq=5745` is channel 149 (UNII-3), `BW: 80` with `cf1=5775` (channel 155) is an 80 MHz block at 149/80, and `dfs=0` means no radar wait before clients can associate. A 2.4 GHz fallback would instead print `HW_MODE: 1` and a `freq` in 2412–2472.

`dumpsys wifi` is *not* evidence here: `mCurrentSoftApConfiguration.mBand: 3` is the request, `mCurrentSoftApInfoMap` is empty while no client is connected, and `channel_frequency=0` in `mSoftApTetheredEvents` only fills in later. `iw` is not shipped in this image either.

### "Always 5 GHz": pin it once, and why there is no band switch in Settings

There is no band control in the hotspot UI on this model, so there is nothing to toggle: the page offers only the master switch, SSID, security, password and auto-off.

The preference does exist in the APK — `com.android.settings.wifi.tether.WifiTetherApBandPreferenceController`, key `wifi_tether_network_ap_band` — but its visibility is decided in code, not by a resource. `isAvailable()` switches on `ro.sh.devd` against an allowlist (`st095`, `st076`, `st066`, `se0m0`, `se0a0`, `sd0a0`); this device reports `sd095`, which is not in it, so the row is never added. An RRO can replace resources but cannot add code-gated UI, so an overlay cannot bring the row back either.

And even on the models where it *is* shown, the choices cannot pin 5 GHz. The arrays in this build are:

```text
array/wifi_ap_band          = ["1", "3"]                     # BAND_2GHZ, BAND_2GHZ|BAND_5GHZ
array/wifi_ap_band_summary  = [choose_2G, prefer_5G]
```

Two entries: "2.4 GHz only" and "2.4 + 5 GHz (prefer 5 GHz)". There is no 5 GHz-only entry — the strongest the UI can express is a preference, which an ACS driver may ignore.

So "always 5 GHz" is a stored-configuration property, not a UI setting, and it is set **once**:

```bash
./scripts/enable_5ghz_softap.sh band 149     # Band=2, Channel=149 in the XML
```

The channel is not optional: `sanitizePersistentApConfig()` widens a 5 GHz-only **ACS** request (`Channel=0`) back to `Band=3`, which is how the request turns into "both bands" and lets the driver fall back. A fixed channel is what makes `Band=2` stick.

After that nothing has to be run per boot. The FRRO is already persistent, and the stored `BandChannelMap` is what every later hotspot start reads. Editing SSID, security or password in Settings is safe: those controllers write `new SoftApConfiguration.Builder(getSoftApConfiguration()).setSsid(...)`, which carries band and channel across untouched. If something else does reset the map to dual-band ACS, re-run the one `band` command.

### Caveats

- **Do not `sed` the XML and then reboot cleanly.** `system_server` holds the config in memory and writes it back on shutdown, so the edit is overwritten. Use `setSoftApConfiguration()`; that is the only writer that also updates the in-memory copy.
- **Do not `force-softap-band` / `force-softap-channel`.** `cmd wifi` keeps those in memory only; they vanish with the next reboot and bypass nothing that persists.
- **`config_wifi5ghzSupport` is now `true` for every reader**, which is the point, but it also means anything else gated by that boolean (for example the Settings UI path that checks `WifiManager.is5GHzBandSupported()`) will now behave as on a 5 GHz-capable device. `revert` + reboot restores stock behaviour.
- The helper never starts a hotspot, never prints the SSID or passphrase, and never reads `/vendor`.

---

## Offline Firmware Analysis Tool (`scripts/inspect_regdb.py`)

No proprietary firmware binaries are shipped in this repository. To inspect your own device's QCA6390 `regdb.bin`, `qca_cld3_qca6390.ko`, or `bdwlan.e17`:

```bash
# Pull from your own device (with temporary root):
adb exec-out '/data/local/tmp/su -c "cat /vendor/firmware_mnt/image/qca6390/regdb.bin"' > regdb.bin
adb exec-out '/data/local/tmp/su -c "cat /vendor/firmware_mnt/image/qca6390/bdwlan.e17"' > bdwlan.e17
adb exec-out '/data/local/tmp/su -c "cat /vendor/lib/modules/qca_cld3_qca6390.ko"' > qca_cld3_qca6390.ko

# Decode regdb.bin, diff against stock driver, and verify BDF 5 GHz CTL edges:
python3 scripts/inspect_regdb.py regdb.bin --diff-ko qca_cld3_qca6390.ko --bdf bdwlan.e17
```

---

## Technical Note: Alternative RAM-Only `regdb.bin` Patch (Not Persistent)
For reference only: `regdb.bin` (19,348 bytes) is not RSA-signed — its integrity check is a 16-bit XOR checksum at offset `0x0000` (`word[0] = ~XOR(words[1..end]) = 0x8f6d`). Changing 1 byte at offset `0x0aca` from `0x6d` to `0x6f` (pointing `"00"` at Qualcomm's 4-band world domain `"02"`) and recomputing `word[0]` would make `"00"` itself allow all four 5 GHz bands (passive/NO-IR). However, because `/vendor/firmware_mnt` is read-only and must not be flashed on a locked bootloader, a bind-mount patch only survives until reboot and requires root + QCA6390 reload every boot — making `setDefaultCountryCode("NZ")` strictly superior.

---

## Repository Layout

```text
sh51a-wifi-regdom-fix/
├── .gitignore
├── README.md
├── scripts/
│   ├── inspect_regdb.py           # Pure-stdlib QCA6390 regdb.bin decoder, driver diff & BDF 5 GHz CTL checker
│   ├── set_wifi_default_cc.sh     # Host-side ADB inspect / set / revert helper using IWifiManager tx 37
│   ├── enable_5ghz_softap.sh      # Host-side build / apply / band / status / revert helper for the 5 GHz hotspot
│   └── src/
│       └── Enable5GhzSoftAp.java  # uid-0 app_process helper: fabricated overlay android:Enable5GhzSoftAp + SoftAp band
└── dumps/
    ├── wifi_hw_fw_info.txt        # Sanitized QCA6390 hardware, driver, FW & kernel config summary
    ├── regdb_decoded_summary.txt  # Decoded Sharp regdb.bin rules for 00/01/02/JP/CN/US/NZ/HK/SG/TW/KR/AU/GB/DE
    ├── regdb_vs_stock_driver.diff # All 5 GHz band differences between stock qca_cld3_qca6390.ko and Sharp regdb.bin
    ├── bdwlan_e17_5g_ctl.txt      # 5 GHz CTL band-edge power verification from bdwlan.e17
    ├── wificond_regdom_logs.txt   # Sanitized live wificond / dmesg / WifiCountryCode transition logs
    └── WCNSS_qcom_cfg_reg.ini     # Relevant regulatory / DFS / 11d settings from WCNSS_qcom_cfg.ini
```

### Privacy & Sanitization
Intentionally excluded from this repository:
- Device serial numbers, MAC addresses, BSSIDs, SSIDs, Wi-Fi PSKs, ICCID/IMEI/IMSI, IP addresses, and local host paths.
- Proprietary Qualcomm/Sharp firmware and system binaries (`regdb.bin`, `bdwlan.*`, `amss20.bin`, `qca_cld3_qca6390.ko`, `*.apk`, `*.jar`).
- Build output (`scripts/build/`, including the dex) is git-ignored — `enable_5ghz_softap.sh build` produces it locally.
