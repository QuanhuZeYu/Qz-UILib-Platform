package club.heiqi.uilib.host.client.gl;

import club.heiqi.uilib.ui.scene.host.ScenePage;
import club.heiqi.uilib.ui.scene.host.ScenePageContext;

/** 显式借用当前页面 consumer 的宿主内容注册入口；注册 handle 通过 page.own 归页面。 */
@FunctionalInterface
public interface GlHostSurfacePage extends ScenePage {
    void build(ScenePageContext page, GlHostSurfaces surfaces);

    @Override default void build(ScenePageContext page) {
        throw new IllegalStateException("宿主未提供当前页面的 GL surface 注册入口");
    }
}
