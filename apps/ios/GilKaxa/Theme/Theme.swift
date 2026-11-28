import SwiftUI

/// 見た目の基盤。色はシステムのセマンティックカラーか Asset Catalog の色だけを使う(ARCH §9.2 / §9.3)。
/// 色値(RGB・16 進)をコードに書かない。Light / Dark の両方は Asset Catalog 側で持つ。
enum Theme {
    enum Palette {
        static let background = Color(.systemBackground)
        static let groupedBackground = Color(.systemGroupedBackground)
        static let surface = Color(.secondarySystemGroupedBackground)
        static let primaryText = Color(.label)
        static let secondaryText = Color(.secondaryLabel)
        static let separator = Color(.separator)
        /// Asset Catalog の AccentColor(Light / Dark)。
        static let accent = Color.accentColor
        /// Asset Catalog の Danger(Light / Dark)。破壊的操作とエラー。
        static let danger = Color("Danger")
    }

    enum Spacing {
        static let xs: CGFloat = 4
        static let s: CGFloat = 8
        static let m: CGFloat = 16
        static let l: CGFloat = 24
    }
}

/// 空の画面(T51〜T54 が置き換える)。画面名と担当タスクを表示する。
struct PlaceholderScreen: View {
    let title: String
    let note: String

    var body: some View {
        VStack(spacing: Theme.Spacing.s) {
            Text(title).font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
            Text(note).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
        }
        .multilineTextAlignment(.center)
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.Palette.groupedBackground)
    }
}
