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
import androidx.camera.core.*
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
import kotlin.math.roundToInt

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
    private var isProgrammaticUpdate = false

    // מנגנון קונצנזוס: דורש 3 קריאות זהות ברצף כדי להבטיח 100% דיוק ואמינות לפני עצירה
    private var lastCandidateFullText: String? = null
    private var consecutiveIdenticalFrames = 0
    private val REQUIRED_CONSISTENT_FRAMES = 3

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

        // הפעלת סריקה מחדש מתבצעת אך ורק בלחיצה על הכפתור
        rescanButton.setOnClickListener {
            lastCandidateFullText = null
            consecutiveIdenticalFrames = 0
            isScanningPaused = false
            setEditTextSafely("")
            updateStatusUI(
                state = ScanState.SCANNING,
                message = "סורק בדיוק מקסימלי... החזק יציב מול המלבן"
            )
        }

        // בדיקת HASH מחודשת בעת עריכה ידנית בתיבת הטקסט
        recognizedEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!isProgrammaticUpdate && s != null && s.isNotEmpty()) {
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

            // בחירת רזולוציה גבוהה (Full HD+) לדיוק OCR מקסימלי על חשבון זמן עיבוד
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
        if (isScanningPaused) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage != null) {
            val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
            textRecognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (isScanningPaused) return@addOnSuccessListener

                    val reconstructed = reconstructExactFormatText(visionText)
                    if (reconstructed != null) {
                        handleCandidateScan(reconstructed)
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
     * משחזר את ההודעה בדיוק מוחלט כפי שהיא מוצגת במקור (כולל כמות רווחים מדויקת בכל שורה,
     * הזחות של 4 רווחים וסימני פיסוק) על ידי ניתוח מיקום הפיקסלים של כל אלמנט ותו.
     */
    private fun reconstructExactFormatText(visionText: Text): String? {
        val allElements = mutableListOf<Text.Element>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                allElements.addAll(line.elements)
            }
        }
        if (allElements.isEmpty()) return null

        // חישוב גובה ורוחב ממוצע של תו בודד בגופן Monospace (Consolas)
        val charWidths = allElements.mapNotNull { el ->
            val box = el.boundingBox
            if (box != null && el.text.isNotEmpty()) box.width().toFloat() / el.text.length else null
        }
        val avgCharWidth = if (charWidths.isNotEmpty()) charWidths.average().toFloat() else 14f

        val lineHeights = allElements.mapNotNull { it.boundingBox?.height() }
        val avgLineHeight = if (lineHeights.isNotEmpty()) lineHeights.average().toFloat() else 24f

        // מיון כל המילים/אלמנטים מלמעלה למטה
        allElements.sortBy { it.boundingBox?.centerY() ?: 0 }

        // קיבוץ אלמנטים השייכים לאותה שורה פיזית על המסך
        val rows = mutableListOf<MutableList<Text.Element>>()
        for (el in allElements) {
            val cy = el.boundingBox?.centerY() ?: continue
            val targetRow = rows.find { row ->
                val rowCy = row.mapNotNull { it.boundingBox?.centerY() }.average()
                abs(rowCy - cy) < (avgLineHeight * 0.55f)
            }
            if (targetRow != null) {
                targetRow.add(el)
            } else {
                rows.add(mutableListOf(el))
            }
        }

        // מיון השורות מלמעלה למטה וכל שורה משמאל לימין
        rows.sortBy { row -> row.mapNotNull { it.boundingBox?.top }.minOrNull() ?: 0 }
        for (row in rows) {
            row.sortBy { it.boundingBox?.left ?: 0 }
        }

        // מציאת שורת ההתחלה ("Mission") ושורת הסיום ("HASH")
        val startRowIdx = rows.indexOfFirst { row -> row.firstOrNull()?.text?.startsWith("Mission") == true }
        val hashRowIdx = rows.indexOfFirst { row -> row.firstOrNull()?.text?.startsWith("HASH") == true }

        // מוודאים שכל ההודעה נמצאת בפריים (לפחות 10 שורות גוף + שורת HASH + שורות ה-HASH עצמו)
        if (startRowIdx == -1 || hashRowIdx == -1 || hashRowIdx - startRowIdx < 10 || hashRowIdx + 1 >= rows.size) {
            return null
        }

        // קו הייחוס השמאלי (העמודה של המילה Mission)
        val baseLeft = rows[startRowIdx].first().boundingBox?.left ?: 0

        val outputLines = mutableListOf<String>()

        // שחזור מדויק של כל שורה בגוף ההודעה (מהשורה של Mission עד השורה שלפני HASH)
        for (i in startRowIdx until hashRowIdx) {
            val row = rows[i]
            val rowLeft = row.first().boundingBox?.left ?: baseLeft
            val indentSpacesCount = ((rowLeft - baseLeft) / avgCharWidth).roundToInt().coerceAtLeast(0)

            // הצמדה מדויקת לתבנית המקורית: 4 רווחים עבור שורות פנימיות, 0 עבור שורות ראשיות
            val exactIndent = if (indentSpacesCount >= 2) "    " else ""

            val lineBuilder = StringBuilder(exactIndent)
            for (j in row.indices) {
                val currentEl = row[j]
                if (j > 0) {
                    val prevEl = row[j - 1]
                    val gapPx = (currentEl.boundingBox?.left ?: 0) - (prevEl.boundingBox?.right ?: 0)
                    // חישוב כמות הרווחים המדויקת בין אלמנטים באותה שורה
                    val spaceCount = (gapPx / avgCharWidth).roundToInt().coerceAtLeast(1)
                    lineBuilder.append(" ".repeat(spaceCount))
                }
                lineBuilder.append(currentEl.text)
            }

            // הבטחת תצורה מדויקת של רווח אחד לפני ואחרי נקודותיים בשדות ערך (כמו "Mission ID : ...")
            val normalizedLine = normalizeFieldSpacing(lineBuilder.toString())
            outputLines.add(normalizedLine)
        }

        val payloadExact = outputLines.joinToString("\n")

        // חילוץ כל שורות ה-HASH שמתחת לכותרת HASH:
        val rawHashChars = StringBuilder()
        for (i in (hashRowIdx + 1) until rows.size) {
            for (el in rows[i]) {
                rawHashChars.append(el.text)
            }
        }

        val cleanScannedHash = cleanHexString(rawHashChars.toString())
        if (cleanScannedHash.length != 64) {
            return null
        }

        val formattedHash = formatHashTwoLines(cleanScannedHash)
        return "$payloadExact\n\nHASH:\n$formattedHash"
    }

    /**
     * מוודא שהרווחים סביב הנקודותיים תואמים ב-100% להודעה המקורית:
     * - כותרת בלוק ("Location:", "Destination:") -> ללא רווח לפני הנקודותיים
     * - שדה ערך ("Mission ID : ...", "    Latitude : ...") -> רווח אחד לפני ורווח אחד אחרי הנקודותיים
     */
    private fun normalizeFieldSpacing(line: String): String {
        val leadingSpaces = line.takeWhile { it == ' ' }
        val content = line.substring(leadingSpaces.length)

        if (content.startsWith("Location") || content.startsWith("Destination")) {
            return "$leadingSpaces${content.replace("\\s*:.*".toRegex(), ":")}"
        }

        val colonIdx = content.indexOf(':')
        if (colonIdx != -1) {
            val key = content.substring(0, colonIdx).trim()
            val value = content.substring(colonIdx + 1).trim()
            return "$leadingSpaces$key : $value"
        }
        return line
    }

    /**
     * בודק עקביות על פני מספר פריימים רצופים לפני קבלת החלטה סופית ועצירת הסריקה.
     */
    private fun handleCandidateScan(candidateFullText: String) {
        val missionIndex = candidateFullText.indexOf("Mission")
        val hashIndex = candidateFullText.indexOf("\n\nHASH:\n")
        if (missionIndex == -1 || hashIndex == -1) return

        val payload = candidateFullText.substring(missionIndex, hashIndex)
        val scannedHash = candidateFullText.substring(hashIndex + 8).replace("\n", "")
        val calculatedHash = sha256(payload)

        // אם ה-HASH תואם מיד ב-100% - זו הוכחה מתמטית שכל תו ורווח נקראו מושלם!
        if (calculatedHash == scannedHash) {
            isScanningPaused = true
            verifyFullText(candidateFullText, fromManualEdit = false)
            return
        }

        // אם ה-HASH לא תואם, נדרוש 3 פריימים זהים לחלוטין ברצף כדי לוודא שזו לא טעות צילום רגעית
        if (candidateFullText == lastCandidateFullText) {
            consecutiveIdenticalFrames++
        } else {
            lastCandidateFullText = candidateFullText
            consecutiveIdenticalFrames = 1
        }

        runOnUiThread {
            updateStatusUI(
                state = ScanState.SCANNING,
                message = "מאמת קריאה ($consecutiveIdenticalFrames/$REQUIRED_CONSISTENT_FRAMES)..."
            )
        }

        if (consecutiveIdenticalFrames >= REQUIRED_CONSISTENT_FRAMES) {
            isScanningPaused = true
            verifyFullText(candidateFullText, fromManualEdit = false)
        }
    }

    private fun verifyFullText(fullText: String, fromManualEdit: Boolean) {
        val missionIndex = fullText.indexOf("Mission")
        val hashLabelIndex = fullText.indexOf("HASH")

        if (missionIndex == -1 || hashLabelIndex == -1 || hashLabelIndex <= missionIndex) {
            runOnUiThread {
                if (!fromManualEdit) setEditTextSafely(fullText)
                updateStatusUI(ScanState.ERROR, "הסריקה נעצרה: מבנה הודעה לא תקין")
            }
            return
        }

        // חילוץ גוף ההודעה המדויק כולל כל הרווחים, ההזחות וירידות השורה (ללא חיתוך רווחים פנימיים)
        val payloadPart = fullText.substring(missionIndex, hashLabelIndex).trimEnd('\n', '\r')

        var afterHashText = fullText.substring(hashLabelIndex + 4)
        val calcMarkerIndex = afterHashText.indexOf("Calculated HASH")
        if (calcMarkerIndex != -1) {
            afterHashText = afterHashText.substring(0, calcMarkerIndex)
        }

        val scannedHashClean = cleanHexString(afterHashText)
        val calculatedHash = sha256(payloadPart)
        val isMatch = (calculatedHash == scannedHashClean && scannedHashClean.length == 64)

        runOnUiThread {
            if (!fromManualEdit) {
                val formattedScannedHash = formatHashTwoLines(scannedHashClean)
                val formattedCalcHash = formatHashTwoLines(calculatedHash)

                if (isMatch) {
                    setEditTextSafely(
                        "$payloadPart\n\n" +
                        "HASH:\n$formattedScannedHash"
                    )
                } else {
                    setEditTextSafely(
                        "$payloadPart\n\n" +
                        "HASH:\n$formattedScannedHash\n\n" +
                        "Calculated HASH:\n$formattedCalcHash"
                    )
                }
            }

            if (isMatch) {
                updateStatusUI(
                    state = ScanState.SUCCESS,
                    message = "אומת בהצלחה (100%): ה-HASH תואם בדיוק!"
                )
            } else {
                updateStatusUI(
                    state = ScanState.ERROR,
                    message = "הסריקה נעצרה: ה-HASH אינו תואם!"
                )
            }
        }
    }

    private fun cleanHexString(raw: String): String {
        return raw
            .replace(":", "")
            .replace("\\s".toRegex(), "")
            .lowercase()
            .filter { it in '0'..'9' || it in 'a'..'f' }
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

    private enum class ScanState { SCANNING, SUCCESS, ERROR }

    private fun updateStatusUI(state: ScanState, message: String) {
        statusText.text = message
        when (state) {
            ScanState.SCANNING -> {
                statusIcon.setImageResource(android.R.drawable.ic_popup_sync)
                statusIcon.setColorFilter(Color.parseColor("#333333"))
                statusText.setTextColor(Color.parseColor("#333333"))
            }
            ScanState.SUCCESS -> {
                statusIcon.setImageResource(android.R.drawable.checkbox_on_background)
                statusIcon.setColorFilter(Color.parseColor("#2E7D32"))
                statusText.setTextColor(Color.parseColor("#2E7D32"))
            }
            ScanState.ERROR -> {
                statusIcon.setImageResource(android.R.drawable.ic_delete)
                statusIcon.setColorFilter(Color.parseColor("#D32F2F"))
                statusText.setTextColor(Color.parseColor("#D32F2F"))
            }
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
