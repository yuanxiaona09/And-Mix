package dev.amautomix.diagnostics;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

/** Persisted feature settings shared between the launcher UI and the module
 *  running inside Apple Music. The UI writes these preferences; the hook reads
 *  them through SettingsProvider (cross-process) or the explicit broadcast. */
public final class ModuleSettings {
    public static final String PREFS = "automix_settings";
    public static final String AUTO_MIX = "auto_mix";
    public static final String AUTO_MIX_MODE = "auto_mix_mode";
    public static final String UPDATED_AT = "updated_at";
    public static final String MODE_26 = "26";
    public static final String MODE_27 = "27";
    public static final String MODE_NATIVE = "native";
    public static final String HQ_RESAMPLE = "hq_resample";
    public static final String EXCLUSIVE = "exclusive";
    public static final String PRESET_RATE = "preset_rate";
    public static final String EXCLUSIVE_RATE = "exclusive_rate";
    public static final String OUTPUT_BITS = "output_bits";
    public static final String RESAMPLE_ENGINE = "resample_engine";
    public static final String EXCLUSIVE_VOL_MODE = "exclusive_vol_mode";
    public static final String EXCLUSIVE_ULTRASONIC_KEEPALIVE = "exclusive_ultrasonic_keepalive";
    public static final String ENGINE_SOXR = "soxr";
    public static final String ENGINE_KAISER = "kaiser";
    public static final String VOL_MODE_HARDWARE = "hardware";
    public static final String VOL_MODE_DIGITAL = "digital";
    public static final String VOL_MODE_FIXED_0DB = "fixed0db";
    public static final String ACTION = "dev.amautomix.experimental.SETTINGS";
    public static final String ACTION_STATUS_REQUEST = "dev.amautomix.experimental.STATUS_REQUEST";
    public static final String ACTION_STATUS_REPLY = "dev.amautomix.experimental.STATUS_REPLY";
    public static final String ACTION_SET_DAC_VOLUME = "dev.amautomix.experimental.SET_DAC_VOLUME";
    public static final String ACTION_USB_PERMISSION = "dev.amautomix.experimental.USB_PERMISSION";
    public static final String ACTION_EXPORT_LOG = "dev.amautomix.experimental.EXPORT_LOG";
    public static final String ACTION_EXPORT_LOG_REPLY = "dev.amautomix.experimental.EXPORT_LOG_REPLY";
    public static final String EXTRA_LOG_TOKEN = "log_token";
    public static final String EXTRA_LOG_OK = "log_ok";
    public static final String EXTRA_LOG_ERROR = "log_error";
    public static final String EXTRA_LOG_BYTES = "log_bytes";
    public static final String EXTRA_LOG_FILE = "log_file";
    public static final String EXTRA_EXCLUSIVE_ACTIVE = "exclusive_active";
    public static final String EXTRA_ULTRASONIC_KEEPALIVE_ACTIVE = "exclusive_ultrasonic_keepalive_active";
    public static final String EXTRA_BITPERFECT_ACTIVE = "bitperfect_active";
    public static final String EXTRA_BP_DIRECT = "bp_direct";
    public static final String EXTRA_EXCLUSIVE_MODE = "exclusive_mode";
    public static final String EXTRA_USB_GRANTED = "usb_granted";
    public static final String EXTRA_DAC_CONNECTED = "dac_connected";
    public static final String EXTRA_DAC_NAME = "dac_name";
    public static final String EXTRA_CORE_VERSION = "core_version";
    public static final String EXTRA_EXCLUSIVE_NOTE = "exclusive_note";
    public static final String EXTRA_NATIVE_CROSSFADE_ON = "native_crossfade_on";
    public static final String EXTRA_HIRES_LOSSLESS_ON = "hires_lossless_on";
    public static final String EXTRA_DOLBY_ATMOS_ON = "dolby_atmos_on";
    public static final String EXTRA_VOL_MODE = "exclusive_vol_mode";
    public static final String EXTRA_VOL_PERCENT = "exclusive_vol_percent";
    public static final String EXTRA_HW_VOL_ACTIVE = "exclusive_hw_vol_active";
    public static final String EXTRA_HW_VOL_UNSUPPORTED = "exclusive_hw_vol_unsupported";
    public static final String EXTRA_HW_VOL_DB = "exclusive_hw_vol_db";
    public static final String GLOBAL_KEY = "amautomix_settings";

