# Tailscale の設定(tailnet の作成・ACL・Tailnet Lock・サーバーの登録・家族の招待)

GilKaxa のサーバーは、Tailscale の作る家族専用のネットワーク(tailnet)の中からだけ届く。この文書は、その通り道を最初から作る手順をまとめる(FR-030)。サーバー本体の起動と管理者の導入は `ops/setup.md`。

- 材料: `server/compose.yaml`、`spikes/s6-tailscale/RUNBOOK.md`(S-6 の確認手順)、設計書 §12.3
- Tailscale の画面の名前とボタンの文言は、公式の文書(英語)で 2026-12-19 に確かめた表記で書いた。画面は変わりうるので、合わないときは各章の「公式」の頁を見る。確かめられなかった表記は【要確認】と書いた
- 管理画面(admin console)の入口は `https://console.tailscale.com/admin`

## 守ること(最初に読む)

- **ルーターのポートを開けない**。ポート転送(ポートフォワーディング)・DMZ・UPnP の設定は要らない。Tailscale は家の中から外向きにつなぐだけで動く
- **サーバーを tailnet の外へ公開しない**。Tailscale Funnel(インターネットへの公開)を使わない。`tailscale funnel` を実行しない。Funnel は既定で無効で、有効にするとポリシーに `funnel` の `nodeAttrs` が足される。§2 のポリシーに `nodeAttrs` を書かない
- `server/compose.yaml` に `ports:` を足さない(ホストのポートも公開しない。ADR-007)
- サーバーのノードを他の tailnet の利用者と共有しない(Machines の共有の機能を使わない)
- Tailscale の HTTPS 証明書の機能は使わない。GilKaxa は自前の証明書を持ち、アプリが QR で受け取った指紋に固定する(`ops/setup.md` §3.3)
- 認証キーと Tailnet Lock の無効化用の秘密は、リポジトリ・チャット(AI との会話を含む)・メモアプリに貼らない

## 進める順番

章の番号は他の手順書(`ops/recovery-*.md`)から参照されているので、作業の順番とは一部違う。初めて作るときは次の順に進める。

| 順 | すること | 章 |
| -- | -------- | -- |
| 1 | tailnet を作り、管理者の Mac と iPhone を入れる | §1 |
| 2 | ACL(ポリシー)でサーバーの 443 だけを許す | §2 |
| 3 | サーバー用の認証キーを発行し、サーバーを起動する | §4、`ops/setup.md` §3 |
| 4 | 管理者の端末からサーバーに届くことを確かめる | §6 |
| 5 | Tailnet Lock を有効にする | §3 |
| 6 | 家族を招待する | §5 |

## 1. tailnet の作成

公式: https://tailscale.com/docs/how-to/quickstart 、https://tailscale.com/pricing

用意するもの

- 管理者の ID(Tailscale は自前のパスワードを持たず、外部の ID かパスキーでログインする)。この ID は家族全員の通り道の管理権限になるので、2 段階認証かパスキーで守る
- 管理者の Mac と iPhone(§3 の署名ノードにする。2 台以上が要る。Android は署名ノードにできない)

手順

1. `https://tailscale.com` を開き、**Get Started** を選ぶ。
2. **Sign up with your identity provider** の頁でログインする。`@gmail.com` のような公開のメールの ID で登録すると Personal プラン(無料。利用者 6 人まで。非商用)になる。独自ドメインのメールで登録すると Enterprise の 14 日間の試用になるので、家族用には公開のメールの ID を使う。
3. **Welcome to Tailscale** の頁で **Personal use** を選ぶ。
4. **Let's add your first device** の頁の案内に従い、Mac に Tailscale を入れ、tailnet を作ったのと同じ ID でログインする。
5. **Next, add a second device** の頁の案内に従い、iPhone にも入れる(iPhone の入れ方は §5.2 と同じ)。
6. **Take me home** を選ぶと管理画面に移る。

作った後に確かめること

