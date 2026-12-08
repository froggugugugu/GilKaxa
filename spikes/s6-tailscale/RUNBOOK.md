# S-6 実施手順(人間向け)

目的: tailscale サイドカー + `network_mode: service:tailscale` の構成で、iPhone から HTTPS の `/v1/hello` に届くか確かめる。
前提: 作業用の手順書 `output/setup/SETUP_H5_tailscale.md`(リポジトリ外)のパート A が済んでいる(ACL の `tag:gilkaxa-server`、ポート 443【仮定】、使い捨て認証キー)。Tailnet Lock はこの後にやる。
Mac / iPhone とも同じ tailnet に参加済みで、Docker Desktop が動いていること。

## 1. `.env` を作る

```sh
cd spikes/s6-tailscale
cp .env.example .env
```

`.env` の `TS_AUTHKEY=` の後ろに、`tag:gilkaxa-server` 付きの認証キー(1Password に保存したもの)を貼る。`.env` はコミットしない(`.gitignore` 済み)。このキーをチャットや結果欄に貼らないこと。

## 2. 起動

```sh
docker compose up -d --build
docker compose ps
```

`tailscale` と `hello` の両方が `running` になること。

## 3. ログで指紋を確かめる

```sh
docker compose logs hello
docker compose logs tailscale | tail -20
```

`hello` のログに `SPKI_SHA256_BASE64=...` と `listening on :443` が出る。この指紋を控える(結果欄に貼る)。
`docker compose restart hello` の後も同じ指紋になれば、証明書がボリュームに保存され再利用されている。
管理画面(Machines)に `gilkaxa-s6` が `tag:gilkaxa-server` 付きで現れることも確かめる。

## 4. Mac から確かめる

tailnet 名は管理画面の DNS ページで確認(`<tailnet>.ts.net`)。

```sh
curl -k https://gilkaxa-s6.<tailnet>.ts.net/v1/hello
tailscale ip -4 gilkaxa-s6        # 管理画面の Machines の IP でもよい
curl -k https://100.x.y.z/v1/hello
curl -k https://100.x.y.z/nope    # {"error":"not_found"} と 404
```

期待: `{"min_proto":1,"proto":1,"server_id":"s6-spike","server_version":"s6"}`。
`-k` は自己署名のため。指紋を突き合わせたいときは次のとおり(ログの値と一致すること)。

```sh
openssl s_client -connect 100.x.y.z:443 </dev/null 2>/dev/null | openssl x509 -pubkey -noout \
  | openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | base64
```

## 5. iPhone の Safari で開く

iPhone で Tailscale アプリを有効にし(VPN オン)、Safari で `https://gilkaxa-s6.<tailnet>.ts.net/v1/hello` を開く。
自己署名のため「このサイトは安全ではありません / プライバシー保護が...」の警告が出るのは想定どおり。「詳細を表示」→「このWebサイトを閲覧」で進むと JSON が出る。
IP 直打ち(`https://100.x.y.z/v1/hello`)でも試す。モバイル回線(Wi-Fi オフ)でも試せると良い。

## 6. 判定

| 判定 | 条件 |
| ---- | ---- |
| 合格 | iPhone の Safari で警告を越えた後、`/v1/hello` の JSON が表示される。Mac の curl も通る |
| 不合格 | iPhone から届かない(タイムアウト / 接続拒否)。Mac では届くか否かも記録する |

不合格の主な見立て: ACL がポート 443 を許可していない / `tag` が付いていない / iPhone の VPN がオフ / `docker compose logs tailscale` に認証エラー。

## 7. 失敗時: `tailscale serve` の TCP 転送に切替える

compose の構成のまま、hello を 8443 で待ち受けさせ、tailscale がその TCP を 443 で素通しにする。

1. `compose.yaml` の `hello.environment.LISTEN_ADDR` を `":8443"` に変える。
2. `docker compose up -d --force-recreate hello`
3. TCP 転送を設定する(TLS は hello が終端するので `--tcp` を使う)。

```sh
docker compose exec tailscale tailscale serve --bg --tcp 443 tcp://localhost:8443
docker compose exec tailscale tailscale serve status
```

4. 手順 4 と 5 をやり直し、結果を「結果」欄に別枠で記録する。
(この切替でも動かない場合は、そこで止めて結果を貼る。)

## 8. 片付け

```sh
docker compose down -v          # コンテナとボリューム(Tailscale の状態・証明書)を削除
rm .env                          # 認証キーを残さない
```

Tailscale の管理画面 → Machines → `gilkaxa-s6` → **Delete** でノードを削除する。使い捨てキーを使い切っていなければ管理画面で失効させる。

## 結果(貼り付け欄)

実施日:
Mac / Docker / iPhone iOS の版:
`docker compose logs hello` の SPKI 指紋(1 行):
再起動後も同じ指紋か:

```
Mac の curl(FQDN):

Mac の curl(IP):

```

iPhone Safari(警告 → JSON が出たか。スクリーンショットの有無):
モバイル回線でも届いたか:
`tailscale serve` 切替を行ったか / その結果:
気づいたこと:
