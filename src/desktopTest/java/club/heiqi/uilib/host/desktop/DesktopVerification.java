package club.heiqi.uilib.host.desktop;

import org.lwjgl.glfw.GLFWCursorPosCallback;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL11.*;
import static club.heiqi.uilib.host.desktop.DesktopTestFrames.*;
import static club.heiqi.uilib.host.desktop.DesktopTestInput.geometry;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;
import club.heiqi.uilib.host.client.font.FramebufferSceneRenderer;
import club.heiqi.uilib.ui.config.ConfigDocument;
import club.heiqi.uilib.ui.config.ConfigKey;
import club.heiqi.uilib.ui.config.ConfigSchema;
import club.heiqi.uilib.ui.scene.host.ScenePageSession;
import club.heiqi.uilib.ui.reactive.Signal;
import club.heiqi.uilib.ui.scene.control.SceneButton;
import club.heiqi.uilib.ui.scene.control.SceneTheme;
import club.heiqi.uilib.ui.scene.control.ScrollConfiguration;
import club.heiqi.uilib.ui.scene.control.ThemeConfiguration;
import club.heiqi.uilib.ui.scene.control.ThemeMode;
import club.heiqi.uilib.ui.scene.layout.LayoutBox;
import club.heiqi.uilib.ui.scene.layout.SceneGeometryView;
import club.heiqi.uilib.ui.scene.layout.Size;
import club.heiqi.uilib.ui.scene.node.SceneNode;
import club.heiqi.uilib.ui.scene.semantics.SceneSemanticId;
import club.heiqi.uilib.ui.scene.semantics.SceneSemanticRequest;
import club.heiqi.uilib.ui.scene.semantics.SceneSemanticSnapshot;
import club.heiqi.uilib.ui.scene.semantics.SceneSemantics;
import club.heiqi.uilib.ui.scene.paint.PaintCommand;
import club.heiqi.uilib.ui.scene.paint.PaintPlan;
import club.heiqi.uilib.ui.scene.paint.PaintPlanBuilder;
import club.heiqi.uilib.ui.scene.text.font.FontResources;
import club.heiqi.uilib.ui.scene.text.font.glyph.AsyncGlyphRasterizer;

