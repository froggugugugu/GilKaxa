import SwiftUI

/// T53: 一覧と検索欄(タイトル・URL・ユーザー名)。
struct ItemListView: View {
    @EnvironmentObject private var router: AppRouter
    @State private var query = ""

    var body: some View {
        PlaceholderScreen(title: "ItemList", note: "T53 が実装する(一覧・検索)")
            .navigationTitle("アイテム")
            .searchable(text: $query, prompt: "タイトル・URL・ユーザー名")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("追加", systemImage: "plus") { router.push(.itemEdit(id: nil)) }
                        .accessibilityIdentifier("items.add")
                }
                // 管理者のみに表示する(T54 / T53 が実際の権限に結びつける)。骨格では常に隠す。
            }
    }
}
