import Foundation
import Photos

/// Puts a finished video or picture into your Photos.
enum Gallery {
    static func save(file: URL, name: String, mime: String) throws -> String {
        let status = PHPhotoLibrary.authorizationStatus(for: .addOnly)
        if status == .notDetermined {
            let sem = DispatchSemaphore(value: 0)
            PHPhotoLibrary.requestAuthorization(for: .addOnly) { _ in sem.signal() }
            sem.wait()
        }
        let now = PHPhotoLibrary.authorizationStatus(for: .addOnly)
        guard now == .authorized || now == .limited else {
            throw Oops("Flux can’t save to your Photos. Allow it in Settings › Flux › Photos.")
        }
        var id: String?
        var failure: Error?
        let sem = DispatchSemaphore(value: 0)
        PHPhotoLibrary.shared().performChanges({
            let req = PHAssetCreationRequest.forAsset()
            let opt = PHAssetResourceCreationOptions()
            opt.originalFilename = name
            req.addResource(with: mime.hasPrefix("image/") ? .photo : .video, fileURL: file, options: opt)
            id = req.placeholderForCreatedAsset?.localIdentifier
        }) { ok, err in
            if !ok { failure = err ?? Oops("Photos didn’t accept the file") }
            sem.signal()
        }
        sem.wait()
        if let f = failure { throw Oops("Couldn’t save to Photos: " + f.localizedDescription) }
        return "photos://" + (id ?? "")
    }
}

/// The internet (music, fonts, AI and the Flux account).
enum Net {
    static func headers(_ json: String) -> [String: String] {
        guard !json.isEmpty, let o = (try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [String: Any] else { return [:] }
        var h: [String: String] = [:]
        for (k, v) in o { h[k] = "\(v)" }
        return h
    }

    static func http(method: String, url: String, headers hj: String, body: String, done: @escaping (Result<Any?, Error>) -> Void) {
        guard let u = URL(string: url) else { done(.failure(Oops("Bad address"))); return }
        var r = URLRequest(url: u, timeoutInterval: 120)
        r.httpMethod = method.isEmpty ? "GET" : method
        r.setValue("Mozilla/5.0 (iPhone) Flux video editor", forHTTPHeaderField: "User-Agent")
        for (k, v) in headers(hj) { r.setValue(v, forHTTPHeaderField: k) }
        if !body.isEmpty { r.httpBody = Data(body.utf8) }
        URLSession.shared.dataTask(with: r) { data, resp, err in
            if let e = err { done(.failure(e)); return }
            let h = resp as? HTTPURLResponse
            let text = data.flatMap { String(data: $0, encoding: .utf8) ?? String(data: $0, encoding: .isoLatin1) } ?? ""
            done(.success(["status": h?.statusCode ?? 0, "text": text, "type": h?.value(forHTTPHeaderField: "Content-Type") ?? ""] as [String: Any]))
        }.resume()
    }

    /// downloads a file into Flux's folders, with progress
    static func download(url: String, to dest: URL, headers hj: String, progress: @escaping Bridge.Progress, done: @escaping (Result<Any?, Error>) -> Void) {
        let fm = FileManager.default
        if let s = (try? fm.attributesOfItem(atPath: dest.path)[.size] as? NSNumber)?.int64Value, s > 1000 { done(.success(dest.path)); return }
        guard let u = URL(string: url) else { done(.failure(Oops("Bad address"))); return }
        var r = URLRequest(url: u, timeoutInterval: 120)
        r.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1", forHTTPHeaderField: "User-Agent")
        for (k, v) in headers(hj) { r.setValue(v, forHTTPHeaderField: k) }
        var watch: NSKeyValueObservation?
        let task = URLSession.shared.downloadTask(with: r) { tmp, resp, err in
            watch?.invalidate()
            if let e = err { done(.failure(e)); return }
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            guard let tmp = tmp, code < 400 else { done(.failure(Oops("HTTP \(code)"))); return }
            do {
                try fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
                if fm.fileExists(atPath: dest.path) { try fm.removeItem(at: dest) }
                try fm.moveItem(at: tmp, to: dest)
                done(.success(dest.path))
            } catch { done(.failure(Oops("Couldn’t save the download"))) }
        }
        watch = task.progress.observe(\.fractionCompleted) { p, _ in progress("download", p.fractionCompleted) }
        task.resume()
    }
}
