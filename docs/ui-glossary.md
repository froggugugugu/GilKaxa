# UI 用語集(iOS)

画面の文言・アイコン・配置の標準。新しい画面はこれに合わせる。出典は 2026-11-29 の HIG 点検(人間が推奨値の採用を決定)。

## ボタン

| 操作 | 表記 | role / 配置 | 使わない |
| ---- | ---- | ----------- | -------- |
| 取り消し | キャンセル | `.cancel` / `.cancellationAction` | やめる |
| 情報だけの alert・閲覧だけのシートを閉じる | 閉じる | `.cancel` / `.cancellationAction` | OK |
| フォームの確定 | 保存 | `.confirmationAction` | 完了 |
| 追加 | 追加(`plus`) | `.topBarTrailing` | 新規 |
| 読み直し | 再読み込み(`arrow.clockwise`) | — | 更新 |
| 送り直し | 再送(`arrow.clockwise`) | — | — |
| 失敗後のやり直し | 再試行 | — | もう一度確認する |
| 過去の版を最新にする | この版を新しい版として保存 | — | 送る |
| ログインのサイトを Safari で開く | ウェブサイトを開く(`safari`)。詳細画面の項目の下 | — | サイトへ移動、開く |
| 削除 / 破棄 / 無効化 / 復元前の版を消す | 動詞だけ(「無効化」)。確認は `confirmationDialog` + `.destructive` + 「キャンセル」 | — | 〜する、そうする |
| 解錠 | 解錠 / Face ID で解錠 / パスワードで解錠 | — | 〜解錠する |

ボタンは「〜する」の語尾を付けない(導入の主ボタンのように手順を説明する長いものは例外)。

## アイコン(`Theme.Symbol`)

| 意味 | SF Symbol |
| ---- | --------- |
| 失敗・入力エラー・開けない | `exclamationmark.triangle.fill`(`Theme.Symbol.failure`) |
| セキュリティの警告(改ざん・すり替えの疑い) | `exclamationmark.shield.fill`(`securityWarning`) |
| 情報 | `info.circle` |
| 操作の完了 | `checkmark.circle.fill`(`done`) |
| 検証・承認の完了 | `checkmark.seal.fill`(`verified`) |
| 端末の無効化 | `iphone.slash`(`deviceRevoked`) |
| メンバーの無効化 | `person.fill.xmark`(`memberDisabled`) |
| 再読み込み・再送 | `arrow.clockwise`(`reload`) |
| ウェブサイトを開く | `safari`(`openWebsite`) |
| 認証の失敗 | `person.badge.key` |
| 端末鍵の喪失 | `key.slash`(この意味だけ) |
| 復元前の版 | `clock.arrow.circlepath` |
| 未送信 | `arrow.up.circle` |

画面上部の大きなアイコンは `HeroIcon`(`@ScaledMetric(relativeTo: .largeTitle)` の 44pt)を使い、`.font(.system(size:))` で固定しない。

## 色(`Theme.Palette`)

`danger`(破壊的操作・エラー)、`warning`(注意。システムのオレンジ)、`success`(成功。システムの緑)、`qrBackground`(QR の地。白)。`Color(.systemOrange)` などを画面に直接書かない。

## 文言

| 種類 | 型 | 例 |
| ---- | -- | -- |
| エラーの alert のタイトル | 〜できませんでした | 操作できませんでした / 無効化できませんでした |
| エラーの本文 | 原因 + 次の手。です・ます調 | サーバーに接続できません。電波と Tailscale の接続を確かめて、もう一度お試しください。 |
| 確認のタイトル | 〜しますか? | 復元前の版を消しますか? |
| 空状態 | 「〜はありません」+ 次の一手(`ContentUnavailableView`) | アイテムがありません |
| 進行中 | 〜しています… | 通信しています… |
| 数字と単位 | 半角空白で区切る | 1 回 / 3 件 / 16 文字 |
| 日時 | `.abbreviated` + `.shortened` | — |

## 用語

リカバリーキット / サーバー接続 QR / 招待 QR / シークレットキー / 復旧コード / マスターパスワード / 解錠 / 無効化。「回復キット」「接続情報 QR」「キットの QR」は使わない。

## 画面の構造

- 入力のある画面は `Form` / `Section` の標準のセル(導入・キットの入口・解錠・編集)。自前の角丸カードの入力欄を作らない
- 画面の題と取り消しは標準のナビゲーションバー(`NavigationStack` + `.principal` / `.cancellationAction`)。push で開く画面は `.inline`
- 行の遷移は `NavigationLink(value: MainRoute)`(山形は OS が描く)
- 一覧の検索欄は `.searchable(placement: .navigationBarDrawer(displayMode: .always))` でタイトルの下に常に出す。iOS 26 の既定(画面下に浮かぶ検索)は、下端に常に出す同期の帯と重なるので使わない
- バーを持たない画面の見出しには `.accessibilityAddTraits(.isHeader)`

## アイテムの種類と項目

| 対象 | 表記 | 補足 |
| ---- | ---- | ---- |
| 種類 | ログイン(`key.fill`)/ セキュアメモ(`note.text`)/ カード(`creditcard.fill`)/ パスキー(`person.badge.key.fill`) | 編集の「種類」は区分の切り替え(3 つまで)。増えたらメニューにする。パスキーは新規作成・編集の種類に出さない(詳細は サイト・ユーザー名だけ。削除の確認に「サイトの設定でも削除してください」) |
| TOTP の 6 桁 | ワンタイムコード | 「認証コード」「2 段階認証コード」は使わない。詳細では `123 456` と区切って出し、右に「あと N 秒」。コピーは秘密として扱う(自動で消える) |
| TOTP の秘密 | 設定キー | 編集の節「ワンタイムコード(任意)」に入れる。`otpauth://` の文字列も受ける。詳細には出さない |
| カード | カード番号 / 有効期限 / 名義 / セキュリティコード | 番号は伏せているあいだ `•••• 1111`(下 4 桁だけ)、表示で 4 桁区切り。有効期限はカードの表記(`07/31`)。「CVV」「CVC」は使わない |
| 他のアプリからの取り込み | 取り込み / 取り込む(確認画面の確定)/ 取り込み元 | 「インポート」「移行」は使わない。確認画面は「N 件を個人保管庫へ取り込みます」、重複は「1 件にまとめました」「すでに保管庫にあるので取り込みません」、パスキーは「取り込みません。サイトの設定で登録し直してください」 |
| 入力の誤りの疑い(保存はできる) | 警告色 + 「〜かもしれません。確かめてください(このまま保存もできます)」 | 保存を止める違反(赤)と分ける |

