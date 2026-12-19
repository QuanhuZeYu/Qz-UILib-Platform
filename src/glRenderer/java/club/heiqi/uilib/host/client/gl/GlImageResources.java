package club.heiqi.uilib.host.client.gl;

import static club.heiqi.uilib.host.client.gl.GlTokens.*;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Set;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Iterator;
import club.heiqi.uilib.ui.scene.geometry.SceneTransform;
import club.heiqi.uilib.ui.scene.image.ImageContent;
import club.heiqi.uilib.ui.scene.image.ImagePlacement;
import club.heiqi.uilib.ui.scene.paint.PaintCommand;
import club.heiqi.uilib.ui.scene.paint.PaintPlan;

/** 持有独立共享图像纹理；prepare上传，Frame固定内容与texture至回放结束。
 * negative resource空间独立于glyph atlas；每份内容使用唯一identity，reload后的新图使用新身份。
 */
public final class GlImageResources implements GlQuadRenderer.ResourceProvider, AutoCloseable {
    /** 可选绑定能力。已有第三方 GlApi 沿用基础层的双线性过滤。 */
    interface MipmapDriver extends GlApi {
        // 仅在生成普通图片的缩略层时略微偏向较清晰的一级，保留三线性过滤。
        float IMAGE_LOD_BIAS = -.25f;

        void generateMipmaps(int target);
    }

    private static final int GL_LINEAR_MIPMAP_LINEAR = 0x2703;
    private final Thread thread = Thread.currentThread();
    private final GlApi gl;
    private final int maxTextures;
    private final long maxBytes;
    private final LinkedHashMap<Long, Resident> cache = new LinkedHashMap<>(16, .75f, true);

    public interface Listener {
        void presentation(long identity, boolean pending, String failure);

        default void failure(long identity, String stage, boolean unsupported, String diagnostic) {
            presentation(identity, false, diagnostic);
        }
    }

    private final Listener listener;
    private final long uploadBytes;
    private final int uploadCalls;

    public interface HostItems {
        boolean supports(ImageContent content);

        void render(
                club.heiqi.uilib.ui.scene.image.ImagePlacement image,
                club.heiqi.uilib.ui.scene.layout.LayoutBox clip,
                int width,
                int height);
    }

    private HostItems hostItems;
    private final GlHostItemCapture hostCapture;

    public void hostItems(HostItems adapter) {
        check();
        if (active != null) throw new IllegalStateException("先关闭图像Frame");
        hostItems = Objects.requireNonNull(adapter, "adapter");
    }

    public boolean renderHost(
            club.heiqi.uilib.ui.scene.image.ImagePlacement image,
            club.heiqi.uilib.ui.scene.layout.LayoutBox clip,
            int width,
            int height) {
        check();
        try {
            hostItems.render(image, clip, width, height);
            return true;
        } catch (RuntimeException failure) {
            active.failed.add(image.content.identity);
            listener.failure(image.content.identity, "item-render", false, failure.toString());
            return false;
        }
    }

    GlHostItemCapture.Capture captureHost(
            club.heiqi.uilib.ui.scene.image.ImagePlacement image,
            club.heiqi.uilib.ui.scene.layout.LayoutBox clip, int width, int height) {
        check();
        try {
            return hostCapture.capture(image, clip, width, height, hostItems);
        } catch (RuntimeException failure) {
            active.failed.add(image.content.identity);
            listener.failure(image.content.identity, "item-render", false, failure.toString());
            return null;
        }
    }

    GlHostItemCapture.Capture captureHostLocal(club.heiqi.uilib.ui.scene.image.ImagePlacement placement,
            club.heiqi.uilib.ui.scene.layout.LayoutBox clip) {
        check();
        try {
            return hostCapture.captureLocal(placement, clip, hostItems);
        } catch (RuntimeException failure) {
            active.failed.add(placement.content.identity);
            listener.failure(placement.content.identity, "item-render", false, failure.toString());
            return null;
        }
    }
    GlQuadRenderer.Texture resolveHostCapture(long generation) {
        check();
        return hostCapture.resolve(generation);
    }

    GlHostItemCapture.Capture captureSurface(club.heiqi.uilib.ui.scene.surface.HostSurfaceContent content,
            GlHostSurfaceTarget target, GlHostSurfaceRenderer renderer) {
        check();
        if (active == null) {
            throw new IllegalStateException("宿主合成没有所属图像 Frame");
        }
        return hostCapture.captureSurface(content, target, renderer);
    }

