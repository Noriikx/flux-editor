import Foundation
import AVFoundation

/// Hands a video's frames (still compressed) to the editor in order, so it can decode them itself with the
/// phone's video decoder while exporting - no seeking for every frame, never a wrong frame.
/// The same answers as the Android app: H.264/HEVC as Annex-B, with the decoder settings before every keyframe.
final class Demux {
    private let reader: AVAssetReader
    private let output: AVAssetReaderTrackOutput
    private let csd: Data?
    private let nalLen: Int
    private var pending: CMSampleBuffer?
    private var eof = false
    private let lock = NSLock()

    private init(reader: AVAssetReader, output: AVAssetReaderTrackOutput, csd: Data?, nalLen: Int, first: CMSampleBuffer?) {
        self.reader = reader; self.output = output; self.csd = csd; self.nalLen = nalLen; self.pending = first
        if first == nil { eof = true }
    }

    static func open(_ url: URL, start: Double) throws -> (Demux, [String: Any]) {
        let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        guard let track = asset.tracks(withMediaType: .video).first,
              let any = track.formatDescriptions.first else { throw Oops("no video") }
        let desc = any as! CMFormatDescription
        let sub = CMFormatDescriptionGetMediaSubType(desc)
        let dims = CMVideoFormatDescriptionGetDimensions(desc)
        let t = track.preferredTransform
        var deg = Int((atan2(t.b, t.a) * 180 / .pi).rounded())
        if deg < 0 { deg += 360 }
        var info: [String: Any] = ["width": Int(dims.width), "height": Int(dims.height), "rotation": deg]
        var codecs: [String] = []
        var csd = Data()
        var nalLen: Int32 = 4
        let dolbyVision: FourCharCode = 0x6476_6831 // 'dvh1' (iPhone HDR): an HEVC video underneath

        if sub == kCMVideoCodecType_H264 {
            info["mime"] = "video/avc"
            var count = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(desc, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil,
                                                               parameterSetCountOut: &count, nalUnitHeaderLengthOut: &nalLen)
            for i in 0..<count {
                var p: UnsafePointer<UInt8>?
                var size = 0
                guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(desc, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &size,
                                                                         parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let p = p else { continue }
                csd.append(contentsOf: [0, 0, 0, 1]); csd.append(p, count: size)
                if i == 0 && size > 3 { codecs.append(String(format: "avc1.%02x%02x%02x", p[1], p[2], p[3])) }
            }
            codecs += ["avc1.640033", "avc1.64002a", "avc1.4d4033", "avc1.42e01f"]
        } else if sub == kCMVideoCodecType_HEVC || sub == dolbyVision {
            info["mime"] = "video/hevc"
            var count = 0
            CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(desc, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil,
                                                               parameterSetCountOut: &count, nalUnitHeaderLengthOut: &nalLen)
            for i in 0..<count {
                var p: UnsafePointer<UInt8>?
                var size = 0
                guard CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(desc, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &size,
                                                                         parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let p = p else { continue }
                csd.append(contentsOf: [0, 0, 0, 1]); csd.append(p, count: size)
            }
            codecs += ["hev1.1.6.L93.B0", "hev1.1.6.L120.90", "hev1.1.6.L150.90", "hev1.2.4.L120.90", "hev1.2.4.L150.90", "hvc1.1.6.L93.B0"]
        } else {
            throw Oops("unsupported")
        }
        info["codecs"] = codecs

        // start at the keyframe at or before `start` (go back further until the first frame is a keyframe)
        for back in [0.0, 1, 3, 8, 20, -1] {
            let from = back < 0 ? 0 : max(0, start - back)
            let r = try AVAssetReader(asset: asset)
            let o = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
            o.alwaysCopiesSampleData = false
            r.add(o)
            if from > 0 { r.timeRange = CMTimeRange(start: CMTime(seconds: from, preferredTimescale: 600_000), duration: .positiveInfinity) }
            guard r.startReading() else { throw r.error ?? Oops("Couldn’t read the video") }
            var first: CMSampleBuffer?
            while let sb = o.copyNextSampleBuffer() { if CMSampleBufferGetNumSamples(sb) > 0 { first = sb; break } }
            if first == nil || isKey(first!) || from == 0 {
                return (Demux(reader: r, output: o, csd: csd.isEmpty ? nil : csd, nalLen: Int(nalLen), first: first), info)
            }
            r.cancelReading()
        }
        throw Oops("Couldn’t find a keyframe")
    }

    static func isKey(_ sb: CMSampleBuffer) -> Bool {
        guard let arr = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[CFString: Any]], let a = arr.first else { return true }
        return !((a[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false)
    }

    /// length-prefixed pieces → start codes (what the editor's decoder expects)
    private func annexB(_ src: Data) -> Data {
        var out = Data(capacity: src.count + 64)
        src.withUnsafeBytes { (b: UnsafeRawBufferPointer) in
            let p = b.bindMemory(to: UInt8.self)
            var off = 0
            while off + nalLen <= p.count {
                var n = 0
                for k in 0..<nalLen { n = (n << 8) | Int(p[off + k]) }
                off += nalLen
                if n <= 0 || off + n > p.count { break }
                out.append(contentsOf: [0, 0, 0, 1])
                out.append(p.baseAddress! + off, count: n)
                off += n
            }
        }
        return out
    }

    /// the next samples, up to about maxBytes: [{t: microseconds, k: keyframe, d: base64}], [] at the end
    func read(maxBytes: Int) throws -> String {
        lock.lock(); defer { lock.unlock() }
        var out: [[String: Any]] = []
        var total = 0
        while !eof && total < maxBytes {
            let sb: CMSampleBuffer
            if let p = pending { sb = p; pending = nil }
            else if let n = output.copyNextSampleBuffer() { sb = n }
            else { eof = true; break }
            if CMSampleBufferGetNumSamples(sb) == 0 { continue }
            guard let bb = CMSampleBufferGetDataBuffer(sb) else { continue }
            let len = CMBlockBufferGetDataLength(bb)
            var raw = Data(count: len)
            _ = raw.withUnsafeMutableBytes { CMBlockBufferCopyDataBytes(bb, atOffset: 0, dataLength: len, destination: $0.baseAddress!) }
            let key = Demux.isKey(sb)
            var d = annexB(raw)
            if key, let c = csd { d = c + d }
            let pts = CMSampleBufferGetPresentationTimeStamp(sb)
            out.append(["t": Int64((pts.seconds * 1e6).rounded()), "k": key, "d": d.base64EncodedString()])
            total += d.count
        }
        return Bridge.json(out)
    }

    func close() { lock.lock(); reader.cancelReading(); eof = true; lock.unlock() }
}
