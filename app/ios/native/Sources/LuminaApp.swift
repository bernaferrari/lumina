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
                MainViewControllerKt.openInvitation(raw: url.absoluteString)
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

/// The system owns the navigation bar and the stack, so they wear Liquid Glass and behave
/// like any iPhone app (edge swipe back, long-press back history). Compose draws each page.
@available(iOS 26.0, *)
@Observable
final class LuminaNavigator {
    /// A Kotlin route on the stack. Identity is per push, so the same page can appear twice.
    struct Page: Hashable, Identifiable {
        let id = UUID()
        let route: AnyObject
        static func == (lhs: Page, rhs: Page) -> Bool { lhs.id == rhs.id }
        func hash(into hasher: inout Hasher) { hasher.combine(id) }
    }

    var path: [Page] = []
    /// A remote session covers the window; the bar steps aside until it ends.
    var immersive = false
    var showsReceivedFiles = false
    var showsInvitation = false
    var accent: Color?
    var dark: Bool?

    func push(_ route: Any) { path.append(Page(route: route as AnyObject)) }
    func pop() { if !path.isEmpty { path.removeLast() } }
}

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
                    // Laid out below the navigation bar, so no page content can sit under the
                    // Liquid Glass. The bottom stays edge to edge: Compose pads the home
                    // indicator and the keyboard itself.
                    PageView(route: page.route, navigator: navigator)
                        .ignoresSafeArea(edges: .bottom)
                        .navigationTitle(MainViewControllerKt.pageTitle(route: page.route))
                        .toolbarTitleDisplayMode(.inline)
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
                let value = UInt32(truncatingIfNeeded: argb.int64Value)
                navigator.accent = Color(
                    red: Double((value >> 16) & 0xFF) / 255,
                    green: Double((value >> 8) & 0xFF) / 255,
                    blue: Double(value & 0xFF) / 255
                )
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
