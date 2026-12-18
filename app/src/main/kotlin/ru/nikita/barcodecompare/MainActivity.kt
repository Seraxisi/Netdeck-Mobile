package ru.nikita.barcodecompare

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup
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
        const val SHOW_MS = 3000L
        const val REF_SHOW_MS = 1500L
        const val GREEN = 0xFF1B8E3E.toInt()
        const val RED = 0xFFC62828.toInt()
        const val BLUE = 0xFF1565C0.toInt()
    }

    private lateinit var previewView: PreviewView
    private lateinit var overlay: LinearLayout
    private lateinit var resultText: TextView
    private lateinit var codeText: TextView
    private lateinit var refText: TextView
    private lateinit var statsText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { overlay.visibility = android.view.View.GONE }
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build()
    )

    private var camera: Camera? = null
    private var torchOn = false

    private var reference: String? = null
    private var armed = true
    private var lastValue: String? = null
    private var lastSeen = 0L
    private var okCount = 0
    private var badCount = 0

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else refText.text = "Нужен доступ к камере (Настройки → Приложения)"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        updateTop()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        root.addView(previewView, ViewGroup.LayoutParams(-1, -1))

        // Верхняя панель: эталон и счётчики
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB3000000.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        refText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f }
        statsText = TextView(this).apply { setTextColor(0xFFCCCCCC.toInt()); textSize = 14f }
        top.addView(refText)
        top.addView(statsText)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Нижние кнопки
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xB3000000.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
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
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // Оверлей результата на весь экран
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = android.view.View.GONE
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setOnClickListener { visibility = android.view.View.GONE }
        }
        resultText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 44f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        codeText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        overlay.addView(resultText)
        overlay.addView(codeText)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    private fun updateTop() {
        val ref = reference
        refText.text = if (ref == null) "Наведи на код коробки — он станет эталоном" else "Эталон: $ref"
        statsText.text = "Совпало: $okCount   Не совпало: $badCount"
    }

    private fun resetReference() {
        reference = null
        lastValue = null
        armed = true
        okCount = 0
        badCount = 0
        handler.removeCallbacks(hideRunnable)
        overlay.visibility = android.view.View.GONE
        updateTop()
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
        lastSeen = now

        val ref = reference
        if (ref == null) {
            reference = value
            armed = false          // тот же код ещё в кадре — не считать его сверкой
            lastValue = value
            updateTop()
            show(BLUE, "ЭТАЛОН ЗАДАН", value, REF_SHOW_MS)
            buzz(60)
            return
        }

        // после задания эталона ждём, пока код уйдёт из кадра или появится другой
        if (!armed) {
            if (gap > 800 || value != ref) armed = true else return
        }

        val isNew = value != lastValue || gap > 800
        lastValue = value
        val match = value == ref
        if (isNew) {
            if (match) okCount++ else badCount++
            updateTop()
            buzz(if (match) 60 else 300)
        }
        if (match) show(GREEN, "СОВПАЛО", value, SHOW_MS)
        else show(RED, "НЕ СОВПАЛО", value, SHOW_MS)
    }

    private fun show(color: Int, title: String, code: String, ms: Long) {
        overlay.setBackgroundColor(color)
        resultText.text = title
        codeText.text = code
        overlay.visibility = android.view.View.VISIBLE
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, ms)
    }

    private fun buzz(ms: Long) {
        val v = getSystemService(Vibrator::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    override fun onDestroy() {
        super.onDestroy()
        scanner.close()
        analysisExecutor.shutdown()
    }
}
