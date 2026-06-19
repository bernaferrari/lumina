package com.luminaflex.ui.platform

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.AVFoundation.AVAssetWriter
import platform.AVFoundation.AVAssetWriterInput
import platform.AVFoundation.AVAssetWriterInputPixelBufferAdaptor
import platform.AVFoundation.AVAssetWriterStatusCompleted
import platform.AVFoundation.AVFileTypeMPEG4
import platform.AVFoundation.AVEncoderBitRateKey
import platform.AVFoundation.AVFormatIDKey
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVNumberOfChannelsKey
import platform.AVFoundation.AVSampleRateKey
import platform.AVFoundation.AVVideoAverageBitRateKey
import platform.AVFoundation.AVVideoCodecKey
import platform.AVFoundation.AVVideoCodecTypeH264
import platform.AVFoundation.AVVideoCompressionPropertiesKey
import platform.AVFoundation.AVVideoHeightKey
import platform.AVFoundation.AVVideoMaxKeyFrameIntervalKey
import platform.AVFoundation.AVVideoWidthKey
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatFlagIsPacked
import platform.CoreAudioTypes.kAudioFormatFlagIsSignedInteger
import platform.CoreAudioTypes.kAudioFormatFlagsNativeEndian
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreMedia.CMBlockBufferCreateWithMemoryBlock
import platform.CoreMedia.CMFormatDescriptionRef
import platform.CoreMedia.CMSampleBufferCreate
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.kCMTimeInvalid
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferHeightKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelBufferWidthKey
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.numberWithInt
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait

private const val EXPORT_FPS = 30
private const val VIDEO_BITRATE = 4_000_000

actual fun exportSessionRecording(recordingDir: String): String? {
    val frames = SessionRecordingLrecReader.readVideoFrames(recordingDir) ?: return null
    val audio = SessionRecordingLrecReader.readAudio(recordingDir)
    val mp4Path = "$recordingDir/session.mp4"
    val mp4Succeeded = runCatching {
        exportSessionRecordingToMp4(
            frames = frames,
            audio = audio,
            outputPath = mp4Path,
        )
    }.getOrDefault(false)
    if (mp4Succeeded && FileSystem.SYSTEM.exists(mp4Path.toPath())) {
        return mp4Path
    }
    return exportSessionRecordingFrameBundle(recordingDir, frames, audio?.pcm)
}

