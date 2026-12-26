#if os(iOS)
import AVFoundation
#endif
import SwiftUI

enum CameraStatus: Equatable {
    case checking, running, denied, unavailable
}

/// QR の読み取り方の案内(iOS はカメラ、Mac は画像 / PDF のファイルかカメラ)。
enum QRScanWording {
    #if os(macOS)
    /// 「〜の QR」に続ける文。
    static let howTo = "の画像か PDF のファイルを選ぶか、カメラで読み取ってください。"
    #else
    static let howTo = "にカメラを向けてください。"
    #endif
}

#if os(iOS)
/// 招待 QR の読み取り(AVFoundation)。シミュレータなどカメラが無いときは `unavailable` を返す。
struct QRScannerView: UIViewControllerRepresentable {
    var isPaused: Bool
    var onStatus: (CameraStatus) -> Void
    var onCode: (String) -> Void

    func makeUIViewController(context: Context) -> ScannerController {
        let c = ScannerController()
        c.onStatus = onStatus
        c.onCode = onCode
        return c
    }

    func updateUIViewController(_ c: ScannerController, context: Context) {
        c.onStatus = onStatus
        c.onCode = onCode
        c.setPaused(isPaused)
    }
}

final class ScannerController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onStatus: (CameraStatus) -> Void = { _ in }
    var onCode: (String) -> Void = { _ in }

    private let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "app.gilkaxa.qr-scanner")
    private var preview: AVCaptureVideoPreviewLayer?
    private var configured = false
    private var paused = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .clear
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized: configure()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] ok in
                DispatchQueue.main.async { ok ? self?.configure() : self?.onStatus(.denied) }
            }
        default: onStatus(.denied)
        }
    }

    private func configure() {
        guard !configured else { return }
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else {
            onStatus(.unavailable)
            return
        }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else { onStatus(.unavailable); return }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        preview = layer
        configured = true
        onStatus(.running)
        queue.async { [session] in session.startRunning() }
    }

    func setPaused(_ p: Bool) { paused = p }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.frame = view.bounds
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        queue.async { [session] in if session.isRunning { session.stopRunning() } }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !paused,
              let code = objects.compactMap({ ($0 as? AVMetadataMachineReadableCodeObject)?.stringValue }).first else { return }
        onCode(code)
    }
}
#endif
// macOS の `QRScannerView` は `apps/ios/Mac/MacQRScannerView.swift`(画像 / PDF のファイル、またはカメラ)。
