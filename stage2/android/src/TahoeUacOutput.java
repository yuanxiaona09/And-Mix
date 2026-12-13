package dev.amautomix.diagnostics;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.function.Consumer;

/** Phase 3 User-Space UAC2 / UAC1 Hardware-Exclusive USB Audio Output.
 *
 *  Opens the connected USB DAC via {@link UsbManager#openDevice}, claims the
 *  Audio Control and Audio Streaming interfaces with {@code force = true}
 *  (detaching the Linux kernel {@code snd-usb-audio} driver so no other app can
 *  mix or output audio to the DAC), configures the chosen alternate setting and
 *  DAC sample-rate clock via USB control transfers, and streams PCM directly
 *  over Linux {@code usbdevfs} isochronous URBs in {@code libam_hq_resample.so}. */
public final class TahoeUacOutput {
    private static final int USB_RECIP_INTERFACE = 0x01;
    private static final int USB_REQ_SET_INTERFACE = 0x0B;

    // UAC2 Clock Source Control requests
    private static final int UAC2_REQ_TYPE_SET_CLASS_IF = 0x21;
    private static final int UAC2_REQ_TYPE_GET_CLASS_IF = 0xA1;
    private static final int UAC2_CS_CUR = 0x01;
    private static final int UAC2_CS_SAM_FREQ_CONTROL = 0x01;

    // UAC1 Endpoint Sampling Frequency Control requests
    private static final int UAC1_REQ_TYPE_SET_CLASS_EP = 0x22;
    private static final int UAC1_SET_CUR = 0x01;
    private static final int UAC1_EP_SAMPLING_FREQ_CONTROL = 0x01;

    // UAC1/UAC2 Feature Unit Volume / Mute control requests
    private static final int UAC2_CS_RANGE = 0x02;
    private static final int UAC1_GET_CUR = 0x81;
    private static final int UAC1_GET_MIN = 0x82;
    private static final int UAC1_GET_MAX = 0x83;
    private static final int UAC1_GET_RES = 0x84;
    private static final int FU_MUTE_CONTROL = 0x01;
    private static final int FU_VOLUME_CONTROL = 0x02;

    private static final String DIRTY_MARKER = "amautomix_uac_dirty";
    private final Consumer<String> logger;

    private Context boundContext;
    private UsbDevice device;
    private UsbDeviceConnection connection;
    private UsbInterface claimedAcInterface;
    private UsbInterface claimedAsInterface;
    private UsbInterface zeroBwAsInterface;
    private int claimedAcIfNum = -1;
    private int claimedAsIfNum = -1;
    private TahoeUacDescriptor.UacConfig uacConfig;
    private TahoeUacDescriptor.StreamAlt activeAlt;

    // Hardware Feature Unit volume state
    private boolean hwVolSupported = false;
    private int hwVolMinRaw = -64 * 256;
    private int hwVolMaxRaw = 0;
    private int hwVolResRaw = 256;
    private int hwVolLastRaw = 0;
    private boolean hwVolUseChannels = false;
    private boolean hwVolMuted = false;

    private final Object digitalGainLock = new Object();
    private volatile long nativeHandle = 0L;
    private int activeRate = 0;
    private int activeChannels = 0;
    private int activeEncoding = 0;

    public TahoeUacOutput(Consumer<String> logger) {
        this.logger = logger != null ? logger : ignored -> {};
    }

    public boolean isOpen() {
        return nativeHandle != 0L && connection != null;
    }

    public int activeRate() {
        return activeRate;
    }

    public int activeChannels() {
        return activeChannels;
    }

    public int activeEncoding() {
        return activeEncoding;
    }

    public String activeDeviceName() {
        if (device == null) return "";
        String name = device.getProductName();
        return name != null ? name : ("USB-" + device.getVendorId() + ":" + device.getProductId());
    }

    public boolean isUac2() {
        return activeAlt != null && activeAlt.isUac2;
    }

    public int activeBitResolution() {
        return activeAlt != null ? activeAlt.bitResolution : 0;
    }

    public int activeSubslotSize() {
        return activeAlt != null ? activeAlt.subslotSize : 0;
    }

    public String activeDeviceKey() {
        if (device == null) return "";
        return DacVolumeStore.keyForUsb(device.getVendorId(), device.getProductId(), device.getProductName());
    }

