# protocol/native-messaging/ — Chrome 拡張と Mac アプリのメッセージ

Chrome 拡張(`apps/extensions/chrome/`)、中継ヘルパー、Mac アプリの受け口で共有する契約。形は `messages.schema.json`、例は `examples/`。
設計は ARCH_GilKaxa_M3_mac §2.5 と §3。

## 経路と枠

```
拡張 (service worker) ⇄ Native Messaging(stdin/stdout)⇄ 中継ヘルパー ⇄ UNIX ドメインソケット ⇄ Mac アプリ
```

- ホスト名は `app.gilkaxa.host`(ホストのマニフェストの `name`。ファイル名は `app.gilkaxa.host.json`)。
- 枠は両区間とも Chrome の Native Messaging と同じ: 4 バイトの長さ(本体のバイト数。この Mac の並び = リトルエンディアン)+ UTF-8 の JSON。ヘルパーは枠を変えずに中継する。
- 1 接続で要求 1 件・応答 1 件。拡張は応答を受けたら切断する。
- 拡張が先に切断した(ヘルパーの stdin が EOF)ら、ヘルパーはソケットを閉じる。アプリは接続が閉じたら承認パネルを閉じ、何も返さない。

## 大きさの上限(本体のバイト数)

| 方向 | 上限 | 超えたとき |
| ---- | ---- | ---------- |
| 拡張 → アプリ | 4096 | ヘルパーは中継せずに非 0 で終了する。アプリも受け付けずに閉じる |
| アプリ → 拡張 | 65536 | ヘルパーは中継せずに非 0 で終了する。拡張は応答として扱わない |

`username` と `password` は各 4096 文字まで(アイテムの欄の上限 `ItemSchema.MAX_FIELD` と同じ)。`origin` は 300 文字まで。

## メッセージ

| 方向 | `type` | 欄 |
| ---- | ------ | -- |
| 拡張 → アプリ | `fill` | `version`、`requestId`、`origin` |
| アプリ → 拡張 | `credential` | `version`、`requestId`、`origin`(要求の写し)、`username`(無ければ空文字)、`password` |
| アプリ → 拡張 | `error` | `version`、`requestId`、`code` |

- `requestId` は小文字の UUID。
- `origin` は `http:` / `https:` の origin だけ(ブラウザが与えるタブの URL から拡張が作る)。小文字、国際化ドメインは punycode、既定のポートは書かない、末尾の `/`・パス・ユーザー情報は無い。
- どのアイテムがその origin に合うかはアプリ側(`gkx.domain.UrlMatch`)だけが決める。拡張は判断しない。
- 候補の一覧・件数・保管庫名は拡張へ渡さない。

## エラーの `code`

| `code` | 出す側 | `requestId` | 意味 |
| ------ | ------ | ----------- | ---- |
| `cancelled` | アプリ | 必須 | 利用者が取り消した。生体に失敗して閉じた。承認が 120 秒なかった |
| `no_match` | アプリ | 必須 | この origin に合うログインが無い |
| `not_ready` | アプリ | 必須 | 未導入・本体で未解錠・生体が使えない・端末の無効化などで開けない |
| `busy` | アプリ | 必須 | ほかの要求の承認中(同時に 1 件)、または取り消し直後の待ち時間 |
| `unsupported_version` | アプリ | 読めれば付ける | 扱わない `version` |
| `invalid_request` | アプリ | 読めれば付ける | 形が違う・未知の `type` |
| `app_unavailable` | ヘルパー | 付けない | アプリを起動できない・ソケットにつながらない |

`app_unavailable` はヘルパーが固定の本体を返す(要求の中身を読まなくてよい): `{"version":1,"type":"error","code":"app_unavailable"}`

拡張は `code` 以外の文言を受け取らない。利用者向けの文は拡張が持つ。

## 版と拡張の決まり

- 未知の欄・未知の `type`・未知の `version` は拒む(前方互換で読み飛ばさない)。
- アプリが扱わない `version` を受けたら、`version` には要求の値が整数ならそのまま、そうでなければ 1 を入れて `unsupported_version` を返す。拡張は自分の版と違う応答を受け付けないため、版を上げるときは新しい版のアプリが古い版の要求にも古い版で答えられる期間を置く。
- 種類を増やすとき(例: パスキー)は `type` と `$defs` を足す。既存の型の欄を変えるときは `version` を上げる。

## 記録

拡張・ヘルパー・アプリはメッセージの中身(特に `username` / `password`)をログにも保存領域にも残さない。

## 例の読み方

`examples/valid-*.json` はスキーマに合う。`invalid-*.json` は拒まなければならない。名前の 2 語目が向き(`request` = 拡張 → アプリ、`response` = アプリ → 拡張)。
受け側のテストはこのディレクトリをそのまま読む(`invalid-request-too-large.json` は本体が 4096 バイトを超える)。
