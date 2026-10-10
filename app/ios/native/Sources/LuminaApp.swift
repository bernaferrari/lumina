import SwiftUI
import Lumina

@main
struct LuminaIOSApp: App {
    var body: some Scene {
        WindowGroup {
            // Edge to edge, as on Android: Compose pads for the status bar, home indicator and
            // keyboard itself. Letting SwiftUI inset it too put the top bar twice as far down.
            RemoteApp()
                .ignoresSafeArea()
                .onOpenURL { url in
                    MainViewControllerKt.openInvitation(raw: url.absoluteString)
                }
        }
    }
}

private struct RemoteApp: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
