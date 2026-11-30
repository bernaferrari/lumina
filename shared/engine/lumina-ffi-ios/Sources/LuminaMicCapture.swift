import AVFAudio
import Foundation

@objc public final class LuminaMicCapture: NSObject {
    private let engine = AVAudioEngine()
    private var running = false
    private let stateLock = NSLock()

    deinit { stop() }

    @objc public func start(
        sampleRate: UInt32,
        channels: UInt8,
        handler: @escaping (Data) -> Void
    ) {
        stateLock.lock()
        defer { stateLock.unlock() }
        stopLocked()
        guard (8_000...192_000).contains(sampleRate) else { return }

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
            guard frameCount > 0 else { return }
            let byteCount = frameCount * Int(channelCount) * MemoryLayout<Int16>.size
            handler(Data(bytes: channelData, count: byteCount))
        }

        engine.prepare()
        do {
            try engine.start()
            running = true
        } catch {
            input.removeTap(onBus: 0)
            engine.stop()
            running = false
        }
    }

    @objc public func stop() {
        stateLock.lock()
        stopLocked()
        stateLock.unlock()
    }

    private func stopLocked() {
        if running {
            engine.inputNode.removeTap(onBus: 0)
            engine.stop()
        }
        running = false
    }
}
