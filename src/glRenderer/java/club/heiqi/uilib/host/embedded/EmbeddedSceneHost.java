package club.heiqi.uilib.host.embedded;

import java.util.function.IntSupplier;
import club.heiqi.uilib.host.client.font.FramebufferSceneRenderer;
import club.heiqi.uilib.ui.media.MediaService;
import club.heiqi.uilib.ui.scene.control.ThemeConfiguration;
import club.heiqi.uilib.ui.scene.control.ScrollConfiguration;
import club.heiqi.uilib.ui.scene.host.SceneHost;
import club.heiqi.uilib.ui.scene.paint.PaintPlan;
import club.heiqi.uilib.ui.scene.semantics.SceneSemanticSnapshot;
import club.heiqi.uilib.ui.scene.video.MediaViewPump;

/** 持有单页GPU consumer；应用配置及字体缓存由应用服务持有，页面借用至结束。 */
public final class EmbeddedSceneHost implements SceneHost, AutoCloseable {
    private final EmbeddedSceneServices services;
    private final IntSupplier width, height;
    private final FramebufferSceneRenderer renderer;
    private final MediaViewPump mediaViews;
    private volatile SceneSemanticSnapshot semanticSnapshot = SceneSemanticSnapshot.EMPTY;

    public EmbeddedSceneHost(EmbeddedSceneServices services, IntSupplier width, IntSupplier height, MediaService media) {
        this.services = java.util.Objects.requireNonNull(services, "services");
        this.width = java.util.Objects.requireNonNull(width, "width");
        this.height = java.util.Objects.requireNonNull(height, "height");
        renderer = new FramebufferSceneRenderer(services.fonts(), services.clientImages(), media, false);
        mediaViews = media == null ? null : new MediaViewPump();
    }
    /** 最新已发布不可变纯值，可由宿主桥跨线程读取。 */
    public SceneSemanticSnapshot semantics() { return semanticSnapshot; }
    @Override public void semanticsChanged(SceneSemanticSnapshot snapshot) { semanticSnapshot = snapshot; }
    @Override public int width() { return width.getAsInt(); }
    @Override public int height() { return height.getAsInt(); }
    @Override public long metricsRevision() { return services.fonts().fonts().generation(); }
    @Override public ThemeConfiguration themeConfiguration() { return services.themes(); }
    @Override public ScrollConfiguration scrollConfiguration() { return services.scroll(); }
    @Override public MediaViewPump mediaViews() { return mediaViews; }
    @Override public void prepareResources() {
        services.clientImages().prepareResources();
        if (mediaViews != null) mediaViews.prepareResources();
    }
    @Override public void replay(PaintPlan plan) { renderer.replay(plan, width(), height()); }
    public club.heiqi.uilib.host.client.gl.GlHostSurfaces hostSurfaces() {
        return renderer.hostSurfaces();
    }
    public void buildPage(club.heiqi.uilib.ui.scene.host.ScenePage page,
            club.heiqi.uilib.ui.scene.host.ScenePageContext context) {
        renderer.buildPage(page, context);
    }
    /** 调用方先关闭原ScenePageSession，接收移除发布，再释放本GPU consumer。 */
    @Override public void close() {
        semanticSnapshot = SceneSemanticSnapshot.EMPTY;
        Throwable failure = null;
        try { renderer.close(); } catch (RuntimeException | Error next) { failure = next; }
        try { if (mediaViews != null) mediaViews.close(); }
        catch (RuntimeException | Error next) { if (failure == null) failure = next; else if (next != failure) failure.addSuppressed(next); }
        if (failure instanceof Error) throw (Error) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
    }
}
