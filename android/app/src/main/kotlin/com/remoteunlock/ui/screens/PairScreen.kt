package com.remoteunlock.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import com.remoteunlock.qr.QrScanner
import java.util.concurrent.Executors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairScreen(
    onDone: () -> Unit,
    vm: PairViewModel = viewModel()
) {
    val context = LocalContext.current
    val cameraPermission = remember { mutableStateOf(false) }
    val pairingState by vm.state.collectAsState()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> cameraPermission.value = granted }

    LaunchedEffect(Unit) { permissionLauncher.launch(Manifest.permission.CAMERA) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Pair Phone") },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.Center
        ) {
            when (val state = pairingState) {
                is PairingState.Idle, is PairingState.Scanning -> {
                    if (cameraPermission.value) {
                        CameraPreview(
                            modifier = Modifier.fillMaxSize(),
                            onQrDetected = { json -> vm.onQrScanned(json) }
                        )
                        Card(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(16.dp)
                        ) {
                            Text(
                                "Point at the QR code on your Linux desktop",
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    } else {
                        Text("Camera permission required to scan QR")
                    }
                }
                is PairingState.Connecting -> {
                    CircularProgressIndicator()
                    Text("Establishing secure connection…", Modifier.padding(top = 80.dp))
                }
                is PairingState.Success -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("✓ Paired with ${state.peerName}", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = onDone) { Text("Done") }
                    }
                }
                is PairingState.Error -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Pairing failed: ${state.message}", color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = { vm.reset() }) { Text("Try again") }
                    }
                }
            }
        }
    }
}

// FIX: @OptIn(ExperimentalGetImage::class) required here because QrScanner is now
// annotated at class level with @ExperimentalGetImage.  Without this, the Kotlin
// compiler reports an error when this function instantiates QrScanner.
@OptIn(ExperimentalGetImage::class)
@Composable
private fun CameraPreview(
    modifier: Modifier = Modifier,
    onQrDetected: (String) -> Unit
) {
    val context        = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // FIX (round 1): shut the executor down when the composable leaves composition
    // to prevent a permanent background thread leak.
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
            cameraProviderFuture.addListener({
                val cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { ia ->
                        ia.setAnalyzer(executor, QrScanner { qrJson ->
                            ia.clearAnalyzer()
                            onQrDetected(qrJson)
                        })
                    }
                try {
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                    )
                } catch (e: Exception) { /* camera unavailable */ }
            }, context.mainExecutor)
            previewView
        }
    )
}
