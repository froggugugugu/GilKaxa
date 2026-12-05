# Tailscale の設定(Tailnet Lock・ACL・認証キー)

GilKaxa のサーバーは tailnet の中だけで到達できる(ポート開放なし)。この文書は、その通り道の設定をまとめる。
出典: 作業用の手順書 `output/setup/SETUP_H5_tailscale.md`(アカウント作成・ACL・認証キー・Tailnet Lock の詳細手順。リポジトリ外)、`spikes/s6-tailscale/RUNBOOK.md`(S-6 の確認手順)、`server/compose.yaml`、設計書 §12.3。
Tailscale の画面や文言は変わりうる。公式: https://tailscale.com/kb/1085/auth-keys 、https://tailscale.com/kb/1226/tailnet-lock 、https://tailscale.com/kb/1068/tags

## 1. 前提

- Tailscale のアカウントと tailnet がある。ログインに使う ID はパスキーかハードウェアキーで守る(家族全員の通り道の管理権限になるため)。
- 無料の Personal プランで足りる(ユーザー 6 人まで。Tailnet Lock と ACL が使える)。【出典: SETUP_H5 A1。プランの条件は変わりうるので公式で再確認する】
- 署名ノード用の端末が 2 台以上(Mac と iPhone。Android は署名ノードにできない)。Tailscale アプリは 1.46.1 以降。

## 2. ACL

新しい tailnet は全端末が全ポートへつながれる。GilKaxa のサーバーの HTTPS ポートにだけつなげるよう絞る。管理画面の **Access controls の JSON 編集画面**(`https://console.tailscale.com/admin/acls/file`)で設定する。変更前に今のポリシーを控える。

```jsonc
{
  // GilKaxa サーバーに付けるタグ。付けられるのは管理者だけ
  "tagOwners": {
    "tag:gilkaxa-server": ["autogroup:admin"],
  },
  "acls": [
    // 家族(tailnet のメンバー全員)は、サーバーの HTTPS ポートにだけつながれる
    {"action": "accept", "src": ["autogroup:member"], "dst": ["tag:gilkaxa-server:443"]},
  ],
}
```

- ポート 443 は compose の `GILKAXA_LISTEN_ADDR=":443"` と一致している。ポートを変えるときは ACL も変える。
- `SETUP_H5` の開発用の例には「管理者はサーバーの全ポートに届く」の行がある。**運用に入るときは消す**(SETUP_H5 に「M1 を終えるときに消す」とある)。
- compose の tailscale コンテナは `--advertise-tags=tag:gilkaxa-server` で参加する(`TS_EXTRA_ARGS`)。認証キーにも同じタグを付けること。
- 確認できていない点(SETUP_H5 より): ポート指定の書き方 `tag:名前:ポート` の公式例、Personal プランでの grants の可否。S-6 は合格している(PROGRESS の申告)ので `acls` の書き方で動く。

## 3. Tailnet Lock

有効にすると、新しい端末は **信頼する端末の署名が無いと tailnet に入れない**。Tailscale 社が侵害されても、不正な端末を勝手に参加させられない(脅威 T-03 への対策、FR-030)。S-6(サーバーに iPhone から届くかの確認)が通ってから、**家族を招待する前** に有効にする。

注意: Tailnet Lock と「端末の承認(device approval)」は同時に使えない。

1. 管理画面の **Device management**(`https://console.tailscale.com/admin/settings/device-management`)で **Enable Tailnet Lock** を押す。
2. **Add signing node** で Mac と iPhone を選ぶ。
3. 表示される `tailscale lock init ...` を Mac のターミナルで実行する。
4. **無効化用の秘密(disablement secret)** が 10 個、1 回だけ表示される。**紙に印刷してリカバリーキットと同じ場所に保管し、1Password にも保存する**。なくすと tailnet を元に戻せなくなる。
5. 確認: `tailscale lock status` が有効で、署名ノードが信頼済みの鍵として出る。

運用中の署名:

- **家族の新しい端末**: 端末側で `tailscale lock status` を実行し、表示された `tailscale lock sign nodekey:... tlpub:...` を署名ノード(Mac)で実行する。または管理画面の Machines で「Locked out」の端末を選び **Sign machine**。
- **サーバーのコンテナを作り直すとき**: 署名済みの認証キーを使う(§4)。

## 4. サーバー用の認証キー(`TS_AUTHKEY`)

サーバーのコンテナを tailnet に参加させるキー。管理画面の **Keys**(`https://console.tailscale.com/admin/settings/keys`)で **Generate auth key**。

| 項目 | 設定 | 理由 |
| --- | --- | --- |
| Description | `gilkaxa-server` など | 用途がわかるように |
| Reusable | オフ | 再利用できるキーは盗まれたときの被害が大きい |
| Expiration | 短く(SETUP_H5 では開発用に 30 日。最長 90 日) | 使い切る想定。参加後は期限が切れても動き続ける【要確認:参加済みノードがキー失効後も動くことは Tailscale の公式仕様で確認する】 |
| Ephemeral | オフ | オンだとサーバーが止まるたびに tailnet から消える |
| Pre-approved | オン | 端末の承認を有効にしている場合に必要(Tailnet Lock とは併用できないので、通常は影響しない) |
| Tags | `tag:gilkaxa-server` | ACL が効くようにする |

Tailnet Lock が有効なときは、発行したキーに署名してから使う。

```bash
export AUTH_KEY="<発行したキー>"   # シェルの履歴に残したくない場合は読み込み方を工夫する
tailscale lock sign $AUTH_KEY
```

出力された署名済みのキーを `server/.env` の `TS_AUTHKEY` に入れる。

**キーの扱い**

- リポジトリのファイル、チャット(Claude との会話を含む)、メモアプリには貼らない。使う場所は `server/.env` だけ。
- 保管は 1Password など。表示は 1 回だけなので、なくしたら作り直す。
- 一度ノードが参加し、`ts-state` ボリュームに状態が残っていれば、再起動では認証キーは再度使われない(状態を保持して再接続する)。【要確認:ボリュームを消して作り直すときは新しいキーが要る。T62 で確認】
- キーが漏れた疑いがあるときは、管理画面で失効させ、ノードを削除して作り直す。

## 5. 確認

```bash
tailscale status                  # 自分の端末が見える
tailscale lock status             # Tailnet Lock が有効
curl -k https://<GILKAXA_PUBLIC_HOST>/v1/hello      # サーバーが起動していれば JSON(proto など)が返る
```

iPhone でも、VPN オンの状態で Safari から `https://<GILKAXA_PUBLIC_HOST>/v1/hello` を開き、警告(自己署名のため)を越えて JSON が出ることを確かめる。モバイル回線(Wi-Fi オフ)でも試す。

届かないときの見立て(S-6 の RUNBOOK より): ACL がポート 443 を許可していない / ノードに `tag:gilkaxa-server` が付いていない / iPhone の VPN がオフ / `docker compose logs tailscale` に認証エラー。

## 6. 記録欄

| 項目 | 内容 |
| --- | --- |
| Tailnet Lock を有効にした日 | |
| 署名ノード(2 台以上) | |
| 無効化用の秘密の保管場所(場所だけ。値は書かない) | |
| 認証キーの発行日・期限 | |
