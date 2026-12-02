import Foundation
import WebKit
import UniformTypeIdentifiers

/// Serves the editor's page (flux://app/…) from the app, and your files (flux://app/fs/<path>) with
/// byte ranges, so videos can seek and long files never have to fit in memory.
final class FileServer: NSObject, WKURLSchemeHandler {
    static let scheme = "flux"
    private weak var bridge: Bridge?
    private let www: URL
    private var stopped = Set<ObjectIdentifier>()
    private let lock = NSLock()
    private let queue = DispatchQueue(label: "flux.files", qos: .userInitiated, attributes: .concurrent)

    init(bridge: Bridge) {
        self.bridge = bridge
        www = Bundle.main.resourceURL!.appendingPathComponent("www", isDirectory: true)
        super.init()
    }

    func webView(_ webView: WKWebView, start task: WKURLSchemeTask) {
        let id = ObjectIdentifier(task)
        lock.lock(); stopped.remove(id); lock.unlock()
        guard let url = task.request.url else { fail(task, 400); return }
        let comps = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let rawPath = comps?.percentEncodedPath ?? url.path
        var file: URL
        if rawPath.hasPrefix("/fs/") {
            let p = String(rawPath.dropFirst(4)).removingPercentEncoding ?? ""
            guard let b = bridge, let u = try? b.safe(p) else { fail(task, 403); return }
            file = u
        } else {
            var p = (rawPath.removingPercentEncoding ?? rawPath)
            if p == "/" || p.isEmpty { p = "/index.html" }
            file = www.appendingPathComponent(String(p.dropFirst()))
            guard Bridge.norm(file.path).hasPrefix(Bridge.norm(www.path)) else { fail(task, 403); return }
        }
        let range = task.request.value(forHTTPHeaderField: "Range")
        queue.async { self.serve(task, url: url, file: file, range: range) }
    }

    func webView(_ webView: WKWebView, stop task: WKURLSchemeTask) {
        lock.lock(); stopped.insert(ObjectIdentifier(task)); lock.unlock()
    }

    private func isStopped(_ task: WKURLSchemeTask) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return stopped.contains(ObjectIdentifier(task))
    }

    /// WKURLSchemeTask must only be told things on the main thread, and never after it was stopped
    private func onMain(_ task: WKURLSchemeTask, _ f: @escaping () -> Void) {
        DispatchQueue.main.async { if !self.isStopped(task) { f() } }
    }
    private func onMainWait(_ task: WKURLSchemeTask, _ f: @escaping () -> Void) {
        DispatchQueue.main.sync { if !self.isStopped(task) { f() } }
    }

    private func fail(_ task: WKURLSchemeTask, _ code: Int) {
        let r = HTTPURLResponse(url: task.request.url ?? URL(string: "flux://app/")!, statusCode: code, httpVersion: "HTTP/1.1",
                                headerFields: ["Content-Length": "0", "Access-Control-Allow-Origin": "*"])!
        onMain(task) { task.didReceive(r); task.didFinish() }
    }

    private func serve(_ task: WKURLSchemeTask, url: URL, file: URL, range: String?) {
        let fm = FileManager.default
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: file.path, isDirectory: &isDir), !isDir.boolValue,
              let size = (try? fm.attributesOfItem(atPath: file.path)[.size] as? NSNumber)?.int64Value,
              let h = try? FileHandle(forReadingFrom: file) else { fail(task, 404); return }
        defer { try? h.close() }

        var start: Int64 = 0, end: Int64 = max(0, size - 1)
        var partial = false
        if let r = range, r.hasPrefix("bytes=") {
            let spec = r.dropFirst(6).split(separator: ",").first.map(String.init) ?? ""
            let parts = spec.split(separator: "-", omittingEmptySubsequences: false).map { String($0).trimmingCharacters(in: .whitespaces) }
            if parts.count == 2 {
                if parts[0].isEmpty, let suffix = Int64(parts[1]) { start = max(0, size - suffix) }
                else {
                    start = Int64(parts[0]) ?? 0
                    if let e = Int64(parts[1]) { end = min(e, size - 1) }
                }
                partial = true
            }
            if start >= size && size > 0 {
                let r416 = HTTPURLResponse(url: url, statusCode: 416, httpVersion: "HTTP/1.1",
                                           headerFields: ["Content-Range": "bytes */\(size)", "Content-Length": "0"])!
                onMain(task) { task.didReceive(r416); task.didFinish() }
                return
            }
        }
        let length = size == 0 ? 0 : end - start + 1
        var headers: [String: String] = [
            "Content-Type": FileServer.mime(file.pathExtension),
            "Content-Length": String(length),
            "Accept-Ranges": "bytes",
            "Access-Control-Allow-Origin": "*",
            "Cache-Control": "no-cache",
        ]
        if partial { headers["Content-Range"] = "bytes \(start)-\(end)/\(size)" }
        let resp = HTTPURLResponse(url: url, statusCode: partial ? 206 : 200, httpVersion: "HTTP/1.1", headerFields: headers)!
        onMainWait(task) { task.didReceive(resp) }

        // send it in pieces
        do {
            try h.seek(toOffset: UInt64(start))
            var left = length
            while left > 0 {
                if isStopped(task) { return }
                let n = Int(min(left, 1 << 20))
                guard let chunk = try h.read(upToCount: n), !chunk.isEmpty else { break }
                left -= Int64(chunk.count)
                onMainWait(task) { task.didReceive(chunk) }
            }
            onMain(task) { task.didFinish() }
        } catch {
            onMain(task) { task.didFailWithError(error) }
        }
    }

    static func mime(_ ext: String) -> String {
        switch ext.lowercased() {
        case "html", "htm": return "text/html; charset=utf-8"
        case "js", "mjs": return "text/javascript; charset=utf-8"
        case "css": return "text/css; charset=utf-8"
        case "json": return "application/json; charset=utf-8"
        case "svg": return "image/svg+xml"
        case "wasm": return "application/wasm"
        case "woff2": return "font/woff2"
        case "woff": return "font/woff"
        case "ttf": return "font/ttf"
        case "otf": return "font/otf"
        case "f32", "bin": return "application/octet-stream"
        case "wav": return "audio/wav"
        case "mp3": return "audio/mpeg"
        case "m4a": return "audio/mp4"
        case "aac": return "audio/aac"
        case "mp4", "m4v": return "video/mp4"
        case "mov": return "video/quicktime"
        case "jpg", "jpeg": return "image/jpeg"
        case "png": return "image/png"
        case "heic": return "image/heic"
        case "gif": return "image/gif"
        case "webp": return "image/webp"
        default:
            return UTType(filenameExtension: ext)?.preferredMIMEType ?? "application/octet-stream"
        }
    }
}
