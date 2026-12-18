package club.heiqi.uilib.host.client.gl;

import static club.heiqi.uilib.host.client.gl.GlTokens.*;

/** 只处理自有二维场景的边缘采样。原生文字、世界 pass 和第三方 GL 端口仍沿原路径。 */
final class SceneMultisampling implements AutoCloseable {
    /** 两端共用的可选内部能力，不要求现有 GlApi 实现新增方法。 */
    interface Driver extends GlApi {
        void allocateSamples(int samples, int width, int height);
        void copyColor(int width, int height);
        int attachmentParameter(int attachment, int parameter);
    }

    private static final int GL_ALWAYS = 0x0207;
    private static final int GL_KEEP = 0x1E00;
    private static final int GL_MULTISAMPLE = 0x809D;
    private static final int GL_SAMPLE_BUFFERS = 0x80A8;
    private static final int GL_MAX_SAMPLES = 0x8D57;
    private static final int GL_MAX_RENDERBUFFER_SIZE = 0x84E8;
    private static final int GL_SAMPLE_ALPHA_TO_COVERAGE = 0x809E;
    private static final int GL_SAMPLE_ALPHA_TO_ONE = 0x809F;
    private static final int GL_SAMPLE_COVERAGE = 0x80A0;
    private static final int GL_SAMPLE_MASK = 0x8E51;
    private static final int GL_DRAW_BUFFER0 = 0x8825;
    private static final int GL_DRAW_BUFFER1 = 0x8826;
    private static final int GL_READ_BUFFER = 0x0C02;
    private static final int GL_FRAMEBUFFER_SRGB = 0x8DB9;
    private static final int GL_FRAMEBUFFER_ATTACHMENT_COLOR_ENCODING = 0x8210;
    private static final int GL_FRAMEBUFFER_ATTACHMENT_COMPONENT_TYPE = 0x8211;
    private static final int GL_FRAMEBUFFER_ATTACHMENT_RED_SIZE = 0x8212;
    private static final int GL_FRAMEBUFFER_ATTACHMENT_GREEN_SIZE = 0x8213;
    private static final int GL_FRAMEBUFFER_ATTACHMENT_BLUE_SIZE = 0x8214;
    private static final int GL_FRAMEBUFFER_ATTACHMENT_ALPHA_SIZE = 0x8215;
    private static final int GL_UNSIGNED_NORMALIZED = 0x8C17;
    private static final int GL_BACK_LEFT = 0x0402;
    private static final int GL_FRONT_LEFT = 0x0400;
    private static final long COLOR_BUDGET = 128L * 1024 * 1024;

    private final Driver gl;
    private final int[] viewport = new int[4];
    private int framebuffer, color, width, height;
    private int maxSamples, maxSize;

    SceneMultisampling(GlApi api) {
        gl = api instanceof Driver ? (Driver) api : null;
    }

    void render(int framebufferHeight, Runnable draw) {
        if (gl == null || !stencilAllowsSampling()
                || gl.glIsEnabled(GL_SAMPLE_ALPHA_TO_COVERAGE)
                || gl.glIsEnabled(GL_SAMPLE_ALPHA_TO_ONE) || gl.glIsEnabled(GL_SAMPLE_COVERAGE)
                || gl.glIsEnabled(GL_SAMPLE_MASK)) {
            draw.run();
            return;
        }
        boolean enabled = gl.glIsEnabled(GL_MULTISAMPLE);
        if (!enabled) gl.glEnable(GL_MULTISAMPLE);
        try {
            // 已有多采样的窗口直接复用，解析仍归宿主。
            if (gl.glGetInteger(GL_SAMPLE_BUFFERS) != 0 || !eligible(framebufferHeight)) {
                draw.run();
                return;
            }
            replay(viewport[2], viewport[3], draw);
        } finally {
            if (!enabled) gl.glDisable(GL_MULTISAMPLE);
        }
    }

    private boolean eligible(int framebufferHeight) {
        gl.glGetIntegerv(GL_VIEWPORT, viewport);
        if (viewport[0] != 0 || viewport[1] != 0 || viewport[2] <= 0 || viewport[3] != framebufferHeight
                || framebufferHeight <= 0) return false;
        int target = gl.glGetInteger(GL_DRAW_BUFFER0);
        if (target == GL_BACK) target = GL_BACK_LEFT;
        else if (target == GL_FRONT) target = GL_FRONT_LEFT;
        else if (target != GL_COLOR_ATTACHMENT0 || gl.glGetInteger(GL_DRAW_BUFFER1) != 0) return false;

        // sRGB 开关对线性附件没有转换作用。真正需要颜色转换的目标交给宿主。
        if (gl.glIsEnabled(GL_FRAMEBUFFER_SRGB)
                && gl.attachmentParameter(target, GL_FRAMEBUFFER_ATTACHMENT_COLOR_ENCODING) != GL_LINEAR) return false;
        // 只做可往返的普通颜色复制。浮点、整数、HDR 等宿主目标不能经过 RGBA8 降精度。
        return gl.attachmentParameter(target, GL_FRAMEBUFFER_ATTACHMENT_COMPONENT_TYPE) == GL_UNSIGNED_NORMALIZED
                && gl.attachmentParameter(target, GL_FRAMEBUFFER_ATTACHMENT_RED_SIZE) == 8
                && gl.attachmentParameter(target, GL_FRAMEBUFFER_ATTACHMENT_GREEN_SIZE) == 8
                && gl.attachmentParameter(target, GL_FRAMEBUFFER_ATTACHMENT_BLUE_SIZE) == 8
                && gl.attachmentParameter(target, GL_FRAMEBUFFER_ATTACHMENT_ALPHA_SIZE) == 8;
    }