    /** 返回物品与宿主内容共用合成面占用，其GPU预算独立于普通图片纹理与上传预算。 */
    public long retainedHostCaptureBytes() {
        check();
        return hostCapture.retainedBytes();
    }

    private long bytes;
    private Frame active;
    private boolean closed;

    private static final class Resident {
        final ImageContent content;
        final int texture;
        long mipmapBytes;

        Resident(ImageContent content, int texture) {
            this.content = content;
            this.texture = texture;
        }

        long extraBytes() {
            long total = 0;
            int width = content.width;
            int height = content.height;
            while (width > 1 || height > 1) {
                width = Math.max(1, width / 2);
                height = Math.max(1, height / 2);
                total += 4L * width * height;
            }
            return total;
        }
    }

    public GlImageResources(GlApi gl, int maxTextures, long maxBytes) {
        this(gl, maxTextures, maxBytes, 16L * 1024 * 1024, 4, (identity, pending, failure) -> {});
    }

    public GlImageResources(
            GlApi gl,
            int maxTextures,
            long maxBytes,
            long uploadBytes,
            int uploadCalls,
            Listener listener) {
        this(gl, maxTextures, maxBytes, uploadBytes, uploadCalls, listener, 32L * 1024 * 1024);
    }

    /** 透明或带仿射/形状裁剪物品按需分配合成面，预算包含RGBA8与深度/模板；普通不透明物品直接委托。 */
    public GlImageResources(GlApi gl, int maxTextures, long maxBytes, long uploadBytes,
            int uploadCalls, Listener listener, long hostCaptureBytes) {
        if (uploadBytes < 4 || uploadCalls < 1) throw new IllegalArgumentException("无效上传预算");
        this.uploadBytes = uploadBytes;
        this.uploadCalls = uploadCalls;
        this.listener = Objects.requireNonNull(listener, "listener");
        if (maxTextures < 1 || maxBytes < 4) throw new IllegalArgumentException("无效图像GPU预算");
        this.gl = Objects.requireNonNull(gl, "gl");
        this.maxTextures = maxTextures;
        this.maxBytes = maxBytes;
        hostCapture = new GlHostItemCapture(gl, hostCaptureBytes);
    }

    private void check() {
        if (Thread.currentThread() != thread || closed)
            throw new IllegalStateException("图像纹理owner已关闭或不在GL线程");
    }

    /** 记录本次prepare各资源层的成功上传消耗，寿命限于当前准备过程。 */
    private static final class UploadBudget {
        long uploaded;
        int calls;
    }

    public Frame prepare(PaintPlan plan) {
        check();
        if (active != null) throw new IllegalStateException("先关闭图像Frame");
        Frame frame = new Frame();
        active = frame;
        Set<Long> seen = new HashSet<>();
        Set<Long> reduced = new LinkedHashSet<>();
        try {
            UploadBudget budget = new UploadBudget();
            // 按PaintPlan发布的主命令、成功覆盖层、备用层顺序准备资源。
            for (java.util.List<PaintCommand> layer : plan.resourceLayers()) {
                LinkedHashMap<Long, ImageContent> demand = collectLayerDemand(layer, seen, reduced);
                // 必须先固定本层全部resident，新图才可淘汰未使用的缓存。
                pinResidents(demand.values(), frame);
                for (ImageContent content : demand.values())
                    if (!frame.residents.containsKey(content.identity)) admit(content, frame, budget);
            }
            // 优先满足各层原图。只有首次缩小且缓存留有余量时才生成预乘后的缩略层。
            for (Long identity : reduced) {
                Resident resident = frame.residents.get(identity);
                if (resident != null && resident.mipmapBytes == 0) enableMipmaps(resident, frame);
            }
            return frame;
        } catch (RuntimeException | Error failure) {
            frame.close();
            throw failure;
        }
    }

