package com.projeto.zdraw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Plane
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.UnavailableException
import com.projeto.zdraw.ar.ArSessionManager
import com.projeto.zdraw.ar.OverlayRenderer
import com.projeto.zdraw.ar.SurfaceMode
import com.projeto.zdraw.databinding.ActivitySetupAnchorBinding
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class SetupAnchorActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_URI = "extra_image_uri"
        const val EXTRA_IMAGE_NAME = "extra_image_name"
        const val EXTRA_SURFACE_MODE = "extra_surface_mode"
        const val EXTRA_SCALE = "extra_scale"
        const val EXTRA_OPACITY = "extra_opacity"
        const val EXTRA_ANCHORED = "extra_anchored"
        const val EXTRA_LOCKED = "extra_locked"
    }

    private lateinit var binding: ActivitySetupAnchorBinding
    private lateinit var arManager: ArSessionManager
    private lateinit var renderer: OverlayRenderer

    private var imageUri: Uri? = null
    private var imageName: String = "imagem"
    private var surfaceMode: SurfaceMode = SurfaceMode.HORIZONTAL

    private var currentScale: Float = 1.0f
    private var currentOpacity: Float = 0.45f
    private var isAnchored: Boolean = false
    private var isLocked: Boolean = false

    @Volatile
    private var isActivityActive: Boolean = false

    @Volatile
    private var arReady: Boolean = false

    private var activeAnchor: Anchor? = null
    private val anchorMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)

    private val sharedTextureId = AtomicInteger(-1)
    private val hasNewFallbackFrame = AtomicBoolean(false)
    private val frameLock = Any()
    private var lastUpdateMs: Long = 0L

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var fallbackSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null

    private lateinit var gestureDetector: GestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivitySetupAnchorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        arManager = ArSessionManager(this)

        imageUri = intent.getStringExtra(EXTRA_IMAGE_URI)?.let { Uri.parse(it) }
        imageName = intent.getStringExtra(EXTRA_IMAGE_NAME) ?: "imagem"
        val modeName = intent.getStringExtra(EXTRA_SURFACE_MODE) ?: SurfaceMode.HORIZONTAL.name
        surfaceMode = runCatching { SurfaceMode.valueOf(modeName) }.getOrDefault(SurfaceMode.HORIZONTAL)
        currentScale = intent.getFloatExtra(EXTRA_SCALE, 1.0f).coerceIn(0.3f, 2.5f)
        currentOpacity = intent.getFloatExtra(EXTRA_OPACITY, 0.45f).coerceIn(0.05f, 1.0f)
        isLocked = intent.getBooleanExtra(EXTRA_LOCKED, false)

        arManager.setSurfaceMode(surfaceMode)

        setupRenderer()
        setupTouchGesture()
        loadImage()
        setupControls()
        syncLabelsAndLock()
    }

    private fun setupRenderer() {
        renderer = OverlayRenderer(
            onTextureCreated = { texId ->
                if (sharedTextureId.compareAndSet(-1, texId)) {
                    runOnUiThread { attachTextureToArOrFallback() }
                }
            },
            onFrameStep = { stepFrame() }
        ).apply {
            isRightEye = false
            ipdOffsetMeters = 0f
            overlayAlpha = currentOpacity
            overlayScale = currentScale
            showGuideWhenUnanchored = true
        }

        binding.glSetupSurface.apply {
            setEGLContextClientVersion(2)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
    }

    private fun stepFrame() {
        if (!isActivityActive) return
        synchronized(frameLock) {
            val now = System.currentTimeMillis()
            if (now - lastUpdateMs < 16L) return@synchronized
            lastUpdateMs = now

            if (arReady) {
                val session = arManager.session ?: return@synchronized
                runCatching {
                    val frame = session.update()
                    val camera = frame.camera
                    if (camera.trackingState == TrackingState.TRACKING) {
                        camera.getViewMatrix(viewMatrix, 0)
                        camera.getProjectionMatrix(projMatrix, 0, 0.1f, 100f)

                        val anchor = activeAnchor
                        val anchored = anchor != null && anchor.trackingState == TrackingState.TRACKING
                        if (anchored) {
                            anchor!!.pose.toMatrix(anchorMatrix, 0)
                        }
                        isAnchored = anchored

                        renderer.updateArMatrices(
                            anchorModelMatrix = if (anchored) anchorMatrix else null,
                            cameraViewMatrix = viewMatrix,
                            cameraProjMatrix = projMatrix,
                            anchored = anchored
                        )
                    }
                }
            } else if (hasNewFallbackFrame.compareAndSet(true, false)) {
                runCatching { fallbackSurfaceTexture?.updateTexImage() }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGesture() {
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isLocked) {
                    Toast.makeText(
                        this@SetupAnchorActivity,
                        "Desbloqueie para reposicionar a âncora",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }
                if (!arReady) {
                    isAnchored = true
                    Toast.makeText(
                        this@SetupAnchorActivity,
                        "Posição marcada em modo guia — toque em Travar ou abrir AR / SBS",
                        Toast.LENGTH_SHORT
                    ).show()
                    syncLabelsAndLock()
                    return true
                }
                placeAnchorAt(e.x, e.y)
                return true
            }
        })

        binding.glSetupSurface.setOnTouchListener { view, event ->
            gestureDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP) {
                view.performClick()
            }
            true
        }
    }

    private fun placeAnchorAt(screenX: Float, screenY: Float) {
        if (!arReady || !isActivityActive) return
        val session = arManager.session ?: return
        synchronized(frameLock) {
            runCatching {
                val frame = session.update()
                if (frame.camera.trackingState != TrackingState.TRACKING) return@runCatching

                val hits = frame.hitTest(screenX, screenY)
                val targetHit = hits.firstOrNull { hit ->
                    val trackable = hit.trackable
                    if (trackable is Plane && trackable.trackingState == TrackingState.TRACKING) {
                        when (surfaceMode) {
                            SurfaceMode.HORIZONTAL -> trackable.type != Plane.Type.VERTICAL
                            SurfaceMode.VERTICAL -> trackable.type == Plane.Type.VERTICAL
                        }
                    } else {
                        false
                    }
                } ?: hits.firstOrNull { it.trackable is Plane }

                if (targetHit == null) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "Nenhum plano detetado — mova o aparelho sobre a folha",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@runCatching
                }

                activeAnchor?.detach()
                activeAnchor = targetHit.createAnchor()
                isAnchored = true

                runOnUiThread {
                    syncLabelsAndLock()
                    Toast.makeText(
                        this,
                        "Âncora criada — ajuste se quiser e clique em Travar",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun loadImage() {
        val uri = imageUri ?: return
        val bitmap: Bitmap? = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }.getOrNull()

        if (bitmap == null) {
            Toast.makeText(this, "Falha ao carregar imagem", Toast.LENGTH_LONG).show()
            return
        }

        binding.ivSetupGuide.setImageBitmap(bitmap)
        renderer.setOverlayBitmap(bitmap)
    }

    private fun setupControls() {
        binding.seekSetupScale.progress = (currentScale * 100f).toInt().coerceIn(30, 250)
        binding.seekSetupOpacity.progress = (currentOpacity * 100f).toInt().coerceIn(5, 100)

        binding.btnTogglePanel.setOnClickListener {
            val isVisible = binding.panelControls.visibility == View.VISIBLE
            binding.panelControls.visibility = if (isVisible) View.GONE else View.VISIBLE
            binding.btnTogglePanel.text = if (isVisible) "Menu" else "Fechar"
        }

        binding.seekSetupScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (isLocked) return
                currentScale = (progress / 100f).coerceIn(0.3f, 2.5f)
                renderer.overlayScale = currentScale
                binding.ivSetupGuide.scaleX = currentScale
                binding.ivSetupGuide.scaleY = currentScale
                syncLabelsAndLock()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekSetupOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                currentOpacity = (progress / 100f).coerceIn(0.05f, 1.0f)
                renderer.overlayAlpha = currentOpacity
                binding.ivSetupGuide.alpha = currentOpacity
                syncLabelsAndLock()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnBackMain.setOnClickListener {
            finish()
        }

        binding.btnToggleAnchorLock.setOnClickListener {
            if (!isLocked) {
                isLocked = true
                Toast.makeText(this, "Escala e âncora travadas", Toast.LENGTH_SHORT).show()
            } else {
                activeAnchor?.detach()
                activeAnchor = null
                arManager.unlockAnchor()
                isAnchored = false
                isLocked = false
                renderer.updateArMatrices(null, null, null, anchored = false)
                Toast.makeText(this, "Desbloqueado para reajustar", Toast.LENGTH_SHORT).show()
            }
            syncLabelsAndLock()
        }

        binding.btnOpenArSbs.setOnClickListener {
            val intent = Intent(this, OverlayActivity::class.java).apply {
                putExtra(OverlayActivity.EXTRA_IMAGE_URI, imageUri?.toString())
                putExtra(OverlayActivity.EXTRA_IMAGE_NAME, imageName)
                putExtra(OverlayActivity.EXTRA_SURFACE_MODE, surfaceMode.name)
                putExtra(EXTRA_SCALE, currentScale)
                putExtra(EXTRA_OPACITY, currentOpacity)
                putExtra(EXTRA_ANCHORED, isAnchored || activeAnchor != null)
                putExtra(OverlayActivity.EXTRA_LOCKED, isLocked)
            }
            startActivity(intent)
        }
    }

    private fun syncLabelsAndLock() {
        binding.seekSetupScale.isEnabled = !isLocked
        binding.seekSetupScale.alpha = if (isLocked) 0.4f else 1.0f

        binding.tvScaleLabel.text = "Escala: ${(currentScale * 100f).toInt()}%"
        binding.tvOpacityLabel.text = "Opacidade: ${(currentOpacity * 100f).toInt()}%"
        binding.btnToggleAnchorLock.text = if (isLocked) "Desbloquear" else "Ancorar / Travar"

        val modeLabel = if (arReady) "ARCore" else "Camera2"
        val anchorLabel = if (isAnchored || activeAnchor != null) "ANCORADO" else "SEM ÂNCORA"
        val lockLabel = if (isLocked) "TRAVADO" else "LIVRE"
        binding.tvSetupStatus.text = "$modeLabel | $anchorLabel | $lockLabel | $imageName"
    }

    override fun onResume() {
        super.onResume()
        isActivityActive = true
        startCameraThread()
        binding.glSetupSurface.onResume()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            arReady = false
            syncLabelsAndLock()
            return
        }

        arReady = false
        try {
            val installStatus = ArCoreApk.getInstance().requestInstall(this, true)
            if (installStatus == ArCoreApk.InstallStatus.INSTALLED) {
                val session = arManager.session ?: arManager.createSession()
                val config = Config(session).apply {
                    planeFindingMode = when (surfaceMode) {
                        SurfaceMode.HORIZONTAL -> Config.PlaneFindingMode.HORIZONTAL
                        SurfaceMode.VERTICAL -> Config.PlaneFindingMode.VERTICAL
                    }
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                }
                session.configure(config)
                val texId = sharedTextureId.get()
                if (texId > 0) {
                    session.setCameraTextureName(texId)
                }
                session.resume()
                arReady = true
            }
        } catch (_: UnavailableException) {
            arReady = false
        } catch (_: SecurityException) {
            arReady = false
        } catch (_: RuntimeException) {
            arReady = false
        }

        if (!arReady) {
            binding.ivSetupGuide.visibility = View.VISIBLE
            startCamera2Fallback()
        } else {
            binding.ivSetupGuide.visibility = View.GONE
        }
        syncLabelsAndLock()
    }

    private fun attachTextureToArOrFallback() {
        val texId = sharedTextureId.get()
        if (texId <= 0 || !isActivityActive) return

        if (arReady) {
            runCatching { arManager.session?.setCameraTextureName(texId) }
        } else if (cameraDevice == null && captureSession == null) {
            startCamera2Fallback()
        }
    }

    private fun selectMainBackCameraId(manager: CameraManager): String? {
        val backIds = manager.cameraIdList.filter { id ->
            val chars = manager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        if (backIds.isEmpty()) return null

        return backIds.minByOrNull { id ->
            val chars = manager.getCameraCharacteristics(id)
            val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            focals?.minOrNull() ?: Float.MAX_VALUE
        }
    }

    private fun startCamera2Fallback() {
        val texId = sharedTextureId.get()
        if (texId <= 0 || cameraDevice != null || !isActivityActive) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val manager = getSystemService(CameraManager::class.java) ?: return
        val backCameraId = selectMainBackCameraId(manager) ?: manager.cameraIdList.firstOrNull() ?: return

        val previewSize = choosePreviewSize(
            manager = manager,
            cameraId = backCameraId,
            viewW = binding.glSetupSurface.width,
            viewH = binding.glSetupSurface.height
        )
        val surfaceTexture = SurfaceTexture(texId).apply {
            setDefaultBufferSize(previewSize.width, previewSize.height)
            setOnFrameAvailableListener({
                if (isActivityActive) {
                    hasNewFallbackFrame.set(true)
                }
            }, cameraHandler)
        }
        fallbackSurfaceTexture = surfaceTexture
        val surface = Surface(surfaceTexture)
        previewSurface = surface

        runCatching {
            manager.openCamera(backCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!isActivityActive) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    device.createCaptureSession(
                        listOf(surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (!isActivityActive) {
                                    session.close()
                                    return
                                }
                                captureSession = session
                                runCatching {
                                    session.setRepeatingRequest(requestBuilder.build(), null, cameraHandler)
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                        },
                        cameraHandler
                    )
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        }
    }

    private fun choosePreviewSize(manager: CameraManager, cameraId: String, viewW: Int, viewH: Int): Size {
        val chars = manager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            ?: map?.getOutputSizes(ImageFormat.YUV_420_888)
            ?: return Size(1280, 720)

        val safeW = viewW.takeIf { it > 0 } ?: 1920
        val safeH = viewH.takeIf { it > 0 } ?: 1080
        val targetRatio = maxOf(safeW, safeH).toFloat() / maxOf(1, minOf(safeW, safeH))

        val pool = sizes.filter { it.width in 640..1920 && it.height in 480..1080 }
            .ifEmpty { sizes.toList() }

        return pool.minWithOrNull(
            compareBy<Size> { size ->
                val ratio = maxOf(size.width, size.height).toFloat() / maxOf(1, minOf(size.width, size.height))
                abs(ratio - targetRatio)
            }.thenByDescending { it.width * it.height }
        ) ?: Size(1280, 720)
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("ZDrawSetupCam").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopCamera2Fallback() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        runCatching { fallbackSurfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { fallbackSurfaceTexture?.release() }
        fallbackSurfaceTexture = null
        hasNewFallbackFrame.set(false)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(500) }
        cameraThread = null
        cameraHandler = null
    }

    override fun onPause() {
        isActivityActive = false
        arReady = false
        runCatching { arManager.session?.pause() }
        synchronized(frameLock) {
            activeAnchor?.detach()
            activeAnchor = null
        }
        binding.glSetupSurface.onPause()
        stopCamera2Fallback()
        stopCameraThread()
        sharedTextureId.set(-1)
        super.onPause()
    }
}
