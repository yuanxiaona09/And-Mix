package dev.amautomix.diagnostics;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Data-driven catalog of all 24 macOS 27.2.1 (26B131) AutoMix transition styles
 * loaded directly from the shipped {@code transition_styles_27.json} resource.
 * Completely isolated from the frozen macOS 26 (25G83) {@link TahoeStyleCatalog}.
 */
final class TahoeStyleCatalog27 {
    private static final String RESOURCE_NAME = "transition_styles_27.json";
    private static volatile Map<Integer, StyleDef> cachedStyles;

    enum Curve {
        LINEAR,
        EASE_IN_05,
        EASE_IN_2,
        EASE_IN_4,
        EASE_OUT_05,
        EASE_OUT_2,
        EASE_OUT_4;

        static Curve parse(String raw) {
            if (raw == null) return LINEAR;
            return switch (raw) {
                case "ease-in-0.5" -> EASE_IN_05;
                case "ease-in-2" -> EASE_IN_2;
                case "ease-in-4" -> EASE_IN_4;
                case "ease-out-0.5" -> EASE_OUT_05;
                case "ease-out-2" -> EASE_OUT_2;
                case "ease-out-4" -> EASE_OUT_4;
                default -> LINEAR;
            };
        }

        double apply(double u) {
            double t = Math.max(0.0, Math.min(1.0, u));
            return switch (this) {
                case LINEAR -> t;
                // 25G83/26B131 0x27ed156dc: ease-in-0.5 (tag 0) = 1 - sqrt(1 - t)
                case EASE_IN_05 -> 1.0 - Math.sqrt(1.0 - t);
                case EASE_IN_2 -> t * t;
                case EASE_IN_4 -> {
                    double t2 = t * t;
                    yield t2 * t2;
                }
                // 25G83/26B131 0x27ed156d4: ease-out-0.5 (tag 64) = sqrt(t)
                case EASE_OUT_05 -> Math.sqrt(t);
                case EASE_OUT_2 -> {
                    double inv = 1.0 - t;
                    yield 1.0 - inv * inv;
                }
                case EASE_OUT_4 -> {
                    double inv = 1.0 - t;
                    double inv2 = inv * inv;
                    yield 1.0 - inv2 * inv2;
                }
            };
        }
    }

    record RelativeTime(double relative, double offsetSeconds) {
        double resolve(double start, double end) {
            if (relative == 1.0) return end + offsetSeconds;
            return start + (end - start) * relative + offsetSeconds;
        }
    }

    record Placement(RelativeTime start, RelativeTime end) {
        double resolveStart(double regionStart, double regionEnd) {
            return start.resolve(regionStart, regionEnd);
        }

        double resolveEnd(double regionStart, double regionEnd) {
            return end.resolve(regionStart, regionEnd);
        }
    }

    record ScalarSpec(double defaultValue, String parameterName) {
        double resolve(double bpm, double dynamicBeatLengthSec) {
            if (parameterName == null || parameterName.isEmpty()) {
                return defaultValue;
            }
            double safeBpm = (Double.isFinite(bpm) && bpm > 20.0 && bpm < 300.0) ? bpm : 120.0;
            return switch (parameterName) {
                case "bpm" -> safeBpm;
                case "beat_length" -> 60.0 / safeBpm;
                case "dynamic_beat_length" -> (Double.isFinite(dynamicBeatLengthSec) && dynamicBeatLengthSec > 0.05)
                        ? dynamicBeatLengthSec
                        : (60.0 / safeBpm);
                default -> defaultValue;
            };
        }
    }

    record Automation(String parameterId, RelativeTime startTime, RelativeTime endTime,
                      ScalarSpec startValue, ScalarSpec endValue, Curve curve) {}

    record Instruction(String name, Placement placement, List<Automation> automations) {}