    public boolean isHardwareVolumeSupported() {
        return isOpen() && hwVolSupported;
    }

    /** Non-invasive USB descriptor check for hardware Feature Unit volume control.
     *  Never claims any USB interface and never disturbs active kernel playback.
     *  Returns {@code Boolean.TRUE}/{@code Boolean.FALSE} when readable, or
     *  {@code null} when USB permission has not yet been granted. */
    public static Boolean probeHardwareVolumeSupport(Context context, UsbDevice dev) {
        if (context == null || dev == null) return null;
        try {
            UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (usb == null || !usb.hasPermission(dev)) return null;
            UsbDeviceConnection conn = usb.openDevice(dev);
            if (conn == null) return null;
            try {
                byte[] raw = conn.getRawDescriptors();
                if (raw == null || raw.length == 0) return null;
                TahoeUacDescriptor.UacConfig cfg = TahoeUacDescriptor.parse(raw);
                if (cfg == null) return Boolean.FALSE;
                return (cfg.playbackFeatureUnit != null && cfg.playbackFeatureUnit.supportsVolume())
                        ? Boolean.TRUE : Boolean.FALSE;
            } finally {
                try { conn.close(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    public double lastHardwareVolumeDb() {
        return hwVolLastRaw / 256.0;
    }

    /** Opens (or reconfigures) hardware-exclusive UAC2/UAC1 streaming for the
     *  requested sample rate and channel count. Returns true on success. */
    public synchronized boolean open(Context context, int sampleRate, int channels,
                                     int inputEncoding, String prefBits) {
        if (context == null || !TahoeResampler.isNativeLoaded()) return false;
        if (isOpen() && activeRate == sampleRate && activeChannels == channels
                && nativeGetLastError(nativeHandle) == 0) {
            return true;
        }

        close("reconfigure");

        UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) return false;
        UsbDevice usbDev = ModuleSettings.findUsbAudioDevice(context);
        if (usbDev == null) return false;
        if (!usbManager.hasPermission(usbDev)) {
            emit("tahoe-exclusive-uac-no-permission dac=" + usbDev.getProductName());
            return false;
        }

        UsbDeviceConnection conn = null;
        try {
            conn = usbManager.openDevice(usbDev);
            if (conn == null) {
                emit("tahoe-exclusive-uac-open-null dac=" + usbDev.getProductName());
                return false;
            }
            byte[] rawDesc = conn.getRawDescriptors();
            TahoeUacDescriptor.UacConfig cfg = TahoeUacDescriptor.parse(rawDesc);
            if (cfg == null) {
                emit("tahoe-exclusive-uac-parse-failed dac=" + usbDev.getProductName()
                        + " rawLen=" + (rawDesc == null ? 0 : rawDesc.length));
                conn.close();
                return false;
            }
            TahoeUacDescriptor.StreamAlt alt = cfg.selectBestAlt(channels, sampleRate, inputEncoding, prefBits);
            if (alt == null) {
                emit("tahoe-exclusive-uac-no-alt dac=" + usbDev.getProductName()
                        + " rate=" + sampleRate + " ch=" + channels
                        + " alts=" + cfg.playbackAlts.size());
                conn.close();
                return false;
            }

            // Claim Audio Control and Audio Streaming interfaces with force=true to
            // detach the Linux kernel snd-usb-audio driver (true hardware exclusivity).
            UsbInterface acIf = findInterface(usbDev, cfg.acInterfaceNumber, 0);
            UsbInterface asIf = findInterface(usbDev, alt.interfaceNumber, alt.altSetting);
            UsbInterface asAlt0 = findInterface(usbDev, alt.interfaceNumber, 0);
            if (asIf == null) {
                emit("tahoe-exclusive-uac-no-as-iface iface=" + alt.interfaceNumber
                        + " alt=" + alt.altSetting);
                conn.close();
                return false;
            }

            if (acIf != null) {
                boolean acClaimed = conn.claimInterface(acIf, true);
                if (!acClaimed) {
                    emit("tahoe-exclusive-uac-claim-ac-failed iface=" + cfg.acInterfaceNumber);
                } else {
                    this.claimedAcInterface = acIf;
                    this.claimedAcIfNum = cfg.acInterfaceNumber;
                }
            }

            if (!conn.claimInterface(asIf, true)) {
                emit("tahoe-exclusive-uac-claim-as-failed iface=" + alt.interfaceNumber);
                releaseAndClose(conn);
                return false;
            }
            this.claimedAsInterface = asIf;
            this.zeroBwAsInterface = asAlt0;
            this.claimedAsIfNum = alt.interfaceNumber;

            // Select the target alternate setting via UsbDeviceConnection.setInterface(),
            // which invokes Linux kernel USBDEVFS_SETINTERFACE so the kernel populates
            // ep_out/ep_in for this alt setting (raw controlTransfer leaves endpoints unbound -> ENOENT).
            if (!conn.setInterface(asIf)) {
                emit("tahoe-exclusive-uac-set-interface-failed alt=" + alt.altSetting);
                releaseAndClose(conn);
                return false;
            }

            // Configure DAC hardware clock sample rate.
            int verifiedRate = configureSampleRate(conn, cfg, alt, sampleRate);
            if (verifiedRate <= 0) {
                emit("tahoe-exclusive-uac-set-rate-failed rate=" + sampleRate
                        + " uac2=" + alt.isUac2 + " clk=" + alt.clockId);
                releaseAndClose(conn);
                return false;
            }

            int fd = conn.getFileDescriptor();
            if (fd < 0) {
                emit("tahoe-exclusive-uac-bad-fd");
                releaseAndClose(conn);
                return false;
            }

            // Determine USB High-Speed vs Full-Speed: UAC2 devices are always HS (8000 uframes/s);
            // UAC1 devices are FS (1000 frames/s).
            int isHighSpeed = alt.isUac2 ? 1 : 0;
            long handle = nativeStart(
                    fd, alt.outEndpoint, alt.feedbackEndpoint,
                    alt.maxPacketSize, alt.interval, isHighSpeed,
                    sampleRate, channels, alt.subslotSize);
            if (handle == 0L) {
                emit("tahoe-exclusive-uac-native-start-failed ep=0x"
                        + Integer.toHexString(alt.outEndpoint));
                releaseAndClose(conn);
                return false;
            }

            this.boundContext = context.getApplicationContext();
            this.device = usbDev;
            this.connection = conn;
            this.uacConfig = cfg;
            this.activeAlt = alt;
            this.nativeHandle = handle;
            this.activeRate = sampleRate;
            this.activeChannels = channels;
            this.activeEncoding = alt.mixerEncoding();
            writeDirtyMarker(this.boundContext, true);
            probeHardwareVolumeLocked(conn, cfg);

            emit("tahoe-exclusive-uac-open dac=" + activeDeviceName()
                    + " uac=" + (alt.isUac2 ? 2 : 1)
                    + " rate=" + sampleRate + "(hw=" + verifiedRate + ")"
                    + " ch=" + channels
                    + " bits=" + alt.bitResolution + "/" + (alt.subslotSize * 8)
                    + " if=" + alt.interfaceNumber + "/" + alt.altSetting
                    + " ep=0x" + Integer.toHexString(alt.outEndpoint)
                    + " fb=0x" + Integer.toHexString(alt.feedbackEndpoint)
                    + " maxPkt=" + alt.maxPacketSize
                    + " intv=" + alt.interval);
            return true;
        } catch (Throwable failure) {
            emit("tahoe-exclusive-uac-exception reason=" + failure.getClass().getSimpleName()
                    + ": " + failure.getMessage());
            releaseAndClose(conn);
            return false;
        }
    }

    /** Returns available frame-aligned byte space in the native UAC ring buffer,
     *  or -1 if closed/faulted. Never blocks. */
    public int freeBytes() {
        long h = nativeHandle;
        if (h == 0L) return -1;
        return nativeFreeBytes(h);
    }

    /** Writes packed PCM bytes from a direct ByteBuffer into the native usbdevfs
     *  ring buffer. When {@code blocking == false} (ExoPlayer WRITE_NON_BLOCKING),
     *  returns immediately with 0..bytes written (never blocking ExoPlayer's
     *  single playback thread). Returns -1 on fatal USB error. */
    public int writeDirect(ByteBuffer directBuf, int offset, int bytes, boolean blocking) {
        long h = nativeHandle;
        if (h == 0L || directBuf == null || !directBuf.isDirect() || bytes <= 0) return -1;
        int written = nativeWrite(h, directBuf, offset, bytes, blocking ? 1 : 0);
        if (written < 0) {
            int err = nativeGetLastError(h);
            emit("tahoe-exclusive-uac-write-error errno=" + err);
        }
        return written;
    }

    public void flush() {
        long h = nativeHandle;
        if (h != 0L) {
            nativeFlush(h);
        }
    }

    public long playedFrames() {
        long h = nativeHandle;
        return h != 0L ? nativeGetPlayedFrames(h) : 0L;
    }

    public synchronized void close(String reason) {
        long h;
        synchronized (digitalGainLock) {
            h = nativeHandle;
            nativeHandle = 0L;
        }
        if (h != 0L) {
            nativeStop(h);
        }
        boolean wasOpen = (connection != null);
        if (connection != null && hwVolSupported && uacConfig != null
                && uacConfig.playbackFeatureUnit != null
                && !"dac-disconnected".equals(reason)) {
            // Restore the DAC's hardware Feature Unit to 0 dB (unmuted, full scale)
            // before handing the USB interface back to Android's snd-usb-audio driver,
            // so non-exclusive system playback is NOT permanently capped at our last
            // exclusive hardware volume level.
            try {
                TahoeUacDescriptor.FeatureUnitInfo fu = uacConfig.playbackFeatureUnit;
                if (fu.hasMasterMute) {
                    writeFuMuteLocked(connection, uacConfig.acInterfaceNumber, fu.unitId, false);
                }
                int restoreRaw = percentToHardwareRaw(100, hwVolMinRaw, hwVolMaxRaw, hwVolResRaw);
                boolean restored = writeFuVolumeRawLocked(connection, uacConfig.acInterfaceNumber,
                        fu.unitId, restoreRaw);
                emit("tahoe-exclusive-hwvol-restore ok=" + restored
                        + " db=" + String.format(java.util.Locale.US, "%.1f", restoreRaw / 256.0)
                        + " reason=" + reason);
            } catch (Throwable ignored) {}
        }
        if (connection != null && zeroBwAsInterface != null) {
            // Return AudioStreaming interface to zero-bandwidth alt 0 before releasing.
            try {
                connection.setInterface(zeroBwAsInterface);
            } catch (Throwable ignored) {}
        }
        releaseAndClose(connection);
        writeDirtyMarker(this.boundContext, false);
        this.connection = null;
        this.device = null;
        this.uacConfig = null;
        this.activeAlt = null;
        this.activeRate = 0;
        this.activeChannels = 0;
        this.activeEncoding = 0;
        this.hwVolSupported = false;
        this.hwVolUseChannels = false;
        this.hwVolMuted = false;
        if (wasOpen) {
            emit("tahoe-exclusive-uac-closed reason=" + reason);
        }
    }

    /** Applies a 0..100% hardware volume level to the DAC's UAC Feature Unit.
     *  Returns true if the DAC accepted the hardware volume transfer. */
    public synchronized boolean setHardwareVolumePercent(int percent) {
        if (!isOpen() || !hwVolSupported || uacConfig == null || uacConfig.playbackFeatureUnit == null) {
            return false;
        }
        int clamped = DacVolumeStore.clampPercent(percent);
        TahoeUacDescriptor.FeatureUnitInfo fu = uacConfig.playbackFeatureUnit;
        if (clamped <= 0) {
            if (fu.hasMasterMute && !hwVolMuted) {
                writeFuMuteLocked(connection, uacConfig.acInterfaceNumber, fu.unitId, true);
                hwVolMuted = true;
            }
            if (hwVolLastRaw == hwVolMinRaw) {
                return true;
            }
            boolean ok = writeFuVolumeRawLocked(connection, uacConfig.acInterfaceNumber, fu.unitId, hwVolMinRaw);
            if (ok) hwVolLastRaw = hwVolMinRaw;
            return ok || fu.hasMasterMute;
        }
        boolean muteChanged = false;
        if (fu.hasMasterMute && hwVolMuted) {
            writeFuMuteLocked(connection, uacConfig.acInterfaceNumber, fu.unitId, false);
            hwVolMuted = false;
            muteChanged = true;
        }
        int targetRaw = percentToHardwareRaw(clamped, hwVolMinRaw, hwVolMaxRaw, hwVolResRaw);
        if (!muteChanged && targetRaw == hwVolLastRaw) {
            return true;
        }
        boolean ok = writeFuVolumeRawLocked(connection, uacConfig.acInterfaceNumber, fu.unitId, targetRaw);
        if (ok) {
            hwVolLastRaw = targetRaw;
        }
        return ok;
    }

    /** Sets the DAC's hardware Feature Unit to 0 dB (max non-boosting headroom,
     *  unmuted) for High-Precision Digital Volume or Fixed 0 dB mode. */
    public synchronized boolean setHardwareVolume0dB() {
        return setHardwareVolumePercent(100);
    }

    /** Maps 1..100% linearly across a perceptual dB floor [-64 dB, 0 dB]
     *  clamped to the DAC's hardware [minRaw, maxRaw] and quantized to resRaw. */
    static int percentToHardwareRaw(int percent, int minRaw, int maxRaw, int resRaw) {
        int clamped = DacVolumeStore.clampPercent(percent);
        int effMax = Math.min(maxRaw, 0);
        if (effMax < minRaw) effMax = maxRaw;
        int effMin = Math.max(minRaw, effMax - 64 * 256);
        if (effMin >= effMax) return effMax;
        if (clamped >= 100) return effMax;
        if (clamped <= 0) return minRaw;
        double frac = clamped / 100.0;
        int raw = (int) Math.round(effMin + frac * (effMax - effMin));
        int step = Math.max(1, resRaw);
        raw = minRaw + Math.round((raw - minRaw) / (float) step) * step;
        if (raw < minRaw) raw = minRaw;
        if (raw > effMax) raw = effMax;
        return raw;
    }

    private void probeHardwareVolumeLocked(UsbDeviceConnection conn, TahoeUacDescriptor.UacConfig cfg) {
        hwVolSupported = false;
        hwVolUseChannels = false;
        hwVolMuted = false;
        hwVolLastRaw = Integer.MIN_VALUE;
        TahoeUacDescriptor.FeatureUnitInfo fu = cfg.playbackFeatureUnit;
        if (conn == null || fu == null || !fu.supportsVolume()) return;

        int ch = fu.hasMasterVolume ? 0 : 1;
        hwVolUseChannels = !fu.hasMasterVolume;
        int wValue = (FU_VOLUME_CONTROL << 8) | ch;
        int wIndex = (fu.unitId << 8) | (cfg.acInterfaceNumber & 0xFF);

        if (cfg.isUac2) {
            byte[] rangeBuf = new byte[64];
            int rc = conn.controlTransfer(
                    UAC2_REQ_TYPE_GET_CLASS_IF, UAC2_CS_RANGE,
                    wValue, wIndex, rangeBuf, rangeBuf.length, 500);
            if (rc >= 8) {
                int numSub = (rangeBuf[0] & 0xFF) | ((rangeBuf[1] & 0xFF) << 8);
                if (numSub >= 1) {
                    int minRaw = (short) ((rangeBuf[2] & 0xFF) | ((rangeBuf[3] & 0xFF) << 8));
                    int maxRaw = (short) ((rangeBuf[4] & 0xFF) | ((rangeBuf[5] & 0xFF) << 8));
                    int resRaw = (rangeBuf[6] & 0xFF) | ((rangeBuf[7] & 0xFF) << 8);
                    // If multiple sub-ranges, span from first min to last max.
                    for (int i = 1; i < numSub && (2 + (i + 1) * 6) <= rc; i++) {
                        int off = 2 + i * 6;
                        int subMin = (short) ((rangeBuf[off] & 0xFF) | ((rangeBuf[off + 1] & 0xFF) << 8));
                        int subMax = (short) ((rangeBuf[off + 2] & 0xFF) | ((rangeBuf[off + 3] & 0xFF) << 8));
                        if (subMin < minRaw) minRaw = subMin;
                        if (subMax > maxRaw) maxRaw = subMax;
                    }
                    if (maxRaw > minRaw) {
                        hwVolMinRaw = minRaw;
                        hwVolMaxRaw = maxRaw;
                        hwVolResRaw = Math.max(1, resRaw);
                        hwVolSupported = true;
                    }
                }
            }
        } else {
            byte[] bMin = new byte[2];
            byte[] bMax = new byte[2];
            byte[] bRes = new byte[2];
            int rMin = conn.controlTransfer(UAC2_REQ_TYPE_GET_CLASS_IF, UAC1_GET_MIN, wValue, wIndex, bMin, 2, 500);
            int rMax = conn.controlTransfer(UAC2_REQ_TYPE_GET_CLASS_IF, UAC1_GET_MAX, wValue, wIndex, bMax, 2, 500);
            int rRes = conn.controlTransfer(UAC2_REQ_TYPE_GET_CLASS_IF, UAC1_GET_RES, wValue, wIndex, bRes, 2, 500);
            if (rMin == 2 && rMax == 2) {
                int minRaw = (short) ((bMin[0] & 0xFF) | ((bMin[1] & 0xFF) << 8));
                int maxRaw = (short) ((bMax[0] & 0xFF) | ((bMax[1] & 0xFF) << 8));
                int resRaw = (rRes == 2) ? ((bRes[0] & 0xFF) | ((bRes[1] & 0xFF) << 8)) : 256;
                if (maxRaw > minRaw) {
                    hwVolMinRaw = minRaw;
                    hwVolMaxRaw = maxRaw;
                    hwVolResRaw = Math.max(1, resRaw);
                    hwVolSupported = true;
                }
            }
        }

        emit("tahoe-exclusive-hwvol-probe supported=" + hwVolSupported
                + " fu=" + fu.unitId + " chMode=" + (hwVolUseChannels ? "LR" : "master")
                + " minDb=" + String.format(java.util.Locale.US, "%.1f", hwVolMinRaw / 256.0)
                + " maxDb=" + String.format(java.util.Locale.US, "%.1f", hwVolMaxRaw / 256.0)
                + " resDb=" + String.format(java.util.Locale.US, "%.2f", hwVolResRaw / 256.0));
    }

    private boolean writeFuVolumeRawLocked(UsbDeviceConnection conn, int acIfNum, int fuId, int raw) {
        if (conn == null) return false;
        byte[] payload = new byte[]{
                (byte) (raw & 0xFF),
                (byte) ((raw >> 8) & 0xFF)
        };
        int wIndex = (fuId << 8) | (acIfNum & 0xFF);
        if (!hwVolUseChannels) {
            int rc = conn.controlTransfer(
                    UAC2_REQ_TYPE_SET_CLASS_IF, UAC2_CS_CUR,
                    (FU_VOLUME_CONTROL << 8), wIndex, payload, 2, 120);
            if (rc == payload.length) return true;
            hwVolUseChannels = true;
        }
        // Fallback or channel-only FU: write Left (1) and Right (2).
        int rc1 = conn.controlTransfer(
                UAC2_REQ_TYPE_SET_CLASS_IF, UAC2_CS_CUR,
                (FU_VOLUME_CONTROL << 8) | 1, wIndex, payload, 2, 120);
        int rc2 = conn.controlTransfer(
                UAC2_REQ_TYPE_SET_CLASS_IF, UAC2_CS_CUR,
                (FU_VOLUME_CONTROL << 8) | 2, wIndex, payload, 2, 120);
        return rc1 >= 0 || rc2 >= 0;
    }

    private void writeFuMuteLocked(UsbDeviceConnection conn, int acIfNum, int fuId, boolean mute) {
        if (conn == null) return;
        byte[] payload = new byte[]{(byte) (mute ? 1 : 0)};
        int wIndex = (fuId << 8) | (acIfNum & 0xFF);
        conn.controlTransfer(
                UAC2_REQ_TYPE_SET_CLASS_IF, UAC2_CS_CUR,
                (FU_MUTE_CONTROL << 8), wIndex, payload, 1, 120);
    }

    private int configureSampleRate(UsbDeviceConnection conn,
                                    TahoeUacDescriptor.UacConfig cfg,
                                    TahoeUacDescriptor.StreamAlt alt,
                                    int sampleRate) {
        if (alt.isUac2) {
            int clockId = alt.clockId > 0 ? alt.clockId : cfg.defaultClockId;
            if (clockId <= 0) return sampleRate; // Fixed-clock UAC2 device
            byte[] rateLe4 = new byte[]{
                    (byte) (sampleRate & 0xFF),
                    (byte) ((sampleRate >> 8) & 0xFF),
                    (byte) ((sampleRate >> 16) & 0xFF),
                    (byte) ((sampleRate >> 24) & 0xFF)
            };
            int wValue = UAC2_CS_SAM_FREQ_CONTROL << 8;
            int wIndex = (clockId << 8) | (cfg.acInterfaceNumber & 0xFF);
            int rc = conn.controlTransfer(
                    UAC2_REQ_TYPE_SET_CLASS_IF, UAC2_CS_CUR,
                    wValue, wIndex, rateLe4, 4, 1000);
            if (rc < 0) return -1;

            // Read back current clock frequency to verify DAC accepted the rate.
            byte[] readBack = new byte[4];
            int rrc = conn.controlTransfer(
                    UAC2_REQ_TYPE_GET_CLASS_IF, UAC2_CS_CUR,
                    wValue, wIndex, readBack, 4, 1000);
            if (rrc == 4) {
                int actual = (readBack[0] & 0xFF)
                        | ((readBack[1] & 0xFF) << 8)
                        | ((readBack[2] & 0xFF) << 16)
                        | ((readBack[3] & 0xFF) << 24);
                if (actual > 0) return actual;
            }
            return sampleRate;
        } else {
            // UAC1: 3-byte LE sampling frequency on the OUT endpoint.
            byte[] rateLe3 = new byte[]{
                    (byte) (sampleRate & 0xFF),
                    (byte) ((sampleRate >> 8) & 0xFF),
                    (byte) ((sampleRate >> 16) & 0xFF)
            };
            int wValue = UAC1_EP_SAMPLING_FREQ_CONTROL << 8;
            int wIndex = alt.outEndpoint & 0xFF;
            int rc = conn.controlTransfer(
                    UAC1_REQ_TYPE_SET_CLASS_EP, UAC1_SET_CUR,
                    wValue, wIndex, rateLe3, 3, 1000);
            // Some UAC1 DACs only support a single fixed rate and STALL SET_CUR;
            // allow proceeding if the descriptor explicitly lists this rate.
            if (rc < 0 && alt.discreteRates.length == 1 && alt.discreteRates[0] == sampleRate) {
                return sampleRate;
            }
            return rc >= 0 ? sampleRate : -1;
        }
    }

    private void releaseAndClose(UsbDeviceConnection conn) {
        if (conn != null) {
            int fd = -1;
            try { fd = conn.getFileDescriptor(); } catch (Throwable ignored) {}
            if (claimedAsInterface != null) {
                try { conn.releaseInterface(claimedAsInterface); } catch (Throwable ignored) {}
            }
            if (claimedAcInterface != null) {
                try { conn.releaseInterface(claimedAcInterface); } catch (Throwable ignored) {}
            }
            // Re-attach Linux kernel snd-usb-audio driver via USBDEVFS_CONNECT so
            // Android system audio recovers immediately without unplugging the DAC!
            if (fd >= 0 && TahoeResampler.isNativeLoaded()) {
                if (claimedAcIfNum >= 0) {
                    try { nativeReconnectDriver(fd, claimedAcIfNum); } catch (Throwable ignored) {}
                }
                if (claimedAsIfNum >= 0) {
                    try { nativeReconnectDriver(fd, claimedAsIfNum); } catch (Throwable ignored) {}
                }
            }
            try { conn.close(); } catch (Throwable ignored) {}
        }
        claimedAsInterface = null;
        claimedAcInterface = null;
        zeroBwAsInterface = null;
        claimedAcIfNum = -1;
        claimedAsIfNum = -1;
    }

    private static UsbInterface findInterface(UsbDevice dev, int ifaceNum, int altSetting) {
        int count = dev.getInterfaceCount();
        for (int i = 0; i < count; i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface != null && iface.getId() == ifaceNum
                    && iface.getAlternateSetting() == altSetting) {
                return iface;
            }
        }
        return null;
    }

    /** Recovers a USB DAC whose kernel {@code snd-usb-audio} driver remained
     *  detached after Apple Music was force-stopped or swiped away while UAC
     *  Exclusive mode was active. Runs safely on cold startup when Exclusive
     *  mode is OFF so system audio recovers immediately without replugging. */
    public static boolean recoverOrphanedKernelDriver(Context context, Consumer<String> log) {
        if (context == null || !TahoeResampler.isNativeLoaded()) return false;
        Consumer<String> out = log != null ? log : ignored -> {};
        boolean dirty = hasDirtyMarker(context);
        UsbDevice usbDev = ModuleSettings.findUsbAudioDevice(context);
        if (usbDev == null) {
            if (dirty) writeDirtyMarker(context, false);
            return false;
        }
        String systemDac = ModuleSettings.detectExternalDac(context);
        if (!dirty && systemDac != null) {
            return false;
        }
        UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usbManager == null || !usbManager.hasPermission(usbDev)) {
            if (dirty) {
                out.accept("tahoe-exclusive-uac-recover-skip reason=no-permission dirty=true");
            }
            return false;
        }
        UsbDeviceConnection conn = null;
        try {
            conn = usbManager.openDevice(usbDev);
            if (conn == null) return false;
            int fd = conn.getFileDescriptor();
            if (fd < 0) return false;
            HashSet<Integer> audioIfIds = new HashSet<>();
            int count = usbDev.getInterfaceCount();
            for (int i = 0; i < count; i++) {
                UsbInterface iface = usbDev.getInterface(i);
                if (iface != null && iface.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO) {
                    audioIfIds.add(iface.getId());
                }
            }
            int reconnected = 0;
            for (int ifId : audioIfIds) {
                try {
                    if (nativeReconnectDriver(fd, ifId) == 0) reconnected++;
                } catch (Throwable ignored) {}
            }
            writeDirtyMarker(context, false);
            out.accept("tahoe-exclusive-uac-recovered dac=" + usbDev.getProductName()
                    + " dirty=" + dirty + " systemDac=" + (systemDac != null)
                    + " audioIfs=" + audioIfIds.size() + " ok=" + reconnected);
            return reconnected > 0;
        } catch (Throwable failure) {
            out.accept("tahoe-exclusive-uac-recover-error reason=" + failure.getClass().getSimpleName());
            return false;
        } finally {
            if (conn != null) {
                try { conn.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static File dirtyMarkerFile(Context context) {
        if (context == null) return null;
        File dir = context.getExternalFilesDir(null);
        return dir != null ? new File(dir, DIRTY_MARKER) : null;
    }

    private static boolean hasDirtyMarker(Context context) {
        File f = dirtyMarkerFile(context);
        return f != null && f.isFile();
    }

    private static void writeDirtyMarker(Context context, boolean dirty) {
        File f = dirtyMarkerFile(context);
        if (f == null) return;
        try {
            if (dirty) {
                try (var out = new java.io.FileOutputStream(f, false)) {
                    out.write('1');
                }
            } else if (f.exists()) {
                f.delete();
            }
        } catch (Throwable ignored) {}
    }

    private void emit(String line) {
        logger.accept(line);
    }

    private static native long nativeStart(
            int fd, int outEp, int fbEp, int maxPacketSize, int interval,
            int isHighSpeed, int sampleRate, int channels, int subslotBytes);

    private static native int nativeFreeBytes(long handle);

    private static native int nativeWrite(long handle, ByteBuffer directBuf, int offset, int bytes, int blocking);

    private static native void nativeFlush(long handle);

    private static native long nativeGetPlayedFrames(long handle);

    private static native int nativeGetLastError(long handle);

    private static native void nativeStop(long handle);

    /** Sets gain at the USB URB boundary without waiting for Feature Unit transfers. */
    public void setDigitalGain(float gain, boolean snap) {
        synchronized (digitalGainLock) {
            long h = nativeHandle;
            if (h != 0L) nativeSetDigitalGain(h, gain, snap ? 1 : 0);
        }
    }

    private static native void nativeSetDigitalGain(long handle, float gain, int snap);

    private static native int nativeReconnectDriver(int fd, int ifno);
}
