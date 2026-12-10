package dev.amautomix.diagnostics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Central file-log policy. Critical decisions stay complete; per-buffer
 *  telemetry is sampled so one 3-song run stays small and readable. */
final class TahoeLogPolicy {
    private static final long SUMMARY_WINDOW_MS = 30_000L;
    private static final Map<String, Long> last = new HashMap<>();
    private static final Map<String, String> signature = new HashMap<>();
    private static final Map<String, Integer> suppressed = new HashMap<>();
    private static long lastSummaryMs;

    private TahoeLogPolicy() {}

    static synchronized boolean allow(String line) {
        return allow(line, System.nanoTime() / 1_000_000L);
    }

    static synchronized boolean allow(String line, long nowMs) {
        String tag = tag(line);
        long interval = interval(tag);
        if (interval < 0) {
            count(tag);
            return false;
        }
        if (interval == 0) return true;
        String sig = signature(tag, line);
        Long previous = last.get(tag);
        boolean changed = sig != null && !sig.equals(signature.get(tag));
        if (previous == null || changed || nowMs - previous >= interval) {
            last.put(tag, nowMs);
            if (sig != null) signature.put(tag, sig);
            return true;
        }
        count(tag);
        return false;
    }

    /** One compact line listing the tags suppressed since the last window. */
    static synchronized String summary() {
        return summary(System.nanoTime() / 1_000_000L);
    }

    static synchronized String summary(long nowMs) {
        if (nowMs - lastSummaryMs < SUMMARY_WINDOW_MS) return null;
        lastSummaryMs = nowMs;
        if (suppressed.isEmpty()) return null;
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(suppressed.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder text = new StringBuilder("tahoe-log-suppressed");
        int shown = 0;
        for (var entry : entries) {
            if (shown++ == 3) break;
            text.append(shown == 1 ? " " : ",").append(entry.getKey())
                    .append('=').append(entry.getValue());
        }
        text.append(" window=30s");
        suppressed.clear();
        return text.toString();
    }

    static synchronized void resetForTest() {
        last.clear();
        signature.clear();
        suppressed.clear();
        lastSummaryMs = 0;
    }

    private static void count(String tag) {
        suppressed.merge(tag, 1, Integer::sum);
    }

    private static String tag(String line) {
        int space = line.indexOf(' ');
        if (space < 0 || space + 1 >= line.length()) return "";
        int end = space + 1;
        while (end < line.length() && line.charAt(end) != ' ') end++;
        return line.substring(space + 1, end);
    }

    private static long interval(String tag) {
        return switch (tag) {
            case "tahoe-predecode-intake" -> 2_000L;
            case "tahoe-prepared-admission-enter" -> 5_000L;
            case "tahoe-predecode-bridge-intake" -> 5_000L;
            case "tahoe-buffer-path" -> 2_000L;
            case "sink-write" -> 1_000L;
            case "tahoe-shared-pcm-signal" -> 1_000L;
            case "tahoe-smart-crossfade-gate" -> 3_000L;
            case "tahoe-module-pitch-rate" -> 2_000L;
            case "tahoe-smart-entrance-skip" -> 5_000L;
            case "tahoe-timeline" -> 1_000L;
            case "tahoe-replay-input" -> -1L;
            default -> 0L;
        };
    }

    /** Change-only keys for the noisiest state lines. */
    private static String signature(String tag, String line) {
        try {
            return switch (tag) {
                case "tahoe-module-pitch-rate" -> {
                    int min = line.indexOf(" min=");
                    int max = line.indexOf(" max=");
                    int changes = line.indexOf(" changes=");
                    int stretchedIn = line.indexOf(" stretchedIn=");
                    yield min < 0 || max < 0 || changes < 0 || stretchedIn < 0 ? null
                            : line.substring(min, stretchedIn);
                }
                case "tahoe-smart-crossfade-gate" -> {
                    int reason = line.indexOf(" reason=");
                    int control = line.indexOf(" control=");
                    yield reason < 0 ? null : line.substring(reason, control < 0 ? line.length() : control);
                }
                case "tahoe-buffer-path" -> {
                    int shared = line.indexOf(" shared=");
                    yield shared < 0 ? null : line.substring(shared);
                }
                case "tahoe-shared-pcm-signal" -> {
                    boolean outgoing = !line.contains(" outgoingNonzero=0 ");
                    boolean incoming = !line.contains(" incomingNonzero=0 ");
                    yield (outgoing ? "o" : "-") + (incoming ? "i" : "-");
                }
                default -> null;
            };
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
