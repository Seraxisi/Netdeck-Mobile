package ru.nikita.barcodecompare

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private companion object {
        const val COOLDOWN_MS = 5000L
        const val GREEN = 0xFF1B8E3E.toInt()
        const val RED = 0xFFC62828.toInt()
        const val BLUE = 0xFF1565C0.toInt()
        const val IDLE = 0xFF263238.toInt()
    }

    private lateinit var previewView: PreviewView
    private lateinit var resultPanel: LinearLayout
    private lateinit var resultText: TextView
    private lateinit var codeText: TextView
    private lateinit var timerText: TextView
    private lateinit var refText: TextView
    private lateinit var statsText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build()
    )

    private var camera: Camera? = null
    private var torchOn = false

    private var reference: String? = null
    private var lastValue: String? = null
    private var lastSeen = 0L
    private var cooldownUntil = 0L
    private var okCount = 0
    private var badCount = 0

    private val tick = object : Runnable {
        override fun run() {
            val left = cooldownUntil - SystemClock.elapsedRealtime()
            if (left <= 0) {
                showIdle()
            } else {
                timerText.text = "Следующий скан через ${(left + 999) / 1000} с"
                handler.postDelayed(this, 200)
            }
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else refText.text = "Нужен доступ к камере (Настройки → Приложения)"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        updateTop()
        showIdle()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // Верхняя панель: эталон и счётчики
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF111111.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        refText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f }
        statsText = TextView(this).apply { setTextColor(0xFFCCCCCC.toInt()); textSize = 14f }
        top.addView(refText)
        top.addView(statsText)
        root.addView(top, LinearLayout.LayoutParams(-1, -2))

        // Небольшое окно камеры
        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        val cameraBox = FrameLayout(this).apply { addView(previewView, FrameLayout.LayoutParams(-1, -1)) }
        root.addView(cameraBox, LinearLayout.LayoutParams(-1, 0, 4f))

        // Панель результата под камерой
        resultPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        resultText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        codeText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        timerText = TextView(this).apply {
            setTextColor(0xFFEEEEEE.toInt()); textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        resultPanel.addView(resultText)
        resultPanel.addView(codeText)
        resultPanel.addView(timerText)
        root.addView(resultPanel, LinearLayout.LayoutParams(-1, 0, 5f))

        // Нижние кнопки
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF111111.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val resetBtn = Button(this).apply {
            text = "Новый эталон"
            setOnClickListener { resetReference() }
        }
        val torchBtn = Button(this).apply {
            text = "Фонарик"
            setOnClickListener {
                torchOn = !torchOn
                camera?.cameraControl?.enableTorch(torchOn)
            }
        }
        bottom.addView(resetBtn, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(torchBtn, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2))

        setContentView(root)
    }

    private fun updateTop() {
        val ref = reference
        refText.text = if (ref == null) "Наведи на код коробки — он станет эталоном" else "Эталон: $ref"
        statsText.text = "Совпало: $okCount   Не совпало: $badCount"
    }

    private fun showIdle() {
        resultPanel.setBackgroundColor(IDLE)
        resultText.text = if (reference == null) "Сканируй эталон" else "Готов к скану"
        codeText.text = ""
        timerText.text = ""
    }

    private fun resetReference() {
        reference = null
        lastValue = null
        okCount = 0
        badCount = 0
        cooldownUntil = 0
        handler.removeCallbacks(tick)
        updateTop()
        showIdle()
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

            val selector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                ).build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(selector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(analysisExecutor) { proxy ->
                val media = proxy.image
                if (media == null) {
                    proxy.close()
                    return@setAnalyzer
                }
                val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
                scanner.process(input)
                    .addOnSuccessListener { codes ->
                        val value = codes.firstNotNullOfOrNull { it.rawValue }
                        if (value != null) runOnUiThread { onCode(value.trim()) }
                    }
                    .addOnCompleteListener { proxy.close() }
            }

            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun onCode(value: String) {
        if (value.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val gap = now - lastSeen
        lastSeen = now                       // обновляем всегда, даже во время паузы

        if (now < cooldownUntil) return      // пауза 5 с между сканами
        // тот же код всё ещё перед камерой — не считать повторно
        if (value == lastValue && gap < 800) return

        lastValue = value
        val ref = reference
        if (ref == null) {
            reference = value
            updateTop()
            showResult(BLUE, "ЭТАЛОН ЗАДАН", value)
            buzz(60)
            return
        }

        val match = value == ref
        if (match) okCount++ else badCount++
        updateTop()
        showResult(if (match) GREEN else RED, if (match) "СОВПАЛО" else "НЕ СОВПАЛО", value)
        buzz(if (match) 60 else 300)
    }

    private fun showResult(color: Int, title: String, code: String) {
        resultPanel.setBackgroundColor(color)
        resultText.text = title
        codeText.text = code
        cooldownUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    private fun buzz(ms: Long) {
        val v = getSystemService(Vibrator::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tick)
        scanner.close()
        analysisExecutor.shutdown()
    }
}
