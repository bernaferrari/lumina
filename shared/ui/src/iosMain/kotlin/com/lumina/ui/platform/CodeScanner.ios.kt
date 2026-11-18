package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.pio_scanner_not_ready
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
import platform.CoreGraphics.CGRectMake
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
        close.setFrame(CGRectMake(20.0, 54.0, 90.0, 44.0))
        close.addTarget(this, NSSelectorFromString("cancel"), UIControlEventTouchUpInside)
        view.addSubview(close)
        when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo)) {
            AVAuthorizationStatusAuthorized -> startScanner()
            AVAuthorizationStatusNotDetermined -> AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted ->
                dispatch_async(dispatch_get_main_queue()) {
                    if (!closed) {
                        if (granted) startScanner() else showUnavailable()
                    }
                }
            }
            else -> showUnavailable()
        }
    }

    private fun startScanner() {
        val device = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) ?: return showUnavailable()
        val input = AVCaptureDeviceInput.deviceInputWithDevice(device, null) ?: return showUnavailable()
        val output = AVCaptureMetadataOutput()
        if (!session.canAddInput(input)) return showUnavailable()
        session.addInput(input)
        if (!session.canAddOutput(output)) return showUnavailable()
        session.addOutput(output)
        if (AVMetadataObjectTypeQRCode !in output.availableMetadataObjectTypes) return showUnavailable()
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
                dispatch_async(dispatch_get_main_queue()) { if (!closed) showUnavailable() }
            }
        }
    }

    override fun viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.setFrame(view.bounds)
    }

    private fun showUnavailable() {
        preview?.removeFromSuperlayer()
        preview = null
        val label = UILabel()
        label.text = unavailableLabel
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
    fun cancel() {
        closeCamera()
        dismissViewControllerAnimated(true, null)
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

@Composable
internal actual fun rememberCodeScanner(onScanned: (String) -> Unit): (() -> Unit)? {
    val deliver = rememberUpdatedState(onScanned)
    val cancelLabel = stringResource(Res.string.cancel)
    val unavailableLabel = stringResource(Res.string.pio_scanner_not_ready)
    if (AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) == null) return null
    return remember(cancelLabel, unavailableLabel) {
        {
            var top = UIApplication.sharedApplication.keyWindow?.rootViewController
            while (top?.presentedViewController != null) top = top.presentedViewController
            val scanner = CodeScannerController(cancelLabel, unavailableLabel) { deliver.value(it) }
            scanner.modalPresentationStyle = UIModalPresentationFullScreen
            top?.presentViewController(scanner, animated = true, completion = null)
        }
    }
}
