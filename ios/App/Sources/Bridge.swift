import UIKit
import Photos

/// A short message for the user when something can't be done.
struct Oops: LocalizedError {
    let msg: String
    init(_ m: String) { msg = m }
    var errorDescription: String? { msg }
}

/// The values a call from the page brought along.
struct Args {
    let a: [Any]
    func s(_ i: Int) -> String {
        guard i < a.count else { return "" }
        if let v = a[i] as? String { return v }
        if let v = a[i] as? NSNumber { return v.stringValue }
        return ""
    }
    func d(_ i: Int) -> Double {
        guard i < a.count else { return 0 }
        if let v = a[i] as? NSNumber { return v.doubleValue }
        if let v = a[i] as? String { return Double(v) ?? 0 }
        return 0
    }
    func i(_ i: Int) -> Int { Int(d(i).rounded()) }
    func b(_ i: Int) -> Bool {
        guard i < a.count else { return false }
        if let v = a[i] as? NSNumber { return v.boolValue }
        if let v = a[i] as? String { return v == "true" || v == "1" }
        return false
    }
}

/// Everything the editor asks the phone to do (the same list as the Android app's Bridge.java).
/// Quick things answer straight away; slow things run in the background and answer later through
/// window.__fluxCb(id, error, result) (progress: window.__fluxProg(id, stage, value)).
final class Bridge {
    static let version: String = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.0.0"
    static let home = norm(NSHomeDirectory())

    weak var vc: EditorViewController?
    let dataDir: URL
    let cacheDir: URL
    private let work = DispatchQueue(label: "flux.work", qos: .userInitiated, attributes: .concurrent)
    private let heavy = DispatchQueue(label: "flux.heavy", qos: .userInitiated)
    private var exporter: Exporter?
    private var demuxers: [Int: Demux] = [:]
    private var nextDemux = 1
    private let lock = NSLock()
    private let encQueue = DispatchQueue(label: "flux.encode", qos: .userInitiated)
    private var encErr: String?
    private var encPend = 0
    private let encLock = NSLock()
    private func setEnc(err: String?, pending: Int?) { encLock.lock(); if err != nil || pending != nil { if pending == 0 { encErr = nil }; if let e = err { encErr = e }; if let p = pending { encPend = p } }; encLock.unlock() }
    private func addPending(_ n: Int) { encLock.lock(); encPend += n; encLock.unlock() }
    private func encState() -> (err: String?, pending: Int) { encLock.lock(); defer { encLock.unlock() }; return (encErr, encPend) }
    private lazy var pickers = Pickers(bridge: self)
    private lazy var speech = Speech()

    init(vc: EditorViewController) {
        self.vc = vc
        let fm = FileManager.default
        let support = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        dataDir = support.appendingPathComponent("Flux", isDirectory: true)
        cacheDir = fm.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("Flux", isDirectory: true)
        try? fm.createDirectory(at: dataDir, withIntermediateDirectories: true)
        try? fm.createDirectory(at: cacheDir, withIntermediateDirectories: true)
    }

    // MARK: - paths: only Flux's own folders can be read or written

    static func norm(_ p: String) -> String {
        var s = (p as NSString).standardizingPath
        if s.hasPrefix("/private/") { s.removeFirst("/private".count) }
        return s
    }
    func safe(_ path: String) throws -> URL {
        var p = path
        if p.hasPrefix("file://"), let u = URL(string: p) { p = u.path }
        guard !p.isEmpty, Bridge.norm(p).hasPrefix(Bridge.home) else { throw Oops("Not allowed: \(path)") }
        return URL(fileURLWithPath: p)
    }
    func allowed(_ path: String) -> Bool { (try? safe(path)) != nil }

    // MARK: - answering

