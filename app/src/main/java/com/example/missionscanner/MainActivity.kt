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
import com.google.mlkit.vision.text.Text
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
    private var isProgrammaticUpdate = false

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
            isProgrammaticUpdate = true
            recognizedEditText.setText("")
            isProgrammaticUpdate = false
            updateStatusUI(verified = false, message = "סורק מחדש... כוון אל המלבן")
        }

        recognizedEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!isProgrammaticUpdate && s != null) {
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
                    val orderedText = reconstructOrderedText(visionText)
                    if (orderedText.contains("Mission") && orderedText.contains("HASH")) {
                        verifyFullText(orderedText, fromManualEdit = false)
                    }
                }
                .addOnCompleteListener {
                    imageProxy.close()
                }
        } else {
            imageProxy.close()
        }
    }

    /**
     * מרכיב את הטקסט מחדש לפי הסדר האמיתי מלמעלה למטה (קואורדינטת Y)
     * ומשמאל לימין (קואורדינטת X) כדי למנוע ערבוב שורות ועמודות
     */
    private fun reconstructOrderedText(visionText: Text): String {
        val allLines = mutableListOf<Text.Line>()
        for (block in visionText.textBlocks) {
            allLines.addAll(block.lines)
        }

        // מיון השורות מלמעלה למטה
        allLines.sortBy { it.boundingBox?.top ?: 0 }

        // קיבוץ שורות שנמצאות באותו גובה אנכי (בטווח של 15 פיקסלים) לשורה אחת
        val mergedRows = mutableListOf<MutableList<Text.Line>>()
        for (line in allLines) {
            val top = line.boundingBox?.top ?: 0
            val existingRow = mergedRows.find { row ->
                val rowTop = row.first().boundingBox?.top ?: 0
                kotlin.math.abs(rowTop - top) < 18
            }
            if (existingRow != null) {
                existingRow.add(line)
            } else {
                mergedRows.add(mutableListOf(line))
            }
        }

        // בניית הטקסט המלא תוך שמירה על סדר משמאל לימין בכל שורה ושימור הזחות
        val sb = StringBuilder()
        for (row in mergedRows) {
            row.sortBy { it.boundingBox?.left ?: 0 }
            val lineText = row.joinToString(" ") { it.text }
            // שחזור הזחה של 4 רווחים עבור Latitude ו-Longitude כפי שמופיע ב-PC
            val formattedLine = if (lineText.trimStart().startsWith("Latitude") ||
                lineText.trimStart().startsWith("Longitude")
            ) {
                "    ${lineText.trim()}"
            } else {
                lineText.trim()
            }
            sb.append(formattedLine).append("\n")
        }

        return sb.toString().trimEnd()
    }

    private fun verifyFullText(scannedText: String, fromManualEdit: Boolean) {
        val missionIndex = scannedText.indexOf("Mission")
        val hashLabelIndex = scannedText.indexOf("HASH")

        if (missionIndex == -1 || hashLabelIndex == -1 || hashLabelIndex <= missionIndex) {
            if (fromManualEdit) updateStatusUI(false, "מבנה הודעה לא תקין (חסר Mission או HASH)")
            return
        }

        // 1. חילוץ גוף ההודעה המדויק: מהמילה Mission ועד לפני השורה של HASH
        // כולל כל הרווחים, הנקודותיים וירידות השורה ללא מחיקה!
        val payloadPart = scannedText.substring(missionIndex, hashLabelIndex).trimEnd('\n', '\r')

        // 2. חילוץ ה-HASH שנסרק (איחוד 2 השורות ותיקון תווי OCR שגויים כמו S->5)
        var afterHashText = scannedText.substring(hashLabelIndex + 4)
        val calcMarkerIndex = afterHashText.indexOf("Calculated HASH")
        if (calcMarkerIndex != -1) {
            afterHashText = afterHashText.substring(0, calcMarkerIndex)
        }

        val scannedHashMerged = normalizeHexOcr(
            afterHashText
                .replace(":", "")
                .replace("\\s".toRegex(), "")
                .lowercase()
        )

        // 3. חישוב SHA-256 מדויק על כל התווים כולל רווחים, נקודותיים וירידות שורה!
        val calculatedHash = sha256(payloadPart)

        val isMatch = (calculatedHash == scannedHashMerged && scannedHashMerged.length == 64)

        runOnUiThread {
            if (isMatch) {
                isVerified = true
                if (!fromManualEdit) {
                    val formattedScannedHash = formatHashTwoLines(scannedHashMerged)
                    setEditTextSafely("$payloadPart\n\nHASH:\n$formattedScannedHash")
                }
                updateStatusUI(verified = true, message = "אומת בהצלחה! ה-HASH תואם.")
            } else {
                if (!fromManualEdit) {
                    val formattedScannedHash = formatHashTwoLines(scannedHashMerged)
                    val formattedCalcHash = formatHashTwoLines(calculatedHash)
                    setEditTextSafely(
                        "$payloadPart\n\n" +
                        "HASH (Scanned):\n$formattedScannedHash\n\n" +
                        "Calculated HASH:\n$formattedCalcHash"
                    )
                    updateStatusUI(verified = false, message = "HASH לא תואם - ממשיך לסרוק...")
                } else {
                    updateStatusUI(verified = false, message = "הטקסט נערך - ה-HASH אינו תואם!")
                }
            }
        }
    }

    /**
     * מתקן טעויות OCR נפוצות בתווי Hexadecimal (0-9, a-f)
     */
    private fun normalizeHexOcr(raw: String): String {
        return raw
            .replace('s', '5')
            .replace('o', '0')
            .replace('q', '0')
            .replace('g', '9')
            .replace('z', '2')
            .replace('i', '1')
            .replace('l', '1')
    }

    private fun formatHashTwoLines(hash: String): String {
        return if (hash.length > 32) {
            "${hash.substring(0, 32)}\n${hash.substring(32)}"
        } else {
            hash
        }
    }

    private fun setEditTextSafely(text: String) {
        isProgrammaticUpdate = true
        recognizedEditText.setText(text)
        isProgrammaticUpdate = false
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
