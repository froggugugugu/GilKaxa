import AuthenticationServices
import SwiftUI
#if os(macOS)
import AppKit
#endif

/// 自動入力拡張の入口(T104 / T111。ADR-018)。
///
/// 拡張は端末の DB を読むだけで書かない。解錠は生体だけで、呼ばれるたびに求める。通信しない。
/// 生体が通るまで候補も値も出さず、開けないときは「GilKaxa を開いて解錠してください」と案内する。
/// iOS の拡張(`GilKaxaAutoFill`)と Mac の拡張(`GilKaxaMacAutoFill`。T209)で共用する。Mac には保存の入口が無い(SDK に無い)。
final class CredentialProviderViewController: ASCredentialProviderViewController {
    private let model = AutoFillViewModel(backend: KotlinAutoFillBackend())
    #if os(iOS)
    private let saveModel = SaveLoginViewModel(backend: KotlinAutoFillBackend())
    #endif

    #if os(macOS)
    /// Mac の拡張は nib を持たない。OS が出すパネルの中身の大きさをここで決める。
    override func loadView() {
        view = NSView(frame: NSRect(x: 0, y: 0, width: 440, height: 520))
        preferredContentSize = view.frame.size
    }
    #endif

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

    /// コードの欄で、キーボードの「パスワード」から一覧を開いたとき(iOS 18・macOS 15 以降。FR-016)。
    @available(iOS 18.0, macOS 15.0, *)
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
        if #available(iOS 18.0, macOS 15.0, *), credentialRequest.type == .oneTimeCode { kind = .oneTimeCode }
        show(sites: [identity.serviceIdentifier.identifier], recordId: identity.recordIdentifier, kind: kind)
    }

    /// サイトでパスキーを作るときに、保存先として GilKaxa が選ばれたとき(FR-017。Info.plist の `ProvidesPasskeys`)。
    /// 生体の後に保存の確認を出し、承認されたら鍵を作って受け渡し領域に置く(保管庫に入れるのは本体。ADR-018 (f))。
    /// 本人確認の希望が「不要」の依頼でも生体を通す(登録応答は本人確認済みを申告する)。
    override func prepareInterface(forPasskeyRegistration registrationRequest: any ASCredentialRequest) {
        guard let request = registrationRequest as? ASPasskeyCredentialRequest,
              let identity = request.credentialIdentity as? ASPasskeyCredentialIdentity
        else { return extensionContext.cancelRequest(withError: ASExtensionError(.failed)) }
        var excluded: [Data] = []
        if #available(iOS 18.0, macOS 15.0, *) { excluded = (request.excludedCredentials ?? []).map(\.credentialID) }
        let registration = PasskeyRegistrationRequest(
            relyingParty: identity.relyingPartyIdentifier, userName: identity.userName, userHandle: identity.userHandle,
            clientDataHash: request.clientDataHash, supportsES256: request.supportedAlgorithms.contains(.ES256),
            excludedCredentialIds: excluded
        )
        embed(PasskeyRegistrationView(
            model: model, request: registration,
            onDone: { [weak self] value in self?.complete(value) },
            onCancel: { [weak self] in self?.cancel() }
        ))
    }

    #if os(iOS)
    // MARK: ログインの保存(FR-047。iOS 26.2 以降。Info.plist の `SupportsSavePasswordCredentials`)。macOS の SDK には無い

    /// サイトやアプリでログインした後に、保存先として GilKaxa が呼ばれたとき(画面なし)。生体と確認を必ず通すので、画面が要ると答える。
    /// パスワードの生成(`generatedPasswordFilled`)は扱わない(生成の機能を宣言していない。利用者に聞けない入口なので保存しない)。
    @available(iOS 26.2, *)
    override func performWithoutUserInteractionIfPossible(savePasswordRequest: ASSavePasswordRequest) {
        let code: ASExtensionError.Code = savePasswordRequest.event == .generatedPasswordFilled ? .failed : .userInteractionRequired
        extensionContext.cancelRequest(withError: ASExtensionError(code))
    }

    /// 上で「画面が要る」と答えた後に呼ばれる。生体の後に、新規か更新かを Kotlin が決めた形で確認を出し、承認されたら受け渡し領域に置く
    ///(保管庫に入れるのは本体。ADR-018 改訂)。OS の候補ストアへは拡張から書かない(本体が取り込んだ後に預ける。パスキーと同じ)。
    @available(iOS 26.2, *)
    override func prepareInterface(for savePasswordRequest: ASSavePasswordRequest) {
        let service = savePasswordRequest.serviceIdentifier
        let kind: SaveLoginServiceKind
        switch service.type {
        case .domain: kind = .domain
        case .URL: kind = .url
        case .app: kind = .app
        @unknown default: return extensionContext.cancelRequest(withError: ASExtensionError(.failed))
        }
        let request = SaveLoginRequestModel(
            service: kind, identifier: service.identifier, displayName: savePasswordRequest.title ?? service.displayName ?? "",
            username: savePasswordRequest.credential.user, password: savePasswordRequest.credential.password
        )
        embed(SaveLoginView(
            model: saveModel, request: request,
            onSaved: { [weak self] in
                self?.saveModel.close()
                self?.extensionContext.completeSavePasswordRequest(completionHandler: nil)
            },
            onCancel: { [weak self] in
                let failed = self?.saveModel.state == .failed || self?.saveModel.state == .invalid
                self?.saveModel.close()
                self?.extensionContext.cancelRequest(withError: ASExtensionError(failed ? .failed : .userCanceled))
            }
        ))
    }

    #endif

    /// 設定アプリで GilKaxa を自動入力に選んだ直後に呼ばれる。
    override func prepareInterfaceForExtensionConfiguration() {
        embed(AutoFillConfiguredView { [weak self] in self?.extensionContext.completeExtensionConfigurationRequest() })
    }

    #if os(macOS)
    override func viewDidDisappear() {
        super.viewDidDisappear()
        model.close() // 鍵をゼロ化する
    }
    #else
    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        model.close() // 鍵をゼロ化する
        saveModel.close()
    }
    #endif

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
            if #available(iOS 18.0, macOS 15.0, *) {
                extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: code))
            } else {
                extensionContext.cancelRequest(withError: ASExtensionError(.failed))
            }
        case .passkeyAssertion(let a):
            extensionContext.completeAssertionRequest(using: ASPasskeyAssertionCredential(
                userHandle: a.userHandle, relyingParty: a.relyingParty, signature: a.signature,
                clientDataHash: a.clientDataHash, authenticatorData: a.authenticatorData, credentialID: a.credentialId
            ), completionHandler: nil)
        case .passkeyRegistration(let r):
            // 【Q3。人間の確認待ち】作ったパスキーをすぐ QuickType バーの候補に出すなら、ここに次の 1 行を足す
            //(いまは足さない。拡張から OS の候補ストアへ書かず、本体が次の解錠で取り込んだ後に `CredentialIdentitySync` が預ける):
            // ASCredentialIdentityStore.shared.saveCredentialIdentities([ASPasskeyCredentialIdentity(relyingPartyIdentifier: r.relyingParty, userName: r.userName, credentialID: r.credentialId, userHandle: r.userHandle, recordIdentifier: r.recordId)])
            extensionContext.completeRegistrationRequest(using: ASPasskeyRegistrationCredential(
                relyingParty: r.relyingParty, clientDataHash: r.clientDataHash, credentialID: r.credentialId, attestationObject: r.attestationObject
            ), completionHandler: nil)
        }
    }

    /// 画面を閉じる。登録を断ったときは、その理由を OS に返す(エラーの種類は SDK の `ASExtensionErrors.h` の値):
    /// 除外の一覧に当たった = `matchedExcludedCredential`(102。iOS 18 以降)、ES256 が無い・作れない・書けない = `failed`(0)、
    /// それ以外(利用者が閉じた。本体を開く案内を読んで閉じたときを含む)= `userCanceled`(1)。
    private func cancel() {
        let refusal: PasskeyRefusal? = if case .refused(let r) = model.state { r } else { nil }
        model.close()
        var code = ASExtensionError.Code.userCanceled
        switch refusal {
        case .alreadyRegistered:
            // 除外の一覧は iOS 18 以降にしか届かないので、それより前でここへは来ない
            if #available(iOS 18.0, macOS 15.0, *) { code = .matchedExcludedCredential } else { code = .failed }
        case .unsupportedAlgorithm, .failed: code = .failed
        case nil: break
        }
        extensionContext.cancelRequest(withError: ASExtensionError(code))
    }

    private func embed<V: View>(_ root: V) {
        #if os(macOS)
        let host = NSHostingController(rootView: root)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.width, .height]
        view.addSubview(host.view)
        #else
        let host = UIHostingController(rootView: root)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        #endif
    }
}
