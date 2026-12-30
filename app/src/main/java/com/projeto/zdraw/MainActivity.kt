package com.projeto.zdraw

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.projeto.zdraw.ar.SurfaceMode
import com.projeto.zdraw.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private var selectedImageUri: Uri? = null
    private var selectedImageName: String = "imagem"
    private var surfaceMode: SurfaceMode = SurfaceMode.HORIZONTAL
    private var isSearchLocked: Boolean = false

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult

        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }

        val name = queryDisplayName(uri) ?: "imagem"
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val loaded = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
        }.getOrNull()

        if (loaded == null || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            Toast.makeText(this, "Não foi possível ler a imagem selecionada", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        selectedImageUri = uri
        selectedImageName = name

        binding.tvImageInfo.text = "Imagem ACEITA: $name (${bounds.outWidth}×${bounds.outHeight}px)"
        runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                binding.ivPreview.setImageBitmap(BitmapFactory.decodeStream(stream))
            }
        }
        updateOpenButtonState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toggleSurface.check(R.id.btnHorizontal)
        setupListeners()
        updateStatusText()
        updateOpenButtonState()
    }

    private fun setupListeners() {
        binding.toggleSurface.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            surfaceMode = when (checkedId) {
                R.id.btnVertical -> SurfaceMode.VERTICAL
                else -> SurfaceMode.HORIZONTAL
            }
            updateStatusText()
        }

        binding.btnToggleLock.setOnClickListener {
            isSearchLocked = !isSearchLocked
            updateStatusText()
        }

        binding.btnPickImage.setOnClickListener {
            pickImageLauncher.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
        }

        binding.btnOpenOverlay.setOnClickListener {
            val uri = selectedImageUri
            if (uri == null) {
                Toast.makeText(this, "Escolha uma imagem antes de continuar", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val intent = Intent(this, SetupAnchorActivity::class.java).apply {
                putExtra(SetupAnchorActivity.EXTRA_IMAGE_URI, uri.toString())
                putExtra(SetupAnchorActivity.EXTRA_IMAGE_NAME, selectedImageName)
                putExtra(SetupAnchorActivity.EXTRA_SURFACE_MODE, surfaceMode.name)
                putExtra(SetupAnchorActivity.EXTRA_LOCKED, isSearchLocked)
            }
            startActivity(intent)
        }
    }

    private fun updateStatusText() {
        val planeLabel = if (surfaceMode == SurfaceMode.VERTICAL) "Plano Vertical" else "Plano Horizontal"
        binding.tvStatus.text = if (isSearchLocked) {
            "Bloqueado — $planeLabel (procura em pausa)"
        } else {
            "Pronto — $planeLabel"
        }
        binding.btnToggleLock.text = if (isSearchLocked) {
            "Desbloquear (Retomar procura)"
        } else {
            "Bloquear procura de planos"
        }
    }

    private fun updateOpenButtonState() {
        binding.btnOpenOverlay.isEnabled = selectedImageUri != null
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
                }
        }.getOrNull()
    }
}
