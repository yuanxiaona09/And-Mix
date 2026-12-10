package dev.amautomix.diagnostics;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/** Persistent per-DAC volume level (0..100%) and volume mode memory
 *  ({@code hardware} / {@code digital} / {@code fixed0db}).
 *  Any DAC never seen before defaults to 60% ({@link #DEFAULT_NEW_DAC_PERCENT})
 *  and selects {@code hardware} if supported or {@code digital} otherwise.
 *  Once adjusted, both level and mode are saved by stable device key (VID:PID
 *  or name) and restored automatically across restarts, unplugs, and reboots. */
public final class DacVolumeStore {
    public static final int DEFAULT_NEW_DAC_PERCENT = 60;
    public static final String FILE_NAME = "amautomix_dac_volumes.txt";

    private static final class Entry {
        int percent;
        String mode; // null if legacy file entry without mode

        Entry(int percent, String mode) {
            this.percent = clampPercent(percent);
            this.mode = normalizeModeOrNull(mode);
        }
    }

    private final File backingFile;
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public DacVolumeStore(File backingFile) {
        this.backingFile = backingFile;
        load();
    }

    public static String sanitizeKey(String raw) {
        if (raw == null || raw.isEmpty()) return "unknown";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == ':' || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() > 0 ? sb.toString() : "unknown";
    }

    public static String keyForUsb(int vid, int pid, String fallbackName) {
        if (vid > 0 && pid > 0) {
            return String.format(java.util.Locale.US, "%04x:%04x", vid & 0xFFFF, pid & 0xFFFF);
        }
        return sanitizeKey(fallbackName);
    }

    public static String normalizeModeOrNull(String mode) {
        if (mode == null || mode.isEmpty()) return null;
        if ("hardware".equalsIgnoreCase(mode)) return "hardware";
        if ("digital".equalsIgnoreCase(mode)) return "digital";
        if ("fixed0db".equalsIgnoreCase(mode)) return "fixed0db";
        return null;
    }

    public synchronized boolean hasDevice(String deviceKey) {
        if (deviceKey == null || deviceKey.isEmpty()) return false;
        return entries.containsKey(sanitizeKey(deviceKey));
    }

    /** Returns the saved percent (0..100) for {@code deviceKey}, or initializes
     *  and persists {@link #DEFAULT_NEW_DAC_PERCENT} (60%) if unseen. */
    public synchronized int getOrInitPercent(String deviceKey) {
        String key = sanitizeKey(deviceKey);
        Entry existing = entries.get(key);
        if (existing != null) {
            return existing.percent;
        }
        entries.put(key, new Entry(DEFAULT_NEW_DAC_PERCENT, null));
        save();
        return DEFAULT_NEW_DAC_PERCENT;
    }

    public synchronized int setPercent(String deviceKey, int percent) {
        String key = sanitizeKey(deviceKey);
        int clamped = clampPercent(percent);
        Entry existing = entries.get(key);
        if (existing == null) {
            entries.put(key, new Entry(clamped, null));
            save();
        } else if (existing.percent != clamped) {
            existing.percent = clamped;
            save();
        }
        return clamped;
    }

    /** Returns the saved volume mode for {@code deviceKey}, or {@code null} if
     *  no mode has been recorded for this DAC yet. */
    public synchronized String getSavedMode(String deviceKey) {
        if (deviceKey == null || deviceKey.isEmpty()) return null;
        Entry existing = entries.get(sanitizeKey(deviceKey));
        return existing != null ? existing.mode : null;
    }

    /** Returns the effective volume mode for {@code deviceKey}. If unseen, picks
     *  {@code hardware} when {@code hwVolSupported} is true or {@code digital}
     *  otherwise, and persists it. If a saved mode is {@code hardware} on a DAC
     *  confirmed not to support hardware volume, falls back to {@code digital}. */
    public synchronized String getOrInitMode(String deviceKey, boolean hwVolSupported) {
        String key = sanitizeKey(deviceKey);
        Entry existing = entries.get(key);
        if (existing != null && existing.mode != null) {
            if ("hardware".equals(existing.mode) && !hwVolSupported) {
                existing.mode = "digital";
                save();
            }
            return existing.mode;
        }
        String defaultMode = hwVolSupported ? "hardware" : "digital";
        if (existing == null) {
            entries.put(key, new Entry(DEFAULT_NEW_DAC_PERCENT, defaultMode));
        } else {
            existing.mode = defaultMode;
        }
        save();
        return defaultMode;
    }

    /** Persists the user-selected volume mode for {@code deviceKey}. */
    public synchronized String setMode(String deviceKey, String mode) {
        String normalized = normalizeModeOrNull(mode);
        if (normalized == null) normalized = "hardware";
        String key = sanitizeKey(deviceKey);
        Entry existing = entries.get(key);
        if (existing == null) {
            entries.put(key, new Entry(DEFAULT_NEW_DAC_PERCENT, normalized));
            save();
        } else if (!normalized.equals(existing.mode)) {
            existing.mode = normalized;
            save();
        }
        return normalized;
    }

    public static int clampPercent(int percent) {
        return Math.max(0, Math.min(100, percent));
    }

    private void load() {
        if (backingFile == null || !backingFile.isFile()) return;
        try {
            String raw = new String(Files.readAllBytes(backingFile.toPath()), StandardCharsets.UTF_8);
            for (String line : raw.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                int eq = trimmed.indexOf('=');
                if (eq <= 0) continue;
                String key = sanitizeKey(trimmed.substring(0, eq).trim());
                String rhs = trimmed.substring(eq + 1).trim();
                String pctStr = rhs;
                String modeStr = null;
                int comma = rhs.indexOf(',');
                if (comma >= 0) {
                    pctStr = rhs.substring(0, comma).trim();
                    modeStr = rhs.substring(comma + 1).trim();
                }
                try {
                    int val = Integer.parseInt(pctStr);
                    entries.put(key, new Entry(val, modeStr));
                } catch (NumberFormatException ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private void save() {
        if (backingFile == null) return;
        try {
            File parent = backingFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            StringBuilder sb = new StringBuilder();
            for (var entry : entries.entrySet()) {
                Entry val = entry.getValue();
                sb.append(entry.getKey()).append('=').append(val.percent);
                if (val.mode != null) {
                    sb.append(',').append(val.mode);
                }
                sb.append('\n');
            }
            try (FileOutputStream out = new FileOutputStream(backingFile, false)) {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }
}
