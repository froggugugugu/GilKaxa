import SwiftUI

// iOS と macOS で名前の違う型と、iOS にしか無い修飾子の橋渡し(ADR-021)。
// 画面のコードは iOS の書き方のまま両方でコンパイルできるようにし、OS で分ける箇所をここへ寄せる。

#if canImport(UIKit)
import UIKit

/// 画像の型(iOS は UIImage、macOS は NSImage)。
typealias PlatformImage = UIImage

extension Image {
    init(platformImage: PlatformImage) { self.init(uiImage: platformImage) }
}

extension PlatformImage {
    /// CoreGraphics の画像から作る([scale] 倍の解像度として扱う)。
    static func make(cgImage: CGImage, scale: CGFloat = 1) -> PlatformImage {
        UIImage(cgImage: cgImage, scale: scale, orientation: .up)
    }

    var platformCGImage: CGImage? { cgImage }
}

enum PlatformDevice {
    /// 端末の名前の初期値(登録のときに利用者が直せる)。
    static var name: String { UIDevice.current.name }
    /// 画面の倍率(QR の画像の解像度に使う)。
    static var screenScale: CGFloat { UIScreen.main.scale }
    /// カメラの許可を直す設定の画面(iOS はアプリの設定)。
    static var cameraSettingsURL: String { UIApplication.openSettingsURLString }
}
#elseif canImport(AppKit)
import AppKit

typealias PlatformImage = NSImage

extension Image {
    init(platformImage: PlatformImage) { self.init(nsImage: platformImage) }
}

extension PlatformImage {
    static func make(cgImage: CGImage, scale: CGFloat = 1) -> PlatformImage {
        NSImage(cgImage: cgImage, size: NSSize(width: CGFloat(cgImage.width) / scale, height: CGFloat(cgImage.height) / scale))
    }

    var platformCGImage: CGImage? { cgImage(forProposedRect: nil, context: nil, hints: nil) }
}

enum PlatformDevice {
    static var name: String { Host.current().localizedName ?? "Mac" }
    /// Mac は Retina(2 倍)として作る(QR は補間なしで拡大するので、倍率が違っても読める)。
    static var screenScale: CGFloat { 2 }
    /// カメラの許可を直す設定の画面(macOS はシステム設定の「プライバシーとセキュリティ > カメラ」)。
    static var cameraSettingsURL: String { "x-apple.systempreferences:com.apple.preference.security?Privacy_Camera" }
}

// MARK: - iOS にしか無い修飾子(macOS では何もしないか、近いものに置き換える)

/// `navigationBarTitleDisplayMode` の引数(macOS にはナビゲーションバーの大小が無い)。
enum CompatTitleDisplayMode { case automatic, inline, large }

/// `textInputAutocapitalization` の引数(macOS のキーボードは自動で大文字にしない)。
enum CompatAutocapitalization { case never, words, sentences, characters }

/// `keyboardType` の引数(macOS にソフトウェアキーボードは無い)。
enum CompatKeyboardType { case `default`, asciiCapable, numbersAndPunctuation, numberPad, emailAddress }

extension View {
    func navigationBarTitleDisplayMode(_ mode: CompatTitleDisplayMode) -> some View { self }
    func textInputAutocapitalization(_ mode: CompatAutocapitalization?) -> some View { self }
    func keyboardType(_ type: CompatKeyboardType) -> some View { self }

    /// macOS に全画面の覆いは無いので、シートで出す。
    func fullScreenCover<Item: Identifiable, Content: View>(
        item: Binding<Item?>, onDismiss: (() -> Void)? = nil, @ViewBuilder content: @escaping (Item) -> Content
    ) -> some View {
        sheet(item: item, onDismiss: onDismiss, content: content)
    }

    func fullScreenCover<Content: View>(
        isPresented: Binding<Bool>, onDismiss: (() -> Void)? = nil, @ViewBuilder content: @escaping () -> Content
    ) -> some View {
        sheet(isPresented: isPresented, onDismiss: onDismiss, content: content)
    }
}

extension ToolbarItemPlacement {
    /// iOS の右上 = macOS の主な操作の位置。
    static var topBarTrailing: ToolbarItemPlacement { .primaryAction }
    /// iOS の左上 = macOS のナビゲーションの位置。
    static var topBarLeading: ToolbarItemPlacement { .navigation }
}
#endif

extension SearchFieldPlacement {
    /// 一覧の検索欄の位置。iOS はタイトルの下に常に出す(iOS 26 の既定の「画面下に浮かぶ検索」は、下端の同期の帯と重なって押せない)。
    /// macOS はツールバー(既定)。
    static var itemListSearch: SearchFieldPlacement {
        #if os(iOS)
        .navigationBarDrawer(displayMode: .always)
        #else
        .automatic
        #endif
    }
}

extension View {
    /// シートの大きさ。macOS のシートは中身の大きさになり、Form や List だけだと小さすぎるので下限を付ける。iOS では何もしない。
    @ViewBuilder func macSheetSize() -> some View {
        #if os(macOS)
        frame(minWidth: 480, idealWidth: 520, minHeight: 480, idealHeight: 560)
        #else
        self
        #endif
    }
}
