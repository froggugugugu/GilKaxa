# tools/chrome-bridge-test/ — 拡張からアプリまでの結合テスト

`make mac-bridge-test` で回す(Xcode と node が要る。署名なし。約 1 分)。

```
拡張の service_worker.js(node。chrome は偽物)→ 実物の中継ヘルパー → テストのホストのアプリの受け口
```

- 起点は Mac のテスト `apps/ios/MacTests/ChromeBridgeIntegrationTests.swift`。合成のデータ(プロセス内の模擬サーバーで導入した保管庫)と、
  モックの生体・一時ディレクトリのソケットで受け口を立て、`run.mjs` を起動する。照合は本物の共通部(`UrlMatch`)が行う。
- `run.mjs` は、拡張のコードをそのまま読み、`connectNative` だけを「ヘルパーを起動して枠でやり取りする」実装に差し替える。
- 確かめること: 返って入るのが要求した origin に合う 1 件だけ / 合わないページでは `no_match` で何も入らない /
  ほかの拡張からの呼び出しはヘルパーが断る / node の出力とヘルパーの標準エラーに値が出ない。
- 実物の Chrome・Touch ID・署名した版での動作は確かめない(人間の作業 H35・H37)。
