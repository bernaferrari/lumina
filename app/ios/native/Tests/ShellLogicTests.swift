import XCTest

final class ShellRGBTests: XCTestCase {
    func testOpaqueColourSplitsIntoComponents() {
        let rgb = ShellRGB(argb: 0xFF33_6699)
        XCTAssertEqual(rgb, ShellRGB(argb: 0x0033_6699), "alpha is ignored")
        XCTAssertEqual(rgb.red, Double(0x33) / 255)
        XCTAssertEqual(rgb.green, Double(0x66) / 255)
        XCTAssertEqual(rgb.blue, Double(0x99) / 255)
    }

    func testBlackAndWhite() {
        XCTAssertEqual(ShellRGB(argb: 0xFF00_0000), ShellRGB(argb: 0))
        let white = ShellRGB(argb: 0xFFFF_FFFF)
        XCTAssertEqual([white.red, white.green, white.blue], [1, 1, 1])
    }

    /// Kotlin's `Color.toArgb()` is an Int; widened to Long it is sign-extended, so opaque
    /// colours arrive negative. Only the low 32 bits may matter.
    func testSignExtendedNegativeValueTruncatesToLow32Bits() {
        let signExtended = Int64(Int32(bitPattern: 0xFF12_3456))
        XCTAssertLessThan(signExtended, 0)
        XCTAssertEqual(ShellRGB(argb: signExtended), ShellRGB(argb: 0xFF12_3456))
        XCTAssertEqual(ShellRGB(argb: -1), ShellRGB(argb: 0xFFFF_FFFF))
    }

    func testBitsAbove32AreDiscarded() {
        XCTAssertEqual(ShellRGB(argb: 0x7ABC_0000_00AB_CDEF), ShellRGB(argb: 0x00AB_CDEF))
        XCTAssertEqual(ShellRGB(argb: Int64.min), ShellRGB(argb: 0))
        XCTAssertEqual(ShellRGB(argb: Int64.max), ShellRGB(argb: 0xFFFF_FFFF))
    }
}

final class HomeToolbarCommandTests: XCTestCase {
    /// These strings are the contract with Kotlin's HomeToolbarCommand constants.
    func testRawValuesMatchKotlinNames() {
        XCTAssertEqual(HomeToolbarCommand.receivedFiles.rawValue, "receivedFiles")
        XCTAssertEqual(HomeToolbarCommand.invitation.rawValue, "invitation")
        XCTAssertEqual(HomeToolbarCommand.add.rawValue, "add")
        XCTAssertEqual(HomeToolbarCommand.settings.rawValue, "settings")
        XCTAssertEqual(HomeToolbarCommand.allCases.count, 4)
    }
}

final class InvitationURLTests: XCTestCase {
    func testAcceptsDeclaredHosts() {
        for raw in [
            "lumina://connect?deviceId=abc&code=123",
            "lumina://pair?payload=xyz",
            "lumina://host?address=10.0.0.2",
        ] {
            XCTAssertEqual(InvitationURL.accepted(raw), raw)
            XCTAssertEqual(InvitationURL.accepted(URL(string: raw)!), raw)
        }
    }

    func testSchemeAndHostAreCaseInsensitiveAndPassedThroughUnchanged() {
        let raw = "LUMINA://Connect?deviceId=AbC"
        XCTAssertEqual(InvitationURL.accepted(raw), raw)
    }

    func testRejectsOtherSchemesHostsAndShapes() {
        for raw in [
            "",
            "https://relay.example.com/#deviceId=abc",
            "http://connect?deviceId=abc",
            "luminax://connect?deviceId=abc",
            "lumina://settings?x=1",
            "lumina://connectx?deviceId=abc",
            "lumina://connect",
            "lumina://connect/?deviceId=abc",
            "lumina:connect?deviceId=abc",
            " lumina://connect?deviceId=abc",
        ] {
            XCTAssertNil(InvitationURL.accepted(raw), raw)
        }
        XCTAssertNil(InvitationURL.accepted(URL(string: "file:///tmp/lumina://connect?x")!))
    }
}

final class LuminaNavigatorTests: XCTestCase {
    private final class Route {}

    func testPushAndPop() throws {
        guard #available(iOS 26.0, *) else { throw XCTSkip("LuminaNavigator needs iOS 26") }
        let navigator = LuminaNavigator()
        let first = Route(), second = Route()
        navigator.push(first)
        navigator.push(second)
        XCTAssertEqual(navigator.path.count, 2)
        XCTAssertTrue(navigator.path[0].route === first)
        XCTAssertTrue(navigator.path[1].route === second)
        navigator.pop()
        XCTAssertEqual(navigator.path.count, 1)
        XCTAssertTrue(navigator.path[0].route === first)
    }

    func testPopOnEmptyStackIsNoOp() throws {
        guard #available(iOS 26.0, *) else { throw XCTSkip("LuminaNavigator needs iOS 26") }
        let navigator = LuminaNavigator()
        navigator.pop()
        XCTAssertTrue(navigator.path.isEmpty)
        navigator.push(Route())
        navigator.pop()
        navigator.pop()
        XCTAssertTrue(navigator.path.isEmpty)
    }

    func testSameRouteTwiceGivesDistinctPages() throws {
        guard #available(iOS 26.0, *) else { throw XCTSkip("LuminaNavigator needs iOS 26") }
        let navigator = LuminaNavigator()
        let route = Route()
        navigator.push(route)
        navigator.push(route)
        let pages = navigator.path
        XCTAssertEqual(pages.count, 2)
        XCTAssertTrue(pages[0].route === pages[1].route)
        XCTAssertNotEqual(pages[0], pages[1])
        XCTAssertNotEqual(pages[0].id, pages[1].id)
        XCTAssertEqual(Set(pages).count, 2)
        XCTAssertEqual(pages[0], pages[0])
    }

    func testStartsWithHomeChrome() throws {
        guard #available(iOS 26.0, *) else { throw XCTSkip("LuminaNavigator needs iOS 26") }
        let navigator = LuminaNavigator()
        XCTAssertTrue(navigator.path.isEmpty)
        XCTAssertFalse(navigator.immersive)
        XCTAssertFalse(navigator.showsReceivedFiles)
        XCTAssertFalse(navigator.showsInvitation)
        XCTAssertNil(navigator.accent)
        XCTAssertNil(navigator.dark)
    }
}
