package club.heiqi.uilib.host.desktop;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL11.*;
import static club.heiqi.uilib.host.desktop.DesktopTestFrames.settle;
import static club.heiqi.uilib.host.desktop.DesktopTestInput.geometry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.Supplier;
import javax.imageio.ImageIO;
import club.heiqi.uilib.testing.TestApplication;
import club.heiqi.uilib.ui.scene.control.SceneScrollbar;
import club.heiqi.uilib.ui.scene.input.SceneEditEvent;
import club.heiqi.uilib.ui.scene.input.SceneNavigationEvent;
import club.heiqi.uilib.ui.scene.layout.Size;
import club.heiqi.uilib.ui.scene.node.SceneNode;

/** 可见桌面方向回归；原生回调注入与共同几何取证，运行须等待桌面可用。 */
public final class DesktopDirectionVerification extends TestApplication {
    private Path output;
    public static void main(String[] args) throws Exception { new DesktopDirectionVerification().run(args); }
    @Override protected void setup() throws Exception {
        output = Paths.get(arguments().length == 0 ? "direction-report" : arguments()[0]);
        Files.createDirectories(output);
    }
    @Override protected void runTests() throws Exception {
        scenario("文本端点、只读与组字优先于方向焦点", this::editingPriority);
        scenario("滚动条方向及端点消费保持当前焦点", this::scrollbarPriority);
        System.out.println("DIRECTION_DESKTOP visibleGLFW=true installedCallbacks=true osIme=false");
    }
    private Path config(String name) throws Exception {
        Path path = output.resolve(name + ".yaml"); Files.deleteIfExists(path); return path;
    }
    private DesktopTestInput input(DesktopWindow w) {
        require(glfwGetWindowAttrib(w.handle(), GLFW_VISIBLE) == GLFW_TRUE, "方向验收必须使用可见窗口");
        settle(w);
        DesktopTestInput input = new DesktopTestInput(w);
        // 自动路径通过本窗口的生产回调注入焦点恢复。
        input.focus.invoke(w.handle(), true); w.frame();
        return input;
    }
    private void editingPriority() throws Exception {
        DesktopCommandPage page = new DesktopCommandPage();
        try (DesktopWindow w = DesktopWindow.open(config("editor-priority"), page)) {
            DesktopTestInput in = input(w);
            try (DesktopTestInput.ScriptedCursor cursor = in.scriptedCursor()) {
                focus(w, page.field); w.domain.execute(() -> page.editing.select(0, 0));
                key(w, in, GLFW_KEY_LEFT);
                require(focused(w) == page.field && read(w, () -> page.editing.snapshot().get().caret) == 0,
                        "文本端点方向没有消费而转移焦点");
                w.domain.execute(() -> page.readOnly.set(true)); key(w, in, GLFW_KEY_RIGHT);
                require(focused(w) == page.field && read(w, () -> page.editing.snapshot().get().caret) == 1,
                        "只读字段方向未保留光标移动");
                w.page.edit(SceneEditEvent.composition("候选", true));
                w.page.navigation(SceneNavigationEvent.DOWN); w.frame();
                require(focused(w) == page.field, "中性方向越过旧组字联系");
                w.page.edit(SceneEditEvent.composition("", false)); w.frame();
                require(read(w, () -> page.actions.get()) == 0 && read(w, () -> page.submissions.get()) == 0,
                        "方向输入执行了应用动作或隐式提交");
                screenshot(w, "editor-priority");
            }
        }
    }
    private void scrollbarPriority() throws Exception {
        SceneNode[] viewport = {null}, bar = {null};
        try (DesktopWindow w = DesktopWindow.openWithServices(config("scrollbar-priority"), true, services -> ctx -> {
            viewport[0] = new SceneNode().size(Size.fill(1), Size.fixed(220)).scrollable(true).clip(true)
                    .add(new SceneNode().size(Size.fill(1), Size.fixed(900)).text("滚动条方向优先"));
            bar[0] = SceneScrollbar.create(ctx, viewport[0]).size(Size.fixed(12), Size.fixed(220));
            ctx.mountOwned(new SceneNode().size(Size.fill(1), Size.fill(1)).padding(30)
                    .add(new SceneNode().axis(SceneNode.Axis.ROW).size(Size.fixed(400), Size.fixed(220)).add(viewport[0]).add(bar[0])));
        })) {
            DesktopTestInput in = input(w);
            try (DesktopTestInput.ScriptedCursor cursor = in.scriptedCursor()) {
                focus(w, bar[0]); int before = geometry(w, viewport[0]).scrollOffset;
                key(w, in, GLFW_KEY_DOWN);
                require(focused(w) == bar[0] && geometry(w, viewport[0]).scrollOffset > before,
                        "滚动条方向未优先消费或被转成焦点导航");
                key(w, in, GLFW_KEY_END); int end = geometry(w, viewport[0]).scrollOffset;
                key(w, in, GLFW_KEY_DOWN);
                require(focused(w) == bar[0] && geometry(w, viewport[0]).scrollOffset == end,
                        "滚动条端点无变化时让渡了方向焦点");
                screenshot(w, "scrollbar-priority");
            }
        }
    }
    private static void focus(DesktopWindow w, SceneNode node) {
        w.domain.execute(() -> require(w.page.runtime().focusRouter().navigateTo(w.page.runtime().captureMount(node)), "测试前提无法聚焦正式目标"));
        w.frame(); require(focused(w) == node, "聚焦前提没有在当前几何生效");
    }
    private static <T> T read(DesktopWindow w, Supplier<T> action) {
        Object[] value = {null}; w.domain.execute(() -> value[0] = action.get());
        @SuppressWarnings("unchecked") T result = (T) value[0]; return result;
    }
    private static SceneNode focused(DesktopWindow w) { return read(w, () -> w.page.runtime().focusRouter().focused().get()); }
    private static void key(DesktopWindow w, DesktopTestInput in, int code) {
        in.key.invoke(w.handle(), code, 0, GLFW_PRESS, 0); in.key.invoke(w.handle(), code, 0, GLFW_RELEASE, 0); w.frame();
    }
    private void screenshot(DesktopWindow w, String name) throws Exception {
        settle(w); w.fonts.beginPresentation(1_000_002);
        try { w.replay(w.lastPlan); } finally { w.fonts.endPresentation(); }
        require(glGetError() == GL_NO_ERROR, "方向验收绘制出现GL错误");
        ImageIO.write(DesktopTestReadback.readBack(w), "png", output.resolve(name + ".png").toFile());
    }
}
