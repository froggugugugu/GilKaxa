import SwiftUI

/// T53: 同期状態(同期済み / オフライン)の常時表示バー。MainView の下部に常に出る(FR-007)。
struct SyncStatusBar: View {
    var body: some View {
        Text("同期状態(T53)")
            .font(.caption)
            .foregroundStyle(Theme.Palette.secondaryText)
            .frame(maxWidth: .infinity)
            .padding(.vertical, Theme.Spacing.xs)
            .background(.bar)
            .accessibilityIdentifier("sync.bar")
    }
}

/// T53: バーから開く詳細(「サーバーの更新が必要」の表示など。FR-013)。
struct SyncStatusDetailView: View {
    var body: some View {
        PlaceholderScreen(title: "SyncStatus", note: "T53 が実装する").navigationTitle("同期")
    }
}
