import CoreImage
import CoreImage.CIFilterBuiltins
import CoreGraphics

/// 招待 QR の画像(CoreImage)。中身は `MemberInvite.qr`。通信しない・保存しない。
enum QRCodeImage {
    /// [text] の QR を [side] ポイント四方(@[scale]x)で作る。誤り訂正は M。補間しない拡大で、にじませない。
    static func make(from text: String, side: CGFloat = 280, scale: CGFloat = PlatformDevice.screenScale) -> PlatformImage? {
        guard let data = text.data(using: .utf8) else { return nil }
        let filter = CIFilter.qrCodeGenerator()
        filter.message = data
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let pixels = side * scale
        let factor = max(1, floor(pixels / output.extent.width))
        let scaled = output.transformed(by: CGAffineTransform(scaleX: factor, y: factor))
        let context = CIContext(options: [.useSoftwareRenderer: false])
        guard let cg = context.createCGImage(scaled, from: scaled.extent) else { return nil }
        return PlatformImage.make(cgImage: cg, scale: scale)
    }

    /// テスト用: 画像から QR の文字列を読み戻す。
    static func decode(_ image: PlatformImage) -> String? {
        guard let cg = image.platformCGImage,
              let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
        else { return nil }
        return (detector.features(in: CIImage(cgImage: cg)).first as? CIQRCodeFeature)?.messageString
    }
}
