import XCTest
@testable import GilKaxa

/// 「ウェブサイトを開く」で開いてよい URL(http / https だけ。他人が URL を入れられる共有の保管庫を考える)。
final class WebsiteLinkTests: XCTestCase {
    func testOpensHttpAndHttps() {
        XCTAssertEqual(WebsiteLink.url(from: "https://example.com/login")?.absoluteString, "https://example.com/login")
        XCTAssertEqual(WebsiteLink.url(from: "  http://example.com  ")?.absoluteString, "http://example.com")
        XCTAssertNotNil(WebsiteLink.url(from: "HTTPS://Example.com"), "スキームの大文字小文字は問わない")
    }

    func testAddsHttpsWhenSchemeIsMissing() {
        XCTAssertEqual(WebsiteLink.url(from: "example.com")?.absoluteString, "https://example.com")
        XCTAssertEqual(WebsiteLink.url(from: "www.example.co.jp/account")?.absoluteString, "https://www.example.co.jp/account")
    }

    func testRejectsOtherSchemesAndTricks() {
        for raw in [
            "", "   ", "javascript:alert(1)", "JavaScript://example.com/%0Aalert(1)", "file:///etc/passwd", "mailto:a@example.com",
            "tel:0123", "gkx://connect?v=1", "ftp://example.com", "data:text/html,x", "sms:1",
            "https://bank.example@evil.example", "https://user:pass@example.com", // 行き先の取り違え
            "https://", "https:///path", "example", "exa mple.com", "https://exa mple.com",
        ] {
            XCTAssertNil(WebsiteLink.url(from: raw), raw)
        }
    }

    /// 詳細画面がボタンを出すのは、ログインで開いてよい URL があるときだけ。
    @MainActor
    func testDetailOffersLinkOnlyForLoginWithUsableUrl() {
        let g = InMemoryItemsGateway(memberId: "me")
        let cases: [(ItemDraft, String?)] = [
            (.login(name: "a", username: "u", password: "p", url: "example.com/login"), "https://example.com/login"),
            (.login(name: "b", username: "u", password: "p"), nil),
            (.login(name: "c", username: "u", password: "p", url: "javascript:alert(1)"), nil),
            (.secureNote(name: "d", body: "https://example.com"), nil),
        ]
        for (draft, expected) in cases {
            let m = ItemDetailViewModel(itemId: g.seed(draft), gateway: g, copier: SpyCopier()); m.reload()
            XCTAssertEqual(m.websiteURL?.absoluteString, expected, draft.name)
        }
    }
}
