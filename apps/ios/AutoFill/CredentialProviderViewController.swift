import AuthenticationServices
import SwiftUI

/// 自動入力拡張の入口(T104 / T111。ADR-018)。
///
/// 拡張は端末の DB を読むだけで書かない。解錠は生体だけで、呼ばれるたびに求める。通信しない。
/// 生体が通るまで候補も値も出さず、開けないときは「GilKaxa を開いて解錠してください」と案内する。
final class CredentialProviderViewController: ASCredentialProviderViewController {
    private let model = AutoFillViewModel(backend: KotlinAutoFillBackend())

    /// キーボードの「パスワード」から一覧を開いたとき。
    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        show(sites: serviceIdentifiers.map(\.identifier), recordId: nil)
    }

    /// QuickType バーの候補が選ばれたとき(画面なし)。生体を必ず求めるので、画面が要ると答える。
    override func provideCredentialWithoutUserInteraction(for credentialRequest: any ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    /// 上で「画面が要る」と答えた後に呼ばれる。生体が通ったら、選ばれた 1 件の値だけを返す。
    override func prepareInterfaceToProvideCredential(for credentialRequest: any ASCredentialRequest) {
        let identity = credentialRequest.credentialIdentity
        show(sites: [identity.serviceIdentifier.identifier], recordId: identity.recordIdentifier)
    }

    /// 設定アプリで GilKaxa を自動入力に選んだ直後に呼ばれる。
    override func prepareInterfaceForExtensionConfiguration() {
        embed(AutoFillConfiguredView { [weak self] in self?.extensionContext.completeExtensionConfigurationRequest() })
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        model.close() // 鍵をゼロ化する
    }

    private func show(sites: [String], recordId: String?) {
        embed(AutoFillRootView(
            model: model, sites: sites, recordId: recordId,
            onFill: { [weak self] value in self?.complete(value) },
            onCancel: { [weak self] in self?.cancel() }
        ))
    }

    private func complete(_ value: AutoFillValue) {
        model.close()
        extensionContext.completeRequest(withSelectedCredential: ASPasswordCredential(user: value.username, password: value.password))
    }

    private func cancel() {
        model.close()
        extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
    }

    private func embed<V: View>(_ root: V) {
        let host = UIHostingController(rootView: root)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
    }
}
