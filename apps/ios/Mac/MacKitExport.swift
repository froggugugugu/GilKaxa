import AppKit
import PDFKit
import SwiftUI
import UniformTypeIdentifiers

/// Mac のリカバリーキットの印刷(AppKit)。中身は iOS と同じ PDF(`KitDocument.pdfData`)。
enum KitPrinter {
    /// 印刷のダイアログを出す。印刷された(取り消されなかった)ときだけ `completion(true)`。
    @MainActor
    static func present(_ kit: KitSnapshot, completion: @escaping (Bool) -> Void) {
        guard let document = PDFDocument(data: KitDocument.pdfData(for: kit)),
              let operation = document.printOperation(for: NSPrintInfo.shared, scalingMode: .pageScaleToFit, autoRotate: false) else {
            completion(false)
            return
        }
        operation.jobTitle = "GilKaxa リカバリーキット"
        if let window = NSApp.keyWindow ?? NSApp.mainWindow {
            let receiver = PrintResult(completion)
            operation.runModal(for: window, delegate: receiver, didRun: #selector(PrintResult.printOperationDidRun(_:success:contextInfo:)), contextInfo: Unmanaged.passRetained(receiver).toOpaque())
        } else {
            completion(operation.run())
        }
    }

    /// 印刷のダイアログの結果を受ける(AppKit はセレクタで知らせる)。
    private final class PrintResult: NSObject {
        let completion: (Bool) -> Void
        init(_ completion: @escaping (Bool) -> Void) { self.completion = completion }

        @objc func printOperationDidRun(_ operation: NSPrintOperation, success: Bool, contextInfo: UnsafeMutableRawPointer?) {
            if let contextInfo { Unmanaged<PrintResult>.fromOpaque(contextInfo).release() }
            completion(success)
        }
    }
}

/// Mac のキットの PDF の保存。保存先は利用者が保存のダイアログで選ぶ。一時ファイルは結果にかかわらず消す。
struct KitPDFExporter: View {
    let url: URL
    let onFinish: (Bool) -> Void

    var body: some View {
        ProgressView()
            .padding(Theme.Spacing.l)
            .onAppear {
                let saved = KitPDFSaver.save(temporary: url) { suggested in
                    let panel = NSSavePanel()
                    panel.allowedContentTypes = [.pdf]
                    panel.nameFieldStringValue = suggested
                    panel.canCreateDirectories = true
                    return panel.runModal() == .OK ? panel.url : nil
                }
                onFinish(saved)
            }
    }
}

enum KitPDFSaver {
    static let suggestedName = "GilKaxa-recovery-kit.pdf"

    /// [chooseDestination] が返した場所へ一時ファイルの中身を書く。書けたら true。一時ファイルは必ず消す。
    static func save(temporary: URL, chooseDestination: (String) -> URL?) -> Bool {
        defer { try? FileManager.default.removeItem(at: temporary) }
        guard let destination = chooseDestination(suggestedName), let data = try? Data(contentsOf: temporary) else { return false }
        do {
            try data.write(to: destination, options: .atomic)
            return true
        } catch {
            return false
        }
    }
}
