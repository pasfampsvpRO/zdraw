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
import java.io.File
import java.io.FileOutputStream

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
            val flags = intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (flags != 0) {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        val name = queryDisplayName(uri) ?: "imagem"
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val readBoundsOk = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            bounds.outWidth > 0 && bounds.outHeight > 0
        }.getOrDefault(false)

        if (!readBoundsOk) {
            Toast.makeText(this, "Não foi possível ler a imagem selecionada", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        val cachedUri = copyUriToCache(uri, name)
        if (cachedUri == null) {
            Toast.makeText(this, "Não foi possível ler a imagem selecionada", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        selectedImageUri = cachedUri
        selectedImageName = name

        binding.tvImageInfo.text = "Imagem ACEITA: $name (${bounds.outWidth}×${bounds.outHeight}px)"
        runCatching {
            val previewBitmap = decodeSampledBitmap(cachedUri, 800, 800)
            if (previewBitmap != null) {
                binding.ivPreview.setImageBitmap(previewBitmap)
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
            pickImageLauncher.launch(arrayOf("image/*"))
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

    private fun copyUriToCache(uri: Uri, displayName: String): Uri? {
        return runCatching {
            val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val outFile = File(cacheDir, "picked_$safeName")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return null
            if (outFile.length() <= 0L) return null
            Uri.fromFile(outFile)
        }.getOrNull()
    }

    private fun decodeSampledBitmap(uri: Uri, reqWidth: Int, reqHeight: Int) = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }

        var inSampleSize = 1
        while ((opts.outHeight / inSampleSize) > reqHeight || (opts.outWidth / inSampleSize) > reqWidth) {
            inSampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize.coerceAtLeast(1)
        }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
    }.getOrNull()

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
