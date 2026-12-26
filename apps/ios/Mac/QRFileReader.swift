import AppKit
import PDFKit

/// 画像または PDF のファイルから QR の文字列を読む(Mac の導入。カメラが無い・使いたくないときの口)。
/// QR の検出は OS(CoreImage)が行い、読めた文字列の解析と検証は共通部が行う(ここでは中身を解釈しない)。
enum QRFileReader {
    /// 読む PDF のページ数の上限(キットは 1 ページ。大きなファイルで固まらないようにする)。
    static let maxPages = 10
    /// PDF のページを画像にするときの倍率(72 dpi の何倍か。QR の 1 マスが数ピクセルになるようにする)。
    static let pdfScale: CGFloat = 3

    /// ファイルの中で最初に見つかった QR の文字列。読めない・QR が無いときは nil。
    static func payload(at url: URL) -> String? {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard let data = try? Data(contentsOf: url, options: .mappedIfSafe) else { return nil }
        return payload(in: data)
    }

    static func payload(in data: Data) -> String? {
        if let document = PDFDocument(data: data) { return payload(in: document) }
        guard let image = NSImage(data: data) else { return nil }
        return nonEmpty(QRCodeImage.decode(image))
    }

    static func payload(in document: PDFDocument) -> String? {
        for index in 0..<min(document.pageCount, maxPages) {
            guard let page = document.page(at: index) else { continue }
            let bounds = page.bounds(for: .mediaBox)
            let size = NSSize(width: bounds.width * pdfScale, height: bounds.height * pdfScale)
            guard size.width > 0, size.height > 0, size.width * size.height <= 40_000_000 else { continue }
            if let text = nonEmpty(QRCodeImage.decode(page.thumbnail(of: size, for: .mediaBox))) { return text }
        }
        return nil
    }

    /// 中身が空の QR は「読めなかった」と同じに扱う。
    private static func nonEmpty(_ text: String?) -> String? {
        guard let text, !text.isEmpty else { return nil }
        return text
    }
}