    public static final int RATE_AUTO = 0;
    public static final int RATE_44100 = 44_100;
    public static final int RATE_48000 = 48_000;
    public static final int RATE_88200 = 88_200;
    public static final int RATE_96000 = 96_000;
    public static final int RATE_176400 = 176_400;
    public static final int RATE_192000 = 192_000;

    public record Snapshot(boolean autoMix, boolean hqResample, boolean exclusive,
                           int presetRate, int exclusiveRate, String outputBits,
                           String resampleEngine, String exclusiveVolMode,
                           String autoMixMode, long updatedAt,
                           boolean exclusiveUltrasonicKeepAlive) {
        public Snapshot {
            if (MODE_NATIVE.equalsIgnoreCase(autoMixMode)) {
                autoMixMode = MODE_NATIVE;
                autoMix = false;
            } else if (MODE_27.equalsIgnoreCase(autoMixMode)) {
                autoMixMode = MODE_27;
                autoMix = true;
            } else if (MODE_26.equalsIgnoreCase(autoMixMode)) {
                autoMixMode = MODE_26;
                autoMix = true;
            } else {
                autoMixMode = autoMix ? MODE_26 : MODE_NATIVE;
            }
            // Core constraint: AutoMix (26 or 27) + Exclusive forces HQ Resample ON.
            if (autoMix && exclusive) hqResample = true;
            // Note: exclusiveUltrasonicKeepAlive preserves the user's remembered preference
            // across Exclusive OFF/ON cycles; runtime activation is gated by Exclusive being ON.
            if (outputBits == null || outputBits.isEmpty()) outputBits = "auto";
            if (!ENGINE_KAISER.equalsIgnoreCase(resampleEngine)) resampleEngine = ENGINE_SOXR;
            else resampleEngine = ENGINE_KAISER;
            if (VOL_MODE_DIGITAL.equalsIgnoreCase(exclusiveVolMode)) exclusiveVolMode = VOL_MODE_DIGITAL;
            else if (VOL_MODE_FIXED_0DB.equalsIgnoreCase(exclusiveVolMode)) exclusiveVolMode = VOL_MODE_FIXED_0DB;
            else exclusiveVolMode = VOL_MODE_HARDWARE;
            if (updatedAt < 0L) updatedAt = 0L;
        }

        public Snapshot(boolean autoMix, boolean hqResample, boolean exclusive,
                        int presetRate, int exclusiveRate, String outputBits,
                        String resampleEngine, String exclusiveVolMode,
                        String autoMixMode, long updatedAt) {
            this(autoMix, hqResample, exclusive, presetRate, exclusiveRate, outputBits,
                    resampleEngine, exclusiveVolMode, autoMixMode, updatedAt, false);
        }

        public Snapshot(boolean autoMix, boolean hqResample, boolean exclusive,
                        int presetRate, int exclusiveRate, String outputBits,
                        String resampleEngine, String exclusiveVolMode,
                        String autoMixMode) {
            this(autoMix, hqResample, exclusive, presetRate, exclusiveRate, outputBits,
                    resampleEngine, exclusiveVolMode, autoMixMode, 0L, false);
        }

        public Snapshot(boolean autoMix, boolean hqResample, boolean exclusive,
                        int presetRate, int exclusiveRate, String outputBits,
                        String resampleEngine, String exclusiveVolMode) {
            this(autoMix, hqResample, exclusive, presetRate, exclusiveRate, outputBits,
                    resampleEngine, exclusiveVolMode, autoMix ? MODE_26 : MODE_NATIVE, 0L);
        }

        public Snapshot(boolean autoMix, boolean hqResample, boolean exclusive,
                        int presetRate, int exclusiveRate, String outputBits,
                        String resampleEngine) {
            this(autoMix, hqResample, exclusive, presetRate, exclusiveRate, outputBits,
                    resampleEngine, VOL_MODE_HARDWARE, autoMix ? MODE_26 : MODE_NATIVE, 0L);
        }

        public Snapshot(boolean autoMix, boolean hqResample, boolean exclusive,
                        int presetRate, int exclusiveRate, String outputBits) {
            this(autoMix, hqResample, exclusive, presetRate, exclusiveRate, outputBits,
                    ENGINE_SOXR, VOL_MODE_HARDWARE, autoMix ? MODE_26 : MODE_NATIVE, 0L);
        }

        public boolean isCore27() {
            return MODE_27.equals(autoMixMode);
        }

        public boolean isCore26() {
            return MODE_26.equals(autoMixMode);
        }

        public boolean isNative() {
            return MODE_NATIVE.equals(autoMixMode);
        }

        public boolean hqResampleLocked() {
            return autoMix && exclusive;
        }

        public Snapshot withExclusive(boolean nextExclusive) {
            return new Snapshot(autoMix, hqResample, nextExclusive,
                    presetRate, exclusiveRate, outputBits, resampleEngine, exclusiveVolMode, autoMixMode, updatedAt,
                    exclusiveUltrasonicKeepAlive);
        }

        public Snapshot withUpdatedAt(long ts) {
            return new Snapshot(autoMix, hqResample, exclusive,
                    presetRate, exclusiveRate, outputBits, resampleEngine, exclusiveVolMode, autoMixMode, ts,
                    exclusiveUltrasonicKeepAlive);
        }

        public Snapshot withExclusiveUltrasonicKeepAlive(boolean enabled) {
            return new Snapshot(autoMix, hqResample, exclusive,
                    presetRate, exclusiveRate, outputBits, resampleEngine, exclusiveVolMode, autoMixMode, updatedAt,
                    enabled);
        }

        public Snapshot touch() {
            return withUpdatedAt(System.currentTimeMillis());
        }

        public int resolveRate(int fallback) {
            return presetRate == RATE_AUTO || presetRate <= 0 ? fallback : presetRate;
        }

        /** Resolves the HQ resampler target rate.
         *  - Explicit user selection (presetRate > 0) always wins.
         *  - Auto (presetRate == 0):
         *      * Exclusive + AutoMix ON: 48 kHz (AutoMix lossless ceiling is 48 kHz).
         *      * Exclusive + AutoMix OFF: 96 kHz.
         *      * Non-exclusive: follows Android system mix rate. */
        public int resolveHqTargetRate(int systemMixRate) {
            return resolveHqTargetRate(systemMixRate, autoMix);
        }

        public int resolveHqTargetRate(int systemMixRate, boolean effectiveAutoMix) {
            if (presetRate > 0) return presetRate;
            if (exclusive) return effectiveAutoMix ? RATE_48000 : RATE_96000;
            return systemMixRate > 0 ? systemMixRate : RATE_48000;
        }

        public int resolveExclusiveRate() {
            return exclusiveRate > 0 ? exclusiveRate : FeatureSwitches.DEFAULT_EXCLUSIVE_RATE;
        }
    }

