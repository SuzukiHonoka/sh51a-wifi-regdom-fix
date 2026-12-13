/*
 * Enable5GhzSoftAp — persistent 5 GHz soft-AP gate for Sharp AQUOS R5G
 *                   (DOCOMO SH-51A / S3290 / Android 12 / 03.00.06).
 *
 * Why this exists
 * ---------------
 * com.android.wifi.resources.sharp.commonall (WifiOverlay-common.apk, /product,
 * priority 1000, immutable) sets R.bool.config_wifi5ghzSupport = false.  The wifi
 * service caches that boolean when its process starts, and ApConfigUtil refuses
 * 5 GHz soft-AP bring-up while it is false:
 *
 *     "Can not start softAp with 5GHz band, not supported."
 *
 * Because the overlay is immutable it cannot be disabled with `cmd overlay`, and
 * disabling it wholesale would also flip 6 GHz support, country-code revert on
 * cellular loss, SAE soft-AP and the scan/RSSI arrays.  A runtime resource overlay
 * (RRO) on that single boolean is the surgical fix.
 *
 * Why `cmd overlay fabricate` is not enough
 * -----------------------------------------
 * OverlayManagerShellCommand hardcodes the owning package of a fabricated overlay
 * to "com.android.shell", and OverlayManagerService deletes every shell-owned
 * fabricated overlay in its constructor:
 *
 *     settings.removeIf(oi -> oi.isFabricated && SHELL_PKG.equals(oi.packageName))
 *
 * so the overlay exists until the next reboot and then silently disappears.
 * OverlayManagerService.executeRequest() skips the package-ownership check when
 * the caller is uid 0, so a root process can register the same fabricated overlay
 * under the "android" package instead.  "android" is never filtered, so the
 * overlay survives reboots and the wifi service sees the boolean at boot.
 *
 * What it changes on the device
 * -----------------------------
 * Only two things, both under /data:
 *   1. an overlay record in the overlay-manager store (packages.xml / overlays dir),
 *   2. the saved SoftApConfiguration band, through WifiManager/IWifiManager.
 * No partition writes, no firmware edits, no bootloader interaction.
 *
 * Everything is done through reflection with a hidden-API exemption, so this
 * class can be dexed against the JDK only: no Android 12 stubs, no android.jar
 * mismatch, nothing of the framework is bundled into the shipped dex.
 *
 * Run it with:
 *
 *     CLASSPATH=/data/local/tmp/enable5ghz.dex \
 *         /system/bin/app_process /system/bin Enable5GhzSoftAp <mode> [arg]
 *
 * as uid 0 (app_process keeps the uid of its parent).  Modes:
 *
 *     overlay            register + enable android:Enable5GhzSoftAp
 *     revert             unregister it
 *     band [channel]     set the saved hotspot to 5 GHz (channel 0 = ACS, which the
 *                        framework then widens to 2.4+5 GHz; pass a channel to pin it)
 *     status             print overlay state + saved band/channel
 *
 * Deliberately never prints the hotspot SSID or passphrase.
 */

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

public final class Enable5GhzSoftAp {

    private static final String TARGET_PACKAGE = "com.android.wifi.resources";
    private static final String OVERLAY_PACKAGE = "android";
    private static final String OVERLAY_NAME = "Enable5GhzSoftAp";
    private static final String OVERLAYABLE = "WifiCustomization";
    private static final String RESOURCE_KEY =
            "com.android.wifi.resources:bool/config_wifi5ghzSupport";
    private static final int TYPE_INT_BOOLEAN = 0x12;
    private static final int USER_SYSTEM = 0;

    private static final int BAND_2GHZ = 1;
    private static final int BAND_5GHZ = 2;
    /** Android 12: BAND_ANY. A single-band 5 GHz config with ACS is widened to this. */
    private static final int BAND_ANY = 3;

    private Enable5GhzSoftAp() {
    }