/** 只在desktopTest产物中的有限真实窗口验收；注入已安装回调，原生resize单独取证。 */
public final class DesktopVerification {
    private static final StringBuilder evidence = new StringBuilder();
    private DesktopVerification() {}
    private static void awaitFontGeneration(DesktopWindow window, long previous) {
        driveUntil(window, () -> window.fonts.fonts().generation() != previous,
                "字体资源未完成发布，仍为代际 " + previous);
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void pass(String message) {
        evidence.append("PASS ").append(message).append('\n');
        System.out.println("PASS " + message);
    }

    public static void main(String[] args) throws Exception {
        Path output = args.length == 0 ? Paths.get("build/desktop/report") : Paths.get(args[0]);
        Files.createDirectories(output);
        Path config = output.resolve("desktop.yaml");
        Files.deleteIfExists(config);
        DesktopWindow window = null;
        Throwable primary = null;
        try {
            DesktopVerificationPage[] fixture = new DesktopVerificationPage[1];
            window = DesktopWindow.openWithServices(config, services -> fixture[0] =
                    new DesktopVerificationPage(services.configuration(), services::reloadConfiguration));
            final DesktopWindow w = window;
            DesktopTestInput input = new DesktopTestInput(w);
            DesktopVerificationPage view = fixture[0];
            require(view.configuration == w.configuration && view.domain == w.domain, "fixture未借用同域真实配置会话");
            ScenePageSession session = w.page;
            AsyncGlyphRasterizer rasterizer = w.fonts.rasterizer();
            evidence.append("GL vendor=").append(glGetString(GL_VENDOR))
                .append(" renderer=").append(glGetString(GL_RENDERER))
                .append(" version=").append(glGetString(GL_VERSION)).append('\n');
            require(glfwGetWindowAttrib(w.handle(), GLFW_VISIBLE) == GLFW_TRUE, "窗口不可见");
            frames(w, 24);
            pass("visible real GLFW window, native OpenGL, 24 production frames");
            w.domain.execute(() -> {
                require(w.configuration.get(ThemeConfiguration.KEY) == ThemeMode.LIGHT, "新配置主题不是默认浅色");
                require(view.root.background() == SceneTheme.light().panel, "旧示例字段压过全局默认浅色");
            });
            settle(w);
            BufferedImage initial = capture(w, w.lastPlan);
            ImageIO.write(initial, "png", output.resolve("initial.png").toFile());
            PaintPlan titlePlan = titlePlan(w, DesktopWindowConfiguration.DEFAULT.text);
            BufferedImage glyphs = capture(w, titlePlan);
            int glyphPixels = nonBlack(glyphs);
            require(glyphPixels > 0, "标题字形没有真实GL像素");
            ImageIO.write(glyphs, "png", output.resolve("glyphs.png").toFile());
            pass("TEXT-only GL readback glyphPixels=" + glyphPixels);

            input.enqueue(geometry(w, view.button));
            frames(w, 2);
            w.domain.execute(() -> require(view.counter.get() == 1, "按钮未写入业务signal"));
            pass("installed mouse callback DOWN/UP -> counter signal=1");
            input.enqueue(geometry(w, view.field));
            input.key.invoke(w.handle(), GLFW_KEY_A, 0, GLFW_PRESS, GLFW_MOD_CONTROL);
            input.character.invoke(w.handle(), 'A');
            input.character.invoke(w.handle(), 0x1F600);
            input.key.invoke(w.handle(), GLFW_KEY_SPACE, 0, GLFW_PRESS, 0);
            input.character.invoke(w.handle(), ' ');
            input.character.invoke(w.handle(), 'Z');
            String edited = "A" + new String(Character.toChars(0x1F600)) + " Z";
            frames(w, 2);
            w.domain.execute(() -> require(edited.equals(view.editing.text().get()), "Unicode/空格提交重复或遗漏，actual=" + view.editing.text().get() + ", expected=" + edited));
            input.key.invoke(w.handle(), GLFW_KEY_A, 0, GLFW_PRESS, GLFW_MOD_CONTROL);
            input.key.invoke(w.handle(), GLFW_KEY_C, 0, GLFW_PRESS, GLFW_MOD_CONTROL);
            frames(w, 2);
            require(edited.equals(glfwGetClipboardString(w.handle())), "真实GLFW剪贴板copy失败");
            input.key.invoke(w.handle(), GLFW_KEY_X, 0, GLFW_PRESS, GLFW_MOD_CONTROL);
            frames(w, 2);
            w.domain.execute(() -> require(view.editing.text().get().isEmpty(), "剪切未清空已选草稿"));
            input.key.invoke(w.handle(), GLFW_KEY_V, 0, GLFW_PRESS, GLFW_MOD_CONTROL);
            input.key.invoke(w.handle(), GLFW_KEY_ENTER, 0, GLFW_PRESS, 0);
            frames(w, 2);
            w.domain.execute(() -> require(edited.equals(view.editing.text().get()), "剪切粘贴未恢复文本"));
            pass("installed key/char callbacks -> supplementary Unicode, single space, native clipboard cut/paste/confirm");

            verifyScroll(w, input, view.scroll, ScrollConfiguration.KEY.defaultValue());
            int oldWidth = w.width();
            int callbackCount = w.resizeCallbacks;
            glfwSetWindowSize(w.handle(), oldWidth == 640 ? 720 : 640, 480);
            driveUntil(w, () -> w.width() != oldWidth && w.resizeCallbacks > callbackCount,
                    "GLFW 缩放未进入宿主，初始宽度=" + oldWidth);
            require(geometry(w, view.root).box.width == w.width(), "布局与新framebuffer尺寸不一致");
            require(w.page == session && view.builds == 1, "resize重建了页面");
            pass("native GLFW resize callback -> framebuffer=" + w.width() + "x" + w.height() + ", page builds=1");

            verifyReload(w, input, view, config, prepareFileFont(output, args), edited);

            input.focus.invoke(w.handle(), false);
            frames(w, 2);
            w.domain.execute(() -> require(w.page.runtime().focusRouter().focused().get() == null, "窗口失焦未清理核心焦点"));
            // 同批依序结算DOWN、失焦与文字，保留原事件顺序。
            input.moveTo(view.field);
            input.mouse.invoke(w.handle(), 0, GLFW_PRESS, 0);
            input.focus.invoke(w.handle(), false);
            input.character.invoke(w.handle(), 'Q');
            frames(w, 2);
            w.domain.execute(() -> {
                require(w.page.runtime().focusRouter().focused().get() == null, "同批DOWN在失焦后重新取得焦点");
                require(edited.equals(view.editing.text().get()), "失焦后的文字进入旧字段");
            });
            pass("installed focus callback queued after DOWN and before TEXT -> focus cleared, draft unchanged");
            input.focus.invoke(w.handle(), true);
            input.mouse.invoke(w.handle(), 0, GLFW_RELEASE, 0);
            input.enqueue(geometry(w, view.field));
            input.key.invoke(w.handle(), GLFW_KEY_END, 0, GLFW_PRESS, 0);
            input.character.invoke(w.handle(), '!');
            input.focus.invoke(w.handle(), false);
            frames(w, 2);
            w.domain.execute(() -> {
                require((edited + "!").equals(view.editing.text().get()), "失焦前采集的文字被丢弃");
                require(w.page.runtime().focusRouter().focused().get() == null, "TEXT后失焦仍残留焦点");
            });
            pass("installed TEXT before focus loss -> committed draft preserved in collection order");
            input.focus.invoke(w.handle(), true);
            input.enqueue(geometry(w, view.field));
            input.key.invoke(w.handle(), GLFW_KEY_END, 0, GLFW_PRESS, 0);
            input.character.invoke(w.handle(), '?');
            frames(w, 2);
            w.domain.execute(() -> require((edited + "!?").equals(view.editing.text().get()), "恢复后新手势无法编辑"));
            pass("focus gain confirms physical release -> new gesture can edit again");
            SceneSemanticRequest closedSemanticRequest = verifySemantics(w, view);
            require(rasterizer.workerFailure() == null && rasterizer.failures().isEmpty(), "字体worker存在未报告失败");
            input.close.invoke(w.handle());
            require(w.shouldClose(), "native close callback未结束窗口循环");
            w.close();
            require(session.ended() && w.handle() == 0 && rasterizer.stats().terminated, "页面/窗口/font native worker未完整关闭");
            CompletableFuture<SceneSemanticRequest.Result> closedSemantic = w.semantic(closedSemanticRequest);
            require(w.semantics().entries.isEmpty() && closedSemantic.isDone() && closedSemantic.join() == SceneSemanticRequest.Result.CLOSED,
                    "已关闭窗口仍暴露旧语义或接受动作");
            pass("installed close callback -> page ended, subscriptions/GPU released, native worker terminated, GLFW destroyed");
            window = null;
            customPageFirstClick(output.resolve("custom-page.yaml"));
            pageInitializationFailure(output.resolve("failed-page.yaml"));
            evidence.append("input provenance: key/char/mouse/scroll/focus/close are deterministic installed-callback injection; resize is actual GLFW native event. No manual interaction or IME preedit claimed.\n");
            Files.write(output.resolve("result.txt"), evidence.toString().getBytes(StandardCharsets.UTF_8));
            System.out.println("PASS DesktopVerification completed; no resident process");
        } catch (Throwable failure) {
            primary = failure;
            evidence.append("FAIL ").append(failure).append('\n');
            Files.write(output.resolve("result.txt"), evidence.toString().getBytes(StandardCharsets.UTF_8));
            throw failure;
        } finally {
            if (window != null) {
                try { window.close(); }
                catch (Throwable cleanup) {
                    if (primary == null) throw cleanup;
                    if (primary != cleanup) primary.addSuppressed(cleanup);
                }
            }
        }
    }

    private static void verifyScroll(DesktopWindow window, DesktopTestInput input, SceneNode scroll, int step) {
        SceneGeometryView.Entry before = geometry(window, scroll);
        int direction = before.scrollMaximum - before.scrollOffset >= step ? 1 : -1;
        int expected = before.scrollOffset + direction * step;
        require(expected >= 0 && expected <= before.scrollMaximum,
                "滚动区域无法观察完整步长：最大偏移=" + before.scrollMaximum + "，步长=" + step);
        input.moveTo(scroll);
        input.scroll.invoke(window.handle(), 0, -direction);
        frames(window, 1);
        int actual = geometry(window, scroll).scrollOffset;
        require(actual == expected, "滚轮步长未生效：起点=" + before.scrollOffset
                + "，期望偏移=" + expected + "，实际=" + actual);
        pass("滚轮回调经原页面结算：步长=" + step + "，偏移=" + actual);
    }

    private static Path prepareFileFont(Path output, String[] args) throws IOException {
        Path directory = Files.createDirectories(output.resolve("fonts"));
        Path selected = directory.resolve("selected.ttf").toAbsolutePath().normalize();
        if (args.length > 1) {
            Files.copy(Paths.get(args[1]), selected, StandardCopyOption.REPLACE_EXISTING);
        } else {
            // 从正式制品提取真实字体，再走用户文件候选路径，避免依赖机器上安装的字体。
            try (InputStream stream = FontResources.class.getResourceAsStream("/" + FontResources.UI_PATH)) {
                require(stream != null, "缺少随包界面字体：" + FontResources.UI_PATH);
                Files.copy(stream, selected, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return selected;
    }

    private static void verifyReload(DesktopWindow w, DesktopTestInput input, DesktopVerificationPage view,
            Path config, Path selectedFont, String edited) throws IOException {
        ScenePageSession session = w.page;
        long oldGeneration = w.fonts.fonts().generation();
        // 只借用真实声明，外部文档独立读写，Ctrl+R 前不能改变窗口会话。
        ConfigSchema[] schema = new ConfigSchema[1];
        w.domain.execute(() -> schema[0] = w.configuration.schema());
        ConfigDocument document = ConfigDocument.read(schema[0], config);
        int originalStep = document.get(ScrollConfiguration.KEY);
        int newStep = originalStep == 17 ? 23 : 17;
        DesktopWindowConfiguration.WindowProfile profile =
                new DesktopWindowConfiguration.WindowProfile("Desktop reloaded", "Reloaded title 中文", false, 26);
        Map<ConfigKey<?>, Object> changes = new LinkedHashMap<>();
        changes.put(DesktopWindowConfiguration.PROFILE, profile);
        changes.put(ThemeConfiguration.KEY, ThemeMode.DARK);
        changes.put(ScrollConfiguration.KEY, newStep);
        changes.put(w.fontCandidates, Collections.singletonList("file:" + selectedFont));
        document.withAll(changes).write(config);
        require(w.title().equals(document.get(DesktopWindowConfiguration.PROFILE).title), "外部写盘直接改变了窗口标题");
        verifyScroll(w, input, view.scroll, originalStep);
        input.key.invoke(w.handle(), GLFW_KEY_R, 0, GLFW_PRESS, GLFW_MOD_CONTROL);
        awaitFontGeneration(w, oldGeneration);
        require(profile.title.equals(w.title()), "Ctrl+R 未更新窗口标题");
        settle(w);
        verifyScroll(w, input, view.scroll, newStep);
        PaintPlan title = titlePlan(w, profile.text);
        boolean selected = title.commands().stream().flatMap(command -> command.text.lines().stream())
                .flatMap(line -> line.glyphs().stream())
                .anyMatch(glyph -> glyph.glyphId != 0 && selectedFont.toString().equals(glyph.source.origin));
        require(selected, "标题没有使用选择的文件字体：" + selectedFont);
        Path output = config.getParent();
        ImageIO.write(capture(w, w.lastPlan), "png", output.resolve("reloaded.png").toFile());
        BufferedImage glyphs = capture(w, title);
        require(nonBlack(glyphs) > 0, "文件候选没有真实文字像素");
        ImageIO.write(glyphs, "png", output.resolve("file-glyphs.png").toFile());
        w.domain.execute(() -> {
            require(view.title.style().size == profile.fontSize, "配置字号未进入标准控件");
            require(view.root.background() == SceneTheme.dark().panel, "全局深色未生效或被旧示例字段覆盖");
            require(view.counter.get() == 1 && edited.equals(view.editing.text().get()), "重载丢失业务或编辑状态");
        });
        require(w.page == session && view.builds == 1, "配置重载重建页面");
        pass("外部写盘后由 Ctrl+R 更新标题、字号、主题、滚动和实际字形来源，原页面和草稿保留");

        byte[] saved = Files.readAllBytes(config);
        w.domain.execute(() -> w.configuration.set(ThemeConfiguration.KEY, ThemeMode.LIGHT));
        frames(w, 2);
        w.domain.execute(() -> require(view.root.background() == SceneTheme.light().panel
                && view.title.style().size == profile.fontSize, "浅色更新未自动呈现或字号丢失"));
        w.domain.execute(() -> w.configuration.set(ThemeConfiguration.KEY, ThemeMode.DARK));
        frames(w, 2);
        w.domain.execute(() -> require(view.root.background() == SceneTheme.dark().panel
                && view.counter.get() == 1, "深色更新未自动呈现或业务状态丢失"));
        require(w.page == session && view.builds == 1, "主题更新重建页面");
        require(Arrays.equals(saved, Files.readAllBytes(config)), "内存主题发布隐式写盘");
        pass("主题切换保留字号和业务状态，未隐式写盘");

        long reloadedGeneration = w.fonts.fonts().generation();
        input.enqueue(geometry(w, view.reloadButton));
        awaitFontGeneration(w, reloadedGeneration);
        pass("重载按钮再次刷新字体来源");
    }

    private static SceneSemanticSnapshot.Entry semanticTarget(SceneSemanticSnapshot snapshot, LayoutBox box,
            SceneSemantics.Action action) {
        SceneSemanticSnapshot.Entry found = null;
        for (SceneSemanticSnapshot.Entry entry : snapshot.entries) {
            if (!entry.actions.contains(action) || entry.box == null || entry.offscreen) continue;
            if (!entry.box.contains(box.x + box.width / 2, box.y + box.height / 2)) continue;
            require(found == null, "目标区域中出现多个可执行动作：" + action);
            found = entry;
        }
        require(found != null, "目标控件未提供语义动作：" + action);
        return found;
    }

    private static SceneSemanticRequest verifySemantics(DesktopWindow w, DesktopVerificationPage view) {
        SceneSemanticSnapshot before = CompletableFuture.supplyAsync(w::semantics).join();
        require(!before.entries.isEmpty(), "桌面宿主未发布可跨线程读取的语义快照");
        SceneSemanticSnapshot.Entry field = semanticTarget(before, DesktopTestInput.hit(geometry(w, view.field)),
                SceneSemantics.Action.SET_TEXT);
        SceneSemanticId button = semanticTarget(before, DesktopTestInput.hit(geometry(w, view.button)),
                SceneSemantics.Action.ACTIVATE).id;
        CompletableFuture<SceneSemanticRequest.Result> focus = CompletableFuture.supplyAsync(() ->
                w.semantic(SceneSemanticRequest.of(field.id, SceneSemantics.Action.FOCUS))).join();
        CompletableFuture<SceneSemanticRequest.Result> text = w.semantic(SceneSemanticRequest.text(field.id, "语义桌面草稿"));
        CompletableFuture<SceneSemanticRequest.Result> activate = w.semantic(
                SceneSemanticRequest.of(button, SceneSemantics.Action.ACTIVATE), (result, failure) -> {
                    require(result == SceneSemanticRequest.Result.APPLIED && failure == null, "桌面语义回调未报告真实执行结果");
                    w.domain.execute(() -> require(view.counter.get() == 2, "桌面语义完成早于原按钮业务动作"));
                });
        require(!focus.isDone() && !text.isDone() && !activate.isDone(), "桌面语义入队即被误报完成");
        frames(w, 1);
        require(focus.isDone() && text.isDone() && activate.isDone(), "桌面语义结果在帧结算后仍悬挂");
        require(focus.join() == SceneSemanticRequest.Result.APPLIED && text.join() == SceneSemanticRequest.Result.APPLIED
                && activate.join() == SceneSemanticRequest.Result.APPLIED, "桌面原会话未完成语义定向动作");
        require(field.id.equals(w.semantics().focused) && "语义桌面草稿".equals(w.semantics().get(field.id).values.value)
                && !"语义桌面草稿".equals(before.get(field.id).values.value), "新快照未同步原焦点/草稿或旧快照被改写");
        pass("semantic snapshot cross-thread read -> original session FOCUS/SET_TEXT/ACTIVATE futures settled, prior snapshot immutable");
        return SceneSemanticRequest.of(field.id, SceneSemantics.Action.FOCUS);
    }
    private static void pageInitializationFailure(Path config) throws Exception {
        IllegalStateException sentinel = new IllegalStateException("desktop-page-build-sentinel");
        try (DesktopWindow failed = DesktopWindow.open(config, ctx -> { throw sentinel; })) {
            Throwable observed = null;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (observed == null && System.nanoTime() < deadline) {
                try { failed.frame(); } catch (RuntimeException | Error failure) { observed = failure; }
            }
            require(observed == sentinel, "页面装配失败未从正常frame抛出同一个原异常");
            System.out.println("DESKTOP_INIT_FAILURE sameFrameError=true readyDone=" + failed.ready().isDone());
            require(failed.ready().isCompletedExceptionally(), "页面装配失败后ready仍悬挂");
            require(failed.ready().handle((ignored, failure) -> failure).getNow(null) == sentinel,
                    "ready未保留页面装配的同一个原异常");
            pass("public ScenePage build failure -> same frame error and ready exceptional completion, owner cleanup preserved");
        }
    }
    private static void customPageFirstClick(Path config) throws Exception {
        @SuppressWarnings("unchecked") final Signal<Integer>[] clicks = new Signal[1];
        final SceneNode[] target = new SceneNode[1];
        final int[] position = new int[2];
        try (DesktopWindow custom = DesktopWindow.open(config, ctx -> {
            clicks[0] = ctx.domain().signal(0);
            target[0] = SceneButton.create(ctx, () -> "Business page", ctx.domain().signal(SceneTheme.dark()),
                    () -> clicks[0].set(clicks[0].get() + 1)).size(Size.fill(1), Size.fill(1));
            SceneNode space = new SceneNode().size(Size.fill(1), Size.fill(1));
            SceneNode root = new SceneNode().size(Size.fill(1), Size.fill(1)).padding(16);

            // 未聚焦时 GLFW 会忽略设置光标请求。移动测试窗口而非用户鼠标，让旧采样落在按钮以外。
            long window = glfwGetCurrentContext();
            int[] width = new int[1], height = new int[1];
            int[] left = new int[1], top = new int[1];
            double[] x = new double[1], y = new double[1];
            glfwGetWindowSize(window, width, height);
            glfwGetWindowPos(window, left, top);
            glfwGetCursorPos(window, x, y);
            boolean bottom = y[0] < height[0] / 2.0;
            if (bottom) {
                root.add(space).add(target[0]);
            } else {
                root.add(target[0]).add(space);
            }
            ctx.mount(root);
            int row = bottom ? 3 : 1;
            glfwSetWindowPos(window, left[0] + (int) x[0] - width[0] / 2,
                    top[0] + (int) y[0] - row * height[0] / 4);
            glfwGetCursorPos(window, x, y);
            int[] fw = new int[1], fh = new int[1];
            glfwGetFramebufferSize(window, fw, fh);
            position[0] = (int) Math.floor(x[0] * fw[0] / width[0]);
            position[1] = (int) Math.floor(y[0] * fh[0] / height[0]);
        })) {
            // 窗口移动产生的原生 MOVE 不得替代 ready 前的光标快照。
            GLFWCursorPosCallback callback = glfwSetCursorPosCallback(custom.handle(), null);
            try {
                ready(custom);
            } finally {
                glfwSetCursorPosCallback(custom.handle(), callback);
            }
            LayoutBox box = DesktopTestInput.hit(geometry(custom, target[0]));
            require(box.contains(position[0], position[1]), "首击前提未满足：原生光标=" + position[0] + ","
                    + position[1] + "，按钮=" + box.x + "," + box.y + " " + box.width + "x" + box.height);
            DesktopTestInput input = new DesktopTestInput(custom);
            input.mouse.invoke(custom.handle(), GLFW_MOUSE_BUTTON_LEFT, GLFW_PRESS, 0);
            input.mouse.invoke(custom.handle(), GLFW_MOUSE_BUTTON_LEFT, GLFW_RELEASE, 0);
            frames(custom, 1);
            custom.domain.execute(() -> require(clicks[0].get() == 1,
                    "无 MOVE 首击应由就绪时的原生光标快照命中按钮，实际次数=" + clicks[0].get()));
            pass("重新开窗：无 MOVE 首击命中，原生采样=" + position[0] + "," + position[1]);
        }
    }
    private static PaintPlan titlePlan(DesktopWindow w, String title) {
        PaintPlanBuilder builder = new PaintPlanBuilder();
        int count = 0;
        for (PaintCommand command : w.lastPlan.commands()) {
            if (command.kind == PaintCommand.Kind.TEXT && title.equals(command.text.originalText)) {
                require(command.text.lines().stream().flatMap(l -> l.glyphs().stream()).anyMatch(g -> g.glyphId != 0), "标题没有正式非空字形");
                builder.add(command);
                count++;
            }
        }
        require(count > 0, "PaintPlan没有标题文字");
        return builder.build();
    }
    private static BufferedImage capture(DesktopWindow w, PaintPlan plan) {
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        w.fonts.beginPresentation(1000000);
        try (FramebufferSceneRenderer renderer = new FramebufferSceneRenderer(w.fonts)) {
            renderer.replay(plan, w.width(), w.height());
        } finally { w.fonts.endPresentation(); }
        return DesktopTestReadback.readBack(w);
    }
    private static int nonBlack(BufferedImage image) {
        int pixels = 0;
        for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++)
            if ((image.getRGB(x, y) & 0xFFFFFF) != 0) pixels++;
        return pixels;
    }

}
