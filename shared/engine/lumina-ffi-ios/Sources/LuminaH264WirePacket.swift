import CoreMedia
import Foundation

/// VideoToolbox emits length-prefixed H264; viewers consume Annex B access units.
enum LuminaH264WirePacket {
    static let maximumBytes = 8 * 1024 * 1024
    private static let startCode = Data([0, 0, 0, 1])

    static func packet(_ sample: CMSampleBuffer) -> LuminaHostVideoPacket? {
        guard let format = CMSampleBufferGetFormatDescription(sample),
            CMFormatDescriptionGetMediaSubType(format) == kCMVideoCodecType_H264,
            let buffer = CMSampleBufferGetDataBuffer(sample)
        else { return nil }
        let size = CMBlockBufferGetDataLength(buffer)
        guard size > 0 && size <= maximumBytes else { return nil }
        var bytes = Data(count: size)
        let copied = bytes.withUnsafeMutableBytes { storage in
            CMBlockBufferCopyDataBytes(buffer, atOffset: 0, dataLength: size, destination: storage.baseAddress!)
        }
        guard copied == noErr else { return nil }

        let attachments =
            CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        let keyframe = !(attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false)
        var nalLengthBytes: Int32 = 0
        var count = 0
        guard
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                format, parameterSetIndex: 0,
                parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &count,
                nalUnitHeaderLengthOut: &nalLengthBytes) == noErr, (1...4).contains(nalLengthBytes)
        else { return nil }
        var payload = Data()
        if keyframe {
            guard count >= 2 && count <= 16 else { return nil }
            for index in 0..<count {
                var pointer: UnsafePointer<UInt8>?
                var length = 0
                guard
                    CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                        format, parameterSetIndex: index,
                        parameterSetPointerOut: &pointer, parameterSetSizeOut: &length,
                        parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr,
                    let pointer, length > 0, payload.count + 4 + length <= maximumBytes
                else { return nil }
                payload.append(startCode)
                payload.append(pointer, count: length)
            }
        }
        var offset = 0
        let headerLength = Int(nalLengthBytes)
        while offset < bytes.count {
            guard bytes.count - offset >= headerLength else { return nil }
            var length = 0
            for index in 0..<headerLength { length = (length << 8) | Int(bytes[offset + index]) }
            offset += headerLength
            guard length > 0, length <= bytes.count - offset,
                payload.count + 4 + length <= maximumBytes
            else { return nil }
            payload.append(startCode)
            payload.append(bytes.subdata(in: offset..<(offset + length)))
            offset += length
        }
        let dimensions = CMVideoFormatDescriptionGetDimensions(format)
        let pts = CMTimeConvertScale(
            CMSampleBufferGetPresentationTimeStamp(sample), timescale: 1_000_000, method: .default)
        guard dimensions.width > 0, dimensions.height > 0, pts.isNumeric, pts.value >= 0 else { return nil }
        return LuminaHostVideoPacket(
            width: UInt32(dimensions.width), height: UInt32(dimensions.height),
            timestampUs: UInt64(pts.value), keyframe: keyframe, payload: payload)
    }
}
