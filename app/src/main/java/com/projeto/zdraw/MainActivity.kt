package com.projeto.zdraw

import android.Manifest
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

        checkCameraAndArCore()
    }

    private fun validateAndApplyImage(uri: Uri) {
        val fileName = resolveDisplayName(uri) ?: (uri.lastPathSegment ?: "ficheiro_sem_nome")
        val mimeType = contentResolver.getType(uri)?.lowercase()

        if (mimeType != null && mimeType !in allowedMimeTypes) {
            rejectImage(fileName, "formato não suportado ($mimeType)")
            return
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsOk = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
        }.getOrNull()

        if (boundsOk == null || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            rejectImage(fileName, "ficheiro corrompido ou ilegível")
            return
        }

        val previewBitmap = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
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
        Toast.makeText(this, "Imagem aceita: $fileName", Toast.LENGTH_SHORT).show()
    }

    private fun rejectImage(fileName: String, reason: String) {
        selectedImageUri = null
        selectedImageName = null
        binding.ivPreview.setImageDrawable(null)
        binding.ivPreview.visibility = View.GONE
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
