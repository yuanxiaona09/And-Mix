package dev.amautomix.diagnostics;

import java.util.Collections;
import java.util.Set;

/** Tahoe 25A354 mode-2 genre rule for present, decoded genre trees. */
final class TahoeGenreRule {
    private static final Set<String> ALLOWED = Set.of(
            "4", "6", "7", "100007", "8", "12", "14", "15", "17", "18", "19", "24",
            "27", "29", "41", "42", "44", "45", "50", "52", "53", "1032", "1054",
            "1096", "1097", "1100", "100000", "1174", "1176", "1177", "1178", "1185",
            "1229", "1286", "100018", "100019", "100020", "100033", "100035", "100036",
            "100039", "100040", "100041", "100042", "100049", "100050", "100051",
            "100053", "100054", "100055");
    private static final Set<String> DENIED = Set.of(
            "3", "5", "1160", "1169", "22", "23", "28", "30", "1002", "1003", "1005",
            "1016", "1290", "1067", "1079", "1081", "1082", "1083", "1084", "1088",
            "1090", "1092", "1106", "1107", "1108", "1109", "1110", "1115", "1112",
            "1113", "1114", "1118", "1120", "1122", "1123", "1124", "1125", "1126",
            "1127", "1128", "1129", "1130", "1131", "1140", "1158", "1163", "1165",
            "1166", "1168", "1172", "1180", "1181", "1189", "1191", "1192", "1194",
            "1196", "1197", "1198", "1199", "1200", "1201", "1202", "1203", "1204",
            "1205", "1206", "1232", "1243", "1257", "1262", "1271", "1275", "1282",
            "1283", "1288", "1291", "1293", "1295", "1296", "1297", "1298", "1299",
            "1300", "100021", "100022", "100023", "100029", "100032", "100082",
            "100083", "100084", "100103", "50000061", "50000063");

    record GenreTree(String mainId, Set<String> descendantIds, Set<String> significantIds) {}

    private TahoeGenreRule() {}

    static boolean allows(GenreTree outgoing, GenreTree incoming) {
        return outgoing != null && incoming != null && allows(outgoing) && allows(incoming);
    }

    /** Default Beat policy applies mode2 followed by mode0 over the same
     * allowed table. Other default policies apply mode2 alone. */
    static boolean allows(TahoePolicySelector.Algorithm algorithm, GenreTree outgoing, GenreTree incoming) {
        return allows(outgoing, incoming)
                && (algorithm != TahoePolicySelector.Algorithm.BEAT_MATCHED
                    || allowsBeatAdditional(outgoing, incoming));
    }
    static boolean allowsBeatAdditional(GenreTree outgoing, GenreTree incoming) {
        return outgoing != null && incoming != null
                && !Collections.disjoint(outgoing.significantIds(), ALLOWED)
                && !Collections.disjoint(incoming.significantIds(), ALLOWED);
    }

    private static boolean allows(GenreTree track) {
        if (Collections.disjoint(track.significantIds(), DENIED)) return true;
        if (Collections.disjoint(track.significantIds(), ALLOWED)) return false;
        return (track.mainId() != null && ALLOWED.contains(track.mainId()))
                || !Collections.disjoint(track.descendantIds(), ALLOWED);
    }
}