- 管理画面の **Machines** に Mac と iPhone が出ている。
- 管理画面の **DNS** の頁で、tailnet の DNS 名(`<tailnet>.ts.net` の形)を控える。`server/.env` の `GILKAXA_PUBLIC_HOST` は `<TS_HOSTNAME>.<tailnet>.ts.net` になる(既定なら `gilkaxa.<tailnet>.ts.net`)。
- MagicDNS が有効(2022-10-20 以降に作った tailnet は既定で有効。無効なら同じ **DNS** の頁で有効にする)。
- Personal プランの人数(6 人)に家族が収まる。Tailnet Lock は Personal と Enterprise のプランで使える。プランの条件は変わりうるので、料金の頁で確かめる。

## 2. ACL(家族の端末からサーバーの待受ポートだけを許す)

公式: https://tailscale.com/docs/features/access-control/acls 、https://tailscale.com/docs/reference/syntax/policy-file 、https://tailscale.com/docs/features/tags

新しい tailnet は、全端末が全端末の全ポートへつながれる(既定は「すべて許可」)。これを、家族の端末から GilKaxa のサーバーの 443 番だけに絞る。

1. 管理画面の **Access controls** の頁を開く。最初は **Visual editor** のタブが選ばれているので、**JSON editor** に切り替える。
2. 今の内容を控える(戻せるように、手元のファイルへ写す)。
3. 内容を次のものに置き換えて保存する。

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

- `acls` に書いていない通信はすべて拒否される(家族の端末どうし、サーバーの他のポート、サーバーから家族の端末)。
- `autogroup:member` は tailnet のメンバー全員(§5 で招待した家族を含む)。`autogroup:admin` は管理者の役割の利用者。
- 443 は compose の `GILKAXA_LISTEN_ADDR=":443"` と合わせてある。compose 側を変えるなら ここも変える。
- compose の tailscale コンテナは `--advertise-tags=tag:gilkaxa-server` で参加する(`TS_EXTRA_ARGS`)。タグの名前を変えるなら、ここ・compose・§4 の認証キーの 3 か所をそろえる。
- 置き換える前の既定の内容にあった行(すべて許可の行、`ssh` の節など)は残さない。GilKaxa は Tailscale SSH を使わない。
- `nodeAttrs` は書かない(Funnel を有効にしないため。「守ること」)。
- 公式は新しい書き方(`grants`。同じ規則は `"ip": ["tcp:443"]` で書く)を勧めている。`acls` は今後も使えると明記されており、この手順書は S-6 で動作を確かめた `acls` で書く。【要確認】既定のポリシーが `grants` で書かれている tailnet で、上の内容に置き換えて保存できること(H19 の検証で確かめる)。

## 3. Tailnet Lock

公式: https://tailscale.com/docs/features/tailnet-lock

有効にすると、新しい端末は **信頼する端末(署名ノード)の署名が無いと tailnet に入れない**。Tailscale 社が侵害されても、不正な端末を勝手に参加させられない(脅威 T-03)。§6 の確認が通ってから、**家族を招待する前** に有効にする。

前提

- 署名ノードにする端末が 2 台以上(管理者の Mac と iPhone)。Tailscale は 1.46.1 以降。Android は署名ノードにできない。
- Tailnet Lock と「端末の承認(device approval)」は同時に使えない。
- 管理画面にログインしている tailnet と、署名ノードの端末が入っている tailnet が同じであること。

有効にする

1. 管理画面の **Device management** の頁(`https://console.tailscale.com/admin/settings/device-management`)で **Enable Tailnet Lock** を選ぶ。
2. **Add signing nodes** の欄で **Add signing node** を選び、Mac と iPhone を選ぶ。
3. **Configure disablement options** の欄の **Send disablement secret to Tailscale support** は、オフのままにする(オンにすると Tailscale 社が Lock を外せる秘密を持つ。Tailscale 社を信頼しないための機能なので預けない。その代わり、手順 5 の秘密をなくすと元に戻せない)。
4. **Run command from signing node** の欄の `tailscale lock init ...` を写し、Mac のターミナルで実行する。【要確認】Mac の Tailscale アプリの入れ方によって、ターミナルの `tailscale` コマンドの使い方が違う(公式の「Tailscale CLI」の頁で確かめる)。
5. **無効化用の秘密(disablement secret)が 10 個、このときだけ表示される**(外すのに要るのは 1 個)。紙に印刷してリカバリーキットと同じ場所に保管し、パスワード管理アプリにも保存する。
6. 確かめる: Mac で `tailscale lock status` を実行し、有効であることと、信頼済みの鍵に Mac と iPhone が出ることを見る。サーバーでも同じ一覧になる(`docker compose exec tailscale tailscale lock status`)。

