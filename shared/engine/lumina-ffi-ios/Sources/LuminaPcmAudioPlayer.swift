import AVFAudio
import Foundation

@objc public final class LuminaPcmAudioPlayer: NSObject {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let stateLock = NSRecursiveLock()
    private let maxPendingBuffers = 8
    private var format: AVAudioFormat?
    private var started = false
    private var failed = false
    private var pendingBuffers = 0
    private var playbackGeneration: UInt64 = 0
    private var drops: UInt64 = 0
    private var failures: UInt64 = 0
    private var error: String?

    override init() {
        super.init()
        engine.attach(player)
    }

    @objc public func diagnostics() -> NSDictionary {
        stateLock.lock(); defer { stateLock.unlock() }
        var result: [String: Any] = ["available": true, "droppedBuffers": drops, "sinkFailures": failures]
        if let error { result["error"] = error }
        return result as NSDictionary
    }

    private static func isValidSampleRate(_ sampleRate: UInt32) -> Bool {
        (8_000...192_000).contains(sampleRate)
    }

    private func fail() {
        failed = true
        failures &+= 1
        error = "Audio playback is unavailable. Reconnect to retry."
    }

    @objc public func start(sampleRate: UInt32, channels: UInt8) {
        stateLock.lock(); defer { stateLock.unlock() }
        stop()
        guard Self.isValidSampleRate(sampleRate) else { fail(); return }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default)
            try session.setActive(true)
            guard let audioFormat = AVAudioFormat(commonFormat: .pcmFormatInt16,
                sampleRate: Double(sampleRate), channels: AVAudioChannelCount(max(1, min(2, Int(channels)))), interleaved: true)
            else { fail(); return }
            format = audioFormat
            engine.connect(player, to: engine.mainMixerNode, format: audioFormat)
            engine.prepare()
            try engine.start()
            player.play()
            started = true
        } catch { fail() }
    }

    @objc public func play(samples: Data, sampleRate: UInt32, channels: UInt8) {
        stateLock.lock(); defer { stateLock.unlock() }
        if failed { return }
        let channelCount = max(1, min(2, Int(channels)))
        guard Self.isValidSampleRate(sampleRate) else { drops &+= 1; return }
        guard !samples.isEmpty, samples.count % (2 * channelCount) == 0 else { drops &+= 1; return }
        if !started || format?.sampleRate != Double(sampleRate) || format?.channelCount != UInt32(channelCount) {
            start(sampleRate: sampleRate, channels: channels)
        }
        guard !failed, let audioFormat = format else { return }
        guard pendingBuffers < maxPendingBuffers else { drops &+= 1; return }
        let frameCount = samples.count / 2 / channelCount
        guard frameCount > 0 && frameCount <= Int(sampleRate) else { drops &+= 1; return }
        guard let buffer = AVAudioPCMBuffer(pcmFormat: audioFormat, frameCapacity: AVAudioFrameCount(frameCount)),
              let destination = buffer.int16ChannelData?.pointee else { fail(); return }
        buffer.frameLength = AVAudioFrameCount(frameCount)
        samples.withUnsafeBytes { raw in
            if let source = raw.baseAddress { memcpy(destination, source, samples.count) }
        }
        pendingBuffers += 1
        let generation = playbackGeneration
        player.scheduleBuffer(buffer, completionHandler: { [weak self] in
            self?.completeBuffer(generation: generation)
        })
    }

    @objc public func stop() {
        stateLock.lock(); defer { stateLock.unlock() }
        playbackGeneration &+= 1
        pendingBuffers = 0
        player.stop()
        if started { engine.stop() }
        engine.disconnectNodeOutput(player)
        started = false
        format = nil
        failed = false
        error = nil
    }

    private func completeBuffer(generation: UInt64) {
        stateLock.lock(); defer { stateLock.unlock() }
        if generation == playbackGeneration { pendingBuffers = max(0, pendingBuffers - 1) }
    }
}
