# ADR-025: Mac は App Sandbox で App Store 配布にし、Chrome のホストのマニフェストは利用者が選んだフォルダに書く

## ステータス

Accepted(人間の決定。2026-12-25。Q-M3-5 は推奨どおり)。サンドボックスのヘルパーが Chrome から起動して動くことは実機スパイク S-10 待ち。App Store の審査が Native Messaging のヘルパーとフォルダの選択を認めるかは、審査でしか分からない

## コンテキスト

Mac のアプリ(ADR-021)は App Store で配る(FR-041)。App Store で配る Mac のアプリは App Sandbox が必須で、同梱の実行ファイルも同じ(Apple の文書)。

Chrome 拡張(ADR-023)がアプリと話すには、Chrome の決まった置き場(`~/Library/Application Support/Google/Chrome/NativeMessagingHosts/`)に、ホストのマニフェスト(ヘルパーの絶対パスと、呼んでよい拡張の ID)を置く必要がある。

サンドボックスのアプリは、この置き場へそのままは書けない。書いてもアプリのコンテナの中に書かれ、Chrome は読まない(Apple の開発者フォーラムの報告。Apple の回答は無い)。

## 判断

### (a) 最初から App Sandbox で作る

- アプリ・自動入力拡張・Chrome のヘルパーのすべてをサンドボックスにする。後から入れない
- エンタイトルメントは必要なものだけ: `network.client`(同期)、App Group(置き場とソケット)、Keychain のアクセスグループ、自動入力のプロバイダ、利用者が選んだファイルの読み書き(下の (b))
- ヘルパーはアプリの形(`GilKaxa.app/Contents/Helpers/` の中)にして、プロビジョニングプロファイルを持たせる

### (b) ホストのマニフェストは、利用者が選んだフォルダに書く

- 設定の画面で、利用者が Chrome のフォルダを選ぶ(`NSOpenPanel`)。アプリはそこへマニフェストを書く。解除で消す
- 利用者の操作なしに書かない。ほかのブラウザのフォルダへ自動で書かない
- 追加の例外のエンタイトルメント(temporary-exception)は使わない

### (c) 開発と検証での扱い

- 自動のテストは一時ディレクトリにだけ書く。実際の Chrome のフォルダへの書き込みと、拡張の OS への登録は、人間の作業で行う
- 署名の Team ID は手元だけの設定(`apps/ios/Config/Local.xcconfig`)に置き、pbxproj に書かない(iOS と同じ)

## 検討した代替案

### 代替案: temporary-exception のエンタイトルメントで置き場へ直接書く

- **メリット**: 利用者の操作が要らない。ほかのパスワード管理アプリの App Store 版に前例がある(二次情報)
- **デメリット**: 審査で理由の説明が要る。サンドボックスの外への書き込みを常に許すことになる
- **不採用理由**: 例外なしで済む方法がある。フォルダの選択が審査で通らなければ、こちらへ切り替える

### 代替案: Developer ID + 公証で App Store の外で配る

- **メリット**: サンドボックスが要らず、置き場へ直接書ける
- **デメリット**: FR-041(App Store)と合わない。更新の仕組みを別に作る必要がある
- **不採用理由**: 配布の経路を増やさない

## 影響

### ポジティブな影響

- 例外のエンタイトルメントなしで済む。アプリが書ける範囲が、利用者の選んだフォルダに限られる
- iOS と同じ配布の経路(App Store)で、1 つの購入で両方を使える(ADR-021 (d))

### ネガティブな影響・リスク

- Chrome を使うには、利用者が 1 回フォルダを選ぶ操作が要る。手順の案内が要る
- アプリの置き場(パス)が変わると、マニフェストの絶対パスが合わなくなる。書き直しの案内が要る
- サンドボックスのヘルパーが Chrome から起動されて落ちないか、ソケットがつながるかは S-10 まで分からない(`network.server` の要否、ソケットのパスの長さを含む)
- 審査で認められなければ、配布の形を見直す(temporary-exception、次に Developer ID)

### 関連

- ADR-021 Mac アプリは macOS ネイティブのターゲットにする
- ADR-022 Mac の保存と鍵
- ADR-023 Chrome 拡張は鍵も一覧も持たず、Native Messaging とソケットでアプリに 1 件を求める

出典: Apple の [Configuring the macOS App Sandbox](https://developer.apple.com/documentation/xcode/configuring-the-macos-app-sandbox)、[開発者フォーラムの報告](https://developer.apple.com/forums/thread/775969)、Chrome の [Native messaging](https://developer.chrome.com/docs/extensions/develop/concepts/native-messaging)。設計の検討は `output/design/ARCH_GilKaxa_M3_mac.md`(リポジトリ外)
