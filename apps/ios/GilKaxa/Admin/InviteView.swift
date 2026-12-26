import SwiftUI

/// 招待 QR の表示。QR の中身は `MemberInvite.qr`(接続先・招待トークン・管理者の署名公開鍵)。有効期限も出す。
struct InviteView: View {
    @ObservedObject var model: AdminViewModel

    var body: some View {
        ScrollView {
            VStack(spacing: Theme.Spacing.m) {
                if let invite = model.invite {
                    QRCard(text: invite.qr)
                    VStack(spacing: Theme.Spacing.xs) {
                        Text("有効期限").font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                        Text(invite.expiresAt.formatted(date: .abbreviated, time: .shortened))
                            .font(.headline)
                            .accessibilityIdentifier(AdminID.inviteExpiry)
                    }
                    Text("招待を受ける本人の iPhone の GilKaxa で、この QR を読み取ってもらいます。他の人には見せないでください。読み取り後は、本人と「承認」の画面で指紋を確かめます。")
                        .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                } else {
                    HeroIcon(systemName: "qrcode", color: Theme.Palette.secondaryText)
                    Text("家族に新しいメンバーとして参加してもらうための QR を作ります。作った QR には有効期限があります。")
                        .font(.body).multilineTextAlignment(.center)
                }
                if let e = model.inviteError {
                    Label(e.message, systemImage: Theme.Symbol.failure)
                        .foregroundStyle(Theme.Palette.danger)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier(AdminID.inviteError)
                }
                Button {
                    Task { await model.createInvite() }
                } label: {
                    if model.inviteBusy { ProgressView() } else { Text(model.invite == nil ? "招待 QR を作る" : "作り直す") }
                }
                .accessibilityLabel(model.invite == nil ? "招待 QR を作る" : "作り直す")
                .buttonStyle(.borderedProminent)
                .disabled(model.inviteBusy)
                .accessibilityIdentifier(AdminID.inviteCreate)
            }
            .padding(Theme.Spacing.m)
        }
        .background(Theme.Palette.groupedBackground)
        .navigationTitle("メンバーを招待")
        .navigationBarTitleDisplayMode(.inline)
        .onDisappear { model.clearInvite() }
    }
}

/// QR 画像。ダークモードでも読み取れるよう、白地に黒で出す(QR は白い余白が要る)。
private struct QRCard: View {
    let text: String

    var body: some View {
        Group {
            if let image = QRCodeImage.make(from: text) {
                Image(platformImage: image).interpolation(.none).resizable().scaledToFit()
                    .accessibilityLabel("招待の QR コード")
            } else {
                Text("QR を作れませんでした").foregroundStyle(Theme.Palette.danger)
            }
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: 320)
        .background(Theme.Palette.qrBackground, in: RoundedRectangle(cornerRadius: 12))
        .accessibilityIdentifier(AdminID.inviteQR)
    }
}
