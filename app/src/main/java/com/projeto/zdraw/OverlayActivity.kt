package com.projeto.zdraw

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.ar.core.ArCoreApk
import com.google.ar.core.exceptions.UnavailableException
import com.projeto.zdraw.ar.ArSessionManager
import com.projeto.zdraw.ar.SurfaceMode
import com.projeto.zdraw.databinding.ActivityOverlayBinding
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class OverlayActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_URI = "extra_image_uri"
        const val EXTRA_IMAGE_NAME = "extra_image_name"
        const val EXTRA_SURFACE_MODE = "extra_surface_mode"
        const val EXTRA_LOCKED = "extra_locked"
    }

    private lateinit var binding: ActivityOverlayBinding
    private lateinit var arManager: ArSessionManager

    private var imageUri: Uri? = null
    private var imageName: String = "imagem"
    private var surfaceMode: SurfaceMode = SurfaceMode.HORIZONTAL
    private var isLocked: Boolean = false
    private var arReady: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityOverlayBinding.inflate(layoutInflater)
        setContentView(binding.root)

        arManager = ArSessionManager(this)

        val uriString = intent.getStringExtra(EXTRA_IMAGE_URI)
        imageUri = uriString?.let { Uri.parse(it) }
        imageName = intent.getStringExtra(EXTRA_IMAGE_NAME) ?: "imagem"
        val modeName = intent.getStringExtra(EXTRA_SURFACE_MODE) ?: SurfaceMode.HORIZONTAL.name
        surfaceMode = runCatching { SurfaceMode.valueOf(modeName) }.getOrDefault(SurfaceMode.HORIZONTAL)
        isLocked = intent.getBooleanExtra(EXTRA_LOCKED, false)

        arManager.setSurfaceMode(surfaceMode)

        loadOverlayBitmap()
        setupGlViews()
        setupControls()
        updateInfoText()
    }

    private fun loadOverlayBitmap() {
        val uri = imageUri ?: return
        val bitmap: Bitmap? = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }.getOrNull()

        if (bitmap == null) {
            Toast.makeText(this, "Falha ao carregar imagem na vista SBS", Toast.LENGTH_LONG).show()
            return
        }

        binding.ivOverlayLeft.setImageBitmap(bitmap)
        binding.ivOverlayRight.setImageBitmap(bitmap)
    }

    private fun setupGlViews() {
        listOf(binding.glSurfaceLeft, binding.glSurfaceRight).forEach { glView ->
            glView.setEGLContextClientVersion(2)
            glView.setRenderer(CameraBackgroundRenderer())
            glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
    }

    private fun setupControls() {
        binding.btnBackSetup.setOnClickListener {
            finish()
        }

        binding.btnToggleLockOverlay.setOnClickListener {
            if (!isLocked) {
                isLocked = true
                Toast.makeText(this, "Bloqueio ativado (toque no plano no próximo passo)", Toast.LENGTH_SHORT).show()
            } else {
                arManager.unlockAnchor()
                isLocked = false
                Toast.makeText(this, "Desbloqueado — procura retomada", Toast.LENGTH_SHORT).show()
            }
            updateInfoText()
        }

        binding.seekOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val alpha = (progress / 100f).coerceIn(0.05f, 1.0f)
                binding.ivOverlayLeft.alpha = alpha
                binding.ivOverlayRight.alpha = alpha
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val scale = (progress / 100f).coerceIn(0.3f, 2.5f)
                binding.ivOverlayLeft.scaleX = scale
                binding.ivOverlayLeft.scaleY = scale
                binding.ivOverlayRight.scaleX = scale
                binding.ivOverlayRight.scaleY = scale
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun updateInfoText() {
        val lockLabel = if (isLocked) "BLOQUEADO" else "LIVRE"
        val arLabel = if (arReady) "ARCore OK" else "Modo fallback"
        binding.tvOverlayInfo.text = "SBS | $arLabel | ${surfaceMode.name} | $lockLabel | $imageName"
        binding.btnToggleLockOverlay.text = if (isLocked) "Desbloquear" else "Bloquear"
    }

    override fun onResume() {
        super.onResume()
        binding.glSurfaceLeft.onResume()
        binding.glSurfaceRight.onResume()

        try {
            val installStatus = ArCoreApk.getInstance().requestInstall(this, true)
            if (installStatus == ArCoreApk.InstallStatus.INSTALLED) {
                val session = arManager.session ?: arManager.createSession()
                session.resume()
                arReady = true
            }
        } catch (_: UnavailableException) {
            arReady = false
        } catch (_: SecurityException) {
            arReady = false
        }
        updateInfoText()
    }

    override fun onPause() {
        runCatching { arManager.session?.pause() }
        binding.glSurfaceRight.onPause()
        binding.glSurfaceLeft.onPause()
        super.onPause()
    }

    private class CameraBackgroundRenderer : GLSurfaceView.Renderer {
        private var textureId: Int = -1
        private var programId: Int = 0

        private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f, 0f, 1f,
                         1f, -1f, 0f, 1f,
                        -1f,  1f, 0f, 1f,
                         1f,  1f, 0f, 1f
                    )
                )
                position(0)
            }

        private val texCoords: FloatBuffer = ByteBuffer.allocateDirect(4 * 2 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        0f, 1f,
                        1f, 1f,
                        0f, 0f,
                        1f, 0f
                    )
                )
                position(0)
            }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            val vertexShader = compileShader(
                GLES20.GL_VERTEX_SHADER,
                """
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = aTexCoord;
                }
                """.trimIndent()
            )
            val fragmentShader = compileShader(
                GLES20.GL_FRAGMENT_SHADER,
                """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTexture;
                varying vec2 vTexCoord;
                void main() {
                    gl_FragColor = texture2D(uTexture, vTexCoord);
                }
                """.trimIndent()
            )
            programId = GLES20.glCreateProgram().also { prog ->
                GLES20.glAttachShader(prog, vertexShader)
                GLES20.glAttachShader(prog, fragmentShader)
                GLES20.glLinkProgram(prog)
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClearColor(0.05f, 0.05f, 0.08f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(programId)
            val posLoc = GLES20.glGetAttribLocation(programId, "aPosition")
            val texLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")

            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 4, GLES20.GL_FLOAT, false, 0, quadVertices)

            GLES20.glEnableVertexAttribArray(texLoc)
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(posLoc)
            GLES20.glDisableVertexAttribArray(texLoc)
        }

        private fun compileShader(type: Int, source: String): Int {
            return GLES20.glCreateShader(type).also { shader ->
                GLES20.glShaderSource(shader, source)
                GLES20.glCompileShader(shader)
            }
        }
    }
}
