package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/** Google's code scanner: its own camera screen, no camera permission for Lumina to ask. */
@Composable
internal actual fun rememberCodeScanner(onScanned: (String) -> Unit): (() -> Unit)? {
    val context = LocalContext.current
    val deliver = rememberUpdatedState(onScanned)
    return remember(context) {
        val scanner = GmsBarcodeScanning.getClient(
            context,
            GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build(),
        )
        val open: () -> Unit = {
            scanner.startScan()
                .addOnSuccessListener { code ->
                    code.rawValue?.takeIf { it.isNotBlank() }?.let { deliver.value(it.trim()) }
                }
                .addOnFailureListener {
                    // Usually the scanner is still downloading on a fresh install. Never a silent tap.
                    android.widget.Toast.makeText(
                        context,
                        "The scanner isn’t ready yet. Point your camera app at the code, or try again in a moment.",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
        }
        open
    }
}
