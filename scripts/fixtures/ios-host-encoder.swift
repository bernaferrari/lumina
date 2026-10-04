import CoreMedia
import CoreVideo
import Foundation

typealias TestHostEncoder = LuminaHostVideoEncoder

@main
struct HostEncoderCheck {
  static func main() throws {
    let encoder = TestHostEncoder()
    do {
      try encoder.configure(width: 320, height: 240, fps: 30, bitrateKbps: 4_000)
    } catch {
      fatalError(
        "The production iOS host encoder could not start a supported H264 sharing path: \(error)")
    }
    let timestampUs: Int64 = 1_790_000_000_000_123
    let source = try sample(width: 1280, height: 960, timestampUs: timestampUs)
    guard let packet = try encoder.encode(sampleBuffer: source) else {
      fatalError("The actual host encoder produced no first keyframe")
    }
    precondition(
      packet.width == 320 && packet.height == 240, "Capture ignored the advertised encoder limits")
    precondition(
      packet.timestampUs == UInt64(timestampUs), "Encoder replaced captured microsecond PTS")
    precondition(packet.keyframe, "The first host picture must be independently decodable")
    precondition(packet.payload.prefix(4) == Data([0, 0, 0, 1]), "H264 wire packet is not Annex B")
    let caps =
      #"{"transport":"QUIC","video_codec":"H264","audio_codec":"OPUS","bidirectional_audio":true,"bidirectional_video":false,"file_transfer":true,"clipboard_files":true,"collaboration":false,"recording":false,"printing":false,"max_fps":30,"max_width":320,"max_height":240,"bitrate_kbps":4000,"color_space":"SRGB","e2ee":true}"#
    let owner = try NativeViewerSession.open(
      sessionId: "actual-swift-host-encoder", relayEndpoint: nil, capabilitiesJson: caps)
    let decoder = try owner.createMobileVideoDecoder()
    guard
      let picture = try decoder.decode(
        payload: packet.payload, width: packet.width, height: packet.height,
        timestampUs: packet.timestampUs,
        keyframe: packet.keyframe)
    else {
      fatalError("The real owned VideoToolbox H264 decoder rejected the actual host packet")
    }
    let pixels = try picture.rgbaFrame()
    precondition(
      pixels.width == 320 && pixels.height == 240 && pixels.timestampUs == UInt64(timestampUs))
    precondition(pixels.data.count == 320 * 240 * 4)
    precondition(
      abs(Int(pixels.data[pixels.data.startIndex]) - 120) < 12,
      "Real decoded pixels differ from captured picture"
    )
    let recoveringOwner = try NativeViewerSession.open(
      sessionId: "actual-replacement-host-viewer", relayEndpoint: nil, capabilitiesJson: caps)
    let recoveringDecoder = try recoveringOwner.createMobileVideoDecoder()
    let next = try sample(width: 1280, height: 960, timestampUs: timestampUs + 33_333)
    encoder.requestKeyframe()
    guard let recovery = try encoder.encode(sampleBuffer: next) else {
      fatalError("Actual host encoder produced no requested recovery picture")
    }
    precondition(recovery.keyframe, "The actual VideoToolbox encoder ignored keyframe recovery")
    guard
      let recovered = try recoveringDecoder.decode(
        payload: recovery.payload, width: recovery.width,
        height: recovery.height, timestampUs: recovery.timestampUs, keyframe: recovery.keyframe)
    else {
      fatalError("A replacement viewer cannot independently decode the requested recovery picture")
    }
    let recoveredPixels = try recovered.rgbaFrame()
    precondition(recoveredPixels.timestampUs == UInt64(timestampUs + 33_333))
    recoveringDecoder.release()
    try recoveringOwner.disconnect()
    encoder.releaseEncoder()
    let retiredPacket = try encoder.encode(sampleBuffer: source)
    precondition(
      retiredPacket == nil, "A stopped encoder recreated itself from a stale capture callback")
    decoder.release()
    try owner.disconnect()
    try captureRetirement(sample: source)
    try capturedFrameRateIsBounded(timestampUs: timestampUs)
    try timedOutPictureRequiresRecovery(timestampUs: timestampUs, caps: caps)
    print(
      "Actual Swift host H264 -> owned native decoder PASS: 1280x960 capture bounded to320x240, Annex B, first picture and exact microsecond PTS"
    )
  }