    private LinkedHashMap<Long, ImageContent> collectLayerDemand(
            java.util.List<PaintCommand> layer, Set<Long> seen, Set<Long> reduced) {
        LinkedHashMap<Long, ImageContent> demand = new LinkedHashMap<>();
        for (PaintCommand command : layer) {
            if (command.kind != PaintCommand.Kind.IMAGE) continue;
            ImageContent content = command.image.content;
            if (seen.add(content.identity)) demand.put(content.identity, content);
            // 同一内容可同时出现在原图和缩略图中，缩小需求独立于本帧首次引用。
            if (gl instanceof MipmapDriver && content.kind == ImageContent.Kind.PIXELS
                    && isReduced(command.image, command.transform)) reduced.add(content.identity);
        }
        return demand;
    }

    private static boolean isReduced(ImagePlacement image, SceneTransform transform) {
        double width = image.width;
        double height = image.height;
        if (!transform.identity()) {
            width *= Math.hypot(transform.a, transform.b);
            height *= Math.hypot(transform.c, transform.d);
        }
        return width > 0 && height > 0 && width < image.content.width && height < image.content.height;
    }

    private void enableMipmaps(Resident resident, Frame frame) {
        long extra = resident.extraBytes();
        if (extra == 0 || extra > maxBytes - resident.content.bytes()) return;
        // 连续旋转产生的新快照会填满缓存，允许回收已离开画面的旧纹理。
        while (extra > maxBytes - bytes) {
            if (!evictUnused(frame)) return;
        }
        try (GlCpuUploadScope ignored = new GlCpuUploadScope(gl, GL_TEXTURE_2D)) {
            gl.glBindTexture(GL_TEXTURE_2D, resident.texture);
            ((MipmapDriver) gl).generateMipmaps(GL_TEXTURE_2D);
            gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
            resident.mipmapBytes = extra;
            bytes += extra;
        }
    }

    private void pinResidents(Iterable<ImageContent> demand, Frame frame) {
        for (ImageContent content : demand) {
            Resident resident = cache.get(content.identity);
            if (resident != null) {
                frame.residents.put(content.identity, resident);
                listener.presentation(content.identity, false, null);
            }
        }
    }

    private void admit(ImageContent content, Frame frame, UploadBudget budget) {
        try {
            if (content.kind == ImageContent.Kind.HOST_ITEM) {
                if (hostItems == null || !hostItems.supports(content))
                    throw new UnsupportedOperationException("缺少宿主物品绘制适配");
                frame.host.add(content.identity);
                return;
            }
            if (content.bytes() > uploadBytes)
                throw new IllegalArgumentException("单张图像超过上传字节预算");
            if (content.width > gl.glGetInteger(GL_MAX_TEXTURE_SIZE)
                    || content.height > gl.glGetInteger(GL_MAX_TEXTURE_SIZE)
                    || content.bytes() > maxBytes)
                throw new IllegalArgumentException("图像超出GL尺寸/字节预算: " + content.identity);
            if (budget.calls >= uploadCalls || budget.uploaded + content.bytes() > uploadBytes) {
                listener.presentation(content.identity, true, null);
                return;
            }
            // 当前Frame或宿主绑定造成容量压力时，报告暂时等待。
            if (!makeRoom(content, frame)) {
                listener.presentation(content.identity, true, null);
                return;
            }
            Resident resident = upload(content);
            cache.put(content.identity, resident);
            bytes += content.bytes();
            frame.residents.put(content.identity, resident);
            budget.uploaded += content.bytes();
            budget.calls++;
            listener.presentation(content.identity, false, null);
        } catch (RuntimeException failure) {
            frame.failed.add(content.identity);
            listener.failure(
                    content.identity,
                    content.kind == ImageContent.Kind.HOST_ITEM ? "item-adapter" : "upload",
                    failure instanceof UnsupportedOperationException,
                    failure.toString());
        }
    }

    private boolean makeRoom(ImageContent content, Frame frame) {
        while (cache.size() >= maxTextures || bytes + content.bytes() > maxBytes) {
            if (evictUnused(frame)) continue;
            if (cache.size() >= maxTextures || !releaseMipmaps(frame)) return false;
        }
        return true;
    }