    record StyleDef(int id, String name, Integer durationBars, RelativeTime offset,
                    List<Instruction> outgoing, List<Instruction> incoming) {
        List<Instruction> lane(boolean isOutgoing) {
            return isOutgoing ? outgoing : incoming;
        }

        boolean usesInstruction(boolean isOutgoing, String instructionName) {
            for (var ins : lane(isOutgoing)) {
                if (instructionName.equals(ins.name())) return true;
            }
            return false;
        }

        boolean usesAnyDsp27() {
            for (boolean out : new boolean[]{true, false}) {
                for (var ins : lane(out)) {
                    if ("AUX_DELAY".equals(ins.name()) || "REMIX_FX".equals(ins.name())) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    record ResolvedRamp(String instructionName, String parameterId,
                        double startSec, double endSec,
                        double startValue, double endValue, Curve curve) {
        double sample(double songSec) {
            if (endSec <= startSec) {
                return songSec >= startSec ? endValue : startValue;
            }
            if (songSec <= startSec) return startValue;
            if (songSec >= endSec) return endValue;
            double u = (songSec - startSec) / (endSec - startSec);
            return startValue + (endValue - startValue) * curve.apply(u);
        }
    }

    private TahoeStyleCatalog27() {}

    static Map<Integer, StyleDef> allStyles() {
        Map<Integer, StyleDef> local = cachedStyles;
        if (local != null) return local;
        synchronized (TahoeStyleCatalog27.class) {
            if (cachedStyles == null) {
                cachedStyles = Collections.unmodifiableMap(load());
            }
            return cachedStyles;
        }
    }

    static StyleDef byId(int styleId) {
        return allStyles().get(styleId);
    }

    static ResolvedRamp timeStretchRamp(List<ResolvedRamp> ramps) {
        for (var ramp : ramps) {
            if ("TIME_STRETCHING".equals(ramp.instructionName()) && "ts_rate".equals(ramp.parameterId()))
                return ramp;
        }
        return null;
    }

    /**
     * Resolves all automation ramps for one lane of a 27.2.1 style into absolute
     * song-time intervals {@code [startSec, endSec]}.
     */
    static List<ResolvedRamp> resolveLaneRamps(StyleDef style, boolean isOutgoing,
                                               double regionStartSec, double regionEndSec,
                                               double bpm, double dynamicBeatLengthSec) {
        if (style == null || !Double.isFinite(regionStartSec) || !Double.isFinite(regionEndSec)
                || regionEndSec < regionStartSec) {
            return List.of();
        }
        var out = new ArrayList<ResolvedRamp>();
        for (var ins : style.lane(isOutgoing)) {
            double pStart = ins.placement().resolveStart(regionStartSec, regionEndSec);
            double pEnd = ins.placement().resolveEnd(regionStartSec, regionEndSec);
            for (var auto : ins.automations()) {
                double aStart = auto.startTime().resolve(pStart, pEnd);
                double aEnd = auto.endTime().resolve(pStart, pEnd);
                if (aEnd < aStart) {
                    double mid = aStart + (aEnd - aStart) * 0.5;
                    aStart = mid;
                    aEnd = mid;
                }
                double vStart = auto.startValue().resolve(bpm, dynamicBeatLengthSec);
                double vEnd = auto.endValue().resolve(bpm, dynamicBeatLengthSec);
                out.add(new ResolvedRamp(ins.name(), auto.parameterId(),
                        aStart, aEnd, vStart, vEnd, auto.curve()));
            }
        }
        return out;
    }

    /**
     * Evaluates a piecewise parameter value from resolved ramps at {@code songSec}.
     * Matches Apple's stepped/piecewise automation semantics: before the first ramp
     * holds its {@code startValue}, inside a ramp interpolates, after the last
     * started ramp holds its {@code endValue}.
     */
    static double evaluateParameter(List<ResolvedRamp> ramps, String parameterId,
                                    double songSec, double fallback) {
        ResolvedRamp first = null;
        ResolvedRamp active = null;
        ResolvedRamp lastEnded = null;
        for (var r : ramps) {
            if (!parameterId.equals(r.parameterId())) continue;
            if (first == null || r.startSec() < first.startSec()) {
                first = r;
            }
            if (songSec >= r.startSec() && songSec <= r.endSec()) {
                active = r;
            } else if (songSec > r.endSec()) {
                if (lastEnded == null || r.endSec() >= lastEnded.endSec()) {
                    lastEnded = r;
                }
            }
        }
        if (active != null) return active.sample(songSec);
        if (lastEnded != null) return lastEnded.endValue();
        if (first != null) return first.startValue();
        return fallback;
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, StyleDef> load() {
        String text = readResourceText();
        if (text == null || text.isEmpty()) {
            return Map.of();
        }
        try {
            Object root = new MiniJson(text).parse();
            if (!(root instanceof List<?> array)) return Map.of();
            var map = new HashMap<Integer, StyleDef>(array.size() * 2);
            for (Object entry : array) {
                if (!(entry instanceof Map<?, ?> rawObj)) continue;
                Map<String, Object> obj = (Map<String, Object>) rawObj;
                if (!obj.containsKey("id")) continue;
                int id = asInt(obj.get("id"), -1);
                if (id < 0) continue;
                String name = asString(obj.get("name"), "style-" + id);
                Integer duration = obj.get("duration") instanceof Number n ? n.intValue() : null;
                RelativeTime offset = parseRelativeTime(asMap(obj.get("offset")));
                Map<String, Object> insObj = asMap(obj.get("instructions"));
                List<Instruction> outgoing = insObj != null
                        ? parseInstructions(asList(insObj.get("outgoing"))) : List.of();
                List<Instruction> incoming = insObj != null
                        ? parseInstructions(asList(insObj.get("incoming"))) : List.of();
                map.put(id, new StyleDef(id, name, duration, offset, outgoing, incoming));
            }
            return map;
        } catch (Throwable ignored) {
            return Map.of();
        }
    }

    private static List<Instruction> parseInstructions(List<?> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        var list = new ArrayList<Instruction>(arr.size());
        for (Object item : arr) {
            Map<String, Object> obj = asMap(item);
            if (obj == null) continue;
            String name = asString(obj.get("name"), "");
            Map<String, Object> plObj = asMap(obj.get("placement"));
            RelativeTime start = plObj != null ? parseRelativeTime(asMap(plObj.get("start"))) : null;
            RelativeTime end = plObj != null ? parseRelativeTime(asMap(plObj.get("end"))) : null;
            Placement placement = new Placement(
                    start != null ? start : new RelativeTime(0.0, 0.0),
                    end != null ? end : new RelativeTime(1.0, 0.0));
            List<?> autoArr = asList(obj.get("automations"));
            var autos = new ArrayList<Automation>(autoArr != null ? autoArr.size() : 0);
            if (autoArr != null) {
                for (Object aItem : autoArr) {
                    Map<String, Object> a = asMap(aItem);
                    if (a == null) continue;
                    String paramId = asString(a.get("parameterId"), "");
                    RelativeTime st = parseTimeBox(asMap(a.get("startTime")), 0.0);
                    RelativeTime et = parseTimeBox(asMap(a.get("endTime")), 1.0);
                    ScalarSpec sv = parseScalarBox(asMap(a.get("startValue")));
                    ScalarSpec ev = parseScalarBox(asMap(a.get("endValue")));
                    Curve curve = Curve.parse(asString(a.get("interpolation"), "linear"));
                    autos.add(new Automation(paramId, st, et, sv, ev, curve));
                }
            }
            list.add(new Instruction(name, placement, Collections.unmodifiableList(autos)));
        }
        return Collections.unmodifiableList(list);
    }

    private static RelativeTime parseTimeBox(Map<String, Object> box, double defaultRel) {
        if (box == null) return new RelativeTime(defaultRel, 0.0);
        Map<String, Object> def = asMap(box.get("default"));
        if (def != null) {
            RelativeTime parsed = parseRelativeTime(def);
            if (parsed != null) return parsed;
        }
        return new RelativeTime(defaultRel, 0.0);
    }

    private static RelativeTime parseRelativeTime(Map<String, Object> obj) {
        if (obj == null) return null;
        double rel = asDouble(obj.get("relative"), 0.0);
        double off = asDouble(obj.get("offsetInSeconds"), 0.0);
        if (!Double.isFinite(rel)) rel = 0.0;
        if (!Double.isFinite(off)) off = 0.0;
        return new RelativeTime(rel, off);
    }

    private static ScalarSpec parseScalarBox(Map<String, Object> box) {
        if (box == null) return new ScalarSpec(0.0, null);
        String pName = asString(box.get("parameterName"), null);
        if (pName != null && !pName.isEmpty()) {
            return new ScalarSpec(0.0, pName);
        }
        double def = asDouble(box.get("default"), 0.0);
        return new ScalarSpec(Double.isFinite(def) ? def : 0.0, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static List<?> asList(Object v) {
        return v instanceof List<?> l ? l : null;
    }

    private static String asString(Object v, String fallback) {
        return v instanceof String s ? s : fallback;
    }

    private static int asInt(Object v, int fallback) {
        return v instanceof Number n ? n.intValue() : fallback;
    }

    private static double asDouble(Object v, double fallback) {
        return v instanceof Number n ? n.doubleValue() : fallback;
    }

    /** Minimal zero-dependency JSON parser so host JVM tests and Android ART
     *  both parse {@code transition_styles_27.json} identically. */
    private static final class MiniJson {
        private final String s;
        private int p = 0;

        MiniJson(String s) { this.s = s; }

        Object parse() {
            skipWs();
            return parseValue();
        }

        private Object parseValue() {
            skipWs();
            if (p >= s.length()) return null;
            char c = s.charAt(p);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' && s.startsWith("true", p)) { p += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", p)) { p += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", p)) { p += 4; return null; }
            return parseNumber();
        }

        private Map<String, Object> parseObject() {
            p++; // '{'
            var map = new HashMap<String, Object>();
            skipWs();
            if (p < s.length() && s.charAt(p) == '}') { p++; return map; }
            while (p < s.length()) {
                skipWs();
                String key = parseString();
                skipWs();
                if (p < s.length() && s.charAt(p) == ':') p++;
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (p < s.length() && s.charAt(p) == ',') { p++; continue; }
                if (p < s.length() && s.charAt(p) == '}') { p++; break; }
                break;
            }
            return map;
        }

        private List<Object> parseArray() {
            p++; // '['
            var list = new ArrayList<Object>();
            skipWs();
            if (p < s.length() && s.charAt(p) == ']') { p++; return list; }
            while (p < s.length()) {
                list.add(parseValue());
                skipWs();
                if (p < s.length() && s.charAt(p) == ',') { p++; continue; }
                if (p < s.length() && s.charAt(p) == ']') { p++; break; }
                break;
            }
            return list;
        }

        private String parseString() {
            p++; // '"'
            var sb = new StringBuilder();
            while (p < s.length()) {
                char c = s.charAt(p++);
                if (c == '"') break;
                if (c == '\\' && p < s.length()) {
                    char e = s.charAt(p++);
                    switch (e) {
                        case '"', '\\', '/' -> sb.append(e);
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (p + 4 <= s.length()) {
                                sb.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                                p += 4;
                            }
                        }
                        default -> sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private Number parseNumber() {
            int start = p;
            while (p < s.length()) {
                char c = s.charAt(p);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') p++;
                else break;
            }
            String num = s.substring(start, p);
            if (num.indexOf('.') >= 0 || num.indexOf('e') >= 0 || num.indexOf('E') >= 0) {
                return Double.parseDouble(num);
            }
            return Long.parseLong(num);
        }

        private void skipWs() {
            while (p < s.length() && s.charAt(p) <= ' ') p++;
        }
    }

    private static String readResourceText() {
        ClassLoader cl = TahoeStyleCatalog27.class.getClassLoader();
        if (cl != null) {
            try (InputStream in = cl.getResourceAsStream(RESOURCE_NAME)) {
                if (in != null) return readAllUtf8(in);
            } catch (IOException ignored) {}
        }
        try (InputStream in = TahoeStyleCatalog27.class.getResourceAsStream("/" + RESOURCE_NAME)) {
            if (in != null) return readAllUtf8(in);
        } catch (IOException ignored) {}
        return null;
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream(65536);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
