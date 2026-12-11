package club.heiqi.uilib.host.client.gl;

import club.heiqi.uilib.ui.scene.geometry.SceneTransform;
import club.heiqi.uilib.ui.scene.layout.LayoutBox;
import club.heiqi.uilib.ui.scene.surface.HostSurfaceContent;
import club.heiqi.uilib.ui.scene.surface.HostSurfacePayload;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 当前 PaintPlan consumer 的显式注册 owner；内容计划只保留 UUID 和纯值。 */
public final class GlHostSurfaces implements AutoCloseable {
    private final Thread thread = Thread.currentThread();
    private final GlApi gl;
    private final GlImageResources images;
    private final Map<UUID, Registration> registrations = new LinkedHashMap<>();
    private final List<Registration> retiredRegistrations = new ArrayList<>();
    private int frames;
    private boolean closed;

    GlHostSurfaces(GlApi gl, GlImageResources images) {
        this.gl = gl;
        this.images = images;
    }

    public synchronized Registration register(GlHostSurfaceRenderer renderer) {
        checkThread();
        if (closed) {
            throw new IllegalStateException("宿主内容 owner 已关闭");
        }
        if (images == null) {
            throw new IllegalStateException("宿主未装配共享图像合成资源");
        }
        Registration registration = new Registration(Objects.requireNonNull(renderer, "宿主 renderer"));
        registrations.put(registration.id, registration);
        return registration;
    }

    public final class Registration implements AutoCloseable {
        private final UUID id = UUID.randomUUID();
        private final GlHostSurfaceRenderer renderer;
        private boolean retired;

        private Registration(GlHostSurfaceRenderer renderer) {
            this.renderer = renderer;
        }

        public HostSurfaceContent content(long version, HostSurfacePayload payload) {
            synchronized (GlHostSurfaces.this) {
                if (closed || retired) {
                    throw new IllegalStateException("宿主内容注册已结束");
                }
                return new HostSurfaceContent(id, version, payload);
            }
        }

        /** 可从页面 scope 或其他线程退休；GPU 释放留到无活动 Prepared 的宿主边界。 */
        @Override public void close() {
            synchronized (GlHostSurfaces.this) {
                if (!retired) {
                    retired = true;
                    retiredRegistrations.add(this);
                }
            }
        }
    }

    void beginFrame() {
        checkThread();
        boolean idle;
        synchronized (this) {
            idle = frames == 0;
        }
        if (idle) {
            releaseRetired();
        }
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("宿主内容 owner 已关闭");
            }
            frames++;
        }
    }

    void endFrame() {
        checkThread();
        boolean idle;
        synchronized (this) {
            if (frames <= 0) {
                throw new IllegalStateException("宿主内容帧已结束");
            }
            frames--;
            idle = frames == 0;
        }
        if (idle) {
            releaseRetired();
        }
    }

    synchronized boolean active(HostSurfaceContent content) {
        Registration registration = registrations.get(content.rendererId);
        return !closed && registration != null && !registration.retired;
    }

    GlHostItemCapture.Capture capture(HostSurfaceContent content, LayoutBox box, SceneTransform transform) {
        checkThread();
        Registration registration;
        synchronized (this) {
            if (!active(content)) {
                return null;
            }
            registration = registrations.get(content.rendererId);
        }
        GlHostSurfaceTarget target = new GlHostSurfaceTarget(box, transform);
        if (target.pixelWidth == 0 || target.pixelHeight == 0) {
            return null;
        }
        try (GlHostSurfaceScope ignored = new GlHostSurfaceScope(gl)) {
            return images.captureSurface(content, target, registration.renderer);
        }
    }

    private void releaseRetired() {
        List<Registration> releasing;
        synchronized (this) {
            if (retiredRegistrations.isEmpty()) {
                return;
            }
            releasing = new ArrayList<>(retiredRegistrations);
            retiredRegistrations.clear();
            for (Registration registration : releasing) {
                registrations.remove(registration.id);
            }
        }
        // 外部资源清理不持有注册锁，跨线程退休不能与 renderer 自有锁形成倒置。
        Throwable failure = null;
        for (Registration registration : releasing) {
            try (GlHostSurfaceScope ignored = new GlHostSurfaceScope(gl)) {
                registration.renderer.close();
            } catch (RuntimeException | Error next) {
                if (failure == null) {
                    failure = next;
                } else if (failure != next) {
                    failure.addSuppressed(next);
                }
            }
        }
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        if (failure != null) {
            throw (RuntimeException) failure;
        }
    }

    private void checkThread() {
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("宿主内容资源须在 GL owner 线程操作");
        }
    }

    synchronized void requireIdle() {
        checkThread();
        if (frames != 0) {
            throw new IllegalStateException("先结束宿主内容 Prepared");
        }
    }

    @Override public void close() {
        checkThread();
        synchronized (this) {
            if (closed) {
                return;
            }
            requireIdle();
            closed = true;
            for (Registration registration : registrations.values()) {
                registration.close();
            }
        }
        releaseRetired();
    }
}
