package com.remoteunlock.qr

import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage

/**
 * CameraX ImageAnalysis.Analyzer that decodes QR codes via ML Kit.
 * [onQrFound] is called exactly once with the raw QR string value.
 *
 * FIX: @ExperimentalGetImage must annotate the *class*, not just the override method.
 * Placing it only on the method means Kotlin's opt-in checker can still require
 * callers that instantiate QrScanner to declare @OptIn, producing compile errors
 * in strict-mode builds (e.g. AGP 8.x with Kotlin 2.x).
 */
@ExperimentalGetImage
class QrScanner(private val onQrFound: (String) -> Unit) : ImageAnalysis.Analyzer {

    private val options = BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .build()

    private val scanner = BarcodeScanning.getClient(options)
    // FIX: ML Kit's onSuccessListener fires on a background thread; plain `var` is not
    // visible across threads.  @Volatile ensures the write is immediately visible to any
    // thread that reads `found`, preventing onQrFound from being invoked more than once.
    @Volatile private var found = false

    override fun analyze(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image ?: run { imageProxy.close(); return }
        val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)

        scanner.process(image)
            .addOnSuccessListener { barcodes ->
                if (!found) {
                    val value = barcodes.firstOrNull()?.rawValue
                    if (value != null) {
                        found = true
                        onQrFound(value)
                    }
                }
            }
            .addOnCompleteListener { imageProxy.close() }
    }
}
