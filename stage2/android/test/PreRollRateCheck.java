package dev.amautomix.diagnostics;

/** .249 regression: reconfigure must recompute the pre-roll from the final
 *  output rate, not accept the stale 44.1k target at 48k (or vice versa). */
public final class PreRollRateCheck {
    public static void main(String[] args) {
        require(TahoePreRoll.frames(44_100) == 4_096, "44.1k window");
        require(TahoePreRoll.frames(48_000) == 4_096, "48k window");
        require(TahoePreRoll.preRollUs(44_100) == 92_879, "44.1k preroll");
        require(TahoePreRoll.preRollUs(48_000) == 85_333, "48k preroll");
        require(TahoePreRoll.targetStartUs(2_500_000, 44_100) == 2_407_121, "44.1k target");
        require(TahoePreRoll.targetStartUs(2_500_000, 48_000) == 2_414_667, "48k target");
        require(TahoePreRoll.needsRetune(2_407_121, 2_500_000, 44_100) == false,
                "44.1k target already exact");
        require(TahoePreRoll.needsRetune(2_407_121, 2_500_000, 48_000) == true,
                "44.1k -> 48k must retune");
        require(TahoePreRoll.needsRetune(2_414_667, 2_500_000, 48_000) == false,
                "48k target already exact");
        require(TahoePreRoll.needsRetune(2_414_667, 2_500_000, 44_100) == true,
                "48k -> 44.1k must retune");
        long incomingStartUs = 38_310_000L;
        require(!TahoePreRoll.isEntranceAligned(0, incomingStartUs), "unapplied entrance seek");
        require(!TahoePreRoll.isEntranceAligned(29_810_000L, incomingStartUs), "buffer end is not entrance");
        require(TahoePreRoll.isEntranceAligned(incomingStartUs, incomingStartUs), "exact entrance");
        require(TahoePreRoll.isEntranceAligned(incomingStartUs - 2_000, incomingStartUs), "entrance tolerance");
        require(!TahoePreRoll.isEntranceAligned(incomingStartUs + 2_001, incomingStartUs), "outside tolerance");
        require(!TahoePreRoll.isEntranceAligned(TahoePreRoll.targetStartUs(incomingStartUs, 48_000),
                incomingStartUs), "a preroll position alone does not establish alignment");
        System.out.println("PASS: pre-roll requires an aligned entrance and follows the final output rate");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
