import SwiftUI

/// T53: 閲覧(誰がいつ更新したかを表示する。FR-006)。
struct ItemDetailView: View {
    let itemId: String

    var body: some View {
        PlaceholderScreen(title: "ItemDetail", note: "T53 が実装する(id: \(itemId))")
            .navigationTitle("詳細")
    }
}
