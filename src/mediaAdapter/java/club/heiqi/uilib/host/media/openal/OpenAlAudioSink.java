package club.heiqi.uilib.host.media.openal;

import static club.heiqi.uilib.host.media.NativeMediaResourceTracker.*;

import club.heiqi.uilib.ui.media.MediaAudioOutput;
import club.heiqi.uilib.ui.media.MediaBudget;
import club.heiqi.uilib.ui.media.spi.MediaAudioPosition;
import club.heiqi.uilib.ui.media.spi.MediaAudioSink;
import club.heiqi.uilib.ui.media.spi.MediaPcm;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.openal.ALCapabilities;
import org.lwjgl.openal.EXTDisconnect;
import org.lwjgl.openal.EXTFloat32;
import org.lwjgl.openal.EXTThreadLocalContext;
import org.lwjgl.openal.EnumerateAllExt;
import org.lwjgl.openal.SOFTSourceLatency;
import org.lwjgl.openal.SOFTSourceResampler;

/** 每个输出线程独占设备、上下文和声源；仅在实际移除缓冲区后移动 PCM 基准。 */
final class OpenAlAudioSink implements MediaAudioSink {
    private static final Pattern ORDER = Pattern.compile("[0-9]+");
    private final Thread owner = Thread.currentThread();
    private final MediaBudget budget;
    private final ArrayDeque<Integer> free = new ArrayDeque<>();
    private final ArrayDeque<Queued> queued = new ArrayDeque<>();
    private final ArrayList<Integer> buffers = new ArrayList<>();
    private final double[] latency = new double[2];
    private final ByteBuffer scratch;
    private long device, context, generation, base, lastPosition, lastEnd, bytes, nanos, drainedAt;
    private int source, sampleRate, bufferFormat;
    private boolean closed, attached, playIntent, monitorDisconnect, supportsFloat;
    private double gain = -1;
    private String description;
    private MediaAudioOutput signedOutput, floatOutput;
    private volatile MediaAudioOutput output;

    OpenAlAudioSink(String name, MediaBudget budget) throws Exception {
        this.budget = budget;
        scratch = ByteBuffer.allocateDirect(Math.toIntExact(budget.deviceBytes)).order(ByteOrder.nativeOrder());
        try {
            device = ALC10.alcOpenDevice(name);
            if (device == 0) {
                throw new IllegalStateException("alcOpenDevice returned null: " + name);
            }
            acquired(DEVICE);
            ALCCapabilities caps = ALC.createCapabilities(device);
            if (!caps.ALC_EXT_thread_local_context) {
                throw new IllegalStateException("缺少 ALC_EXT_thread_local_context");
            }
            monitorDisconnect = caps.ALC_EXT_disconnect;
            context = ALC10.alcCreateContext(device, (IntBuffer) null);
            if (context == 0) {
                throw new IllegalStateException("alcCreateContext returned null");
            }
            acquired(CONTEXT);
            attached = EXTThreadLocalContext.alcSetThreadContext(context);
            if (!attached) {
                throw new IllegalStateException("alcSetThreadContext failed");
            }
            ALCapabilities al = AL.createCapabilities(caps);
            if (!al.AL_SOFT_source_latency) {
                throw new IllegalStateException("缺少 AL_SOFT_source_latency");
            }
            supportsFloat = al.AL_EXT_FLOAT32;
            String legacyName = ALC10.alcGetString(device, ALC10.ALC_DEVICE_SPECIFIER);
            description = legacyName + " / " + AL10.alGetString(AL10.AL_RENDERER)
                    + " / " + AL10.alGetString(AL10.AL_VERSION);
            if (!description.toLowerCase(Locale.ROOT).contains("openal soft")) {
                throw new IllegalStateException("设备不是 OpenAL Soft: " + description);
            }
            String endpoint = caps.ALC_ENUMERATE_ALL_EXT
                    ? ALC10.alcGetString(device, EnumerateAllExt.ALC_ALL_DEVICES_SPECIFIER) : name;
            int mixerRate = ALC10.alcGetInteger(device, ALC10.ALC_FREQUENCY);
            checkDevice("mixer info");
            source = AL10.alGenSources();
            if (source != 0) {
                acquired(SOURCE);
            }
            check("gen source");
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
            check("relative source");
            String resampler = al.AL_SOFT_source_resampler ? selectResampler() : "";
            String actualName = endpoint == null ? "" : endpoint;
            signedOutput = new MediaAudioOutput(actualName, mixerRate, resampler, false);
            floatOutput = new MediaAudioOutput(actualName, mixerRate, resampler, true);
            output = signedOutput;
            for (int i = 0; i < budget.deviceBuffers; i++) {
                int buffer = AL10.alGenBuffers();
                if (buffer != 0) {
                    acquired(AUDIO_BUFFER);
                    buffers.add(buffer);
                    free.add(buffer);
                }
                check("gen buffer");
            }
        } catch (Throwable failure) {
            try {
                close();
            } catch (Throwable next) {
                combine(failure, next);
            }
            rethrow(failure);
        }
    }

