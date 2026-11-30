package com.example.missionscanner

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Size
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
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
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusIcon: ImageView
    private lateinit var statusText: TextView
    private lateinit var recognizedEditText: EditText
    private lateinit var rescanButton: Button

    private lateinit var cameraExecutor: ExecutorService
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @Volatile
    private var isScanningPaused = false
    private var isInternalUpdate = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, "נדרשת הרשאת מצלמה כדי לסרוק", Toast.LENGTH_LONG).show()
            }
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

        // כפתור לסריקה חדשה
        rescanButton.setOnClickListener {
            isScanningPaused = false
            setEditorText("")
            setVerificationStatus(
                isValid = false,
                isPending = true,
                label = "סורק... כוון את המצלמה למלבן שעל המסך"
            )
        }

        // האזנה לשינויים ידניים בתיבת הטקסט ובדיקת HASH מחדש בזמן הקלדה
        recognizedEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!isInternalUpdate && s != null) {
                    evaluateEditorContent(s.toString())
                }
            }
        })

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1920, 1080),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val imageAnalyzer = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { analyzer ->
                    analyzer.setAnalyzer(cameraExecutor) { imageProxy ->
                        analyzeFrame(imageProxy)
                    }
                }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalyzer
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyzeFrame(imageProxy: ImageProxy) {
        if (isScanningPaused) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                if (!isScanningPaused) {
                    handleOcrResult(visionText)
                }
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun handleOcrResult(visionText: Text) {
        val orderedLines = extractOrderedLines(visionText)
        if (orderedLines.isEmpty()) return

        val missionIdx = orderedLines.indexOfFirst { it.contains("Mission ID", ignoreCase = true) }
        val hashIdx = orderedLines.indexOfFirst { it.startsWith("HASH", ignoreCase = true) }

        if (missionIdx == -1 || hashIdx == -1 || hashIdx <= missionIdx) return

        // חילוץ 10 שורות ההודעה (מ-Mission ID ועד ה-Longitude האחרון)
        val rawPayloadLines = orderedLines.subList(missionIdx, hashIdx)
        if (rawPayloadLines.size < 10) return

        // חילוץ שורות ה-HASH שמתחת למילה HASH:
        val rawHashLines = orderedLines.subList(hashIdx + 1, orderedLines.size)
        if (rawHashLines.isEmpty()) return

        val scannedHash = sanitizeHex(rawHashLines.joinToString(""))
        if (scannedHash.length != 64) return

        // סידור ההודעה בדיוק לפי התבנית המקורית של ה-PC
        val formattedPayload = formatPayloadCleanly(rawPayloadLines)
        val calculatedHash = sha256(formattedPayload)

        // עצירת הסריקה והצגת התוצאה על המסך
        isScanningPaused = true

        val isMatch = (calculatedHash == scannedHash)
        val hashTwoLines = "${scannedHash.substring(0, 32)}\n${scannedHash.substring(32)}"

        val displayBuffer = StringBuilder()
        displayBuffer.append(formattedPayload)
        displayBuffer.append("\n\nHASH:\n")
        displayBuffer.append(hashTwoLines)

        if (!isMatch) {
            val calcTwoLines = "${calculatedHash.substring(0, 32)}\n${calculatedHash.substring(32)}"
            displayBuffer.append("\n\nCalculated HASH:\n")
            displayBuffer.append(calcTwoLines)
        }

        runOnUiThread {
            setEditorText(displayBuffer.toString())
            if (isMatch) {
                setVerificationStatus(
                    isValid = true,
                    isPending = false,
                    label = "אומת בהצלחה! קוד ה-HASH תקין ותואם."
                )
            } else {
                setVerificationStatus(
                    isValid = false,
                    isPending = false,
                    label = "הסריקה הסתיימה - נמצא אי-התאמה ב-HASH (ניתן לערוך ידנית)"
                )
            }
        }
    }

    /**
     * ממיין את כל השורות שזוהו מלמעלה למטה ומחבר חלקי שורה שנמצאים באותו גובה
     */
    private fun extractOrderedLines(visionText: Text): List<String> {
        val allLines = mutableListOf<Text.Line>()
        for (block in visionText.textBlocks) {
            allLines.addAll(block.lines)
        }
        if (allLines.isEmpty()) return emptyList()

        allLines.sortBy { it.boundingBox?.top ?: 0 }

        val rows = mutableListOf<MutableList<Text.Line>>()
        for (line in allLines) {
            val top = line.boundingBox?.top ?: 0
            val height = line.boundingBox?.height() ?: 20
            val tolerance = (height * 0.5).toInt().coerceAtLeast(12)

            val matchingRow = rows.find { existingRow ->
                val rowTop = existingRow.first().boundingBox?.top ?: 0
                abs(rowTop - top) <= tolerance
            }

            if (matchingRow != null) {
                matchingRow.add(line)
            } else {
                rows.add(mutableListOf(line))
            }
        }

        return rows.map { row ->
            row.sortBy { it.boundingBox?.left ?: 0 }
            row.joinToString(" ") { it.text.trim() }.trim()
        }
    }

    /**
     * משחזר את מבנה ההודעה המדויק (רווחים סביב נקודותיים והזחת 4 רווחים)
     */
    private fun formatPayloadCleanly(lines: List<String>): String {
        val formatted = lines.map { rawLine ->
            val line = rawLine.trim()
            when {
                line.startsWith("Location", ignoreCase = true) -> "Location:"
                line.startsWith("Destination", ignoreCase = true) -> "Destination:"
                line.startsWith("Latitude", ignoreCase = true) -> {
                    val value = line.substringAfter(":", line.substringAfter("Latitude")).trim()
                    "    Latitude : $value"
                }
                line.startsWith("Longitude", ignoreCase = true) -> {
                    val value = line.substringAfter(":", line.substringAfter("Longitude")).trim()
                    "    Longitude : $value"
                }
                line.contains(":") -> {
                    val key = line.substringBefore(":").trim()
                    val value = line.substringAfter(":").trim()
                    "$key : $value"
                }
                else -> line
            }
        }
        return formatted.joinToString("\n")
    }

    /**
     * בדיקה חיה כאשר המשתמש מקליד או מתקן תו בתוך ריבוע הטקסט
     */
    private fun evaluateEditorContent(fullText: String) {
        val missionIdx = fullText.indexOf("Mission ID")
        val hashIdx = fullText.indexOf("\n\nHASH:")

        if (missionIdx == -1 || hashIdx == -1 || hashIdx <= missionIdx) {
            setVerificationStatus(false, false, "מבנה הודעה לא תקין")
            return
        }

        val payload = fullText.substring(missionIdx, hashIdx)
        var hashSection = fullText.substring(hashIdx + 7)
        val calcIdx = hashSection.indexOf("Calculated HASH:")
        if (calcIdx != -1) {
            hashSection = hashSection.substring(0, calcIdx)
        }

        val scannedHash = sanitizeHex(hashSection)
        val calculatedHash = sha256(payload)

        if (scannedHash.length == 64 && scannedHash == calculatedHash) {
            setVerificationStatus(true, false, "אומת בהצלחה! קוד ה-HASH תקין ותואם.")
        } else {
            setVerificationStatus(false, false, "ה-HASH אינו תואם להודעה שבתיבה")
        }
    }

    private fun sanitizeHex(raw: String): String {
        return raw.lowercase()
            .replace("\\s".toRegex(), "")
            .replace(":", "")
            .replace('s', '5')
            .replace('o', '0')
            .replace('q', '0')
            .replace('g', '9')
            .replace('z', '2')
            .replace('i', '1')
            .replace('l', '1')
    }

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun setEditorText(text: String) {
        isInternalUpdate = true
        recognizedEditText.setText(text)
        isInternalUpdate = false
    }

    private fun setVerificationStatus(isValid: Boolean, isPending: Boolean, label: String) {
        statusText.text = label
        when {
            isValid -> {
                statusIcon.setImageResource(android.R.drawable.checkbox_on_background)
                statusIcon.setColorFilter(Color.parseColor("#2E7D32")) // ירוק
                statusText.setTextColor(Color.parseColor("#2E7D32"))
            }
            isPending -> {
                statusIcon.setImageResource(android.R.drawable.ic_popup_sync)
                statusIcon.setColorFilter(Color.parseColor("#1976D2")) // כחול
                statusText.setTextColor(Color.parseColor("#333333"))
            }
            else -> {
                statusIcon.setImageResource(android.R.drawable.ic_delete)
                statusIcon.setColorFilter(Color.parseColor("#C62828")) // אדום
                statusText.setTextColor(Color.parseColor("#C62828"))
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
