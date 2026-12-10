package dev.amautomix.diagnostics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Pure-Java USB Audio Class (UAC2 / UAC1) raw descriptor parser & format selector.
 *
 *  Parses {@code UsbDeviceConnection.getRawDescriptors()} into Audio Control
 *  metadata (UAC version, AC interface number, clock source IDs) and Audio
 *  Streaming OUT alternate settings (PCM subslot size, bit resolution,
 *  isochronous OUT endpoint, optional async feedback IN endpoint, and UAC1
 *  discrete/continuous sample rate ranges).
 *
 *  Zero Android framework imports so it runs directly in host unit tests. */
public final class TahoeUacDescriptor {
    public static final int DESC_CONFIGURATION = 0x02;
    public static final int DESC_INTERFACE = 0x04;
    public static final int DESC_ENDPOINT = 0x05;
    public static final int DESC_CS_INTERFACE = 0x24;
    public static final int DESC_CS_ENDPOINT = 0x25;

    public static final int USB_CLASS_AUDIO = 0x01;
    public static final int AUDIO_SUBCLASS_CONTROL = 0x01;
    public static final int AUDIO_SUBCLASS_STREAMING = 0x02;
    public static final int AUDIO_PROTOCOL_UAC2 = 0x20;

    public static final int SYNC_NONE = 0;
    public static final int SYNC_ASYNC = 1;
    public static final int SYNC_ADAPTIVE = 2;
    public static final int SYNC_SYNC = 3;

    public static final class StreamAlt {
        public final int interfaceNumber;
        public final int altSetting;
        public final boolean isUac2;
        public final int terminalLink;
        public final int clockId;
        public final int channels;
        public final int subslotSize;     // 2, 3, or 4 bytes per sample
        public final int bitResolution;   // 16, 24, or 32 valid bits
        public final boolean isPcm;
        public final int outEndpoint;     // e.g. 0x01
        public final int maxPacketSize;   // effective max packet bytes (incl. HS multiplier)
        public final int interval;        // bInterval (>= 1)
        public final int syncType;        // SYNC_ASYNC / ADAPTIVE / SYNC
        public final int feedbackEndpoint; // 0 if none, else e.g. 0x81
        public final int feedbackInterval;
        public final int[] discreteRates; // non-empty for UAC1 discrete; empty for UAC2 or continuous
        public final int minContinuousRate;
        public final int maxContinuousRate;

        StreamAlt(int interfaceNumber, int altSetting, boolean isUac2, int terminalLink,
                  int clockId, int channels, int subslotSize, int bitResolution, boolean isPcm,
                  int outEndpoint, int maxPacketSize, int interval, int syncType,
                  int feedbackEndpoint, int feedbackInterval,
                  int[] discreteRates, int minContinuousRate, int maxContinuousRate) {
            this.interfaceNumber = interfaceNumber;
            this.altSetting = altSetting;
            this.isUac2 = isUac2;
            this.terminalLink = terminalLink;
            this.clockId = clockId;
            this.channels = channels;
            this.subslotSize = subslotSize;
            this.bitResolution = bitResolution;
            this.isPcm = isPcm;
            this.outEndpoint = outEndpoint;
            this.maxPacketSize = maxPacketSize;
            this.interval = interval;
            this.syncType = syncType;
            this.feedbackEndpoint = feedbackEndpoint;
            this.feedbackInterval = feedbackInterval;
            this.discreteRates = discreteRates != null ? discreteRates : new int[0];
            this.minContinuousRate = minContinuousRate;
            this.maxContinuousRate = maxContinuousRate;
        }

        public boolean supportsRate(int rate) {
            if (rate <= 0) return false;
            if (isUac2) return true; // UAC2 clock source rates are negotiated via SET_CUR / RANGE
            if (discreteRates.length > 0) {
                for (int r : discreteRates) {
                    if (r == rate) return true;
                }
                return false;
            }
            if (minContinuousRate > 0 && maxContinuousRate >= minContinuousRate) {
                return rate >= minContinuousRate && rate <= maxContinuousRate;
            }
            return true;
        }

