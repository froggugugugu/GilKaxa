import AuthenticationServices
import SwiftUI

/// 自動入力拡張の入口(足場。T104)。
///
/// 方針(ADR-018): 拡張は端末の DB を読むだけで書かない。解錠は生体だけ。通信しない。
/// この段階では候補を出さず、どの入口でも「GilKaxa を開いて解錠してください」と案内して取り消す。
/// 候補の一覧と入力は T109〜T111 で入れる。
final class CredentialProviderViewController: ASCredentialProviderViewController {
    /// キーボードの「パスワード」から一覧を開いたとき。
    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        showNotReady()
    }

    /// QuickType バーの候補が選ばれたとき(画面なし)。まだ値を返せないので、画面が要ると答える。
    override func provideCredentialWithoutUserInteraction(for credentialRequest: any ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    /// 上で「画面が要る」と答えた後に呼ばれる。
    override func prepareInterfaceToProvideCredential(for credentialRequest: any ASCredentialRequest) {
        showNotReady()
    }

    /// 設定アプリで GilKaxa を自動入力に選んだ直後に呼ばれる。
    override func prepareInterfaceForExtensionConfiguration() {
        showNotReady()
    }

    private func showNotReady() {
        let host = UIHostingController(rootView: NotReadyView { [weak self] in
            self?.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
        })
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
    }
}

/// 候補を出せないときの案内。色はシステムの意味のある色だけを使う(本体の Theme は拡張から見えない)。
struct NotReadyView: View {
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                Image(systemName: "lock.fill")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
                Text("GilKaxa を開いて解錠してください")
                    .font(.headline)
                    .multilineTextAlignment(.center)
                Text("自動入力の準備ができていません。GilKaxa のアプリを開いて解錠してから、もう一度お試しください。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .navigationTitle("GilKaxa")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("閉じる", action: onClose).accessibilityIdentifier("autofill.close")
                }
            }
        }
    }
}
