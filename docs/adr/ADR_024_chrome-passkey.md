# ADR-024: Chrome のパスキーは OS のプロバイダに任せ、拡張で WebAuthn を差し替えない

## ステータス

Proposed(S-9 待ち。2026-12-25)。S-9(Chrome が macOS の第三者のパスキープロバイダを出すか。人間が確かめる)が yes ならこのまま Accepted にする。**no の場合は、Chrome のパスキーを範囲から外さず、下の「差し替え案」へ進む**(人間の決定。Q-M3-7)。差し替え案は全サイトの権限が要るので、その時点で人間に権限の広がりを確認する

## コンテキスト

FR-033 は、Mac の Safari と Chrome の両方でパスキーの登録と利用を求める。人間の決定(2026-12-25。Q-M3-7)で、**Chrome のパスキーは必須**になった(設計の推奨「使えなければ今回は Safari とアプリだけ」は採らない)。

Safari とアプリのパスキーは、macOS の資格情報プロバイダ拡張で扱える(ADR-018 / ADR-019 / ADR-021)。秘密鍵は保管庫のアイテムにあり、署名は共通部(`P256` / `PasskeyAuthenticator`)が行う。

Chrome については次のことが分かっている。

- Chromium は macOS で Apple の `ASAuthorizationPlatformPublicKeyCredentialProvider` と `ASAuthorizationWebBrowserPublicKeyCredentialManager` を使う(Chromium のソース `device/fido/mac/icloud_keychain_sys.mm`)
- この OS の画面に、システム設定で有効にした第三者のプロバイダが出るという報告はある(二次情報)。**公式の記述は確認できていない**
- S-9 は GilKaxa のコードなしで確かめられる(手元の第三者のプロバイダを OS 側で有効にし、Chrome の拡張を無効にした状態で、テスト用のサイトで登録と利用を試す)

Chrome の拡張(ADR-023)は、鍵を持たず、全サイトの権限も持たない。

## 判断

### (a) S-9 が yes の場合: OS のプロバイダに任せる

- Chrome のパスキーは、Safari と同じ資格情報プロバイダ拡張が受ける。Chrome 用のコードを足さない
- Chrome 拡張は WebAuthn(`navigator.credentials`)に触れない。権限は ADR-023 のまま(`activeTab`・`scripting`・`nativeMessaging`)
- 署名は拡張を通らない。秘密鍵の扱いは ADR-019 のまま

### (b) S-9 が no の場合: 差し替え案へ進む(範囲から外さない)

- 拡張で WebAuthn を扱う案(下の代替案)を設計に戻し、この ADR を差し替える
- どちらの案も、いまの拡張より権限が広がる。着手の前に、権限の広がりを人間に確認する
- その場合も次は変えない: 秘密鍵は拡張に渡さない / 署名は共通部(`PasskeyAuthenticator`)が行う / 毎回の本人確認(Touch ID)はアプリが行う / RP ID は完全一致で照合する(ADR-019)

### (c) S-9 の記録

- macOS と Chrome の版、登録と利用のそれぞれで第三者のプロバイダが出たかを `docs/spikes/S-9.md` に残す

## 検討した代替案(S-9 が no の場合の差し替え案)

### 差し替え案 1: ページの `navigator.credentials` を拡張が差し替える(MAIN world への注入)

- **メリット**: ほかのパスワード管理の拡張が採っている方式。サイトから見て通常の WebAuthn に見える
- **デメリット**: **全サイトの権限**(常駐の content script)が要る。ページのスクリプトと同じ世界で動くので、ページから差し替えを妨げられる・観察されるおそれがある。origin と RP ID の対応の検査(ブラウザが行っていたもの)を自前で行う必要がある。署名の要求が拡張とヘルパーを通る
- **現時点の扱い**: S-9 が no のときの第一候補。権限の広がりを人間に確認してから設計する

### 差し替え案 2: `chrome.webAuthenticationProxy`

- **メリット**: 全サイトへの注入が要らない。ブラウザが origin を検査した後の要求を受けられる
- **デメリット**: 公式の用途はリモートデスクトップ。同時に 1 つの拡張しか使えない。ウェブストアの審査で用途が認められるか不明【仮定】
- **現時点の扱い**: 差し替え案 1 と並べて検討する

### 代替案: Chrome のパスキーを今回の範囲から外す(Safari とアプリだけ)

- **メリット**: 追加の権限もコードも要らない
- **不採用理由**: 人間の決定(Q-M3-7)で、Chrome のパスキーは必須

## 影響

### ポジティブな影響((a) の場合)

- 全サイトの権限も、拡張を通る署名も要らない
- Chrome 用のパスキーのコードが増えない

### ネガティブな影響・リスク

- S-9 の結果が出るまで、Chrome のパスキーの作り方が決まらない。S-9 は最初に行う
- (a) は OS と Chrome の挙動に頼る。版が上がって変わることがある
- (b) になると、拡張の権限が全サイトに広がり、ADR-023 の「全サイトの権限を持たない」を改めることになる。脅威の見直しも要る

### 関連

- ADR-005 TOTP の HMAC-SHA1 とパスキーの ES256 は OS 標準 API を使う
- ADR-019 パスキーの秘密鍵は保管庫のアイテムに PKCS#8 で置く
- ADR-023 Chrome 拡張は鍵も一覧も持たず、Native Messaging とソケットでアプリに 1 件を求める

出典: Chromium の [icloud_keychain_sys.mm](https://chromium.googlesource.com/chromium/src/+/main/device/fido/mac/icloud_keychain_sys.mm)、Chrome の [webAuthenticationProxy](https://developer.chrome.com/docs/extensions/reference/api/webAuthenticationProxy)。設計の検討は `output/design/ARCH_GilKaxa_M3_mac.md`(リポジトリ外)