    /** 已固定的原图仍可放弃附加层，避免后来的原图一直等待。纹理和拾取坐标保持不变。 */
    private boolean releaseMipmaps(Frame frame) {
        for (Resident resident : frame.residents.values()) {
            if (resident.mipmapBytes == 0 || bound(resident.texture)) continue;
            try (GlCpuUploadScope ignored = new GlCpuUploadScope(gl, GL_TEXTURE_2D)) {
                gl.glBindTexture(GL_TEXTURE_2D, resident.texture);
                gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                int size = Math.max(resident.content.width, resident.content.height);
                for (int level = 1; size > 1; level++) {
                    gl.glTexImage2D(GL_TEXTURE_2D, level, GL_RGBA8, 0, 0, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);
                    size /= 2;
                }
                bytes -= resident.mipmapBytes;
                resident.mipmapBytes = 0;
                return true;
            }
        }
        return false;
    }

    private boolean evictUnused(Frame frame) {
        Iterator<Resident> it = cache.values().iterator();
        while (it.hasNext()) {
            Resident resident = it.next();
            if (!frame.residents.containsKey(resident.content.identity) && !bound(resident.texture)) {
                gl.glDeleteTextures(resident.texture);
                bytes -= resident.content.bytes() + resident.mipmapBytes;
                it.remove();
                return true;
            }
        }
        return false;
    }

    private boolean bound(int texture) {
        int unit = gl.glGetInteger(GL_ACTIVE_TEXTURE),
                units = gl.glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS);
        try {
            for (int i = 0; i < units; i++) {
                gl.glActiveTexture(GL_TEXTURE0 + i);
                if (gl.glGetInteger(GL_TEXTURE_BINDING_2D) == texture) return true;
            }
            return false;
        } finally {
            gl.glActiveTexture(unit);
        }
    }

    private Resident upload(ImageContent content) {
        try (GlCpuUploadScope ignored = new GlCpuUploadScope(gl, GL_TEXTURE_2D)) {
            int texture = gl.glGenTextures();
            try {
                gl.glBindTexture(GL_TEXTURE_2D, texture);
                gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                gl.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                byte[] pixels = content.pixels();
                for (int i = 0; i < pixels.length; i += 4) {
                    int alpha = pixels[i + 3] & 255;
                    for (int c = 0; c < 3; c++)
                        pixels[i + c] = (byte) (((pixels[i + c] & 255) * alpha + 127) / 255);
                }
                ByteBuffer data = ByteBuffer.allocateDirect(pixels.length);
                data.put(pixels).flip();
                gl.glTexImage2D(
                        GL_TEXTURE_2D,
                        0,
                        GL_RGBA8,
                        content.width,
                        content.height,
                        0,
                        GL_RGBA,
                        GL_UNSIGNED_BYTE,
                        data);
                return new Resident(content, texture);
            } catch (RuntimeException | Error failure) {
                gl.glDeleteTextures(texture);
                throw failure;
            }
        }
    }

    public final class Frame implements AutoCloseable {
        private final Map<Long, Resident> residents = new HashMap<>();
        private final Set<Long> failed = new HashSet<>(), host = new HashSet<>();

        public boolean ready(long identity) {
            return residents.containsKey(identity)
                    || host.contains(identity) && !failed.contains(identity);
        }

        public boolean failed(long identity) {
            return failed.contains(identity);
        }

        private boolean done;

        @Override
        public void close() {
            if (done) return;
            check();
            done = true;
            residents.clear();
            active = null;
        }
    }

    @Override
    public GlQuadRenderer.Texture resolve(long resource, long generation) {
        check();
        if (active == null) throw new IllegalStateException("图像Frame未准备");
        Resident r = active.residents.get(-resource);
        if (r == null || generation != r.content.identity)
            throw new IllegalArgumentException("失效图像资源");
        return new GlQuadRenderer.Texture(GL_TEXTURE_2D, r.texture);
    }

    public long retainedBytes() {
        check();
        return bytes;
    }

    @Override
    public void close() {
        if (closed) return;
        check();
        if (active != null) throw new IllegalStateException("先结束图像Frame");
        closed = true;
        Throwable failure = null;
        // 合成面与各缓存纹理逐项释放，首错保留，后续错误附入suppressed。
        try { hostCapture.close(); }
        catch (RuntimeException | Error next) { failure = next; }
        for (Resident resident : cache.values()) try { gl.glDeleteTextures(resident.texture); }
        catch (RuntimeException | Error next) {
            if (failure == null) failure = next;
            else if (failure != next) failure.addSuppressed(next);
        }
        cache.clear();
        bytes = 0;
        if (failure instanceof Error) throw (Error) failure;
        if (failure != null) throw (RuntimeException) failure;
    }
}
