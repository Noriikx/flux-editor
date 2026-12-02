import Foundation
import AVFoundation

/// Sound: decoding any video or song to raw samples, speed changes that keep the pitch, waveforms and song info.
enum AudioTools {
    /// a reader that gives interleaved 32-bit floats at the rate and channels asked (iOS converts and mixes)
    private static func reader(_ url: URL, start: Double, dur: Double, rate: Int, channels: Int) throws -> (AVAssetReader, AVAssetReaderTrackOutput)? {
        let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        guard let track = asset.tracks(withMediaType: .audio).first else { return nil }
        let r = try AVAssetReader(asset: asset)
        let settings: [String: Any] = [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVLinearPCMBitDepthKey: 32,
            AVLinearPCMIsFloatKey: true,
            AVLinearPCMIsBigEndianKey: false,
            AVLinearPCMIsNonInterleaved: false,
            AVSampleRateKey: rate,
            AVNumberOfChannelsKey: channels,
        ]
        let o = AVAssetReaderTrackOutput(track: track, outputSettings: settings)
        o.alwaysCopiesSampleData = false
        guard r.canAdd(o) else { throw Oops("Couldn’t read the sound") }
        r.add(o)
        if start > 0 || dur > 0 {
            let s = CMTime(seconds: max(0, start), preferredTimescale: 48000 * 25)
            r.timeRange = CMTimeRange(start: s, duration: dur > 0 ? CMTime(seconds: dur, preferredTimescale: 48000 * 25) : .positiveInfinity)
        }
        guard r.startReading() else { throw r.error ?? Oops("Couldn’t read the sound") }
        return (r, o)
    }

    /// calls `sink` with pieces of interleaved samples; false if the file has no sound
    @discardableResult
    static func decode(_ url: URL, start: Double, dur: Double, rate: Int, channels: Int, sink: ([Float]) throws -> Void) throws -> Bool {
        guard let ro = try reader(url, start: start, dur: dur, rate: rate, channels: channels) else { return false }
        let (r, o) = ro
        var any = false
        while let sb = o.copyNextSampleBuffer() {
            guard let bb = CMSampleBufferGetDataBuffer(sb) else { continue }
            let len = CMBlockBufferGetDataLength(bb)
            if len < 4 { continue }
            var data = [Float](repeating: 0, count: len / 4)
            _ = data.withUnsafeMutableBytes { CMBlockBufferCopyDataBytes(bb, atOffset: 0, dataLength: (len / 4) * 4, destination: $0.baseAddress!) }
            any = true
            try sink(data)
        }
        if r.status == .failed { throw r.error ?? Oops("Couldn’t read the sound") }
        return any
    }

    /// part of a file's sound as raw floats in a file (rate/channels as asked, speed with the pitch kept); answers the frames written
    static func extract(_ url: URL, start: Double, dur: Double, speed: Double, rate: Int, channels: Int, out: URL) throws -> Int {
        let sp = speed > 0 ? speed : 1
        FileManager.default.createFile(atPath: out.path, contents: nil)
        let h = try FileHandle(forWritingTo: out)
        defer { try? h.close() }
        if abs(sp - 1) <= 1e-4 {
            var frames = 0
            try decode(url, start: start, dur: dur, rate: rate, channels: channels) { d in
                frames += d.count / channels
                try h.write(contentsOf: d.withUnsafeBufferPointer { Data(buffer: $0) })
            }
            return frames
        }
        var chans = [[Float]](repeating: [], count: channels)
        try decode(url, start: start, dur: dur, rate: rate, channels: channels) { d in
            let n = d.count / channels
            for k in 0..<channels {
                chans[k].reserveCapacity(chans[k].count + n)
                for f in 0..<n { chans[k].append(d[f * channels + k]) }
            }
        }
        if chans[0].isEmpty { return 0 }
        let res = chans.map { stretch($0, speed: sp, rate: rate) }
        let frames = res[0].count
        var buf = [Float](); buf.reserveCapacity(4096 * channels)
        for f in 0..<frames {
            for k in 0..<channels { buf.append(f < res[k].count ? res[k][f] : 0) }
            if buf.count >= 4096 * channels { try h.write(contentsOf: buf.withUnsafeBufferPointer { Data(buffer: $0) }); buf.removeAll(keepingCapacity: true) }
        }
        if !buf.isEmpty { try h.write(contentsOf: buf.withUnsafeBufferPointer { Data(buffer: $0) }) }
        return frames
    }