    private ModuleSettings() {}

    public static Snapshot read(SharedPreferences preferences) {
        boolean am = preferences.getBoolean(AUTO_MIX, true);
        String mode = preferences.getString(AUTO_MIX_MODE, null);
        long ts = 0L;
        try { ts = preferences.getLong(UPDATED_AT, 0L); } catch (ClassCastException ignored) {}
        return new Snapshot(
                am,
                preferences.getBoolean(HQ_RESAMPLE, false),
                preferences.getBoolean(EXCLUSIVE, false),
                preferences.getInt(PRESET_RATE, RATE_AUTO),
                preferences.getInt(EXCLUSIVE_RATE, FeatureSwitches.DEFAULT_EXCLUSIVE_RATE),
                preferences.getString(OUTPUT_BITS, "auto"),
                preferences.getString(RESAMPLE_ENGINE, ENGINE_SOXR),
                preferences.getString(EXCLUSIVE_VOL_MODE, VOL_MODE_HARDWARE),
                mode,
                ts,
                preferences.getBoolean(EXCLUSIVE_ULTRASONIC_KEEPALIVE, false));
    }

    public static void write(SharedPreferences preferences, Snapshot snapshot) {
        if (preferences == null || snapshot == null) return;
        preferences.edit()
                .putBoolean(AUTO_MIX, snapshot.autoMix())
                .putString(AUTO_MIX_MODE, snapshot.autoMixMode())
                .putBoolean(HQ_RESAMPLE, snapshot.hqResample())
                .putBoolean(EXCLUSIVE, snapshot.exclusive())
                .putInt(PRESET_RATE, snapshot.presetRate())
                .putInt(EXCLUSIVE_RATE, snapshot.exclusiveRate())
                .putString(OUTPUT_BITS, snapshot.outputBits())
                .putString(RESAMPLE_ENGINE, snapshot.resampleEngine())
                .putString(EXCLUSIVE_VOL_MODE, snapshot.exclusiveVolMode())
                .putBoolean(EXCLUSIVE_ULTRASONIC_KEEPALIVE, snapshot.exclusiveUltrasonicKeepAlive())
                .putLong(UPDATED_AT, snapshot.updatedAt())
                .apply();
    }