        /** Maps subslotSize (2/3/4) to TahoeExclusiveMixer encoding constant. */
        public int mixerEncoding() {
            return switch (subslotSize) {
                case 2 -> TahoeExclusiveMixer.ENC_PCM_16BIT;
                case 3 -> TahoeExclusiveMixer.ENC_PCM_24BIT_PACKED;
                case 4 -> TahoeExclusiveMixer.ENC_PCM_32BIT;
                default -> 0;
            };
        }

        @Override
        public String toString() {
            return "Alt(if=" + interfaceNumber + "/" + altSetting
                    + " uac=" + (isUac2 ? 2 : 1)
                    + " ch=" + channels
                    + " " + bitResolution + "b/" + subslotSize + "B"
                    + " ep=0x" + Integer.toHexString(outEndpoint)
                    + " maxPkt=" + maxPacketSize
                    + " intv=" + interval
                    + " fb=0x" + Integer.toHexString(feedbackEndpoint)
                    + " clk=" + clockId + ")";
        }
    }

    public static final class FeatureUnitInfo {
        public final int unitId;
        public final int sourceId;
        public final boolean isUac2;
        public final boolean hasMasterMute;
        public final boolean hasMasterVolume;
        public final boolean hasChannelVolume;

        FeatureUnitInfo(int unitId, int sourceId, boolean isUac2,
                        boolean hasMasterMute, boolean hasMasterVolume, boolean hasChannelVolume) {
            this.unitId = unitId;
            this.sourceId = sourceId;
            this.isUac2 = isUac2;
            this.hasMasterMute = hasMasterMute;
            this.hasMasterVolume = hasMasterVolume;
            this.hasChannelVolume = hasChannelVolume;
        }

        public boolean supportsVolume() {
            return hasMasterVolume || hasChannelVolume;
        }
    }

    public static final class UacConfig {
        public final boolean isUac2;
        public final int bcdAdc;
        public final int acInterfaceNumber;
        public final int defaultClockId;
        public final FeatureUnitInfo playbackFeatureUnit;
        public final List<StreamAlt> playbackAlts;

        UacConfig(boolean isUac2, int bcdAdc, int acInterfaceNumber,
                  int defaultClockId, FeatureUnitInfo playbackFeatureUnit,
                  List<StreamAlt> playbackAlts) {
            this.isUac2 = isUac2;
            this.bcdAdc = bcdAdc;
            this.acInterfaceNumber = acInterfaceNumber;
            this.defaultClockId = defaultClockId;
            this.playbackFeatureUnit = playbackFeatureUnit;
            this.playbackAlts = Collections.unmodifiableList(playbackAlts);
        }

        /** Selects the best playback alternate setting for the requested
         *  channel count, sample rate, input encoding, and user bit-depth preference. */
        public StreamAlt selectBestAlt(int channels, int sampleRate, int inputEncoding, String prefBits) {
            if (playbackAlts.isEmpty()) return null;
            int[] subslotOrder = preferredSubslotOrder(inputEncoding, prefBits);

            // Pass 1: exact channels + rate supported + preferred subslot order
            for (int wantedSubslot : subslotOrder) {
                StreamAlt best = null;
                for (StreamAlt alt : playbackAlts) {
                    if (!alt.isPcm || alt.outEndpoint == 0) continue;
                    if (alt.channels != channels) continue;
                    if (!alt.supportsRate(sampleRate)) continue;
                    if (alt.subslotSize != wantedSubslot) continue;
                    if (best == null || alt.bitResolution > best.bitResolution) {
                        best = alt;
                    }
                }
                if (best != null) return best;
            }

            // Pass 2: exact channels + any PCM subslot supporting rate
            for (StreamAlt alt : playbackAlts) {
                if (alt.isPcm && alt.outEndpoint != 0 && alt.channels == channels && alt.supportsRate(sampleRate)) {
                    return alt;
                }
            }
            return null;
        }

        private static int[] preferredSubslotOrder(int inputEncoding, String prefBits) {
            if ("16".equalsIgnoreCase(prefBits)) return new int[]{2, 3, 4};
            if ("24".equalsIgnoreCase(prefBits)) return new int[]{3, 4, 2};
            if ("32".equalsIgnoreCase(prefBits)) return new int[]{4, 3, 2};
            // Auto: prefer highest native DAC precision (32-bit / 24-bit) so digital
            // safe-volume attenuation and float32 mixing preserve full dynamic range.
            return new int[]{4, 3, 2};
        }
    }

