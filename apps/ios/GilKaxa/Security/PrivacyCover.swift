import SwiftUI

/// バックグラウンドへ移るとき(App Switcher のスナップショット)に中身を隠す覆い。
struct PrivacyCoverView: View {
    var body: some View {
        ZStack {
            Theme.Palette.background.ignoresSafeArea()
            VStack(spacing: Theme.Spacing.m) {
                Image(systemName: "lock.fill")
                    .font(.system(size: 44))
                    .foregroundStyle(Theme.Palette.secondaryText)
                Text("GilKaxa")
                    .font(.title2.bold())
                    .foregroundStyle(Theme.Palette.primaryText)
            }
            .accessibilityHidden(true)
        }
        .accessibilityIdentifier("security.cover")
    }
}

extension View {
    /// [isCovered] が true の間、画面全体を覆う。非アクティブになった時点(スナップショットより前)で出す。
    func privacyCover(isCovered: Bool) -> some View {
        overlay {
            if isCovered { PrivacyCoverView().transition(.identity) }
        }
    }
}
