import AppKit
import PDFKit
import XCTest
@testable import GilKaxa

/// Mac の導入(T206): 接続 QR をファイルから読む・キットを保存する。値はすべて合成(実データ・Team ID を含まない)。
@MainActor
final class MacOnboardingTests: XCTestCase {
    private let payload = "gkx://connect?v=1&u=https%3A%2F%2Fgilkaxa.example.ts.net&fp=" + String(repeating: "ab", count: 32) + "&ak=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private var kit: KitSnapshot {
        KitSnapshot(
            printableText: "GilKaxa リカバリーキット(テスト用の合成の値)\n\nシークレットキー: TEST0-TEST0-TEST0\n復旧コード: TEST1-TEST1-TEST1",
            connectQrPayload: payload, secretKey: "TEST0-TEST0-TEST0", recoveryCode: "TEST1-TEST1-TEST1"
        )
    }
    private var files: [URL] = []

    override func tearDown() {
        for f in files { try? FileManager.default.removeItem(at: f) }
        files = []
        super.tearDown()
    }

    private func temp(_ ext: String) -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-mac-\(UUID().uuidString).\(ext)")
        files.append(url)
        return url
    }

    /// キットの PDF を一時ファイルに置く。`KitDocument.writePDF` は「ロック中は読めない」保護を付けるので、
    /// Mac の画面がロックされているあいだは作れない(無人のテストが落ちる)。ここでは保護なしで書く。
    private func kitPDFFile() throws -> URL {
        let url = temp("pdf")
        try KitDocument.pdfData(for: kit).write(to: url)
        return url
    }

    /// 合成のキットの PDF を作り、ファイルから読んだ QR が元の文字列と一致する。
    func testConnectQrIsReadBackFromTheKitPdfFile() throws {
        XCTAssertEqual(QRFileReader.payload(at: try kitPDFFile()), payload)
    }

    func testQrIsReadFromAnImageFile() throws {
        let image = try XCTUnwrap(QRCodeImage.make(from: payload, side: 280, scale: 2))
        let cg = try XCTUnwrap(image.platformCGImage)
        let png = try XCTUnwrap(NSBitmapImageRep(cgImage: cg).representation(using: .png, properties: [:]))
        let url = temp("png")
        try png.write(to: url)
        XCTAssertEqual(QRFileReader.payload(at: url), payload)
    }

    func testFilesWithoutQrGiveNothing() throws {
        let text = temp("txt")
        try Data("QR ではない".utf8).write(to: text)
        XCTAssertNil(QRFileReader.payload(at: text))
        XCTAssertNil(QRFileReader.payload(at: temp("pdf")), "無いファイル")
        // QR の無い PDF(本文だけ)
        let blank = KitSnapshot(printableText: "本文だけ", connectQrPayload: "", secretKey: "", recoveryCode: "")
        let pdf = temp("pdf")
        try KitDocument.pdfData(for: blank).write(to: pdf)
        XCTAssertNil(QRFileReader.payload(at: pdf))
    }

    /// キットの PDF は 1 ページで、本文の文字が入っている(印刷と保存はこの PDF を使う)。
    func testKitPdfHasOnePageWithTheText() throws {
        let document = try XCTUnwrap(PDFDocument(data: KitDocument.pdfData(for: kit)))
        XCTAssertEqual(document.pageCount, 1)
        XCTAssertTrue(document.string?.contains("TEST0-TEST0-TEST0") ?? false)
    }

    func testSavingWritesToTheChosenPlaceAndRemovesTheTemporaryFile() throws {
        let temporary = try kitPDFFile()
        let destination = temp("pdf")
        var suggested: String?
        XCTAssertTrue(KitPDFSaver.save(temporary: temporary) { suggested = $0; return destination })
        XCTAssertEqual(suggested, "GilKaxa-recovery-kit.pdf")
        XCTAssertFalse(FileManager.default.fileExists(atPath: temporary.path), "一時ファイルを残さない")
        XCTAssertEqual(QRFileReader.payload(at: destination), payload)
    }

    func testCancelledSaveReportsFalseAndRemovesTheTemporaryFile() throws {
        let temporary = try kitPDFFile()
        XCTAssertFalse(KitPDFSaver.save(temporary: temporary) { _ in nil })
        XCTAssertFalse(FileManager.default.fileExists(atPath: temporary.path))
    }
}
