import SwiftUI

/// T51: QR 読み取り → パスワード → キット保存 → 管理者承認待ち。サーバー URL の手入力欄は作らない(QR だけ)。
struct OnboardingView: View {
    @EnvironmentObject private var router: AppRouter

    var body: some View {
        VStack {
            PlaceholderScreen(title: "Onboarding", note: "T51 が実装する(招待 QR → パスワード → キット保存)")
            Button("導入を完了(仮)") { router.phase = .locked }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("onboarding.finish")
                .padding(Theme.Spacing.m)
        }
        .background(Theme.Palette.groupedBackground)
    }
}
