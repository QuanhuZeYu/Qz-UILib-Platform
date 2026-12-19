package club.heiqi.uilib.host.client.gl;

import static club.heiqi.uilib.host.client.gl.GlTokens.*;

import club.heiqi.uilib.host.client.font.context.FontRenderContext;
import club.heiqi.uilib.ui.render.batch.OrderedQuadBatch.Quad;
import club.heiqi.uilib.ui.render.batch.OrderedQuadBatch.State;
import club.heiqi.uilib.ui.render.batch.OrderedQuadCollector;
import club.heiqi.uilib.ui.scene.geometry.SceneClipRegion;
import club.heiqi.uilib.ui.scene.geometry.SceneMesh;
import club.heiqi.uilib.ui.scene.geometry.SceneTransform;
import club.heiqi.uilib.ui.scene.layout.LayoutBox;
import club.heiqi.uilib.ui.scene.paint.PaintCommand;
import club.heiqi.uilib.ui.scene.paint.PaintPlan;
import club.heiqi.uilib.ui.scene.text.TextLayout;
import club.heiqi.uilib.ui.scene.text.font.FontTextService;
import club.heiqi.uilib.ui.scene.text.font.glyph.AsyncGlyphRasterizer;
import club.heiqi.uilib.ui.scene.text.font.glyph.GlyphKey;
import club.heiqi.uilib.ui.scene.text.font.nativefont.InkBounds;

import java.util.LinkedHashSet;
import java.util.Objects;

/**
 * 回放不可变PaintPlan：调用方先prepare上传资源，再以固定MVP/depth/pass replay，最后关闭Prepared。
 * command.box/clip与glyph定位属于局部分配，经command.transform映到页面；
 * prepare.viewport使用左上原点的原生framebuffer像素，UI重载MVP直接将framebuffer XY映到clip。
 * FontRenderContext重载接受caller XY，保留P/MV/viewport/FBO与齐次w；
 * caller clip参与几何裁剪，framebuffer裁剪使用context outer scissor。
 * CPU与atlas由宿主持有，可跨renderer复用；本类仅拥有自己的quad backend。
 */
public final class GlPaintPlanRenderer implements AutoCloseable {
    private final GlProgramProvider programs;
    private final AsyncGlyphRasterizer cpu;
    private final GlGlyphAtlas atlas;
    private final GlQuadRenderer quads;
    private final SceneMultisampling samples;
    private final int capacity, maxDemand;
    private final GlImageResources images;
    private final GlApi gl;
    private final GlVideoResources videos;
    public final GlHostSurfaces hostSurfaces;
    private Prepared replaying;
    private boolean allowReordering;
    private Preparation pendingPreparation;
    private static final int FACTS_ENTRIES = 256, FACTS_GLYPHS = 8192;
    private final java.util.LinkedHashMap<CommandKey, CommandFacts> commandFactsMemo;
    private AutoCloseable fontInvalidation;
    private int memoGlyphs;
    private boolean closed;
    private long resourceEpoch;
    private long clippedGlyphs, demandOverflow, blankGlyphs, drawnGlyphs;
    // 同包场景通过可见性计算次数核对重复准备的工作量。
    long visibilityChecks;

    public GlPaintPlanRenderer(
            GlApi gl,
            AsyncGlyphRasterizer cpu,
            GlGlyphAtlas atlas,
            int quadCapacity,
            int maxDemand,
            GlProgramProvider programs) {
        this(gl, cpu, atlas, quadCapacity, maxDemand, programs, null);
    }

    public GlPaintPlanRenderer(
            GlApi gl,
            AsyncGlyphRasterizer cpu,
            GlGlyphAtlas atlas,
            int quadCapacity,
            int maxDemand,
            GlProgramProvider programs,
            GlImageResources images) {
        this(gl, cpu, atlas, quadCapacity, maxDemand, programs, images, null);
    }

    public GlPaintPlanRenderer(GlApi gl, AsyncGlyphRasterizer cpu, GlGlyphAtlas atlas, int quadCapacity,
            int maxDemand, GlProgramProvider programs, GlImageResources images, GlVideoResources videos) {
        this(gl, cpu, atlas, quadCapacity, maxDemand, programs, images, videos, null);
    }

    /** 字体owner装配失效来源，按原生命周期先关闭renderer再关闭fonts；close可重复调用。
     * 旧独立入口没有该来源，只在单次Preparation内复用。 */
    public GlPaintPlanRenderer(GlApi gl, AsyncGlyphRasterizer cpu, GlGlyphAtlas atlas, int quadCapacity,
            int maxDemand, GlProgramProvider programs, GlImageResources images, GlVideoResources videos,
            FontTextService fonts) {
        commandFactsMemo = fonts == null ? null : new java.util.LinkedHashMap<>(32, 0.75f, true);
        this.images = images;
        this.videos = videos;
        this.gl = Objects.requireNonNull(gl, "gl");
        samples = new SceneMultisampling(gl);
        hostSurfaces = new GlHostSurfaces(gl, images);
        this.programs = Objects.requireNonNull(programs, "programs");
        if (maxDemand < 1) throw new IllegalArgumentException("无效需求预算");
        this.cpu = Objects.requireNonNull(cpu, "cpu");
        this.atlas = Objects.requireNonNull(atlas, "atlas");
        capacity = quadCapacity;
        this.maxDemand = maxDemand;
        quads =
                new GlQuadRenderer(
                        gl,
                        quadCapacity,
                        (resource, generation) -> {
                            if (resource == GlHostItemCapture.RESOURCE)
                                return images.resolveHostCapture(generation);
                            if (resource >= 0) return atlas.resolve(resource, generation);
                            if (replaying == null) throw new IllegalStateException("纹理引用没有所属回放");
                            return replaying.resolveTexture(resource, generation);
                        },
                        programs);
        try {
            fontInvalidation = fonts == null ? null : fonts.onInvalidated(this::clearCommandFacts);
        } catch (RuntimeException | Error failure) {
            try { quads.close(); } catch (Throwable next) { if (next != failure) failure.addSuppressed(next); }
            throw failure;
        }
    }

    /** 只影响后续Prepared；活动scope及宿主委托恢复保留创建时的策略。 */
    public void allowBatchReordering(boolean enabled) {
        allowReordering = enabled;
    }

    public long clippedGlyphs() {
        return clippedGlyphs;
    }

    public long demandOverflow() {
        return demandOverflow;
    }

    public long blankGlyphs() {
        return blankGlyphs;
    }

    public long drawnGlyphs() {
        return drawnGlyphs;
    }

    public GlQuadRenderer.Counters counters() {
        return quads.counters();
    }

    /** 可见需求与后续资源准备交接同一批事实；只保留一次待消费的需求准备。 */
    public java.util.Set<GlyphKey> collectVisibleDemand(PaintPlan plan, LayoutBox viewport) {
        return collectVisibleDemand(new Preparation(Objects.requireNonNull(plan, "plan"),
                Objects.requireNonNull(viewport, "viewport"), null));
    }