有効にした時点で tailnet に居る端末(サーバーを含む)は、自動で署名済みになる。

新しい端末に署名する(家族の端末を足すたびに行う)

1. 管理画面の **Machines** で、**Locked out** の印が付いた端末を選ぶ。
2. **Sign machine** を選ぶ。
3. 出てきた画面のタブから選ぶ。
   - **Desktop**: いま開いている Mac が署名ノードなら **Sign this node**
   - **Mobile**: 署名ノードの iPhone で QR を読む
   - **CLI**: `tailscale lock sign nodekey:...` を写し、署名ノードの Mac のターミナルで実行する

サーバーのコンテナを作り直すときは、署名済みの認証キーを使う(§4)。

## 4. サーバーの登録(認証キー `TS_AUTHKEY`)

公式: https://tailscale.com/docs/features/access-control/auth-keys

サーバーは、人がログインする代わりに認証キーで tailnet に入る。先に §2 を済ませる(タグの持ち主がポリシーに無いと、タグ付きのキーを作れない)。

1. 管理画面の **Keys** の頁(`https://console.tailscale.com/admin/settings/keys`)で **Generate auth key** を選ぶ。
2. 次のとおり設定して **Generate key** を選ぶ。

| 項目 | 設定 | 理由 |
| --- | --- | --- |
| Description | `gilkaxa-server` など | 用途が分かるように |
| Reusable | オフ | 1 回だけ使えるキーにする(使うと自動で失効する)。再利用できるキーは盗まれたときの被害が大きい |
| Expiration | 短く(1〜90 日で選べる。すぐ使うなら 1 日) | 使うまでの期限。**参加した後にキーの期限が切れても、サーバーは tailnet に居続ける** |
| Ephemeral | オフ | オンだとサーバーが止まるたびに tailnet から消える |
| Pre-approved | オン | 端末の承認を使っている tailnet 向けの設定。公式の署名済みキーの手順(下)が「pre-approved のキーを作る」としているのでオンにする |
| Tags | `tag:gilkaxa-server` | §2 の規則が効くようにする。compose の `--advertise-tags` と同じ名前 |

3. Tailnet Lock が有効なら、署名ノード(Mac)でキーに署名する。まだ有効にしていない(初めての構築)なら、この手順は飛ばす。

```bash
export AUTH_KEY="<発行したキー>"
tailscale lock sign $AUTH_KEY
```

4. 発行したキー(署名したなら、出力された署名済みのキー)を `server/.env` の `TS_AUTHKEY` に入れる。
5. サーバーを起動する(`ops/setup.md` §3)。管理画面の **Machines** に `TS_HOSTNAME` の名前のノードが `tag:gilkaxa-server` 付きで出る。

キーとノードの期限

- タグ付きで参加したノードは、ノードの鍵の期限(既定 180 日)が既定で無効になる。サーバーは定期的な再ログインなしで動き続ける。Machines でサーバーの行に鍵の期限が出ていないことを確かめる(【要確認】期限の表示の表記)。出ていたら、その行の右端のメニューから **Disable Key Expiry** を選ぶ。
- tailscale コンテナは状態を `ts-state` ボリュームに持つ(`TS_STATE_DIR`)。ボリュームが残っていれば、再起動で認証キーは使い直さない。【要確認】ボリュームを消して作り直すときは新しいキーが要る(1 回だけ使えるキーは使用済みのため。`ops/recovery-server.md` の検証で確かめる)。
- キーが漏れた疑いがあるときは、**Keys** の頁でそのキーを **Revoke** する。キーを失効させても、そのキーで入ったノードは tailnet に残る。ノードも外すなら **Machines** で削除し、新しいキーで作り直す。
- キーの表示は発行のときだけ。なくしたら作り直す。使う場所は `server/.env`(権限 600)だけ。

## 5. 家族の招待

公式: https://tailscale.com/docs/features/sharing/how-to/invite-any-user 、https://tailscale.com/docs/install/ios

家族は 1 人ずつ自分の ID で tailnet に入る(1 つの ID を複数人で使い回さない)。GilKaxa の招待(アプリの QR)とは別のもので、こちらが先に要る。

### 5.1 管理者が招待を作る

