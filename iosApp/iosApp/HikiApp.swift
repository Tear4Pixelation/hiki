import HikiShared
import SwiftUI

@main
struct HikiApp: App {
    var body: some Scene {
        WindowGroup {
            // The whole app is Compose (app/src/iosMain); it handles the safe area and the keyboard itself.
            ComposeView().ignoresSafeArea()
        }
    }
}

private struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        IosHikiKt.MainViewController()
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}
