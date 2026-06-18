import AVFAudio
import Foundation

@objc public final class LuminaMicCapture: NSObject {
    private let engine = AVAudioEngine()
    private var running = false

    @objc public func start(
        sampleRate: UInt32,
        channels: UInt8,
        handler: @escaping (Data) -> Void
    ) {
        stop()
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: [.defaultToSpeaker, .allowBluetooth])
        try? session.setActive(true)

        let input = engine.inputNode
        let channelCount = AVAudioChannelCount(max(1, min(2, Int(channels))))
        guard let format = AVAudioFormat(
            commonFormat: .pcmFormatInt16,
            sampleRate: Double(sampleRate),
            channels: channelCount,
            interleaved: true
        ) else {
            return
        }

        input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in
            guard let channelData = buffer.int16ChannelData?.pointee else { return }
            let frameCount = Int(buffer.frameLength)
            let byteCount = frameCount * Int(channelCount) * MemoryLayout<Int16>.size
            handler(Data(bytes: channelData, count: byteCount))
        }

        engine.prepare()
        try? engine.start()
        running = true
    }

    @objc public func stop() {
        if running {
            engine.inputNode.removeTap(onBus: 0)
            engine.stop()
        }
        running = false
    }
}