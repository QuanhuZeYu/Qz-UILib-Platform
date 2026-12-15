package club.heiqi.uilib.host.media;

import club.heiqi.uilib.ui.media.spi.MediaCancellation;
import club.heiqi.uilib.ui.media.spi.MediaAudioSinkFactory;
import club.heiqi.uilib.ui.media.spi.MediaDecoder;
import club.heiqi.uilib.ui.media.spi.MediaDecoderFactory;
import club.heiqi.uilib.ui.media.spi.MediaDecoderSource;

import club.heiqi.uilib.ui.media.MediaSource;


/** 显式选择随包媒体后端；只共享中性SPI，首次真实open才加载native。 */
public final class IsolatedMediaAdapters {
    private static MediaBindingRuntime runtime;
    private IsolatedMediaAdapters() {}
    private static synchronized MediaBindingRuntime runtime() {
        if(runtime==null) runtime=new MediaBindingRuntime();
        return runtime;
    }
    public static MediaDecoderFactory decoderFactory() {
        return new MediaDecoderFactory() {
            @Override public MediaDecoder open(MediaSource source,MediaCancellation cancellation) throws Exception {
                return runtime().decoderFactory().open(source,cancellation);
            }
            @Override public MediaDecoderSource openSource(MediaSource source,MediaCancellation lifetime) throws Exception {
                // 转交真实来源owner，持续持有稳定PTS锚点。
                return runtime().decoderFactory().openSource(source,lifetime);
            }
        };
    }
    public static MediaAudioSinkFactory audioSinkFactory() { return audioSinkFactory(null); }
    public static MediaAudioSinkFactory audioSinkFactory(final String deviceName) {
        return audioSinkFactory(deviceName, 1.0);
    }

    /** 每个输出代际固定设备和倍率。原速不创建滤镜，也不改变样本。 */
    public static MediaAudioSinkFactory audioSinkFactory(String deviceName, double tempo) {
        if (!Double.isFinite(tempo) || tempo < 0.5 || tempo > 2.0) {
            throw new IllegalArgumentException("保调倍率应在 0.5 到 2 之间");
        }
        return budget -> runtime().audioFactory(deviceName, tempo).open(budget);
    }

    /** 枚举可能首次加载原生库，调用方在后台按需刷新。 */
    public static String[] audioDevices() throws Exception {
        return runtime().audioDevices();
    }
    /** 从已有运行域读取资源快照，支持关闭会话后核对所属句柄。 */
    public static synchronized MediaNativeResources resources() {
        return runtime==null ? new MediaNativeResources(new long[12],0) : new MediaNativeResources(runtime.snapshot(),1);
    }
}
