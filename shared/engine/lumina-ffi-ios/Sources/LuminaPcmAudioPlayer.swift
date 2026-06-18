import AVFAudio
import Foundation

@objc public final class LuminaPcmAudioPlayer: NSObject {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private var format: AVAudioFormat?
    private var started = false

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
        engine.attach(player)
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
        player.scheduleBuffer(buffer, completionHandler: nil)
    }

    @objc public func stop() {
        player.stop()
        if started {
            engine.stop()
        }
        started = false
        format = nil
    }
}