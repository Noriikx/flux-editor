import UIKit
import WebKit
import AVKit

/// Shows the editor (the PC app's own page) and lets it talk to the phone through `Bridge`.
final class EditorViewController: UIViewController, WKUIDelegate, WKNavigationDelegate {
    static let background = UIColor(red: 0.039, green: 0.039, blue: 0.055, alpha: 1)

    private(set) var web: WKWebView!
    private var bridge: Bridge!
    private let selfTest = ProcessInfo.processInfo.arguments.contains("-FluxSelfTest")
    private var selfTestStarted = false

    override func loadView() {
        let v = UIView()
        v.backgroundColor = EditorViewController.background
        view = v
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        bridge = Bridge(vc: self)

        let cfg = WKWebViewConfiguration()
        cfg.setURLSchemeHandler(FileServer(bridge: bridge), forURLScheme: FileServer.scheme)
        cfg.allowsInlineMediaPlayback = true
        cfg.mediaTypesRequiringUserActionForPlayback = []
        cfg.allowsPictureInPictureMediaPlayback = false
        cfg.applicationNameForUserAgent = "FluxIOS/\(Bridge.version) FluxEditor"
        if selfTest {
            // the self-test wants to see every error in the page, even the ones before it starts
            let catcher = """
            window.__testErrors = [];
            window.addEventListener('error', function (e) { window.__testErrors.push(String(e.message || e) + ' @ ' + (e.filename || '') + ':' + (e.lineno || '')); });
            window.addEventListener('unhandledrejection', function (e) { window.__testErrors.push('promise: ' + String(e.reason && (e.reason.stack || e.reason.message) || e.reason)); });
            """
            cfg.userContentController.addUserScript(WKUserScript(source: catcher, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        }

        web = WKWebView(frame: .zero, configuration: cfg)
        web.uiDelegate = self
        web.navigationDelegate = self
        web.isOpaque = false
        web.backgroundColor = EditorViewController.background
        web.scrollView.backgroundColor = EditorViewController.background
        web.scrollView.contentInsetAdjustmentBehavior = .never
        web.scrollView.bounces = false
        web.allowsBackForwardNavigationGestures = false
        web.allowsLinkPreview = false
        if #available(iOS 16.4, *) { web.isInspectable = true } // Safari on a Mac can look inside (for fixing bugs)
        web.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(web)
        let g = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            web.topAnchor.constraint(equalTo: g.topAnchor),
            web.bottomAnchor.constraint(equalTo: g.bottomAnchor),
            web.leadingAnchor.constraint(equalTo: g.leadingAnchor),
            web.trailingAnchor.constraint(equalTo: g.trailingAnchor),
        ])
        web.load(URLRequest(url: URL(string: "\(FileServer.scheme)://app/index.html")!))

        NotificationCenter.default.addObserver(self, selector: #selector(saveNow), name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(saveNow), name: UIApplication.didEnterBackgroundNotification, object: nil)
    }

    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }

    @objc private func saveNow() { js("window.fluxSaveNow && fluxSaveNow()") }

    /// runs a bit of JavaScript in the page (from any thread)
    func js(_ code: String) {
        let run: () -> Void = { [weak self] in self?.web?.evaluateJavaScript(code + ";0", completionHandler: nil) }
        if Thread.isMainThread { run() } else { DispatchQueue.main.async(execute: run) }
    }

    // MARK: - the bridge (prompt) and the page's own alert / confirm / prompt