    private String selectResampler() {
        int count = AL10.alGetInteger(SOFTSourceResampler.AL_NUM_RESAMPLERS_SOFT);
        check("resampler count");
        int best = -1;
        int bestOrder = -1;
        for (int i = 0; i < count; i++) {
            String name = resamplerName(i).toLowerCase(Locale.ROOT);
            if (!name.contains("sinc") || name.contains("fast")) {
                continue;
            }
            // OpenAL Soft 的名称可能是 47th order Sinc 或 bsinc48，枚举下标不是质量等级。
            Matcher digits = ORDER.matcher(name);
            int order = digits.find() ? Integer.parseInt(digits.group()) : 0;
            if (order > bestOrder) {
                bestOrder = order;
                best = i;
            }
        }
        if (best >= 0) {
            AL10.alSourcei(source, SOFTSourceResampler.AL_SOURCE_RESAMPLER_SOFT, best);
            check("source resampler");
        }
        // 找不到高精度候选时保留默认设置，始终回读声源实际选择。
        int actual = AL10.alGetSourcei(source, SOFTSourceResampler.AL_SOURCE_RESAMPLER_SOFT);
        check("source resampler query");
        return resamplerName(actual);
    }

    private static String resamplerName(int index) {
        String name = SOFTSourceResampler.alGetStringiSOFT(SOFTSourceResampler.AL_RESAMPLER_NAME_SOFT, index);
        check("resampler name");
        return name == null ? "" : name;
    }

