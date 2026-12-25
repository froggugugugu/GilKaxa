import CoreImage.CIFilterBuiltins
import SwiftUI
#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

/// リカバリーキットの印刷・PDF。キットは写真やクラウドに保存しない(ARCH 付録 D の T-13)ので、
/// PDF は一時ファイル(端末の保護あり)として作り、ファイル App への書き出し(`UIDocumentPicker`)が済んだら消す。
enum KitDocument {
    static func qrImage(_ payload: String) -> PlatformImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(payload.utf8)
        filter.correctionLevel = "M"
        guard let out = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)),
              let cg = CIContext().createCGImage(out, from: out.extent) else { return nil }
        return PlatformImage.make(cgImage: cg)
    }

    /// A4 の 1 ページ。上に文面(`printableText`)、下に接続 QR(SK・復旧コードは QR に含めない)。
    static func pdfData(for kit: KitSnapshot) -> Data {
        let page = CGRect(x: 0, y: 0, width: 595, height: 842)
        #if canImport(UIKit)
        let renderer = UIGraphicsPDFRenderer(bounds: page)
        return renderer.pdfData { ctx in
            ctx.beginPage()
            let margin: CGFloat = 48
            let width = page.width - margin * 2
            let para = NSMutableParagraphStyle()
            para.lineSpacing = 4
            let attrs: [NSAttributedString.Key: Any] = [
                .font: UIFont.systemFont(ofSize: 11),
                .paragraphStyle: para,
            ]
            let text = kit.printableText as NSString
            let bounds = text.boundingRect(
                with: CGSize(width: width, height: .greatestFiniteMagnitude),
                options: [.usesLineFragmentOrigin], attributes: attrs, context: nil
            )
            text.draw(in: CGRect(x: margin, y: margin, width: width, height: ceil(bounds.height)), withAttributes: attrs)
            if let qr = qrImage(kit.connectQrPayload) {
                let y = margin + ceil(bounds.height) + 24
                qr.draw(in: CGRect(x: margin, y: y, width: 180, height: 180))
                ("サーバー接続 QR(新しい端末の登録・復旧で読み取ります)" as NSString)
                    .draw(in: CGRect(x: margin + 192, y: y, width: width - 192, height: 60), withAttributes: attrs)
            }
        }
        #else
        // macOS: CoreGraphics の PDF に、上を原点にした座標(iOS と同じ配置)で描く
        let data = NSMutableData()
        var box = page
        guard let consumer = CGDataConsumer(data: data), let ctx = CGContext(consumer: consumer, mediaBox: &box, nil) else { return Data() }
        ctx.beginPDFPage(nil)
        ctx.translateBy(x: 0, y: page.height)
        ctx.scaleBy(x: 1, y: -1)
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(cgContext: ctx, flipped: true)
        let margin: CGFloat = 48
        let width = page.width - margin * 2
        let para = NSMutableParagraphStyle()
        para.lineSpacing = 4
        let attrs: [NSAttributedString.Key: Any] = [
            .font: NSFont.systemFont(ofSize: 11),
            .paragraphStyle: para,
            .foregroundColor: NSColor.black,
        ]
        let text = kit.printableText as NSString
        let bounds = text.boundingRect(
            with: CGSize(width: width, height: .greatestFiniteMagnitude),
            options: [.usesLineFragmentOrigin], attributes: attrs
        )
        text.draw(in: CGRect(x: margin, y: margin, width: width, height: ceil(bounds.height)), withAttributes: attrs)
        if let qr = qrImage(kit.connectQrPayload) {
            let y = margin + ceil(bounds.height) + 24
            qr.draw(in: CGRect(x: margin, y: y, width: 180, height: 180), from: .zero, operation: .sourceOver, fraction: 1, respectFlipped: true, hints: [.interpolation: NSImageInterpolation.none.rawValue])
            ("サーバー接続 QR(新しい端末の登録・復旧で読み取ります)" as NSString)
                .draw(in: CGRect(x: margin + 192, y: y, width: width - 192, height: 60), withAttributes: attrs)
        }
        NSGraphicsContext.restoreGraphicsState()
        ctx.endPDFPage()
        ctx.closePDF()
        return data as Data
        #endif
    }

    static func writePDF(_ kit: KitSnapshot) throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("GilKaxa-recovery-kit-\(UUID().uuidString).pdf")
        try pdfData(for: kit).write(to: url, options: [.completeFileProtection, .atomic])
        return url
    }
}

#if canImport(UIKit)
enum KitPrinter {
    /// 印刷ダイアログを出す。完了(印刷された)ときだけ `completion(true)`。
    @MainActor
    static func present(_ kit: KitSnapshot, completion: @escaping (Bool) -> Void) {
        guard UIPrintInteractionController.isPrintingAvailable else { completion(false); return }
        let controller = UIPrintInteractionController.shared
        let info = UIPrintInfo(dictionary: nil)
        info.outputType = .general
        info.jobName = "GilKaxa リカバリーキット"
        controller.printInfo = info
        controller.printingItem = KitDocument.pdfData(for: kit)
        controller.present(animated: true) { _, completed, _ in completion(completed) }
    }
}

/// PDF をファイル App へ書き出す(コピーを渡す)。選び終えたら(取り消しでも)一時ファイルを消す。
struct KitPDFExporter: UIViewControllerRepresentable {
    let url: URL
    let onFinish: (Bool) -> Void

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let c = UIDocumentPickerViewController(forExporting: [url], asCopy: true)
        c.delegate = context.coordinator
        return c
    }

    func updateUIViewController(_ c: UIDocumentPickerViewController, context: Context) {}
    func makeCoordinator() -> Coordinator { Coordinator(url: url, onFinish: onFinish) }

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let url: URL
        let onFinish: (Bool) -> Void
        init(url: URL, onFinish: @escaping (Bool) -> Void) { self.url = url; self.onFinish = onFinish }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            try? FileManager.default.removeItem(at: url)
            onFinish(true)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            try? FileManager.default.removeItem(at: url)
            onFinish(false)
        }
    }
}
#else
// macOS: 印刷と PDF の保存はまだ無い(どちらも「できなかった」を返す)。AppKit での印刷と保存は Mac の導入の作業で入れる。
enum KitPrinter {
    @MainActor
    static func present(_ kit: KitSnapshot, completion: @escaping (Bool) -> Void) { completion(false) }
}

struct KitPDFExporter: View {
    let url: URL
    let onFinish: (Bool) -> Void

    var body: some View {
        Color.clear.onAppear {
            try? FileManager.default.removeItem(at: url)
            onFinish(false)
        }
    }
}
#endif
