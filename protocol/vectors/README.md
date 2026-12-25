# protocol/vectors — 相互運用テストベクタ

Go(サーバー: T12)と Kotlin(クライアント: T30 / T39)が**同じ JSON を読んで**、同じ結果になることを確認するためのベクタ。
値はすべて **libsodium 本体**(PyNaCl 1.5.0 が同梱する libsodium 1.0.18-stable)で生成した。本物の秘密は入っていない(固定シードのテスト値のみ)。例外は `totp.json` で、HMAC を Python 標準の `hmac` / `hashlib` で計算し、RFC 6238 / RFC 4226 の表と一致することを生成時に確認する(libsodium は HMAC-SHA1 を持たない。ADR-005)。`check.py` は `openssl` の HMAC で再計算する。`passkey.json` も例外で、P-256(ES256)を生成スクリプト内の素朴な実装で計算し、RFC 6979 付録 A.2.5 の表と一致することを生成時に確認する(libsodium は P-256 を持たない)。`check.py` は `openssl` で鍵を読み、公開鍵を導き、署名を検証する。

## ファイル

| ファイル(`kind`) | 内容 | 主な利用者 |
| ------------------ | ---- | ---------- |
| `request_signature.json` | リクエスト署名の canonical とヘッダ値(正例 6 + 負例 5) | Go: 検証 / Kotlin: 署名 |
| `enroll_signature.json` | `enroll-device` の account_auth 署名の署名対象 | Go: 検証 / Kotlin: 署名 |
| `e_wrap.json` | パスワード → k1 → SKx → AK → wrapKey / authSeed → `E_wrap(personal_sk)`(正例 3 + 負例 3) | Kotlin |
| `admin_sign_wrap.json` | 管理者署名鍵の AK 包み `member.admin_sign_wrap`(E_wrap と同じ封筒で AD だけが違う。正例 1 + 負例 4) | Kotlin |
| `recovery_wrap.json` | 復旧コード RC → `RCm` → `K_rc_wrap` / `K_rc_auth` → `K_rcsk_wrap`(SK を混ぜる。ADR-016)→ `member.recovery_wrap`(member 72B / admin 104B。正例 2 + 負例 9。AD の取り違え・別の SK・RC だけの鍵を含む) | Kotlin |
| `recover_signature.json` | `POST /v1/auth/recover` の署名対象(新しい資格情報のハッシュを束縛。正例 2 + 負例 8) | Go: 検証 / Kotlin: 署名 |
| `credentials_change.json` | `PUT /v1/me/credentials` の `current_auth_sig`(現在のパスワードを知っている証明)の署名対象(正例 4 + 負例 11) | Go: 検証 / Kotlin: 署名 |
| `auth_challenge.json` | 未知メンバーに返す偽ソルトと偽 `recovery_wrap`(正例 4) | Go |
| `item_aead.json` | アイテム AEAD の AD 結合とパディング(正例 5 + 負例 6) | Kotlin |
| `seal.json` | `crypto_box_seal` の入出力(正例 2 + 負例 3) | Kotlin(開く側) |
| `version_sequence.json` | 版管理: `base_version` / `version` / `seq` / 409 / 403 / tombstone の操作列(5 シナリオ) | Go: サーバーの結合テスト |
| `rollback_detection.json` | クライアント受信側の版・seq の逆行検出 | Kotlin(同期エンジン) |
| `proto_negotiation.json` | `X-GK-Proto` の受理判定(200 / 426)とクライアントの表示判定 | Go + Kotlin |
| `approve_signature.json` | メンバー承認(`approve`)の署名対象(管理者署名鍵が `member_id` と `personal_pk` を束縛。正例 3 + 負例 7: 別のメンバー・別の鍵・1 ビット改ざん・別の署名鍵・別の用途の接頭辞) | Go: 検証 / Kotlin: 署名・検証 |
| `restore_declaration.json` | サーバー復元の宣言(管理者署名)の署名対象と確認コード(正例 5 + 負例 8: 別の server_id / restore_id / base_restore_id、head_seq・declared_at の改ざん、別の鍵、別の接頭辞) | Kotlin: 署名・検証 / Go: 確認コード |
| `restore_acceptance.json` | `restore_id` と宣言に対する端末の判定(通常 / 確認待ち / 拒否 / 受け入れ。18 件) | Kotlin(同期エンジン) |
| `totp.json` | TOTP(RFC 6238 付録 B の 18 件)と HOTP(RFC 4226 付録 D の 10 件)、境界 7 件(時刻 0・周期の切り替わり・60 秒周期・7 桁・先頭が 0)。HMAC は OS 標準(ADR-005) | Kotlin |
| `passkey.json` | パスキー(WebAuthn。ADR-019)。登録の authenticatorData・COSE 公開鍵・attestationObject(3 件)、利用の署名対象と ES256 の署名(2 件)、署名の検証(正例 3 = RFC 6979 付録 A.2.5 の 2 件を含む + 負例 6)、保存しない鍵(6 件)。署名は OS 標準(ADR-005) | Kotlin |
| `vault_key_wrap_v2.json` | 共有の保管庫の鍵の包み(ADR-020)。送り主つき・文脈つきの `crypto_box`(正例 4 + 負例 10: 別の保管庫・別の世代・送り主の偽り・サーバーが作った包み・別の宛先・改ざん・別の接頭辞・文脈なし・M1 の匿名の包み) | Kotlin |
| `member_roster.json` | メンバーの名簿(ADR-020)。管理者署名の署名対象(正例 5 + 負例 12: 表示名の入れ替え・状態・公開鍵・人数・版・server_id の改ざん、別の鍵、並べ方、別の接頭辞)、端末の受け入れ判定(9 件)、包みの送り主の規則 `wrap_sender`(正例 8 + 負例 8) | Kotlin: 署名・検証 |
| `key_rotation.json` | 保管庫の鍵の世代(ADR-020)。サーバーの書き込みの判定(20 件: 世代の食い違いは 409 `stale_key_generation`。版の食い違いが先。封じ直しの印の付けられない書き込みは 400)、端末の世代の受け入れ(6 件: 逆行を拒む)、封じ直しの版の扱い(8 件)、世代の違う鍵で開けないこと(正例 2 + 負例 3) | 両側(サーバーは `server_write`) |
| `family_recovery_wrap.json` | 家族リカバリーの封筒(ADR-004 改訂)。RS からの鍵の導出と `family_wrap`(member 72 / admin 104 バイト。正例 2)、開けないこと(負例 11: 片方の断片だけ・0 の RS・別の RS・別のアカウント・`recovery_wrap` / `E_wrap` / `admin_sign_wrap` の AD の取り違え・改ざん) | Kotlin |
| `family_recovery_share.json` | 家族リカバリーの断片。XOR の分割と合成(3)、承認者宛ての包み(正例 2 + 負例 7)、一時公開鍵宛ての包み直し(正例 1 + 負例 7。サーバーが自分の鍵で作った包みを含む)、サーバーの断片の封(`crypto_box_seal`。正例 1 + 負例 6)、受け取った材料を名簿で確かめる手順 `collect_verify`(正例 2 + 負例 9。サーバーが 3 つの材料を全部偽造する場合を含む)、通しの復旧(1) | 両側(サーバーは `server_seal`) |
| `family_recovery_complete.json` | 家族リカバリーの完了の署名対象(正例 2 + 負例 13: 要求・端末・資格情報・復旧コードのすり替え、片方の断片だけの鍵、別の接頭辞)と、照合の文字列(5 件)、設定の変更の `current_auth_sig` の署名対象 `config_sign`(正例 2 + 負例 10)、取り消しの `old_auth_sig` の署名対象 `undo_sign`(正例 1 + 負例 4) | 両側(サーバーは `sign`) |
| `family_recovery_state.json` | 家族リカバリーの要求の状態(35 件: 48 時間より前は渡さない・停止の後は渡さない・7 日で失効・同時に 1 件。`config_removed` = その操作で本人の設定が消えるか: 完了・断片を渡した後の停止・断片を渡したままの失効) | 両側(サーバーは実際の API でたどる) |
| `item_retention.json` | アイテムの版の保持と、封じ直しの版の元の更新者・更新日時(ADR-020 判断 5 / R-5)。サーバーの削除ジョブが消す版 `server_purge`(12 件: 履歴・古い世代の版・ゴミ箱の 30 日)、サーバーが封じ直しの版に持たせる値 `server_reseal`(3 件)、端末の表示 `display`(7 件) | 両側(サーバーは `server_purge` を実際の DB で、`server_reseal` を関数でたどる。端末は `display`) |
| `schema/vector-file.schema.json` | 全ファイル共通の JSON Schema(draft 2020-12)。`kind` で本文の形が決まる | 両側(任意) |

