package club.heiqi.uilib.host.client.gl;

import club.heiqi.uilib.ui.scene.surface.HostSurfaceContent;

/** 注册资源归当前 consumer；仅在宿主 GL 线程、有深度/模板的透明目标中回放。
 * viewport 为完整像素尺寸，深度已清为 1 并启用 LEQUAL；投影由实现设置，输出使用预乘 alpha。
 * 共享围栏恢复 target、光栅、program/buffer 及 unit0/unit1/进入活动单元的纹理状态。
 * 固定管线矩阵、额外纹理单元、宿主虚拟化缓存与实现专有状态由实现恢复。 */
public interface GlHostSurfaceRenderer extends AutoCloseable {
    void render(HostSurfaceContent content, GlHostSurfaceTarget target);

    @Override default void close() {}
}