    @Override
    public boolean queue(MediaPcm block) {
        owner();
        if (block.generation != generation) {
            throw new IllegalArgumentException("PCM 代际与设备不一致");
        }
        if (free.isEmpty() || bytes + block.bytes() > budget.deviceBytes
                || nanos + block.durationNanos > budget.deviceNanos) {
            return false;
        }
        boolean floating = supportsFloat && block.format == MediaPcm.Format.FLOAT32;
        int format = bufferFormat(block.channels, floating);
        if (!queued.isEmpty() && (sampleRate != block.sampleRate || bufferFormat != format)) {
            throw new IllegalStateException("PCM 格式改变前必须清空本代输出");
        }
        ByteBuffer data = block.samples();
        if (!floating && block.format == MediaPcm.Format.FLOAT32) {
            data = quantize(data);
        } else if (!data.isDirect()) {
            scratch.clear();
            scratch.put(data);
            scratch.flip();
            data = scratch;
        }
        int id = free.element();
        AL10.alBufferData(id, format, data, block.sampleRate);
        check("upload PCM");
        if (queued.isEmpty()) {
            // STOPPED 下追加的缓冲也会被视为已处理。先回到 INITIAL，避免播放前误回收。
            AL10.alSourceRewind(source);
            check("rewind drained source");
        } else if (AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE) == AL10.AL_STOPPED) {
            // 上传期间刚好耗尽，等 position 回收旧队列后再接收本块。
            return false;
        }
        AL10.alSourceQueueBuffers(source, id);
        check("queue PCM");
        free.remove();
        if (queued.isEmpty()) {
            base = block.presentationNanos;
            drainedAt = 0;
        }
        sampleRate = block.sampleRate;
        bufferFormat = format;
        output = floating ? floatOutput : signedOutput;
        queued.add(new Queued(id, block.presentationNanos, block.durationNanos, data.remaining()));
        bytes += data.remaining();
        nanos += block.durationNanos;
        lastEnd = block.presentationNanos + block.durationNanos;
        return true;
    }

    private static int bufferFormat(int channels, boolean floating) {
        if (channels == 1) {
            return floating ? EXTFloat32.AL_FORMAT_MONO_FLOAT32 : AL10.AL_FORMAT_MONO16;
        }
        if (channels == 2) {
            return floating ? EXTFloat32.AL_FORMAT_STEREO_FLOAT32 : AL10.AL_FORMAT_STEREO16;
        }
        throw new IllegalArgumentException("不支持的 PCM 声道数: " + channels);
    }

    private ByteBuffer quantize(ByteBuffer samples) {
        samples.order(ByteOrder.nativeOrder());
        scratch.clear();
        while (samples.hasRemaining()) {
            // Math.round 将 NaN 转成静音；限幅后再窄化，避免正满幅回绕成负值。
            int value = Math.round(samples.getFloat() * 32768f);
            scratch.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value)));
        }
        scratch.flip();
        return scratch;
    }

    @Override
    public void playing(boolean playing) {
        owner();
        playIntent = playing;
        int state = AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE);
        // 已自然播完但尚未移除的队列不能再次启动，否则会重放尾音。
        if (playing && !queued.isEmpty() && (state == AL10.AL_INITIAL || state == AL10.AL_PAUSED)) {
            AL10.alSourcePlay(source);
        } else if (!playing && state == AL10.AL_PLAYING) {
            AL10.alSourcePause(source);
        }
        check("play/pause");
    }

    @Override
    public void gain(double value) {
        owner();
        if (!Double.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException("无效 source gain");
        }
        if (value != gain) {
            AL10.alSourcef(source, AL10.AL_GAIN, (float) value);
            check("source gain");
            gain = value;
        }
    }

    @Override
    public void reset(long generation, long positionNanos) {
        owner();
        AL10.alSourceStop(source);
        check("reset stop");
        // 从未启动的 INITIAL 声源没有 processed 缓冲，直接解绑可同时清空预填充队列。
        AL10.alSourcei(source, AL10.AL_BUFFER, 0);
        check("reset detach");
        while (!queued.isEmpty()) {
            free.add(queued.remove().id);
        }
        this.generation = generation;
        base = lastPosition = lastEnd = positionNanos;
        bytes = nanos = drainedAt = 0;
        playIntent = false;
    }

    @Override
    public MediaAudioPosition position() {
        owner();
        if (monitorDisconnect) {
            int connected = ALC10.alcGetInteger(device, EXTDisconnect.ALC_CONNECTED);
            checkDevice("device connection");
            if (connected == ALC10.ALC_FALSE) {
                throw new IllegalStateException("OpenAL 输出设备已断开: " + description);
            }
        }
        int processed = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED);
        check("processed buffers");
        for (int i = 0; i < processed; i++) {
            int id = AL10.alSourceUnqueueBuffers(source);
            check("unqueue consumed");
            Queued item = queued.remove();
            if (id != item.id) {
                throw new IllegalStateException("OpenAL 队列顺序不一致");
            }
            base = item.pts + item.duration;
            bytes -= item.bytes;
            nanos -= item.duration;
            free.add(id);
        }
        // processed 仍在队列时 raw offset 已经包含它；只有上方实际移除才调整基准。
        if (!queued.isEmpty()) {
            base = queued.element().pts;
        }
        long before = System.nanoTime();
        SOFTSourceLatency.alGetSourcedvSOFT(source, SOFTSourceLatency.AL_SEC_OFFSET_LATENCY_SOFT, latency);
        long sampled = before + (System.nanoTime() - before) / 2;
        int state = AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE);
        check("source position");
        long latencyNanos = Math.max(0, Math.round(latency[1] * 1_000_000_000d));
        boolean active = state == AL10.AL_PLAYING;
        long value;
        if (queued.isEmpty()) {
            if (drainedAt == 0) {
                drainedAt = sampled;
            }
            value = lastEnd - latencyNanos + (playIntent ? sampled - drainedAt : 0);
        } else {
            value = base + Math.round(latency[0] * 1_000_000_000d) - latencyNanos;
        }
        if (state == AL10.AL_PAUSED) {
            value = lastPosition;
        }
        lastPosition = Math.max(lastPosition, Math.min(lastEnd, value));
        return new MediaAudioPosition(lastPosition, sampled, latencyNanos, bytes, nanos, lastEnd, queued.size(),
                active || playIntent && queued.isEmpty() && lastPosition < lastEnd);
    }

    @Override
    public MediaAudioOutput output() {
        return output;
    }

    @Override
    public String deviceDescription() {
        return description;
    }

    private void owner() {
        if (Thread.currentThread() != owner) {
            throw new IllegalStateException("OpenAL 线程归属错误");
        }
        if (closed) {
            throw new IllegalStateException("OpenAL sink 已关闭");
        }
    }

    private static void check(String stage) {
        int error = AL10.alGetError();
        if (error != AL10.AL_NO_ERROR) {
            throw new IllegalStateException(stage + " AL error=" + error);
        }
    }

    private void checkDevice(String stage) {
        int error = ALC10.alcGetError(device);
        if (error != ALC10.ALC_NO_ERROR) {
            throw new IllegalStateException(stage + " ALC error=" + error);
        }
    }

    @Override
    public void close() throws Exception {
        if (closed) {
            return;
        }
        owner();
        closed = true;
        Throwable failure = null;
        if (source != 0) {
            try {
                AL10.alSourceStop(source);
                check("close stop");
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
            try {
                AL10.alDeleteSources(source);
                check("delete source");
                released(SOURCE);
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
        }
        for (int buffer : buffers) {
            try {
                AL10.alDeleteBuffers(buffer);
                check("delete buffer");
                released(AUDIO_BUFFER);
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
        }
        queued.clear();
        buffers.clear();
        free.clear();
        if (attached) {
            try {
                if (!EXTThreadLocalContext.alcSetThreadContext(0)) {
                    throw new IllegalStateException("detach thread context failed");
                }
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
            try {
                AL.setCurrentThread(null);
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
        }
        if (context != 0) {
            try {
                ALC10.alcDestroyContext(context);
                checkDevice("destroy context");
                released(CONTEXT);
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
        }
        if (device != 0) {
            try {
                checkDevice("close");
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
            try {
                if (!ALC10.alcCloseDevice(device)) {
                    throw new IllegalStateException("alcCloseDevice failed");
                }
                released(DEVICE);
            } catch (Throwable next) {
                failure = combine(failure, next);
            }
        }
        if (failure != null) {
            rethrow(failure);
        }
    }

    private static Throwable combine(Throwable first, Throwable next) {
        if (first == null) {
            return next;
        }
        if (first != next) {
            first.addSuppressed(next);
        }
        return first;
    }

    private static void rethrow(Throwable failure) throws Exception {
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        if (failure instanceof Exception) {
            throw (Exception) failure;
        }
        throw new RuntimeException(failure);
    }

    private static final class Queued {
        final int id, bytes;
        final long pts, duration;

        Queued(int id, long pts, long duration, int bytes) {
            this.id = id;
            this.pts = pts;
            this.duration = duration;
            this.bytes = bytes;
        }
    }
}
