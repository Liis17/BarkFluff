package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.DeferredCreateTeardown

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.databinding.ActivityQrScannerBinding
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.launch
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@AndroidEntryPoint
class QrScannerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQrScannerBinding
    private val qrScannerViewModel: QrScannerViewModel by viewModels()
    private lateinit var cameraExecutor: ExecutorService

    private val isProcessing = AtomicBoolean(false)

    companion object {
        private const val TAG = "QrScannerActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityQrScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()

        if (qrScannerViewModel.state.value == QrScanState.Interrupted) {
            Toast.makeText(this, R.string.fast_auth_qr_expired, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                qrScannerViewModel.state.collect { state ->
                    when (state) {
                        QrScanState.Idle -> Unit
                        QrScanState.Scanning -> {
                            binding.progressScanning.visibility = View.VISIBLE
                            binding.textScanHint.text = getString(R.string.qr_device_data_loading)
                        }
                        is QrScanState.Scanned -> if (qrScannerViewModel.claimResult()) {
                            val response = state.response
                            val intent = Intent(this@QrScannerActivity, FastAuthConfirmActivity::class.java).apply {
                                putExtra(FastAuthConfirmActivity.EXTRA_FAST_AUTH_ID, state.fastAuthId)
                                putExtra(FastAuthConfirmActivity.EXTRA_CONFIRMATION_CODE, response.confirmationCode)
                                putExtra(FastAuthConfirmActivity.EXTRA_DEVICE_NAME, response.deviceName)
                                putExtra(FastAuthConfirmActivity.EXTRA_OS, response.operationSystem)
                                putExtra(FastAuthConfirmActivity.EXTRA_APP_NAME, response.appName)
                                putExtra(FastAuthConfirmActivity.EXTRA_APP_VERSION, response.appVersion)
                                putExtra(FastAuthConfirmActivity.EXTRA_IP, response.ipAddress)
                            }
                            startActivity(intent)
                            finish()
                        }
                        is QrScanState.Failed -> {
                            val error = state.error
                            if (error != null && exitToLoginIfAccountRestricted(error)) return@collect
                            val message = error?.let { accountRestrictionRpcMessage(it) ?: it.message }
                                ?: getString(R.string.unknown_error)
                            Log.e(TAG, "Ошибка scanFastAuth: $message")
                            Toast.makeText(this@QrScannerActivity, message, Toast.LENGTH_LONG).show()
                            finish()
                        }
                        QrScanState.Interrupted -> Unit
                    }
                }
            }
        }

        binding.buttonClose.setOnClickListener { finish() }

        startCamera()
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.surfaceProvider = binding.previewView.surfaceProvider
            }

            val options = BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
            val scanner = BarcodeScanning.getClient(options)

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { analysis ->
                    analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                        processImageProxy(scanner, imageProxy)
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
                Log.e(TAG, "Ошибка запуска камеры", e)
                Toast.makeText(this, R.string.qr_camera_start_error, Toast.LENGTH_SHORT).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(markerClass = [androidx.camera.core.ExperimentalGetImage::class])
    private fun processImageProxy(
        scanner: com.google.mlkit.vision.barcode.BarcodeScanner,
        imageProxy: ImageProxy
    ) {
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }
        if (!isProcessing.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }

        val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { barcodes ->
                val qrValue = barcodes.firstOrNull()?.rawValue
                if (!qrValue.isNullOrBlank()) {
                    runOnUiThread { onQrDetected(qrValue) }
                } else {
                    isProcessing.set(false)
                }
            }
            .addOnFailureListener {
                isProcessing.set(false)
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun onQrDetected(fastAuthId: String) {
        qrScannerViewModel.scan(fastAuthId)
    }

    override fun onDestroy() {
        DeferredCreateTeardown.run(
            isDeferredCreate = { AppLockGate.isDeferredCreate(this) },
            superOnDestroy = { super.onDestroy() },
            cleanup = { cameraExecutor.shutdown() },
        )
    }
}