    /** 按caller空间和本次不可变context收集world需求，复用身份包含原生状态。 */
    public java.util.Set<GlyphKey> collectVisibleDemand(PaintPlan plan, FontRenderContext context) {
        Objects.requireNonNull(context, "context");
        return collectVisibleDemand(new Preparation(Objects.requireNonNull(plan, "plan"),
                GlFontVisibility.viewport(context), context));
    }
    private java.util.Set<GlyphKey> collectVisibleDemand(Preparation preparation) {
        pendingPreparation = preparation;
        if (preparation.commands.size() == 1) {
            PaintCommand only = preparation.commands.get(0);
            if (only.kind != PaintCommand.Kind.TEXT) return java.util.Collections.emptySet();
            CommandFacts facts = preparation.command(only);
            if (facts.visibleDemand.size() <= maxDemand) {
                clippedGlyphs += facts.clipped;
                return facts.visibleDemand;
            }
        }
        LinkedHashSet<GlyphKey> demand = new LinkedHashSet<>();
        for (PaintCommand command : preparation.commands) {
            if (command.kind != PaintCommand.Kind.TEXT) continue;
            CommandFacts facts = preparation.command(command);
            clippedGlyphs += facts.clipped;
            if (facts.visibleDemand.size() <= maxDemand - demand.size()) demand.addAll(facts.visibleDemand);
            else {
                // 可能拒绝时仍逐occurrence计数，已接纳key的重复出现不算overflow。
                for (GlyphKey key : facts.visibleKeys)
                    if (demand.size() < maxDemand || demand.contains(key)) demand.add(key);
                    else demandOverflow++;
            }
        }
        return java.util.Collections.unmodifiableSet(demand);
    }

    /** 按owner在同一epoch裁决的资源key与剩余预算准备当前consumer。 */
    public Prepared prepareDemandContext(
            PaintPlan plan,
            FontRenderContext context,
            GlGlyphAtlas.UploadBudget budget,
            java.util.Collection<GlyphKey> admitted,
            Runnable onClose) {
        Objects.requireNonNull(context, "context");
        return prepareDemandView(
                plan,
                GlFontVisibility.viewport(context),
                budget,
                admitted,
                false,
                onClose,
                resolveSamplingView(context),
                context);
    }

    public GlGlyphAtlas.SamplingView resolveSamplingView(FontRenderContext context) {
        return !programs.preview(context)
                ? GlGlyphAtlas.SamplingView.PREMULT_RGBA
                : GlGlyphAtlas.SamplingView.STRAIGHT_RGBA;
    }

    public Prepared prepare(PaintPlan plan, LayoutBox viewport, GlGlyphAtlas.UploadBudget budget) {
        return prepareDemand(
                plan, viewport, budget, collectVisibleDemand(plan, viewport), true, null);
    }

    /** 按共享owner裁决的epoch需求与剩余预算准备资源；onClose归还owner生命周期。 */
    public Prepared prepareDemand(
            PaintPlan plan,
            LayoutBox viewport,
            GlGlyphAtlas.UploadBudget budget,
            java.util.Collection<GlyphKey> demand,
            boolean retainPending,
            Runnable onClose) {
        return prepareDemandView(
                plan,
                viewport,
                budget,
                demand,
                retainPending,
                onClose,
                GlGlyphAtlas.SamplingView.PREMULT_RGBA,
                null);
    }

