package com.projeto.zdraw

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.ar.core.ArCoreApk
import com.projeto.zdraw.ar.ArSessionManager
import com.projeto.zdraw.ar.SurfaceMode
import com.projeto.zdraw.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    companion object {
        private const val STATE_IMAGE_URI = "state_image_uri"
        private const val STATE_IMAGE_NAME = "state_image_name"
        private const val STATE_LOCKED = "state_locked"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var arManager: ArSessionManager
    private var isLockedUi = false

    private var selectedImageUri: Uri? = null
    private var selectedImageName: String? = null

    private val allowedMimeTypes = setOf(
        "image/png",
        "image/jpeg",
        "image/jpg",
        "image/webp"
    )

    private val pickImage = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) {
            binding.tvImageStatus.text = "Imagem: seleção cancelada (nenhuma aceita)"
            return@registerForActivityResult
        }
        validateAndApplyImage(uri)
    }

    private val requestCamera = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        binding.tvStatus.text = if (granted) {
            "Câmara autorizada — ZDraw pronto"
        } else {
            "Permissão de câmara negada"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        arManager = ArSessionManager(this)
        binding.btnOpenSbs.isEnabled = false

        binding.toggleSurface.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnVertical) {
                SurfaceMode.VERTICAL
            } else {
                SurfaceMode.HORIZONTAL
            }
            arManager.setSurfaceMode(mode)
            binding.tvStatus.text = "Modo: ${mode.name}"
        }

        binding.btnLockToggle.setOnClickListener {
            if (!isLockedUi) {
                isLockedUi = true
                binding.btnLockToggle.text = "Desbloquear (Retomar procura)"
                binding.tvStatus.text = "Bloqueado — procura de planos em pausa"
            } else {
                arManager.unlockAnchor()
                isLockedUi = false
                binding.btnLockToggle.text = "Bloquear / Desbloquear"
                binding.tvStatus.text = "Desbloqueado — modo ${arManager.surfaceMode.name}"
            }
        }

        binding.btnPickImage.setOnClickListener {
            pickImage.launch("image/*")
        }

        binding.btnOpenSbs.setOnClickListener {
            val uri = selectedImageUri
            if (uri == null) {
                Toast.makeText(
                    this,
                    "Escolha e valide uma imagem antes de abrir o SBS",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            val intent = Intent(this, OverlayActivity::class.java).apply {
                putExtra(OverlayActivity.EXTRA_IMAGE_URI, uri.toString())
                putExtra(OverlayActivity.EXTRA_IMAGE_NAME, selectedImageName ?: "imagem")
                putExtra(OverlayActivity.EXTRA_SURFACE_MODE, arManager.surfaceMode.name)
                putExtra(OverlayActivity.EXTRA_LOCKED, isLockedUi)
            }
            startActivity(intent)
        }

        savedInstanceState?.let { state ->
            isLockedUi = state.getBoolean(STATE_LOCKED, false)
            if (isLockedUi) {
                binding.btnLockToggle.text = "Desbloquear (Retomar procura)"
            }
            val restoredUri = state.getString(STATE_IMAGE_URI)?.let { Uri.parse(it) }
            if (restoredUri != null) {
                validateAndApplyImage(restoredUri, showToast = false)
            }
        }

        checkCameraAndArCore()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_IMAGE_URI, selectedImageUri?.toString())
        outState.putString(STATE_IMAGE_NAME, selectedImageName)
        outState.putBoolean(STATE_LOCKED, isLockedUi)
    }

    private fun validateAndApplyImage(uri: Uri, showToast: Boolean = true) {
        val fileName = resolveDisplayName(uri) ?: (uri.lastPathSegment ?: "ficheiro_sem_nome")
        val mimeType = contentResolver.getType(uri)?.lowercase()

        if (mimeType != null && mimeType !in allowedMimeTypes) {
            rejectImage(fileName, "formato não suportado ($mimeType)")
            return
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val streamOpened = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
                true
            } ?: false
        }.getOrDefault(false)

        if (!streamOpened || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            rejectImage(fileName, "ficheiro corrompido ou ilegível")
            return
        }

        val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, 1024, 1024)
        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }

        val previewBitmap = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        }.getOrNull()

        if (previewBitmap == null) {
            rejectImage(fileName, "falha ao descodificar imagem")
            return
        }

        selectedImageUri = uri
        selectedImageName = fileName

        binding.tvImageStatus.text =
            "Imagem ACEITA: $fileName (${bounds.outWidth}×${bounds.outHeight}px)"
        binding.ivPreview.setImageBitmap(previewBitmap)
        binding.ivPreview.visibility = View.VISIBLE
        binding.btnOpenSbs.isEnabled = true
        if (showToast) {
            Toast.makeText(this, "Imagem aceita: $fileName", Toast.LENGTH_SHORT).show()
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqWidth: Int, reqHeight: Int): Int {
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun rejectImage(fileName: String, reason: String) {
        selectedImageUri = null
        selectedImageName = null
        binding.ivPreview.setImageDrawable(null)
        binding.ivPreview.visibility = View.GONE
        binding.btnOpenSbs.isEnabled = false
        binding.tvImageStatus.text = "Imagem REJEITADA: $fileName — $reason"
        Toast.makeText(this, "Imagem rejeitada: $reason", Toast.LENGTH_LONG).show()
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
                }
        }.getOrNull()
    }

    private fun checkCameraAndArCore() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestCamera.launch(Manifest.permission.CAMERA)
        }

        ArCoreApk.getInstance().checkAvailabilityAsync(this) { availability ->
            runOnUiThread {
                val detalhe = when {
                    availability.isUnsupported -> "Não suportado neste dispositivo/ROM"
                    availability.isSupported -> "Suportado (verificar instalação do ARCore)"
                    else -> "Indeterminado (${availability.name})"
                }
                binding.tvStatus.text = "ZDraw — $detalhe"
            }
        }
    }
}
