import Foundation
import AVFoundation
import ImageIO

/// Export: the editor encodes every frame (H.264, Annex-B) and mixes the sound (48 kHz stereo floats);
/// this puts both into an MP4 - the picture is copied as it is, the sound becomes AAC.
final class Exporter {
    private let dir: URL
    private let videoFile: URL
    private let audioFile: URL
    private var vh: FileHandle?
    private var ah: FileHandle?
    private var cancelled = false
    private let lock = NSLock()

    init(dir: URL) throws {
        self.dir = dir
        try? FileManager.default.removeItem(at: dir)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        videoFile = dir.appendingPathComponent("video.h264")
        audioFile = dir.appendingPathComponent("sound.f32")
        FileManager.default.createFile(atPath: videoFile.path, contents: nil)
        FileManager.default.createFile(atPath: audioFile.path, contents: nil)
        vh = try FileHandle(forWritingTo: videoFile)
        ah = try FileHandle(forWritingTo: audioFile)
    }

    func video(_ d: Data) throws { lock.lock(); defer { lock.unlock() }; guard let h = vh else { throw Oops("closed") }; try h.write(contentsOf: d) }
    func audio(_ d: Data) throws { lock.lock(); defer { lock.unlock() }; guard let h = ah else { throw Oops("closed") }; try h.write(contentsOf: d) }

    func cancel() {
        lock.lock(); cancelled = true; try? vh?.close(); try? ah?.close(); vh = nil; ah = nil; lock.unlock()
        try? FileManager.default.removeItem(at: dir)
    }
    private var isCancelled: Bool { lock.lock(); defer { lock.unlock() }; return cancelled }

    // MARK: - reading the H.264 stream: NAL units → frames (access units)

    private struct Nal { let start: Int; let len: Int; let type: UInt8 }

    /// every NAL unit in the stream (positions only; the file is memory-mapped)
    private static func nals(_ p: UnsafeBufferPointer<UInt8>) -> [Nal] {
        var out: [Nal] = []
        let n = p.count
        var i = 0
        var cur = -1
        func close(_ end: Int) {
            guard cur >= 0 else { return }
            var e = end
            while e > cur && p[e - 1] == 0 { e -= 1 } // trailing zeros belong to the next start code
            if e > cur { out.append(Nal(start: cur, len: e - cur, type: p[cur] & 0x1f)) }
        }
        while i + 2 < n {
            if p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1 {
                close(i)
                cur = i + 3
                i += 3
                continue
            }
            // skip ahead quickly: a start code needs two zeros
            if p[i + 2] > 1 { i += 3 } else { i += 1 }
        }
        close(n)
        return out
    }

    /// groups NAL units into frames
    private static func frames(_ list: [Nal], _ p: UnsafeBufferPointer<UInt8>) -> [[Nal]] {
        var out: [[Nal]] = []
        var cur: [Nal] = []
        var hasSlice = false
        for u in list {
            let t = u.type
            let isSlice = t == 1 || t == 5
            var newFrame = false
            if hasSlice {
                if t == 9 || t == 7 || t == 8 || t == 6 { newFrame = true }
                else if isSlice && u.len > 1 && (p[u.start + 1] & 0x80) != 0 { newFrame = true } // first_mb_in_slice == 0
            }
            if newFrame { out.append(cur); cur = []; hasSlice = false }
            cur.append(u)
            if isSlice { hasSlice = true }
        }
        if hasSlice { out.append(cur) }
        return out
    }

    // MARK: - making the MP4

