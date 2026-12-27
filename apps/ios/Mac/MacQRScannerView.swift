import AVFoundation
import AppKit
import SwiftUI
import UniformTypeIdentifiers

/// Mac の QR の読み取り口(iOS の `QRScannerView` と同じ引数)。
/// 画像 / PDF のファイル(選ぶ・ドロップする)か、カメラで読む。カメラは「カメラで読む」を押したときにだけ使う(開いただけでは許可を求めない)。
/// 読めた文字列はそのまま [onCode] に渡す(解析と検証は共通部)。
struct QRScannerView: View {
    var isPaused: Bool
    var onStatus: (CameraStatus) -> Void
    var onCode: (String) -> Void

    @State private var pickingFile = false
    @State private var usingCamera = false
    @State private var cameraProblem: String?
    @State private var fileProblem = false
    @State private var isDropTargeted = false

    var body: some View {
        Group {
            if usingCamera {
                ZStack(alignment: .topTrailing) {
                    MacCameraQRView(isPaused: isPaused, onProblem: { problem in
                        cameraProblem = problem
                        usingCamera = false
                    }, onCode: onCode)
                    Button("カメラを止める") { usingCamera = false }
                        .padding(Theme.Spacing.s)
                        .accessibilityIdentifier("qr.mac.stopCamera")
                }
            } else {
                chooser
            }
        }
        .onAppear { onStatus(.running) }
        .fileImporter(isPresented: $pickingFile, allowedContentTypes: [.image, .pdf]) { result in
            if case .success(let url) = result { read(url) }
        }
        .dropDestination(for: URL.self) { urls, _ in
            guard let url = urls.first else { return false }
            read(url)
            return true
        } isTargeted: { isDropTargeted = $0 }
    }

    private var chooser: some View {
        VStack(spacing: Theme.Spacing.m) {
            Image(systemName: "qrcode.viewfinder").font(.largeTitle).foregroundStyle(Theme.Palette.secondaryText).accessibilityHidden(true)
            Text("QR の画像か PDF をここにドロップするか、ファイルを選んでください。")
                .font(.subheadline).foregroundStyle(Theme.Palette.primaryText).multilineTextAlignment(.center)
            HStack(spacing: Theme.Spacing.m) {
                Button("ファイルを選ぶ…") { fileProblem = false; pickingFile = true }
                    .accessibilityIdentifier("qr.mac.chooseFile")
                Button("カメラで読む") { fileProblem = false; cameraProblem = nil; usingCamera = true }
                    .accessibilityIdentifier("qr.mac.useCamera")
            }
            .disabled(isPaused)
            if fileProblem {
                Text("このファイルから QR を読み取れませんでした。QR 全体が写っている画像か PDF を選んでください。")
                    .font(.footnote).foregroundStyle(Theme.Palette.danger).multilineTextAlignment(.center)
                    .accessibilityIdentifier("qr.mac.fileProblem")
            }
            if let cameraProblem {
                Text(cameraProblem).font(.footnote).foregroundStyle(Theme.Palette.danger).multilineTextAlignment(.center)
                    .accessibilityIdentifier("qr.mac.cameraProblem")
            }
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(isDropTargeted ? Theme.Palette.surface : Color.clear)
    }

    private func read(_ url: URL) {
        guard !isPaused else { return }
        if let text = QRFileReader.payload(at: url) {
            fileProblem = false
            onCode(text)
        } else {
            fileProblem = true
        }
    }
}

/// カメラの映像から QR を読む(AVFoundation。検出は OS)。
private struct MacCameraQRView: NSViewRepresentable {
    var isPaused: Bool
    var onProblem: (String) -> Void
    var onCode: (String) -> Void

    func makeNSView(context: Context) -> MacCameraQRNSView {
        let view = MacCameraQRNSView()
        view.onProblem = onProblem
        view.onCode = onCode
        view.start()
        return view
    }

    func updateNSView(_ view: MacCameraQRNSView, context: Context) {
        view.onProblem = onProblem
        view.onCode = onCode
        view.paused = isPaused
    }

    static func dismantleNSView(_ view: MacCameraQRNSView, coordinator: ()) { view.stop() }
}

final class MacCameraQRNSView: NSView, AVCaptureMetadataOutputObjectsDelegate {
    var onProblem: (String) -> Void = { _ in }
    var onCode: (String) -> Void = { _ in }
    var paused = false

    private let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "app.gilkaxa.qr-scanner")
    private var preview: AVCaptureVideoPreviewLayer?
    private var configured = false

    func start() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized: configure()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] ok in
                DispatchQueue.main.async { ok ? self?.configure() : self?.denied() }
            }
        default: denied()
        }
    }

    private func denied() {
        onProblem("カメラの使用が許可されていません。システム設定の「プライバシーとセキュリティ」>「カメラ」で GilKaxa を許可するか、ファイルから読んでください。")
    }

    private func configure() {
        guard !configured else { return }
        let output = AVCaptureMetadataOutput()
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input), session.canAddOutput(output) else {
            onProblem("この Mac ではカメラを使えません。ファイルから読んでください。")
            return
        }
        session.addInput(input)
        session.addOutput(output)
        guard output.availableMetadataObjectTypes.contains(.qr) else {
            onProblem("この Mac ではカメラを使えません。ファイルから読んでください。")
            return
        }
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        wantsLayer = true
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = bounds
        layer.autoresizingMask = [.layerWidthSizable, .layerHeightSizable]
        self.layer?.addSublayer(layer)
        preview = layer
        configured = true
        queue.async { [session] in session.startRunning() }
    }

    func stop() {
        queue.async { [session] in if session.isRunning { session.stopRunning() } }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !paused,
              let code = objects.compactMap({ ($0 as? AVMetadataMachineReadableCodeObject)?.stringValue }).first else { return }
        onCode(code)
    }
}
