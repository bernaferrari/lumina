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
                    // Edge to edge, so the theme background runs under the Liquid Glass bar.
                    // Compose pads content by the view's safe area, which includes the bar,
                    // the home indicator and the keyboard.
                    PageView(route: page.route, navigator: navigator)
                        .ignoresSafeArea()
                        .navigationTitle(MainViewControllerKt.pageTitle(route: page.route))
                        .toolbarTitleDisplayMode(.inline)
                        .toolbar {
                            // A page's own action (Saved computers: Add) sits trailing, as on Home.
                            if let button = MainViewControllerKt.pageToolbarButton(route: page.route) {
                                ToolbarItemGroup(placement: .topBarTrailing) {
                                    Button("Add computer", systemImage: "plus") { send(button) }
                                }
                            }
                        }
                }
        }
        .tint(navigator.accent)
        .preferredColorScheme(navigator.dark.map { $0 ? .dark : .light })
    }

    /// Buttons are a Kotlin enum (HomeToolbarButton), so Swift can only send what Home handles.
    private func send(_ button: HomeToolbarButton) {
        MainViewControllerKt.homeCommand(button: button)
    }

    /// A page's button is a Kotlin enum (PageToolbarButton) too, so Swift can only send what that page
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

    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.PageViewController(
            route: route,
            onPush: { next in navigator.push(next) },
            onPop: { navigator.pop() }
        )
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