## 形式

```jsonc
{ "format_version": 1, "kind": "...", "description": "...", "encoding": "...", "source": ["..."],
  "generator": {"script": "...", "library": "..."},
  "vectors": [ { "id": "...", "mode": "...(種類による)", "description": "...", "source": "出典", "input": {...}, "expected": {...} } ] }
```

- バイナリは小文字 16 進(`*_hex`)または標準 Base64(`*_b64`)。`*_utf8` は UTF-8 文字列。UUID は小文字ハイフン区切り。整数は JSON の数値(`version` は 2^53 未満)。
- `passkey` の `mode` は `registration` / `assertion` / `verify` / `key_rejected`。`assertion` の `signature_der_hex` は RFC 6979 の決定論的な署名で、乱数の k を使う実装の出力とは一致しない(検証できることを確かめる)。
- `mode` を持つ種類(`e_wrap` / `item_aead` / `seal`)は、正例(`derive_and_wrap` / `encrypt` / `seal_open`)と負例(`open_fails`: 復号が失敗すること)がある。
- `request_signature` の `signature_verifies: false` は負例(`signature_hex` は変更前の入力に対する署名。検証は失敗しなければならない)。
- 負例では **例外 / 検証失敗が起きること**を確認する(値の比較ではない)。

## 各ベクタの使い方

