import UIKit
import PhotosUI
import UniformTypeIdentifiers

/// Picking your videos, photos and music, opening .flux files, and "Save as".
/// Picked files are copied into Flux's own folder (iOS only lends them for a moment).
final class Pickers: NSObject, PHPickerViewControllerDelegate, UIDocumentPickerDelegate, UIAdaptivePresentationControllerDelegate {
    private unowned let bridge: Bridge
    private var mediaCb: String?
    private var textCb: String?
    private var saveCb: String?
    private var saveTemp: URL?

    init(bridge: Bridge) { self.bridge = bridge }

    private var pickedDir: URL {
        let d = bridge.dataDir.appendingPathComponent("media/picked", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }

    // MARK: - your videos, photos and music

    func pickMedia(cb: String, multiple: Bool, kinds: String) {
        mediaCb = cb
        guard let vc = bridge.vc else { done(nil); return }
        if kinds == "audio" { openFiles(multiple: multiple, types: [.audio]); return }
        if kinds == "image" || kinds == "video" { openPhotos(multiple: multiple, kinds: kinds); return }
        // everything: from Photos or from Files (music, downloads, iCloud Drive…)
        let a = UIAlertController(title: "Add media", message: nil, preferredStyle: .actionSheet)
        a.addAction(UIAlertAction(title: "Photos & videos", style: .default) { _ in self.openPhotos(multiple: multiple, kinds: kinds) })
        a.addAction(UIAlertAction(title: "Files (music, downloads…)", style: .default) { _ in
            self.openFiles(multiple: multiple, types: [.movie, .audio, .image])
        })
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in self.done([]) })
        vc.presentTop(a)
    }

    private func openPhotos(multiple: Bool, kinds: String) {
        var cfg = PHPickerConfiguration()
        cfg.selectionLimit = multiple ? 0 : 1
        cfg.preferredAssetRepresentationMode = .current // no slow conversion: keep HEVC/HDR videos as they are
        switch kinds {
        case "image": cfg.filter = .images
        case "video": cfg.filter = .videos
        default: cfg.filter = .any(of: [.videos, .images])
        }
        let p = PHPickerViewController(configuration: cfg)
        p.delegate = self
        p.presentationController?.delegate = self
        bridge.vc?.presentTop(p)
    }

    private func openFiles(multiple: Bool, types: [UTType]) {
        let p = UIDocumentPickerViewController(forOpeningContentTypes: types, asCopy: true)
        p.allowsMultipleSelection = multiple
        p.delegate = self
        p.presentationController?.delegate = self
        bridge.vc?.presentTop(p)
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        if results.isEmpty { done([]); return }
        bridge.vc?.toast(results.count == 1 ? "Adding it…" : "Adding \(results.count) files…")
        let group = DispatchGroup()
        var out = [[String: Any]?](repeating: nil, count: results.count)
        let outLock = NSLock()
        for (i, r) in results.enumerated() {
            let ip = r.itemProvider
            let type: UTType = ip.hasItemConformingToTypeIdentifier(UTType.movie.identifier) ? .movie
                : ip.hasItemConformingToTypeIdentifier(UTType.image.identifier) ? .image : .data
            // the file's own type (e.g. com.apple.quicktime-movie, public.heic) keeps it as it is
            let wanted = ip.registeredTypeIdentifiers.first { (UTType($0)?.conforms(to: type)) ?? false } ?? type.identifier
            group.enter()
            ip.loadFileRepresentation(forTypeIdentifier: wanted) { url, _ in
                defer { group.leave() }
                guard let url = url else { return }
                var name = ip.suggestedName ?? url.deletingPathExtension().lastPathComponent
                if !url.pathExtension.isEmpty && (name as NSString).pathExtension.isEmpty { name += "." + url.pathExtension }
                if let copy = self.keep(url, name: name) { outLock.lock(); out[i] = copy; outLock.unlock() }
            }
        }
        group.notify(queue: .main) { self.done(out.compactMap { $0 }) }
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        if mediaCb != nil {
            DispatchQueue.global(qos: .userInitiated).async {
                let out = urls.compactMap { self.keep($0, name: $0.lastPathComponent, move: true) }
                DispatchQueue.main.async { self.done(out) }
            }
        } else if let cb = textCb {
            textCb = nil
            guard let u = urls.first else { bridge.finish(cb, .success(nil)); return }
            do {
                let text = try String(contentsOf: u, encoding: .utf8)
                bridge.finish(cb, .success(["path": u.path, "text": text]))
            } catch { bridge.finish(cb, .failure(Oops("Couldn’t open that file"))) }
        } else if let cb = saveCb {
            saveCb = nil
            cleanSave()
            bridge.finish(cb, .success(urls.first?.lastPathComponent))
        }
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { cancelled() }
    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) { cancelled() }

    private func cancelled() {
        if mediaCb != nil { done([]) }
        if let cb = textCb { textCb = nil; bridge.finish(cb, .success(nil)) }
        if let cb = saveCb { saveCb = nil; cleanSave(); bridge.finish(cb, .success(nil)) }
    }

    /// copies (or moves) a picked file into Flux's folder; answers what the editor needs to know about it
    private func keep(_ src: URL, name: String, move: Bool = false) -> [String: Any]? {
        let fm = FileManager.default
        let dir = pickedDir.appendingPathComponent(UUID().uuidString.prefix(8).lowercased(), isDirectory: true)
        do {
            try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            let clean = name.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_")
            let dest = dir.appendingPathComponent(clean.isEmpty ? "file" : clean)
            if move { do { try fm.moveItem(at: src, to: dest) } catch { try fm.copyItem(at: src, to: dest) } }
            else { try fm.copyItem(at: src, to: dest) }
            let size = (try? fm.attributesOfItem(atPath: dest.path)[.size] as? NSNumber)?.int64Value ?? 0
            return ["path": dest.path, "name": dest.lastPathComponent, "size": size, "mime": FileServer.mime(dest.pathExtension).components(separatedBy: ";")[0]]
        } catch { return nil }
    }

    private func done(_ list: [[String: Any]]?) {
        guard let cb = mediaCb else { return }
        mediaCb = nil
        bridge.finish(cb, .success(list ?? []))
    }

    // MARK: - opening a .flux project file

    func pickText(cb: String) {
        textCb = cb
        let p = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: true)
        p.delegate = self
        p.presentationController?.delegate = self
        bridge.vc?.presentTop(p)
    }

    // MARK: - "Save as" (subtitles, project files…): you choose where in Files

    func saveDocument(cb: String, name: String, text: String, srcPath: String) {
        let dir = bridge.cacheDir.appendingPathComponent("save-\(UUID().uuidString.prefix(8))", isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let tmp = dir.appendingPathComponent(name.isEmpty ? "Flux file" : name)
            if !srcPath.isEmpty { try FileManager.default.copyItem(at: try bridge.safe(srcPath), to: tmp) }
            else { try Data(text.utf8).write(to: tmp) }
            saveTemp = dir
            saveCb = cb
            let p = UIDocumentPickerViewController(forExporting: [tmp], asCopy: true)
            p.delegate = self
            p.presentationController?.delegate = self
            bridge.vc?.presentTop(p)
        } catch { bridge.finish(cb, .failure(error)) }
    }

    private func cleanSave() {
        if let d = saveTemp { try? FileManager.default.removeItem(at: d) }
        saveTemp = nil
    }
}
