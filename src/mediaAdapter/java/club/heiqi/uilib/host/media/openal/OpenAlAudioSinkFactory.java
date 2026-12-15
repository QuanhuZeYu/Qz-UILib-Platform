package club.heiqi.uilib.host.media.openal;

import club.heiqi.uilib.ui.media.MediaBudget;
import club.heiqi.uilib.ui.media.spi.MediaAudioSink;
import club.heiqi.uilib.ui.media.spi.MediaAudioSinkFactory;
import java.util.List;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALUtil;
import org.lwjgl.openal.EnumerateAllExt;

/** 通过显式装配的 release LWJGL3/OpenAL Soft 打开独立音频设备。 */
public final class OpenAlAudioSinkFactory implements MediaAudioSinkFactory {
    private final String deviceName;

    public OpenAlAudioSinkFactory() {
        this(null);
    }

    public OpenAlAudioSinkFactory(String deviceName) {
        this.deviceName = deviceName;
    }

    /** 仅返回可原样传给 alcOpenDevice 的端点名；普通枚举在 OpenAL Soft 下仅返回默认别名。 */
    public static synchronized String[] devices() {
        if (!ALC10.alcIsExtensionPresent(0, "ALC_ENUMERATE_ALL_EXT")) {
            return new String[0];
        }
        List<String> names = ALUtil.getStringList(0, EnumerateAllExt.ALC_ALL_DEVICES_SPECIFIER);
        return names == null ? new String[0] : names.toArray(new String[0]);
    }

    @Override
    public MediaAudioSink open(MediaBudget budget) throws Exception {
        return new OpenAlAudioSink(deviceName, budget);
    }
}
