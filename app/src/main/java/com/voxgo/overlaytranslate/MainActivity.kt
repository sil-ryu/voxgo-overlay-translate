package com.voxgo.overlaytranslate

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.AdapterView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.voxgo.overlaytranslate.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedIndex = 0

    private val micPermissionLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
            refreshStatus()
        }
    private val notifPermissionLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
            refreshStatus()
        }

    /** Scans VoxGo's overlay QR code (its mobile-viewer URL) and lifts the host out of it,
     * so the PC's Ollama address doesn't have to be typed in by hand. */
    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val host = extractHost(raw)
        if (host == null) {
            Toast.makeText(this, "That QR code doesn't look like VoxGo's mobile link", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        binding.ollamaServerInput.setText("$host:11434")
        Toast.makeText(this, "PC server set to $host:11434", Toast.LENGTH_SHORT).show()
    }

    private val cameraPermissionLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchQrScanner()
            } else {
                Toast.makeText(this, "Camera permission is needed to scan the QR code", Toast.LENGTH_LONG).show()
            }
        }

    /** Handles the system's screen/audio-capture consent dialog, then actually starts the service. */
    private val projectionPermissionLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                startOverlayService(useDirectCapture = true, projectionResultCode = result.resultCode, projectionData = result.data)
            } else {
                Toast.makeText(this, "Capture permission was denied - falling back isn't automatic, tap Start again", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.sourceLanguageSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                selectedIndex = position
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        binding.ollamaServerInput.setText(prefs.getString(PREF_OLLAMA_SERVER, ""))
        binding.ollamaServerInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                prefs.edit().putString(PREF_OLLAMA_SERVER, s?.toString().orEmpty()).apply()
            }
        })

        binding.scanQrButton.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                launchQrScanner()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        binding.grantOverlayButton.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.grantMicButton.setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.downloadModelButton.setOnClickListener {
            downloadModelForSelected()
        }

        binding.toggleServiceButton.setOnClickListener {
            if (isServiceRunning) {
                stopService(Intent(this, OverlayTranslationService::class.java))
                isServiceRunning = false
                refreshStatus()
                return@setOnClickListener
            }

            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant the overlay permission first (step 1)", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "Grant microphone permission first (step 2)", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            val mlkitCodes = resources.getStringArray(R.array.source_language_mlkit_codes)
            val wantsHeadphoneMode = binding.headphoneModeCheckbox.isChecked

            if (wantsHeadphoneMode && mlkitCodes[selectedIndex] != "ja") {
                Toast.makeText(this, "Headphone mode currently only supports Japanese", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (wantsHeadphoneMode && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Toast.makeText(this, "Headphone mode requires Android 10 or newer", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            if (wantsHeadphoneMode) {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                Toast.makeText(this, "Approve the capture permission, then start your HelloTalk call", Toast.LENGTH_LONG).show()
                projectionPermissionLauncher.launch(manager.createScreenCaptureIntent())
            } else {
                startOverlayService(useDirectCapture = false)
            }
        }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun startOverlayService(
        useDirectCapture: Boolean,
        projectionResultCode: Int = Int.MIN_VALUE,
        projectionData: Intent? = null,
    ) {
        val speechTags = resources.getStringArray(R.array.source_language_speech_tags)
        val mlkitCodes = resources.getStringArray(R.array.source_language_mlkit_codes)
        val intent = Intent(this, OverlayTranslationService::class.java).apply {
            putExtra(OverlayTranslationService.EXTRA_SPEECH_TAG, speechTags[selectedIndex])
            putExtra(OverlayTranslationService.EXTRA_MLKIT_SOURCE, mlkitCodes[selectedIndex])
            putExtra(OverlayTranslationService.EXTRA_USE_DIRECT_CAPTURE, useDirectCapture)
            putExtra(OverlayTranslationService.EXTRA_OLLAMA_SERVER, binding.ollamaServerInput.text?.toString().orEmpty())
            if (useDirectCapture) {
                putExtra(OverlayTranslationService.EXTRA_PROJECTION_RESULT_CODE, projectionResultCode)
                putExtra(OverlayTranslationService.EXTRA_PROJECTION_RESULT_DATA, projectionData)
            }
        }
        ContextCompat.startForegroundService(this, intent)
        isServiceRunning = true
        refreshStatus()
    }

    private fun launchQrScanner() {
        qrScanLauncher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Point at the QR code in VoxGo's overlay (hover its QR button on the PC)")
                .setBeepEnabled(false)
                .setOrientationLocked(true)
        )
    }

    /** VoxGo's QR encodes e.g. "http://192.168.1.115:8765/mobile" - pull out just the host. */
    private fun extractHost(scannedText: String): String? {
        val host = Uri.parse(scannedText.trim()).host
        return host?.takeIf { it.isNotBlank() }
    }

    private fun downloadModelForSelected() {
        val mlkitCodes = resources.getStringArray(R.array.source_language_mlkit_codes)
        val labels = resources.getStringArray(R.array.source_language_labels)
        val code = mlkitCodes[selectedIndex]
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(code)
            .setTargetLanguage(TranslateLanguage.ENGLISH)
            .build()
        val translator = Translation.getClient(options)
        val conditions = DownloadConditions.Builder().build()
        Toast.makeText(this, "Downloading ${labels[selectedIndex]} model...", Toast.LENGTH_SHORT).show()
        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                Toast.makeText(this, "${labels[selectedIndex]} model ready (offline)", Toast.LENGTH_LONG).show()
            }
            .addOnFailureListener {
                Toast.makeText(this, "Download failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
    }

    private fun refreshStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        binding.statusText.text = buildString {
            append(if (overlayOk) "✓ Overlay allowed" else "✗ Overlay not allowed")
            append("   ")
            append(if (micOk) "✓ Mic allowed" else "✗ Mic not allowed")
        }
        binding.toggleServiceButton.text =
            if (isServiceRunning) "Stop Live Translation" else "Start Live Translation"
    }

    companion object {
        var isServiceRunning = false
        private const val PREFS_NAME = "voxgo_prefs"
        private const val PREF_OLLAMA_SERVER = "ollama_server"
    }
}