    public static String serialize(Snapshot snapshot) {
        return AUTO_MIX + "=" + (snapshot.autoMix() ? "1" : "0")
                + ";" + AUTO_MIX_MODE + "=" + snapshot.autoMixMode()
                + ";" + HQ_RESAMPLE + "=" + (snapshot.hqResample() ? "1" : "0")
                + ";" + EXCLUSIVE + "=" + (snapshot.exclusive() ? "1" : "0")
                + ";" + PRESET_RATE + "=" + snapshot.presetRate()
                + ";" + EXCLUSIVE_RATE + "=" + snapshot.exclusiveRate()
                + ";" + OUTPUT_BITS + "=" + snapshot.outputBits()
                + ";" + RESAMPLE_ENGINE + "=" + snapshot.resampleEngine()
                + ";" + EXCLUSIVE_VOL_MODE + "=" + snapshot.exclusiveVolMode()
                + ";" + EXCLUSIVE_ULTRASONIC_KEEPALIVE + "=" + (snapshot.exclusiveUltrasonicKeepAlive() ? "1" : "0")
                + ";" + UPDATED_AT + "=" + snapshot.updatedAt();
    }

    public static Snapshot parse(String value) {
        if (value == null || value.isEmpty()) return null;
        boolean autoMix = false, hq = false, exclusive = false, ultrasonicKeepAlive = false;
        int preset = RATE_AUTO, exclusiveRate = FeatureSwitches.DEFAULT_EXCLUSIVE_RATE;
        String bits = "auto";
        String engine = ENGINE_SOXR;
        String volMode = VOL_MODE_HARDWARE;
        String mode = null;
        long updatedAt = 0L;
        boolean sawAny = false;
        for (String part : value.trim().split(";")) {
            int at = part.indexOf('=');
            if (at <= 0) continue;
            String key = part.substring(0, at).trim();
            String raw = part.substring(at + 1).trim();
            switch (key) {
                case AUTO_MIX -> { autoMix = "1".equals(raw); sawAny = true; }
                case AUTO_MIX_MODE -> { mode = raw; sawAny = true; }
                case HQ_RESAMPLE -> { hq = "1".equals(raw); sawAny = true; }
                case EXCLUSIVE -> { exclusive = "1".equals(raw); sawAny = true; }
                case PRESET_RATE -> { preset = parseInt(raw, RATE_AUTO); sawAny = true; }
                case EXCLUSIVE_RATE -> { exclusiveRate = parseInt(raw, FeatureSwitches.DEFAULT_EXCLUSIVE_RATE); sawAny = true; }
                case OUTPUT_BITS -> { bits = raw; sawAny = true; }
                case RESAMPLE_ENGINE -> { engine = raw; sawAny = true; }
                case EXCLUSIVE_VOL_MODE -> { volMode = raw; sawAny = true; }
                case EXCLUSIVE_ULTRASONIC_KEEPALIVE -> { ultrasonicKeepAlive = "1".equals(raw); sawAny = true; }
                case UPDATED_AT -> { updatedAt = parseLong(raw, 0L); sawAny = true; }
                default -> { }
            }
        }
        return sawAny ? new Snapshot(autoMix, hq, exclusive, preset, exclusiveRate, bits, engine, volMode, mode, updatedAt, ultrasonicKeepAlive) : null;
    }

