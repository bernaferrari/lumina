import Foundation
import Observation
import SwiftUI

// The Swift shell's own logic, kept free of `import Lumina` so the LuminaShellTests
// bundle can compile and run it without the Kotlin framework.

/// An sRGB colour split into 0...1 components; alpha is ignored.
struct ShellRGB: Equatable {
    let red: Double
    let green: Double
    let blue: Double

    /// Compose hands colours over as a packed ARGB `Long`. Only the low 32 bits count,
    /// so a sign-extended negative value (any opaque colour) maps to the same RGB.
    init(argb: Int64) {
        let value = UInt32(truncatingIfNeeded: argb)
        red = Double((value >> 16) & 0xFF) / 255
        green = Double((value >> 8) & 0xFF) / 255
        blue = Double(value & 0xFF) / 255
    }
}

enum InvitationURL {
    /// The `lumina://` hosts the app declares (Android manifest) and Kotlin's
    /// `openInvitation` accepts.
    static let hosts = ["connect", "pair", "host"]

    /// The raw link to hand to Kotlin, or nil for anything that is not an invitation or
    /// pairing link. Matches Kotlin's check exactly: `lumina://<host>?`, case-insensitive.
    static func accepted(_ raw: String) -> String? {
        let lower = raw.lowercased()
        return hosts.contains { lower.hasPrefix("lumina://\($0)?") } ? raw : nil
    }

    static func accepted(_ url: URL) -> String? { accepted(url.absoluteString) }
}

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

/// What a pushed page tells the system bar about itself while it is shown.
@available(iOS 26.0, *)
@Observable
final class PageChrome {
    /// The page's own toolbar button. Hidden until the page says it has a use, so an empty
    /// Saved computers never shows a "+" beside its own Add button.
    var showsButton = false
}
