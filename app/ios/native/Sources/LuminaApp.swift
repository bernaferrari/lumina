import SwiftUI
import Lumina

@main
struct LuminaIOSApp: App {
    var body: some Scene {
        WindowGroup {
            Group {
                if #available(iOS 26.0, *) {
                    NativeNavigationRoot()
                } else {
                    // Edge to edge: Compose pads for the status bar, home indicator and keyboard.
                    RemoteApp().ignoresSafeArea()
                }
            }
            .onOpenURL { url in
                if let raw = InvitationURL.accepted(url) {
                    MainViewControllerKt.openInvitation(raw: raw)
                }
            }
        }
    }
}

/// Before iOS 26: Compose draws everything, navigation included.
private struct RemoteApp: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

// MARK: - iOS 26: native navigation, Liquid Glass

@available(iOS 26.0, *)
struct NativeNavigationRoot: View {
    @State private var navigator = LuminaNavigator()

    var body: some View {
        NavigationStack(path: $navigator.path) {
            HomeRoot(navigator: navigator)
                .ignoresSafeArea()
                // A session takes the screen: the home indicator fades while the remote is
                // used, and a swipe up from the bottom edge reaches the remote's own controls
                // first (a second swipe still goes home), as in games and video players.
                .persistentSystemOverlays(navigator.immersive ? .hidden : .automatic)
                .defersSystemGestures(on: navigator.immersive ? .bottom : [])
                .navigationTitle("Lumina")
                .toolbarTitleDisplayMode(.inline)
                .toolbar(navigator.immersive ? .hidden : .visible, for: .navigationBar)
                .toolbar {
                    ToolbarItemGroup(placement: .topBarTrailing) {
                        if navigator.showsReceivedFiles {
                            Button("Received files", systemImage: "tray.and.arrow.down") { send(.receivedFiles) }
                        }
                        if navigator.showsInvitation {
                            Button("Invite a device", systemImage: "person.badge.plus") { send(.invitation) }
                        }
                        Button("Add computer", systemImage: "plus") { send(.add) }
                        Button("Settings", systemImage: "gearshape") { send(.settings) }
                    }
                }
                .navigationDestination(for: LuminaNavigator.Page.self) { page in
                    PageScreen(route: page.route, navigator: navigator)
                }
        }
        .tint(navigator.accent)
        .preferredColorScheme(navigator.dark.map { $0 ? .dark : .light })
    }

    /// Buttons are a Kotlin enum (HomeToolbarButton), so Swift can only send what Home handles.
    private func send(_ button: HomeToolbarButton) {
        MainViewControllerKt.homeCommand(button: button)
    }

}

/// One pushed page: Compose draws it, the system bar carries its title and its own button.
@available(iOS 26.0, *)
private struct PageScreen: View {
    let route: AnyObject
    let navigator: LuminaNavigator
    @State private var chrome = PageChrome()

    var body: some View {
        // Edge to edge, so the theme background runs under the Liquid Glass bar.
        // Compose pads content by the view's safe area, which includes the bar,
        // the home indicator and the keyboard.
        PageView(route: route, navigator: navigator, chrome: chrome)
            .ignoresSafeArea()
            .navigationTitle(MainViewControllerKt.pageTitle(route: route))
            .toolbarTitleDisplayMode(.inline)
            .toolbar {
                // A page's own action (Saved computers: Add) sits trailing, as on Home. The page
                // says when it has a use: with no computers saved, the empty state's Add button
                // is the one way in, and a second "+" in the bar would only repeat it.
                if chrome.showsButton, let button = MainViewControllerKt.pageToolbarButton(route: route) {
                    ToolbarItemGroup(placement: .topBarTrailing) {
                        Button("Add computer", systemImage: "plus") { send(button) }
                    }
                }
            }
    }

    /// A page's button is a Kotlin enum (PageToolbarButton), so Swift can only send what that page
    /// handles. Saved computers' Add is the only one so far, hence the single label above.
    private func send(_ button: PageToolbarButton) {
        MainViewControllerKt.pageCommand(button: button)
    }
}

/// Home, and any session over it, drawn by Compose at the root of the stack.
@available(iOS 26.0, *)
private struct HomeRoot: UIViewControllerRepresentable {
    let navigator: LuminaNavigator

    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.NativeRootViewController(
            onPush: { route in navigator.push(route) },
            onPop: { navigator.pop() },
            onPopToRoot: { navigator.path.removeAll() },
            onImmersive: { covered in navigator.immersive = covered.boolValue },
            onHomeExtras: { received, invitation in
                navigator.showsReceivedFiles = received.boolValue
                navigator.showsInvitation = invitation.boolValue
            },
            onAppearance: { argb, dark in
                let rgb = ShellRGB(argb: argb.int64Value)
                navigator.accent = Color(red: rgb.red, green: rgb.green, blue: rgb.blue)
                navigator.dark = dark.boolValue
            }
        )
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

/// One page (Settings, a settings section, saved computers) drawn by Compose.
@available(iOS 26.0, *)
private struct PageView: UIViewControllerRepresentable {
    let route: AnyObject
    let navigator: LuminaNavigator
    let chrome: PageChrome

    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.PageViewController(
            route: route,
            onPush: { next in navigator.push(next) },
            onPop: { navigator.pop() },
            onToolbarVisible: { visible in chrome.showsButton = visible.boolValue }
        )
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
