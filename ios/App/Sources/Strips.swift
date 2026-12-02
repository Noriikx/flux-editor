import UIKit
import AVFoundation
import CryptoKit

/// Little pictures of a video for the timeline: one sheet, 10 per row, 90 px high (like the PC app).
enum Strips {
    static func sheet(_ url: URL, start: Double, len: Double, n: Int, dir: URL) throws -> [String: Any]? {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let cols = 10, rows = Int(ceil(Double(n) / Double(cols)))
        let key = Insecure.MD5.hash(data: Data("\(url.path)|\(start)|\(len)|\(n)".utf8)).map { String(format: "%02x", $0) }.joined()
        let out = dir.appendingPathComponent(key + ".jpg")
        let r: [String: Any] = ["file": out.path, "n": n, "cols": cols, "rows": rows]
        if let s = (try? FileManager.default.attributesOfItem(atPath: out.path)[.size] as? NSNumber)?.intValue, s > 0 { return r }

        let asset = AVURLAsset(url: url)
        guard let track = asset.tracks(withMediaType: .video).first else { return nil }
        let size = track.naturalSize.applying(track.preferredTransform)
        let vw = max(1, abs(size.width)), vh = max(1, abs(size.height))
        let ch = 90, cw = max(2, Int((CGFloat(ch) * vw / vh).rounded()) / 2 * 2)
        let g = AVAssetImageGenerator(asset: asset)
        g.appliesPreferredTrackTransform = true
        g.maximumSize = CGSize(width: cw * 2, height: ch * 2)
        let tol = CMTime(seconds: max(0.04, min(1, len / Double(n) / 2)), preferredTimescale: 600)
        g.requestedTimeToleranceBefore = tol
        g.requestedTimeToleranceAfter = tol

        let fmt = UIGraphicsImageRendererFormat()
        fmt.scale = 1
        fmt.opaque = true
        var got = 0
        let step = len / Double(n)
        let img = UIGraphicsImageRenderer(size: CGSize(width: cw * cols, height: ch * rows), format: fmt).image { ctx in
            UIColor.black.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: cw * cols, height: ch * rows))
            for i in 0..<n {
                let t = CMTime(seconds: start + (Double(i) + 0.5) * step, preferredTimescale: 600)
                guard let cg = try? g.copyCGImage(at: t, actualTime: nil) else { continue }
                let x = (i % cols) * cw, y = (i / cols) * ch
                UIImage(cgImage: cg).draw(in: CGRect(x: x, y: y, width: cw, height: ch))
                got += 1
            }
        }
        if got == 0 { return nil }
        guard let jpg = img.jpegData(compressionQuality: 0.78) else { return nil }
        try jpg.write(to: out)
        return r
    }
}
