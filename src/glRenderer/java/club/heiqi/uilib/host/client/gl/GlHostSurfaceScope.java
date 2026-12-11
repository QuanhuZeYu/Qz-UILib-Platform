package club.heiqi.uilib.host.client.gl;

import static club.heiqi.uilib.host.client.gl.GlTokens.*;
import club.heiqi.uilib.host.client.font.context.FontRenderContext.RasterState;

/** 保护共享 GlApi 的绘制状态；固定矩阵与宿主虚拟化缓存继续由原生 renderer 自身成对管理。 */
final class GlHostSurfaceScope implements AutoCloseable {
    private final GlApi gl;
    private final RasterState raster;
    private final int program, vao, vbo, ebo, unit, depthFunction, drawFramebuffer, readFramebuffer, renderbuffer;
    private final boolean depth, depthWrite, scissor, alphaTest, compatibility, samplers;
    private final int[] viewport = new int[4], scissorBox = new int[4];
    private final int[] units, textures, arrays, samplerBindings;

    GlHostSurfaceScope(GlApi gl) {
        this.gl = gl;
        raster = GlFontRasterState.capture(gl);
        program = gl.glGetInteger(GL_CURRENT_PROGRAM);
        vao = gl.glGetInteger(GL_VERTEX_ARRAY_BINDING);
        vbo = gl.glGetInteger(GL_ARRAY_BUFFER_BINDING);
        ebo = gl.glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING);
        unit = gl.glGetInteger(GL_ACTIVE_TEXTURE);
        drawFramebuffer = gl.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        readFramebuffer = gl.glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        renderbuffer = gl.glGetInteger(GL_RENDERBUFFER_BINDING);
        depthFunction = gl.glGetInteger(GL_DEPTH_FUNC);
        depth = gl.glIsEnabled(GL_DEPTH_TEST);
        depthWrite = gl.glGetBoolean(GL_DEPTH_WRITEMASK);
        scissor = gl.glIsEnabled(GL_SCISSOR_TEST);
        compatibility = (gl.glGetInteger(GL_CONTEXT_PROFILE_MASK) & GL_CONTEXT_COMPATIBILITY_PROFILE_BIT) != 0;
        alphaTest = compatibility && gl.glIsEnabled(GL_ALPHA_TEST);
        samplers = gl.capabilities().samplerObjects;
        gl.glGetIntegerv(GL_VIEWPORT, viewport);
        gl.glGetIntegerv(GL_SCISSOR_BOX, scissorBox);
        units = unit == GL_TEXTURE0 || unit == GL_TEXTURE1
                ? new int[] {GL_TEXTURE0, GL_TEXTURE1} : new int[] {GL_TEXTURE0, GL_TEXTURE1, unit};
        textures = new int[units.length];
        arrays = new int[units.length];
        samplerBindings = new int[units.length];
        try {
            for (int i = 0; i < units.length; i++) {
                gl.glActiveTexture(units[i]);
                textures[i] = gl.glGetInteger(GL_TEXTURE_BINDING_2D);
                arrays[i] = gl.glGetInteger(GL_TEXTURE_BINDING_2D_ARRAY);
                samplerBindings[i] = samplers ? gl.glGetInteger(GL_SAMPLER_BINDING) : 0;
            }
        } finally {
            gl.glActiveTexture(unit);
        }
    }

    @Override public void close() {
        gl.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFramebuffer);
        gl.glBindFramebuffer(GL_READ_FRAMEBUFFER, readFramebuffer);
        gl.glBindRenderbuffer(GL_RENDERBUFFER, renderbuffer);
        GlFontRasterState.apply(gl, raster);
        gl.glDepthFunc(depthFunction);
        gl.glDepthMask(depthWrite);
        enabled(GL_DEPTH_TEST, depth);
        gl.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        gl.glScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
        enabled(GL_SCISSOR_TEST, scissor);
        if (compatibility) {
            enabled(GL_ALPHA_TEST, alphaTest);
        }
        gl.glUseProgram(program);
        gl.glBindVertexArray(vao);
        gl.glBindBuffer(GL_ARRAY_BUFFER, vbo);
        if (vao != 0 || compatibility) {
            gl.glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
        }
        for (int i = 0; i < units.length; i++) {
            gl.glActiveTexture(units[i]);
            gl.glBindTexture(GL_TEXTURE_2D, textures[i]);
            gl.glBindTexture(GL_TEXTURE_2D_ARRAY, arrays[i]);
            if (samplers) {
                gl.glBindSampler(units[i] - GL_TEXTURE0, samplerBindings[i]);
            }
        }
        gl.glActiveTexture(unit);
    }

    private void enabled(int capability, boolean value) {
        if (value) {
            gl.glEnable(capability);
        } else {
            gl.glDisable(capability);
        }
    }
}
