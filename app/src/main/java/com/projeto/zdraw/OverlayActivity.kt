package com.projeto.zdraw

import android.Manifest
import android.annotation.SuppressLint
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
import android.util.Log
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
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.TrackingState
import com.projeto.zdraw.ar.ArSessionManager
import com.projeto.zdraw.ar.OverlayRenderer
import com.projeto.zdraw.ar.SurfaceMode
import com.projeto.zdraw.databinding.ActivityOverlayBinding
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class OverlayActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ZDrawOverlay"
        const val EXTRA_IMAGE_URI = "extra_image_uri"
        const val EXTRA_IMAGE_NAME = "extra_image_name"
        const val EXTRA_SURFACE_MODE = "extra_surface_mode"
        const val EXTRA_LOCKED = "extra_locked"
    }

    private lateinit var binding: ActivityOverlayBinding
    private lateinit var arManager: ArSessionManager

    private lateinit var leftRenderer: OverlayRenderer
    private lateinit var rightRenderer: OverlayRenderer

    private var imageUri: Uri? = null
    private var imageName: String = "imagem"
    private var surfaceMode: SurfaceMode = SurfaceMode.HORIZONTAL
    private var initialScale: Float = 1.0f
    private var initialOpacity: Float = 0.45f
    private var wasAnchoredInSetup: Boolean = false
    private var isLocked: Boolean = false
    private var isVrMode: Boolean = false

    @Volatile
    private var isActivityActive: Boolean = false

    @Volatile
    private var arReady: Boolean = false

    @Volatile
    private var isTrackingHealthy: Boolean = false

    private var activeAnchor: Anchor? = null
    private var hasAnchorMatrix: Boolean = false
    private var latestFrame: Frame? = null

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

        binding = ActivityOverlayBinding.inflate(layoutInflater)
        setContentView(binding.root)

        arManager = ArSessionManager(this)

        val uriString = intent.getStringExtra(EXTRA_IMAGE_URI)
        imageUri = uriString?.let { Uri.parse(it) }
        imageName = intent.getStringExtra(EXTRA_IMAGE_NAME) ?: "imagem"
        val modeName = intent.getStringExtra(EXTRA_SURFACE_MODE) ?: SurfaceMode.HORIZONTAL.name
        surfaceMode = runCatching { SurfaceMode.valueOf(modeName) }.getOrDefault(SurfaceMode.HORIZONTAL)
        initialScale = intent.getFloatExtra(SetupAnchorActivity.EXTRA_SCALE, 1.0f).coerceIn(0.3f, 2.5f)
        initialOpacity = intent.getFloatExtra(SetupAnchorActivity.EXTRA_OPACITY, 0.45f).coerceIn(0.05f, 1.0f)
        wasAnchoredInSetup = intent.getBooleanExtra(SetupAnchorActivity.EXTRA_ANCHORED, false)
        isLocked = intent.getBooleanExtra(EXTRA_LOCKED, false)

        arManager.setSurfaceMode(surfaceMode)

        setupRenderers()
        applyVrModeVisibility()
        setupTouchAnchorGesture()
        loadOverlayBitmap()
        setupControls()
        applyLockStateToControls()
        updateInfoText()
    }

    private fun setupRenderers() {
        val scaleProgress = (initialScale * 100f).toInt().coerceIn(30, 250)
        val opacityProgress = (initialOpacity * 100f).toInt().coerceIn(5, 100)
        binding.seekScale.progress = scaleProgress
        binding.seekOpacity.progress = opacityProgress

        leftRenderer = OverlayRenderer(
            onTextureCreated = { texId ->
                if (sharedTextureId.compareAndSet(-1, texId)) {
                    runOnUiThread { attachTextureToArOrFallback() }
                }
            },
            onFrameStep = { stepFrame(isPrimaryEye = true) }
        ).apply {
            isRightEye = false
            overlayAlpha = initialOpacity
            overlayScale = initialScale
            hasAnchor = wasAnchoredInSetup
        }

        rightRenderer = OverlayRenderer(
            onTextureCreated = { texId ->
                if (sharedTextureId.compareAndSet(-1, texId)) {
                    runOnUiThread { attachTextureToArOrFallback() }
                }
            },
            onFrameStep = { stepFrame(isPrimaryEye = false) }
        ).apply {
            isRightEye = true
            overlayAlpha = initialOpacity
            overlayScale = initialScale
            hasAnchor = wasAnchoredInSetup
        }

        binding.glSurfaceLeft.apply {
            setEGLContextClientVersion(2)
            preserveEGLContextOnPause = true
            setRenderer(leftRenderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }

        binding.glSurfaceRight.apply {
            setEGLContextClientVersion(2)
            preserveEGLContextOnPause = true
            setRenderer(rightRenderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
    }

    private fun applyVrModeVisibility() {
        val rightVisibility = if (isVrMode) View.VISIBLE else View.GONE
        binding.glSurfaceRight.visibility = rightVisibility
        if (!arReady) {
            binding.ivOverlayRight.visibility = rightVisibility
        }
    }

    private fun stepFrame(isPrimaryEye: Boolean) {
        if (!isActivityActive) return

        synchronized(frameLock) {
            if (!isPrimaryEye && arReady) return@synchronized

            val now = System.currentTimeMillis()
            if (now - lastUpdateMs < 16L) return@synchronized
            lastUpdateMs = now

            if (arReady) {
                val session = arManager.session ?: return@synchronized
                val frame = runCatching { session.update() }
                    .onFailure { Log.e(TAG, "session.update falhou", it) }
                    .getOrNull() ?: return@synchronized
                latestFrame = frame

                val camera = frame.camera
                val trackingOk = camera.trackingState == TrackingState.TRACKING
                if (trackingOk != isTrackingHealthy) {
                    isTrackingHealthy = trackingOk
                    runOnUiThread { updateInfoText() }
                }

                if (trackingOk) {
                    runCatching {
                        camera.getViewMatrix(viewMatrix, 0)
                        camera.getProjectionMatrix(projMatrix, 0, 0.1f, 100f)

                        val anchor = activeAnchor
                        val anchoredNow = anchor != null && anchor.trackingState == TrackingState.TRACKING
                        if (anchoredNow) {
                            anchor!!.pose.toMatrix(anchorMatrix, 0)
                            hasAnchorMatrix = true
                        }

                        val useAnchor = hasAnchorMatrix || wasAnchoredInSetup
                        leftRenderer.updateArMatrices(
                            anchorModelMatrix = if (hasAnchorMatrix) anchorMatrix else null,
                            cameraViewMatrix = viewMatrix,
                            cameraProjMatrix = projMatrix,
                            anchored = useAnchor
                        )
                        rightRenderer.updateArMatrices(
                            anchorModelMatrix = if (hasAnchorMatrix) anchorMatrix else null,
                            cameraViewMatrix = viewMatrix,
                            cameraProjMatrix = projMatrix,
                            anchored = useAnchor
                        )
                    }.onFailure { Log.e(TAG, "Falha ao atualizar matrizes AR", it) }
                }
            } else if (hasNewFallbackFrame.compareAndSet(true, false)) {
                runCatching { fallbackSurfaceTexture?.updateTexImage() }
                    .onFailure { Log.e(TAG, "updateTexImage falhou", it) }
                if (isVrMode) {
                    binding.glSurfaceRight.requestRender()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchAnchorGesture() {
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isLocked) {
                    Toast.makeText(
                        this@OverlayActivity,
                        "Desbloqueie para reposicionar a âncora no plano",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }
                if (!arReady) {
                    Toast.makeText(
                        this@OverlayActivity,
                        "Modo guia Camera2 ativo — ajuste escala e opacidade",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }
                placeAnchorAt(e.x, e.y)
                return true
            }
        })

        val touchListener = View.OnTouchListener { view, event ->
            gestureDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP) {
                view.performClick()
            }
            true
        }
        binding.glSurfaceLeft.setOnTouchListener(touchListener)
        binding.glSurfaceRight.setOnTouchListener(touchListener)
    }

    private fun placeAnchorAt(screenX: Float, screenY: Float) {
        if (!arReady || !isActivityActive) return

        synchronized(frameLock) {
            val frame = latestFrame ?: return
            if (frame.camera.trackingState != TrackingState.TRACKING) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Aguarde o rastreamento do plano estabilizar",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return
            }

            runCatching {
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
                            "Nenhum plano detetado — mova o telemóvel sobre o papel",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@runCatching
                }

                activeAnchor?.detach()
                val newAnchor = targetHit.createAnchor()
                activeAnchor = newAnchor
                newAnchor.pose.toMatrix(anchorMatrix, 0)
                hasAnchorMatrix = true
                wasAnchoredInSetup = true

                runOnUiThread {
                    updateInfoText()
                    Toast.makeText(
                        this,
                        "Âncora criada — ajuste ou ative VR e depois Bloquear",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { Log.e(TAG, "Falha ao criar âncora", it) }
        }
    }

    private fun loadOverlayBitmap() {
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

        binding.ivOverlayLeft.setImageBitmap(bitmap)
        binding.ivOverlayRight.setImageBitmap(bitmap)
        binding.ivOverlayLeft.alpha = initialOpacity
        binding.ivOverlayRight.alpha = initialOpacity
        binding.ivOverlayLeft.scaleX = initialScale
        binding.ivOverlayLeft.scaleY = initialScale
        binding.ivOverlayRight.scaleX = initialScale
        binding.ivOverlayRight.scaleY = initialScale
        binding.ivOverlayLeft.visibility = View.GONE
        binding.ivOverlayRight.visibility = View.GONE

        leftRenderer.setOverlayBitmap(bitmap)
        rightRenderer.setOverlayBitmap(bitmap)
    }

    private fun setupControls() {
        binding.btnBackSetup.setOnClickListener {
            finish()
        }

        binding.btnToggleLockOverlay.setOnClickListener {
            if (!isLocked) {
                isLocked = true
                Toast.makeText(this, "Escala e âncora travadas", Toast.LENGTH_SHORT).show()
            } else {
                synchronized(frameLock) {
                    activeAnchor?.detach()
                    activeAnchor = null
                    hasAnchorMatrix = false
                    wasAnchoredInSetup = false
                }
                arManager.unlockAnchor()
                isLocked = false
                leftRenderer.updateArMatrices(null, null, null, anchored = false)
                rightRenderer.updateArMatrices(null, null, null, anchored = false)
                Toast.makeText(this, "Desbloqueado — ajuste e toque para ancorar", Toast.LENGTH_SHORT).show()
            }
            applyLockStateToControls()
            updateInfoText()
        }

        binding.seekOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val alpha = (progress / 100f).coerceIn(0.05f, 1.0f)
                leftRenderer.overlayAlpha = alpha
                rightRenderer.overlayAlpha = alpha
                binding.ivOverlayLeft.alpha = alpha
                binding.ivOverlayRight.alpha = alpha
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (isLocked) return
                val scale = (progress / 100f).coerceIn(0.3f, 2.5f)
                leftRenderer.overlayScale = scale
                rightRenderer.overlayScale = scale
                binding.ivOverlayLeft.scaleX = scale
                binding.ivOverlayLeft.scaleY = scale
                binding.ivOverlayRight.scaleX = scale
                binding.ivOverlayRight.scaleY = scale
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val vrButtonId = resources.getIdentifier("btnToggleVr", "id", packageName)
        if (vrButtonId != 0) {
            findViewById<View>(vrButtonId)?.setOnClickListener {
                isVrMode = !isVrMode
                applyVrModeVisibility()
                if (isVrMode && isActivityActive) {
                    binding.glSurfaceRight.onResume()
                    binding.glSurfaceRight.requestRender()
                } else {
                    binding.glSurfaceRight.onPause()
                }
                updateInfoText()
            }
        }
    }

    private fun applyLockStateToControls() {
        binding.seekScale.isEnabled = !isLocked
        binding.seekScale.alpha = if (isLocked) 0.4f else 1.0f
    }

    private fun updateInfoText() {
        val viewLabel = if (isVrMode) "VR" else "AR"
        val anchorLabel = when {
            activeAnchor != null -> "ANCORADO"
            hasAnchorMatrix || wasAnchoredInSetup -> "PRÉ-ANCORADO"
            else -> "GUIA"
        }
        val lockLabel = if (isLocked) "TRAVADO" else "LIVRE"
        val arLabel = if (arReady) "ARCore OK" else "Camera2 (ISO)"
        val trackLabel = if (arReady && !isTrackingHealthy) " | REPOSICIONE" else ""
        binding.tvOverlayInfo.text = "$viewLabel | $arLabel$trackLabel | $anchorLabel | $lockLabel | $imageName"
        binding.btnToggleLockOverlay.text = if (isLocked) "Desbloquear" else "Bloquear"
    }

    override fun onResume() {
        super.onResume()
        isActivityActive = true
        startCameraThread()
        binding.glSurfaceLeft.onResume()
        if (isVrMode) {
            binding.glSurfaceRight.onResume()
        }

        // DIAGNÓSTICO TEMPORÁRIO: isola ARCore para testar estabilidade da câmera e do SBS
        arReady = false
        isTrackingHealthy = false

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            updateInfoText()
            return
        }

        binding.ivOverlayLeft.visibility = View.VISIBLE
        binding.ivOverlayRight.visibility = if (isVrMode) View.VISIBLE else View.GONE
        startCamera2Fallback()
        updateInfoText()
    }

    private fun attachTextureToArOrFallback() {
        val texId = sharedTextureId.get()
        if (texId <= 0 || !isActivityActive) return

        if (!arReady && cameraDevice == null && captureSession == null) {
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

        val previewSize = choosePreviewSize(manager, backCameraId)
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

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                Log.e(TAG, "Falha ao configurar sessão Camera2")
                            }
                        },
                        cameraHandler
                    )
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    Log.e(TAG, "Erro Camera2: $error")
                    device.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        }.onFailure { Log.e(TAG, "Falha ao abrir câmera", it) }
    }

    private fun choosePreviewSize(manager: CameraManager, cameraId: String): Size {
        val chars = manager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            ?: map?.getOutputSizes(ImageFormat.YUV_420_888)
            ?: return Size(1280, 720)

        val viewW = binding.glSurfaceLeft.width.takeIf { it > 0 } ?: 1080
        val viewH = binding.glSurfaceLeft.height.takeIf { it > 0 } ?: 1920
        val targetRatio = if (viewW > viewH) viewW.toFloat() / viewH else viewH.toFloat() / viewW

        val reasonableSizes = sizes.filter { it.width in 640..1920 && it.height in 480..1080 }
        val pool = reasonableSizes.ifEmpty { sizes.toList() }

        return pool.minWithOrNull(
            compareBy<Size> { size ->
                val ratio = if (size.width > size.height) {
                    size.width.toFloat() / size.height
                } else {
                    size.height.toFloat() / size.width
                }
                abs(ratio - targetRatio)
            }.thenByDescending { it.width * it.height }
        ) ?: Size(1280, 720)
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("ZDrawOverlayCam").also { it.start() }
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
        isTrackingHealthy = false
        runCatching { arManager.session?.pause() }
        synchronized(frameLock) {
            latestFrame = null
            activeAnchor?.detach()
            activeAnchor = null
        }
        binding.glSurfaceLeft.onPause()
        binding.glSurfaceRight.onPause()
        stopCamera2Fallback()
        stopCameraThread()
        sharedTextureId.set(-1)
        super.onPause()
    }
}
