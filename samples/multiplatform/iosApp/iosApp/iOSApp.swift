import Shared
import SwiftUI

/// The iOS app: the shared Compose screen, full screen, with a light status bar over the camera.
/// The screen keeps clear of the notch and the home indicator itself.
@main
struct iOSApp: App {
    var body: some Scene {
        WindowGroup {
            CameraScreen().ignoresSafeArea().preferredColorScheme(.dark)
        }
    }
}

/// The shared screen's view controller, in SwiftUI.
struct CameraScreen: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
