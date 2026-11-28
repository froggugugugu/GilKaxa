import SwiftUI

/// この端末の鍵が見つからないときの案内(Keychain の消去・別の端末への復元など)。この端末では解錠できない。
/// 回復キットで新しい端末として登録し直す(FR-014)。データの上書きを伴うので、この画面から自動では進めない。
struct DeviceKeyMissingView: View {
    var body: some View {
        ScrollView {
            VStack(spacing: Theme.Spacing.l) {
                Image(systemName: "key.slash")
                    .font(.system(size: 44))
                    .foregroundStyle(Theme.Palette.danger)
                    .accessibilityHidden(true)
                Text("この端末の鍵が見つかりません")
                    .font(.title2.bold())
                    .foregroundStyle(Theme.Palette.primaryText)
                    .multilineTextAlignment(.center)
                VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                    Text("端末の初期化や別の端末からの復元などで、この端末に保存していた鍵が失われた可能性があります。この端末では解錠できません。")
                    Text("回復キット(接続情報の QR)・シークレットキー・マスターパスワードを用意して、この端末を新しい端末として登録し直してください。")
                    Text("キットが見当たらない場合は、家族の管理者に相談してください。")
                }
                .font(.body)
                .foregroundStyle(Theme.Palette.secondaryText)
            }
            .padding(Theme.Spacing.m)
            .frame(maxWidth: 480)
            .frame(maxWidth: .infinity)
        }
        .background(Theme.Palette.groupedBackground)
        .accessibilityIdentifier("unlock.deviceKeyMissing")
    }
}
