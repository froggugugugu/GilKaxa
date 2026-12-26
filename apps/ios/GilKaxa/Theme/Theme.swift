import SwiftUI

/// 見た目の基盤。色はシステムのセマンティックカラーか Asset Catalog の色だけを使う(ARCH §9.2 / §9.3)。
/// 色値(RGB・16 進)をコードに書かない。Light / Dark の両方は Asset Catalog 側で持つ。
enum Theme {
    enum Palette {
        #if os(macOS)
        // macOS のセマンティックカラー(ADR-021)。iOS と同じ役割のものを当てる
        static let background = Color(nsColor: .windowBackgroundColor)
        static let groupedBackground = Color(nsColor: .windowBackgroundColor)
        static let surface = Color(nsColor: .controlBackgroundColor)
        static let primaryText = Color(nsColor: .labelColor)
        static let secondaryText = Color(nsColor: .secondaryLabelColor)
        static let separator = Color(nsColor: .separatorColor)
        #else
        static let background = Color(.systemBackground)
        static let groupedBackground = Color(.systemGroupedBackground)
        static let surface = Color(.secondarySystemGroupedBackground)
        static let primaryText = Color(.label)
        static let secondaryText = Color(.secondaryLabel)
        static let separator = Color(.separator)
        #endif
        /// Asset Catalog の AccentColor(Light / Dark)。
        static let accent = Color.accentColor
        /// Asset Catalog の Danger(Light / Dark)。破壊的操作とエラー。
        static let danger = Color("Danger")
        /// 注意(確認が必要・開けない版など)。システムのオレンジ。
        #if os(macOS)
        static let warning = Color(nsColor: .systemOrange)
        #else
        static let warning = Color(.systemOrange)
        #endif
        /// 成功(同期済みなど)。システムの緑。
        #if os(macOS)
        static let success = Color(nsColor: .systemGreen)
        #else
        static let success = Color(.systemGreen)
        #endif
        /// QR の地(読み取りのため、ダーク表示でも白)。
        static let qrBackground = Color.white
    }

    /// アイコンの標準(HIG 点検 2026-11-29。標準は `docs/ui-glossary.md`)。
    enum Symbol {
        /// 操作の失敗・入力エラー・開けない
        static let failure = "exclamationmark.triangle.fill"
        /// セキュリティの警告(改ざん・すり替えの疑い)
        static let securityWarning = "exclamationmark.shield.fill"
        /// 操作の完了
        static let done = "checkmark.circle.fill"
        /// 検証・承認の完了
        static let verified = "checkmark.seal.fill"
        /// 端末の無効化
        static let deviceRevoked = "iphone.slash"
        /// メンバーの無効化
        static let memberDisabled = "person.fill.xmark"
        /// 再読み込み・再送
        static let reload = "arrow.clockwise"
        /// 「保管庫を管理」(iOS のメニューと Mac の左のペインで同じ)。
        static let manageVaults = "square.stack.3d.up"
        /// ログインのウェブサイトを Safari で開く。
        static let openWebsite = "safari"
    }

    /// 保管庫の見分け(T123)。個人はアクセント色、共有は保管庫ごとにシステムの色を 1 つ当てる(ID から決まり、端末をまたいで同じ)。
    enum VaultStyle {
        static let personalSymbol = "person.crop.circle.fill"
        static let sharedSymbol = "person.2.fill"
        /// 鍵の作り直し待ち
        static let rotationPending = "arrow.triangle.2.circlepath"
        private static let sharedTints: [Color] = [.teal, .indigo, .purple, .pink, .brown, .mint]

        static func symbol(isPersonal: Bool) -> String { isPersonal ? personalSymbol : sharedSymbol }

        static func tint(vaultId: String, isPersonal: Bool) -> Color {
            if isPersonal { return Palette.accent }
            let sum = vaultId.unicodeScalars.reduce(0) { ($0 &+ Int($1.value)) % 9973 }
            return sharedTints[sum % sharedTints.count]
        }

        /// メンバーの顔(頭文字)の地の色。
        static func memberTint(memberId: String) -> Color {
            let sum = memberId.unicodeScalars.reduce(0) { ($0 &+ Int($1.value)) % 9973 }
            return sharedTints[sum % sharedTints.count]
        }
    }

    enum Spacing {
        static let xs: CGFloat = 4
        static let s: CGFloat = 8
        static let m: CGFloat = 16
        static let l: CGFloat = 24
    }
}

/// 画面の上部の大きなアイコン。Dynamic Type に合わせて大きくなる(基準 44pt)。読み上げない。
struct HeroIcon: View {
    let systemName: String
    var color: Color = Theme.Palette.accent
    @ScaledMetric(relativeTo: .largeTitle) private var size: CGFloat = 44

    var body: some View {
        Image(systemName: systemName)
            .font(.system(size: size))
            .foregroundStyle(color)
            .accessibilityHidden(true)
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