    func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?,
                 initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (String?) -> Void) {
        if prompt == "\u{1}flux" {
            completionHandler(bridge.handle(defaultText ?? ""))
            return
        }
        let a = UIAlertController(title: nil, message: prompt, preferredStyle: .alert)
        a.addTextField { $0.text = defaultText }
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in completionHandler(nil) })
        a.addAction(UIAlertAction(title: "OK", style: .default) { _ in completionHandler(a.textFields?.first?.text ?? "") })
        presentTop(a)
    }

    func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping () -> Void) {
        let a = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "OK", style: .default) { _ in completionHandler() })
        presentTop(a)
    }

    func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (Bool) -> Void) {
        let a = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in completionHandler(false) })
        a.addAction(UIAlertAction(title: "OK", style: .default) { _ in completionHandler(true) })
        presentTop(a)
    }

    /// the microphone (voice-overs): iOS itself asks you the first time
    @available(iOS 15.0, *)
    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin, initiatedByFrame frame: WKFrameInfo,
                 type: WKMediaCaptureType, decisionHandler: @escaping (WKPermissionDecision) -> Void) {
        decisionHandler(.grant)
    }

    // MARK: - links: Flux's own pages stay here, everything else opens in Safari

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let u = navigationAction.request.url, let scheme = u.scheme?.lowercased() else { decisionHandler(.cancel); return }
        if scheme == FileServer.scheme || scheme == "about" || scheme == "blob" || scheme == "data" { decisionHandler(.allow); return }
        let mainFrame = navigationAction.targetFrame?.isMainFrame ?? true
        if mainFrame {
            if scheme == "http" || scheme == "https" || scheme == "mailto" { UIApplication.shared.open(u) }
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow) // things inside the page (embedded players)
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for navigationAction: WKNavigationAction,
                 windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let u = navigationAction.request.url, ["http", "https", "mailto"].contains(u.scheme?.lowercased() ?? "") { UIApplication.shared.open(u) }
        return nil
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard selfTest, !selfTestStarted else { return }
        selfTestStarted = true
        if let u = Bundle.main.url(forResource: "selftest", withExtension: "js", subdirectory: "www"), let code = try? String(contentsOf: u) {
            DispatchQueue.main.asyncAfter(deadline: .now() + 2) { self.js("void (" + code + ")") }
        }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        // iOS closed the page (usually out of memory): open it again, the project was saved
        webView.reload()
    }

    // MARK: - helpers for the bridge

    func presentTop(_ vc: UIViewController, from rect: CGRect? = nil) {
        var top: UIViewController = self
        while let p = top.presentedViewController, !p.isBeingDismissed { top = p }
        if let pop = vc.popoverPresentationController {
            pop.sourceView = view
            pop.sourceRect = rect ?? CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 1, height: 1)
            pop.permittedArrowDirections = rect == nil ? [] : .any
        }
        top.present(vc, animated: true)
    }

    func toast(_ text: String) {
        let l = PaddedLabel()
        l.text = text
        l.textColor = .white
        l.font = .systemFont(ofSize: 15, weight: .medium)
        l.backgroundColor = UIColor(white: 0.12, alpha: 0.95)
        l.layer.cornerRadius = 12
        l.layer.masksToBounds = true
        l.numberOfLines = 0
        l.textAlignment = .center
        l.translatesAutoresizingMaskIntoConstraints = false
        l.alpha = 0
        view.addSubview(l)
        NSLayoutConstraint.activate([
            l.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            l.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -90),
            l.widthAnchor.constraint(lessThanOrEqualTo: view.widthAnchor, multiplier: 0.85),
        ])
        UIView.animate(withDuration: 0.2) { l.alpha = 1 }
        UIView.animate(withDuration: 0.3, delay: 2.4, options: []) { l.alpha = 0 } completion: { _ in l.removeFromSuperview() }
    }

    func playVideo(_ url: URL) {
        let p = AVPlayerViewController()
        p.player = AVPlayer(url: url)
        presentTop(p)
        p.player?.play()
    }
}

final class PaddedLabel: UILabel {
    override func drawText(in rect: CGRect) { super.drawText(in: rect.insetBy(dx: 16, dy: 10)) }
    override var intrinsicContentSize: CGSize {
        let s = super.intrinsicContentSize
        return CGSize(width: s.width + 32, height: s.height + 20)
    }
}