    public static void main(String[] args) {
        String mode = args.length == 0 ? "status" : args[0];
        try {
            exemptHiddenApis();
            if ("overlay".equals(mode)) {
                registerOverlay();
            } else if ("revert".equals(mode)) {
                unregisterOverlay();
            } else if ("band".equals(mode)) {
                int channel = args.length > 1 ? parseInt(args[1], 0) : 0;
                setSoftApBand(channel);
            } else if ("status".equals(mode)) {
                printOverlayState();
                printSoftApState();
            } else {
                out("usage: Enable5GhzSoftAp overlay|revert|band [channel]|status");
                System.exit(2);
            }
        } catch (Throwable t) {
            out("error: " + describe(t));
            Throwable cause = t.getCause();
            while (cause != null) {
                out("cause: " + describe(cause));
                cause = cause.getCause();
            }
            System.exit(1);
        }
    }

    /* ------------------------------------------------------------------ overlay */

    private static void registerOverlay() throws Exception {
        Class<?> foBuilder = Class.forName("android.content.om.FabricatedOverlay$Builder");
        Class<?> txBuilder = Class.forName("android.content.om.OverlayManagerTransaction$Builder");
        Class<?> idClass = Class.forName("android.content.om.OverlayIdentifier");

        // FabricatedOverlay.Builder(owningPackage, overlayName, targetPackage).
        // "android" is the whole point: it is not the package OMS filters at boot.
        Object builder = foBuilder.getConstructor(String.class, String.class, String.class)
                .newInstance(OVERLAY_PACKAGE, OVERLAY_NAME, TARGET_PACKAGE);
        builder = invoke(builder, "setTargetOverlayable", OVERLAYABLE);
        // setResourceValue(resource, ResTable_type, value); 0x12 is TYPE_INT_BOOLEAN.
        builder = invoke(builder, "setResourceValue", RESOURCE_KEY, TYPE_INT_BOOLEAN, 1);
        Object fabricated = invoke(builder, "build");

        Object id = idClass.getConstructor(String.class, String.class)
                .newInstance(OVERLAY_PACKAGE, OVERLAY_NAME);

        // Register and enable in one atomic transaction, so a half-applied state
        // (registered but disabled) cannot survive a crash in between.
        Object tx = txBuilder.getConstructor().newInstance();
        tx = invoke(tx, "registerFabricatedOverlay", fabricated);
        tx = invoke(tx, "setEnabled", id, Boolean.TRUE);
        invoke(overlayManager(), "commit", invoke(tx, "build"));

        out("overlay: registered and enabled " + OVERLAY_PACKAGE + ":" + OVERLAY_NAME);
        printOverlayState();
    }

    private static void unregisterOverlay() throws Exception {
        Class<?> txBuilder = Class.forName("android.content.om.OverlayManagerTransaction$Builder");
        Class<?> idClass = Class.forName("android.content.om.OverlayIdentifier");

        Object id = idClass.getConstructor(String.class, String.class)
                .newInstance(OVERLAY_PACKAGE, OVERLAY_NAME);
        Object tx = txBuilder.getConstructor().newInstance();
        tx = invoke(tx, "unregisterFabricatedOverlay", id);
        invoke(overlayManager(), "commit", invoke(tx, "build"));

        out("overlay: unregistered " + OVERLAY_PACKAGE + ":" + OVERLAY_NAME);
        printOverlayState();
    }