    func finish(out: URL, fps: Double, duration: Double, progress: Bridge.Progress) throws {
        if fw != nil { try finishFrames(out: out, progress: progress); return }
        lock.lock(); try? vh?.close(); try? ah?.close(); vh = nil; ah = nil; lock.unlock()
        if isCancelled { throw Oops("cancelled") }
        try? FileManager.default.removeItem(at: out)
        defer { try? FileManager.default.removeItem(at: dir) }

        let vdata = try Data(contentsOf: videoFile, options: .alwaysMapped)
        let adata = try Data(contentsOf: audioFile, options: .alwaysMapped)
        if vdata.isEmpty { throw Oops("No video frames were made") }

        try vdata.withUnsafeBytes { (vraw: UnsafeRawBufferPointer) in
            let vp = vraw.bindMemory(to: UInt8.self)
            let list = Exporter.nals(vp)
            guard let sps = list.first(where: { $0.type == 7 }), let pps = list.first(where: { $0.type == 8 }) else { throw Oops("The video had no SPS/PPS") }
            let aus = Exporter.frames(list, vp)
            if aus.isEmpty { throw Oops("No video frames were made") }

            // the picture's format, from its SPS and PPS
            var fmt: CMFormatDescription?
            let spsPtr = vp.baseAddress! + sps.start, ppsPtr = vp.baseAddress! + pps.start
            let ptrs: [UnsafePointer<UInt8>] = [UnsafePointer(spsPtr), UnsafePointer(ppsPtr)]
            let sizes = [sps.len, pps.len]
            let st = ptrs.withUnsafeBufferPointer { pb in
                sizes.withUnsafeBufferPointer { sb in
                    CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: kCFAllocatorDefault, parameterSetCount: 2,
                                                                        parameterSetPointers: pb.baseAddress!, parameterSetSizes: sb.baseAddress!,
                                                                        nalUnitHeaderLength: 4, formatDescriptionOut: &fmt)
                }
            }
            guard st == noErr, let vfmt = fmt else { throw Oops("The video format wasn’t accepted (\(st))") }

            let w = try AVAssetWriter(outputURL: out, fileType: .mp4)
            w.shouldOptimizeForNetworkUse = true
            let vin = AVAssetWriterInput(mediaType: .video, outputSettings: nil, sourceFormatHint: vfmt)
            vin.expectsMediaDataInRealTime = false
            guard w.canAdd(vin) else { throw Oops("Couldn’t add the picture") }
            w.add(vin)

            // the sound: 48 kHz stereo floats in, AAC out
            let rate = 48000.0
            var asbd = AudioStreamBasicDescription(mSampleRate: rate, mFormatID: kAudioFormatLinearPCM,
                                                   mFormatFlags: kLinearPCMFormatFlagIsFloat | kLinearPCMFormatFlagIsPacked,
                                                   mBytesPerPacket: 8, mFramesPerPacket: 1, mBytesPerFrame: 8, mChannelsPerFrame: 2,
                                                   mBitsPerChannel: 32, mReserved: 0)
            var afmt: CMAudioFormatDescription?
            CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault, asbd: &asbd, layoutSize: 0, layout: nil, magicCookieSize: 0,
                                           magicCookie: nil, extensions: nil, formatDescriptionOut: &afmt)
            let maxFrames = duration > 0 ? Int((duration * rate).rounded()) : Int.max
            let totalAudio = min(adata.count / 8, maxFrames)
            var ain: AVAssetWriterInput?
            if totalAudio > 0, let af = afmt {
                let a = AVAssetWriterInput(mediaType: .audio, outputSettings: [
                    AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: rate, AVNumberOfChannelsKey: 2, AVEncoderBitRateKey: 192_000,
                ], sourceFormatHint: af)
                a.expectsMediaDataInRealTime = false
                if w.canAdd(a) { w.add(a); ain = a }
            }

            guard w.startWriting() else { throw w.error ?? Oops("Couldn’t start the MP4") }
            w.startSession(atSourceTime: .zero)

            let timescale: CMTimeScale = 90_000
            let frameDur = CMTime(value: CMTimeValue((Double(timescale) / fps).rounded()), timescale: timescale)
            var vi = 0, apos = 0
            let chunk = 4096
            let total = aus.count

