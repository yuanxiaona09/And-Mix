package dev.amautomix.diagnostics;

import android.media.AudioTrack;
import android.os.SystemClock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.Hooker;

final class RateTrace {
    interface Installer {
        void add(Method method, Hooker observer);
    }

    private final ToIntFunction<Object> id;
    private final Consumer<String> emit;
    private final Field rendererSink;
    private final Field currentTrack;
    private final Field checkpoints;
    private final Field checkpointParams;
    private final Field playoutTime;
    private final Field speed;
    private final Field pitch;
    private final Field skipSilence;
    private final Field listenerSink;
    private final Method getParameters;
    private final Field pendingParameters;
    private final WeakHashMap<Object, State> states = new WeakHashMap<>();
    private final WeakHashMap<Object, Applied> appliedCheckpoints = new WeakHashMap<>();
    private long nextRequest = 1;

    private record Rate(float speed, float pitch, boolean skipSilence) {
        String fields(String prefix) {
            return " " + prefix + "Speed=" + speed + " " + prefix + "Pitch=" + pitch
                    + " " + prefix + "SkipSilence=" + skipSilence;
        }
    }

    private static final class Request {
        final long number;
        final long time;
        final Rate rate;
        int drains;
        int blockedDrains;
        long drainNs;

        Request(long number, long time, Rate rate) {
            this.number = number;
            this.time = time;
            this.rate = rate;
        }

        long number() { return number; }
        long time() { return time; }
        Rate rate() { return rate; }
    }
    private record Applied(long request, long time) {}

    private static final class State {
        int track;
        int epoch;
        Request pending;
    }

    RateTrace(ClassLoader loader, ToIntFunction<Object> id, Consumer<String> emit,
              Installer install) throws ReflectiveOperationException {
        this.id = id;
        this.emit = emit;
        String prefix = "com.google.android.exoplayer2.";
        Class<?> params = Class.forName(prefix + "PlaybackParameters", false, loader);
        Class<?> sink = Class.forName(prefix + "audio.DefaultAudioSink", false, loader);
        Class<?> listener = Class.forName(sink.getName() + "$PositionTrackerListener", false, loader);
        Class<?> checkpoint = Class.forName(sink.getName() + "$PlaybackParametersCheckpoint", false, loader);
        Class<?> renderer = Class.forName(
                "com.apple.android.music.playback.renderer.SVAudioRendererV2", false, loader);
        rendererSink = field(renderer, "audioSink");
        currentTrack = field(sink, "audioTrack");
        checkpoints = field(sink, "playbackParametersCheckpoints");
        checkpointParams = field(checkpoint, "playbackParameters");
        playoutTime = field(checkpoint, "positionUs");
        speed = field(params, "speed");
        pitch = field(params, "pitch");
        skipSilence = field(params, "skipSilence");
        listenerSink = field(listener, "this$0");
        getParameters = TransitionDiagnostics.exact(sink, "getPlaybackParameters", params);
        pendingParameters = field(sink, "afterDrainPlaybackParameters");

        install.add(TransitionDiagnostics.exact(renderer, "setPlaybackParameters", void.class, params),
                this::rendererRequest);
        install.add(TransitionDiagnostics.exact(sink, "setPlaybackParameters", void.class, params),
                this::sinkRequest);
        install.add(TransitionDiagnostics.exact(sink, "applyPlaybackParameters", void.class, params, long.class),
                this::applied);
        install.add(TransitionDiagnostics.exact(sink, "applySpeedup", long.class, long.class),
                this::playout);
        install.add(TransitionDiagnostics.exact(sink, "handleBuffer", boolean.class, ByteBuffer.class, long.class),
                this::handleBuffer);
        install.add(TransitionDiagnostics.exact(sink, "drainAudioProcessorsToEndOfStream", boolean.class),
                this::drain);
        install.add(TransitionDiagnostics.exact(sink, "flush", void.class), lifecycle("flush"));
        install.add(TransitionDiagnostics.exact(sink, "handleDiscontinuity", void.class), lifecycle("discontinuity"));
        install.add(TransitionDiagnostics.exact(listener, "onUnderrun", void.class, int.class, long.class),
                listener("underrun"));
        install.add(TransitionDiagnostics.exact(listener, "onPositionFramesMismatch", void.class,
                long.class, long.class, long.class, long.class), listener("frame-mismatch"));
        install.add(TransitionDiagnostics.exact(listener, "onSystemTimeUsMismatch", void.class,
                long.class, long.class, long.class, long.class), listener("time-mismatch"));
    }

