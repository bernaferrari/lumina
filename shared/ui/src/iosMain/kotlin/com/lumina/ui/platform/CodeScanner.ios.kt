package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import org.jetbrains.compose.resources.stringResource
import kotlinx.cinterop.ObjCAction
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
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSSelectorFromString
import platform.UIKit.UIApplication
import platform.UIKit.UIButton
import platform.UIKit.UIButtonTypeSystem
import platform.UIKit.UIColor
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIControlStateNormal
import platform.UIKit.UIViewController
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue

/** A full-screen camera that closes on the first QR code it reads. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class CodeScannerController(private val cancelLabel: String, private val onCode: (String) -> Unit) :
    UIViewController(nibName = null, bundle = null),
    AVCaptureMetadataOutputObjectsDelegateProtocol {
    private val session = AVCaptureSession()
    private var delivered = false

    override fun viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor.blackColor
        val device = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) ?: return
        val input = AVCaptureDeviceInput.deviceInputWithDevice(device, null) ?: return
        if (session.canAddInput(input)) session.addInput(input)
        val output = AVCaptureMetadataOutput()
        if (session.canAddOutput(output)) {
            session.addOutput(output)
            output.setMetadataObjectsDelegate(this, dispatch_get_main_queue())
            output.metadataObjectTypes = listOf(AVMetadataObjectTypeQRCode)
        }
        val preview = AVCaptureVideoPreviewLayer(session = session)
        preview.videoGravity = AVLayerVideoGravityResizeAspectFill
        preview.setFrame(view.bounds)
        view.layer.addSublayer(preview)
        val close = UIButton.buttonWithType(UIButtonTypeSystem)
        close.setTitle(cancelLabel, forState = UIControlStateNormal)
        close.setTitleColor(UIColor.whiteColor, forState = UIControlStateNormal)
        close.setFrame(CGRectMake(20.0, 54.0, 90.0, 44.0))
        close.addTarget(this, NSSelectorFromString("cancel"), UIControlEventTouchUpInside)
        view.addSubview(close)
        dispatch_async(dispatch_get_global_queue(0L, 0uL)) { session.startRunning() }
    }

    @ObjCAction
    fun cancel() {
        session.stopRunning()
        dismissViewControllerAnimated(true, null)
    }

    override fun captureOutput(output: AVCaptureOutput, didOutputMetadataObjects: List<*>, fromConnection: AVCaptureConnection) {
        if (delivered) return
        val code = didOutputMetadataObjects.filterIsInstance<AVMetadataMachineReadableCodeObject>()
            .firstNotNullOfOrNull { it.stringValue?.trim()?.takeIf(String::isNotEmpty) } ?: return
        delivered = true
        session.stopRunning()
        dismissViewControllerAnimated(true) { onCode(code) }
    }
}

@Composable
internal actual fun rememberCodeScanner(onScanned: (String) -> Unit): (() -> Unit)? {
    val deliver = rememberUpdatedState(onScanned)
    val cancelLabel = stringResource(Res.string.cancel)
    if (AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) == null) return null
    return remember(cancelLabel) {
        {
            var top = UIApplication.sharedApplication.keyWindow?.rootViewController
            while (top?.presentedViewController != null) top = top.presentedViewController
            top?.presentViewController(CodeScannerController(cancelLabel) { deliver.value(it) }, animated = true, completion = null)
        }
    }
}
