# ADR-017: iOS の ATS は tailnet の名前(*.ts.net)にだけ例外を付ける

## ステータス

Accepted(人間の決定。2026-12-05)

## コンテキスト

サーバーは tailnet の MagicDNS 名(`gilkaxa.<tailnet>.ts.net`)で、自己署名の証明書を使って待ち受ける(ADR-007)。アプリは QR で受け取った SPKI 指紋と一致する証明書だけを受け入れる。

実機での初回の導入(2026-12-05)で、iPhone が `NSURLErrorDomain -1200`(`-9802`)で接続できなかった。シミュレータで切り分けた結果は次のとおり。

- アプリの証明書の確認(`handleChallenge`)は呼ばれ、受け入れの返事をしている
- それでも ATS(App Transport Security)が、信頼された CA の証明書ではないとして接続を止める
- 証明書の有効期間を 397 日に縮めても変わらない。IP アドレスでも同じ
- ATS を全部外すと通る。`ts.net` だけに例外を付けると、名前では通り、IP アドレスは引き続き止まる

それまでの自動テスト(XCUITest の実サーバー)は `localhost` につないでいた。`localhost` には ATS がかからないため、この問題に気づけなかった。

## 判断

アプリの Info.plist(`apps/ios/Support/Info.plist`)で、`ts.net` とそのサブドメインに限って `NSExceptionAllowsInsecureHTTPLoads` を付ける。ATS 全体を外す設定(`NSAllowsArbitraryLoads` など)は使わない。

- 証明書の確認は、これまでどおりアプリの SPKI 固定が担う。指紋が違うサーバーは拒否する
- この例外は平文の `http://` も許すが、接続先は QR の `https://` だけを受け付ける(`InviteQr`)ので使われない
- tailnet の中の通信は、WireGuard でも暗号化されている
- `AppTransportSecurityTests` が、例外が `ts.net` だけであることと、全体の緩和が無いことを確かめる

## 検討した代替案

### 代替案: ATS を全部外す(`NSAllowsArbitraryLoads`)

- **メリット**: 設定が 1 行で済み、サーバーの名前を問わない
- **デメリット**: アプリのすべての通信で ATS の保護がなくなる
- **不採用理由**: 必要な範囲より広い

### 代替案: Tailscale の HTTPS 証明書(Let's Encrypt)を使う

- **メリット**: ATS の例外が要らない
- **デメリット**: 証明書が 90 日ごとに入れ替わる。鍵が変わると、端末が固定した SPKI 指紋と合わなくなる。サーバーの証明書の扱いを作り直す必要がある
- **不採用理由**: M1 の範囲で変える量が大きい。証明書のローテーション(M3)と合わせて見直す

## 影響

### ポジティブな影響

- 実機の iPhone から、tailnet の名前でサーバーにつながる
- ATS の例外は 1 つのドメインに限られる

### ネガティブな影響・リスク

- `GILKAXA_PUBLIC_HOST` は `*.ts.net` の名前に限られる。独自ドメインや IP アドレスでは iOS からつながらない
- 平文の http を ATS が止めなくなる分、接続先の `https://` の検査(`InviteQr`)が唯一の歯止めになる

### 関連

- ADR-007 サーバーは Tailscale のサイドカーでだけ公開し、TLS は自己署名 + SPKI 固定にする

出典: 2026-12-05 の実機の導入(RETURN_GUIDE 段 4)とシミュレータでの切り分け。設定は `apps/ios/Support/Info.plist`、テストは `apps/ios/Tests/AppTransportSecurityTests.swift`
