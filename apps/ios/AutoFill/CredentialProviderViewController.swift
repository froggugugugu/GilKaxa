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

    /// サイトがパスキーでのサインインを求めているときに、一覧を開いたとき(FR-017)。そのサイトのパスキーとログインを並べる。
    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier], requestParameters: ASPasskeyCredentialRequestParameters) {
        let passkey = PasskeyRequest(
            relyingParty: requestParameters.relyingPartyIdentifier, clientDataHash: requestParameters.clientDataHash,
            allowedCredentialIds: requestParameters.allowedCredentials
        )
        show(sites: serviceIdentifiers.map(\.identifier), recordId: nil, passkey: passkey)
    }

    /// コードの欄で、キーボードの「パスワード」から一覧を開いたとき(iOS 18 以降。FR-016)。
    @available(iOS 18.0, *)
    override func prepareOneTimeCodeCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        show(sites: serviceIdentifiers.map(\.identifier), recordId: nil, kind: .oneTimeCode)
    }

    /// QuickType バーの候補が選ばれたとき(画面なし)。生体を必ず求めるので、画面が要ると答える。
    override func provideCredentialWithoutUserInteraction(for credentialRequest: any ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    /// 上で「画面が要る」と答えた後に呼ばれる。生体が通ったら、選ばれた 1 件の値だけを返す。
    override func prepareInterfaceToProvideCredential(for credentialRequest: any ASCredentialRequest) {
        // パスキーの候補が選ばれたとき(FR-017)。サイト(RP ID)は OS が渡した値をそのまま使う
        if credentialRequest.type == .passkeyAssertion {
            guard let request = credentialRequest as? ASPasskeyCredentialRequest,
                  let passkeyIdentity = request.credentialIdentity as? ASPasskeyCredentialIdentity
            else { return extensionContext.cancelRequest(withError: ASExtensionError(.failed)) }
            let passkey = PasskeyRequest(
                relyingParty: passkeyIdentity.relyingPartyIdentifier, clientDataHash: request.clientDataHash,
                allowedCredentialIds: [passkeyIdentity.credentialID]
            )
            return show(sites: [], recordId: passkeyIdentity.recordIdentifier, kind: .passkey, passkey: passkey)
        }
        let identity = credentialRequest.credentialIdentity
        var kind = AutoFillKind.password
        if #available(iOS 18.0, *), credentialRequest.type == .oneTimeCode { kind = .oneTimeCode }
        show(sites: [identity.serviceIdentifier.identifier], recordId: identity.recordIdentifier, kind: kind)
    }

    /// 設定アプリで GilKaxa を自動入力に選んだ直後に呼ばれる。
    override func prepareInterfaceForExtensionConfiguration() {
        embed(AutoFillConfiguredView { [weak self] in self?.extensionContext.completeExtensionConfigurationRequest() })
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        model.close() // 鍵をゼロ化する
    }

    private func show(sites: [String], recordId: String?, kind: AutoFillKind = .password, passkey: PasskeyRequest? = nil) {
        #if DEBUG
        SpikeS4.Recorder.shared.begin() // S-4 の計測(`SpikeS4.swift`)
        #endif
        embed(AutoFillRootView(
            model: model, sites: sites, recordId: recordId, kind: kind, passkey: passkey,
            onFill: { [weak self] value in self?.complete(value) },
            onCancel: { [weak self] in self?.cancel() }
        ))
    }

    private func complete(_ output: AutoFillOutput) {
        model.close()
        switch output {
        case .password(let value):
            extensionContext.completeRequest(withSelectedCredential: ASPasswordCredential(user: value.username, password: value.password))
        case .oneTimeCode(let code):
            // コードの欄の入口は iOS 18 以降にしか無いので、それより前でここへは来ない
            if #available(iOS 18.0, *) {
                extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: code))
            } else {
                extensionContext.cancelRequest(withError: ASExtensionError(.failed))
            }
        case .passkeyAssertion(let a):
            extensionContext.completeAssertionRequest(using: ASPasskeyAssertionCredential(
                userHandle: a.userHandle, relyingParty: a.relyingParty, signature: a.signature,
                clientDataHash: a.clientDataHash, authenticatorData: a.authenticatorData, credentialID: a.credentialId
            ), completionHandler: nil)
        }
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
