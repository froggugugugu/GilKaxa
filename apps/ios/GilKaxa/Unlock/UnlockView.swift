import SwiftUI

/// T52: Face ID 解錠。失敗・キャンセル時は解錠しない。
struct UnlockView: View {
    @EnvironmentObject private var router: AppRouter

    var body: some View {
        VStack {
            PlaceholderScreen(title: "Unlock", note: "T52 が実装する(Face ID 解錠)")
            Button("解錠(仮)") { router.phase = .unlocked }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("unlock.unlock")
                .padding(Theme.Spacing.m)
        }
        .background(Theme.Palette.groupedBackground)
    }
}