1. 管理画面の **Users** の頁で **Invite external users** を選ぶ。
2. メールで送るなら、相手のメールアドレスを入れ、役割を選んで **Invite**。リンクで渡すなら **Copy invite link** のタブで役割を選び、**Generate & copy invite link**。
   - 役割は管理者ではない一般のもの(Member)にする。【要確認】役割の選択肢の表記
3. リンクは 1 回だけ使え、使われなければ 30 日で失効する。家族本人にだけ渡す。

### 5.2 家族が iPhone に Tailscale を入れる

1. 受け取ったリンクを Safari で開き、自分の ID(またはパスキー)でログインする。
2. App Store から Tailscale を入れる(iOS 16.0 以降)。
3. アプリを開いて **Get Started** を選び、VPN 構成の追加を許可する。通知も許可する(再ログインが要るときに知らせるため)。
4. **Log in** を選び、手順 1 と同じ ID でログインする。
5. アプリの接続をオンにする。【要確認】スイッチの表記(H19 の検証で、実際の画面の名前に直す)

### 5.3 管理者が受け入れる

1. 管理画面の **Users** に家族が、**Machines** に家族の iPhone が出る。
2. Tailnet Lock が有効なら、その iPhone に **Locked out** の印が付く。§3 の「新しい端末に署名する」を行う。署名するまで、その iPhone はサーバーに届かない。
3. 家族の iPhone で §6 の確認(Safari で `/v1/hello`)を行う。
4. ここまで済んだら、GilKaxa の招待に進む(管理者のアプリで招待の QR を出す)。

知っておくこと

- 家族の端末は、ノードの鍵の期限(既定 180 日)ごとに Tailscale への再ログインが要る。期限が近づくと Tailscale アプリが通知する。切れると GilKaxa は同期できなくなる(端末の中のデータは見られる)。再ログインすれば戻る。Tailnet Lock の署名はやり直さなくてよい。
- 家族を tailnet から外すときは、**Users** でその利用者を、**Machines** でその端末を削除する。GilKaxa 側の端末の無効化(`ops/recovery-device.md`)も行う。

## 6. 確認

管理者の Mac(Tailscale に接続した状態)で行う。

```bash
tailscale status                                    # 自分の端末とサーバーが見える
curl -k https://<GILKAXA_PUBLIC_HOST>/v1/hello      # JSON(proto / server_id / server_version など)が返る
tailscale lock status                               # §3 の後。Tailnet Lock が有効
```

- `-k` は、サーバーの証明書が自己署名のため(アプリは指紋で確かめる。`curl` では確かめない)。
- iPhone では、Tailscale を接続した状態で Safari から `https://<GILKAXA_PUBLIC_HOST>/v1/hello` を開く。自己署名のため警告が出るのは想定どおりで、警告を越えると JSON が出る。Wi-Fi を切ったモバイル回線でも試す。
- ACL が効いていることの確認: 家族の端末から管理者の Mac など、サーバー以外の端末へはつながらない。

## 7. うまくいかないとき

### 7.1 端末からサーバーに届かない

上から順に確かめる。

| 確かめること | 方法 | 直し方 |
| --- | --- | --- |
| 端末の Tailscale が接続している | 端末の Tailscale アプリ | 接続をオンにする。ログインを求められたら再ログインする(§5 の「知っておくこと」) |
| 端末が tailnet に居て、締め出されていない | 管理画面の **Machines**。**Locked out** の印 | §3 の「新しい端末に署名する」 |
| サーバーのコンテナが動いている | ホストで `docker compose ps`(`server/` で実行) | `docker compose up -d` |
| サーバーが tailnet に居る | `docker compose exec tailscale tailscale status`、管理画面の **Machines** | §7.2 |
| サーバーにタグが付いている | **Machines** のサーバーの行に `tag:gilkaxa-server` | タグ付きのキーで作り直す(§7.3)。認証キーで入ったノードのタグは `--advertise-tags` だけでは変えられない |
| 名前が合っている | **Machines** のサーバーの名前と `GILKAXA_PUBLIC_HOST` の先頭 | `gilkaxa-1` のように番号が付いていたら、古いノードが残っている(`ops/setup.md` §3.2) |
| ACL が 443 を許している | **Access controls** の内容が §2 と同じ | §2 |
| 名前ではなくアドレスなら届くか | `docker compose exec tailscale tailscale ip -4` のアドレスで `curl -k https://<アドレス>/v1/hello` | 届くなら名前の問題。**DNS** の頁で MagicDNS が有効かを見る |