- **request_signature**: `input` から canonical(`method\npath_and_query\nsha256hex(body)\nts\nnonce_b64\nproto`、末尾改行なし)を組み立てて `expected.canonical_utf8` と一致すること。`device_seed_hex` から `crypto_sign_seed_keypair` した鍵で署名して `signature_hex` と一致すること(Ed25519 は決定論)。`signature_verifies` どおりに `crypto_sign_verify_detached` が true / false になること。
- **e_wrap(`derive_and_wrap`)**: パスワードを NFC 正規化 → 前後の空白(SPACE / TAB / LF / CR)除去 → UTF-8 → `crypto_pwhash`(Argon2id13、`kdf_params`)で k1。以降は付録 A.2 のとおり。`wrap_nonce_hex` を使って AEAD し、`e_wrap_hex`(nonce ‖ ct ‖ tag)と一致すること。`ewrap-a2-target` は ops 3 / 256 MiB で重いので、遅い環境では省略してよい(1 回は通す)。
- **admin_sign_wrap(`wrap`)**: `wrap_key_hex` と `wrap_nonce_hex` で `admin_sign_seed_hex` を AEAD し、AD は `"GKX-ADMINSIGN-v1" ‖ account_id(ASCII)`。結果が `admin_sign_wrap_hex`(nonce ‖ ct ‖ tag、72 バイト)と一致すること。同じ入力を E_wrap の AD(`ewrap_ad_hex`)で包むと `envelope_under_ewrap_ad_hex` になり、上とは異なること。`open_fails` は `open_with_ad`(`admin_sign` / `ewrap`)の AD で開こうとして失敗すること(封筒の取り違え防止)。
- **recovery_wrap(`derive_and_wrap`)**: `RCm = BLAKE2b-256(key = RC(16B), msg = "GKX-RC-v1" ‖ accountId(ASCII))`、`K_rc_wrap = crypto_kdf_derive_from_key(RCm, 1, "GKXrcwr1")`、`K_rc_auth = …(RCm, 2, "GKXrcau1")`(これは Ed25519 の種。公開鍵が `recovery_auth_pk`)、`K_rcsk_wrap = BLAKE2b-256(key = K_rc_wrap, msg = "GKX-RCSK-v1" ‖ SK(16B))`(`secret_key_hex`。包みの鍵。ADR-016)。`wrap_nonce_hex` で `pt`(個人秘密鍵 32B。管理者は続けて管理者署名鍵の種 32B)を AEAD し、AD は `"GKX-RECOVERY-v1" ‖ accountId(ASCII)`。結果(nonce ‖ ct ‖ tag)が `recovery_wrap_hex`(member 72B / admin 104B)と一致すること。`open_fails` は `open_with_ad`(`recovery` / `ewrap` / `admin_sign`)の AD と `wrap_key_hex` で開けないこと(E_wrap・admin_sign_wrap との取り違え、別アカウント、別の RC、別の SK、SK を混ぜる前の `K_rc_wrap`、改ざん)。
- **recover_signature**: `credentials` の canonical(`kdf_salt_b64`・`alg:opslimit:memlimit`・`account_auth_pk_b64`・`e_wrap_personal_sk_b64`・`admin_sign_wrap_b64` または空を LF で連結)の SHA-256 hex を、`"GKX-RECOVER-v1\n" ‖ member_id ‖ "\n" ‖ challenge_b64 ‖ "\n" ‖ device_id ‖ "\n" ‖ device_sign_pk_b64 ‖ "\n" ‖ sha256hex` の末尾に入れて UTF-8 にする。署名鍵は RC と member_id から導く K_rc_auth の Ed25519 で、`signature_verifies` どおりに検証が通ること(負例は入力を 1 か所変えるか、別の RC の鍵・enroll の署名対象で署名したもの)。
- **credentials_change**: `credentials`(あれば)の canonical は recover と同じ 5 要素(LF 連結、`admin_sign_wrap` が無ければ最後は空)、`recovery`(あれば)の canonical は `recovery_wrap_b64 ‖ "\n" ‖ recovery_auth_pk_b64`。無い側は空文字列として SHA-256 を取る(`sha256hex("")`)。署名対象は `"GKX-CREDCHANGE-v1\n" ‖ member_id ‖ "\n" ‖ device_id ‖ "\n" ‖ sha256hex(credentials canonical) ‖ "\n" ‖ sha256hex(recovery canonical)`(UTF-8、末尾改行なし)。署名鍵は `current_auth_seed_hex`(現在の account_auth = 旧 AK から導いた authSeed)の Ed25519 で、`signature_verifies` どおりに検証が通ること(負例は入力を 1 か所変える、別の鍵で署名する、enroll の署名対象で署名する)。
- **auth_challenge**: `kdf_salt = BLAKE2b-128(key = server_secret, msg = "GKX-FAKESALT-v1" ‖ member_id(ASCII))`(`crypto_generichash`、出力 16 バイト)が `kdf_salt_hex` と一致すること。偽 `recovery_wrap`(`recovery-challenge` が未知メンバーに返す値)は、長さ = `SHA-256(member_id の ASCII)` の最終バイトの最下位ビットが 1 なら 104、0 なら 72、本体 = `BLAKE2b-512(key = server_secret, "GKX-FAKERECOVERY-v1" ‖ member_id ‖ 0x00) ‖ BLAKE2b-512(同 ‖ 0x01)` の先頭(長さ)バイトで、`fake_recovery_wrap_hex` と一致すること。
- **item_aead(`encrypt`)**: AD を作り、`sodium_pad`(ブロック 32)した平文を `nonce_hex` で暗号化して `blob_hex`(nonce ‖ ct ‖ tag)と一致すること。その blob を開くと `padded_plaintext_hex` になり、`sodium_unpad` で `plaintext_utf8` に戻ること。
- **seal**: `recipient_seed_hex` から `crypto_box_seed_keypair` で受信者の鍵を作り、`sealed_hex` を `crypto_box_seal_open` で開くと `message_hex` に戻ること。
- **version_sequence**: 空のサーバー(1 保管庫)に `steps` を順に適用し、各 `expected`(`status` / `version` / `seq` / `error_code` / `latest`)と最終の `histories`(`GET .../versions` と同じ version 降順)が一致すること。`seq` は全アイテム通しで 1 から増える。403 と 404 と 409 では版も seq も進まない。
- **rollback_detection**: `received_version < known_item_version` または `received_seq < known_cursor` なら `warn_rollback`、それ以外は `apply`。
- **approve_signature**: 署名対象は `"GKX-APPROVE-v1\n" ‖ member_id(ASCII) ‖ "\n" ‖ personal_pk(生 32 バイト)`(`message_hex` と一致すること。生バイトを含むので UTF-8 文字列では持たない)。`admin_sign_seed_hex` の Ed25519 鍵で署名して `signature_hex` と一致し(正例)、`signature_verifies` どおりに検証が通る / 失敗すること。
- **restore_declaration**: 署名対象は `"GKX-RESTORE-v1\n" ‖ server_id ‖ "\n" ‖ restore_id ‖ "\n" ‖ base_restore_id ‖ "\n" ‖ head_seq ‖ "\n" ‖ declared_at`(UTF-8、ID は 16 進 32 文字の文字列のまま、整数は 10 進、末尾改行なし)で、`message_utf8` と一致すること。`admin_sign_seed_hex` の Ed25519 鍵で署名して `signature_hex` と一致し(正例)、`signature_verifies` どおりに検証が通る / 失敗すること。`confirm_code` は `SHA-256("GKX-RESTORE-CODE-v1\n" ‖ server_id ‖ "\n" ‖ restore_id ‖ "\n" ‖ base_restore_id ‖ "\n" ‖ head_seq)` の先頭 10 バイトを Crockford Base32(大文字 16 文字)にして 4 文字ごとにハイフンで区切った値(サーバーの `gilkaxad restore` と管理者の端末が同じ値を出す)。
- **restore_acceptance**: `server.restore_id == local.restore_id` なら、`head_seq >= max(cursor, restore_head_seq)` で `proceed`、小さければ `reject`(`head_seq_regress`。宣言があっても同じ)。違うとき、宣言が無ければ `pending`。宣言があれば次の順に検査し、最初に外れた理由で `reject`: `server_id_mismatch` → `restore_id_mismatch`(宣言とサーバーの提示)→ `bad_signature` → `declaration_replayed`(`declared_at <= declared_at_floor`)→ `declared_at_in_future`(`declared_at > now + 86400`)→ `older_than_declared`(`server.head_seq < declaration.head_seq`)。すべて通れば `accept` で、`cut_seq` は `base_restore_id == local.restore_id` なら宣言の `head_seq`、違えば 0、`new_cursor = min(cursor, cut_seq)`。
- **vault_key_wrap_v2(`wrap`)**: `sender_seed_hex` / `recipient_seed_hex` から `crypto_box_seed_keypair` で鍵を作り、平文 `"GKX-VKWRAP-v2" ‖ vault_id(16B) ‖ key_generation(u64 ビッグエンディアン) ‖ VK(32B)`(69 バイト。`plaintext_hex`)を `nonce_hex` と `crypto_box_easy(平文, nonce, 宛先の公開鍵, 送り主の秘密鍵)` で封じ、`nonce ‖ 箱` が `wrapped_vk_hex`(109 バイト)と一致すること。開く側は `crypto_box_open_easy(箱, nonce, 送り主の公開鍵, 宛先の秘密鍵)` の後、接頭辞・保管庫 ID・世代が期待どおりであることを確かめてから末尾 32 バイトを VK として使う。送り主の公開鍵は、名簿(`member_roster`)で確かめた `wrapped_by` のメンバーのものを使う。`open_fails` は `reason` どおりに失敗すること(`box_open_failed`: 長さが 109 でない・箱が開かない / `context_mismatch`: 箱は開くが文脈が違う)。
- **member_roster(`sign`)**: 署名対象は UTF-8 の行を LF でつないだもの(末尾改行なし): `GKX-ROSTER-v1`、`server_id`、`version`(10 進)、人数(10 進)、続けてメンバーごとに `member_id`、`personal_pk_b64`、`status`、表示名の UTF-8 の Base64 の 4 行。メンバーは `member_id` の昇順に並べ直す(`roster-unsorted-input` は並べ直した結果が同じ署名になることの確認)。`message_utf8` と一致し、`admin_sign_seed_hex` の Ed25519 鍵で署名して `signature_hex` と一致し(正例)、`signature_verifies` どおりに検証が通る / 失敗すること。`member_id` が重複する名簿は受け入れない。
- **member_roster(`acceptance`)**: 検査の順は `server_id_mismatch`(端末が固定している値と違う)→ `bad_signature` → 版。版が受け入れ済み(`accepted_version`。無ければ 0)より小さければ `reject`(`roster_rollback`)、大きければ `accept`、同じなら署名が同じとき `unchanged`、違うとき `reject`(`roster_version_reused`)。
- **member_roster(`wrap_sender`)**: 保管庫の鍵の包みを使ってよいかの端末の判定。送り主(`wrapped_by`)が名簿に載っていなければ `reject`(`sender_not_in_roster`)。その世代を受け入れ済みなら、受け入れたときと同じ送り主のとき `use`(送り主が `disabled` になっていても使う)、違えば `reject`(`sender_changed`)。まだ受け入れていない包みは、送り主が `active` なら今の持ち主のときだけ `accept`(違えば `sender_not_owner`)、`disabled` なら過去の世代(`wrap_generation` < `vault_generation`)のときだけ `accept`(今の世代以上は `sender_disabled`)。
- **key_rotation**: `server_write` は権限を通った後のサーバーの判定(存在 → `base_version` → 世代 → 封じ直しの印。`resealed` を付けられるのは、削除されていない最新版の世代 `head_key_generation` が保管庫の世代より小さいときだけで、それ以外は 400)。`device_generation` は同期で受けた保管庫の世代を端末が受け入れるか。`history` は版の並びから、表示に使う版(封じ直しでない最新の版)と、封じ直しが要るか(最新の版の世代 < 保管庫の世代、かつ削除済みでない)を求める。`open` は `vault_keys_hex[open_key_generation]` で `blob_hex` を開く(AD は item_aead と同じ)。
- **family_recovery_wrap**: `derive_and_wrap` は `RSm = crypto_generichash(32, msg = "GKX-FR-v1" ‖ account_id, key = RS)`、`K_fr_wrap = crypto_kdf_derive_from_key(RSm, 1, "GKXfrwr1")`、`K_fr_auth = crypto_kdf_derive_from_key(RSm, 2, "GKXfrau1")`(Ed25519 の種。公開鍵が `family_auth_pk`)を求め、平文(個人秘密鍵 32 バイト。管理者は続けて管理者署名鍵の種 32 バイト)を `wrap_nonce_hex` と AD `"GKX-FAMILY-v1" ‖ account_id` で封じて `family_wrap_hex` と一致すること。`open_fails` は `rs_candidate_hex` と `key_account_id` から同じ導出で鍵を作り、`open_with_ad` の接頭辞 ‖ `ad_account_id` を AD にして開き、失敗すること。`neg-family-share-srv-only` / `neg-family-share-appr-only` は「片方の断片を RS とみなしても開かない」ことの確認。
- **family_recovery_share**: `split` は `share_appr = RS XOR share_srv`。`approver_wrap` は平文 `"GKX-FRSHARE-v1" ‖ 本人のメンバー ID(16B) ‖ 設定の版(u64 ビッグエンディアン) ‖ share_appr`(70 バイト)を `crypto_box_easy(平文, nonce, 承認者の公開鍵, 本人の秘密鍵)` で封じ、`nonce ‖ 箱` が 110 バイト。`handoff` は平文 `"GKX-FRHAND-v1" ‖ 本人のメンバー ID(16B) ‖ 要求 ID(16B) ‖ share_appr`(77 バイト)を承認者の秘密鍵から一時公開鍵宛てに封じ、117 バイト。どちらも開く側は 長さ → `crypto_box_open_easy` → 文脈(接頭辞・ID・版)の順に確かめ、`*_fails` は `reason` どおりに失敗すること。`server_seal` は平文 `"GKX-FRSRV-v1" ‖ 本人のメンバー ID(16B) ‖ 要求 ID(16B) ‖ share_srv`(76 バイト)を一時公開鍵宛ての `crypto_box_seal` で封じたもの(124 バイト。ベクタは 1 回限りの秘密鍵 `server_ephemeral_sk` を固定して同じ構成を組んである)。端末は 長さ → `crypto_box_seal_open(封, 一時公開鍵, 一時秘密鍵)` → 文脈(接頭辞・本人・要求)の順に確かめ、`server_seal_fails` は `reason`(`seal_open_failed` / `context_mismatch`)どおりに失敗すること。`collect_verify` は、受け取った材料を名簿で確かめる検査の順(名簿が有る → 署名 → 承認者が `active` → 包みの送り主 → 復元した公開鍵 → 管理者なら管理者署名公開鍵)と、最初に合わなかった理由。`recover` は 2 つの包みを開き、XOR で RS を得て `family_wrap` を開く通し。
- **family_recovery_complete(`sign`)**: 署名対象は UTF-8 の行を LF でつないだもの(末尾改行なし): `GKX-FRCOMPLETE-v1`、`member_id`、`request_id`、`device_id`、`device_sign_pk_b64`、資格情報の canonical の SHA-256(16 進)、復旧コードの canonical の SHA-256(16 進)。canonical は `recover_signature` / `credentials_change` と同じ。`rs_hex` と `member_id` から `K_fr_auth` を導き、`family_auth_pk_hex` と一致し、`signature_verifies` どおりに検証が通る / 失敗すること。
- **family_recovery_complete(`verification_words`)**: `SHA-256("GKX-FRVERIFY-v1\n" ‖ server_id ‖ "\n" ‖ member_id ‖ "\n" ‖ request_id ‖ "\n" ‖ 一時公開鍵(32 バイトの生値))` の先頭 10 バイトを、公開鍵の指紋と同じ 256 語の表(子音 16 × 語尾 16。添字 = 子音 × 16 + 語尾)で引いた 10 語。
- **family_recovery_state**: `effective_state` は保存された状態と時刻から決める(終わった状態はそのまま → `now >= requested_at + 172800 + 604800` なら `expired` → `collected` はそのまま → `now >= requested_at + 172800` なら `ready` → それ以外は `waiting`)。`collect` / `complete` は `ready` / `collected` のときだけ通る。`cancel` は進行中と `cancelled`(冪等)で通る。`start` は同じ本人の既存の要求が進行中なら拒む。
- **item_retention**: `server_purge` は、上書きされた時刻(次の版の `created_at`)が `now - retention_seconds` より小さい版のうち、(1) 現行値でも直前版でもない、(2) `key_generation` が `vault_generation` より小さい、(3) 現行値が tombstone、のどれかに当たるものを消す(ちょうど `now - retention_seconds` は残す。現行値は消さない)。`server_reseal` は、封じ直す前の最新版 `head` が封じ直しで元の値を持っていれば引き継ぎ、そうでなければ `head` の更新者・更新日時。`display` は端末の表示(FR-006): 現行値が封じ直しでなければその版、封じ直しで `original_*` が有ればその値、無ければ手元に残っている封じ直しでない最新の版(それも無ければ現行値)。
- **proto_negotiation**: `x_gk_proto` がない・非整数・空は 426 `invalid_proto`、`[server_min_proto, server_proto]` 外は 426 `unsupported_proto`、内は 200。