    // 有些宿主会让模板测试保持开启。只有正反面都无条件通过且无法写入时，
    // 才能把这一帧交给没有模板附件的颜色面，保留宿主的裁剪和模板副作用。
    private boolean stencilAllowsSampling() {
        return !gl.glIsEnabled(GL_STENCIL_TEST) || passThrough(false) && passThrough(true);
    }

    private boolean passThrough(boolean back) {
        if (gl.glGetInteger(back ? GL_STENCIL_BACK_FUNC : GL_STENCIL_FUNC) != GL_ALWAYS) return false;
        if (gl.glGetInteger(back ? GL_STENCIL_BACK_WRITEMASK : GL_STENCIL_WRITEMASK) == 0) return true;
        return gl.glGetInteger(back ? GL_STENCIL_BACK_PASS_DEPTH_PASS : GL_STENCIL_PASS_DEPTH_PASS) == GL_KEEP
            && gl.glGetInteger(back ? GL_STENCIL_BACK_PASS_DEPTH_FAIL : GL_STENCIL_PASS_DEPTH_FAIL) == GL_KEEP;
    }

    private void replay(int w, int h, Runnable draw) {
        int destination = gl.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int source = gl.glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        boolean scissor = gl.glIsEnabled(GL_SCISSOR_TEST);
        try {
            if (source != destination) gl.glBindFramebuffer(GL_READ_FRAMEBUFFER, destination);
            if (gl.glGetInteger(GL_READ_BUFFER) == gl.glGetInteger(GL_DRAW_BUFFER0) && prepare(w, h)) {
                // 同尺寸复制原画面，再按原顺序混合。只在回放成功后解析，不重放视频或宿主控件。
                gl.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
                copyColor(scissor);
                gl.glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
                draw.run();
                gl.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination);
                copyColor(scissor);
                return;
            }
        } finally {
            gl.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination);
            gl.glBindFramebuffer(GL_READ_FRAMEBUFFER, source);
        }
        // 不支持的颜色面或采样数：先还原读写绑定，再回到原生目标。
        draw.run();
    }

    private void copyColor(boolean scissor) {
        // 页面回放按每批自己的裁剪绘制，不能让宿主上一次遗留的剪裁截断页面复制。
        if (scissor) gl.glDisable(GL_SCISSOR_TEST);
        try {
            gl.copyColor(width, height);
        } finally {
            if (scissor) gl.glEnable(GL_SCISSOR_TEST);
        }
    }

    private boolean prepare(int w, int h) {
        if (width == w && height == h) return framebuffer != 0;
        close();
        if (maxSize == 0) {
            maxSize = gl.glGetInteger(GL_MAX_RENDERBUFFER_SIZE);
            maxSamples = gl.glGetInteger(GL_MAX_SAMPLES);
        }
        if (w > maxSize || h > maxSize) return false;
        long pixels = (long) w * h;
        int samples = 8;
        while (samples > 1 && (samples > maxSamples || pixels > COLOR_BUDGET / (4 * samples))) {
            samples /= 2;
        }
        if (samples < 2) return false;
        int saved = gl.glGetInteger(GL_RENDERBUFFER_BINDING);
        try {
            color = gl.glGenRenderbuffers();
            if (color == 0) return false;
            gl.glBindRenderbuffer(GL_RENDERBUFFER, color);
            framebuffer = gl.glGenFramebuffers();
            if (framebuffer == 0) {
                close();
                return false;
            }
            gl.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            // 驱动上报的全局上限不保证当前颜色格式能使用该档位。只在尺寸变化时尝试降档。
            while (samples >= 2) {
                gl.allocateSamples(samples, w, h);
                gl.glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, color);
                if (gl.glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) break;
                samples /= 2;
            }
            if (samples < 2) close();
            width = w;
            height = h;
            return framebuffer != 0;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally {
            gl.glBindRenderbuffer(GL_RENDERBUFFER, saved);
        }
    }

    @Override
    public void close() {
        if (framebuffer != 0) gl.glDeleteFramebuffers(framebuffer);
        if (color != 0) gl.glDeleteRenderbuffers(color);
        framebuffer = color = width = height = 0;
    }
}
