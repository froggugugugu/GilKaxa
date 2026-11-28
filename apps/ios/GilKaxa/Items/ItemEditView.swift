import SwiftUI

/// T53: 作成・編集。`itemId == nil` は新規。
struct ItemEditView: View {
    let itemId: String?

    var body: some View {
        PlaceholderScreen(title: "ItemEdit", note: "T53 が実装する(\(itemId == nil ? "新規" : "編集"))")
            .navigationTitle(itemId == nil ? "新規" : "編集")
    }
}
