package club.heiqi.uilib.host.media.ffmpeg;

import club.heiqi.uilib.ui.media.MediaSource;
import club.heiqi.uilib.ui.media.spi.MediaCancellation;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVIOContext;
import org.bytedeco.ffmpeg.avformat.AVIOInterruptCB;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.javacpp.Pointer;
import static org.bytedeco.ffmpeg.global.avformat.*;
import static org.bytedeco.ffmpeg.global.avutil.*;
import static club.heiqi.uilib.host.media.NativeMediaResourceTracker.*;

/** 首次响应与清单刷新共用有界读取；非清单的首次响应继续交给解封装。 */
final class FfmpegInput implements AutoCloseable {
    private AVIOContext io;
    private byte[] playlist;

    FfmpegInput(MediaSource source, AVIOInterruptCB interrupt, MediaCancellation cancellation) throws IOException {
        this(source, interrupt, cancellation, false);
    }

    /** 刷新可发生在原解码器释放后，独立持有回调直到本次 AVIO 关闭。 */
    static byte[] refreshPlaylist(MediaSource source, MediaCancellation cancellation) throws IOException {
        cancellation.check();
        try (Owned<AVIOInterruptCB.Callback_Pointer> callback = new Owned<>(new AVIOInterruptCB.Callback_Pointer() {
            @Override public int call(Pointer opaque) {
                return cancellation.cancelled() ? 1 : 0;
            }
        }, CALLBACK);
             Owned<AVIOInterruptCB> interrupt = new Owned<>(new AVIOInterruptCB(), BUFFER)) {
            interrupt.value.callback(callback.value);
            try (FfmpegInput input = new FfmpegInput(source, interrupt.value, cancellation, true)) {
                return input.playlist();
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IllegalStateException | IOException failure) {
            throw new IOException("HLS manifest " + failure.getMessage() + " source=" + source.uri, failure);
        }
    }

    private static final class Owned<T extends Pointer> implements AutoCloseable {
        final T value;
        final int kind;

        Owned(T value, int kind) {
            this.value = value;
            this.kind = kind;
            acquired(kind);
        }

        @Override public void close() {
            value.close();
            released(kind);
        }
    }

    private FfmpegInput(MediaSource source, AVIOInterruptCB interrupt, MediaCancellation cancellation,
                        boolean refresh) throws IOException {
        AVDictionary options = new AVDictionary(null);
        try {
            FfmpegDecoder.configureOptions(source, 0, options);
            if (refresh) {
                // 保留刷新请求的 5 秒超时与普通 GET，不额外探测 Range。
                FfmpegDecoder.checkNative(av_dict_set(options, "rw_timeout", "5000000", 0), "rw_timeout");
                FfmpegDecoder.checkNative(av_dict_set(options, "timeout", "5000000", 0), "timeout");
                FfmpegDecoder.checkNative(av_dict_set(options, "seekable", "0", 0), "seekable");
            }
            io = new AVIOContext(null);
            int opened=avio_open2(io, source.uri.toString(), AVIO_FLAG_READ, interrupt, options);
            if(!io.isNull())acquired(AVIO);
            cancellation.check();
            if (opened < 0) FfmpegDecoder.checkNative(opened, httpFailureStage(opened));
            byte[] prefix = new byte[7];
            int count = avio_read(io, prefix, prefix.length);
            cancellation.check();
            if (count < 0 && count != AVERROR_EOF) FfmpegDecoder.checkNative(count, "avio_read prefix");
            if (count == prefix.length && Arrays.equals(prefix, new byte[] {'#','E','X','T','M','3','U'})) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                bytes.write(prefix, 0, count);
                byte[] chunk = new byte[4096];
                for (;;) {
                    cancellation.check();
                    int read = avio_read_partial(io, chunk, chunk.length);
                    cancellation.check();
                    if (read == AVERROR_EOF || read == 0) break;
                    FfmpegDecoder.checkNative(read, "avio_read playlist");
                    if (bytes.size() + read > HlsSourceContext.MAX_BYTES) throw new IOException("HLS列表字节超过预算");
                    bytes.write(chunk, 0, read);
                }
                playlist = bytes.toByteArray();
                close();
            } else if (refresh) {
                throw new IOException("HLS刷新响应不是有效的播放列表");
            } else {
                // 前缀保留在AVIO原缓冲内；回卷buf_ptr后由demuxer继续消费完整首包。
                if (avio_seek(io, 0, 0) != 0) throw new IOException("首次媒体输入不能回卷已读前缀");
            }
        } catch (RuntimeException | Error | IOException failure) {
            try { close(); } catch (Throwable next) { if (next != failure) failure.addSuppressed(next); }
            throw failure;
        } finally { av_dict_free(options); }
    }

    private static String httpFailureStage(int error) {
        if (error == AVERROR_HTTP_BAD_REQUEST) return "HTTP 400 avio_open2";
        if (error == AVERROR_HTTP_UNAUTHORIZED) return "HTTP 401 avio_open2";
        if (error == AVERROR_HTTP_FORBIDDEN) return "HTTP 403 avio_open2";
        if (error == AVERROR_HTTP_NOT_FOUND) return "HTTP 404 avio_open2";
        if (error == AVERROR_HTTP_OTHER_4XX) return "HTTP 4xx avio_open2";
        if (error == AVERROR_HTTP_SERVER_ERROR) return "HTTP 5xx avio_open2";
        return "avio_open2";
    }

    byte[] playlist() { return playlist; }
    void attach(AVFormatContext context) {
        context.pb(io); context.flags(context.flags() | AVFormatContext.AVFMT_FLAG_CUSTOM_IO);
    }
    @Override public void close() {
        if (io == null) return;
        AVIOContext owned = io; io = null;
        if (!owned.isNull()) {
            int result = avio_closep(owned); released(AVIO);
            FfmpegDecoder.checkNative(result, "avio_closep");
        }
    }
}