## 設計に書かれていない形式(【仮定】。変えるときは設計とベクタを同時に更新)

1. **UUID のバイト表現**: `accountId` を SKx に入れるときは小文字ハイフン区切り 36 文字の ASCII 文字列。AEAD の AD に入れるときは 16 バイトの生値。
2. **SK(シークレットキー)**: 生の 16 バイト(表記用の Base32 は含めない)。
3. **`SKx`** = `BLAKE2b-256("GKX-SK-v1" ‖ accountId(ASCII) ‖ SK)`、**`AK`** = `BLAKE2b-256(key=SKx, "GKX-AK-v1" ‖ k1)`(付録 A.2 のとおり)。
4. **E_wrap**(2026-11-28 に ARCH 付録 A.3 へ反映済み): `nonce(24) ‖ XChaCha20-Poly1305(key=wrapKey, ad="GKX-EWRAP-v1" ‖ accountId(ASCII), pt=personal_sk 32B)`。
5. **admin_sign_wrap**: `nonce(24) ‖ XChaCha20-Poly1305(key=wrapKey, ad="GKX-ADMINSIGN-v1" ‖ accountId(ASCII), pt=管理者署名鍵の Ed25519 種 32B)`。
5b. **偽ソルトと偽 recovery_wrap**: 上の `auth_challenge`。
5b2. **credentials_change の署名対象**: 上の `credentials_change`(旧パスワードの証明。ARCH 付録 A.3 の表)。
5c. **アイテム AD**: `vault_id(16B) ‖ item_id(16B) ‖ version(u64 ビッグエンディアン) ‖ schema_ver(u32 ビッグエンディアン)`(44 バイト)。固定幅なので連結に曖昧さがない。
5d. **復旧コード RC**(ARCH 付録 A.2a): 上の `recovery_wrap` と `recover_signature`。RC は 16 バイトの生値(表記用の Base32 とチェック記号は含めない)。
6. **enroll-device の署名対象**: `"GKX-ENROLL-v1\n" ‖ member_id ‖ "\n" ‖ challenge_b64 ‖ "\n" ‖ device_id ‖ "\n" ‖ device_sign_pk_b64`(UTF-8)。
7. **canonical の `nonce`** はヘッダの Base64 文字列そのまま(デコードしない)。`ts` / `proto` は 10 進整数の文字列。
8. **tombstone** は `deleted=true` かつ空の blob。
9. **`min_proto`**: M1 は現行(1)のみなので `min_proto = 1`。受理判定は `min_proto <= X-GK-Proto <= proto`。