    static func json(_ v: Any?) -> String {
        guard let v = v, !(v is NSNull) else { return "null" }
        if let d = v as? Double, !d.isFinite { return "null" }
        if let d = try? JSONSerialization.data(withJSONObject: v, options: [.fragmentsAllowed]), let s = String(data: d, encoding: .utf8) { return s }
        return "null"
    }
    private func answer(_ cb: String, _ err: String?, _ val: Any?) {
        vc?.js("window.__fluxCb && __fluxCb(\(Bridge.json(cb)), \(err == nil ? "null" : Bridge.json(err!)), \(Bridge.json(val)))")
    }
    /// does a slow job in the background, then answers
    private func run(_ cb: String, on q: DispatchQueue? = nil, _ job: @escaping () throws -> Any?) {
        (q ?? work).async {
            do { self.answer(cb, nil, try job()) }
            catch { self.answer(cb, error.localizedDescription, nil) }
        }
    }
    /// for jobs that answer by themselves later (pickers, the internet)
    func finish(_ cb: String, _ result: Result<Any?, Error>) {
        switch result {
        case .success(let v): answer(cb, nil, v)
        case .failure(let e): answer(cb, e.localizedDescription, nil)
        }
    }
    typealias Progress = (String, Double) -> Void
    func prog(_ cb: String) -> Progress {
        var last = Date.distantPast
        let l = NSLock()
        return { [weak self] stage, v in
            l.lock()
            let now = Date()
            if now.timeIntervalSince(last) < 0.2 && v < 1 { l.unlock(); return }
            last = now
            l.unlock()
            self?.vc?.js("window.__fluxProg && __fluxProg(\(Bridge.json(cb)), \(Bridge.json(stage)), \(v.isFinite ? String(v) : "null"))")
        }
    }

    // MARK: - a call from the page

    func handle(_ text: String) -> String {
        guard let d = text.data(using: .utf8),
              let o = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any],
              let m = o["m"] as? String else { return #"{"e":"bad call"}"# }
        let a = Args(a: o["a"] as? [Any] ?? [])
        do { let v = try call(m, a); return "{\"v\":" + Bridge.json(v) + "}" }
        catch { return "{\"e\":" + Bridge.json(error.localizedDescription) + "}" }
    }