    /// speed change with the pitch kept (WSOLA - the same as the Android app)
    static func stretch(_ x: [Float], speed: Double, rate: Int) -> [Float] {
        let N = x.count
        let win = max(256, rate / 25)
        let hop = win / 2
        let search = max(32, rate / 200)
        let outLen = Int((Double(N) / speed).rounded())
        if outLen <= 0 { return [] }
        var y = [Float](repeating: 0, count: outLen + win)
        var norm = [Float](repeating: 0, count: outLen + win)
        var w = [Float](repeating: 0, count: win)
        for i in 0..<win { w[i] = Float(0.5 - 0.5 * cos(2 * Double.pi * Double(i) / Double(win))) }
        var prevIn = 0
        var outPos = 0
        x.withUnsafeBufferPointer { X in
            while outPos < outLen {
                let nominal = Int((Double(outPos) * speed).rounded())
                var best = nominal
                if outPos > 0 {
                    let target = prevIn + hop
                    var bestScore = -Double.greatestFiniteMagnitude
                    for d in -search...search {
                        let cand = nominal + d
                        if cand < 0 || cand + hop >= N || target + hop >= N { continue }
                        var s: Float = 0
                        var i = 0
                        while i < hop { s += X[cand + i] * X[target + i]; i += 2 }
                        if Double(s) > bestScore { bestScore = Double(s); best = cand }
                    }
                }
                if best < 0 { best = 0 }
                for i in 0..<win {
                    let si = best + i, oi = outPos + i
                    if si >= N || oi >= y.count { break }
                    y[oi] += X[si] * w[i]
                    norm[oi] += w[i]
                }
                prevIn = best
                outPos += hop
            }
        }
        var o = [Float](repeating: 0, count: outLen)
        for i in 0..<outLen { o[i] = norm[i] > 1e-3 ? y[i] / norm[i] : y[i] }
        return o
    }

    /// how loud the sound is, 40 times a second (for waveforms)
    static func peaks(_ url: URL) throws -> [String: Any] {
        var out = [Double]()
        var cur: Float = 0
        var n = 0
        let per = 200 // 8000 Hz / 40
        let any = try decode(url, start: 0, dur: 0, rate: 8000, channels: 1) { d in
            for v in d {
                let m = abs(v)
                if m > cur { cur = m }
                n += 1
                if n >= per { out.append((Double(cur) * 10000).rounded() / 10000); cur = 0; n = 0 }
            }
        }
        if n > 0 { out.append((Double(cur) * 10000).rounded() / 10000) }
        var o: [String: Any] = ["peaks": out]
        if !any { o["silent"] = true }
        return o
    }

    /// the song's own info (artist, album…) for the copyright check
    static func tags(_ url: URL) -> [String: String] {
        let asset = AVURLAsset(url: url)
        var o: [String: String] = [:]
        func put(_ k: String, _ v: String?) {
            guard let v = v?.trimmingCharacters(in: .whitespacesAndNewlines), !v.isEmpty, o[k] == nil else { return }
            o[k] = v
        }
        let map: [String: String] = [
            "id3/TIT2": "title", "id3/TPE1": "artist", "id3/TALB": "album", "id3/TPE2": "album_artist", "id3/TCOM": "composer",
            "id3/TCON": "genre", "id3/TYER": "date", "id3/TDRC": "date", "id3/TRCK": "track", "id3/TEXT": "writer",
            "itsk/%A9nam": "title", "itsk/%A9ART": "artist", "itsk/%A9alb": "album", "itsk/aART": "album_artist", "itsk/%A9wrt": "composer",
            "itsk/%A9gen": "genre", "itsk/%A9day": "date", "itsk/trkn": "track",
            "common/title": "title", "common/artist": "artist", "common/albumName": "albumName", "common/creator": "author",
            "common/type": "genre", "common/creationDate": "creation_date",
        ]
        var items = asset.metadata
        for f in asset.availableMetadataFormats { items += asset.metadata(forFormat: f) }
        for it in items {
            let id = it.identifier?.rawValue ?? ""
            var key = map[id]
            if key == "albumName" { key = "album" }
            if key == nil, let ck = it.commonKey?.rawValue {
                key = ["title": "title", "artist": "artist", "albumName": "album", "creator": "author", "type": "genre"][ck]
            }
            guard let k = key else { continue }
            var v = it.stringValue
            if v == nil, let n = it.numberValue { v = n.stringValue }
            if v == nil, k == "track", let d = it.dataValue, d.count >= 4 { v = String(Int(d[2]) << 8 | Int(d[3])) } // MP4 track number
            put(k, v)
        }
        return o
    }
}
