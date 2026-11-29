package com.groundzero.app.render

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.FloatBuffer

/** Draws the ARCore camera image (or a dark void in preview mode) as a full-screen quad. */
class BackgroundRenderer {
    var cameraTextureId = 0; private set
    private var camProgram = 0
    private var voidProgram = 0
    private val ndcQuad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val quadBuf: FloatBuffer = Gl.floatBuffer(ndcQuad)
    private val uvBuf: FloatBuffer = Gl.floatBuffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
    private val voidUv: FloatBuffer = Gl.floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun create() {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        cameraTextureId = t[0]
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES30.glBindTexture(target, cameraTextureId)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        camProgram = Gl.program(Shaders.BG_VS, Shaders.BG_FS)
        voidProgram = Gl.program(Shaders.BG_VS, Shaders.VOID_FS)
    }

    fun drawCamera(frame: Frame) {
        if (frame.hasDisplayGeometryChanged()) {
            quadBuf.position(0)
            uvBuf.position(0)
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quadBuf,
                Coordinates2d.TEXTURE_NORMALIZED, uvBuf,
            )
            quadBuf.position(0)
            uvBuf.position(0)
        }
        if (frame.timestamp == 0L) return
        draw(camProgram, uvBuf) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(camProgram, "u_tex"), 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(camProgram, "u_dim"), 0.78f)
        }
    }

    fun drawVoid() = draw(voidProgram, voidUv) {}

    private inline fun draw(program: Int, uv: FloatBuffer, setup: () -> Unit) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(program)
        setup()
        quadBuf.position(0); uv.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quadBuf)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, uv)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glDepthMask(true)
    }
}