private fun exportSessionRecordingFrameBundle(
    recordingDir: String,
    frames: List<LrecVideoFrame>,
    audioPcm: ByteArray?,
): String? {
    val exportDir = "$recordingDir/export"
    val exportPath = exportDir.toPath()
    FileSystem.SYSTEM.createDirectories(exportPath)
    frames.forEachIndexed { index, frame ->
        val framePath = exportPath / "%06d.rgba".format(index)
        FileSystem.SYSTEM.write(framePath) { write(frame.rgba) }
    }
    audioPcm?.let { pcm ->
        FileSystem.SYSTEM.write(exportPath / "audio.pcm") { write(pcm) }
    }
    return exportDir
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun exportSessionRecordingToMp4(
    frames: List<LrecVideoFrame>,
    audio: LrecAudio?,
    outputPath: String,
): Boolean = memScoped {
    if (frames.isEmpty()) return false
    val first = frames.first()
    val width = evenDimension(first.width)
    val height = evenDimension(first.height)
    if (width <= 0 || height <= 0) return false

    val outputUrl = NSURL.fileURLWithPath(outputPath)
    NSFileManager.defaultManager.removeItemAtURL(outputUrl, error = null)

    val writer = AVAssetWriter(outputUrl, AVFileTypeMPEG4, null) ?: return false
    writer.shouldOptimizeForNetworkUse = true

    val videoSettings = mapOf<Any?, Any?>(
        AVVideoCodecKey to AVVideoCodecTypeH264,
        AVVideoWidthKey to NSNumber.numberWithInt(width),
        AVVideoHeightKey to NSNumber.numberWithInt(height),
        AVVideoCompressionPropertiesKey to mapOf<Any?, Any?>(
            AVVideoAverageBitRateKey to NSNumber.numberWithInt(VIDEO_BITRATE),
            AVVideoMaxKeyFrameIntervalKey to NSNumber.numberWithInt(EXPORT_FPS),
        ),
    )
    val videoInput = AVAssetWriterInput.assetWriterInputWithMediaType(
        mediaType = AVMediaTypeVideo,
        outputSettings = videoSettings,
        sourceFormatHint = null,
    ) ?: return false
    videoInput.expectsMediaDataInRealTime = false

    val pixelBufferAttributes = mapOf<Any?, Any?>(
        kCVPixelBufferPixelFormatTypeKey to NSNumber.numberWithInt(kCVPixelFormatType_32BGRA.toInt()),
        kCVPixelBufferWidthKey to NSNumber.numberWithInt(width),
        kCVPixelBufferHeightKey to NSNumber.numberWithInt(height),
    )
    val pixelBufferAdaptor = AVAssetWriterInputPixelBufferAdaptor.assetWriterInputPixelBufferAdaptorWithAssetWriterInput(
        input = videoInput,
        sourcePixelBufferAttributes = pixelBufferAttributes,
    ) ?: return false

    val audioInput = audio?.let { lrecAudio ->
        createAudioWriterInput(lrecAudio)?.takeIf { writer.canAddInput(it) }
    }

    if (!writer.canAddInput(videoInput)) return false
    writer.addInput(videoInput)
    audioInput?.let(writer::addInput)

    if (!writer.startWriting()) return false
    writer.startSessionAtSourceTime(CMTimeMake(0, 1))

    frames.forEachIndexed { index, frame ->
        while (!videoInput.isReadyForMoreMediaData) {
            NSThread.sleepForTimeInterval(0.005)
        }
        val pixelBuffer = createPixelBufferFromRgba(
            rgba = frame.rgba,
            sourceWidth = frame.width,
            sourceHeight = frame.height,
            targetWidth = width,
            targetHeight = height,
        ) ?: return false
        val presentationTime = CMTimeMake(index.convert(), EXPORT_FPS.convert())
        if (!pixelBufferAdaptor.appendPixelBuffer(pixelBuffer, withPresentationTime = presentationTime)) {
            return false
        }
    }
    videoInput.markAsFinished()

    audioInput?.let { input ->
        val maxDuration = CMTimeMake(frames.size.convert(), EXPORT_FPS.convert())
        if (audio != null) {
            appendPcmAudio(input, audio, maxDuration)
        }
        input.markAsFinished()
    }

    val semaphore = dispatch_semaphore_create(0)
    var finished = false
    writer.finishWritingWithCompletionHandler {
        finished = writer.status == AVAssetWriterStatusCompleted
        dispatch_semaphore_signal(semaphore)
    }
    dispatch_semaphore_wait(semaphore, DISPATCH_TIME_FOREVER)
    finished
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun MemScope.createAudioWriterInput(audio: LrecAudio): AVAssetWriterInput? {
    val channels = audio.channels.coerceIn(1, 2)
    val outputSettings = mapOf<Any?, Any?>(
        AVFormatIDKey to NSNumber.numberWithInt(kAudioFormatMPEG4AAC.toInt()),
        AVSampleRateKey to NSNumber.numberWithInt(audio.sampleRate),
        AVNumberOfChannelsKey to NSNumber.numberWithInt(channels),
        AVEncoderBitRateKey to NSNumber.numberWithInt(128_000),
    )
    val asbd = alloc<AudioStreamBasicDescription>().apply {
        mSampleRate = audio.sampleRate.toDouble()
        mFormatID = kAudioFormatLinearPCM
        mFormatFlags = (
            kAudioFormatFlagIsSignedInteger or
                kAudioFormatFlagsNativeEndian or
                kAudioFormatFlagIsPacked
            ).toUInt()
        mBytesPerPacket = (channels * 2).toUInt()
        mFramesPerPacket = 1u
        mBytesPerFrame = (channels * 2).toUInt()
        mChannelsPerFrame = channels.toUInt()
        mBitsPerChannel = 16u
        mReserved = 0u
    }
    val formatDescription = alloc<CPointerVar<CMFormatDescriptionRef>>()
    val status = platform.CoreMedia.CMAudioFormatDescriptionCreate(
        allocator = null,
        asbd = asbd.ptr,
        layoutSize = 0u,
        layout = null,
        magicCookieSize = 0u,
        magicCookie = null,
        extensions = null,
        formatDescriptionOut = formatDescription.ptr,
    )
    if (status != 0) return null
    return AVAssetWriterInput.assetWriterInputWithMediaType(
        mediaType = AVMediaTypeAudio,
        outputSettings = outputSettings,
        sourceFormatHint = formatDescription.value,
    )
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun MemScope.appendPcmAudio(
    writerInput: AVAssetWriterInput,
    audio: LrecAudio,
    maxDuration: CMTime,
): Boolean {
    if (audio.pcm.isEmpty()) return true
    val channels = audio.channels.coerceIn(1, 2)
    val bytesPerFrame = channels * 2
    if (audio.pcm.size < bytesPerFrame) return true

    val maxFrames = (maxDuration.value * audio.sampleRate.convert()) / maxDuration.timescale.convert()
    val maxBytes = (maxFrames * bytesPerFrame).toInt().coerceAtMost(audio.pcm.size)
    val trimmedBytes = maxBytes - (maxBytes % bytesPerFrame)
    if (trimmedBytes <= 0) return true
    val frameCount = trimmedBytes / bytesPerFrame

    val asbd = alloc<AudioStreamBasicDescription>().apply {
        mSampleRate = audio.sampleRate.toDouble()
        mFormatID = kAudioFormatLinearPCM
        mFormatFlags = (
            kAudioFormatFlagIsSignedInteger or
                kAudioFormatFlagsNativeEndian or
                kAudioFormatFlagIsPacked
            ).toUInt()
        mBytesPerPacket = bytesPerFrame.toUInt()
        mFramesPerPacket = 1u
        mBytesPerFrame = bytesPerFrame.toUInt()
        mChannelsPerFrame = channels.toUInt()
        mBitsPerChannel = 16u
        mReserved = 0u
    }
    val formatDescription = alloc<CPointerVar<CMFormatDescriptionRef>>()
    if (platform.CoreMedia.CMAudioFormatDescriptionCreate(
            allocator = null,
            asbd = asbd.ptr,
            layoutSize = 0u,
            layout = null,
            magicCookieSize = 0u,
            magicCookie = null,
            extensions = null,
            formatDescriptionOut = formatDescription.ptr,
        ) != 0
    ) {
        return false
    }

    val sampleBuffer = alloc<CPointerVar<CMSampleBufferRef>>()
    val blockBuffer = alloc<CPointerVar<platform.CoreMedia.CMBlockBufferRef>>()
    val timing = alloc<CMSampleTimingInfo>().apply {
        duration = CMTimeMake(frameCount.convert(), audio.sampleRate.convert())
        presentationTimeStamp = CMTimeMake(0, 1)
        decodeTimeStamp = kCMTimeInvalid
    }

    val sampleStatus = audio.pcm.usePinned { pinned ->
        val blockStatus = CMBlockBufferCreateWithMemoryBlock(
            allocator = null,
            memoryBlock = pinned.addressOf(0),
            blockLength = trimmedBytes.convert(),
            blockAllocator = null,
            customBlockSource = null,
            offsetToData = 0u,
            dataLength = trimmedBytes.convert(),
            flags = 0u,
            blockBufferOut = blockBuffer.ptr,
        )
        if (blockStatus != 0) return@usePinned blockStatus

        CMSampleBufferCreate(
            allocator = null,
            dataBuffer = blockBuffer.value,
            dataReady = true,
            makeDataReadyCallback = null,
            refcon = null,
            formatDescription = formatDescription.value,
            sampleCount = frameCount.convert(),
            sampleTimingEntryCount = 1u,
            sampleTimingArray = timing.ptr,
            sampleSizeEntryCount = 0u,
            sampleSizeArray = null,
            sampleBufferOut = sampleBuffer.ptr,
        )
    }
    if (sampleStatus != 0) return false

    while (!writerInput.isReadyForMoreMediaData) {
        NSThread.sleepForTimeInterval(0.005)
    }
    return writerInput.appendSampleBuffer(sampleBuffer.value)
}

@OptIn(ExperimentalForeignApi::class)
private fun MemScope.createPixelBufferFromRgba(
    rgba: ByteArray,
    sourceWidth: Int,
    sourceHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
): CVPixelBufferRef? {
    val pixelBufferOut = alloc<CPointerVar<CVPixelBufferRef>>()
    val createStatus = CVPixelBufferCreate(
        allocator = null,
        width = targetWidth.convert(),
        height = targetHeight.convert(),
        pixelFormatType = kCVPixelFormatType_32BGRA,
        pixelBufferAttributes = null,
        pixelBufferOut = pixelBufferOut.ptr,
    )
    if (createStatus != 0) return null
    val pixelBuffer = pixelBufferOut.value ?: return null

    CVPixelBufferLockBaseAddress(pixelBuffer, 0u)
    val baseAddress = CVPixelBufferGetBaseAddress(pixelBuffer)?.reinterpret<UByteVar>() ?: run {
        CVPixelBufferUnlockBaseAddress(pixelBuffer, 0u)
        return null
    }
    val bytesPerRow = CVPixelBufferGetBytesPerRow(pixelBuffer).toInt()
    val copyWidth = sourceWidth.coerceAtMost(targetWidth)
    val copyHeight = sourceHeight.coerceAtMost(targetHeight)
    for (row in 0 until copyHeight) {
        val srcRow = row * copyWidth * 4
        val dstRow = row * bytesPerRow
        for (col in 0 until copyWidth) {
            val srcIndex = srcRow + col * 4
            if (srcIndex + 3 >= rgba.size) continue
            val dstIndex = dstRow + col * 4
            baseAddress[dstIndex] = rgba[srcIndex + 2]
            baseAddress[dstIndex + 1] = rgba[srcIndex + 1]
            baseAddress[dstIndex + 2] = rgba[srcIndex]
            baseAddress[dstIndex + 3] = rgba[srcIndex + 3]
        }
    }
    CVPixelBufferUnlockBaseAddress(pixelBuffer, 0u)
    return pixelBuffer
}

private fun evenDimension(value: Int): Int {
    if (value <= 0) return value
    return if (value % 2 == 0) value else value + 1
}