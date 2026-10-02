import SwiftUI
import Lumina

@main
struct LuminaIOSApp: App {
    var body: some Scene {
        WindowGroup {
            RemoteApp()
                .ignoresSafeArea(.keyboard)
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
