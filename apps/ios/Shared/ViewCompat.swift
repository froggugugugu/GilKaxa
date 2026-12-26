import SwiftUI

// 本体(Mac)と Mac の自動入力拡張の両方に入る。iOS では何も定義しない(OS の修飾子をそのまま使う)。
#if os(macOS)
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
#endif