    /** Reads through the exported provider; returns null when unavailable. */
    public static Snapshot readProvider(Context context) {
        if (context == null) return null;
        try {
            var uri = android.net.Uri.parse("content://dev.amautomix.experimental.settings");
            var extras = new Bundle();
            var bundle = context.getContentResolver().call(uri, "get", null, extras);
            if (bundle == null) return null;
            return fromBundle(bundle);
        } catch (RuntimeException failure) {
            android.util.Log.e("AMAutoMixDiag", "tahoe-settings-provider-error "
                    + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            return null;
        }
    }

    /** Best-effort write-back to the exported SettingsProvider so changes made
     *  from the embedded Apple Music dialog stay in sync with the launcher app. */
    public static boolean writeProvider(Context context, Snapshot snapshot) {
        if (context == null || snapshot == null) return false;
        try {
            var uri = android.net.Uri.parse("content://dev.amautomix.experimental.settings");
            var bundle = toBundle(snapshot);
            var reply = context.getContentResolver().call(uri, "put", null, bundle);
            return reply != null && reply.getBoolean("ok", false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Picks the non-null snapshot with the newest {@code updatedAt} timestamp
     *  (keeping the earlier candidate on a tie). */
    public static Snapshot pickNewest(Snapshot... candidates) {
        Snapshot best = null;
        if (candidates == null) return null;
        for (Snapshot s : candidates) {
            if (s == null) continue;
            if (best == null || s.updatedAt() > best.updatedAt()) {
                best = s;
            }
        }
        return best;
    }

    /** Reads through the exported provider, Settings.Global, and the host-app
     *  local mirror file, selecting whichever snapshot was updated most recently. */
    public static Snapshot read(Context context) {
        return pickNewest(readProvider(context), readGlobal(context), readLocalMirror(context));
    }

    /** Cross-package fallback that survives process restarts and vendor
     *  broadcast blocks. Written by the launcher, world-readable. */
    public static Snapshot readGlobal(Context context) {
        try {
            String value = android.provider.Settings.Global.getString(context.getContentResolver(), GLOBAL_KEY);
            return parse(value);
        } catch (RuntimeException failure) {
            return null;
        }
    }

    public static void publishGlobal(Context context, Snapshot snapshot) {
        try {
            android.provider.Settings.Global.putString(context.getContentResolver(), GLOBAL_KEY, serialize(snapshot));
        } catch (RuntimeException failure) {
            android.util.Log.e("AMAutoMixDiag", "tahoe-settings-global-write-error "
                    + failure.getClass().getSimpleName());
        }
    }

    /** Host-app local mirror file so broadcast/remote settings survive cold
     *  restarts even on OEM ROMs that block ContentProvider and lack
     *  WRITE_SECURE_SETTINGS. */
    public static Snapshot readLocalMirror(Context context) {
        if (context == null) return null;
        try {
            java.io.File dir = context.getExternalFilesDir(null);
            if (dir == null) return null;
            java.io.File file = new java.io.File(dir, "amautomix_settings.txt");
            if (!file.isFile() || file.length() <= 0 || file.length() > 4096) return null;
            String raw = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            return parse(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static void writeLocalMirror(Context context, Snapshot snapshot) {
        if (context == null || snapshot == null) return;
        try {
            java.io.File dir = context.getExternalFilesDir(null);
            if (dir == null) return;
            java.io.File file = new java.io.File(dir, "amautomix_settings.txt");
            try (var out = new java.io.FileOutputStream(file, false)) {
                out.write(serialize(snapshot).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
            // Best effort only.
        }
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException failure) {
            return fallback;
        }
    }

    private static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException failure) {
            return fallback;
        }
    }

    public static Bundle toBundle(Snapshot snapshot) {
        var bundle = new Bundle();
        bundle.putBoolean(AUTO_MIX, snapshot.autoMix());
        bundle.putString(AUTO_MIX_MODE, snapshot.autoMixMode());
        bundle.putBoolean(HQ_RESAMPLE, snapshot.hqResample());
        bundle.putBoolean(EXCLUSIVE, snapshot.exclusive());
        bundle.putInt(PRESET_RATE, snapshot.presetRate());
        bundle.putInt(EXCLUSIVE_RATE, snapshot.exclusiveRate());
        bundle.putString(OUTPUT_BITS, snapshot.outputBits());
        bundle.putString(RESAMPLE_ENGINE, snapshot.resampleEngine());
        bundle.putString(EXCLUSIVE_VOL_MODE, snapshot.exclusiveVolMode());
        bundle.putBoolean(EXCLUSIVE_ULTRASONIC_KEEPALIVE, snapshot.exclusiveUltrasonicKeepAlive());
        bundle.putLong(UPDATED_AT, snapshot.updatedAt());
        return bundle;
    }

    public static Snapshot fromBundle(Bundle bundle) {
        return new Snapshot(
                bundle.getBoolean(AUTO_MIX, true),
                bundle.getBoolean(HQ_RESAMPLE, false),
                bundle.getBoolean(EXCLUSIVE, false),
                bundle.getInt(PRESET_RATE, RATE_AUTO),
                bundle.getInt(EXCLUSIVE_RATE, FeatureSwitches.DEFAULT_EXCLUSIVE_RATE),
                bundle.getString(OUTPUT_BITS, "auto"),
                bundle.getString(RESAMPLE_ENGINE, ENGINE_SOXR),
                bundle.getString(EXCLUSIVE_VOL_MODE, VOL_MODE_HARDWARE),
                bundle.getString(AUTO_MIX_MODE, null),
                bundle.getLong(UPDATED_AT, 0L),
                bundle.getBoolean(EXCLUSIVE_ULTRASONIC_KEEPALIVE, false));
    }

    public static void broadcast(Context context, Snapshot snapshot) {
        try {
            var intent = new android.content.Intent(ACTION).setPackage("com.apple.android.music");
            putExtras(intent, snapshot);
            context.sendBroadcast(intent);
        } catch (RuntimeException ignored) {}
    }

    public static void putExtras(android.content.Intent intent, Snapshot snapshot) {
        intent.putExtra(AUTO_MIX, snapshot.autoMix());
        intent.putExtra(AUTO_MIX_MODE, snapshot.autoMixMode());
        intent.putExtra(HQ_RESAMPLE, snapshot.hqResample());
        intent.putExtra(EXCLUSIVE, snapshot.exclusive());
        intent.putExtra(PRESET_RATE, snapshot.presetRate());
        intent.putExtra(EXCLUSIVE_RATE, snapshot.exclusiveRate());
        intent.putExtra(OUTPUT_BITS, snapshot.outputBits());
        intent.putExtra(RESAMPLE_ENGINE, snapshot.resampleEngine());
        intent.putExtra(EXCLUSIVE_VOL_MODE, snapshot.exclusiveVolMode());
        intent.putExtra(EXCLUSIVE_ULTRASONIC_KEEPALIVE, snapshot.exclusiveUltrasonicKeepAlive());
        intent.putExtra(UPDATED_AT, snapshot.updatedAt());
    }

    public static Snapshot fromIntent(android.content.Intent intent) {
        return new Snapshot(
                intent.getBooleanExtra(AUTO_MIX, true),
                intent.getBooleanExtra(HQ_RESAMPLE, false),
                intent.getBooleanExtra(EXCLUSIVE, false),
                intent.getIntExtra(PRESET_RATE, RATE_AUTO),
                intent.getIntExtra(EXCLUSIVE_RATE, FeatureSwitches.DEFAULT_EXCLUSIVE_RATE),
                intent.getStringExtra(OUTPUT_BITS),
                intent.getStringExtra(RESAMPLE_ENGINE),
                intent.getStringExtra(EXCLUSIVE_VOL_MODE),
                intent.getStringExtra(AUTO_MIX_MODE),
                intent.getLongExtra(UPDATED_AT, 0L),
                intent.getBooleanExtra(EXCLUSIVE_ULTRASONIC_KEEPALIVE, false));
    }

    public static String rateName(int rate) {
        return switch (rate) {
            case RATE_44100 -> "44100";
            case RATE_48000 -> "48000";
            case RATE_88200 -> "88200";
            case RATE_96000 -> "96000";
            case RATE_176400 -> "176400";
            case RATE_192000 -> "192000";
            default -> "auto";
        };
    }

    /** Finds the first connected USB Audio Class device via UsbManager, or null. */
    public static android.hardware.usb.UsbDevice findUsbAudioDevice(Context context) {
        if (context == null) return null;
        try {
            var usb = (android.hardware.usb.UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (usb == null) return null;
            var map = usb.getDeviceList();
            if (map == null) return null;
            for (var dev : map.values()) {
                if (dev == null) continue;
                int ifaces = dev.getInterfaceCount();
                for (int i = 0; i < ifaces; i++) {
                    var iface = dev.getInterface(i);
                    if (iface != null
                            && iface.getInterfaceClass() == android.hardware.usb.UsbConstants.USB_CLASS_AUDIO) {
                        return dev;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Detects whether an external DAC / USB / digital audio output device is
     *  currently connected. Returns the device display name, or null if none. */
    public static String detectExternalDac(Context context) {
        if (context == null) return null;
        try {
            var audio = (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (audio != null) {
                var devices = audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS);
                if (devices != null) {
                    for (var dev : devices) {
                        if (dev == null) continue;
                        int type = dev.getType();
                        if (type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE
                                || type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                                || type == android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY
                                || type == android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL
                                || type == android.media.AudioDeviceInfo.TYPE_HDMI
                                || type == android.media.AudioDeviceInfo.TYPE_AUX_LINE) {
                            CharSequence name = dev.getProductName();
                            String label = name != null ? name.toString().trim() : "";
                            return label.isEmpty() ? "USB / 外部音频设备" : label;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            var usb = (android.hardware.usb.UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (usb != null) {
                var map = usb.getDeviceList();
                if (map != null) {
                    for (var dev : map.values()) {
                        if (dev == null) continue;
                        int ifaces = dev.getInterfaceCount();
                        for (int i = 0; i < ifaces; i++) {
                            var iface = dev.getInterface(i);
                            if (iface != null
                                    && iface.getInterfaceClass() == android.hardware.usb.UsbConstants.USB_CLASS_AUDIO) {
                                String product = dev.getProductName();
                                if (product != null && !product.trim().isEmpty()) return product.trim();
                                return "USB DAC (" + String.format(java.util.Locale.US, "%04X:%04X",
                                        dev.getVendorId(), dev.getProductId()) + ")";
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
