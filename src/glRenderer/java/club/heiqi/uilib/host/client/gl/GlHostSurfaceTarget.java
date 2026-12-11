package club.heiqi.uilib.host.client.gl;

import club.heiqi.uilib.ui.scene.geometry.SceneTransform;
import club.heiqi.uilib.ui.scene.layout.LayoutBox;

/** 完整内容盒对应独立 viewport；最终变换、形状裁剪与 opacity 由原 quad 回放统一处理。 */
public final class GlHostSurfaceTarget {
    /** 原命令局部布局 frame 中的完整分配。 */
    public final LayoutBox box;
    public final int pixelWidth, pixelHeight;
    public final double scale;
    /** 内容左上原点 (0,0) 到页面的映射；像素 viewport 原点同样从零开始。 */
    public final SceneTransform toPage;

    GlHostSurfaceTarget(LayoutBox box, SceneTransform transform) {
        this.box = box;
        toPage = transform.multiply(SceneTransform.translation(box.x, box.y));
        scale = transform.maximumScale();
        pixelWidth = pixels(box.width, scale);
        pixelHeight = pixels(box.height, scale);
    }

    private static int pixels(int size, double scale) {
        double pixels = Math.ceil(size * scale);
        if (!Double.isFinite(pixels) || pixels > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("宿主内容像素尺寸超出范围");
        }
        return (int) pixels;
    }
}