10. **復元の宣言**(ARCH 付録 B.3a): 上の `restore_declaration` と `restore_acceptance`。`restore_id` は 16 バイト乱数の小文字 16 進。時計のずれの許容は 1 日(86400 秒)。

11. **共有の保管庫の鍵の包みと名簿**(ADR-020): 上の `vault_key_wrap_v2` と `member_roster`。包みの中の保管庫 ID は 16 バイトの生値、名簿の中の ID は文字列。名簿の表示名は Base64 にして連結する(改行を含んでも行の数が変わらない)。名簿に入れる状態は `active` / `disabled` で、承認待ちの人は入れない。
12. **鍵の世代**(ADR-020): 上の `key_rotation`。アイテムの AD に世代は入れない(`item_aead.json` は変えていない。世代の違う鍵で開けない負例は `key_rotation.json` の `open` に置いた。既存のファイルの件数を固定で確かめているテストがあるため)。端末が受け入れた世代より小さい世代を拒む規則(`generation_rollback`)と、表示に使う版(`displayed_version`)は ADR-020 の決定からの具体化で、端末の実装(T122 / T125)で確かめる。
13. **家族リカバリー**(ADR-004 改訂): 上の `family_recovery_*` の 4 ファイル。AD と鍵の導出に入れるアカウント ID は文字列(`recovery_wrap` と同じ)、包みと封の中の ID は 16 バイトの生値(`vault_key_wrap_v2` と同じ)。サーバーの断片の封は `crypto_box_seal`(匿名の封。2026-12-25 人間の決定 I-1。サーバーは封じるだけで、開く側の処理を持たない)。AD が無いので、文脈は平文の先頭に入れ、開いた端末が確かめる。要求 ID を新しい端末が作って QR に入れること、照合の文字列に要求 ID を入れること、包み直しの平文の形、状態の名前(`ready` / `collected`)は ADR-004 改訂の決定からの具体化(ADR の「T126 / T127 での具体化」)。

