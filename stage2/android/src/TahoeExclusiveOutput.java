package dev.amautomix.diagnostics;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioMixerAttributes;
import android.media.AudioTrack;
import android.media.VolumeProvider;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.PowerManager;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Stage 3 Exclusive Output Router (Phase 2 + Phase 3 Dual-Mode, Zero-Contention).
 *
 *  Primary mode (Phase 3): User-space UAC2/UAC1 {@code usbdevfs} direct driver
 *  ({@link TahoeUacOutput}) — claims the USB DAC interfaces with
 *  {@code force=true}, detaching kernel {@code snd-usb-audio} for true hardware
 *  exclusivity (other apps are silenced) and streaming bit-perfect isochronous
 *  URBs directly to the DAC.
 *
 *  Fallback mode (Phase 2): Android 14+ {@code MIXER_BEHAVIOR_BIT_PERFECT}
 *  {@link AudioTrack} via {@link AudioManager#setPreferredMixerAttributes}.
 *
 *  Concurrency design:
 *  - {@code stateLock} protects fast (<1 us) lane metadata reads/updates and is
 *    NEVER held across blocking USB/AudioTrack writes or secondary backpressure.
 *  - {@code ioLock} serializes primary-lane hardware I/O and track open/close.
 *  - Secondary AutoMix lane blocks smoothly on {@link TahoeExclusiveMixer}
 *    (~120 ms cap) with live crossfade gain applied at mix time and sample-exact
 *    alignment against the primary lane's transition start frame. */
public final class TahoeExclusiveOutput {
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final int REMOTE_VOLUME_MAX_STEPS = 100;
    private static final long VOLUME_SAVE_DELAY_MS = 80;

    private static final ThreadLocal<Boolean> INTERNAL_HOST_CALL =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ThreadLocal<Boolean> INTERNAL_SESSION_CALL =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static final class HostLaneState {
        volatile float gain = 1.0f;
        long baseHeadOffset = 0L;
        boolean headSeeded = false;
        long writtenFrames = 0L;
        long headFrames = 0L;
        long uacBasePlayed = 0L;
        boolean uacBaseValid = false;
        boolean playing = false;
        boolean paused = false;
        boolean hostPausedByExclusive = false;
        long lastWriteNs = 0L;
    }

    private final Object stateLock = new Object();
    private final Object ioLock = new Object();

    private final Consumer<String> logger;
    private static final TahoeExclusiveVolume UNITY_VOLUME = createUnityVolume();

    private static TahoeExclusiveVolume createUnityVolume() {
        TahoeExclusiveVolume v = new TahoeExclusiveVolume();
        v.snapToRatio(1.0f);
        return v;
    }

    private final TahoeExclusiveVolume volume = new TahoeExclusiveVolume();
    private final TahoeExclusiveMixer mixer = new TahoeExclusiveMixer();
    private final TahoeUacOutput uacOutput;
    private final WeakHashMap<AudioTrack, HostLaneState> hostLanes = new WeakHashMap<>();
    private final WeakHashMap<AudioTrack, Float> lastKnownTrackGains = new WeakHashMap<>();
    private final WeakHashMap<AudioTrack, Long> releasedHeadOffsets = new WeakHashMap<>();
    private final WeakHashMap<AudioTrack, Boolean> tracksPendingResume = new WeakHashMap<>();

    private volatile int lastMirroredSystemIndex = -1;
    private volatile long lastMirroredSystemNs = 0L;

    private final java.util.concurrent.ExecutorService volumeWorker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "tahoe-uac-vol");
                t.setDaemon(true);
                return t;
            });
    private final Object volumeLock = new Object();
    private final ScheduledThreadPoolExecutor volumeSideEffects = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "tahoe-volume-save");
        t.setDaemon(true);
        return t;
    });
    private boolean volumeWorkScheduled;
    private boolean hardwareVolumePending;
    private final Map<String, Integer> pendingVolumePercents = new HashMap<>();
    private ScheduledFuture<?> pendingVolumeSave;
    private long volumeSaveSequence;
    private int preMutePercent = DacVolumeStore.DEFAULT_NEW_DAC_PERCENT;

    private static final class HostSessionState {
        boolean active;
        boolean playing;
        long priority;
        AudioAttributes localAttributes;
        VolumeProvider remoteProvider;
    }

    @FunctionalInterface
    interface SessionCall {
        Object proceed() throws Throwable;
    }

    private final Object sessionLock = new Object();
    private final WeakHashMap<MediaSession, HostSessionState> hostSessions = new WeakHashMap<>();
    private long hostSessionPriority;
    private WeakReference<MediaSession> activeMediaSessionRef;
    private VolumeProvider activeVolumeProvider;
    private int activeVolumeProviderControl = -1;
    private final ConcurrentHashMap<String, Boolean> hwVolSupportCache = new ConcurrentHashMap<>();

    private Context appContext;
    private AudioManager audioManager;
    private BroadcastReceiver volumeReceiver;
    private DacVolumeStore volumeStore;
    private volatile Runnable volumeChangeListener;

    private final Object keepAliveLock = new Object();
    private volatile AudioTrack keepAliveTrack = null;
    private PowerManager.WakeLock uacWakeLock = null;
    private volatile boolean keepAlivePlaying = false;
    private boolean keepAliveSpeakerPinned = false;
    private volatile boolean ultrasonicKeepAlive = false;
    private boolean keepAliveTrackIsUltrasonic = false;
    private byte[] keepAliveUltrasonicChunk = null;

    private volatile boolean enabled = false;
    private volatile String preferredBits = "auto";
    private volatile String activePreferredBits = "auto";
    private volatile String volumeMode = ModuleSettings.VOL_MODE_HARDWARE;
    private volatile String activeDacKey = "";
    private volatile int activeVolumePercent = DacVolumeStore.DEFAULT_NEW_DAC_PERCENT;
    private volatile boolean hardwareVolumeActive = false;
    private volatile boolean reconfigureRequested = false;
    private volatile AudioTrack exclusiveTrack = null;
    private volatile boolean bitPerfectActive = false;
    private volatile boolean uacActive = false;
    private volatile long lastFailedOpenNs = 0L;

    private AudioDeviceInfo boundDevice = null;
    private AudioAttributes exclusiveAttrs = null;
    private volatile int activeRate = 0;
    private volatile int activeChannels = 0;
    private volatile int activeEncoding = 0;

    private AudioTrack primaryHostTrack = null;
    private AudioTrack secondaryHostTrack = null;

    // Sample-accurate AutoMix transition alignment state inside Exclusive mixer
    private AudioTrack armedLeadTrack = null;
    private long armedLeadStartFrame = 0L;
    private int armedFollowPrerollFrames = 0;
    private boolean hasArmedTransition = false;
    private boolean followTransitionAligned = false;
    private long secondaryDropFramesRemaining = 0L;
    private long secondaryBaseDroppedFrames = 0L;

    // Primary I/O scratch buffers (guarded by ioLock)
    private float[] primaryDecodeScratch = new float[8192];
    private ByteBuffer encodeScratch = ByteBuffer.allocateDirect(65536).order(ByteOrder.LITTLE_ENDIAN);

    // Secondary lane decode scratch (guarded by secondaryLock)
    private final Object secondaryLock = new Object();
    private float[] secondaryDecodeScratch = new float[8192];

    public TahoeExclusiveOutput(Consumer<String> logger) {
        this.logger = logger != null ? logger : ignored -> {};
        volumeSideEffects.setRemoveOnCancelPolicy(true);
        this.uacOutput = new TahoeUacOutput(this.logger);
    }

    public void attach(Context context) {
        synchronized (stateLock) {
            if (context == null || appContext != null) return;
            this.appContext = context.getApplicationContext();
            this.audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
            java.io.File dir = appContext.getExternalFilesDir(null);
            this.volumeStore = new DacVolumeStore(
                    dir != null ? new java.io.File(dir, DacVolumeStore.FILE_NAME) : null);
        }
        registerVolumeReceiver();
    }

    private volatile Runnable remoteVolumeRouteListener;

    public void setVolumeChangeListener(Runnable listener) {
        this.volumeChangeListener = listener;
    }

    public void setRemoteVolumeRouteListener(Runnable listener) {
        this.remoteVolumeRouteListener = listener;
    }

    public void setPolicy(boolean enabled, String outputBits) {
        setPolicy(enabled, outputBits, this.volumeMode, this.ultrasonicKeepAlive);
    }

    public void setPolicy(boolean enabled, String outputBits, String volMode) {
        setPolicy(enabled, outputBits, volMode, this.ultrasonicKeepAlive);
    }

    public void setPolicy(boolean enabled, String outputBits, String volMode, boolean ultrasonicKeepAlive) {
        boolean effectiveUltrasonic = enabled && ultrasonicKeepAlive;
        boolean prevUltrasonic = this.ultrasonicKeepAlive;
        this.ultrasonicKeepAlive = effectiveUltrasonic;
        if (prevUltrasonic != effectiveUltrasonic) {
            boolean wasKeepAlivePlaying;
            synchronized (keepAliveLock) {
                wasKeepAlivePlaying = keepAlivePlaying;
            }
            releaseKeepAlive();
            if (wasKeepAlivePlaying && enabled && uacOutput.isOpen()) {
                setKeepAlivePlaying(true);
            }
        }
        String nextBits = (outputBits == null || outputBits.isEmpty()) ? "auto" : outputBits;
        String nextVolMode = normalizeVolMode(volMode);
        this.preferredBits = nextBits;
        boolean volModeChanged;
        boolean wasEnabled;
        synchronized (volumeLock) {
            volModeChanged = !nextVolMode.equals(this.volumeMode);
            wasEnabled = this.enabled;
            this.enabled = enabled;
            if (!enabled || !wasEnabled) this.volumeMode = nextVolMode;
            if (!enabled) hardwareVolumeActive = false;
        }
        if (!enabled && wasEnabled) {
            reconfigureRequested = false;
            mixer.wakeSecondaryWriters();
            snapshotAndClearLanesForRelease();
            synchronized (ioLock) {
                releaseExclusiveTrack("switch-off");
            }
            syncRemoteVolumeProvider();
        } else if (enabled && !wasEnabled) {
            lastFailedOpenNs = 0L;
            reconfigureRequested = false;
            resolveActiveDacProfile(true);
            syncRemoteVolumeProvider();
            emit("tahoe-exclusive-armed volMode=" + this.volumeMode
                    + " dacKey=" + activeDacKey
                    + " pct=" + activeVolumePercent + "%"
                    + " gain=" + String.format(java.util.Locale.US, "%.4f", volume.targetGain())
                    + " bits=" + this.preferredBits);
        } else if (enabled && wasEnabled) {
            if (!nextBits.equalsIgnoreCase(this.activePreferredBits)
                    && (uacOutput.isOpen() || exclusiveTrack != null)) {
                reconfigureRequested = true;
                emit("tahoe-exclusive-reconfigure-queued bits=" + nextBits);
            }
            if (volModeChanged) {
                setDacVolumeMode(nextVolMode);
            }
        }
    }

    public String volumeMode() {
        return volumeMode;
    }

    public boolean isUltrasonicKeepAliveActive() {
        return enabled && ultrasonicKeepAlive;
    }

    public boolean isHardwareVolumeActive() {
        return enabled && hardwareVolumeActive;
    }

    public double hardwareVolumeDb() {
        return uacOutput.lastHardwareVolumeDb();
    }

    /** Returns TRUE if current DAC supports UAC hardware Feature Unit volume,
     *  FALSE if confirmed unsupported, or null if unknown (no USB permission yet). */
    public Boolean queryHardwareVolumeSupport() {
        if (uacOutput.isOpen()) {
            boolean sup = uacOutput.isHardwareVolumeSupported();
            String key = uacOutput.activeDeviceKey();
            if (key != null && !key.isEmpty()) hwVolSupportCache.put(key, sup);
            return sup;
        }
        String key = resolveCurrentDacKey();
        if (key == null || key.isEmpty()) return null;
        Boolean cached = hwVolSupportCache.get(key);
        if (cached != null) return cached;
        if (appContext != null) {
            android.hardware.usb.UsbDevice dev = ModuleSettings.findUsbAudioDevice(appContext);
            if (dev != null) {
                Boolean probed = TahoeUacOutput.probeHardwareVolumeSupport(appContext, dev);
                if (probed != null) {
                    hwVolSupportCache.put(key, probed);
                    return probed;
                }
            }
        }
        return null;
    }

    public boolean isHardwareVolumeUnsupported() {
        return Boolean.FALSE.equals(queryHardwareVolumeSupport());
    }

    /** Returns the active DAC's remembered volume mode (hardware/digital/fixed0db),
     *  automatically falling back to digital if hardware volume is confirmed unsupported. */
    public String currentDacVolumeMode() {
        boolean hwAllowed = !isHardwareVolumeUnsupported();
        String key = resolveCurrentDacKey();
        if (key != null && !key.isEmpty() && volumeStore != null) {
            String saved = volumeStore.getSavedMode(key);
            if (saved != null) {
                if (ModuleSettings.VOL_MODE_HARDWARE.equals(saved) && !hwAllowed) {
                    return ModuleSettings.VOL_MODE_DIGITAL;
                }
                return saved;
            }
            return hwAllowed ? ModuleSettings.VOL_MODE_HARDWARE : ModuleSettings.VOL_MODE_DIGITAL;
        }
        if (ModuleSettings.VOL_MODE_HARDWARE.equals(volumeMode) && !hwAllowed) {
            return ModuleSettings.VOL_MODE_DIGITAL;
        }
        return volumeMode;
    }

    /** Persists and applies the chosen volume mode for the currently connected DAC. */
    public String setDacVolumeMode(String mode) {
        String normalized = normalizeVolMode(mode);
        if (ModuleSettings.VOL_MODE_HARDWARE.equals(normalized) && isHardwareVolumeUnsupported()) {
            normalized = ModuleSettings.VOL_MODE_DIGITAL;
        }
        String key = resolveCurrentDacKey();
        if (key != null && !key.isEmpty() && volumeStore != null) {
            normalized = volumeStore.setMode(key, normalized);
        }
        synchronized (volumeLock) {
            this.volumeMode = normalized;
            if (enabled) {
                if (!ModuleSettings.VOL_MODE_HARDWARE.equals(normalized)) hardwareVolumeActive = false;
                publishDigitalGainLocked(false);
                scheduleHardwareVolumeLocked();
            }
        }
        if (enabled) syncRemoteVolumeProvider();
        notifyVolumeChanged();
        return normalized;
    }

    /** Called when a USB DAC is attached so its remembered volume + mode profile
     *  is loaded immediately and the remote volume bar is refreshed. */
    public void onDacConnected() {
        resolveActiveDacProfile(true);
        syncRemoteVolumeProvider();
        Runnable listener = volumeChangeListener;
        if (listener != null) {
            try { listener.run(); } catch (Throwable ignored) {}
        }
    }

    public int currentDacVolumePercent() {
        if (ModuleSettings.VOL_MODE_FIXED_0DB.equals(currentDacVolumeMode())) return 100;
        String key = resolveCurrentDacKey();
        if (key != null && !key.isEmpty() && volumeStore != null && !key.equals(activeDacKey)) {
            int saved = volumeStore.getOrInitPercent(key);
            synchronized (volumeLock) {
                if (!key.equals(activeDacKey)) {
                    activeDacKey = key;
                    activeVolumePercent = pendingVolumePercents.getOrDefault(key, saved);
                }
            }
        }
        return activeVolumePercent;
    }

    /** Applies the settings slider value. Its receiver sends the final status reply. */
    public int setDacVolumePercent(int percent) {
        return setDacVolumePercentInternal(percent, true);
    }

    private int setDacVolumePercentInternal(int percent, boolean mirrorSystem) {
        String key = uacOutput.isOpen() ? uacOutput.activeDeviceKey() : activeDacKey;
        if (key == null || key.isEmpty()) key = resolveCurrentDacKey();
        int clamped = DacVolumeStore.clampPercent(percent);
        synchronized (volumeLock) {
            if (ModuleSettings.VOL_MODE_FIXED_0DB.equals(volumeMode)) return 100;
            activeVolumePercent = clamped;
            if (clamped > 0) preMutePercent = clamped;
            if (enabled && ModuleSettings.VOL_MODE_HARDWARE.equals(volumeMode)) {
                scheduleHardwareVolumeLocked();
            }
            publishDigitalGainLocked(false);
            if (key != null && !key.isEmpty()) {
                activeDacKey = key;
                pendingVolumePercents.put(key, clamped);
            }
            scheduleVolumeSaveLocked(mirrorSystem);
        }
        synchronized (sessionLock) {
            updateProviderVolumeLocked();
        }
        return clamped;
    }

    private void scheduleHardwareVolumeLocked() {
        if (!uacOutput.isHardwareVolumeSupported()) return;
        hardwareVolumePending = true;
        if (volumeWorkScheduled) return;
        volumeWorkScheduled = true;
        volumeWorker.execute(this::drainHardwareVolume);
    }

    private void drainHardwareVolume() {
        while (true) {
            synchronized (volumeLock) {
                if (!hardwareVolumePending) {
                    volumeWorkScheduled = false;
                    return;
                }
                hardwareVolumePending = false;
            }
            try {
                if (enabled) applyVolumeModeLive(false);
            } catch (RuntimeException failure) {
                emit("tahoe-exclusive-hwvol-error reason=" + failure.getClass().getSimpleName());
            }
        }
    }

    private void scheduleVolumeSaveLocked(boolean mirrorSystem) {
        long sequence = ++volumeSaveSequence;
        if (pendingVolumeSave != null) pendingVolumeSave.cancel(false);
        pendingVolumeSave = volumeSideEffects.schedule(
                () -> saveVolume(sequence, mirrorSystem), VOLUME_SAVE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private void saveVolume(long sequence, boolean mirrorSystem) {
        Map<String, Integer> latest;
        int percent;
        synchronized (volumeLock) {
            if (sequence != volumeSaveSequence) return;
            latest = new HashMap<>(pendingVolumePercents);
            percent = activeVolumePercent;
        }
        if (mirrorSystem) mirrorPercentToSystemVolumeBar(percent);
        for (var entry : latest.entrySet()) {
            if (volumeStore != null) volumeStore.setPercent(entry.getKey(), entry.getValue());
            synchronized (volumeLock) {
                pendingVolumePercents.remove(entry.getKey(), entry.getValue());
            }
        }
    }

    private void notifyVolumeChanged() {
        Runnable listener = volumeChangeListener;
        if (listener != null) {
            try { listener.run(); } catch (Throwable ignored) {}
        }
    }

    public boolean isInternalSessionCall() {
        return Boolean.TRUE.equals(INTERNAL_SESSION_CALL.get());
    }

    public boolean shouldUseRemoteVolumeBar() {
        if (!enabled) return false;
        if (uacOutput.isOpen() || exclusiveTrack != null) return true;
        String key = resolveCurrentDacKey();
        return key != null && !key.isEmpty();
    }

    Object onHostMediaSessionActive(MediaSession session, SessionCall call) throws Throwable {
        synchronized (sessionLock) {
            Object result = call.proceed();
            var state = hostSessions.computeIfAbsent(session, ignored -> new HostSessionState());
            boolean active = session.isActive();
            if (active && !state.active) state.priority = ++hostSessionPriority;
            state.active = active;
            syncRemoteVolumeProvider();
            return result;
        }
    }

    Object onHostMediaSessionPlaybackState(MediaSession session, PlaybackState playbackState,
                                           SessionCall call) throws Throwable {
        synchronized (sessionLock) {
            Object result = call.proceed();
            var state = hostSessions.computeIfAbsent(session, ignored -> new HostSessionState());
            boolean playing = playbackState != null && playbackState.getState() == PlaybackState.STATE_PLAYING;
            if (playing && !state.playing) state.priority = ++hostSessionPriority;
            state.playing = playing;
            state.active = session.isActive();
            syncRemoteVolumeProvider();
            return result;
        }
    }

    Object onHostMediaSessionReleased(MediaSession session, SessionCall call) throws Throwable {
        synchronized (sessionLock) {
            Object result = call.proceed();
            hostSessions.remove(session);
            if (activeMediaSessionRef != null && activeMediaSessionRef.get() == session) {
                activeMediaSessionRef = null;
                activeVolumeProvider = null;
            }
            syncRemoteVolumeProvider();
            return result;
        }
    }

    Object onHostSetPlaybackToLocal(MediaSession session, AudioAttributes attrs, SessionCall call) throws Throwable {
        return onHostSetPlaybackRoute(session, attrs, null, call);
    }

    Object onHostSetPlaybackToRemote(MediaSession session, VolumeProvider provider, SessionCall call) throws Throwable {
        return onHostSetPlaybackRoute(session, null, provider, call);
    }

    private Object onHostSetPlaybackRoute(MediaSession session, AudioAttributes attrs, VolumeProvider provider,
                                          SessionCall call) throws Throwable {
        synchronized (sessionLock) {
            boolean owned = activeVolumeProvider != null && activeMediaSessionRef != null
                    && activeMediaSessionRef.get() == session;
            boolean keepRemote = owned && shouldUseRemoteVolumeBar();
            Object result = keepRemote ? null : call.proceed();
            var state = hostSessions.computeIfAbsent(session, ignored -> new HostSessionState());
            state.active = session.isActive();
            if (attrs != null) state.localAttributes = attrs;
            state.remoteProvider = provider;
            if (owned && !keepRemote) activeVolumeProvider = null;
            syncRemoteVolumeProvider();
            return result;
        }
    }

    private void syncRemoteVolumeProvider() {
        boolean routeChanged = false;
        synchronized (sessionLock) {
            boolean wasAttached = activeVolumeProvider != null;
            MediaSession previous = activeMediaSessionRef != null ? activeMediaSessionRef.get() : null;
            MediaSession session = null;
            HostSessionState best = null;
            if (shouldUseRemoteVolumeBar()) {
                for (var entry : hostSessions.entrySet()) {
                    var state = entry.getValue();
                    if (!state.active) continue;
                    if (best == null || (state.playing && !best.playing)
                            || (state.playing == best.playing && state.priority > best.priority)) {
                        session = entry.getKey();
                        best = state;
                    }
                }
            }
            if (previous != session) {
                if (previous != null && activeVolumeProvider != null) {
                    restoreHostPlaybackLocked(previous, hostSessions.get(previous));
                }
                activeMediaSessionRef = session != null ? new WeakReference<>(session) : null;
                activeVolumeProvider = null;
            }
            if (session == null) {
                activeVolumeProvider = null;
                routeChanged = wasAttached;
            } else {
                if (activeVolumeProvider == null && best.localAttributes == null && best.remoteProvider == null) {
                    try {
                        var info = session.getController().getPlaybackInfo();
                        if (info != null) best.localAttributes = info.getAudioAttributes();
                    } catch (RuntimeException ignored) {}
                }
                boolean fixed = ModuleSettings.VOL_MODE_FIXED_0DB.equals(volumeMode);
                int control = fixed ? VolumeProvider.VOLUME_CONTROL_FIXED : VolumeProvider.VOLUME_CONTROL_ABSOLUTE;
                VolumeProvider provider = activeVolumeProvider;
                if (provider == null || activeVolumeProviderControl != control) {
                    provider = createRemoteVolumeProvider(control, fixed);
                }
                if (provider != activeVolumeProvider || !isRemotePlayback(session)) {
                    INTERNAL_SESSION_CALL.set(Boolean.TRUE);
                    try {
                        session.setPlaybackToRemote(provider);
                        activeVolumeProvider = provider;
                        activeVolumeProviderControl = control;
                        emit("tahoe-exclusive-remote-vol attached pct=" + activeVolumePercent);
                    } catch (RuntimeException failure) {
                        emit("tahoe-exclusive-remote-vol-error reason=" + failure.getClass().getSimpleName());
                    } finally {
                        INTERNAL_SESSION_CALL.remove();
                    }
                }
                updateProviderVolumeLocked();
                routeChanged = wasAttached != (activeVolumeProvider != null);
            }
        }
        if (routeChanged) {
            Runnable listener = remoteVolumeRouteListener;
            if (listener != null) {
                try { listener.run(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean isRemotePlayback(MediaSession session) {
        try {
            var info = session.getController().getPlaybackInfo();
            return info != null && info.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE;
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private VolumeProvider createRemoteVolumeProvider(int control, boolean fixed) {
        int initial = fixed ? REMOTE_VOLUME_MAX_STEPS : percentToStep(activeVolumePercent);
        return new VolumeProvider(control, REMOTE_VOLUME_MAX_STEPS, initial) {
            @Override public void onSetVolumeTo(int step) {
                synchronized (sessionLock) {
                    if (this != activeVolumeProvider || fixed) return;
                    setDacVolumePercentInternal(stepToPercent(step), true);
                }
                notifyVolumeChanged();
            }

            @Override public void onAdjustVolume(int direction) {
                synchronized (sessionLock) {
                    if (this != activeVolumeProvider || fixed || direction == AudioManager.ADJUST_SAME) return;
                    int current;
                    int unmuted;
                    synchronized (volumeLock) {
                        current = activeVolumePercent;
                        unmuted = Math.max(10, preMutePercent);
                    }
                    int percent = switch (direction) {
                        case AudioManager.ADJUST_MUTE -> 0;
                        case AudioManager.ADJUST_UNMUTE -> current == 0 ? unmuted : current;
                        case AudioManager.ADJUST_TOGGLE_MUTE -> current == 0 ? unmuted : 0;
                        default -> stepToPercent(percentToStep(current) + Integer.signum(direction));
                    };
                    setDacVolumePercentInternal(percent, true);
                }
                notifyVolumeChanged();
            }
        };
    }

    private static int stepToPercent(int step) {
        return Math.round(Math.max(0, Math.min(step, REMOTE_VOLUME_MAX_STEPS)) * 100f / REMOTE_VOLUME_MAX_STEPS);
    }

    private static int percentToStep(int percent) {
        return Math.round(DacVolumeStore.clampPercent(percent) * REMOTE_VOLUME_MAX_STEPS / 100f);
    }

    private void updateProviderVolumeLocked() {
        if (activeVolumeProvider == null) return;
        int step = activeVolumeProviderControl == VolumeProvider.VOLUME_CONTROL_FIXED
                ? REMOTE_VOLUME_MAX_STEPS : percentToStep(activeVolumePercent);
        if (activeVolumeProvider.getCurrentVolume() != step) {
            try { activeVolumeProvider.setCurrentVolume(step); } catch (RuntimeException ignored) {}
        }
    }

    private void restoreHostPlaybackLocked(MediaSession session, HostSessionState state) {
        INTERNAL_SESSION_CALL.set(Boolean.TRUE);
        try {
            if (state != null && state.remoteProvider != null) {
                session.setPlaybackToRemote(state.remoteProvider);
            } else {
                AudioAttributes attrs = state != null ? state.localAttributes : null;
                if (attrs == null) attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                session.setPlaybackToLocal(attrs);
            }
        } catch (RuntimeException failure) {
            emit("tahoe-exclusive-remote-vol-restore-error reason=" + failure.getClass().getSimpleName());
        } finally {
            INTERNAL_SESSION_CALL.remove();
        }
    }

    /** Keeps Android's STREAM_MUSIC volume bar 1:1 aligned with the DAC's saved
     *  percentage (silent, flags=0) so hardware volume keys in Activities/apps
     *  that route to STREAM_MUSIC never jump and adjust the DAC smoothly. */
    private void mirrorPercentToSystemVolumeBar(int percent) {
        if (audioManager == null || !enabled
                || ModuleSettings.VOL_MODE_FIXED_0DB.equals(volumeMode)) {
            return;
        }
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return;
            int targetIdx = Math.max(0, Math.min(max, Math.round(percent * max / 100.0f)));
            int curIdx = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (curIdx != targetIdx) {
                lastMirroredSystemIndex = targetIdx;
                lastMirroredSystemNs = System.nanoTime();
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0);
            }
        } catch (Throwable ignored) {}
    }

    private static String normalizeVolMode(String mode) {
        if (ModuleSettings.VOL_MODE_DIGITAL.equalsIgnoreCase(mode)) return ModuleSettings.VOL_MODE_DIGITAL;
        if (ModuleSettings.VOL_MODE_FIXED_0DB.equalsIgnoreCase(mode)) return ModuleSettings.VOL_MODE_FIXED_0DB;
        return ModuleSettings.VOL_MODE_HARDWARE;
    }

    private String resolveCurrentDacKey() {
        if (uacOutput.isOpen()) {
            String k = uacOutput.activeDeviceKey();
            if (k != null && !k.isEmpty()) return k;
        }
        if (appContext != null) {
            android.hardware.usb.UsbDevice dev = ModuleSettings.findUsbAudioDevice(appContext);
            if (dev != null) {
                return DacVolumeStore.keyForUsb(dev.getVendorId(), dev.getProductId(), dev.getProductName());
            }
            String dacName = ModuleSettings.detectExternalDac(appContext);
            if (dacName != null && !dacName.isEmpty()) {
                return DacVolumeStore.sanitizeKey(dacName);
            }
        }
        return activeDacKey;
    }

    private void resolveActiveDacProfile(boolean snap) {
        String key = resolveCurrentDacKey();
        if (key != null && !key.isEmpty() && volumeStore != null) {
            int saved = volumeStore.getOrInitPercent(key);
            boolean hwAllowed = !isHardwareVolumeUnsupported();
            String savedMode = volumeStore.getSavedMode(key);
            if (savedMode == null) {
                savedMode = volumeStore.getOrInitMode(key, hwAllowed);
            } else if (ModuleSettings.VOL_MODE_HARDWARE.equals(savedMode) && !hwAllowed) {
                savedMode = volumeStore.setMode(key, ModuleSettings.VOL_MODE_DIGITAL);
            }
            synchronized (volumeLock) {
                if (!key.equals(activeDacKey)) {
                    activeVolumePercent = pendingVolumePercents.getOrDefault(key, saved);
                    activeDacKey = key;
                }
                if (activeVolumePercent > 0) preMutePercent = activeVolumePercent;
                volumeMode = savedMode;
            }
        }
        applyVolumeModeLive(snap);
        synchronized (volumeLock) {
            scheduleVolumeSaveLocked(true);
        }
    }

    private void applyVolumeModeLive(boolean snap) {
        synchronized (uacOutput) {
            String mode;
            int percent;
            synchronized (volumeLock) {
                if (!snap && (!enabled || !activeDacKey.equals(uacOutput.activeDeviceKey()))) return;
                mode = volumeMode;
                percent = activeVolumePercent;
            }
            boolean hardware = false;
            if (uacOutput.isHardwareVolumeSupported()) {
                if (ModuleSettings.VOL_MODE_HARDWARE.equals(mode)) {
                    hardware = uacOutput.setHardwareVolumePercent(percent);
                }
                if (!hardware) uacOutput.setHardwareVolume0dB();
            }
            synchronized (volumeLock) {
                if (!mode.equals(volumeMode)) return;
                boolean nextHardwareActive = enabled && hardware;
                if (snap || hardwareVolumeActive != nextHardwareActive) {
                    hardwareVolumeActive = nextHardwareActive;
                    // A newer slider target may arrive during the Feature Unit transfer.
                    publishDigitalGainLocked(snap);
                }
            }
        }
    }

    private void publishDigitalGainLocked(boolean snap) {
        float ratio = hardwareVolumeActive || ModuleSettings.VOL_MODE_FIXED_0DB.equals(volumeMode)
                ? 1.0f : activeVolumePercent / 100.0f;
        if (snap) volume.snapToRatio(ratio);
        else volume.setRatio(ratio);
        if (uacOutput.isOpen()) uacOutput.setDigitalGain(volume.targetGain(), snap);
    }

    public boolean isInternalHostCall() {
        return Boolean.TRUE.equals(INTERNAL_HOST_CALL.get());
    }

    /** Adjusts a host AudioTrack's real playback head after exclusive mode was
     *  turned off mid-song so ExoPlayer's position tracker stays strictly
     *  monotonic and never sees a 32-bit wraparound jump. */
    public int adjustPostExclusiveHeadPosition(AudioTrack hostTrack, int rawRealHead) {
        if (hostTrack == null) return rawRealHead;
        Long offset;
        synchronized (stateLock) {
            offset = releasedHeadOffsets.get(hostTrack);
        }
        if (offset == null || offset <= 0L) return rawRealHead;
        long adjusted = ((rawRealHead & 0xFFFFFFFFL) + offset) & 0xFFFFFFFFL;
        return (int) adjusted;
    }

    /** Returns true once for a host AudioTrack that was actively playing under
     *  exclusive mode when exclusive was turned off, so the caller can resume
     *  the underlying Android AudioTrack without silence. */
    public boolean consumePendingResume(AudioTrack hostTrack) {
        if (hostTrack == null) return false;
        synchronized (stateLock) {
            return Boolean.TRUE.equals(tracksPendingResume.remove(hostTrack));
        }
    }

    /** Safely resumes a host AudioTrack that was paused/unstarted while
     *  exclusive output owned playback. */
    public void resumeHostTrackIfNeeded(AudioTrack hostTrack) {
        if (hostTrack == null || !consumePendingResume(hostTrack)) return;
        INTERNAL_HOST_CALL.set(Boolean.TRUE);
        try {
            if (hostTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                hostTrack.play();
                emit("tahoe-exclusive-host-resumed track=" + System.identityHashCode(hostTrack));
            }
        } catch (Throwable ignored) {
        } finally {
            INTERNAL_HOST_CALL.set(Boolean.FALSE);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isBitPerfectActive() {
        return enabled && ((uacActive && uacOutput.isOpen()) || (bitPerfectActive && exclusiveTrack != null));
    }

    /** True when Exclusive output is running in a genuine zero-modification
     *  Bit-Perfect path (no HQ resampling, no active crossfade/transition, and
     *  volume is either hardware DAC attenuation, fixed 0 dB, or software 100%). */
    public boolean isTrueBitPerfectDirect(boolean hqResampleActive, boolean transitionActive) {
        if (!isBitPerfectActive() || hqResampleActive || transitionActive) return false;
        return hardwareVolumeActive
                || ModuleSettings.VOL_MODE_FIXED_0DB.equals(volumeMode)
                || volume.isBitPerfectUnity();
    }

    public String activeModeLabel() {
        if (!enabled) return "none";
        if (uacActive && uacOutput.isOpen()) {
            return uacOutput.isUac2() ? "uac2" : "uac1";
        }
        if (bitPerfectActive && exclusiveTrack != null) {
            return "bit-perfect";
        }
        return "none";
    }

    /** Records the outgoing track's transition t=0 offset relative to its current
     *  exclusive write cursor (plus incoming preroll frames) so the secondary
     *  AutoMix lane aligns to the exact sample in {@link TahoeExclusiveMixer},
     *  even if Exclusive mode was toggled ON mid-song. */
    public void onTransitionArmed(AudioTrack leadTrack, long leadOffsetFromNowFrames, int followPrerollFrames) {
        synchronized (stateLock) {
            HostLaneState primLane = leadTrack != null ? hostLanes.get(leadTrack)
                    : (primaryHostTrack != null ? hostLanes.get(primaryHostTrack) : null);
            // leadOffsetFromNowFrames is relative to playback head (anchor = baseHeadOffset + headFrames),
            // NOT writtenFrames (which is ~500 ms ahead in the UAC ring buffer).
            long baseHead = primLane != null ? primLane.headFrames : 0L;
            this.armedLeadTrack = leadTrack;
            this.armedLeadStartFrame = Math.max(0L, baseHead + leadOffsetFromNowFrames);
            this.armedFollowPrerollFrames = followPrerollFrames;
            this.hasArmedTransition = (leadTrack != null);
            this.followTransitionAligned = false;
            this.secondaryDropFramesRemaining = 0L;
            this.secondaryBaseDroppedFrames = 0L;
        }
        mixer.resetSecondarySession();
    }

    public void clearArmedTransition() {
        synchronized (stateLock) {
            this.armedLeadTrack = null;
            this.hasArmedTransition = false;
            this.followTransitionAligned = false;
            this.secondaryDropFramesRemaining = 0L;
            this.secondaryBaseDroppedFrames = 0L;
        }
    }

    /** Updates the incoming lane's measured preroll frame offset once block 1
     *  of the incoming stream is decoded (before it reaches handleSecondaryWrite). */
    public void updateArmedFollowPrerollFrames(int followPrerollFrames) {
        synchronized (stateLock) {
            if (!hasArmedTransition || followTransitionAligned) return;
            this.armedFollowPrerollFrames = followPrerollFrames;
        }
    }

    /** True if {@code track} is owned by the exclusive module (either the
     *  BIT_PERFECT track or the silent static keep-alive track; must never be
     *  intercepted recursively by AudioTrack hooks). */
    public boolean isOwnedExclusiveTrack(AudioTrack track) {
        return track != null && (track == exclusiveTrack || track == keepAliveTrack);
    }

    /** True if {@code hostTrack} is currently intercepted by exclusive output. */
    public boolean isIntercepting(AudioTrack hostTrack) {
        if (!enabled || hostTrack == null || isOwnedExclusiveTrack(hostTrack)) return false;
        if (!uacOutput.isOpen() && exclusiveTrack == null) return false;
        synchronized (stateLock) {
            return hostLanes.containsKey(hostTrack);
        }
    }

    public void onHostVolume(AudioTrack hostTrack, float gain) {
        if (hostTrack == null || isOwnedExclusiveTrack(hostTrack)) return;
        float clamped = Math.max(0.0f, Math.min(1.0f, gain));
        boolean duckIgnored = false;
        synchronized (stateLock) {
            // In Exclusive mode during normal single-track playback (no transition in progress),
            // Android AudioFocus transient ducking from other apps (e.g., Bilibili / notifications)
            // lowers AudioTrack.setVolume() to ~0.2f. Keep exclusive lane at unity 1.0f so
            // external apps cannot attenuate Exclusive DAC output.
            boolean crossfadeActive = secondaryHostTrack != null || hasArmedTransition
                    || mixer.secondaryBufferedSamples() > 0;
            if (enabled && !crossfadeActive && clamped > 0.0f && clamped < 0.999f) {
                clamped = 1.0f;
                duckIgnored = true;
            }
            lastKnownTrackGains.put(hostTrack, clamped);
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane != null) {
                lane.gain = clamped;
            }
        }
        if (duckIgnored) {
            emit("tahoe-exclusive-duck-ignored requestedGain=" + gain);
        }
    }

    public void onHostPlay(AudioTrack hostTrack) {
        if (hostTrack == null || isOwnedExclusiveTrack(hostTrack)) return;
        synchronized (stateLock) {
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane == null) {
                lane = new HostLaneState();
                Float savedGain = lastKnownTrackGains.get(hostTrack);
                if (savedGain != null) lane.gain = savedGain;
                hostLanes.put(hostTrack, lane);
            }
            lane.playing = true;
            lane.paused = false;
        }
        if (enabled && uacOutput.isOpen()) {
            setKeepAlivePlaying(true);
        }
        AudioTrack track = exclusiveTrack;
        if (track != null) {
            try {
                if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play();
                }
            } catch (RuntimeException ignored) {}
        }
    }

    public void onHostPause(AudioTrack hostTrack) {
        if (hostTrack == null || isOwnedExclusiveTrack(hostTrack)) return;
        boolean anyPlaying;
        synchronized (stateLock) {
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane != null) {
                lane.playing = false;
                lane.paused = true;
                lane.uacBaseValid = false;
            }
            anyPlaying = anyHostLanePlayingLocked();
        }
        AudioTrack track = exclusiveTrack;
        if (!anyPlaying) {
            setKeepAlivePlaying(false);
            synchronized (ioLock) {
                if (uacOutput.isOpen()) {
                    uacOutput.flush();
                }
                if (track != null) {
                    try {
                        track.pause();
                    } catch (RuntimeException ignored) {}
                }
            }
        }
    }

    public void onHostFlushOrStop(AudioTrack hostTrack) {
        if (hostTrack == null || isOwnedExclusiveTrack(hostTrack)) return;
        boolean flushHardware = false;
        synchronized (stateLock) {
            releasedHeadOffsets.remove(hostTrack);
            tracksPendingResume.remove(hostTrack);
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane != null) {
                lane.playing = false;
                lane.paused = false;
                lane.baseHeadOffset = 0L;
                lane.writtenFrames = 0L;
                lane.headFrames = 0L;
                lane.uacBasePlayed = 0L;
                lane.uacBaseValid = false;
            }
            if (hostTrack == primaryHostTrack) {
                // If secondary lane is active (AutoMix transition exit), promote it
                // seamlessly WITHOUT clearing buffered secondary samples!
                if (secondaryHostTrack != null && hostLanes.containsKey(secondaryHostTrack)) {
                    promoteSecondaryToPrimaryLocked();
                } else if (!anyHostLanePlayingLocked()) {
                    flushHardware = true;
                }
            } else if (hostTrack == secondaryHostTrack) {
                secondaryHostTrack = null;
                mixer.clearSecondary();
            }
        }
        if (flushHardware) {
            setKeepAlivePlaying(false);
            synchronized (ioLock) {
                if (uacOutput.isOpen()) {
                    uacOutput.flush();
                } else if (exclusiveTrack != null) {
                    try {
                        exclusiveTrack.pause();
                        exclusiveTrack.flush();
                    } catch (RuntimeException ignored) {}
                }
            }
        }
    }

    public void onHostRelease(AudioTrack hostTrack) {
        if (hostTrack == null || isOwnedExclusiveTrack(hostTrack)) return;
        boolean releaseAll = false;
        synchronized (stateLock) {
            hostLanes.remove(hostTrack);
            lastKnownTrackGains.remove(hostTrack);
            releasedHeadOffsets.remove(hostTrack);
            tracksPendingResume.remove(hostTrack);
            if (hostTrack == primaryHostTrack) {
                if (secondaryHostTrack != null && hostLanes.containsKey(secondaryHostTrack)) {
                    promoteSecondaryToPrimaryLocked();
                } else {
                    primaryHostTrack = pickAnotherPlayingHostLocked();
                    mixer.clearSecondary();
                }
            } else if (hostTrack == secondaryHostTrack) {
                secondaryHostTrack = null;
                mixer.clearSecondary();
            }
            if (hostLanes.isEmpty()) {
                releaseAll = true;
            }
        }
        // Keep the UAC/BIT_PERFECT hardware stream open across normal track changes
        // and seeks while Exclusive remains enabled; just flush any stale buffer so
        // Android never tears down snd-usb-audio or switches STREAM_MUSIC to Speaker.
        if (releaseAll && (uacOutput.isOpen() || exclusiveTrack != null)) {
            setKeepAlivePlaying(false);
            mixer.wakeSecondaryWriters();
            mixer.clearSecondary();
            synchronized (ioLock) {
                if (!enabled) {
                    releaseExclusiveTrack("all-host-tracks-released");
                } else if (uacOutput.isOpen()) {
                    uacOutput.flush();
                } else if (exclusiveTrack != null) {
                    try {
                        exclusiveTrack.pause();
                        exclusiveTrack.flush();
                    } catch (RuntimeException ignored) {}
                }
            }
        }
    }

    public void onDacDisconnected() {
        reconfigureRequested = false;
        mixer.wakeSecondaryWriters();
        snapshotAndClearLanesForRelease();
        synchronized (ioLock) {
            if (uacOutput.isOpen() || exclusiveTrack != null || boundDevice != null) {
                releaseExclusiveTrack("dac-disconnected");
            }
        }
        synchronized (volumeLock) {
            hardwareVolumeActive = false;
            activeDacKey = "";
        }
        syncRemoteVolumeProvider();
    }

    /** Returns the virtual play state for an intercepted host AudioTrack so
     *  ExoPlayer's {@code AudioTrackPositionTracker} knows the track is playing. */
    public int virtualPlayState(AudioTrack hostTrack) {
        synchronized (stateLock) {
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane == null) return AudioTrack.PLAYSTATE_STOPPED;
            if (lane.playing) return AudioTrack.PLAYSTATE_PLAYING;
            if (lane.paused) return AudioTrack.PLAYSTATE_PAUSED;
            return AudioTrack.PLAYSTATE_STOPPED;
        }
    }

    /** Returns the virtual playback head position (in frames) for an intercepted
     *  host AudioTrack so ExoPlayer's position tracker advances smoothly without
     *  ever blocking on USB/AudioTrack writes. */
    public int virtualPlaybackHeadPosition(AudioTrack hostTrack) {
        int ch = Math.max(1, activeChannels);
        int rate = activeRate;
        long uacPlayed = uacOutput.isOpen() ? uacOutput.playedFrames() : -1L;
        long secMixed = mixer.secondaryMixedFrames(ch);
        synchronized (stateLock) {
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane == null) return 0;
            if (hostTrack == secondaryHostTrack) {
                long cap = secondaryDropFramesRemaining > 0L
                        ? Math.max(0L, lane.writtenFrames - 1L)
                        : lane.writtenFrames;
                long head = Math.min(cap, secondaryBaseDroppedFrames + secMixed);
                lane.headFrames = Math.max(lane.headFrames, head);
            } else if (hostTrack == primaryHostTrack && uacPlayed >= 0L && lane.uacBaseValid && rate > 0) {
                long hwDelta = Math.max(0L, uacPlayed - lane.uacBasePlayed);
                long minFloor = Math.max(0L, lane.writtenFrames - Math.min(lane.writtenFrames, rate / 20L));
                long cap = isLaneRecentlyActiveLocked(hostTrack)
                        ? Math.max(lane.headFrames, Math.max(0L, lane.writtenFrames - Math.min(lane.writtenFrames, rate / 100L)))
                        : lane.writtenFrames;
                lane.headFrames = Math.min(cap, Math.max(lane.headFrames, Math.max(hwDelta, minFloor)));
            } else if (lane.playing && lane.headFrames < lane.writtenFrames && rate > 0) {
                // Retired/demoted outgoing lane that stopped writing at EOF after the incoming
                // lane promoted to primary: continue draining its virtual head to writtenFrames
                // so ExoPlayer DefaultAudioSink.isEnded() becomes true and PlayerAudioFadeControl
                // completes fadePhase instead of deadlocking in CROSSFADING.
                long advanced = lane.headFrames;
                if (uacPlayed >= 0L && lane.uacBaseValid) {
                    advanced = Math.max(advanced, Math.max(0L, uacPlayed - lane.uacBasePlayed));
                }
                if (lane.lastWriteNs > 0L) {
                    long elapsedNs = Math.max(0L, System.nanoTime() - lane.lastWriteNs);
                    long elapsedFrames = (elapsedNs * rate) / 1_000_000_000L;
                    if (elapsedFrames > 0L) {
                        advanced = Math.max(advanced, lane.headFrames + elapsedFrames);
                    }
                }
                lane.headFrames = Math.min(lane.writtenFrames, advanced);
            }
            return (int) ((lane.baseHeadOffset + lane.headFrames) & 0xFFFFFFFFL);
        }
    }

    /** Routes a host AudioTrack ByteBuffer write through the exclusive output.
     *  Returns >= 0 (bytes consumed) if handled exclusively, or -1 to fall back. */
    public int interceptWriteByteBuffer(AudioTrack hostTrack, ByteBuffer buf,
                                        int sizeInBytes, int writeMode) {
        if (!enabled || hostTrack == null || isOwnedExclusiveTrack(hostTrack) || buf == null || sizeInBytes <= 0) {
            return -1;
        }
        AudioFormat hostFmt = hostTrack.getFormat();
        if (hostFmt == null) return -1;
        int rate = hostFmt.getSampleRate();
        int channels = hostFmt.getChannelCount();
        int inEnc = hostFmt.getEncoding();
        int inBps = TahoeExclusiveMixer.bytesPerSample(inEnc);
        if (rate <= 0 || channels < 1 || channels > 2 || inBps <= 0) return -1;

        int bytes = Math.min(sizeInBytes, buf.remaining());
        int frameBytes = channels * inBps;
        int frames = bytes / frameBytes;
        if (frames <= 0) return 0;
        int consumedBytes = frames * frameBytes;
        int startPos = buf.position();

        int hostPlayState = AudioTrack.PLAYSTATE_PLAYING;
        try {
            hostPlayState = hostTrack.getPlayState();
        } catch (Throwable ignored) {}

        // Fast-path role check under stateLock (no blocking!).
        boolean isPrimary;
        float laneGain;
        boolean needSeedHead;
        synchronized (stateLock) {
            HostLaneState existing = hostLanes.get(hostTrack);
            // If this track was explicitly paused via onHostPause(), or was already
            // paused BEFORE Exclusive mode was enabled (existing == null or not
            // paused by Exclusive itself), refuse to open UAC / play paused pre-fill
            // writes as stuttering audio bursts.
            if ((existing != null && existing.paused)
                    || (hostPlayState == AudioTrack.PLAYSTATE_PAUSED
                        && (existing == null || !existing.hostPausedByExclusive))) {
                return 0;
            }
            needSeedHead = (existing == null || !existing.headSeeded);
        }
        long seededRealHead = needSeedHead ? safeRealHeadPosition(hostTrack) : 0L;
        synchronized (stateLock) {
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane == null) {
                lane = new HostLaneState();
                Float savedGain = lastKnownTrackGains.get(hostTrack);
                if (savedGain != null) lane.gain = savedGain;
                hostLanes.put(hostTrack, lane);
            }
            if (lane.paused) {
                return 0;
            }
            if (!lane.headSeeded) {
                Long priorOffset = releasedHeadOffsets.remove(hostTrack);
                lane.baseHeadOffset = seededRealHead + (priorOffset != null ? Math.max(0L, priorOffset) : 0L);
                lane.headSeeded = true;
            }
            tracksPendingResume.remove(hostTrack);
            lane.playing = true;
            lane.paused = false;
            lane.lastWriteNs = System.nanoTime();
            laneGain = lane.gain;

            if (primaryHostTrack == null || !hostLanes.containsKey(primaryHostTrack)
                    || (primaryHostTrack != hostTrack && !isLaneRecentlyActiveLocked(primaryHostTrack))) {
                if (secondaryHostTrack == hostTrack) {
                    promoteSecondaryToPrimaryLocked();
                } else {
                    primaryHostTrack = hostTrack;
                }
            }
            isPrimary = (hostTrack == primaryHostTrack);
            if (!isPrimary) {
                secondaryHostTrack = hostTrack;
            }
        }

        if (!isPrimary) {
            // Secondary (incoming) AutoMix lane: align & push paced to mixer without holding ioLock!
            if (!uacOutput.isOpen() && exclusiveTrack == null) {
                return -1;
            }
            return handleSecondaryWrite(hostTrack, buf, startPos, consumedBytes, frames, channels, rate, inEnc);
        }

        // Primary lane: serialize hardware open + mix + DAC write under ioLock.
        boolean blocking = (writeMode == AudioTrack.WRITE_BLOCKING);
        synchronized (ioLock) {
            if (!enabled) return -1;
            if (!ensureExclusiveTrackLocked(rate, channels, inEnc)) {
                return -1;
            }
            pauseHostTrackIfRunning(hostTrack);

            // If this lane was just promoted from secondary, drain any buffered
            // secondary samples to the DAC first as space permits!
            if (secondaryHostTrack == null && mixer.secondaryBufferedSamples() > 0) {
                drainRemainingSecondaryLocked(channels, rate, laneGain);
                if (mixer.secondaryBufferedSamples() > 0 && !blocking) {
                    // Wait for next non-blocking tick once UAC ring drains space.
                    return 0;
                }
            }

            int acceptFrames = frames;
            if (!blocking && uacOutput.isOpen()) {
                int freeBytes = uacOutput.freeBytes();
                if (freeBytes < 0) {
                    lastFailedOpenNs = System.nanoTime();
                    releaseExclusiveTrack("write-error");
                    return -1;
                }
                int outFrameBytes = channels * TahoeExclusiveMixer.bytesPerSample(activeEncoding);
                int maxFrames = outFrameBytes > 0 ? (freeBytes / outFrameBytes) : 0;
                if (maxFrames <= 0) {
                    return 0; // Ring full: return 0 immediately (WRITE_NON_BLOCKING)!
                }
                acceptFrames = Math.min(frames, maxFrames);
            }

            int acceptInputBytes = acceptFrames * frameBytes;
            float secGain = currentSecondaryGain();
            boolean hasSecondary = mixer.secondaryBufferedSamples() > 0;
            int writtenOutBytes;

            TahoeExclusiveVolume mixVol = uacOutput.isOpen() ? UNITY_VOLUME : volume;
            if (TahoeExclusiveMixer.canBypassBitPerfect(inEnc, activeEncoding, laneGain, hasSecondary, mixVol)) {
                ByteBuffer slice = buf.duplicate();
                slice.limit(startPos + acceptInputBytes);
                writtenOutBytes = writeToExclusiveTrackLocked(slice, acceptInputBytes, blocking);
                if (writtenOutBytes < 0) {
                    lastFailedOpenNs = System.nanoTime();
                    releaseExclusiveTrack("write-error");
                    return -1;
                }
                int writtenFrames = writtenOutBytes / frameBytes;
                int actualInBytes = writtenFrames * frameBytes;
                buf.position(startPos + actualInBytes);
                if (writtenFrames > 0) {
                    recordPrimaryFramesWritten(hostTrack, writtenFrames, rate);
                    feedUltrasonicKeepAliveIfNeeded();
                }
                return actualInBytes;
            }

            int sampleCount = acceptFrames * channels;
            ensurePrimaryDecodeScratch(sampleCount);
            TahoeExclusiveMixer.decodeBytesToFloat(buf, startPos, acceptInputBytes, inEnc, primaryDecodeScratch);
            mixer.mixPrimaryInPlace(primaryDecodeScratch, acceptFrames, channels, rate, laneGain, secGain, mixVol);

            int outBps = TahoeExclusiveMixer.bytesPerSample(activeEncoding);
            int outNeedBytes = sampleCount * outBps;
            ensureEncodeScratch(outNeedBytes);
            boolean dither = (activeEncoding == TahoeExclusiveMixer.ENC_PCM_16BIT
                    || activeEncoding == TahoeExclusiveMixer.ENC_PCM_24BIT_PACKED);
            int encodedBytes = mixer.encodeFloatToBytes(primaryDecodeScratch, sampleCount, activeEncoding,
                    encodeScratch, dither);
            writtenOutBytes = writeToExclusiveTrackLocked(encodeScratch, encodedBytes, blocking);
            if (writtenOutBytes < 0) {
                lastFailedOpenNs = System.nanoTime();
                releaseExclusiveTrack("write-error");
                return -1;
            }

            int outFrameBytes = channels * outBps;
            int writtenFrames = outFrameBytes > 0 ? (writtenOutBytes / outFrameBytes) : acceptFrames;
            int actualInBytes = writtenFrames * frameBytes;
            buf.position(startPos + actualInBytes);
            if (writtenFrames > 0) {
                recordPrimaryFramesWritten(hostTrack, writtenFrames, rate);
                feedUltrasonicKeepAliveIfNeeded();
            }
            return actualInBytes;
        }
    }

    private int handleSecondaryWrite(AudioTrack hostTrack, ByteBuffer buf, int startPos,
                                     int consumedBytes, int frames, int channels, int rate, int inEnc) {
        synchronized (secondaryLock) {
            int dropFrames = 0;
            int silencePadFrames = 0;
            synchronized (stateLock) {
                if (hasArmedTransition && !followTransitionAligned) {
                    HostLaneState primLane = primaryHostTrack != null ? hostLanes.get(primaryHostTrack) : null;
                    if (primLane != null && (armedLeadTrack == null || armedLeadTrack == primaryHostTrack)) {
                        long primaryWritten = primLane.writtenFrames;
                        long remainingDelta = TahoeExclusiveMixer.computeSecondaryAlignDelta(
                                primaryWritten,
                                armedLeadStartFrame,
                                armedFollowPrerollFrames,
                                secondaryBaseDroppedFrames,
                                rate);
                        if (remainingDelta >= frames) {
                            // Drop this entire block and keep tracking live primaryWritten
                            // so primary advancement during multi-block drops cannot shift
                            // the incoming track late.
                            dropFrames = frames;
                            secondaryBaseDroppedFrames += dropFrames;
                            secondaryDropFramesRemaining = remainingDelta - dropFrames;
                        } else {
                            if (remainingDelta > 0L) {
                                dropFrames = (int) remainingDelta;
                                secondaryBaseDroppedFrames += dropFrames;
                            } else if (remainingDelta < 0L) {
                                silencePadFrames = (int) (-remainingDelta);
                            }
                            secondaryDropFramesRemaining = 0L;
                            followTransitionAligned = true;
                            long lockedDelta = secondaryBaseDroppedFrames - silencePadFrames;
                            emit("tahoe-exclusive-mix-align primaryWritten=" + primaryWritten
                                    + " leadStart=" + armedLeadStartFrame
                                    + " preroll=" + armedFollowPrerollFrames
                                    + " deltaFrames=" + lockedDelta
                                    + " deltaMs=" + (lockedDelta * 1000L / Math.max(1, rate)));
                        }
                    } else {
                        followTransitionAligned = true;
                        secondaryDropFramesRemaining = 0L;
                    }
                } else if (secondaryDropFramesRemaining > 0L) {
                    dropFrames = (int) Math.min(frames, secondaryDropFramesRemaining);
                    secondaryDropFramesRemaining -= dropFrames;
                    secondaryBaseDroppedFrames += dropFrames;
                }
            }

            if (silencePadFrames > 0) {
                mixer.pushSecondarySilence(silencePadFrames * channels);
            }

            int inBps = TahoeExclusiveMixer.bytesPerSample(inEnc);
            int frameBytes = channels * inBps;
            int keepFrames = frames - dropFrames;
            int takeFrames = 0;
            if (keepFrames > 0) {
                // Cap secondary buffer to ~450 ms (matching 500 ms UAC ring) WITHOUT blocking!
                // Returning 0 when full lets ExoPlayer's single playback thread run
                // renderer[0] (primary) immediately on the next line of doSomeWork()!
                int maxBufferedFrames = Math.max(8192, (rate * 450) / 1000);
                int freeFrames = mixer.secondaryFreeFrames(channels, maxBufferedFrames);
                takeFrames = Math.min(keepFrames, freeFrames);
                if (takeFrames > 0) {
                    int byteOffset = startPos + dropFrames * frameBytes;
                    int takeBytes = takeFrames * frameBytes;
                    int takeSamples = takeFrames * channels;
                    if (secondaryDecodeScratch.length < takeSamples) {
                        secondaryDecodeScratch = new float[Math.max(takeSamples, secondaryDecodeScratch.length * 2)];
                    }
                    TahoeExclusiveMixer.decodeBytesToFloat(buf, byteOffset, takeBytes, inEnc, secondaryDecodeScratch);
                    mixer.pushSecondaryNonBlocking(secondaryDecodeScratch, 0, takeSamples);
                }
            }

            int totalAcceptedFrames = dropFrames + takeFrames;
            if (totalAcceptedFrames <= 0) {
                return 0;
            }
            int acceptedBytes = totalAcceptedFrames * frameBytes;
            buf.position(startPos + acceptedBytes);
            long secMixed = mixer.secondaryMixedFrames(channels);
            synchronized (stateLock) {
                HostLaneState lane = hostLanes.get(hostTrack);
                if (lane != null) {
                    lane.writtenFrames += totalAcceptedFrames;
                    long cap = secondaryDropFramesRemaining > 0L
                            ? Math.max(0L, lane.writtenFrames - 1L)
                            : lane.writtenFrames;
                    lane.headFrames = Math.min(cap, secondaryBaseDroppedFrames + secMixed);
                }
            }
            return acceptedBytes;
        }
    }

    private void drainRemainingSecondaryLocked(int channels, int rate, float gain) {
        int outBps = TahoeExclusiveMixer.bytesPerSample(activeEncoding);
        if (outBps <= 0) {
            mixer.clearSecondary();
            return;
        }
        int outFrameBytes = channels * outBps;
        while (mixer.secondaryBufferedSamples() > 0 && enabled) {
            int maxFrames = 2048;
            if (uacOutput.isOpen()) {
                int freeBytes = uacOutput.freeBytes();
                if (freeBytes < 0) {
                    mixer.clearSecondary();
                    return;
                }
                maxFrames = Math.min(maxFrames, freeBytes / outFrameBytes);
                if (maxFrames <= 0) {
                    return; // Leave remaining samples in secondaryRing for next non-blocking tick!
                }
            }
            int wantSamples = maxFrames * channels;
            ensurePrimaryDecodeScratch(wantSamples);
            int drainedSamples = mixer.drainSecondaryToPrimary(primaryDecodeScratch, wantSamples,
                    channels, rate, gain, uacOutput.isOpen() ? UNITY_VOLUME : volume);
            if (drainedSamples <= 0) break;
            ensureEncodeScratch(drainedSamples * outBps);
            boolean dither = (activeEncoding == TahoeExclusiveMixer.ENC_PCM_16BIT
                    || activeEncoding == TahoeExclusiveMixer.ENC_PCM_24BIT_PACKED);
            int encoded = mixer.encodeFloatToBytes(primaryDecodeScratch, drainedSamples, activeEncoding,
                    encodeScratch, dither);
            if (writeToExclusiveTrackLocked(encodeScratch, encoded, false) < 0) {
                mixer.clearSecondary();
                break;
            }
            int drainedFrames = drainedSamples / Math.max(1, channels);
            synchronized (stateLock) {
                HostLaneState prim = primaryHostTrack != null ? hostLanes.get(primaryHostTrack) : null;
                if (prim != null) {
                    prim.headFrames = Math.min(prim.writtenFrames, prim.headFrames + drainedFrames);
                }
            }
        }
    }

    private void promoteSecondaryToPrimaryLocked() {
        AudioTrack promoted = secondaryHostTrack;
        secondaryHostTrack = null;
        primaryHostTrack = promoted;
        hasArmedTransition = false;
        HostLaneState lane = hostLanes.get(promoted);
        float prevGain = 1.0f;
        if (lane != null) {
            prevGain = lane.gain;
            // Once promoted to sole primary track after outgoing stop/release,
            // unconditionally restore unity gain so a missed/early fade-in cannot
            // leave the entire song muted.
            lane.gain = 1.0f;
            if (promoted != null) {
                lastKnownTrackGains.put(promoted, 1.0f);
            }
            if (uacOutput.isOpen()) {
                long uacPlayed = uacOutput.playedFrames();
                int promoteRate = activeRate > 0 ? activeRate : 48_000;
                // Offset by ~50 ms of ring buffering so hwDelta trails writtenFrames
                // smoothly after promotion instead of pinning headFrames == writtenFrames
                // and triggering 33 Hz AudioTrackPositionTracker underrun storms.
                lane.uacBasePlayed = uacPlayed - lane.headFrames + (promoteRate / 20L);
                lane.uacBaseValid = true;
            } else {
                lane.uacBaseValid = false;
            }
        }
        if (prevGain < 0.999f) {
            emit("tahoe-exclusive-promote restoredGain=1.0 prevGain=" + prevGain);
        }
        emit("tahoe-exclusive-health event=promote uacOpen=" + uacOutput.isOpen()
                + " uacPlayed=" + (uacOutput.isOpen() ? uacOutput.playedFrames() : -1L)
                + " laneGain=" + (lane != null ? lane.gain : -1f)
                + " swGain=" + String.format(java.util.Locale.US, "%.4f", volume.targetGain())
                + " hwActive=" + hardwareVolumeActive);
        mixer.wakeSecondaryWriters();
    }

    private float currentSecondaryGain() {
        synchronized (stateLock) {
            if (secondaryHostTrack == null) return 1.0f;
            HostLaneState sec = hostLanes.get(secondaryHostTrack);
            return sec != null ? sec.gain : 1.0f;
        }
    }

    private void recordPrimaryFramesWritten(AudioTrack hostTrack, int writtenFrames, int rate) {
        long uacPlayed = uacOutput.isOpen() ? uacOutput.playedFrames() : -1L;
        synchronized (stateLock) {
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane == null) return;
            if (uacPlayed >= 0L && !lane.uacBaseValid) {
                lane.uacBasePlayed = uacPlayed - lane.headFrames;
                lane.uacBaseValid = true;
            }
            lane.writtenFrames += writtenFrames;
            if (uacPlayed >= 0L && lane.uacBaseValid) {
                long hwDelta = Math.max(0L, uacPlayed - lane.uacBasePlayed);
                long minFloor = Math.max(0L, lane.writtenFrames - Math.min(lane.writtenFrames, rate / 20L));
                long activeCap = Math.max(lane.headFrames, Math.max(0L, lane.writtenFrames - Math.min(lane.writtenFrames, rate / 100L)));
                lane.headFrames = Math.min(activeCap, Math.max(lane.headFrames, Math.max(hwDelta, minFloor)));
            } else {
                lane.headFrames = Math.max(lane.headFrames,
                        Math.max(0L, lane.writtenFrames - Math.min(lane.writtenFrames, rate / 25L)));
            }
        }
    }

    private int writeToExclusiveTrackLocked(ByteBuffer data, int byteCount, boolean blocking) {
        if (uacOutput.isOpen()) {
            if (data.isDirect()) {
                return uacOutput.writeDirect(data, data.position(), byteCount, blocking);
            }
            ensureEncodeScratch(byteCount);
            encodeScratch.clear();
            ByteBuffer dup = data.duplicate();
            dup.limit(dup.position() + byteCount);
            encodeScratch.put(dup);
            encodeScratch.flip();
            return uacOutput.writeDirect(encodeScratch, 0, byteCount, blocking);
        }
        AudioTrack track = exclusiveTrack;
        if (track == null) return -1;
        try {
            if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                track.play();
            }
            return track.write(data, byteCount,
                    blocking ? AudioTrack.WRITE_BLOCKING : AudioTrack.WRITE_NON_BLOCKING);
        } catch (RuntimeException failure) {
            emit("tahoe-exclusive-write-error reason=" + failure.getClass().getSimpleName());
            return -1;
        }
    }

    private boolean ensureExclusiveTrackLocked(int rate, int channels, int inputEncoding) {
        if (!reconfigureRequested) {
            if (uacOutput.isOpen() && activeRate == rate && activeChannels == channels) {
                return true;
            }
            if (exclusiveTrack != null && activeRate == rate && activeChannels == channels) {
                return true;
            }
        } else {
            reconfigureRequested = false;
        }

        // Throttle retry attempts after a failed open or write-error (3s backoff).
        long nowNs = System.nanoTime();
        if (lastFailedOpenNs != 0L && (nowNs - lastFailedOpenNs) < 3_000_000_000L) {
            return false;
        }

        // Primary Mode (Phase 3): User-space UAC2/UAC1 usbdevfs direct driver.
        if (appContext != null && TahoeResampler.isNativeLoaded()) {
            if (exclusiveTrack != null) releaseExclusiveTrack("upgrade-to-uac");
            if (uacOutput.open(appContext, rate, channels, inputEncoding, preferredBits)) {
                this.activeRate = rate;
                this.activeChannels = channels;
                this.activeEncoding = uacOutput.activeEncoding();
                this.activePreferredBits = preferredBits;
                this.uacActive = true;
                this.bitPerfectActive = true;
                this.lastFailedOpenNs = 0L;
                String openedKey = uacOutput.activeDeviceKey();
                if (openedKey != null && !openedKey.isEmpty()) {
                    hwVolSupportCache.put(openedKey, uacOutput.isHardwareVolumeSupported());
                }
                resolveActiveDacProfile(true);
                syncRemoteVolumeProvider();
                setKeepAlivePlaying(true);
                Runnable listener = volumeChangeListener;
                if (listener != null) {
                    try { listener.run(); } catch (Throwable ignored) {}
                }
                emit("tahoe-exclusive-vol-applied mode=" + volumeMode
                        + " hwActive=" + hardwareVolumeActive
                        + " dacKey=" + activeDacKey
                        + " pct=" + activeVolumePercent + "%"
                        + (hardwareVolumeActive
                        ? (" hwDb=" + String.format(java.util.Locale.US, "%.1f", uacOutput.lastHardwareVolumeDb()))
                        : (" swGain=" + String.format(java.util.Locale.US, "%.4f", volume.targetGain()))));
                synchronized (stateLock) {
                    for (HostLaneState lane : hostLanes.values()) {
                        if (lane != null) {
                            lane.uacBasePlayed = 0L;
                            lane.uacBaseValid = false;
                        }
                    }
                }
                return true;
            }
        }

        // Fallback Mode (Phase 2): Android 14+ BIT_PERFECT AudioMixerAttributes.
        if (Build.VERSION.SDK_INT < 34 || audioManager == null) {
            lastFailedOpenNs = nowNs;
            return false;
        }
        AudioDeviceInfo dac = findUsbDacDevice();
        if (dac == null) {
            if (exclusiveTrack != null || uacOutput.isOpen()) releaseExclusiveTrack("no-dac");
            lastFailedOpenNs = nowNs;
            return false;
        }

        AudioMixerAttributes chosen = selectBitPerfectAttributes(dac, rate, channels, inputEncoding, preferredBits);
        if (chosen == null) {
            if (exclusiveTrack != null) releaseExclusiveTrack("unsupported-format");
            lastFailedOpenNs = nowNs;
            return false;
        }

        releaseExclusiveTrack("reconfigure");

        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            boolean accepted = audioManager.setPreferredMixerAttributes(attrs, dac, chosen);
            if (!accepted) {
                emit("tahoe-exclusive-bitperfect-rejected rate=" + rate
                        + " enc=" + chosen.getFormat().getEncoding()
                        + " dac=" + dac.getProductName());
                lastFailedOpenNs = nowNs;
                return false;
            }
            AudioFormat negotiated = chosen.getFormat();
            int outEnc = negotiated.getEncoding();
            int chMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minBuf = AudioTrack.getMinBufferSize(rate, chMask, outEnc);
            if (minBuf <= 0) {
                audioManager.clearPreferredMixerAttributes(attrs, dac);
                lastFailedOpenNs = nowNs;
                return false;
            }
            int bufSize = Math.max(minBuf * 2, rate * channels * TahoeExclusiveMixer.bytesPerSample(outEnc) / 25);
            AudioFormat trackFormat = new AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(chMask)
                    .setEncoding(outEnc)
                    .build();
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(trackFormat)
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.setPreferredDevice(dac);
            resolveActiveDacProfile(true);
            syncRemoteVolumeProvider();

            this.exclusiveAttrs = attrs;
            this.boundDevice = dac;
            this.exclusiveTrack = track;
            this.activeRate = rate;
            this.activeChannels = channels;
            this.activeEncoding = outEnc;
            this.activePreferredBits = preferredBits;
            this.bitPerfectActive = true;
            emit("tahoe-exclusive-bitperfect-open dac=" + dac.getProductName()
                    + " rate=" + rate + " ch=" + channels + " enc=" + outEnc
                    + " safeVolRatio=" + String.format(java.util.Locale.US, "%.2f", volume.targetRatio())
                    + " gain=" + String.format(java.util.Locale.US, "%.4f", volume.targetGain()));
            return true;
        } catch (Throwable failure) {
            emit("tahoe-exclusive-open-error reason=" + failure.getClass().getSimpleName()
                    + ": " + failure.getMessage());
            releaseExclusiveTrack("open-failed");
            lastFailedOpenNs = nowNs;
            return false;
        }
    }

    private AudioMixerAttributes selectBitPerfectAttributes(AudioDeviceInfo dac, int rate,
                                                            int channels, int inputEncoding,
                                                            String prefBits) {
        if (Build.VERSION.SDK_INT < 34 || audioManager == null || dac == null) return null;
        try {
            List<AudioMixerAttributes> supported = audioManager.getSupportedMixerAttributes(dac);
            if (supported == null || supported.isEmpty()) {
                emit("tahoe-exclusive-bitperfect-unavailable dac=" + dac.getProductName() + " count=0");
                return null;
            }

            int[] prefOrder = encodingPreferenceOrder(inputEncoding, prefBits);
            int bpCount = 0;
            for (AudioMixerAttributes attr : supported) {
                if (attr != null && attr.getMixerBehavior() == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) {
                    bpCount++;
                }
            }
            for (int wantedEnc : prefOrder) {
                for (AudioMixerAttributes attr : supported) {
                    if (attr == null || attr.getMixerBehavior() != AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) {
                        continue;
                    }
                    AudioFormat fmt = attr.getFormat();
                    if (fmt == null) continue;
                    if (fmt.getSampleRate() == rate
                            && fmt.getChannelCount() == channels
                            && fmt.getEncoding() == wantedEnc) {
                        return attr;
                    }
                }
            }
            emit("tahoe-exclusive-bitperfect-unavailable dac=" + dac.getProductName()
                    + " total=" + supported.size() + " bpCount=" + bpCount
                    + " wantRate=" + rate + " wantCh=" + channels);
        } catch (Throwable failure) {
            emit("tahoe-exclusive-query-error reason=" + failure.getClass().getSimpleName());
        }
        return null;
    }

    static int[] encodingPreferenceOrder(int inputEncoding, String prefBits) {
        if ("16".equalsIgnoreCase(prefBits)) {
            return new int[]{
                    TahoeExclusiveMixer.ENC_PCM_16BIT,
                    TahoeExclusiveMixer.ENC_PCM_24BIT_PACKED,
                    TahoeExclusiveMixer.ENC_PCM_32BIT
            };
        }
        if ("24".equalsIgnoreCase(prefBits)) {
            return new int[]{
                    TahoeExclusiveMixer.ENC_PCM_24BIT_PACKED,
                    TahoeExclusiveMixer.ENC_PCM_32BIT,
                    TahoeExclusiveMixer.ENC_PCM_16BIT
            };
        }
        if ("32".equalsIgnoreCase(prefBits)) {
            return new int[]{
                    TahoeExclusiveMixer.ENC_PCM_32BIT,
                    TahoeExclusiveMixer.ENC_PCM_24BIT_PACKED,
                    TahoeExclusiveMixer.ENC_PCM_16BIT
            };
        }
        return new int[]{
                TahoeExclusiveMixer.ENC_PCM_32BIT,
                TahoeExclusiveMixer.ENC_PCM_24BIT_PACKED,
                TahoeExclusiveMixer.ENC_PCM_16BIT
        };
    }

    private AudioDeviceInfo findUsbDacDevice() {
        if (audioManager == null) return null;
        try {
            AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (devices == null) return null;
            for (AudioDeviceInfo dev : devices) {
                if (dev == null) continue;
                int type = dev.getType();
                if (type == AudioDeviceInfo.TYPE_USB_DEVICE
                        || type == AudioDeviceInfo.TYPE_USB_HEADSET
                        || type == AudioDeviceInfo.TYPE_USB_ACCESSORY) {
                    return dev;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void releaseExclusiveTrack(String reason) {
        releaseKeepAlive();
        mixer.clearSecondary();
        if (uacOutput.isOpen()) {
            uacOutput.close(reason);
        }
        this.uacActive = false;
        synchronized (volumeLock) {
            hardwareVolumeActive = false;
            publishDigitalGainLocked(false);
        }
        AudioTrack old = this.exclusiveTrack;
        this.exclusiveTrack = null;
        this.bitPerfectActive = false;
        this.activeRate = 0;
        this.activeChannels = 0;
        this.activeEncoding = 0;
        if (old != null) {
            try { old.pause(); } catch (Throwable ignored) {}
            try { old.flush(); } catch (Throwable ignored) {}
            try { old.release(); } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 34 && audioManager != null
                && exclusiveAttrs != null && boundDevice != null) {
            try {
                audioManager.clearPreferredMixerAttributes(exclusiveAttrs, boundDevice);
            } catch (Throwable ignored) {}
        }
        this.exclusiveAttrs = null;
        this.boundDevice = null;
        if (old != null) {
            emit("tahoe-exclusive-bitperfect-closed reason=" + reason);
        }
    }

    private void syncSystemVolume(boolean snap) {
        if (audioManager == null) return;
        try {
            int current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (snap) volume.snapToSystemVolume(current, max);
            else volume.setSystemVolume(current, max);
        } catch (Throwable ignored) {}
    }

    /** Zero-CPU background anti-freeze keep-alive for user-space UAC Exclusive playback.
     *
     *  When user-space usbdevfs owns the USB DAC, Android's AudioFlinger sees no active
     *  AudioTrack for Apple Music's UID. Under thermal throttling, low battery, or OEM
     *  app freezers (Android CachedAppOptimizer / MIUI Millet / PowerKeeper), the OS
     *  then treats Apple Music as an idle background process and freezes it until it
     *  returns to the foreground.
     *
     *  A tiny MODE_STATIC looping all-zero PCM16 track (100 ms = 9.6 KB, 0% CPU, 0
     *  threads, 0 acoustic output) keeps Apple Music's UID registered in AudioFlinger
     *  and PlaybackActivityMonitor while actively playing, paired with a PARTIAL_WAKE_LOCK
     *  that is immediately released on pause/stop/exit. */
    private AudioDeviceInfo findBuiltinSpeakerDevice() {
        if (audioManager == null) return null;
        try {
            AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (devices == null) return null;
            for (AudioDeviceInfo dev : devices) {
                if (dev != null && dev.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    return dev;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private byte[] ensureUltrasonicChunkLocked() {
        if (keepAliveUltrasonicChunk == null) {
            // 2048 frames @ 48 kHz mono PCM16 (42.7 ms): alternating +32/-32 LSB
            // (exact 24 kHz Nyquist, -60 dBFS, zero DC offset, completely inaudible).
            int frames = 2048;
            byte[] buf = new byte[frames * 2];
            for (int i = 0; i < frames; i++) {
                short sample = (short) ((i & 1) == 0 ? 32 : -32);
                buf[i * 2] = (byte) (sample & 0xFF);
                buf[i * 2 + 1] = (byte) ((sample >>> 8) & 0xFF);
            }
            keepAliveUltrasonicChunk = buf;
        }
        return keepAliveUltrasonicChunk;
    }

    private void feedUltrasonicKeepAliveIfNeeded() {
        if (!ultrasonicKeepAlive || !keepAlivePlaying) return;
        synchronized (keepAliveLock) {
            AudioTrack t = keepAliveTrack;
            if (t == null || !keepAlivePlaying || !keepAliveTrackIsUltrasonic) return;
            byte[] chunk = ensureUltrasonicChunkLocked();
            INTERNAL_HOST_CALL.set(Boolean.TRUE);
            try {
                t.write(chunk, 0, chunk.length, AudioTrack.WRITE_NON_BLOCKING);
            } catch (Throwable ignored) {
            } finally {
                INTERNAL_HOST_CALL.set(Boolean.FALSE);
            }
        }
    }

    private void setKeepAlivePlaying(boolean shouldPlay) {
        synchronized (keepAliveLock) {
            if (shouldPlay) {
                boolean wantUltrasonic = this.ultrasonicKeepAlive;
                if (!wantUltrasonic) {
                    if (keepAliveTrack != null) {
                        AudioTrack old = keepAliveTrack;
                        keepAliveTrack = null;
                        keepAlivePlaying = false;
                        keepAliveTrackIsUltrasonic = false;
                        keepAliveSpeakerPinned = false;
                        INTERNAL_HOST_CALL.set(Boolean.TRUE);
                        try { old.pause(); } catch (Throwable ignored) {}
                        try { old.stop(); } catch (Throwable ignored) {}
                        try { old.release(); } catch (Throwable ignored) {}
                        INTERNAL_HOST_CALL.set(Boolean.FALSE);
                    }
                    boolean wlHeld = acquireWakeLockLocked();
                    if (!keepAlivePlaying) {
                        keepAlivePlaying = true;
                        emit("tahoe-exclusive-keepalive state=playing mode=wakelock-only wakelock=" + wlHeld);
                    }
                    return;
                }
                if (keepAliveTrack != null && keepAliveTrackIsUltrasonic != wantUltrasonic) {
                    AudioTrack old = keepAliveTrack;
                    keepAliveTrack = null;
                    keepAlivePlaying = false;
                    INTERNAL_HOST_CALL.set(Boolean.TRUE);
                    try { old.pause(); } catch (Throwable ignored) {}
                    try { old.stop(); } catch (Throwable ignored) {}
                    try { old.release(); } catch (Throwable ignored) {}
                    INTERNAL_HOST_CALL.set(Boolean.FALSE);
                }
                if (keepAlivePlaying && keepAliveTrack != null) return;
                if (keepAliveTrack == null) {
                    try {
                        // Use USAGE_ASSISTANCE_ACCESSIBILITY (never STREAM_MUSIC) so
                        // AudioSystem.isStreamActive(STREAM_MUSIC) stays false and
                        // third-party apps continue routing hardware volume keys to
                        // our 1%-step Remote VolumeProvider instead of local media volume.
                        AudioAttributes attrs = new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build();
                        AudioFormat fmt = new AudioFormat.Builder()
                                .setSampleRate(48_000)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build();
                        AudioDeviceInfo speaker = findBuiltinSpeakerDevice();
                        int minBytes = AudioTrack.getMinBufferSize(
                                48_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                        int bytes = Math.max(Math.max(minBytes, 0), 9600 * 2); // >= 200 ms stream buffer
                        AudioTrack t = new AudioTrack.Builder()
                                .setAudioAttributes(attrs)
                                .setAudioFormat(fmt)
                                .setBufferSizeInBytes(bytes)
                                .setTransferMode(AudioTrack.MODE_STREAM)
                                .build();
                        keepAliveTrack = t;
                        keepAliveTrackIsUltrasonic = true;
                        byte[] chunk = ensureUltrasonicChunkLocked();
                        INTERNAL_HOST_CALL.set(Boolean.TRUE);
                        try {
                            keepAliveSpeakerPinned = speaker != null && t.setPreferredDevice(speaker);
                            t.setVolume(0.5f);
                            t.write(chunk, 0, chunk.length, AudioTrack.WRITE_NON_BLOCKING);
                        } finally {
                            INTERNAL_HOST_CALL.set(Boolean.FALSE);
                        }
                    } catch (Throwable failure) {
                        keepAliveTrack = null;
                        keepAliveTrackIsUltrasonic = false;
                        emit("tahoe-exclusive-keepalive-error stage=create reason="
                                + failure.getClass().getSimpleName());
                    }
                }
                int routedType = -1;
                if (keepAliveTrack != null) {
                    INTERNAL_HOST_CALL.set(Boolean.TRUE);
                    try {
                        if (keepAliveTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                            keepAliveTrack.play();
                        }
                        AudioDeviceInfo routed = keepAliveTrack.getRoutedDevice();
                        if (routed != null) routedType = routed.getType();
                        keepAlivePlaying = true;
                    } catch (Throwable ignored) {
                    } finally {
                        INTERNAL_HOST_CALL.set(Boolean.FALSE);
                    }
                }
                boolean wlHeld = acquireWakeLockLocked();
                emit("tahoe-exclusive-keepalive state=playing mode=ultrasonic-stream"
                        + " wakelock=" + wlHeld
                        + " speakerPinned=" + keepAliveSpeakerPinned
                        + " routedType=" + routedType);
            } else {
                if (keepAliveTrack != null && keepAlivePlaying) {
                    INTERNAL_HOST_CALL.set(Boolean.TRUE);
                    try {
                        keepAliveTrack.pause();
                    } catch (Throwable ignored) {
                    } finally {
                        INTERNAL_HOST_CALL.set(Boolean.FALSE);
                    }
                }
                boolean wasPlaying = keepAlivePlaying;
                keepAlivePlaying = false;
                releaseWakeLockLocked();
                if (wasPlaying) {
                    emit("tahoe-exclusive-keepalive state=paused");
                }
            }
        }
    }

    private void releaseKeepAlive() {
        synchronized (keepAliveLock) {
            AudioTrack t = keepAliveTrack;
            keepAliveTrack = null;
            boolean hadTrack = (t != null);
            keepAlivePlaying = false;
            if (t != null) {
                INTERNAL_HOST_CALL.set(Boolean.TRUE);
                try { t.pause(); } catch (Throwable ignored) {}
                try { t.stop(); } catch (Throwable ignored) {}
                try { t.release(); } catch (Throwable ignored) {}
                INTERNAL_HOST_CALL.set(Boolean.FALSE);
            }
            releaseWakeLockLocked();
            if (hadTrack) {
                emit("tahoe-exclusive-keepalive state=released");
            }
        }
    }

    private boolean acquireWakeLockLocked() {
        try {
            if (uacWakeLock == null && appContext != null) {
                PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    uacWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "amautomix:uac-exclusive");
                    uacWakeLock.setReferenceCounted(false);
                }
            }
            if (uacWakeLock != null && !uacWakeLock.isHeld()) {
                uacWakeLock.acquire();
            }
            return uacWakeLock != null && uacWakeLock.isHeld();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void releaseWakeLockLocked() {
        try {
            if (uacWakeLock != null && uacWakeLock.isHeld()) {
                uacWakeLock.release();
            }
        } catch (Throwable ignored) {}
    }

    private void registerVolumeReceiver() {
        if (appContext == null || volumeReceiver != null) return;
        volumeReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null || !enabled) return;
                if (ModuleSettings.VOL_MODE_FIXED_0DB.equals(volumeMode)) return;
                int streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                if (streamType != AudioManager.STREAM_MUSIC) return;
                int newVal = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);
                int oldVal = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1);
                if (newVal < 0 || oldVal < 0 || newVal == oldVal) return;
                // Ignore the echo broadcast caused by our own mirrorPercentToSystemVolumeBar().
                if (newVal == lastMirroredSystemIndex
                        && (System.nanoTime() - lastMirroredSystemNs) < 500_000_000L) {
                    return;
                }
                int max = audioManager != null ? audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 15;
                if (max <= 0) return;
                int targetPct = DacVolumeStore.clampPercent(Math.round(newVal * 100.0f / max));
                setDacVolumePercentInternal(targetPct, false);
                notifyVolumeChanged();
            }
        };
        try {
            appContext.registerReceiver(volumeReceiver,
                    new IntentFilter(ACTION_VOLUME_CHANGED),
                    Context.RECEIVER_EXPORTED);
        } catch (Throwable ignored) {}
    }

    private boolean anyHostLanePlayingLocked() {
        for (HostLaneState lane : hostLanes.values()) {
            if (lane != null && lane.playing) return true;
        }
        return false;
    }

    private AudioTrack pickAnotherPlayingHostLocked() {
        for (var entry : hostLanes.entrySet()) {
            if (entry.getValue() != null && entry.getValue().playing) {
                return entry.getKey();
            }
        }
        return null;
    }

    private boolean isLaneRecentlyActiveLocked(AudioTrack track) {
        HostLaneState lane = hostLanes.get(track);
        if (lane == null || !lane.playing) return false;
        return (System.nanoTime() - lane.lastWriteNs) < 500_000_000L; // 500 ms
    }

    private void ensurePrimaryDecodeScratch(int needed) {
        if (primaryDecodeScratch.length < needed) {
            primaryDecodeScratch = new float[Math.max(needed, primaryDecodeScratch.length * 2)];
        }
    }

    private void ensureEncodeScratch(int needed) {
        if (encodeScratch.capacity() < needed) {
            encodeScratch = ByteBuffer.allocateDirect(Math.max(needed, encodeScratch.capacity() * 2))
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private void snapshotAndClearLanesForRelease() {
        java.util.ArrayList<java.util.Map.Entry<AudioTrack, HostLaneState>> snapshot;
        synchronized (stateLock) {
            if (hostLanes.isEmpty()) {
                primaryHostTrack = null;
                secondaryHostTrack = null;
                hasArmedTransition = false;
                return;
            }
            snapshot = new java.util.ArrayList<>(hostLanes.entrySet());
            hostLanes.clear();
            primaryHostTrack = null;
            secondaryHostTrack = null;
            hasArmedTransition = false;
            followTransitionAligned = false;
            secondaryDropFramesRemaining = 0L;
            secondaryBaseDroppedFrames = 0L;
        }
        for (var entry : snapshot) {
            AudioTrack track = entry.getKey();
            HostLaneState lane = entry.getValue();
            if (track == null || lane == null) continue;
            long realHead = safeRealHeadPosition(track);
            long virtualTotal = lane.baseHeadOffset + lane.headFrames;
            long offset = Math.max(0L, virtualTotal - realHead);
            synchronized (stateLock) {
                if (offset > 0L) {
                    releasedHeadOffsets.put(track, offset);
                }
                if (lane.playing) {
                    tracksPendingResume.put(track, Boolean.TRUE);
                }
            }
        }
    }

    private long safeRealHeadPosition(AudioTrack track) {
        if (track == null) return 0L;
        INTERNAL_HOST_CALL.set(Boolean.TRUE);
        try {
            return track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
        } catch (Throwable ignored) {
            return 0L;
        } finally {
            INTERNAL_HOST_CALL.set(Boolean.FALSE);
        }
    }

    private void pauseHostTrackIfRunning(AudioTrack hostTrack) {
        if (hostTrack == null) return;
        boolean shouldPause;
        synchronized (stateLock) {
            HostLaneState lane = hostLanes.get(hostTrack);
            if (lane == null || lane.hostPausedByExclusive) return;
            lane.hostPausedByExclusive = true;
            shouldPause = true;
        }
        if (!shouldPause) return;
        INTERNAL_HOST_CALL.set(Boolean.TRUE);
        try {
            if (hostTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                hostTrack.pause();
            }
        } catch (Throwable ignored) {
        } finally {
            INTERNAL_HOST_CALL.set(Boolean.FALSE);
        }
    }

    private void emit(String line) {
        logger.accept(line);
    }
}
