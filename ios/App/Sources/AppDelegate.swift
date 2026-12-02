import UIKit

/// Flux for iPhone & iPad: the full Flux editor (the same one as on the PC) in a native shell.
@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    var window: UIWindow?

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        let w = UIWindow(frame: UIScreen.main.bounds)
        w.backgroundColor = EditorViewController.background
        w.rootViewController = EditorViewController()
        w.makeKeyAndVisible()
        window = w
        return true
    }
}