    private static Object overlayManager() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        Object binder = serviceManager.getMethod("getService", String.class)
                .invoke(null, "overlay");
        if (binder == null) {
            throw new IllegalStateException("overlay service is not registered");
        }
        Class<?> stub = Class.forName("android.content.om.IOverlayManager$Stub");
        return stub.getMethod("asInterface", Class.forName("android.os.IBinder"))
                .invoke(null, binder);
    }

    /**
     * Prints only the state of our own overlay: presence, enabled flag, and the
     * resolved value the wifi process will observe on its next start.
     */
    private static void printOverlayState() throws Exception {
        Class<?> idClass = Class.forName("android.content.om.OverlayIdentifier");
        Object id = idClass.getConstructor(String.class, String.class)
                .newInstance(OVERLAY_PACKAGE, OVERLAY_NAME);
        Object info = invoke(overlayManager(), "getOverlayInfoByIdentifier", id, USER_SYSTEM);
        if (info == null) {
            out("overlay_present=false");
            out("overlay_enabled=false");
            return;
        }
        out("overlay_present=true");
        out("overlay_enabled=" + String.valueOf(invoke(info, "isEnabled")));
        Object mutable = tryInvoke(info, "isMutable");
        if (mutable != null) {
            out("overlay_mutable=" + String.valueOf(mutable));
        }
    }

    /* --------------------------------------------------------------------- band */

    /**
     * Rewrites only the band/channel fields of the saved SoftApConfiguration.
     * The copy constructor keeps SSID, passphrase, security type and every other
     * field byte-identical, so nothing secret is touched or printed.
     */
    private static void setSoftApBand(int channel) throws Exception {
        if (channel != 0 && !is5ghzChannel(channel)) {
            throw new IllegalArgumentException("channel " + channel
                    + " is not a 5 GHz channel; use 0 for ACS or one of "
                    + "36,40,44,48,52,56,60,64,100,104,108,112,116,120,124,128,132,136,140,144,149,153,157,161,165");
        }
        Object wifi = wifiManager();
        Object current = invoke(wifi, "getSoftApConfiguration");
        if (current == null) {
            throw new IllegalStateException(
                    "no saved SoftApConfiguration yet; turn the hotspot on once and off again, then rerun");
        }

        Class<?> configClass = Class.forName("android.net.wifi.SoftApConfiguration");
        Class<?> builderClass = Class.forName("android.net.wifi.SoftApConfiguration$Builder");
        Object builder = builderClass.getConstructor(configClass).newInstance(current);
        if (channel == 0) {
            builder = invoke(builder, "setBand", BAND_5GHZ);
        } else {
            builder = invoke(builder, "setChannel", channel, BAND_5GHZ);
        }
        Object updated = invoke(builder, "build");

        Object accepted = invoke(wifi, "setSoftApConfiguration", updated, (Object) null);
        out("set_softap_accepted=" + String.valueOf(accepted));
        Object after = invoke(wifi, "getSoftApConfiguration");
        printBand(after);
    }

    private static void printSoftApState() throws Exception {
        Object wifi = wifiManager();
        Object config = invoke(wifi, "getSoftApConfiguration");
        if (config == null) {
            out("softap_config=none");
            return;
        }
        printBand(config);
        // Not printed: WifiManager.is5GHzBandSupported() answers from the chipset
        // capability, not from config_wifi5ghzSupport, so it is true either way and
        // would only look like evidence that the overlay is not needed.
    }

    private static void printBand(Object config) throws Exception {
        if (config == null) {
            out("softap_config=none");
            return;
        }
        Object band = tryInvoke(config, "getBand");
        Object channel = tryInvoke(config, "getChannel");
        int b = band == null ? -1 : ((Number) band).intValue();
        int c = channel == null ? -1 : ((Number) channel).intValue();
        if (band != null) {
            out("softap_band=" + b + (b == BAND_5GHZ ? " (5GHz)"
                    : b == BAND_2GHZ ? " (2.4GHz)"
                    : b == BAND_ANY ? " (2.4+5GHz)" : " (other)"));
        }
        if (channel != null) {
            out("softap_channel=" + c + (c == 0 ? " (ACS)" : ""));
        }
        if (b == BAND_ANY && c == 0) {
            // WifiApConfigStore.sanitizePersistentApConfig() widens a 5 GHz-only
            // request with ACS to both bands; an explicit channel is not widened.
            out("note: band was widened to 2.4+5 GHz; pass an explicit channel"
                    + " (e.g. band 36) to pin the hotspot to 5 GHz");
        }
    }

    private static boolean is5ghzChannel(int channel) {
        return (channel >= 36 && channel <= 64)
                || (channel >= 100 && channel <= 144)
                || (channel >= 149 && channel <= 165);
    }

    /* -------------------------------------------------------------- wifi service */

    /**
     * Prefers the wifi binder directly (no ActivityThread, no Looper, no Context),
     * and falls back to WifiManager through the system context if the AIDL proxy
     * cannot be reached from this process.
     */
    private static Object wifiManager() throws Exception {
        Object viaBinder = null;
        try {
            viaBinder = wifiManagerBinder();
        } catch (Throwable t) {
            out("wifi_binder_unavailable=" + describe(t));
        }
        if (viaBinder != null) {
            out("wifi_path=binder");
            return viaBinder;
        }
        Object viaContext = wifiManagerContext();
        out("wifi_path=context");
        return viaContext;
    }

    private static Object wifiManagerBinder() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        Object binder = serviceManager.getMethod("getService", String.class)
                .invoke(null, "wifi");
        if (binder == null) {
            return null;
        }
        Class<?> stub = Class.forName("android.net.wifi.IWifiManager$Stub");
        return stub.getMethod("asInterface", Class.forName("android.os.IBinder"))
                .invoke(null, binder);
    }

    private static Object wifiManagerContext() throws Exception {
        Class<?> looperClass = Class.forName("android.os.Looper");
        try {
            looperClass.getMethod("prepareMainLooper").invoke(null);
        } catch (Throwable ignored) {
            // A looper already exists in this process; nothing to do.
        }
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Object context = thread.getClass().getMethod("getSystemContext").invoke(thread);
        return context.getClass().getMethod("getSystemService", String.class)
                .invoke(context, "wifi");
    }

    /* ---------------------------------------------------------------- reflection */

    /**
     * The overlay and soft-AP builders are hidden API, so a class loaded from the
     * app class loader is denied direct access.  Going through Class's own methods
     * makes the reflective caller look like platform code, which lets
     * VMRuntime.setHiddenApiExemptions() lift the policy for the whole process.
     */
    private static void exemptHiddenApis() {
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod(
                    "getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntime = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(
                    vmRuntime, "getRuntime", new Class<?>[0]);
            Method setExemptions = (Method) getDeclaredMethod.invoke(
                    vmRuntime, "setHiddenApiExemptions", new Class<?>[]{String[].class});
            Object runtime = getRuntime.invoke(null);
            setExemptions.invoke(runtime, (Object) new String[]{"L"});
            out("hidden_api=exempt");
        } catch (Throwable t) {
            out("hidden_api=policy_default (" + describe(t) + ")");
        }
    }

    private static Object invoke(Object target, String name, Object... args)
            throws Exception {
        if (target == null) {
            throw new IllegalStateException("cannot call " + name + " on null");
        }
        Method method = findMethod(target.getClass(), name, args.length);
        if (method == null) {
            throw new NoSuchMethodException(target.getClass().getName()
                    + "." + name + "/" + args.length);
        }
        return method.invoke(target, args);
    }

    private static Object tryInvoke(Object target, String name, Object... args) {
        try {
            return invoke(target, name, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method findMethod(Class<?> type, String name, int argc) {
        for (Method method : type.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == argc) {
                return method;
            }
        }
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == argc) {
                    try {
                        method.setAccessible(true);
                    } catch (Throwable ignored) {
                        // Public members of package-private classes still invoke.
                    }
                    return method;
                }
            }
        }
        return null;
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return t.getClass().getName() + (message == null ? "" : ": " + message);
    }

    private static int parseInt(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void out(String line) {
        System.out.println(line);
    }
}
