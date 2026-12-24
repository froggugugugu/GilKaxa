# ADR-022: Mac の保存と鍵は iOS と同じ形にし、Keychain は data protection keychain に固定する

## ステータス

Accepted(人間の決定。2026-12-25)。App Group の名前((b))と、本体と拡張での生体の項目の共有((c))は、署名した版での実機スパイク S-8 待ち

## コンテキスト

Mac のアプリ(ADR-021)は、iOS と同じものを端末に置く: 暗号文だけのローカル DB、`account.json`、パスキーの受け渡し領域、端末の署名鍵、シークレットキー(SK)、生体の口(生体で守った個人秘密鍵。ADR-018)。

macOS には iOS と違う点がある。

- Keychain が 2 種類ある。指定が無いと、SecItem は file-based keychain(利用者のログイン Keychain)を使う。生体のアクセス制御・Secure Enclave・アクセスグループは **data protection keychain** でしか使えない。data protection keychain を使うには、プロビジョニングプロファイルで認可されたエンタイトルメントが要る(Apple の TN3137)
- App Group の名前は、iOS と同じ `group.` 形式のほか、`<TeamID>.` 形式も使える。後者は登録が要らない
- Mac のアプリは開いたままになりやすく、ウインドウが背面に回ることが多い
- クリップボードはほかのアプリから読める。伏せる指定は OS の機能ではなく、アプリ間の慣習(`org.nspasteboard.ConcealedType`)【仮定】

もう 1 つ、開発の安全の問題がある。署名なしのテストが SecItem を呼ぶと、指定が無ければ**開発者自身のログイン Keychain**に項目を書いてしまう。

## 判断

### (a) Keychain は data protection keychain に固定する

- すべての SecItem の問い合わせ(追加・検索・更新・削除)に `kSecUseDataProtectionKeychain = true` を付ける。iOS はこの指定を無視する(振る舞いは変わらない)
- 対象は共通部の `KeychainDeviceKeyVault` / `KeychainSecretKeyStore` と、Swift の `BiometricSecretStore`。指定の無い SecItem の利用は検査で落とす
- 署名なしのテストでは data protection keychain は使えない(エラーになる)。Keychain のテストは iOS のシミュレータ側に残し、macOS のテストからは Keychain に触れない

### (b) 置き場は App Group のコンテナ。名前は iOS と同じ `group.app.gilkaxa`

- DB・`account.json`・パスキーの受け渡し領域を App Group のコンテナに置く(ADR-018 と同じコード)
- `group.` 形式で Mac の署名が通らなければ、Team ID 接頭辞の形式に切り替える。そのときも `$(TeamIdentifierPrefix)` を使い、pbxproj に Team ID を書かない。Keychain のアクセスグループは別の名前にする
- Mac は新規の導入だけ(キットの接続 QR で端末を登録する)。置き場の移行は無い

### (c) 生体の口は iOS と同じ

- `BiometricSecretStore`(生体の登録が変わると読めなくなる指定)をそのまま使う。文言は Touch ID
- Secure Enclave で包むのは iOS と同時に行う(ADR-003 / T32 の範囲。今回は入れない)
- 拡張と共有する Keychain の項目は生体の口だけ。SK と端末の署名鍵は共有しない(ADR-018 と同じ)

### (d) ロックのきっかけ

- 起動したときはロック
- 画面のロック・スリープ・ユーザーの切り替え・無操作の時間でロックする
- **ウインドウが背面に回っただけではロックしない**(Mac ではほかのアプリと並べて使うため)
- 自動ロックの期限を延ばすのは利用者の操作だけ(iOS と同じ)
- アプリが前面に来たら `onForeground()` を呼ぶ(同期と、拡張が登録したパスキーの取り込み)

### (e) クリップボードと通信

- コピーした秘密は一定時間の後に消し、伏せる指定(`org.nspasteboard.ConcealedType`)を付ける
- 通信は iOS と同じ(SPKI 固定。ATS の例外は `ts.net` だけ。ADR-017)。サンドボックスの `com.apple.security.network.client` を付ける。Mac にも Tailscale が要る

## 検討した代替案

### 代替案: file-based keychain(ログイン Keychain)を使う

- **メリット**: プロビジョニングが要らず、署名なしでも動く
- **デメリット**: 生体のアクセス制御・アクセスグループ(拡張との共有)が使えない。テストが開発者のログイン Keychain を汚す
- **不採用理由**: 自動入力拡張の解錠(生体の口の共有)が成り立たない

### 代替案: App Group を Team ID 接頭辞の形式にする

- **メリット**: 登録が要らない
- **デメリット**: iOS と名前が分かれ、設定とコードが 2 通りになる
- **不採用理由**: まず iOS と同じ名前を試す。通らなければこちらへ切り替える((b))

### 代替案: 背面に回ったらロックする(iOS と同じ)

- **デメリット**: ブラウザと並べて使うたびに解錠が要る
- **不採用理由**: Mac の使い方に合わない。画面のロックとスリープで守る

## 影響

### ポジティブな影響

- 保存・鍵の実装が iOS と 1 つで済む
- テストが利用者(開発者)のログイン Keychain に触れない

### ネガティブな影響・リスク

- Keychain・App Group・Touch ID の実際の挙動は、署名した版と実機でしか確かめられない(S-8。人間の作業)
- 署名なしのビルドでは App Group が使えない。そのときの置き場(アプリのコンテナ)と、テストの置き場(一時ディレクトリ)を分けて扱う
- 背面でロックしないぶん、席を離れるときの保護は画面のロックと無操作の時間に頼る
- クリップボードの伏せる指定は慣習なので、従わないアプリには効かない

### 関連

- ADR-003 端末鍵は Secure Enclave の P-256 で端末秘密を包む
- ADR-017 iOS の ATS は tailnet の名前にだけ例外を付ける
- ADR-018 自動入力拡張は本体と保管場所を共有し、読み取り専用・生体だけで動く
- ADR-021 Mac アプリは macOS ネイティブのターゲットにする

出典: Apple の [TN3137 On Mac keychain APIs and implementations](https://developer.apple.com/documentation/technotes/tn3137-on-mac-keychains)、[kSecUseDataProtectionKeychain](https://developer.apple.com/documentation/security/ksecusedataprotectionkeychain)、[App Groups のエンタイトルメント](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.security.application-groups)。設計の検討は `output/design/ARCH_GilKaxa_M3_mac.md`(リポジトリ外)
