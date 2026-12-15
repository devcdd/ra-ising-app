import KakaoSDKCommon
import UIKit
import UserNotifications

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        KakaoSDK.initSDK(appKey: AppConfig.kakaoAppKey)
        MapAuth.shared.start()
        UNUserNotificationCenter.current().delegate = LocalNotifications.shared
        return true
    }
}

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var root: ScreenSlideController?
    private var hasAskedLocation = false

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        guard let scene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: scene)
        let root = ScreenSlideController()
        window.rootViewController = root
        self.window = window
        self.root = root
        window.makeKeyAndVisible()
        Theme.restore()
        connectionOptions.urlContexts.forEach { root.tabs.open(deepLink: $0.url) }
    }

    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        URLContexts.forEach { root?.tabs.open(deepLink: $0.url) }
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        root?.tabs.emitLifecycle("active")
        guard !hasAskedLocation else { return }
        hasAskedLocation = true
        // 지도와 가까운 매장을 바로 보여 주려고 켤 때 한 번 묻는다. 거절해도 따로 알리지 않는다.
        Task { _ = await Geo.shared.requestPermission() }
    }

    func sceneWillResignActive(_ scene: UIScene) {
        root?.tabs.emitLifecycle("inactive")
    }

    func sceneDidEnterBackground(_ scene: UIScene) {
        root?.tabs.emitLifecycle("background")
    }
}