### 7.2 セルフチェックの「Tailscale の接続」が異常になった

管理者のアプリかメールに「サーバーが Tailscale につながっていません(tailnet のアドレスがありません)」と出たとき(`ops/setup.md` §7)。この判定は、サーバーに tailnet のアドレスが付いているかだけを見ている。

```bash
cd server
docker compose ps                                   # tailscale と gilkaxad が running か
docker compose logs --tail 100 tailscale            # 認証やログインの失敗が出ていないか
docker compose exec tailscale tailscale status      # 状態と、ログインを求める表示が無いか
docker compose exec tailscale tailscale ip -4       # 100. で始まるアドレスが出るか
```

| 見えたもの | 見立て | 直し方 |
| --- | --- | --- |
| `tailscale` が止まっている・再起動を繰り返す | コンテナの異常 | `docker compose up -d`。`/dev/net/tun` が使えるホストか(`ops/setup.md` §1) |
| ログに認証の失敗、または `tailscale status` がログインを求める | 状態(`ts-state`)が失われた・ノードが管理画面で削除された・キーが使用済みか期限切れ | §7.3 |
| 管理画面の **Machines** でサーバーに鍵の期限切れの表示(【要確認】表記) | ノードの鍵の期限が有効になっていた | その行のメニューで **Disable Key Expiry**(§4)。戻らなければ §7.3 |
| 管理画面でサーバーに **Locked out** | Tailnet Lock の署名が無い | §3 の「新しい端末に署名する」 |
| アドレスは出るのに異常のまま | 次のセルフチェック(既定 1 時間ごと)で直る | 急ぐなら `docker compose restart gilkaxad` |

- 認証キーの期限が切れただけでは、参加済みのサーバーは切れない(§4)。キーを疑う前に、上の表を上から確かめる。
- 逆に、セルフチェックが正常でも届かないことがある(ACL の誤り、端末側の問題)。そのときは §7.1。

### 7.3 サーバーを tailnet に入れ直す

1. 管理画面の **Machines** に古いサーバーのノードが残っていれば削除する(名前の衝突を避ける)。
2. §4 で新しい認証キーを発行する(Tailnet Lock が有効なら署名する)。
3. `server/.env` の `TS_AUTHKEY` を新しいキーに置き換える。
4. tailscale の状態だけを消して作り直す。

```bash
cd server
docker compose down                       # -v は付けない
docker volume ls | grep ts-state          # ボリュームの名前を確かめる(例: server_ts-state)
docker volume rm <上で確かめた名前>
docker compose up -d
```

- **`docker compose down -v` は使わない**。`gilkaxad-data`(保管庫のデータ・証明書)まで消える。
- gilkaxad は tailscale コンテナのネットワークに載っているので、2 つを一緒に作り直す(上の手順のとおり)。
- 作り直しても、サーバーの証明書(指紋)と `GILKAXA_PUBLIC_HOST` は変わらないので、家族の端末の設定は変えなくてよい。§6 で確かめる。

### 7.4 Tailnet Lock を外したい・署名ノードを失った

- 外すには、§3 で保管した無効化用の秘密が 1 個要る。**Device management** の頁で **Disable Tailnet Lock** を選び、秘密を入れる。使った秘密は公開されたものとして扱う(有効にし直すと新しい秘密が出る)。
- 署名ノードが 1 台だけになったら、残った 1 台で新しい端末の Tailnet Lock の鍵を足す(`tailscale lock add tlpub:...`)。手順は公式の「Add a signing node」。
- 家全体の被災は `ops/recovery-disaster.md`。

## 8. Headscale

未対応。M3 以降。

## 9. 記録欄

| 項目 | 内容 |
| --- | --- |
| tailnet の DNS 名 | |
| ACL を §2 の内容にした日 | |
| Tailnet Lock を有効にした日 | |
| 署名ノード(2 台以上) | |
| 無効化用の秘密の保管場所(場所だけ。値は書かない) | |
| 認証キーの発行日・期限 | |
| 家族の招待(人数・日付) | |
