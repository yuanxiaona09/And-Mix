package dev.amautomix.diagnostics;

/** Original a3c50/a3d68 on the two-byte tonality representation.
 * Raw note/mode mapping must be established before accepting Android metadata.
 */
final class TahoeTonality {
    /** Enum ordinals come from original TonalityTonic/Mode field metadata. */
    static Integer fromNames(String tonic, String mode) {
        if (tonic == null || mode == null) return null;
        String note = tonic.trim().toLowerCase(java.util.Locale.ROOT)
                .replace("♭", "b").replace("♯", "#");
        int pitch = switch (note) {
            case "ab", "a-flat", "aflat", "g#" -> 0;
            case "a" -> 1;
            case "bb", "b-flat", "bflat", "a#" -> 2;
            case "b", "cb" -> 3;
            case "c", "b#" -> 4;
            case "db", "d-flat", "dflat", "c#" -> 5;
            case "d" -> 6;
            case "eb", "e-flat", "eflat", "d#" -> 7;
            case "e", "fb" -> 8;
            case "f", "e#" -> 9;
            case "gb", "g-flat", "gflat", "f#" -> 10;
            case "g" -> 11;
            default -> -1;
        };
        int tag = switch (mode.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "major" -> 0;
            case "minor" -> 1;
            case "neutral" -> 2;
            default -> -1;
        };
        return pitch < 0 || tag < 0 ? null : (tag << 8) | pitch;
    }
    private static final int[] MODE_ZERO = {4,11,6,1,8,3,10,5,0,7,2,9};
    private static final int[] MODE_ONE = {1,8,3,10,5,0,7,2,9,4,11,6};

    static int relationship(int outgoing, int incoming) {
        outgoing &= 65535;
        incoming &= 65535;
        if (outgoing == incoming) return 0;
        int aMode = outgoing >>> 8, bMode = incoming >>> 8;
        if (aMode > 1 || bMode > 1) return 3;
        int a = circleIndex(outgoing), b = circleIndex(incoming);
        if (a < 0 || b < 0) return 3;
        if (aMode != bMode) return a == b ? 1 : 3;
        int distance = Math.abs(a-b);
        return distance == 1 || distance == 11 ? 2 : 3;
    }

    /** b9244 checks the optional tag byte before dropping the first16 bits. */
    static int structuredRelationship(long outgoing, long incoming) {
        if (((outgoing >>> 24) & 255) == 3 || ((incoming >>> 24) & 255) == 3) return 3;
        return relationship((int)(outgoing >>> 16), (int)(incoming >>> 16));
    }

    private static int circleIndex(int tone) {
        int[] table = (tone >>> 8) == 0 ? MODE_ZERO : MODE_ONE;
        for (int i=0;i<table.length;i++) if (table[i] == (tone & 255)) return i;
        return -1;
    }
}