    private Prepared prepareDemandView(
            PaintPlan plan,
            LayoutBox viewport,
            GlGlyphAtlas.UploadBudget budget,
            java.util.Collection<GlyphKey> demand,
            boolean retainPending,
            Runnable onClose,
            GlGlyphAtlas.SamplingView view,
            FontRenderContext visibilityContext) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(viewport, "viewport");
        Preparation preparation = pendingPreparation;
        pendingPreparation = null;
        if (preparation == null || !preparation.matches(plan, viewport, visibilityContext))
            preparation = new Preparation(plan, viewport, visibilityContext);
        hostSurfaces.beginFrame();
        GlGlyphAtlas.Frame frame = null;
        GlImageResources.Frame imageFrame = null;
        GlVideoResources.Frame videoFrame = null;
        try {
            frame = atlas.beginFrameLayers(preparation.glyphLayers(demand), !retainPending, view, preparation.needsSolid);
            frame.prepare(cpu, budget, retainPending);
            frame.freeze();
            if (images != null) imageFrame = images.prepare(plan);
            else
                for (PaintCommand command : preparation.commands)
                    if (command.kind == PaintCommand.Kind.IMAGE)
                        throw new IllegalStateException("缺少图像GL宿主服务");
            if (videos != null) videoFrame = videos.prepare(plan, viewport);
            else for (PaintCommand command : preparation.commands)
                if (command.kind == PaintCommand.Kind.VIDEO) throw new IllegalStateException("缺少视频GL宿主服务");
            return new Prepared(preparation, frame, imageFrame, videoFrame, onClose);
        } catch (RuntimeException | Error failure) {
            AutoCloseable[] acquired = {videoFrame, imageFrame, frame, hostSurfaces::endFrame};
            for (AutoCloseable resource : acquired) if (resource != null) try { resource.close(); }
                catch (Throwable next) { if (next != failure) failure.addSuppressed(next); }
            throw failure;
        }
    }

    private static LayoutBox clip(LayoutBox requested, LayoutBox viewport) {
        if (requested == null) return viewport;
        long left = Math.max((long) requested.x, viewport.x),
                top = Math.max((long) requested.y, viewport.y);
        long right =
                Math.min((long) requested.x + requested.width, (long) viewport.x + viewport.width);
        long bottom =
                Math.min(
                        (long) requested.y + requested.height, (long) viewport.y + viewport.height);
        return new LayoutBox(
                (int) left,
                (int) top,
                (int) Math.max(0, right - left),
                (int) Math.max(0, bottom - top));
    }

    /** 每个Preparation捕获并散列一次可见性数值源，供多条命令共享。 */
    private static final class VisibilitySource {
        private final int[] values;
        private final int hash;
        VisibilitySource(FontRenderContext context, LayoutBox viewport) {
            values = new int[30];
            float[] mvp = context.projection.mvp();
            for (int i = 0; i < 16; i++) values[i] = Float.floatToRawIntBits(mvp[i]);
            System.arraycopy(context.projection.viewport(), 0, values, 16, 4);
            values[20] = context.scissorEnabled ? 1 : 0;
            System.arraycopy(context.scissor(), 0, values, 21, 4);
            values[25] = context.sourceFramebufferHeight;
            values[26] = viewport.x; values[27] = viewport.y;
            values[28] = viewport.width; values[29] = viewport.height;
            hash = java.util.Arrays.hashCode(values);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof VisibilitySource
                    && java.util.Arrays.equals(values, ((VisibilitySource) other).values);
        }
    }
    private static final class CommandKey {
        private final TextLayout layout;
        private final LayoutBox box, clip;
        private final VisibilitySource source;
        private final int hash;
        CommandKey(PaintCommand command, VisibilitySource source) {
            layout = command.text; box = command.box; clip = command.clip; this.source = source;
            hash = boxHash(boxHash(31 * System.identityHashCode(layout) + source.hashCode(), box), clip);
        }
        private static int boxHash(int hash, LayoutBox box) {
            if (box == null) return 31 * hash;
            hash = 31 * hash + 1;
            hash = 31 * hash + box.x; hash = 31 * hash + box.y;
            hash = 31 * hash + box.width; return 31 * hash + box.height;
        }
        private static boolean sameBox(LayoutBox a, LayoutBox b) {
            return a == b || a != null && b != null && a.x == b.x && a.y == b.y
                    && a.width == b.width && a.height == b.height;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof CommandKey)) return false;
            CommandKey key = (CommandKey) other;
            return layout == key.layout && sameBox(box, key.box) && sameBox(clip, key.clip)
                    && source.equals(key.source);
        }
    }
    private void remember(CommandKey key, CommandFacts facts) {
        // visibleKeys按glyph出现次数计预算，使长布局受同一上限约束。
        long weight = facts.visibleKeys.size() + facts.clipped;
        if (weight > FACTS_GLYPHS) return;
        java.util.Iterator<CommandFacts> oldest = commandFactsMemo.values().iterator();
        while (commandFactsMemo.size() >= FACTS_ENTRIES || memoGlyphs > FACTS_GLYPHS - weight) {
            CommandFacts retired = oldest.next();
            memoGlyphs -= (int) (retired.visibleKeys.size() + retired.clipped);
            oldest.remove();
        }
        commandFactsMemo.put(key, facts);
        memoGlyphs += (int) weight;
    }
    private void clearCommandFacts() {
        pendingPreparation = null;
        if (commandFactsMemo != null) commandFactsMemo.clear();
        memoGlyphs = 0;
        // 已有Prepared持续持有原不可变facts，换代与逐出后仍使用冻结资源和几何。
    }

    /** 协调一次collect→prepare→replay；跨帧memo另存独立CPU事实。 */
    private final class Preparation {
        final PaintPlan plan;
        final LayoutBox viewport;
        final FontRenderContext context;
        private GlFontVisibility.Query visibility;
        private VisibilitySource source;
        final java.util.List<java.util.List<PaintCommand>> layers;
        final java.util.List<PaintCommand> commands;
        final java.util.Map<PaintCommand, CommandFacts> facts;
        final SceneClipRegion viewportClip;
        boolean needsSolid;
        boolean needsCoverage;

        Preparation(PaintPlan plan, LayoutBox viewport, FontRenderContext context) {
            if (closed) throw new IllegalStateException("renderer已关闭");
            this.plan = plan; this.viewport = viewport; this.context = context;
            viewportClip = context == null ? SceneClipRegion.rectangle(viewport) : SceneClipRegion.UNBOUNDED;
            layers = plan.resourceLayers();
            // 单资源层复用只读快照，多层保持资源优先序。
            if (layers.isEmpty()) commands = java.util.Collections.emptyList();
            else if (layers.size() == 1) commands = layers.get(0);
            else {
                java.util.List<PaintCommand> collected = new java.util.ArrayList<>(plan.commands().size());
                for (java.util.List<PaintCommand> layer : layers) collected.addAll(layer);
                commands = collected;
            }
            facts = new java.util.IdentityHashMap<>(commands.size());
            for (PaintCommand command : commands) {
                if (!needsCoverage && (command.kind == PaintCommand.Kind.PATH || command.kind == PaintCommand.Kind.LINE
                        || (!command.shapeClip.unbounded() && !command.shapeClip.rectangular())
                        || !command.transform.identity())) {
                    needsCoverage = true;
                }
                if (command.kind == PaintCommand.Kind.RECT || command.kind == PaintCommand.Kind.LINE
                        || command.kind == PaintCommand.Kind.PATH || command.kind == PaintCommand.Kind.IMAGE) needsSolid = true;
                if (command.text != null) for (TextLayout.Line line : command.text.lines())
                    if (!line.decorations().isEmpty()) needsSolid = true;
                if (!plainRectangle(command)) command(command);
            }
        }
        // 圆角的一行覆盖片共用矩形裁剪，不必为每片建立字形与形状准备记录。
        boolean plainRectangle(PaintCommand command) {
            return context == null && command.kind == PaintCommand.Kind.RECT
                    && command.transform.identity() && command.shapeClip.unbounded();
        }
        boolean matches(PaintPlan plan, LayoutBox viewport, FontRenderContext context) {
            return this.plan == plan && this.context == context
                    && club.heiqi.uilib.ui.scene.layout.SceneGeometryView.sameBox(this.viewport, viewport);
        }
        private GlFontVisibility.Query visibility() {
            if (visibility == null) visibility = new GlFontVisibility.Query(context);
            return visibility;
        }
        CommandFacts command(PaintCommand command) {
            CommandFacts known = facts.get(command);
            if (known != null) return known;
            CommandKey key = null;
            if (commandFactsMemo != null && context != null && command.kind == PaintCommand.Kind.TEXT
                    && command.text != null && !command.sceneGeometry && command.transform.identity()
                    && command.shapeClip.unbounded()) {
                if (source == null) source = new VisibilitySource(context, viewport);
                key = new CommandKey(command, source);
                known = commandFactsMemo.get(key);
            }
            if (known == null) {
                known = new CommandFacts(this, command);
                if (key != null) remember(key, known);
            }
            facts.put(command, known);
            return known;
        }
        /** 按首次可见层分配owner已admit的key，隐藏命令让出主层优先级。 */
        java.util.List<java.util.Collection<GlyphKey>> glyphLayers(java.util.Collection<GlyphKey> admitted) {
            java.util.LinkedHashSet<GlyphKey> remaining = new java.util.LinkedHashSet<>(admitted);
            java.util.List<java.util.Collection<GlyphKey>> result = new java.util.ArrayList<>();
            for (java.util.List<PaintCommand> commands : layers) {
                java.util.List<GlyphKey> layer = new java.util.ArrayList<>();
                for (PaintCommand command : commands) {
                    if (command.kind != PaintCommand.Kind.TEXT) continue;
                    CommandFacts facts = command(command);
                    if (facts.visible.empty()) continue;
                    for (GlyphKey key : facts.visibleDemand) if (remaining.remove(key)) layer.add(key);
                }
                if (!layer.isEmpty()) result.add(layer);
            }
            if (!remaining.isEmpty()) result.add(remaining);
            return result;
        }
    }
    private final class CommandFacts {
        final SceneClipRegion clip, visible;
        final java.util.Map<TextLayout.Glyph, GlyphKey> glyphs;
        final java.util.List<GlyphKey> visibleKeys;
        // 唯一需求保持首次出现顺序；visibleKeys仍逐occurrence承担memo预算和拒绝计数。
        private final java.util.Set<GlyphKey> visibleDemand;
        private TextQuads textQuads;
        final boolean plainText;
        final double textX, textY;
        final long clipped;
        CommandFacts(Preparation preparation, PaintCommand command) {
            SceneClipRegion effective = command.effectiveClip().intersect(preparation.viewportClip);
            visible = command.kind == PaintCommand.Kind.HOST_SURFACE
                    ? effective.intersect(SceneClipRegion.rectangle(command.box).transformed(command.transform)) : effective;
            SceneClipRegion drawClip = preparation.context == null ? effective : command.shapeClip;
            if (preparation.context != null
                    && (command.sceneGeometry || !command.transform.identity() || !command.shapeClip.unbounded())
                    && !visible.unbounded()) drawClip = SceneClipRegion.of(visible.mesh());
            clip = drawClip;
            int glyphCount = 0;
            boolean plain = true;
            boolean align = command.kind == PaintCommand.Kind.TEXT && preparation.context == null
                    && !command.transform.identity()
                    && command.transform.b == 0 && command.transform.c == 0;
            if (command.kind == PaintCommand.Kind.TEXT && command.text != null
                    && (preparation.context != null || !visible.empty()))
                for (TextLayout.Line line : command.text.lines()) {
                    glyphCount = Math.addExact(glyphCount, line.glyphs().size());
                    if (!line.decorations().isEmpty()) plain = false;
                    for (TextLayout.Glyph glyph : line.glyphs()) {
                        if (glyph.xExtension != null) plain = false;
                        if (align && (glyph.paintClip.known || glyph.rasterToLayout != 1 || glyph.color)) align = false;
                    }
                }
            plainText = plain;
            if (glyphCount == 0) {
                textX = 0;
                textY = 0;
                glyphs = java.util.Collections.emptyMap();
                visibleKeys = java.util.Collections.emptyList();
                visibleDemand = java.util.Collections.emptySet();
                clipped = 0;
                return;
            }
            if (align && plain) {
                SceneTransform transform = command.transform;
                textX = command.box.x + pixelOffset(transform.a, transform.tx, command.box.x, command.text.width);
                textY = command.box.y + pixelOffset(transform.d, transform.ty, command.box.y, command.text.height);
            } else {
                textX = command.box.x;
                textY = command.box.y;
            }
            java.util.Map<TextLayout.Glyph, GlyphKey> glyphs = new java.util.IdentityHashMap<>(glyphCount);
            java.util.List<GlyphKey> visibleKeys = new java.util.ArrayList<>(glyphCount);
            long clipped = 0;
            if (command.kind == PaintCommand.Kind.TEXT && command.text != null
                    && (preparation.context != null || !visible.empty())) {
                LayoutBox rectangularClip = preparation.context == null ? clip(command.clip, preparation.viewport) : null;
                for (TextLayout.Line line : command.text.lines()) for (TextLayout.Glyph glyph : line.glyphs()) {
                    if (!glyphs.containsKey(glyph)) {
                        visibilityChecks++;
                        boolean shown = preparation.context == null
                                ? visible(command, glyph, rectangularClip, visible, textX, textY)
                                : preparation.visibility().visible(command, glyph, visible);
                        glyphs.put(glyph, shown ? GlyphKey.of(glyph) : null);
                    }
                    GlyphKey key = glyphs.get(glyph);
                    if (key == null) clipped++;
                    else visibleKeys.add(key);
                }
            }
            this.glyphs = java.util.Collections.unmodifiableMap(glyphs);
            this.visibleKeys = java.util.Collections.unmodifiableList(visibleKeys);
            this.visibleDemand = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(visibleKeys));
            this.clipped = clipped;
        }
    }

    // 在接近原生分辨率时整段共用同一位移，避免平移后的字形再次跨像素混合。
    // 缩放在这段文字两端产生的相对偏移达到一像素时，完全沿用连续坐标。
    private static double pixelOffset(double scale, double translation, int start, int span) {
        double drift = Math.abs(scale - 1) * span;
        if (span < 2 || drift >= 1) return 0;
        double phase = translation + (scale - 1) * (start + span * .5);
        return (Math.floor(phase + .5) - phase) * (1 - drift) / scale;
    }

    private static boolean visible(PaintCommand command, TextLayout.Glyph glyph, LayoutBox clip, SceneClipRegion region,
            double textX, double textY) {
        InkBounds bounds = glyph.inkBounds;
        if (!bounds.known) {
            return true;
        }
        double x = textX + glyph.x;
        double y = textY + glyph.y;
        boolean shown;
        if (command.transform.identity() && command.shapeClip.unbounded())
            shown = x + bounds.left < (long) clip.x + clip.width && x + bounds.right > clip.x
                    && y + bounds.top < (long) clip.y + clip.height && y + bounds.bottom > clip.y;
        else {
            shown = region.intersects(SceneMesh.rectangle(x + bounds.left, y + bounds.top,
                    bounds.right - bounds.left, bounds.bottom - bounds.top).transformed(command.transform));
        }
        return shown;
    }

    /** 缓存已就绪普通文字的独立值载荷；Frame、Resident与租约归当前Prepared。
     * 原CommandFacts的条目/字形预算和字体失效负责释放；publish或淘汰后重建UV。 */
    private static final class TextQuads {
        final long version, evictions;
        final GlGlyphAtlas.SamplingView view;
        final int color;
        final java.util.List<State> states = new java.util.ArrayList<>();
        final java.util.List<Quad> quads = new java.util.ArrayList<>();
        TextQuads(GlGlyphAtlas.Stats atlas, GlGlyphAtlas.SamplingView view, int color) {
            version = atlas.version; evictions = atlas.evictedGroups;
            this.view = view; this.color = color;
        }
        boolean matches(GlGlyphAtlas.Stats atlas, GlGlyphAtlas.SamplingView view, int color) {
            return version == atlas.version && evictions == atlas.evictedGroups
                    && this.view == view && this.color == color;
        }
    }

    public final class Prepared implements AutoCloseable {
        public final PaintPlan plan;
        public final LayoutBox viewport;
        private final Preparation preparation;
        private final boolean allowReordering;
        private final GlGlyphAtlas.Frame frame;
        private boolean closed;
        private Replay active;
        private final Runnable onClose;
        private final GlImageResources.Frame imageFrame;
        private final GlVideoResources.Frame videoFrame;
        private final long textureEpoch = ++resourceEpoch;
        private final java.util.Map<Long, TextureRef> textureRefs = new java.util.HashMap<>();
        private final java.util.Map<Long, Long> imageRefs = new java.util.HashMap<>();
        private final java.util.Map<club.heiqi.uilib.ui.media.MediaFrameKey, Long> videoRefs = new java.util.HashMap<>();

        private Prepared(
                Preparation preparation,
                GlGlyphAtlas.Frame frame,
                GlImageResources.Frame imageFrame,
                GlVideoResources.Frame videoFrame,
                Runnable onClose) {
            this.preparation = preparation;
            this.allowReordering = GlPaintPlanRenderer.this.allowReordering;
            this.plan = preparation.plan;
            this.viewport = preparation.viewport;
            this.frame = frame;
            this.imageFrame = imageFrame;
            this.videoFrame = videoFrame;
            this.onClose = onClose;
            if (textureEpoch <= 0) throw new IllegalStateException("绘制资源代际耗尽");
            // 本Prepared为image/video分配独立ref，分别映射图像identity与视频帧key。
            for (PaintCommand command : preparation.commands) {
                if (command.kind == PaintCommand.Kind.IMAGE && imageFrame != null && imageFrame.ready(command.image.content.identity)
                        && command.image.content.kind != club.heiqi.uilib.ui.scene.image.ImageContent.Kind.HOST_ITEM
                        && !imageRefs.containsKey(command.image.content.identity)) {
                    long ref = -(textureRefs.size() + 1L);
                    imageRefs.put(command.image.content.identity, ref);
                    textureRefs.put(ref, new TextureRef(command.image.content.identity, null));
                } else if (command.kind == PaintCommand.Kind.VIDEO && videoFrame != null
                        && videoFrame.ready(command.video.frame.key) && !videoRefs.containsKey(command.video.frame.key)) {
                    long ref = -(textureRefs.size() + 1L);
                    videoRefs.put(command.video.frame.key, ref);
                    textureRefs.put(ref, new TextureRef(0, command.video.frame.key));
                }
            }
        }

        private GlQuadRenderer.Texture resolveTexture(long resource, long generation) {
            check();
            TextureRef ref = textureRefs.get(resource);
            if (ref == null || generation != textureEpoch) throw new IllegalArgumentException("失效呈现纹理引用");
            return ref.video == null ? images.resolve(-ref.image, ref.image) : videoFrame.resolve(ref.video);
        }

        /** 宿主在成功实际 flush 后取得有界票据；其租约保留到交换或明确提交边界。 */
        public java.util.List<GlVideoResources.Submission> takeVideoSubmissions() {
            check();
            if (active != null) throw new IllegalStateException("先结束回放再交接提交票据");
            return videoFrame == null ? java.util.Collections.emptyList() : videoFrame.takeSubmissions();
        }

        public GlGlyphAtlas.Resident resident(TextLayout.Glyph glyph) {
            check();
            return frame.lookup(GlyphKey.of(glyph));
        }

        public int demandCount() {
            check();
            return frame.demand().size();
        }

        public int readyCount() {
            check();
            int n = 0;
            for (GlyphKey key : frame.demand()) if (frame.lookup(key) != null) n++;
            return n;
        }

        private void check() {
            if (closed) throw new IllegalStateException("prepared 已关闭");
        }

        public Replay begin(float[] mvp, int framebufferHeight, boolean depthEnabled) {
            check();
            if (active != null) throw new IllegalStateException("回放范围重入");
            Replay replay = new Replay(this, mvp.clone(), framebufferHeight, depthEnabled);
            active = replay;
            return replay;
        }

        public Replay begin(FontRenderContext context) {
            check();
            if (active != null) throw new IllegalStateException("回放范围重入");
            Replay replay = new Replay(this, Objects.requireNonNull(context, "context"));
            active = replay;
            return replay;
        }

        public void render(FontRenderContext context) {
            try (Replay replay = begin(context)) {
                for (PaintCommand command : plan.commands()) replay.draw(command);
            }
        }

        public void render(float[] mvp, int framebufferHeight, boolean depthEnabled) {
            check();
            if (preparation.needsCoverage && !depthEnabled && preparation.context == null) {
                samples.render(framebufferHeight, () -> drawPlan(mvp, framebufferHeight, false));
            } else {
                drawPlan(mvp, framebufferHeight, depthEnabled);
            }
        }

        private void drawPlan(float[] mvp, int framebufferHeight, boolean depthEnabled) {
            try (Replay replay = begin(mvp, framebufferHeight, depthEnabled)) {
                for (PaintCommand command : plan.commands()) replay.draw(command);
            }
        }

        @Override
        public void close() {
            if (closed) return;
            if (active != null) throw new IllegalStateException("先结束回放");
            closed = true;
            Throwable failure = null;
            AutoCloseable[] acquired = {videoFrame, imageFrame, frame};
            for (AutoCloseable resource : acquired) if (resource != null) try { resource.close(); }
                catch (Throwable next) { if (failure == null) failure = next; else if (next != failure) failure.addSuppressed(next); }
            textureRefs.clear(); imageRefs.clear(); videoRefs.clear();
            try { hostSurfaces.endFrame(); }
                catch (Throwable next) { if (failure == null) failure = next; else if (next != failure) failure.addSuppressed(next); }
            try { if (onClose != null) onClose.run(); }
                catch (Throwable next) { if (failure == null) failure = next; else if (next != failure) failure.addSuppressed(next); }
            if (failure instanceof Error) throw (Error) failure;
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            if (failure != null) throw new IllegalStateException("绘制准备资源释放失败", failure);
        }
    }

    private static final class TextureRef {
        final long image;
        final club.heiqi.uilib.ui.media.MediaFrameKey video;
        TextureRef(long image, club.heiqi.uilib.ui.media.MediaFrameKey video) { this.image = image; this.video = video; }
    }

    private enum ImageChoice {
        READY,
        PENDING,
        FAILED
    }

    public final class Replay implements AutoCloseable {
        private final Prepared prepared;
        private final float[] mvp;
        private final int height;
        private final boolean depth;
        private FontRenderContext context;
        private final Preparation preparation;
        private final java.util.Map<PaintCommand, ImageChoice> imageChoices =
                new java.util.IdentityHashMap<>();
        private GlQuadRenderer.Scope scope;
        private OrderedQuadCollector collector;
        private PaintCommand geometryCommand;
        private SceneClipRegion geometryClip;
        private State lastRectangularState;
        private CommandFacts geometryFacts;
        private TextQuads collectingText;
        private GlGlyphAtlas.Stats glyphResources;
        private club.heiqi.uilib.ui.media.MediaFrameKey videoSubmitting;
        private boolean closed;

        private Replay(Prepared prepared, float[] mvp, int height, boolean depth) {
            this.prepared = prepared;
            this.mvp = mvp;
            this.height = height;
            this.depth = depth;
            preparation = prepared.preparation.matches(prepared.plan, prepared.viewport, null)
                    ? prepared.preparation : new Preparation(prepared.plan, prepared.viewport, null);
            open();
        }

        private Replay(Prepared prepared, FontRenderContext context) {
            this.prepared = prepared;
            this.context = context;
            this.mvp = context.projection.mvp();
            this.height = context.sourceFramebufferHeight;
            this.depth = context.depthTest;
            preparation = prepared.preparation.matches(prepared.plan, prepared.viewport, context)
                    ? prepared.preparation : new Preparation(prepared.plan, prepared.viewport, context);
            open();
        }

        private void open() {
            if (context != null && prepared.frame.view != resolveSamplingView(context))
                throw new IllegalStateException("prepare/replay atlas采样view与activepass不一致");
            scope = context == null ? quads.begin(mvp, height, depth) : quads.begin(context);
            replaying = prepared;
            glyphResources = atlas.stats();
            collector = new OrderedQuadCollector(capacity, this::submitBatch, prepared.allowReordering);
        }

        public void draw(PaintCommand command) {
            if (closed) throw new IllegalStateException("回放已结束");
            // 先处理提交边界再判断几何与裁剪，使重排范围限于各呈现组。
            if (command.kind == PaintCommand.Kind.ORDER_BARRIER) { collector.flush(); return; }
            if (command.kind == PaintCommand.Kind.HOST_SURFACE) collector.flush();
            // Core已将子片段映射到同一页面空间，嵌套回放仅切换当前命令。
            PaintCommand previous = geometryCommand;
            SceneClipRegion previousClip = geometryClip;
            CommandFacts previousFacts = geometryFacts;
            try {
                geometryCommand = command;
                if (preparation.plainRectangle(command)) {
                    geometryClip = command.effectiveClip().intersect(preparation.viewportClip);
                    if (!geometryClip.empty()) drawRect(command, command.clip);
                    return;
                }
                geometryFacts = preparation.command(command);
                geometryClip = geometryFacts.clip;
                if (geometryFacts.visible.empty()) return;
                LayoutBox clip = command.clip;
                switch (command.kind) {
                    case RECT: drawRect(command, clip); break;
                    case LINE: drawLine(command, clip); break;
                    case PATH: drawPath(command, clip); break;
                    case VIDEO: drawVideo(command, clip); break;
                    case IMAGE: drawImage(command, clip); break;
                    case HOST_SURFACE: drawHostSurface(command, clip); break;
                    case IMAGE_BRANCH_OVERLAY: drawImageBranchOverlay(command); break;
                    case TEXT: drawText(command, clip); break;
                }
            } finally {
                geometryCommand = previous;
                geometryClip = previousClip;
                geometryFacts = previousFacts;
            }
        }
        private State state(int material, long resource, long generation, LayoutBox localClip) {
            // 页面已将局部 clip、祖先形状和视口求交。沿用同一结果，避免为每个字形重新切分圆角网格。
            if (preparation.context == null) {
                if (geometryCommand.transform.identity() && geometryClip.rectangular()) {
                    LayoutBox bounds = geometryClip.bounds();
                    State last = lastRectangularState;
                    if (last == null || last.material != material || last.resource != resource
                            || last.generation != generation
                            || !club.heiqi.uilib.ui.scene.layout.SceneGeometryView.sameBox(last.clip, bounds)) {
                        lastRectangularState = new State(material, resource, generation, bounds);
                    }
                    return lastRectangularState;
                }
                return new State(material, resource, generation, null, geometryCommand.transform, geometryClip);
            }
            // 原scope保持world的framebuffer外部scissor，当前State处理caller XY几何。
            return new State(material, resource, generation, localClip, geometryCommand.transform, geometryClip);
        }
        private void drawPath(PaintCommand command, LayoutBox clip) {
            SceneMesh mesh = command.mesh;
            if (mesh.empty()) return;
            GlGlyphAtlas.Resident white = prepared.frame.view == GlGlyphAtlas.SamplingView.STRAIGHT_RGBA
                    ? prepared.frame.solid() : null;
            if (prepared.frame.view == GlGlyphAtlas.SamplingView.STRAIGHT_RGBA && white == null) return;
            State state = white == null ? state(GlQuadRenderer.SOLID, 0, 0, clip)
                    : state(GlQuadRenderer.MONOCHROME_COVERAGE, white.resource, white.generation, clip);
            float u = white == null ? 0 : white.u0, v = white == null ? 0 : white.v0;
            for (int i = 0; i < mesh.vertexCount(); i += 3) {
                float x2 = (float) mesh.x(i + 2), y2 = (float) mesh.y(i + 2);
                collector.add(state, new Quad((float) mesh.x(i), (float) mesh.y(i),
                        (float) mesh.x(i + 1), (float) mesh.y(i + 1), x2, y2, x2, y2,
                        u, v, u, v, u, v, u, v, 0, command.color,
                        command.vertexColors == null ? null : command.vertexColors.select(i, i + 1, i + 2, i + 2)));
            }
        }

        private void submitBatch(club.heiqi.uilib.ui.render.batch.OrderedQuadBatch batch) {
            if (videoSubmitting != null && (prepared.videoFrame == null || !prepared.videoFrame.active(videoSubmitting))) return;
            scope.consumeBatch(batch);
            if (videoSubmitting != null) prepared.videoFrame.submitted(videoSubmitting, System.nanoTime());
        }

        private void drawVideo(PaintCommand command, LayoutBox clip) {
            if (context != null) throw new IllegalStateException("视频只支持framebuffer scene回放");
            club.heiqi.uilib.ui.scene.video.VideoPlacement video = command.video;
            collector.flush();
            if (prepared.videoFrame == null || !prepared.videoFrame.active(video.frame.key)) return;
            Long resource = prepared.videoRefs.get(video.frame.key);
            if (resource == null) return;
            collector.add(state(GlQuadRenderer.COLOR_PREMULT, resource, prepared.textureEpoch, clip),
                    new Quad(video.x, video.y, video.width, video.height, 0, 0, 1, 1, 0, command.color));
            // VIDEO在同一collector中单独提交，以当前key记录实际成功flush。
            videoSubmitting = video.frame.key;
            try { collector.flush(); } finally { videoSubmitting = null; }
        }

        private void drawHostSurface(PaintCommand command, LayoutBox clip) {
            if (context != null) {
                throw new IllegalStateException("宿主内容只支持 framebuffer scene 回放");
            }
            if ((command.color >>> 24) == 0 || !hostSurfaces.active(command.hostSurface)) {
                return;
            }
            GlHostItemCapture.Capture[] captured = {null};
            delegate(() -> captured[0] = hostSurfaces.capture(command.hostSurface, command.box, command.transform));
            if (captured[0] == null || !hostSurfaces.active(command.hostSurface)) {
                return;
            }
            LayoutBox box = captured[0].box;
            collector.add(state(GlQuadRenderer.COLOR_PREMULT, GlHostItemCapture.RESOURCE, captured[0].generation, clip),
                    new Quad(box.x, box.y, box.width, box.height, 0, 1, 1, 0, 0, command.color));
            // 单一合成面在本次 barrier 内立即消费，后续宿主命令才可复用。
            collector.flush();
        }

        private void drawImageBranchOverlay(PaintCommand command) {
            ImageChoice choice = imageChoices.get(command.branchSource);
            if (choice == ImageChoice.PENDING) drawPlan(command.pendingPaint);
            else if (choice == ImageChoice.FAILED) drawPlan(command.failedPaint);
        }

        private void drawRect(PaintCommand command, LayoutBox clip) {
            solid(
                    command.box.x,
                    command.box.y,
                    command.box.width,
                    command.box.height,
                    command.color,
                    clip);
        }

        private void drawLine(PaintCommand command, LayoutBox clip) {
            if (command.line.empty()) return;
            GlGlyphAtlas.Resident white =
                    prepared.frame.view == GlGlyphAtlas.SamplingView.STRAIGHT_RGBA
                            ? prepared.frame.solid()
                            : null;
            if (prepared.frame.view == GlGlyphAtlas.SamplingView.STRAIGHT_RGBA && white == null)
                return;
            PaintCommand.Line line = command.line;
            collector.add(
                    white == null
                            ? state(GlQuadRenderer.SOLID, 0, 0, clip)
                            : state(
                                    GlQuadRenderer.MONOCHROME_COVERAGE,
                                    white.resource,
                                    white.generation,
                                    clip),
                    Quad.line(
                            line.x0,
                            line.y0,
                            line.x1,
                            line.y1,
                            line.thickness,
                            white == null ? 0 : white.u0,
                            white == null ? 0 : white.v0,
                            white == null ? 0 : white.u1,
                            white == null ? 0 : white.v1,
                            0,
                            command.color));
        }

        private void drawImage(PaintCommand command, LayoutBox clip) {
            club.heiqi.uilib.ui.scene.image.ImagePlacement image = command.image;
            if (context != null) throw new IllegalStateException("图像只支持framebuffer scene回放");
            if (prepared.imageFrame == null
                    || !prepared.imageFrame.ready(image.content.identity)) {
                boolean failed =
                        prepared.imageFrame != null
                                && prepared.imageFrame.failed(image.content.identity);
                imageChoices.put(command, failed ? ImageChoice.FAILED : ImageChoice.PENDING);
                drawPlan(failed ? command.failedPaint : command.pendingPaint);
                return;
            }
            if (image.content.kind
                    == club.heiqi.uilib.ui.scene.image.ImageContent.Kind.HOST_ITEM) {
                boolean[] drawn = {false};
                GlHostItemCapture.Capture[] captured = {null};
                delegate(
                        () -> {
                            int[] viewport = new int[4];
                            gl.glGetIntegerv(GL_VIEWPORT, viewport);
                            boolean geometryCapture = !command.transform.identity() || !command.shapeClip.unbounded();
                            if (geometryCapture) {
                                captured[0] = images.captureHostLocal(image, clip);
                                drawn[0] = captured[0] != null;
                            } else if ((command.color >>> 24) == 255)
                                drawn[0] = images.renderHost(image, clip(clip, prepared.viewport), viewport[2], height);
                            else {
                                captured[0] = images.captureHost(image, clip(clip, prepared.viewport), viewport[2], height);
                                drawn[0] = captured[0] != null;
                            }
                        });
                if (drawn[0] && captured[0] != null && !captured[0].empty()) {
                    LayoutBox box = captured[0].box;
                    collector.add(state(GlQuadRenderer.COLOR_PREMULT, GlHostItemCapture.RESOURCE,
                                    captured[0].generation, clip),
                            new Quad(box.x, box.y, box.width, box.height, 0, 1, 1, 0, 0, command.color));
                    // 先提交当前合成面，再由后续物品或readyOverlay复用。
                    collector.flush();
                }
                // 原图委托一次，按结果选择控件已冻结的同代ready/failed片段。
                imageChoices.put(command, drawn[0] ? ImageChoice.READY : ImageChoice.FAILED);
                drawPlan(drawn[0] ? command.readyOverlay : command.failedPaint);
                return;
            }
            imageChoices.put(command, ImageChoice.READY);
            collector.add(
                    state(
                            GlQuadRenderer.COLOR_PREMULT,
                            prepared.imageRefs.get(image.content.identity),
                            prepared.textureEpoch,
                            clip),
                    new Quad(
                            image.x,
                            image.y,
                            image.width,
                            image.height,
                            0,
                            0,
                            1,
                            1,
                            0,
                            command.color));
            drawPlan(command.readyOverlay);
        }

        private void drawText(PaintCommand command, LayoutBox clip) {
            if (command.text == null) return;
            if (cachedText(command, clip)) return;
            // 显式小行高允许墨迹溢出：所有行的背景先输出，后行高亮不覆盖前行字形。
            for (TextLayout.Line line : command.text.lines())
                for (TextLayout.Decoration decoration : line.decorations())
                    if (decoration.kind == TextLayout.Decoration.Kind.HIGHLIGHT)
                        solid(command.box.x + decoration.x, command.box.y + decoration.y,
                                decoration.width, decoration.height, decoration.color, clip);
            for (TextLayout.Line line : command.text.lines()) {
                for (TextLayout.Glyph glyph : line.glyphs()) drawGlyph(command, glyph, clip);
                for (TextLayout.Decoration decoration : line.decorations()) {
                    if (decoration.kind == TextLayout.Decoration.Kind.HIGHLIGHT) continue;
                    solid(
                            command.box.x + decoration.x,
                            command.box.y + decoration.y,
                            decoration.width,
                            decoration.height,
                            decoration.color,
                            clip);
                }
            }
        }

        private boolean cachedText(PaintCommand command, LayoutBox clip) {
            // 仅沿已有world可见性memo复用；复杂装饰/伸缩仍走完整有序路径。
            if (commandFactsMemo == null || context == null || command.sceneGeometry
                    || !command.transform.identity() || !command.shapeClip.unbounded()) return false;
            if (!geometryFacts.plainText) return false;
            TextQuads known = geometryFacts.textQuads;
            if (known != null && known.matches(glyphResources, prepared.frame.view, command.color)) {
                // 嵌套委托可能刚上传同key；缓存复用前逐个核对本Frame冻结的驻留正项。
                for (GlyphKey key : geometryFacts.visibleDemand)
                    if (prepared.frame.lookup(key) == null) return false;
                for (int i = 0; i < known.quads.size(); i++)
                    collector.add(known.states.get(i), known.quads.get(i));
                drawnGlyphs += known.quads.size();
                return true;
            }
            TextQuads pending = new TextQuads(glyphResources, prepared.frame.view, command.color);
            long blanksBefore = blankGlyphs;
            collectingText = pending;
            try {
                for (TextLayout.Line line : command.text.lines())
                    for (TextLayout.Glyph glyph : line.glyphs()) drawGlyph(command, glyph, clip);
            } finally { collectingText = null; }
            // 全部字形就绪后才缓存；发布或淘汰会使旧stamp失效。
            if (blankGlyphs == blanksBefore) geometryFacts.textQuads = pending;
            return true;
        }

        private void drawGlyph(PaintCommand command, TextLayout.Glyph glyph, LayoutBox clip) {
            GlyphKey key = geometryFacts.glyphs.get(glyph);
            if (key == null) return;
            GlGlyphAtlas.Resident r = prepared.frame.lookup(key);
            if (r == null) {
                blankGlyphs++;
                return;
            }
            if (r.width == 0 || r.height == 0) return;
            // resident bearing/尺寸属于采样face；布局位置与墨迹界已是logical单位，只映回一次。
            float ratio = glyph.rasterToLayout;
            float x = (float) geometryFacts.textX + glyph.x + r.bearingX * ratio;
            float y = (float) geometryFacts.textY + glyph.y - r.bearingY * ratio;
            float width = r.width * r.pixelScale * ratio;
            float height = r.height * r.pixelScale * ratio;
            float u0 = r.u0, v0 = r.v0, u1 = r.u1, v1 = r.v1;
            if (glyph.paintClip.known) {
                float left =
                        Math.max(x, command.box.x + glyph.x + glyph.paintClip.left);
                float top = Math.max(y, command.box.y + glyph.y + glyph.paintClip.top);
                float right =
                        Math.min(
                                x + width,
                                command.box.x + glyph.x + glyph.paintClip.right);
                float bottom =
                        Math.min(
                                y + height,
                                command.box.y + glyph.y + glyph.paintClip.bottom);
                if (right <= left || bottom <= top) return;
                u0 = r.u0 + (r.u1 - r.u0) * (left - x) / width;
                u1 = r.u0 + (r.u1 - r.u0) * (right - x) / width;
                v0 = r.v0 + (r.v1 - r.v0) * (top - y) / height;
                v1 = r.v0 + (r.v1 - r.v0) * (bottom - y) / height;
                x = left;
                y = top;
                width = right - left;
                height = bottom - top;
            }
            int color =
                    glyph.resolvedStyle == null
                            ? command.color
                            : glyph.resolvedStyle.color;
            State state =
                    state(
                            r.color
                                    ? GlQuadRenderer.COLOR_PREMULT
                                    : GlQuadRenderer.MONOCHROME_COVERAGE,
                            r.resource,
                            r.generation,
                            clip);
            if (glyph.xExtension == null) {
                Quad quad = new Quad(x, y, width, height, u0, v0, u1, v1, r.layer, color);
                collector.add(state, quad);
                if (collectingText != null) {
                    collectingText.states.add(state);
                    collectingText.quads.add(quad);
                }
            } else {
                // 分割点是原纹素中心。把整列交给延伸段，避免 MSAA 在接缝外推 UV 时混进相邻笔画。
                float cut = command.box.x + glyph.x + glyph.xExtension.splitX;
                float extra = glyph.xExtension.extraWidth;
                // 局部裁剪可能只保留分割列的一侧，整片沿用该侧的位移和采样范围。
                if (cut < x || cut > x + width) {
                    float start = cut < x ? x + extra : x;
                    collector.add(state, new Quad(start, y, width, height, u0, v0, u1, v1, r.layer, color));
                    drawnGlyphs++;
                    return;
                }
                float halfTexel = .5f * r.pixelScale * ratio;
                float left = Math.max(x, cut - halfTexel);
                float right = Math.min(x + width, cut + halfTexel);
                float du = (u1 - u0) / width;
                float splitU = u0 + du * (cut - x);
                if (left > x)
                    collector.add(
                            state,
                            new Quad(
                                    x, y, left - x, height, u0, v0, u0 + du * (left - x), v1, r.layer,
                                    color));
                collector.add(
                        state,
                        new Quad(
                                left, y, right + extra - left, height, splitU, v0, splitU, v1, r.layer,
                                color));
                if (x + width > right)
                    collector.add(
                            state,
                            new Quad(
                                    right + extra,
                                    y,
                                    x + width - right,
                                    height,
                                    u0 + du * (right - x),
                                    v0,
                                    u1,
                                    v1,
                                    r.layer,
                                    color));
            }
            drawnGlyphs++;
        }

        private void drawPlan(PaintPlan plan) {
            if (plan != null) for (PaintCommand command : plan.commands()) draw(command);
        }

        private void solid(float x, float y, float width, float height, int color, LayoutBox clip) {
            if (prepared.frame.view == GlGlyphAtlas.SamplingView.STRAIGHT_RGBA) {
                GlGlyphAtlas.Resident white = prepared.frame.solid();
                if (white == null) return;
                collector.add(
                        state(
                                GlQuadRenderer.MONOCHROME_COVERAGE,
                                white.resource,
                                white.generation,
                                clip),
                        new Quad(
                                x, y, width, height, white.u0, white.v0, white.u1, white.v1, 0,
                                color));
            } else
                collector.add(
                        state(GlQuadRenderer.SOLID, 0, 0, clip),
                        new Quad(x, y, width, height, 0, 0, 0, 0, 0, color));
        }

        /** 外部绘制前提交并退出quad状态范围，委托后重新捕获宿主状态。 */
        public void delegate(Runnable delegated) {
            if (closed) throw new IllegalStateException("回放已结束");
            try {
                collector.flush();
            } finally {
                scope.close();
                scope = null;
            }
            try {
                Objects.requireNonNull(delegated, "delegate").run();
            } finally {
                try {
                    open();
                } catch (RuntimeException | Error failure) {
                    closed = true;
                    prepared.active = null;
                    replaying = null;
                    throw failure;
                }
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                collector.flush();
            } finally {
                try { if (scope != null) scope.close(); }
                finally { prepared.active = null; replaying = null; }
            }
        }
    }

    @Override
    public void close() {
        if (closed) return;
        hostSurfaces.requireIdle();
        closed = true;
        clearCommandFacts();
        Throwable failure = null;
        try { hostSurfaces.close(); }
            catch (Throwable next) { failure = next; }
        try {
            samples.close();
        } catch (Throwable next) {
            if (failure == null) failure = next;
            else if (next != failure) failure.addSuppressed(next);
        }
        AutoCloseable subscription = fontInvalidation;
        fontInvalidation = null;
        try { if (subscription != null) subscription.close(); }
            catch (Throwable next) { if (failure == null) failure = next; else if (next != failure) failure.addSuppressed(next); }
        try { quads.close(); }
            catch (Throwable next) { if (failure == null) failure = next; else if (next != failure) failure.addSuppressed(next); }
        if (failure instanceof Error) throw (Error) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        if (failure != null) throw new IllegalStateException("renderer资源释放失败", failure);
    }
}