    private Object rendererRequest(Chain chain) throws Throwable {
        Object renderer = chain.getThisObject();
        emit.accept("renderer-rate renderer=" + id.applyAsInt(renderer)
                + " sink=" + id.applyAsInt(rendererSink.get(renderer)) + rate(chain.getArg(0)).fields("req"));
        return chain.proceed();
    }

    private Object sinkRequest(Chain chain) throws Throwable {
        Object sink = chain.getThisObject();
        Rate wanted = rate(chain.getArg(0));
        Rate before = rate(getParameters.invoke(sink));
        Object beforeDeferred = pendingParameters.get(sink);
        long time = SystemClock.elapsedRealtimeNanos();
        Object result = chain.proceed();
        Object deferred = pendingParameters.get(sink);
        Rate effective = rate(getParameters.invoke(sink));
        synchronized (this) {
            State state = state(sink);
            long number = nextRequest++;
            boolean queued = deferred != null && deferred != beforeDeferred && wanted.equals(rate(deferred));
            boolean retained = !queued && currentTrack.get(sink) == null && wanted.equals(effective)
                    && !before.equals(wanted);
            String status = queued ? "queued" : retained ? "before-init"
                    : wanted.equals(effective) ? "unchanged" : "rejected";
            if (state.pending != null && (queued || retained)) {
                emit.accept("rate-cancel" + identity(sink, state) + " reqId=" + state.pending.number()
                        + " reason=superseded");
                state.pending = null;
            }
            if (queued || retained) state.pending = new Request(number, time, wanted);
            emit.accept("rate-request" + identity(sink, state) + " reqId=" + number + " reqNs=" + time
                    + " status=" + status + wanted.fields("req") + effective.fields("reported"));
        }
        return result;
    }

    private Object applied(Chain chain) throws Throwable {
        Object sink = chain.getThisObject();
        Object result = chain.proceed();
        Object point = ((ArrayDeque<?>) checkpoints.get(sink)).peekLast();
        if (point == null) return result;
        Rate wanted = rate(chain.getArg(0));
        Rate actual = rate(checkpointParams.get(point));
        synchronized (this) {
            State state = state(sink);
            bind(sink, state);
            Request pending = state.pending;
            long number = 0;
            long latency = -1;
            String drain = "";
            if (pending != null && pending.rate().equals(wanted)) {
                number = pending.number();
                latency = SystemClock.elapsedRealtimeNanos() - pending.time();
                state.pending = null;
                drain = " drains=" + pending.drains + " blockedDrains=" + pending.blockedDrains
                        + " drainNs=" + pending.drainNs;
            }
            appliedCheckpoints.put(point, new Applied(number, SystemClock.elapsedRealtimeNanos()));
            emit.accept("rate-apply" + identity(sink, state) + " reqId=" + number + " delayNs=" + latency
                    + " mediaUs=" + chain.getArg(1) + " playoutUs=" + playoutTime.getLong(point)
                    + wanted.fields("req") + actual.fields("applied") + drain);
        }
        return result;
    }

