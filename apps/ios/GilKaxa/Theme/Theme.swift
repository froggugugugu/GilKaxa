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

    /// 保管庫の見分け(T123)。個人はアクセント色と人の印。共有は、持ち主が作成のときに選んだ色とアイコン(FR-021)を使い、
    /// 選んでいなければ保管庫ごとにシステムの色を 1 つ当てる(ID から決まり、端末をまたいで同じ)。
    /// 選べる ID の一覧は Kotlin(`VaultAppearance`)が持つ。ここは「ID → 色・アイコン・読み上げの名前」の対応だけを持ち、
    /// 対応を知らない ID は「指定なし」と同じに倒す。
    enum VaultStyle {
        /// 選べる見た目 1 つ(色かアイコン)の、画面での名前。
        struct Choice: Identifiable, Equatable {
            let id: String
            /// 読み上げと見本に出す名前(「赤」「家」など)。
            let name: String
        }

        private static let colorTable: [String: (color: Color, name: String)] = [
            "red": (.red, "赤"), "orange": (.orange, "オレンジ"), "yellow": (.yellow, "黄"), "green": (.green, "緑"),
            "teal": (.teal, "青緑"), "blue": (.blue, "青"), "indigo": (.indigo, "藍"), "purple": (.purple, "紫"),
            "pink": (.pink, "ピンク"), "brown": (.brown, "茶"),
        ]
        private static let iconTable: [String: (symbol: String, name: String)] = [
            "home": ("house.fill", "家"), "money": ("banknote.fill", "お金"), "shopping": ("cart.fill", "買い物"),
            "school": ("graduationcap.fill", "学校"), "work": ("briefcase.fill", "仕事"), "travel": ("airplane", "旅行"),
            "health": ("cross.case.fill", "健康"), "subscription": ("repeat.circle.fill", "定期の支払い"),
            "family": ("figure.2.and.child.holdinghands", "家族"), "key": ("key.fill", "鍵"),
        ]

        /// Kotlin の一覧のうち、画面が対応を持っているものだけ(順は Kotlin のまま)。
        static func colorChoices(from ids: [String]) -> [Choice] {
            ids.compactMap { id in colorTable[id].map { Choice(id: id, name: $0.name) } }
        }

        static func iconChoices(from ids: [String]) -> [Choice] {
            ids.compactMap { id in iconTable[id].map { Choice(id: id, name: $0.name) } }
        }

        /// 選んだ色(選んでいない・知らない ID は nil)。
        static func chosenColor(_ id: String?) -> Color? { id.flatMap { colorTable[$0]?.color } }
        /// 選んだアイコン(選んでいない・知らない ID は nil)。
        static func chosenSymbol(_ id: String?) -> String? { id.flatMap { iconTable[$0]?.symbol } }

        static let personalSymbol = "person.crop.circle.fill"
        static let sharedSymbol = "person.2.fill"
        /// 鍵の作り直し待ち
        static let rotationPending = "arrow.triangle.2.circlepath"
        private static let sharedTints: [Color] = [.teal, .indigo, .purple, .pink, .brown, .mint]

        /// 保管庫の印のアイコン。個人は人の印。共有は選んだアイコン、無ければ共有の印。
        static func symbol(isPersonal: Bool, icon: String?) -> String {
            if isPersonal { return personalSymbol }
            return chosenSymbol(icon) ?? sharedSymbol
        }

        /// 保管庫の印の色。個人はアクセント色。共有は選んだ色、無ければ保管庫 ID から決まる色。
        static func tint(vaultId: String, isPersonal: Bool, color: String?) -> Color {
            if isPersonal { return Palette.accent }
            if let chosen = chosenColor(color) { return chosen }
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
