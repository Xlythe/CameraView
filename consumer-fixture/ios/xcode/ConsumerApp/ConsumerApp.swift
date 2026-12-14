import ConsumerKit
import SwiftUI

/// The iOS app: the Kotlin module's screen, full screen.
@main
struct ConsumerApp: App {
    var body: some Scene {
        WindowGroup {
            CameraScreen().ignoresSafeArea()
        }
    }
}

/// The Kotlin module's view controller, in SwiftUI.
struct CameraScreen: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
