import AVFAudio
import Foundation

@objc public final class LuminaPcmAudioPlayer: NSObject {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let stateLock = NSLock()
    private let maxPendingBuffers = 8
    private var format: AVAudioFormat?
    private var started = false
    private var pendingBuffers = 0
    private var playbackGeneration: UInt64 = 0

    override init() {
        super.init()
        engine.attach(player)
    }

    @objc public func start(sampleRate: UInt32, channels: UInt8) {
        stop()
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default)
        try? session.setActive(true)
        guard let audioFormat = AVAudioFormat(
            commonFormat: .pcmFormatInt16,
            sampleRate: Double(sampleRate),
            channels: AVAudioChannelCount(max(1, min(2, Int(channels)))),
            interleaved: true
        ) else {
            return
        }
        format = audioFormat
        engine.connect(player, to: engine.mainMixerNode, format: audioFormat)
        engine.prepare()
        try? engine.start()
        player.play()
        started = true
    }

    @objc public func play(samples: Data, sampleRate: UInt32, channels: UInt8) {
        if !started || format == nil {
            start(sampleRate: sampleRate, channels: channels)
        }
        guard let audioFormat = format else { return }
        let channelCount = Int(max(1, min(2, channels)))
        let frameCount = samples.count / 2 / channelCount
        guard frameCount > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: audioFormat, frameCapacity: AVAudioFrameCount(frameCount))
        else {
            return
        }
        buffer.frameLength = AVAudioFrameCount(frameCount)
        samples.withUnsafeBytes { raw in
            guard let src = raw.baseAddress else { return }
            memcpy(buffer.int16ChannelData?.pointee, src, samples.count)
        }
        stateLock.lock()
        guard pendingBuffers < maxPendingBuffers else {
            stateLock.unlock()
            return
        }
        pendingBuffers += 1
        let generation = playbackGeneration
        stateLock.unlock()

        player.scheduleBuffer(buffer, completionHandler: { [weak self] in
            self?.completeBuffer(generation: generation)
        })
    }

    @objc public func stop() {
        player.stop()
        if started {
            engine.stop()
        }
        engine.disconnectNodeOutput(player)
        stateLock.lock()
        playbackGeneration &+= 1
        pendingBuffers = 0
        stateLock.unlock()
        started = false
        format = nil
    }

    private func completeBuffer(generation: UInt64) {
        stateLock.lock()
        if generation == playbackGeneration {
            pendingBuffers = max(0, pendingBuffers - 1)
        }
        stateLock.unlock()
    }
}
