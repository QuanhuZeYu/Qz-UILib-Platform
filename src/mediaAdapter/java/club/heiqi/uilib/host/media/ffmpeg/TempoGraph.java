package club.heiqi.uilib.host.media.ffmpeg;

import club.heiqi.uilib.ui.media.spi.MediaPcm;
import java.nio.ByteBuffer;
import org.bytedeco.ffmpeg.avfilter.AVFilter;
import org.bytedeco.ffmpeg.avfilter.AVFilterContext;
import org.bytedeco.ffmpeg.avfilter.AVFilterGraph;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import static club.heiqi.uilib.host.media.NativeMediaResourceTracker.*;
import static club.heiqi.uilib.host.media.ffmpeg.FfmpegDecoder.checkNative;
import static org.bytedeco.ffmpeg.global.avfilter.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

/** 单个输出代际的保调滤镜。只在输出线程按设备空位拉取，不在解码队列里改变时间轴。 */
final class TempoGraph implements AutoCloseable {
    private final int sampleRate, channels, stride;
    private final MediaPcm.Format format;
    private AVFilterGraph graph;
    private AVFilterContext input, output;
    private AVFrame frame;
    private long accepted;
    private boolean ending;

    TempoGraph(MediaPcm first, double tempo) {
        sampleRate = first.sampleRate;
        channels = first.channels;
        format = first.format;
        stride = channels * format.bytes;
        graph = avfilter_graph_alloc();
        if (graph == null || graph.isNull()) {
            throw new IllegalStateException("无法创建音频滤镜");
        }
        acquired(CONVERSION);
        try {
            graph.nb_threads(1);
            String type = format == MediaPcm.Format.FLOAT32 ? "flt" : "s16";
            String layout = channels == 1 ? "mono" : "stereo";
            input = filter("abuffer", "time_base=1/" + sampleRate + ":sample_rate=" + sampleRate
                    + ":sample_fmt=" + type + ":channel_layout=" + layout);
            AVFilterContext stretch = filter("atempo", "tempo=" + tempo);
            output = filter("abuffersink", null);
            checkNative(avfilter_link(input, 0, stretch, 0), "abuffer → atempo");
            checkNative(avfilter_link(stretch, 0, output, 0), "atempo → abuffersink");
            checkNative(avfilter_graph_config(graph, null), "avfilter_graph_config");
            frame = av_frame_alloc();
            if (frame == null || frame.isNull()) {
                throw new IllegalStateException("无法分配变速帧");
            }
            acquired(FRAME);
        } catch (Throwable error) {
            close();
            throw error;
        }
    }

    private AVFilterContext filter(String name, String options) {
        AVFilter filter = avfilter_get_by_name(name);
        if (filter == null || filter.isNull()) {
            throw new IllegalStateException("缺少音频滤镜：" + name);
        }
        AVFilterContext context = avfilter_graph_alloc_filter(graph, filter, name);
        if (context == null || context.isNull()) {
            throw new IllegalStateException("无法分配滤镜：" + name);
        }
        checkNative(avfilter_init_str(context, options), name);
        return context;
    }

    void push(MediaPcm pcm) {
        if (pcm.sampleRate != sampleRate || pcm.channels != channels || pcm.format != format || ending) {
            throw new IllegalStateException("变速期间的音轨格式或输入状态已改变");
        }
        int frames = pcm.bytes() / stride;
        frame.format(format == MediaPcm.Format.FLOAT32 ? AV_SAMPLE_FMT_FLT : AV_SAMPLE_FMT_S16);
        frame.sample_rate(sampleRate).nb_samples(frames).pts(accepted);
        av_channel_layout_default(frame.ch_layout(), channels);
        checkNative(av_frame_get_buffer(frame, 0), "av_frame_get_buffer");
        frame.data(0).capacity(pcm.bytes()).asByteBuffer().put(pcm.samples());
        checkNative(av_buffersrc_add_frame(input, frame), "av_buffersrc_add_frame");
        accepted += frames;
    }

    void finish() {
        if (!ending) {
            checkNative(av_buffersrc_close(input, accepted, 0), "av_buffersrc_close");
            ending = true;
        }
    }

    MediaPcm pull(long generation, long pts, int count) {
        int result = av_buffersink_get_samples(output, frame, count);
        if (result == AVERROR_EOF || result == -11 && !ending) {
            return null;
        }
        checkNative(result, "av_buffersink_get_samples");
        try {
            int length = Math.multiplyExact(frame.nb_samples(), stride);
            ByteBuffer data = frame.data(0).capacity(length).asByteBuffer();
            return new MediaPcm(generation, pts, sampleRate, channels, format, data);
        } finally {
            av_frame_unref(frame);
        }
    }

    @Override
    public void close() {
        try {
            if (frame != null && !frame.isNull()) {
                av_frame_free(frame);
                released(FRAME);
            }
        } finally {
            if (graph != null && !graph.isNull()) {
                avfilter_graph_free(graph);
                released(CONVERSION);
            }
        }
    }
}
