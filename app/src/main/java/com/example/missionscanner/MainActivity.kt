package com.example.missionscanner

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusIcon: ImageView
    private lateinit var statusText: TextView
    private lateinit var recognizedEditText: EditText
    private lateinit var rescanButton: Button

    private lateinit var cameraExecutor: ExecutorService
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @Volatile
    private var isVerified = false
    private var isUserEditing = false

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            if (isGranted) startCamera()
            else Toast.makeText(this, "נדרשת הרשאת מצלמה לסריקה", Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        statusIcon = findViewById(R.id.statusIcon)
        statusText = findViewById(R.id.statusText)
        recognizedEditText = findViewById(R.id.recognizedEditText)
        rescanButton = findViewById(R.id.rescanButton)

        cameraExecutor = Executors.newSingleThreadExecutor()

        rescanButton.setOnClickListener {
            isVerified = false
            isUserEditing = false
            recognizedEditText.setText("")
            updateStatusUI(verified = false, message = "סורק מחדש... כוון אל המלבן")
        }

        recognizedEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isUserEditing && s != null) {
                    verifyFullText(s.toString(), fromManualEdit = true)
                }
            }
        })

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        processImageProxy(imageProxy)
                    }
                }

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalyzer)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun processImageProxy(imageProxy: ImageProxy) {
        if (isVerified) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage != null) {
            val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
            textRecognizer.process(image)
                .addOnSuccessListener { visionText ->
                    val rawText = visionText.text
                    if (rawText.contains("Mission") && rawText.contains("HASH")) {
                        verifyFullText(rawText, fromManualEdit = false)
                    }
                }
                .addOnCompleteListener {
                    imageProxy.close()
                }
        } else {
            imageProxy.close()
        }
    }

    private fun verifyFullText(scannedText: String, fromManualEdit: Boolean) {
        val missionIndex = scannedText.indexOf("Mission")
        val hashLabelIndex = scannedText.indexOf("HASH")

        if (missionIndex == -1 || hashLabelIndex == -1 || hashLabelIndex <= missionIndex) {
            if (fromManualEdit) updateStatusUI(false, "מבנה הודעה לא תקין (חסר Mission או HASH)")
            return
        }

        val payloadPart = scannedText.substring(missionIndex, hashLabelIndex).trim()

        val rawHashPart = scannedText.substring(hashLabelIndex + 4)
            .replace(":", "")
            .replace("\\s".toRegex(), "")
            .lowercase()

        val canonicalPayload = payloadPart.replace("\\s".toRegex(), "")
        val calculatedHash = sha256(canonicalPayload)

        runOnUiThread {
            if (calculatedHash == rawHashPart && rawHashPart.length == 64) {
                isVerified = true
                if (!fromManualEdit) {
                    isUserEditing = false
                    val formattedHash = "${rawHashPart.substring(0, 32)}\n${rawHashPart.substring(32)}"
                    recognizedEditText.setText("$payloadPart\nHASH:\n$formattedHash")
                    isUserEditing = true
                }
                updateStatusUI(verified = true, message = "אומת בהצלחה! ה-HASH תואם.")
            } else {
                if (!fromManualEdit) {
                    updateStatusUI(verified = false, message = "HASH לא תואם - מנסה לצלם שוב...")
                } else {
                    updateStatusUI(verified = false, message = "הטקסט נערך - ה-HASH אינו תואם!")
                }
            }
        }
    }

    private fun updateStatusUI(verified: Boolean, message: String) {
        statusText.text = message
        if (verified) {
            statusIcon.setImageResource(android.R.drawable.checkbox_on_background)
            statusIcon.setColorFilter(Color.parseColor("#2E7D32"))
            statusText.setTextColor(Color.parseColor("#2E7D32"))
        } else {
            statusIcon.setImageResource(android.R.drawable.ic_popup_sync)
            statusIcon.setColorFilter(Color.parseColor("#D32F2F"))
            statusText.setTextColor(Color.parseColor("#D32F2F"))
        }
    }

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