  static func timedOutPictureRequiresRecovery(timestampUs: Int64, caps: String) throws {
    let encoder = LuminaHostVideoEncoder()
    try encoder.configure(width: 320, height: 240, fps: 30, bitrateKbps: 4_000)
    defer { encoder.releaseEncoder() }
    let first = try sample(width: 320, height: 240, timestampUs: timestampUs)
    let firstPacket = try encoder.encode(sampleBuffer: first)
    precondition(firstPacket?.keyframe == true)
    let entered = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    let delivered = DispatchSemaphore(value: 0)
    encoder.setOutputDeliveryGate {
      entered.signal()
      precondition(release.wait(timeout: .now() + 2) == .success)
      delivered.signal()
    }
    let delayed = try sample(width: 320, height: 240, timestampUs: timestampUs + 33_333)
    let omitted = try encoder.encode(sampleBuffer: delayed)
    precondition(entered.wait(timeout: .now() + 2) == .success)
    precondition(omitted == nil, "An encoder completion beyond the deadline was published")
    release.signal()
    precondition(delivered.wait(timeout: .now() + 2) == .success)
    encoder.setOutputDeliveryGate(nil)
    let next = try sample(width: 320, height: 240, timestampUs: timestampUs + 66_666)
    guard let recovery = try encoder.encode(sampleBuffer: next) else {
      fatalError("Encoder did not recover after dropping a delayed real completion")
    }
    precondition(recovery.keyframe, "The next packet references an omitted timed-out picture")
    let owner = try NativeViewerSession.open(
      sessionId: "actual-timed-out-host-picture", relayEndpoint: nil, capabilitiesJson: caps)
    let decoder = try owner.createMobileVideoDecoder()
    defer {
      decoder.release()
      try? owner.disconnect()
    }
    guard let picture = try decoder.decode(
      payload: recovery.payload, width: recovery.width, height: recovery.height,
      timestampUs: recovery.timestampUs, keyframe: recovery.keyframe)
    else { fatalError("Deadline recovery cannot decode independently of the omitted picture") }
    let pixels = try picture.rgbaFrame()
    precondition(pixels.timestampUs == UInt64(timestampUs + 66_666))
    print("Actual held VT completion deadline PASS: omitted picture forces independently decodable recovery at exactPTS")
  }

  static func capturedFrameRateIsBounded(timestampUs: Int64) throws {
    let encoder = LuminaHostVideoEncoder()
    try encoder.configure(width: 320, height: 240, fps: 15, bitrateKbps: 4_000)
    defer { encoder.releaseEncoder() }
    var published: [UInt64] = []
    for index in 0..<10 {
      // Repeated recovery requests must not defeat the accepted capture rate.
      if index > 0 { encoder.requestKeyframe() }
      let captured = try sample(
        width: 320, height: 240, timestampUs: timestampUs + Int64(index) * 16_667)
      if let packet = try encoder.encode(sampleBuffer: captured) {
        published.append(packet.timestampUs)
      }
    }
    precondition(
      published == [
        UInt64(timestampUs), UInt64(timestampUs + 66_668), UInt64(timestampUs + 133_336),
      ],
      "The actual host encoder exceeded configured15fps for60Hz capture: \(published.count) pictures"
    )
    try encoder.configure(width: 320, height: 240, fps: 30, bitrateKbps: 4_000)
    let restartedClock = try sample(width: 320, height: 240, timestampUs: 1_000)
    let restartedPacket = try encoder.encode(sampleBuffer: restartedClock)
    precondition(
      restartedPacket?.timestampUs == 1_000,
      "A reconfigured encoder retained the previous capture clock")
    print(
      "Actual Swift accepted capture rate PASS:60Hz input bounded to15fps with exactPTS; recovery retains pacing and reconfigure resets clock"
    )
  }

