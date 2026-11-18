package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.pio_camera_access_denied
import com.lumina.ui.res.pio_camera_start_failed
import com.lumina.ui.res.pio_camera_unavailable
import com.lumina.ui.security.LocalAppPrivacyLocked
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import org.jetbrains.compose.resources.stringResource
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureMetadataOutput
import platform.AVFoundation.AVCaptureMetadataOutputObjectsDelegateProtocol
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataMachineReadableCodeObject
import platform.AVFoundation.AVMetadataObjectTypeQRCode
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.Foundation.NSSelectorFromString
import platform.UIKit.UIApplication
import platform.UIKit.UIButton
import platform.UIKit.UIButtonTypeSystem
import platform.UIKit.UIColor
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIControlStateNormal
import platform.UIKit.UILabel
import platform.UIKit.UIModalPresentationFullScreen
import platform.UIKit.NSTextAlignmentCenter
import platform.UIKit.UIViewController
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create

/** A full-screen camera that closes on the first QR code it reads. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class CodeScannerController(
    private val cancelLabel: String,
    private val unavailableLabel: String,
    private val permissionDeniedLabel: String,
    private val startupFailureLabel: String,
    private val onCode: (String) -> Unit,
) :
    UIViewController(nibName = null, bundle = null),
    AVCaptureMetadataOutputObjectsDelegateProtocol {
    private val session = AVCaptureSession()
    private val cameraQueue = dispatch_queue_create("com.lumina.qr-camera", null)
    private var preview: AVCaptureVideoPreviewLayer? = null
    private var closed = false

    override fun viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor.blackColor
        val close = UIButton.buttonWithType(UIButtonTypeSystem)
        close.setTitle(cancelLabel, forState = UIControlStateNormal)
        close.setTitleColor(UIColor.whiteColor, forState = UIControlStateNormal)
        close.translatesAutoresizingMaskIntoConstraints = false
        close.addTarget(this, NSSelectorFromString("cancel"), UIControlEventTouchUpInside)
        view.addSubview(close)
        close.leadingAnchor.constraintEqualToAnchor(view.safeAreaLayoutGuide.leadingAnchor, constant = 20.0).active = true
        close.topAnchor.constraintEqualToAnchor(view.safeAreaLayoutGuide.topAnchor).active = true
        close.heightAnchor.constraintGreaterThanOrEqualToConstant(44.0).active = true
        val camera = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) ?: return showError(unavailableLabel)
        when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo)) {
            AVAuthorizationStatusAuthorized -> startScanner(camera)
            AVAuthorizationStatusNotDetermined -> AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted ->
                dispatch_async(dispatch_get_main_queue()) {
                    if (!closed) {
                        if (granted) startScanner(camera) else showError(permissionDeniedLabel)
                    }
                }
            }
            else -> showError(permissionDeniedLabel)
        }
    }

    private fun startScanner(device: AVCaptureDevice) {
        val input = AVCaptureDeviceInput.deviceInputWithDevice(device, null) ?: return showError(startupFailureLabel)
        val output = AVCaptureMetadataOutput()
        if (!session.canAddInput(input)) return showError(startupFailureLabel)
        session.addInput(input)
        if (!session.canAddOutput(output)) return showError(startupFailureLabel)
        session.addOutput(output)
        if (AVMetadataObjectTypeQRCode !in output.availableMetadataObjectTypes) return showError(startupFailureLabel)
        output.setMetadataObjectsDelegate(this, dispatch_get_main_queue())
        output.metadataObjectTypes = listOf(AVMetadataObjectTypeQRCode)
        preview = AVCaptureVideoPreviewLayer(session = session).also { layer ->
            layer.videoGravity = AVLayerVideoGravityResizeAspectFill
            layer.setFrame(view.bounds)
            view.layer.insertSublayer(layer, atIndex = 0u)
        }
        dispatch_async(cameraQueue) {
            session.startRunning()
            if (!session.running) {
                dispatch_async(dispatch_get_main_queue()) { if (!closed) showError(startupFailureLabel) }
            }
        }
    }

    override fun viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.setFrame(view.bounds)
    }

    private fun showError(message: String) {
        preview?.removeFromSuperlayer()
        preview = null
        val label = UILabel()
        label.text = message
        label.textColor = UIColor.whiteColor
        label.textAlignment = NSTextAlignmentCenter
        label.numberOfLines = 0
        label.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(label)
        label.centerYAnchor.constraintEqualToAnchor(view.centerYAnchor).active = true
        label.leadingAnchor.constraintEqualToAnchor(view.safeAreaLayoutGuide.leadingAnchor, constant = 24.0).active = true
        label.trailingAnchor.constraintEqualToAnchor(view.safeAreaLayoutGuide.trailingAnchor, constant = -24.0).active = true
    }

    @ObjCAction
    fun cancel() = dismissScanner(animated = true)

    fun dismissScanner(animated: Boolean) {
        closeCamera()
        if (presentingViewController != null && !isBeingDismissed()) dismissViewControllerAnimated(animated, null)
    }

    private fun closeCamera() {
        if (closed) return
        closed = true
        dispatch_async(cameraQueue) { session.stopRunning() }
    }

    override fun viewDidDisappear(animated: Boolean) {
        super.viewDidDisappear(animated)
        if (presentingViewController == null || isBeingDismissed()) closeCamera()
    }

    override fun captureOutput(output: AVCaptureOutput, didOutputMetadataObjects: List<*>, fromConnection: AVCaptureConnection) {
        if (closed) return
        val code = didOutputMetadataObjects.filterIsInstance<AVMetadataMachineReadableCodeObject>()
            .firstNotNullOfOrNull { it.stringValue?.trim()?.takeIf(String::isNotEmpty) } ?: return
        closeCamera()
        dismissViewControllerAnimated(true) { onCode(code) }
    }
}

private class ScannerPresentation {
    var controller: CodeScannerController? = null

    fun dismiss() {
        controller?.dismissScanner(animated = false)
        controller = null
    }
}

@Composable
internal actual fun rememberCodeScanner(onScanned: (String) -> Unit): (() -> Unit)? {
    val privacyLocked = LocalAppPrivacyLocked.current
    val canDeliver = rememberUpdatedState(!privacyLocked)
    val deliver = rememberUpdatedState(onScanned)
    val presentation = remember { ScannerPresentation() }
    DisposableEffect(privacyLocked) {
        onDispose { presentation.dismiss() }
    }
    if (privacyLocked) return null
    val cancelLabel = stringResource(Res.string.cancel)
    val unavailableLabel = stringResource(Res.string.pio_camera_unavailable)
    val permissionDeniedLabel = stringResource(Res.string.pio_camera_access_denied)
    val startupFailureLabel = stringResource(Res.string.pio_camera_start_failed)
    return remember(cancelLabel, unavailableLabel, permissionDeniedLabel, startupFailureLabel) {
        launch@{
            if (presentation.controller?.presentingViewController != null) return@launch
            var top = UIApplication.sharedApplication.keyWindow?.rootViewController ?: return@launch
            while (true) top = top.presentedViewController ?: break
            lateinit var scanner: CodeScannerController
            scanner = CodeScannerController(cancelLabel, unavailableLabel, permissionDeniedLabel, startupFailureLabel) {
                if (presentation.controller === scanner && canDeliver.value) {
                    presentation.controller = null
                    deliver.value(it)
                }
            }
            scanner.modalPresentationStyle = UIModalPresentationFullScreen
            presentation.controller = scanner
            top.presentViewController(scanner, animated = true, completion = null)
        }
    }
}
