package club.heiqi.uilib.host.client.gl;

import club.heiqi.uilib.host.client.font.context.FontRenderContext;
import club.heiqi.uilib.ui.render.batch.OrderedQuadBatch;
import java.nio.ByteBuffer;

/**
 * 宿主program的有界顶点提交；接收有序载荷，借用program/pass与资源纹理。
 * provider 每次创建独立实例，由单个 backend 缓存并在有效 GL 上下文线程关闭。
 */
public interface GlVertexProducer extends AutoCloseable {
    /** 虚拟驱动若无法保证同一帧内先绘制后覆写的次序，每批须使用独立存储。 */
    interface StreamDriver extends GlApi {
        boolean requiresFreshVertexStorage();
    }

    /** 上传当前 VBO 的完整一批顶点。局部更新须保留原存储，不能走此入口。 */
    static void uploadBatch(GlApi gl, ByteBuffer vertices) {
        if (gl instanceof StreamDriver && ((StreamDriver) gl).requiresFreshVertexStorage()) {
            gl.glBufferData(GlTokens.GL_ARRAY_BUFFER, vertices.remaining(), GlTokens.GL_STREAM_DRAW);
        }
        gl.glBufferSubData(GlTokens.GL_ARRAY_BUFFER, 0, vertices);
    }

    /** 每个短 pass 内匹配当前顶点布局；宿主虚拟状态通过 scope 同步。 */
    void configure(GlProgramScope scope);

    /** 一次上传并按原draw顺序提交，返回实际上传字节数。
     * 顶点采样读取各点s0/t0至s3/t3，颜色读取colorChannel(vertex, channel)，共同保留裁剪插值；
     * u0/v0/u1/v1及color供旧矩形单色入口使用。 */
    long consume(
            OrderedQuadBatch batch,
            GlProgramScope scope,
            FontRenderContext context,
            GlQuadRenderer.ResourceProvider resources);

    /** 在所属有效上下文释放自身GPU资源，短pass由scope所有者关闭。 */
    @Override
    void close();
}