  static func captureRetirement(sample: CMSampleBuffer) throws {
    let owner = LuminaHostCaptureOwner()
    let encoder = LuminaHostVideoEncoder()
    let epoch = try owner.begin { _ in
      try encoder.configure(width: 320, height: 240, fps: 30, bitrateKbps: 4_000)
    }
    let entered = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    let stopping = DispatchSemaphore(value: 0)
    let stopped = DispatchSemaphore(value: 0)
    owner.offer(epoch: epoch, sample: sample) { captured in
      entered.signal()
      precondition(release.wait(timeout: .now() + 2) == .success)
      precondition((try? encoder.encode(sampleBuffer: captured)) != nil)
    }
    precondition(entered.wait(timeout: .now() + 2) == .success)
    DispatchQueue.global().async {
      stopping.signal()
      let retirement = owner.stop { encoder.releaseEncoder() }!
      owner.finishedStopping(epoch: retirement)
      stopped.signal()
    }
    precondition(stopping.wait(timeout: .now() + 2) == .success)
    precondition(
      stopped.wait(timeout: .now() + .milliseconds(20)) == .timedOut,
      "Stop released the encoder while an admitted capture callback still owned it")
    release.signal()
    precondition(stopped.wait(timeout: .now() + 2) == .success)
    let replacement = try owner.begin { _ in
      try encoder.configure(width: 320, height: 240, fps: 30, bitrateKbps: 4_000)
    }
    precondition(replacement != epoch)
    owner.offer(epoch: epoch, sample: sample) { _ in
      fatalError("Retired capture callback reached the replacement encoder")
    }
    owner.perform(epoch: epoch) { fatalError("Retired capture completion changed the replacement") }
    let delivered = DispatchSemaphore(value: 0)
    owner.offer(epoch: replacement, sample: sample) { captured in
      precondition((try? encoder.encode(sampleBuffer: captured)) != nil)
      delivered.signal()
    }
    precondition(delivered.wait(timeout: .now() + 2) == .success)
    owner.serial { precondition(owner.isRunning) }
    let retirement = owner.stop { encoder.releaseEncoder() }!
    do {
      _ = try owner.begin { _ in fatalError("Recorder restarted before its stop completed") }
      fatalError("Starting while stopping should wait for recorder completion")
    } catch {}
    owner.finishedStopping(epoch: retirement)
    print(
      "Actual queued Swift capture/encoder retirement PASS: stop drains the current callback, stale frames/completions cannot affect replacement"
    )
  }

  static func sample(width: Int, height: Int, timestampUs: Int64) throws -> CMSampleBuffer {
    var buffer: CVPixelBuffer?
    precondition(
      CVPixelBufferCreate(
        kCFAllocatorDefault, width, height, kCVPixelFormatType_32BGRA,
        [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary, &buffer) == kCVReturnSuccess)
    let image = buffer!
    CVPixelBufferLockBaseAddress(image, [])
    let stride = CVPixelBufferGetBytesPerRow(image)
    let pixels = CVPixelBufferGetBaseAddress(image)!.assumingMemoryBound(to: UInt8.self)
    for row in 0..<height {
      for column in 0..<width {
        let offset = row * stride + column * 4
        pixels[offset] = 120
        pixels[offset + 1] = 120
        pixels[offset + 2] = 120
        pixels[offset + 3] = 255
      }
    }
    CVPixelBufferUnlockBaseAddress(image, [])
    var format: CMVideoFormatDescription?
    precondition(
      CMVideoFormatDescriptionCreateForImageBuffer(
        allocator: kCFAllocatorDefault, imageBuffer: image, formatDescriptionOut: &format) == noErr)
    var timing = CMSampleTimingInfo(
      duration: .invalid, presentationTimeStamp: CMTime(value: timestampUs, timescale: 1_000_000),
      decodeTimeStamp: .invalid)
    var sample: CMSampleBuffer?
    precondition(
      CMSampleBufferCreateReadyWithImageBuffer(
        allocator: kCFAllocatorDefault, imageBuffer: image, formatDescription: format!,
        sampleTiming: &timing,
        sampleBufferOut: &sample) == noErr)
    return sample!
  }
}