    private Object drain(Chain chain) throws Throwable {
        Object sink = chain.getThisObject();
        if (pendingParameters.get(sink) == null) return chain.proceed();
        long start = SystemClock.elapsedRealtimeNanos();
        Object result = chain.proceed();
        long elapsed = SystemClock.elapsedRealtimeNanos() - start;
        synchronized (this) {
            Request request = state(sink).pending;
            if (request != null) {
                request.drains++;
                if (Boolean.FALSE.equals(result)) request.blockedDrains++;
                request.drainNs += elapsed;
            }
        }
        return result;
    }

    private Object playout(Chain chain) throws Throwable {
        Object sink = chain.getThisObject();
        ArrayDeque<?> queue = (ArrayDeque<?>) checkpoints.get(sink);
        Object first = queue.peekFirst();
        if (first == null) return chain.proceed();
        long observedUs = (Long) chain.getArg(0);
        if (playoutTime.getLong(first) > observedUs) return chain.proceed();
        Object lastDue = first;
        for (Object checkpoint : queue) {
            if (playoutTime.getLong(checkpoint) > observedUs) break;
            lastDue = checkpoint;
        }
        Object result = chain.proceed();
        if (queue.peekFirst() != first) {
            synchronized (this) {
                State state = state(sink);
                Applied applied = appliedCheckpoints.remove(lastDue);
                long expectedUs = playoutTime.getLong(lastDue);
                emit.accept("rate-playout" + identity(sink, state)
                        + " reqId=" + (applied == null ? 0 : applied.request())
                        + " checkpointUs=" + expectedUs + " observedUs=" + observedUs
                        + " observationLagUs=" + (observedUs - expectedUs)
                        + " sinceApplyNs=" + (applied == null ? -1 :
                                SystemClock.elapsedRealtimeNanos() - applied.time())
                        + rate(checkpointParams.get(lastDue)).fields("applied"));
            }
        }
        return result;
    }

    private Object handleBuffer(Chain chain) throws Throwable {
        Object result = chain.proceed();
        Object sink = chain.getThisObject();
        synchronized (this) {
            bind(sink, state(sink));
        }
        return result;
    }

    private Hooker lifecycle(String reason) {
        return chain -> {
            Object sink = chain.getThisObject();
            Object result = chain.proceed();
            synchronized (this) {
                State state = state(sink);
                if ("flush".equals(reason)) {
                    if (state.pending != null) {
                        emit.accept("rate-cancel" + identity(sink, state) + " reqId=" + state.pending.number()
                                + " reason=flush");
                        state.pending = null;
                    }
                    state.track = 0;
                    state.epoch++;
                }
                emit.accept("rate-lifecycle" + identity(sink, state) + " reason=" + reason);
            }
            return result;
        };
    }

    private Hooker listener(String reason) {
        return chain -> {
            Object sink = listenerSink.get(chain.getThisObject());
            synchronized (this) {
                State state = state(sink);
                bind(sink, state);
                emit.accept("rate-anomaly" + identity(sink, state) + " reason=" + reason
                        + " valueA=" + chain.getArg(0) + " valueB=" + chain.getArg(1)
                        + ("underrun".equals(reason) ? "" : " valueC=" + chain.getArg(2)
                        + " valueD=" + chain.getArg(3)));
            }
            return chain.proceed();
        };
    }

    private void bind(Object sink, State state) throws IllegalAccessException {
        AudioTrack track = (AudioTrack) currentTrack.get(sink);
        int trackId = id.applyAsInt(track);
        if (trackId != state.track) {
            state.track = trackId;
            emit.accept("rate-bind" + identity(sink, state));
        }
    }

    private State state(Object sink) {
        return states.computeIfAbsent(sink, ignored -> new State());
    }

    private String identity(Object sink, State state) {
        return " sink=" + id.applyAsInt(sink) + " track=" + state.track + " epoch=" + state.epoch;
    }

    private Rate rate(Object value) throws IllegalAccessException {
        return new Rate(speed.getFloat(value), pitch.getFloat(value), skipSilence.getBoolean(value));
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
