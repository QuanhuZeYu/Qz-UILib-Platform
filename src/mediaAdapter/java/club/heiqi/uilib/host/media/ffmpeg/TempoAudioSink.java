package club.heiqi.uilib.host.media.ffmpeg;

import club.heiqi.uilib.ui.media.MediaAudioOutput;
import club.heiqi.uilib.ui.media.MediaBudget;
import club.heiqi.uilib.ui.media.spi.MediaAudioPosition;
import club.heiqi.uilib.ui.media.spi.MediaAudioSink;
import club.heiqi.uilib.ui.media.spi.MediaAudioSinkFactory;
import club.heiqi.uilib.ui.media.spi.MediaPcm;

/** 设备时钟始于零，媒体时钟始于首帧的源 PTS。变速只作用于二者之间的跨度。 */
public final class TempoAudioSink implements MediaAudioSink {
    public static final class Factory implements MediaAudioSinkFactory {
        private final MediaAudioSinkFactory output;
        private final double tempo;

        public Factory(MediaAudioSinkFactory output, double tempo) {
            this.output = output;
            this.tempo = tempo;
        }

        @Override
        public MediaAudioSink open(MediaBudget budget) throws Exception {
            return new TempoAudioSink(output.open(budget), budget, tempo);
        }
    }

    private final MediaAudioSink device;
    private final MediaBudget budget;
    private final double tempo;
    private long generation, origin, sourceEnd, outputFrames;
    private int sampleRate, stride, packetFrames;
    private TempoGraph graph;
    private MediaPcm submitted, pending;
    private boolean finished;

    private TempoAudioSink(MediaAudioSink device, MediaBudget budget, double tempo) {
        this.device = device;
        this.budget = budget;
        this.tempo = tempo;
    }

    @Override
    public void reset(long generation, long positionNanos) throws Exception {
        releaseGraph();
        this.generation = generation;
        origin = positionNanos;
        sourceEnd = positionNanos;
        outputFrames = 0;
        finished = false;
        device.reset(generation, 0);
    }

    private void initialize(MediaPcm block) {
        origin = block.presentationNanos;
        sampleRate = block.sampleRate;
        stride = block.channels * block.format.bytes;
        // 限定每次向设备提交的时长，慢速放大或滤镜排尾也不需要突破设备预算。
        long frames = Math.min(budget.deviceBytes / stride,
                Math.min(20_000_000L, budget.deviceNanos) * sampleRate / 1_000_000_000L);
        if (frames == 0) {
            throw new IllegalArgumentException("变速帧超过设备预算");
        }
        packetFrames = Math.toIntExact(frames);
        graph = new TempoGraph(block, tempo);
    }

    @Override
    public boolean queue(MediaPcm block) throws Exception {
        if (block.generation != generation || finished) {
            throw new IllegalStateException("变速帧已失效");
        }
        if (graph == null) {
            initialize(block);
        }
        // 背压后 Core 会再次提交同一个队首；滤镜只接收一次，最多留一个未入设备的输出包。
        if (submitted == null) {
            graph.push(block);
            submitted = block;
            sourceEnd = block.presentationNanos + block.durationNanos;
        } else if (submitted != block) {
            throw new IllegalStateException("设备仍在处理前一帧");
        }
        if (!drain()) {
            return false;
        }
        submitted = null;
        return true;
    }

    private boolean drain() throws Exception {
        for (;;) {
            if (pending == null) {
                long pts = Math.round(outputFrames * 1_000_000_000.0 / sampleRate);
                pending = graph.pull(generation, pts, packetFrames);
                if (pending == null) {
                    return true;
                }
            }
            if (!device.queue(pending)) {
                return false;
            }
            outputFrames += pending.bytes() / stride;
            pending = null;
        }
    }

    @Override
    public boolean finish() throws Exception {
        if (graph != null) {
            graph.finish();
            if (!drain()) {
                return false;
            }
        }
        finished = device.finish();
        return finished;
    }

    @Override
    public MediaAudioPosition position() throws Exception {
        MediaAudioPosition sample = device.position();
        long end = finished ? sourceEnd : mediaTime(sample.queuedEndNanos);
        boolean drained = sample.queuedBuffers == 0 && sample.positionNanos >= sample.queuedEndNanos;
        long position = drained ? end : mediaTime(sample.positionNanos);
        return new MediaAudioPosition(position, sample.sampledNanos, Math.round(sample.outputLatencyNanos * tempo),
                sample.queuedBytes, sample.queuedNanos, end, sample.queuedBuffers, sample.playing, tempo);
    }

    private long mediaTime(long elapsed) {
        return Math.min(sourceEnd, origin + Math.round(elapsed * tempo));
    }

    @Override
    public void playing(boolean playing) throws Exception {
        device.playing(playing);
    }

    @Override
    public void gain(double value) throws Exception {
        device.gain(value);
    }

    @Override
    public MediaAudioOutput output() {
        return device.output();
    }

    @Override
    public String deviceDescription() {
        return device.deviceDescription();
    }

    private void releaseGraph() {
        submitted = null;
        pending = null;
        if (graph != null) {
            graph.close();
            graph = null;
        }
    }

    @Override
    public void close() throws Exception {
        try {
            releaseGraph();
        } finally {
            device.close();
        }
    }
}