    private static final class AltBuilder {
        int interfaceNumber;
        int altSetting;
        boolean isUac2;
        int terminalLink;
        int channels;
        int subslotSize;
        int bitResolution;
        boolean isPcm;
        int outEndpoint;
        int maxPacketSize;
        int interval = 1;
        int syncType;
        int feedbackEndpoint;
        int feedbackInterval = 1;
        int[] discreteRates;
        int minContinuousRate;
        int maxContinuousRate;

        boolean hasOutputDataEndpoint() {
            return outEndpoint != 0 && isPcm && channels > 0 && subslotSize >= 2 && subslotSize <= 4;
        }
    }

    private TahoeUacDescriptor() {}

    /** Parses a raw USB descriptor byte blob (typically starting with Device
     *  descriptor followed by Configuration/Interface/Endpoint descriptors). */
    public static UacConfig parse(byte[] raw) {
        if (raw == null || raw.length < 9) return null;

        int acInterfaceNumber = -1;
        int bcdAdc = 0;
        boolean globalUac2 = false;
        int firstClockId = 0;
        int writableClockId = 0;

        Map<Integer, Integer> inputTerminalClock = new HashMap<>();
        Map<Integer, Integer> clockSelectorFirstSource = new HashMap<>();
        java.util.Set<Integer> usbStreamingInputTerminals = new java.util.HashSet<>();
        List<FeatureUnitInfo> featureUnits = new ArrayList<>();
        List<AltBuilder> builders = new ArrayList<>();

        int curClass = -1;
        int curSubClass = -1;
        int curProtocol = -1;
        AltBuilder curAlt = null;

        int pos = 0;
        while (pos + 2 <= raw.length) {
            int len = raw[pos] & 0xFF;
            if (len < 2 || pos + len > raw.length) break;
            int type = raw[pos + 1] & 0xFF;

            if (type == DESC_INTERFACE && len >= 9) {
                if (curAlt != null && curAlt.hasOutputDataEndpoint()) {
                    builders.add(curAlt);
                }
                curAlt = null;

                int ifNum = raw[pos + 2] & 0xFF;
                int altSet = raw[pos + 3] & 0xFF;
                curClass = raw[pos + 5] & 0xFF;
                curSubClass = raw[pos + 6] & 0xFF;
                curProtocol = raw[pos + 7] & 0xFF;

                if (curClass == USB_CLASS_AUDIO && curSubClass == AUDIO_SUBCLASS_CONTROL) {
                    if (acInterfaceNumber < 0) acInterfaceNumber = ifNum;
                    if (curProtocol == AUDIO_PROTOCOL_UAC2) globalUac2 = true;
                } else if (curClass == USB_CLASS_AUDIO && curSubClass == AUDIO_SUBCLASS_STREAMING) {
                    if (altSet > 0) {
                        curAlt = new AltBuilder();
                        curAlt.interfaceNumber = ifNum;
                        curAlt.altSetting = altSet;
                        curAlt.isUac2 = (curProtocol == AUDIO_PROTOCOL_UAC2) || globalUac2;
                    }
                }
            } else if (type == DESC_CS_INTERFACE && len >= 3 && curClass == USB_CLASS_AUDIO) {
                int subType = raw[pos + 2] & 0xFF;
                if (curSubClass == AUDIO_SUBCLASS_CONTROL) {
                    if (subType == 0x01 && len >= 5) { // HEADER
                        bcdAdc = le16(raw, pos + 3);
                        if (bcdAdc >= 0x0200) globalUac2 = true;
                    } else if (subType == 0x0A && len >= 6) { // UAC2 CLOCK_SOURCE
                        int clockId = raw[pos + 3] & 0xFF;
                        int bmControls = raw[pos + 5] & 0xFF;
                        if (firstClockId == 0) firstClockId = clockId;
                        if (writableClockId == 0 && (bmControls & 0x03) == 0x03) {
                            writableClockId = clockId;
                        }
                    } else if (subType == 0x0B && len >= 6) { // UAC2 CLOCK_SELECTOR
                        int selId = raw[pos + 3] & 0xFF;
                        int nrPins = raw[pos + 4] & 0xFF;
                        if (nrPins >= 1 && len >= 6) {
                            clockSelectorFirstSource.put(selId, raw[pos + 5] & 0xFF);
                        }
                    } else if (subType == 0x02 && len >= 8) { // INPUT_TERMINAL
                        int termId = raw[pos + 3] & 0xFF;
                        int termType = le16(raw, pos + 4);
                        if (termType == 0x0101) {
                            usbStreamingInputTerminals.add(termId);
                            if (globalUac2 && len >= 8) {
                                // UAC2 Input Terminal: byte 7 is bCSourceID
                                inputTerminalClock.put(termId, raw[pos + 7] & 0xFF);
                            }
                        }
                    } else if (subType == 0x06 && len >= 6) { // FEATURE_UNIT
                        int unitId = raw[pos + 3] & 0xFF;
                        int sourceId = raw[pos + 4] & 0xFF;
                        if (globalUac2 && len >= 10) {
                            // UAC2 Feature Unit: bmaControls(0) is 4 bytes at offset 5.
                            // Bits 0..1 = Mute (3=R/W), Bits 2..3 = Volume (3=R/W).
                            int bma0 = le32(raw, pos + 5);
                            boolean masterMute = (bma0 & 0x03) == 0x03;
                            boolean masterVol = ((bma0 >> 2) & 0x03) == 0x03;
                            boolean chVol = false;
                            if (len >= 14) {
                                int bma1 = le32(raw, pos + 9);
                                chVol = ((bma1 >> 2) & 0x03) == 0x03;
                            }
                            featureUnits.add(new FeatureUnitInfo(
                                    unitId, sourceId, true, masterMute, masterVol, chVol));
                        } else if (!globalUac2 && len >= 7) {
                            // UAC1 Feature Unit: byte 5 is bControlSize (1 or 2),
                            // followed by bmaControls(0), bmaControls(1)...
                            int ctrlSize = raw[pos + 5] & 0xFF;
                            if (ctrlSize >= 1 && len >= 6 + ctrlSize) {
                                int bma0 = raw[pos + 6] & 0xFF;
                                boolean masterMute = (bma0 & 0x01) != 0;
                                boolean masterVol = (bma0 & 0x02) != 0;
                                boolean chVol = false;
                                if (len >= 6 + ctrlSize * 2) {
                                    int bma1 = raw[pos + 6 + ctrlSize] & 0xFF;
                                    chVol = (bma1 & 0x02) != 0;
                                }
                                featureUnits.add(new FeatureUnitInfo(
                                        unitId, sourceId, false, masterMute, masterVol, chVol));
                            }
                        }
                    }
                } else if (curSubClass == AUDIO_SUBCLASS_STREAMING && curAlt != null) {
                    boolean uac2 = curAlt.isUac2 || globalUac2;
                    curAlt.isUac2 = uac2;
                    if (subType == 0x01) { // AS_GENERAL
                        if (uac2 && len >= 16) {
                            curAlt.terminalLink = raw[pos + 3] & 0xFF;
                            int formatType = raw[pos + 5] & 0xFF;
                            int bmFormats = le32(raw, pos + 6);
                            curAlt.channels = raw[pos + 10] & 0xFF;
                            curAlt.isPcm = (formatType == 1) && ((bmFormats & 0x01) != 0);
                        } else if (!uac2 && len >= 7) {
                            curAlt.terminalLink = raw[pos + 3] & 0xFF;
                            int formatTag = le16(raw, pos + 5);
                            curAlt.isPcm = (formatTag == 0x0001);
                        }
                    } else if (subType == 0x02) { // FORMAT_TYPE
                        int formatType = len >= 4 ? (raw[pos + 3] & 0xFF) : 0;
                        if (formatType == 1) {
                            if (uac2 && len >= 6) {
                                curAlt.subslotSize = raw[pos + 4] & 0xFF;
                                curAlt.bitResolution = raw[pos + 5] & 0xFF;
                            } else if (!uac2 && len >= 8) {
                                curAlt.channels = raw[pos + 4] & 0xFF;
                                curAlt.subslotSize = raw[pos + 5] & 0xFF;
                                curAlt.bitResolution = raw[pos + 6] & 0xFF;
                                int freqType = raw[pos + 7] & 0xFF;
                                if (freqType == 0 && len >= 14) {
                                    curAlt.minContinuousRate = le24(raw, pos + 8);
                                    curAlt.maxContinuousRate = le24(raw, pos + 11);
                                } else if (freqType > 0 && len >= 8 + freqType * 3) {
                                    int[] rates = new int[freqType];
                                    for (int i = 0; i < freqType; i++) {
                                        rates[i] = le24(raw, pos + 8 + i * 3);
                                    }
                                    curAlt.discreteRates = rates;
                                }
                            }
                        }
                    }
                }
            } else if (type == DESC_ENDPOINT && len >= 7 && curAlt != null
                    && curClass == USB_CLASS_AUDIO && curSubClass == AUDIO_SUBCLASS_STREAMING) {
                int epAddr = raw[pos + 2] & 0xFF;
                int attrs = raw[pos + 3] & 0xFF;
                int transferType = attrs & 0x03;
                if (transferType == 1) { // Isochronous
                    int rawMaxPkt = le16(raw, pos + 4);
                    int pktSize = rawMaxPkt & 0x07FF;
                    int mult = ((rawMaxPkt >> 11) & 0x03) + 1;
                    int intv = Math.max(1, raw[pos + 6] & 0xFF);
                    boolean isIn = (epAddr & 0x80) != 0;
                    if (!isIn) {
                        curAlt.outEndpoint = epAddr;
                        curAlt.maxPacketSize = pktSize * mult;
                        curAlt.interval = intv;
                        curAlt.syncType = (attrs >> 2) & 0x03;
                    } else {
                        // ISO IN endpoint inside an OUT AudioStreaming alt setting is feedback.
                        curAlt.feedbackEndpoint = epAddr;
                        curAlt.feedbackInterval = intv;
                    }
                }
            }

            pos += len;
        }

        if (curAlt != null && curAlt.hasOutputDataEndpoint()) {
            builders.add(curAlt);
        }

        if (acInterfaceNumber < 0 || builders.isEmpty()) {
            return null;
        }

        int defaultClock = writableClockId != 0 ? writableClockId : firstClockId;
        List<StreamAlt> alts = new ArrayList<>(builders.size());
        for (AltBuilder b : builders) {
            int clk = defaultClock;
            Integer termClk = inputTerminalClock.get(b.terminalLink);
            if (termClk != null && termClk > 0) {
                Integer resolved = clockSelectorFirstSource.get(termClk);
                clk = (resolved != null && resolved > 0) ? resolved : termClk;
            }
            alts.add(new StreamAlt(
                    b.interfaceNumber, b.altSetting, b.isUac2, b.terminalLink, clk,
                    b.channels, b.subslotSize, b.bitResolution, b.isPcm,
                    b.outEndpoint, b.maxPacketSize, b.interval, b.syncType,
                    b.feedbackEndpoint, b.feedbackInterval,
                    b.discreteRates != null ? Arrays.copyOf(b.discreteRates, b.discreteRates.length) : null,
                    b.minContinuousRate, b.maxContinuousRate));
        }

        FeatureUnitInfo playbackFu = null;
        for (FeatureUnitInfo fu : featureUnits) {
            if (usbStreamingInputTerminals.contains(fu.sourceId) && fu.supportsVolume()) {
                playbackFu = fu;
                break;
            }
        }
        if (playbackFu == null) {
            for (FeatureUnitInfo fu : featureUnits) {
                if (fu.supportsVolume()) {
                    playbackFu = fu;
                    break;
                }
            }
        }

        return new UacConfig(globalUac2, bcdAdc, acInterfaceNumber, defaultClock, playbackFu, alts);
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int le24(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16);
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF)
                | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16)
                | ((b[o + 3] & 0xFF) << 24);
    }
}
