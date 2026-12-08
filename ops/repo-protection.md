# リポジトリの守り(FR-015)

更新を乗っ取られて全家庭が破られることを防ぐための、GitHub リポジトリとコミットの設定。コードの公開そのものは守りを弱めない(安全性は鍵の秘密で守り、サーバーは tailnet の外に出ない)。守る対象は、リポジトリとアカウントを乗っ取られること。
公式: https://docs.github.com/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets 、https://docs.github.com/authentication/managing-commit-signature-verification

## 1. 設定の状態

| 項目 | 状態 | 確認日 |
| ---- | ---- | ------ |
| main の保護(ルールセット「main を守る(FR-015)」) | 有効。削除の禁止・強制 push の禁止・PR 経由だけ(承認 0 人)・必須チェック `server` / `shared-ios` / `lockfiles` | 2026-12-05 |
| コミットとタグへの署名 | SSH の署名鍵(ed25519。パスフレーズ付き)。GitHub に署名用の鍵として登録済み。`e5480d2` で GitHub の検証が `verified=true reason=valid` | 2026-12-05 |
| 署名の必須化(ルールセットの Require signed commits) | **未**。PR #1(署名のないコミットを含む)のマージ後に足す | — |
| シークレット検出・push の差し止め(GitHub) | 有効 | 2026-12-05 |
| GitHub / Apple Developer のアカウントのハードウェアキー・パスキー | **未確認**(人間が各サービスの設定画面で確かめ、ここに記録する) | — |
| CI の外部 Action | コミットのハッシュで固定。`pull_request_target` は使わない。`permissions` を絞る | 2026-12-05 |

## 2. 確かめ方

```bash
# main に効いているルール(deletion / non_fast_forward / pull_request / required_status_checks が並ぶ)
gh api repos/{owner}/{repo}/rules/branches/main --jq '.[].type'

# 署名用の鍵が GitHub に登録されているか
gh api user/ssh_signing_keys --jq '.[].title'

# 直近のコミットに署名があり、GitHub が検証できたか(verified が true)
gh api repos/{owner}/{repo}/commits/<コミット> --jq '.commit.verification | "\(.verified) \(.reason)"'
```

## 3. 署名の運用

- Git の設定: `gpg.format=ssh`、`user.signingkey=~/.ssh/id_ed25519_signing.pub`、`commit.gpgsign=true`、`tag.gpgsign=true`(グローバル)。
- 署名にはエージェントに載った秘密鍵を使う。Mac を再起動したらエージェントから外れるので、`~/.zprofile` の `ssh-add --apple-load-keychain` で載せ直す(パスフレーズは macOS のキーチェーン)。
- 鍵を替える・なくしたときは、GitHub の Settings → SSH and GPG keys の Signing keys から古い鍵を消し、新しい鍵を登録する。
- 署名の必須化のあとは、署名のないコミットを含む PR は main にマージできない。
