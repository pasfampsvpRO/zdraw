package com.projeto.zdraw.ar

import android.graphics.Bitmap
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class OverlayRenderer(
    private val onTextureCreated: (Int) -> Unit,
    private val onFrameStep: () -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    var isRightEye: Boolean = false

    @Volatile
    var ipdOffsetMeters: Float = 0.032f

    @Volatile
    var overlayAlpha: Float = 0.45f

    @Volatile
    var overlayScale: Float = 1.0f

    @Volatile
    var hasAnchor: Boolean = false

    @Volatile
    var showGuideWhenUnanchored: Boolean = true

    private val cameraTextureIdHolder = IntArray(1)
    private var cameraTextureId: Int = -1
    private var cameraProgram: Int = 0
    private var cameraTexUniformLoc: Int = -1

    private var decalTextureId: Int = -1
    private var decalProgram: Int = 0
    private var decalTexUniformLoc: Int = -1

    private var pendingBitmap: Bitmap? = null
    private val bitmapDirty = AtomicBoolean(false)
    private var aspectRatio: Float = 1.0f

    private var hasArMatrices: Boolean = false
    private val anchorMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val viewMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val projMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val eyeViewMatrix = FloatArray(16)
    private val scaledModelMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val tempMatrix = FloatArray(16)
    private val stateLock = Any()

    private val quadVertices: FloatBuffer = floatBufferOf(
        floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 0f, 1f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 0f, 1f
        )
    )

    private val texCoords: FloatBuffer = floatBufferOf(
        floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )
    )

    private val decalPlaneVertices: FloatBuffer = floatBufferOf(
        floatArrayOf(
            -0.5f, 0f, -0.5f, 1f,
             0.5f, 0f, -0.5f, 1f,
            -0.5f, 0f,  0.5f, 1f,
             0.5f, 0f,  0.5f, 1f
        )
    )

    private val decalTexCoords: FloatBuffer = floatBufferOf(
        floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )
    )

    fun setOverlayBitmap(bitmap: Bitmap) {
        synchronized(stateLock) {
            pendingBitmap = bitmap
            aspectRatio = if (bitmap.height > 0) {
                (bitmap.width.toFloat() / bitmap.height.toFloat()).coerceIn(0.25f, 4.0f)
            } else {
                1.0f
            }
            bitmapDirty.set(true)
        }
    }

    fun updateArMatrices(
        anchorModelMatrix: FloatArray?,
        cameraViewMatrix: FloatArray?,
        cameraProjMatrix: FloatArray?,
        anchored: Boolean
    ) {
        synchronized(stateLock) {
            hasAnchor = anchored && anchorModelMatrix != null
            if (anchorModelMatrix != null && anchorModelMatrix.size == 16) {
                System.arraycopy(anchorModelMatrix, 0, anchorMatrix, 0, 16)
            }
            if (cameraViewMatrix != null && cameraViewMatrix.size == 16) {
                System.arraycopy(cameraViewMatrix, 0, viewMatrix, 0, 16)
                hasArMatrices = true
            }
            if (cameraProjMatrix != null && cameraProjMatrix.size == 16) {
                System.arraycopy(cameraProjMatrix, 0, projMatrix, 0, 16)
            }
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glGenTextures(1, cameraTextureIdHolder, 0)
        cameraTextureId = cameraTextureIdHolder[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        cameraProgram = buildProgram(
            vertexSrc = """
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = aTexCoord;
                }
            """.trimIndent(),
            fragmentSrc = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTexture;
                varying vec2 vTexCoord;
                void main() {
                    gl_FragColor = texture2D(uTexture, vTexCoord);
                }
            """.trimIndent()
        )
        cameraTexUniformLoc = GLES20.glGetUniformLocation(cameraProgram, "uTexture")

        val decalTexHolder = IntArray(1)
        GLES20.glGenTextures(1, decalTexHolder, 0)
        decalTextureId = decalTexHolder[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, decalTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        decalProgram = buildProgram(
            vertexSrc = """
                uniform mat4 uMvpMatrix;
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = uMvpMatrix * aPosition;
                    vTexCoord = aTexCoord;
                }
            """.trimIndent(),
            fragmentSrc = """
                precision mediump float;
                uniform sampler2D uTexture;
                uniform float uAlpha;
                varying vec2 vTexCoord;
                void main() {
                    vec4 texColor = texture2D(uTexture, vTexCoord);
                    gl_FragColor = vec4(texColor.rgb, texColor.a * uAlpha);
                }
            """.trimIndent()
        )
        decalTexUniformLoc = GLES20.glGetUniformLocation(decalProgram, "uTexture")

        // Força reenvio da textura caso o contexto OpenGL tenha sido recriado
        synchronized(stateLock) {
            if (pendingBitmap != null) {
                bitmapDirty.set(true)
            }
        }

        onTextureCreated(cameraTextureId)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        onFrameStep()
        uploadPendingBitmapIfNeeded()

        GLES20.glClearColor(0.05f, 0.05f, 0.08f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        drawCameraBackground()

        if (decalTextureId > 0 && decalProgram != 0) {
            if (hasAnchor && hasArMatrices) {
                drawAnchoredDecal()
            } else if (showGuideWhenUnanchored) {
                drawGuideDecal()
            }
        }
    }

    private fun uploadPendingBitmapIfNeeded() {
        if (!bitmapDirty.compareAndSet(true, false)) return
        val bmp = synchronized(stateLock) { pendingBitmap } ?: return
        if (decalTextureId <= 0 || bmp.isRecycled) return

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, decalTextureId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
    }

    private fun drawCameraBackground() {
        if (cameraTextureId <= 0 || cameraProgram == 0) return

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(cameraProgram)

        val posLoc = GLES20.glGetAttribLocation(cameraProgram, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(cameraProgram, "aTexCoord")

        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 4, GLES20.GL_FLOAT, false, 0, quadVertices)

        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        if (cameraTexUniformLoc >= 0) {
            GLES20.glUniform1i(cameraTexUniformLoc, 0)
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    private fun drawGuideDecal() {
        val ratio: Float
        synchronized(stateLock) {
            ratio = aspectRatio
        }
        val baseScale = overlayScale.coerceIn(0.3f, 2.5f) * 0.65f
        val scaleX = if (ratio >= 1f) baseScale else baseScale * ratio
        val scaleY = if (ratio >= 1f) baseScale / ratio else baseScale

        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f)

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(decalProgram)

        val mvpLoc = GLES20.glGetUniformLocation(decalProgram, "uMvpMatrix")
        val alphaLoc = GLES20.glGetUniformLocation(decalProgram, "uAlpha")
        val posLoc = GLES20.glGetAttribLocation(decalProgram, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(decalProgram, "aTexCoord")

        GLES20.glUniformMatrix4fv(mvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniform1f(alphaLoc, overlayAlpha.coerceIn(0.05f, 1.0f))

        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 4, GLES20.GL_FLOAT, false, 0, quadVertices)

        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, decalTextureId)
        if (decalTexUniformLoc >= 0) {
            GLES20.glUniform1i(decalTexUniformLoc, 0)
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawAnchoredDecal() {
        val model = FloatArray(16)
        val view = FloatArray(16)
        val proj = FloatArray(16)
        val active: Boolean
        val ratio: Float

        synchronized(stateLock) {
            active = hasAnchor && hasArMatrices
            ratio = aspectRatio
            System.arraycopy(anchorMatrix, 0, model, 0, 16)
            System.arraycopy(viewMatrix, 0, view, 0, 16)
            System.arraycopy(projMatrix, 0, proj, 0, 16)
        }
        if (!active) return

        // Base de ~0,297 m (largura A4 em metros) ajustada pela proporção da imagem e escala
        val baseWidthMeters = 0.297f * overlayScale.coerceIn(0.2f, 4.0f)
        val scaleX = baseWidthMeters
        val scaleZ = baseWidthMeters / ratio.coerceAtLeast(0.25f)

        val localScale = FloatArray(16).apply {
            Matrix.setIdentityM(this, 0)
            Matrix.scaleM(this, 0, scaleX, 1f, scaleZ)
        }
        Matrix.multiplyMM(scaledModelMatrix, 0, model, 0, localScale, 0)

        // Deslocamento simétrico de IPD no espaço da câmera para SBS/VR
        val eyeShift = if (isRightEye) -ipdOffsetMeters * 0.5f else ipdOffsetMeters * 0.5f
        Matrix.setIdentityM(eyeViewMatrix, 0)
        Matrix.translateM(eyeViewMatrix, 0, eyeShift, 0f, 0f)
        Matrix.multiplyMM(eyeViewMatrix, 0, eyeViewMatrix, 0, view, 0)

        Matrix.multiplyMM(tempMatrix, 0, eyeViewMatrix, 0, scaledModelMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, proj, 0, tempMatrix, 0)

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(decalProgram)

        val mvpLoc = GLES20.glGetUniformLocation(decalProgram, "uMvpMatrix")
        val alphaLoc = GLES20.glGetUniformLocation(decalProgram, "uAlpha")
        val posLoc = GLES20.glGetAttribLocation(decalProgram, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(decalProgram, "aTexCoord")

        GLES20.glUniformMatrix4fv(mvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniform1f(alphaLoc, overlayAlpha.coerceIn(0.05f, 1.0f))

        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 4, GLES20.GL_FLOAT, false, 0, decalPlaneVertices)

        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, decalTexCoords)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, decalTextureId)
        if (decalTexUniformLoc >= 0) {
            GLES20.glUniform1i(decalTexUniformLoc, 0)
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        return GLES20.glCreateProgram().also { program ->
            GLES20.glAttachShader(program, vShader)
            GLES20.glAttachShader(program, fShader)
            GLES20.glLinkProgram(program)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
        }
    }

    private fun floatBufferOf(values: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }
    }
}