## crypto_box_seal を決定論的に作る方法

`crypto_box_seal` は内部でランダムなエフェメラル鍵を作るため、同じ入力でも出力が毎回変わる。そのため生成器は libsodium の定義どおりに組み立てる。

```text
(epk, esk) = crypto_box_seed_keypair(ephemeral_seed)       # 固定シード
nonce      = crypto_generichash(epk ‖ recipient_pk, 24)    # BLAKE2b-24
sealed     = epk ‖ crypto_box(message, nonce, recipient_pk, esk)
```

これは libsodium の `crypto_box_seal` と同一の構成で、出力は本物の `crypto_box_seal_open` で開ける(生成時と `check.py` で確認)。
クライアントは `seal_open` ベクタを**開く**ことだけが必須(暗号化側はランダムで構わない)。

## 再生成と再現性

- 乱数は libsodium の `randombytes_buf_deterministic(size, seed)`。`seed = crypto_generichash(label)` で、ラベルはベクタの `id` と用途から決まる。何度実行しても出力は同一。
- PyNaCl は `crypto_sign_detached`(先頭 64 バイトは結合署名と同一)と `crypto_kdf_derive_from_key` を公開していない。前者は `crypto_sign` の先頭 64 バイト、後者は libsodium の定義(`BLAKE2b(key=master, salt=LE64(id)‖0..., personal=ctx‖0...)`)どおりに組む。`check.py` が Debian の libsodium 本体の `crypto_kdf_derive_from_key` と一致することを確認する。
- `make vectors-gen` を 2 回実行しても `git diff --exit-code protocol/vectors` は空(コミット後に確認)。`make vectors-check` はコンテナ内で、2 回の生成の一致、コミット済みファイルとの一致、スキーマ検証、別経路の libsodium(ctypes で Debian の libsodium23)による再検証を行う。
- ベクタを増やす・変えるときは `generate.py` を直し、`make vectors-gen` → `make vectors-check`。JSON を手で編集しない。