            func videoSample(_ k: Int) throws -> CMSampleBuffer {
                var body = Data()
                var key = false
                for u in aus[k] where u.type != 9 && u.type != 7 && u.type != 8 && u.type != 12 {
                    if u.type == 5 { key = true }
                    var be = UInt32(u.len).bigEndian
                    withUnsafeBytes(of: &be) { body.append(contentsOf: $0) }
                    body.append(vp.baseAddress! + u.start, count: u.len)
                }
                var block: CMBlockBuffer?
                var s = CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: body.count, blockAllocator: kCFAllocatorDefault,
                                                           customBlockSource: nil, offsetToData: 0, dataLength: body.count, flags: 0, blockBufferOut: &block)
                guard s == noErr, let bb = block else { throw Oops("Out of memory") }
                s = body.withUnsafeBytes { CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: bb, offsetIntoDestination: 0, dataLength: body.count) }
                let pts = CMTime(value: CMTimeValue((Double(k) * Double(timescale) / fps).rounded()), timescale: timescale)
                var timing = CMSampleTimingInfo(duration: frameDur, presentationTimeStamp: pts, decodeTimeStamp: pts)
                var size = body.count
                var sb: CMSampleBuffer?
                s = CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: bb, formatDescription: vfmt, sampleCount: 1,
                                              sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1, sampleSizeArray: &size,
                                              sampleBufferOut: &sb)
                guard s == noErr, let out = sb else { throw Oops("Couldn’t make a video sample") }
                if !key, let arr = CMSampleBufferGetSampleAttachmentsArray(out, createIfNecessary: true), CFArrayGetCount(arr) > 0 {
                    let dict = unsafeBitCast(CFArrayGetValueAtIndex(arr, 0), to: CFMutableDictionary.self)
                    CFDictionarySetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(), Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
                }
                return out
            }

            func audioSample(_ from: Int, _ n: Int) throws -> CMSampleBuffer {
                let bytes = n * 8
                var block: CMBlockBuffer?
                var s = CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: bytes, blockAllocator: kCFAllocatorDefault,
                                                           customBlockSource: nil, offsetToData: 0, dataLength: bytes, flags: 0, blockBufferOut: &block)
                guard s == noErr, let bb = block else { throw Oops("Out of memory") }
                s = adata.withUnsafeBytes { CMBlockBufferReplaceDataBytes(with: $0.baseAddress! + from * 8, blockBuffer: bb, offsetIntoDestination: 0, dataLength: bytes) }
                var sb: CMSampleBuffer?
                s = CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: kCFAllocatorDefault, dataBuffer: bb, formatDescription: afmt!, sampleCount: n,
                                                                         presentationTimeStamp: CMTime(value: CMTimeValue(from), timescale: 48000),
                                                                         packetDescriptions: nil, sampleBufferOut: &sb)
                guard s == noErr, let out = sb else { throw Oops("Couldn’t make a sound sample") }
                return out
            }

            // feed both in time order (the writer waits for the one that's behind)
            while vi < total || (ain != nil && apos < totalAudio) {
                if isCancelled { w.cancelWriting(); throw Oops("cancelled") }
                if w.status == .failed { throw w.error ?? Oops("Writing the MP4 failed") }
                let vt = vi < total ? Double(vi) / fps : .infinity
                let at = (ain != nil && apos < totalAudio) ? Double(apos) / rate : .infinity
                if vt <= at {
                    if !vin.isReadyForMoreMediaData { usleep(2000); continue }
                    guard vin.append(try videoSample(vi)) else { throw w.error ?? Oops("A video frame was refused") }
                    vi += 1
                    if vi % 10 == 0 || vi == total { progress("mux", Double(vi) / Double(total)) }
                } else if let a = ain {
                    if !a.isReadyForMoreMediaData { usleep(2000); continue }
                    let n = min(chunk, totalAudio - apos)
                    guard a.append(try audioSample(apos, n)) else { throw w.error ?? Oops("The sound was refused") }
                    apos += n
                }
            }
            vin.markAsFinished()
            ain?.markAsFinished()
            w.endSession(atSourceTime: CMTime(value: CMTimeValue((Double(total) * Double(timescale) / fps).rounded()), timescale: timescale))
            let sem = DispatchSemaphore(value: 0)
            w.finishWriting { sem.signal() }
            sem.wait()
            if w.status != .completed { throw w.error ?? Oops("Finishing the MP4 failed") }
        }
        progress("mux", 1)
    }

    // MARK: - the iPhone encodes the picture itself (the editor sends every frame as a JPEG)

    private var fw: AVAssetWriter?
    private var fvin: AVAssetWriterInput?
    private var fad: AVAssetWriterInputPixelBufferAdaptor?
    private var fain: AVAssetWriterInput?
    private var fafmt: CMAudioFormatDescription?
    private var fadata: Data?
    private var fOut: URL?
    private var fFps = 30.0
    private var fW = 0, fH = 0
    private var fK = 0
    private var fApos = 0
    private var fAtotal = 0

    func beginFrames(w: Int, h: Int, fps: Double, bitrate: Int) throws {
        lock.lock(); try? vh?.close(); try? ah?.close(); vh = nil; ah = nil; lock.unlock()
        fW = w; fH = h; fFps = fps > 0 ? fps : 30; fK = 0; fApos = 0
        let out = dir.appendingPathComponent("frames.mp4")
        try? FileManager.default.removeItem(at: out)
        fOut = out
        let w2 = try AVAssetWriter(outputURL: out, fileType: .mp4)
        w2.shouldOptimizeForNetworkUse = true
        let vin = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: w, AVVideoHeightKey: h,
            AVVideoCompressionPropertiesKey: [
                AVVideoAverageBitRateKey: max(500_000, bitrate),
                AVVideoMaxKeyFrameIntervalKey: max(1, Int((fFps * 2).rounded())),
                AVVideoProfileLevelKey: AVVideoProfileLevelH264HighAutoLevel,
                AVVideoAllowFrameReorderingKey: false,
                AVVideoExpectedSourceFrameRateKey: fFps,
            ] as [String: Any],
        ])
        vin.expectsMediaDataInRealTime = false
        let ad = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: vin, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: w, kCVPixelBufferHeightKey as String: h,
        ])
        guard w2.canAdd(vin) else { throw Oops("Couldn’t add the picture") }
        w2.add(vin)

        let adata = try Data(contentsOf: audioFile, options: .alwaysMapped)
        fAtotal = adata.count / 8
        if fAtotal > 0 {
            var asbd = AudioStreamBasicDescription(mSampleRate: 48000, mFormatID: kAudioFormatLinearPCM,
                                                   mFormatFlags: kLinearPCMFormatFlagIsFloat | kLinearPCMFormatFlagIsPacked,
                                                   mBytesPerPacket: 8, mFramesPerPacket: 1, mBytesPerFrame: 8, mChannelsPerFrame: 2,
                                                   mBitsPerChannel: 32, mReserved: 0)
            var afmt: CMAudioFormatDescription?
            CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault, asbd: &asbd, layoutSize: 0, layout: nil, magicCookieSize: 0,
                                           magicCookie: nil, extensions: nil, formatDescriptionOut: &afmt)
            if let af = afmt {
                let a = AVAssetWriterInput(mediaType: .audio, outputSettings: [
                    AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48000.0, AVNumberOfChannelsKey: 2, AVEncoderBitRateKey: 192_000,
                ], sourceFormatHint: af)
                a.expectsMediaDataInRealTime = false
                if w2.canAdd(a) { w2.add(a); fain = a; fafmt = af; fadata = adata }
            }
        }
        guard w2.startWriting() else { throw w2.error ?? Oops("Couldn’t start the MP4") }
        w2.startSession(atSourceTime: .zero)
        fw = w2; fvin = vin; fad = ad
    }

    private func waitReady(_ i: AVAssetWriterInput) throws {
        var n = 0
        while !i.isReadyForMoreMediaData {
            if fw?.status == .failed { throw fw?.error ?? Oops("Writing the MP4 failed") }
            usleep(1000); n += 1
            if n > 20000 { throw Oops("The video encoder stopped answering") }
        }
    }

    /// sound up to a moment (in frames at 48 kHz)
    private func feedAudio(upTo end: Int) throws {
        guard let a = fain, let af = fafmt, let ad = fadata else { return }
        let stop = min(end, fAtotal)
        while fApos < stop {
            try waitReady(a)
            let n = min(4096, stop - fApos)
            let bytes = n * 8
            var block: CMBlockBuffer?
            var st = CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: bytes, blockAllocator: kCFAllocatorDefault,
                                                        customBlockSource: nil, offsetToData: 0, dataLength: bytes, flags: 0, blockBufferOut: &block)
            guard st == noErr, let bb = block else { throw Oops("Out of memory") }
            let from = fApos
            st = ad.withUnsafeBytes { CMBlockBufferReplaceDataBytes(with: $0.baseAddress! + from * 8, blockBuffer: bb, offsetIntoDestination: 0, dataLength: bytes) }
            var sb: CMSampleBuffer?
            st = CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: kCFAllocatorDefault, dataBuffer: bb, formatDescription: af, sampleCount: n,
                                                                      presentationTimeStamp: CMTime(value: CMTimeValue(from), timescale: 48000),
                                                                      packetDescriptions: nil, sampleBufferOut: &sb)
            guard st == noErr, let s2 = sb, a.append(s2) else { throw fw?.error ?? Oops("The sound was refused") }
            fApos += n
        }
    }

    func frame(_ jpeg: Data) throws {
        if isCancelled { throw Oops("cancelled") }
        guard let w = fw, let vin = fvin, let ad = fad else { throw Oops("No export in progress") }
        guard let src = CGImageSourceCreateWithData(jpeg as CFData, nil), let img = CGImageSourceCreateImageAtIndex(src, 0, nil) else { throw Oops("A frame couldn’t be read") }
        try feedAudio(upTo: Int((Double(fK + 1) / fFps * 48000).rounded()))
        try waitReady(vin)
        guard let pool = ad.pixelBufferPool else { throw w.error ?? Oops("The video encoder isn’t ready") }
        var pbOut: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &pbOut)
        guard let pb = pbOut else { throw Oops("Out of memory") }
        CVPixelBufferLockBaseAddress(pb, [])
        if let ctx = CGContext(data: CVPixelBufferGetBaseAddress(pb), width: fW, height: fH, bitsPerComponent: 8, bytesPerRow: CVPixelBufferGetBytesPerRow(pb),
                               space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue) {
            ctx.interpolationQuality = .high
            ctx.draw(img, in: CGRect(x: 0, y: 0, width: fW, height: fH))
        }
        CVPixelBufferUnlockBaseAddress(pb, [])
        let pts = CMTime(value: CMTimeValue((Double(fK) * 90_000 / fFps).rounded()), timescale: 90_000)
        guard ad.append(pb, withPresentationTime: pts) else { throw w.error ?? Oops("A video frame was refused") }
        fK += 1
    }

    private func finishFrames(out: URL, progress: Bridge.Progress) throws {
        guard let w = fw, let vin = fvin, let tmp = fOut else { throw Oops("No export in progress") }
        if isCancelled { w.cancelWriting(); throw Oops("cancelled") }
        if fK == 0 { w.cancelWriting(); throw Oops("No video frames were made") }
        try feedAudio(upTo: Int((Double(fK) / fFps * 48000).rounded()))
        vin.markAsFinished()
        fain?.markAsFinished()
        w.endSession(atSourceTime: CMTime(value: CMTimeValue((Double(fK) * 90_000 / fFps).rounded()), timescale: 90_000))
        let sem = DispatchSemaphore(value: 0)
        w.finishWriting { sem.signal() }
        sem.wait()
        if w.status != .completed { throw w.error ?? Oops("Finishing the MP4 failed") }
        try? FileManager.default.removeItem(at: out)
        try FileManager.default.moveItem(at: tmp, to: out)
        fw = nil; fvin = nil; fad = nil; fain = nil; fadata = nil
        try? FileManager.default.removeItem(at: dir)
        progress("mux", 1)
    }
}
