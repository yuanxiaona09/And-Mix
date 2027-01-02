package dev.amautomix.diagnostics;

/** Host regression for physical AudioTrack.play() start compensation and
 *  dual-track AudioTimestamp vs playbackHeadPosition playout clock selection. */
public final class TahoeStartAlignmentCheck {
    public static void main(String[] args) {
        require(TahoeStartAlignment.framesForDelay(50_000_000L, 48_000) == 2_400,
                "50 ms at 48 kHz must advance 2400 incoming frames");
        require(TahoeStartAlignment.framesForDelay(100_000_000L, 44_100) == 4_410,
                "100 ms at 44.1 kHz must advance 4410 incoming frames");
        require(TahoeStartAlignment.framesForDelay(2_000_000L, 48_000) == 0,
                "2 ms is the compensation floor");
        require(TahoeStartAlignment.framesForDelay(-1L, 48_000) == 0, "negative delay");
        require(TahoeStartAlignment.framesForDelay(1_000_000_000L, 48_000) == 12_000,
                "delay is capped at 250 ms");
        require(TahoeStartAlignment.framesForDelay(50_000_000L, 0) == 0, "invalid rate");

        verifyTimestampInterpolation();
        verifyPlayoutClockSelection();
        System.out.println("PASS: AudioTrack play blocking and AudioTimestamp playout clock selection");
    }

    private static void verifyTimestampInterpolation() {
        long nowNs = 10_000_000_000L;
        // Exact interpolation: 15 ms elapsed at 48 kHz -> +720 frames.
        double f = TahoeStartAlignment.interpolateTimestampFrame(100_000L, nowNs - 15_000_000L, nowNs, 48_000);
        require(Math.abs(f - 100_720.0) < 1e-6, "15 ms interpolation at 48 kHz: got " + f);
        // Zero age and exact 0.5 s upper boundary are valid.
        require(Math.abs(TahoeStartAlignment.interpolateTimestampFrame(1L, nowNs, nowNs, 48_000) - 1.0) < 1e-6,
                "zero age must be valid");
        require(Math.abs(TahoeStartAlignment.interpolateTimestampFrame(
                1000L, nowNs - 500_000_000L, nowNs, 48_000) - 25_000.0) < 1e-6,
                "0.5 s boundary age must be valid");
        // Invalid framePosition, sampleRate, future timestamp (e.g. clock mismatch), or stale (> 0.5 s) -> NaN.
        require(Double.isNaN(TahoeStartAlignment.interpolateTimestampFrame(0L, nowNs, nowNs, 48_000)),
                "zero framePosition must return NaN");
        require(Double.isNaN(TahoeStartAlignment.interpolateTimestampFrame(-10L, nowNs, nowNs, 48_000)),
                "negative framePosition must return NaN");
        require(Double.isNaN(TahoeStartAlignment.interpolateTimestampFrame(1000L, nowNs, nowNs, 0)),
                "zero sampleRate must return NaN");
        require(Double.isNaN(TahoeStartAlignment.interpolateTimestampFrame(1000L, nowNs + 1L, nowNs, 48_000)),
                "future timestamp (negative age) must return NaN");
        require(Double.isNaN(TahoeStartAlignment.interpolateTimestampFrame(
                1000L, nowNs - 500_000_001L, nowNs, 48_000)),
                "stale timestamp (> 0.5 s) must return NaN");
    }

    private static void verifyPlayoutClockSelection() {
        int sr = 48_000;
        long nowNs = 50_000_000_000L;
        long leadStartFrame = 1_000_000L;

        // 1) Dual-track AudioTimestamp valid while playbackHeadPosition has +/-40 ms stepping skew:
        // True elapsed is 200 ms on lead (9600 frames) and 150 ms on follow (7200 frames) -> true lag = 50 ms.
        // Skewed heads report lead 40 ms behind and follow 40 ms ahead (80 ms head error -> -30 ms false lag).
        double leadTs = TahoeStartAlignment.interpolateTimestampFrame(
                leadStartFrame + 9_600L - 960L, nowNs - 20_000_000L, nowNs, sr);
        double followTs = TahoeStartAlignment.interpolateTimestampFrame(
                7_200L - 480L, nowNs - 10_000_000L, nowNs, sr);
        long skewedLeadHead = leadStartFrame + 9_600L - 1_920L; // -40 ms step
        long skewedFollowHead = 7_200L + 1_920L;                // +40 ms step
        var tsClock = TahoeStartAlignment.selectPlayoutClock(skewedLeadHead, leadTs, skewedFollowHead, followTs, sr);
        require(tsClock != null && "ts".equals(tsClock.source()), "dual valid timestamps must select ts clock");
        double leadElapsedMs = (tsClock.leadFrame() - leadStartFrame) * 1000.0 / sr;
        double followElapsedMs = tsClock.followFrame() * 1000.0 / sr;
        double measuredLagMs = leadElapsedMs - followElapsedMs;
        require(Math.abs(measuredLagMs - 50.0) < 1.0,
                "ts clock must keep lag error < 1 ms despite +/-40 ms head stepping, got lagMs=" + measuredLagMs);

        // 2) leadTs valid, followTs not yet ready, followHead < 0.35 s -> wait (return null).
        require(TahoeStartAlignment.selectPlayoutClock(
                skewedLeadHead, leadTs, (long) (0.10 * sr), Double.NaN, sr) == null,
                "must wait when leadTs valid, followTs missing, and followHead=0.10s < 0.35s");
        require(TahoeStartAlignment.selectPlayoutClock(
                skewedLeadHead, leadTs, (long) (0.34 * sr), Double.NaN, sr) == null,
                "must still wait at followHead=0.34s < 0.35s");

        // 3) leadTs valid, followTs missing, followHead >= 0.35 s -> fallback to head clock.
        long headAtTimeout = Math.round(0.35 * sr);
        var timeoutClock = TahoeStartAlignment.selectPlayoutClock(
                skewedLeadHead, leadTs, headAtTimeout, Double.NaN, sr);
        require(timeoutClock != null && "head".equals(timeoutClock.source())
                && timeoutClock.leadFrame() == skewedLeadHead && timeoutClock.followFrame() == headAtTimeout,
                "must fall back to head clock at 0.35s wait timeout");

        // 4) leadTs unavailable -> immediate head fallback (even if followTs is valid or followHead < 0.35 s).
        long earlyFollowHead = (long) (0.05 * sr);
        var leadMissingClock = TahoeStartAlignment.selectPlayoutClock(
                skewedLeadHead, Double.NaN, earlyFollowHead, followTs, sr);
        require(leadMissingClock != null && "head".equals(leadMissingClock.source())
                && leadMissingClock.leadFrame() == skewedLeadHead
                && leadMissingClock.followFrame() == earlyFollowHead,
                "missing leadTs must immediately fall back to head without mixing clocks");

        // 5) Guard invalid followHead / sampleRate.
        require(TahoeStartAlignment.selectPlayoutClock(skewedLeadHead, leadTs, 0L, followTs, sr) == null,
                "followHead==0 must return null");
        require(TahoeStartAlignment.selectPlayoutClock(skewedLeadHead, leadTs, earlyFollowHead, followTs, 0) == null,
                "followSampleRate==0 must return null");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