    private func call(_ m: String, _ a: Args) throws -> Any? {
        let fm = FileManager.default
        switch m {
        // app
        case "version": return Bridge.version
        case "dataDir": return dataDir.path
        case "cacheDir": return cacheDir.path
        case "keepAwake": UIApplication.shared.isIdleTimerDisabled = a.b(0); return nil
        case "openUrl": if let u = URL(string: a.s(0)) { UIApplication.shared.open(u) }; return nil
        case "toast": vc?.toast(a.s(0)); return nil

        // files (Flux's own folders)
        case "fsRead":
            guard let u = try? safe(a.s(0)) else { return nil }
            return try? String(contentsOf: u, encoding: .utf8)
        case "fsWrite":
            do {
                let u = try safe(a.s(0))
                try fm.createDirectory(at: u.deletingLastPathComponent(), withIntermediateDirectories: true)
                try Data(a.s(1).utf8).write(to: u, options: .atomic) // write-then-rename: a crash never leaves half a file
                return true
            } catch { return false }
        case "fsWriteB64":
            do {
                let u = try safe(a.s(0))
                guard let data = Data(base64Encoded: a.s(1), options: .ignoreUnknownCharacters) else { return false }
                try fm.createDirectory(at: u.deletingLastPathComponent(), withIntermediateDirectories: true)
                if a.b(2), fm.fileExists(atPath: u.path) {
                    let h = try FileHandle(forWritingTo: u)
                    defer { try? h.close() }
                    try h.seekToEnd()
                    try h.write(contentsOf: data)
                } else { try data.write(to: u) }
                return true
            } catch { return false }
        case "fsList":
            var out: [[String: Any]] = []
            if let u = try? safe(a.s(0)), let names = try? fm.contentsOfDirectory(atPath: u.path) {
                for n in names {
                    let p = u.appendingPathComponent(n).path
                    let at = (try? fm.attributesOfItem(atPath: p)) ?? [:]
                    let dir = (at[.type] as? FileAttributeType) == .typeDirectory
                    out.append(["name": n, "dir": dir, "size": (at[.size] as? NSNumber)?.int64Value ?? 0,
                                "mtime": Int64(((at[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0) * 1000)])
                }
            }
            return Bridge.json(out)
        case "fsExists":
            guard let u = try? safe(a.s(0)) else { return false }
            return fm.fileExists(atPath: u.path)
        case "fsDelete":
            guard let u = try? safe(a.s(0)) else { return false }
            if !fm.fileExists(atPath: u.path) { return true }
            return (try? fm.removeItem(at: u)) != nil
        case "fsMove":
            do {
                let x = try safe(a.s(0)), y = try safe(a.s(1))
                try fm.createDirectory(at: y.deletingLastPathComponent(), withIntermediateDirectories: true)
                if fm.fileExists(atPath: y.path) { try fm.removeItem(at: y) }
                try fm.moveItem(at: x, to: y)
                return true
            } catch { return false }
        case "fsMkdir":
            guard let u = try? safe(a.s(0)) else { return false }
            return (try? fm.createDirectory(at: u, withIntermediateDirectories: true)) != nil
        case "fsInfo":
            guard let u = try? safe(a.s(0)) else { return nil }
            let at = (try? fm.attributesOfItem(atPath: u.path)) ?? [:]
            return Bridge.json(["name": u.lastPathComponent, "size": (at[.size] as? NSNumber)?.int64Value ?? 0,
                                "mtime": Int64(((at[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0) * 1000),
                                "exists": fm.fileExists(atPath: u.path)] as [String: Any])

        // share / watch
        case "share":
            guard let u = try? safe(a.s(0)), fm.fileExists(atPath: u.path) else { vc?.toast("Couldn’t share it"); return nil }
            let s = UIActivityViewController(activityItems: [u], applicationActivities: nil)
            vc?.presentTop(s)
            return nil
        case "view":
            guard let u = try? safe(a.s(0)), fm.fileExists(atPath: u.path) else { vc?.toast("Open it from your Photos"); return nil }
            if a.s(1).hasPrefix("image/") { vc?.presentTop(UIActivityViewController(activityItems: [u], applicationActivities: nil)) }
            else { vc?.playVideo(u) }
            return nil

        // export: Flux renders every frame; this puts the picture and the sound into an MP4
        case "muxBegin":
            exporter?.cancel()
            do { exporter = try Exporter(dir: cacheDir.appendingPathComponent("export", isDirectory: true)); return true } catch { return false }
        case "muxVideo":
            guard let ex = exporter, let d = Data(base64Encoded: a.s(0), options: .ignoreUnknownCharacters) else { return false }
            return (try? ex.video(d)) != nil
        case "muxAudio":
            guard let ex = exporter, let d = Data(base64Encoded: a.s(0), options: .ignoreUnknownCharacters) else { return false }
            return (try? ex.audio(d)) != nil
        case "encBegin": // the iPhone encodes the picture itself, on its own queue (never blocking the screen)
            guard let ex = exporter else { return "No export in progress" }
            let w = a.i(0), h = a.i(1), fps = a.d(2), br = a.i(3)
            setEnc(err: nil, pending: 0)
            var err: String?
            encQueue.sync { do { try ex.beginFrames(w: w, h: h, fps: fps, bitrate: br) } catch { err = error.localizedDescription } }
            if let e = err { return e }
            return true
        case "encFrame":
            guard let ex = exporter else { return "No export in progress" }
            if let e = encState().err { return e }
            guard let d = Data(base64Encoded: a.s(0), options: .ignoreUnknownCharacters) else { return "Bad frame" }
            addPending(1)
            encQueue.async {
                do { try ex.frame(d) } catch { self.setEnc(err: error.localizedDescription, pending: nil) }
                self.addPending(-1)
            }
            return true
        case "encPending": return encState().pending
        case "encError": return encState().err
        case "muxCancel":
            exporter?.cancel(); exporter = nil; return nil

        // export: video frames in order (decoded by the editor)
        case "demuxOpen":
            guard let u = try? safe(a.s(0)), let r = try? Demux.open(u, start: a.d(1)) else { return nil }
            lock.lock(); let id = nextDemux; nextDemux += 1; demuxers[id] = r.0; lock.unlock()
            var info = r.1
            info["id"] = id
            return Bridge.json(info)
        case "demuxRead":
            lock.lock(); let d = demuxers[a.i(0)]; lock.unlock()
            guard let dm = d else { return "[]" }
            return (try? dm.read(maxBytes: max(65536, a.i(1)))) ?? "[]"
        case "demuxClose":
            lock.lock(); let d = demuxers.removeValue(forKey: a.i(0)); lock.unlock()
            d?.close()
            return nil

        case "linkCancel": return nil

        default:
            return try callLater(m, a)
        }
    }

    /// the slow ones: they answer later through __fluxCb(a.s(0), …)
    private func callLater(_ m: String, _ a: Args) throws -> Any? {
        let cb = a.s(0)
        switch m {
        case "pickMedia": pickers.pickMedia(cb: cb, multiple: a.b(1), kinds: a.s(2))
        case "pickText": pickers.pickText(cb: cb)
        case "saveDocument": pickers.saveDocument(cb: cb, name: a.s(1), text: a.s(3), srcPath: a.s(4))
        case "saveToGallery":
            let src = a.s(1), name = a.s(2), mime = a.s(3)
            run(cb) { try Gallery.save(file: try self.safe(src), name: name, mime: mime) }
        case "saveB64ToGallery":
            let b64 = a.s(1), name = a.s(2), mime = a.s(3)
            run(cb) {
                guard let d = Data(base64Encoded: b64, options: .ignoreUnknownCharacters) else { throw Oops("Bad picture") }
                let tmp = self.cacheDir.appendingPathComponent("gallery-\(UUID().uuidString)-" + name)
                try d.write(to: tmp)
                defer { try? FileManager.default.removeItem(at: tmp) }
                return try Gallery.save(file: tmp, name: name, mime: mime)
            }
        case "http": Net.http(method: a.s(1), url: a.s(2), headers: a.s(3), body: a.s(4)) { self.finish(cb, $0) }
        case "download":
            let dest = try safe(a.s(2))
            Net.download(url: a.s(1), to: dest, headers: a.s(3), progress: prog(cb)) { self.finish(cb, $0) }
        case "muxFinish":
            guard let ex = exporter else { throw Oops("No export in progress") }
            let o = ((try? JSONSerialization.jsonObject(with: Data(a.s(1).utf8))) as? [String: Any]) ?? [:]
            let pr = prog(cb)
            run(cb, on: heavy) {
                self.encQueue.sync {} // the last frames finish first
                if let e = self.encState().err { throw Oops(e) }
                let name = (o["name"] as? String) ?? "Flux video.mp4"
                let dir = self.cacheDir.appendingPathComponent("exports", isDirectory: true)
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                let out = dir.appendingPathComponent(name)
                try ex.finish(out: out, fps: (o["fps"] as? NSNumber)?.doubleValue ?? 30,
                              duration: (o["duration"] as? NSNumber)?.doubleValue ?? 0, progress: pr)
                DispatchQueue.main.sync { if self.exporter === ex { self.exporter = nil } }
                var r: [String: Any] = ["ok": true, "path": out.path, "name": name]
                do { r["photos"] = try Gallery.save(file: out, name: name, mime: "video/mp4") }
                catch { r["photosError"] = error.localizedDescription }
                return r
            }
        case "audioExtract":
            let path = a.s(1), start = a.d(2), dur = a.d(3), speed = a.d(4), rate = a.i(5), ch = a.i(6)
            run(cb) {
                let dir = self.cacheDir.appendingPathComponent("pcm", isDirectory: true)
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                let out = dir.appendingPathComponent("a\(UUID().uuidString).f32")
                let n = try AudioTools.extract(try self.safe(path), start: start, dur: dur, speed: speed, rate: max(8000, rate), channels: max(1, ch), out: out)
                return n <= 0 ? nil : out.path
            }
        case "peaks":
            let path = a.s(1)
            run(cb) { try AudioTools.peaks(try self.safe(path)) }
        case "mediaTags":
            let path = a.s(1)
            run(cb) { AudioTools.tags(try self.safe(path)) }
        case "strip":
            let path = a.s(1), dur = a.d(2), n = max(4, min(600, a.i(3)))
            run(cb) { try Strips.sheet(try self.safe(path), start: 0, len: dur, n: n, dir: self.cacheDir.appendingPathComponent("strips", isDirectory: true)) }
        case "stripRange":
            let path = a.s(1), start = a.d(2), len = a.d(3), iv = a.d(4)
            let n = max(1, min(200, Int((len / max(0.01, iv)).rounded())))
            run(cb) { try Strips.sheet(try self.safe(path), start: start, len: len, n: n, dir: self.cacheDir.appendingPathComponent("strips", isDirectory: true)) }
        case "ttsVoices":
            run(cb) { self.speech.voices() }
        case "ttsSpeak":
            let text = a.s(1), voice = a.s(2), rate = a.d(3), outPath = a.s(4)
            run(cb, on: heavy) { try self.speech.speak(text, voice: voice, rate: rate, out: try self.safe(outPath)) }
        case "linkInfo", "linkSound", "linkCut":
            finish(cb, .failure(Oops("Making Shorts from YouTube or Twitch links isn’t on iPhone yet. Save the video to your Photos and add it with Import media.")))
        default:
            throw Oops("Not on iPhone: \(m)")
        }
        return nil
    }
}
