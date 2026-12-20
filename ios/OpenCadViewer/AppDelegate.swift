import UIKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    var window: UIWindow?
    private var main: MainViewController?

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        let w = UIWindow(frame: UIScreen.main.bounds)
        let m = MainViewController()
        // Opened by tapping a DWG/DXF in Files, WhatsApp or Mail: skip the welcome screen.
        m.skipWelcome = launchOptions?[.url] != nil
        let nav = UINavigationController(rootViewController: m)
        nav.navigationBar.prefersLargeTitles = false
        w.rootViewController = nav
        w.overrideUserInterfaceStyle = .dark
        w.tintColor = UIColor(red: 0.31, green: 0.76, blue: 0.97, alpha: 1)
        w.makeKeyAndVisible()
        window = w
        main = m
        return true
    }

    func application(_ app: UIApplication, open url: URL, options: [UIApplication.OpenURLOptionsKey: Any] = [:]) -> Bool {
        main?.openExternal(url)
        return true
    }
}
