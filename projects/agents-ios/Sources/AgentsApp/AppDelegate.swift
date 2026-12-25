#if canImport(UIKit)
import AgentsUI
import UIKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    func application(
        _ application: UIApplication, configurationForConnecting session: UISceneSession, options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let c = UISceneConfiguration(name: nil, sessionRole: session.role)
        c.delegateClass = SceneDelegate.self
        return c
    }
}

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var model: AppModel?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options: UIScene.ConnectionOptions) {
        guard let scene = scene as? UIWindowScene else { return }
        let files = FileManager.default
        let folder = files.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Agents", isDirectory: true)
        let caches = files.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        let model = AppModel(folder: folder, caches: caches)
        self.model = model
        let w = UIWindow(windowScene: scene)
        w.rootViewController = LiquidDockController(model: model)
        w.makeKeyAndVisible()
        window = w
    }

    func sceneWillEnterForeground(_ scene: UIScene) { model?.resume() }

    func sceneDidEnterBackground(_ scene: UIScene) {
        let app = UIApplication.shared
        var task = UIBackgroundTaskIdentifier.invalid
        let end = {
            app.endBackgroundTask(task)
            task = .invalid
        }
        task = app.beginBackgroundTask(expirationHandler: end)
        model?.suspend()
        // Long enough for the last datagrams to leave; what they carried is also in the outbox.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5, execute: end)
    }
}
#endif
