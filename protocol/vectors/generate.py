#!/usr/bin/env python3
"""GilKaxa 相互運用テストベクタの生成スクリプト(T3)。

- 暗号処理は libsodium(PyNaCl 1.5.0 が同梱する libsodium 1.0.18-stable)で行う。
  例外は libsodium に無いもの: TOTP の HMAC(Python 標準)と、パスキーの P-256(このスクリプト内。RFC 6979 の表と照合)。
- 乱数は `randombytes_buf_deterministic(size, seed)`(libsodium)で固定シードから作る。
  シードは `generichash(label)` の 32 バイト。ラベルは各ベクタの `id` と用途から決まるので、
  何回実行しても出力は同一(再現性は `make vectors-check` で確認する)。
- 出力: <out_dir>/*.json(UTF-8、インデント 2、末尾改行)。

使い方: python generate.py <out_dir>
"""
import base64
import hashlib
import hmac
import json
import os
import sys
import unicodedata

import nacl
import nacl.bindings as nb

GENERATOR = {
    "script": "protocol/vectors/generate.py",
    "library": "PyNaCl " + nacl.__version__ + " (bundled libsodium 1.0.18-stable)",
}

# ---------------------------------------------------------------- 基本部品


def gh(data: bytes, digest_size: int = 32, key: bytes = b"") -> bytes:
    """crypto_generichash(BLAKE2b)。salt / personal なしは libsodium の crypto_generichash と同一。"""
    return nb.crypto_generichash_blake2b_salt_personal(data, digest_size=digest_size, key=key)


def det(label: str, n: int) -> bytes:
    """固定シードの決定論的乱数(libsodium の randombytes_buf_deterministic)。"""
    seed = gh(label.encode("utf-8"))
    return nb.randombytes_buf_deterministic(n, seed)


def uuid(label: str) -> str:
    b = bytearray(det("uuid:" + label, 16))
    b[6] = (b[6] & 0x0F) | 0x40
    b[8] = (b[8] & 0x3F) | 0x80
    h = bytes(b).hex()
    return f"{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}"


def uuid_bytes(u: str) -> bytes:
    return bytes.fromhex(u.replace("-", ""))


def b64(b: bytes) -> str:
    return base64.b64encode(b).decode("ascii")


def ed_keypair(seed: bytes):
    pk, sk = nb.crypto_sign_seed_keypair(seed)
    return pk, sk


def ed_sign(msg: bytes, sk: bytes) -> bytes:
    return nb.crypto_sign(msg, sk)[:64]  # 分離署名 = 結合署名の先頭 64 バイト(libsodium crypto_sign_detached と同一)


def ed_verify(sig: bytes, msg: bytes, pk: bytes) -> bool:
    try:
        nb.crypto_sign_open(sig + msg, pk)
        return True
    except Exception:
        return False


def kdf_derive(master: bytes, subkey_id: int, ctx: str, length: int) -> bytes:
    """crypto_kdf_derive_from_key と同一の定義(libsodium の crypto_kdf_blake2b.c)。

    BLAKE2b(out=length, key=master, salt=LE64(id) を 16 バイトにゼロ詰め, personal=ctx を 16 バイトにゼロ詰め, 入力なし)。
    PyNaCl は crypto_kdf を公開していないため、同じ libsodium の BLAKE2b プリミティブで組む。
    `check.py` が Debian の libsodium 本体の crypto_kdf_derive_from_key と一致することを確認する。
    """
    c = ctx.encode("ascii")
    assert len(c) == 8 and len(master) == 32
    salt = subkey_id.to_bytes(8, "little") + b"\x00" * 8
    person = c + b"\x00" * 8
    return nb.crypto_generichash_blake2b_salt_personal(
        b"", digest_size=length, key=master, salt=salt, person=person
    )


def blake2b256(msg: bytes, key: bytes = b"") -> bytes:
    return gh(msg, 32, key)


def aead_enc(pt: bytes, ad: bytes, nonce: bytes, key: bytes) -> bytes:
    return nb.crypto_aead_xchacha20poly1305_ietf_encrypt(pt, ad, nonce, key)


def aead_dec(ct: bytes, ad: bytes, nonce: bytes, key: bytes):
    try:
        return nb.crypto_aead_xchacha20poly1305_ietf_decrypt(ct, ad, nonce, key)
    except Exception:
        return None


def box_keypair(seed: bytes):
    return nb.crypto_box_seed_keypair(seed)


def seal_deterministic(msg: bytes, rpk: bytes, eph_seed: bytes) -> bytes:
    """crypto_box_seal と同じ構成を、エフェメラル鍵だけ固定シードにして作る。

    libsodium の定義: nonce = BLAKE2b-24(eph_pk ‖ recipient_pk)、box = crypto_box(msg, nonce, recipient_pk, eph_sk)、
    出力 = eph_pk ‖ box。出力は本物の crypto_box_seal_open で開けることを確認してから採用する。
    """
    epk, esk = nb.crypto_box_seed_keypair(eph_seed)
    nonce = gh(epk + rpk, 24)
    return epk + nb.crypto_box(msg, nonce, rpk, esk)


def seal_open(sealed: bytes, pk: bytes, sk: bytes):
    try:
        return nb.crypto_box_seal_open(sealed, pk, sk)
    except Exception:
        return None


def nfc_trim(s: str) -> str:
    # 仕様(付録 A.2): NFC 正規化 → 前後空白除去(空白 = SPACE / TAB / LF / CR)
    return unicodedata.normalize("NFC", s).strip(" \t\r\n")


def write(out_dir: str, name: str, kind: str, description: str, sources: list, vectors: list, encoding: str):
    doc = {
        "format_version": 1,
        "kind": kind,
        "description": description,
        "encoding": encoding,
        "source": sources,
        "generator": GENERATOR,
        "vectors": vectors,
    }
    with open(os.path.join(out_dir, name), "w", encoding="utf-8") as f:
        f.write(json.dumps(doc, indent=2, ensure_ascii=False) + "\n")


ENC_COMMON = (
    "`*_hex` は小文字 16 進。`*_b64` は標準 Base64(パディングあり)。`*_utf8` は UTF-8 文字列(JSON の文字列そのまま)。"
    "UUID は小文字ハイフン区切りの文字列。"
)

# ---------------------------------------------------------------- request_signature


def req_vector(vid, desc, method, pq, body: bytes, ts, proto, label):
    dev_seed = det(f"{label}:device-seed", 32)
    pk, sk = ed_keypair(dev_seed)
    nonce = det(f"{label}:nonce", 16)
    nonce_b64 = b64(nonce)
    body_sha = hashlib.sha256(body).hexdigest()
    canonical = f"{method}\n{pq}\n{body_sha}\n{ts}\n{nonce_b64}\n{proto}".encode("utf-8")
    sig = ed_sign(canonical, sk)
    assert ed_verify(sig, canonical, pk)
    return {
        "id": vid,
        "description": desc,
        "source": "ARCH 付録 B.1(canonical = method ‖ \\n ‖ path+query ‖ \\n ‖ sha256(body) hex ‖ \\n ‖ ts ‖ \\n ‖ nonce ‖ \\n ‖ proto)。署名は libsodium crypto_sign_detached(Ed25519)",
        "input": {
            "method": method,
            "path_and_query": pq,
            "body_hex": body.hex(),
            "ts": ts,
            "nonce_b64": nonce_b64,
            "proto": proto,
            "device_id": uuid(label + ":device"),
            "device_seed_hex": dev_seed.hex(),
        },
        "expected": {
            "body_sha256_hex": body_sha,
            "canonical_utf8": canonical.decode("utf-8"),
            "canonical_hex": canonical.hex(),
            "device_pk_hex": pk.hex(),
            "signature_hex": sig.hex(),
            "signature_b64": b64(sig),
            "signature_verifies": True,
        },
    }, (pk, sk, canonical)


def gen_request_signature(out):
    vs = []
    jb = json.dumps({"base_version": 2, "blob": b64(det("req-put-blob", 60))}, separators=(",", ":")).encode()
    jb_cred = json.dumps({"credentials": {"kdf_salt": b64(det("req-cred-salt", 16)), "e_wrap_personal_sk": b64(det("req-cred-ewrap", 72))}}, separators=(",", ":")).encode()
    jb_u = json.dumps({"display_name": "花子 ☺", "x": 1}, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    cases = [
        ("req-get-me-empty-body", "本文なし(sha256 は空列の値)の GET", "GET", "/v1/me", b"", 1796000000, 1),
        ("req-get-sync-query", "クエリ付き GET。path+query は送信された文字列のまま(再エンコードしない)", "GET", "/v1/sync?since=42&limit=200", b"", 1796000123, 1),
        ("req-put-item-json", "JSON 本文の PUT", "PUT", f"/v1/vaults/{uuid('v1')}/items/{uuid('i1')}", jb, 1796000200, 1),
        ("req-delete-item-query", "DELETE(本文なし、base_version はクエリ)", "DELETE", f"/v1/vaults/{uuid('v1')}/items/{uuid('i1')}?base_version=3", b"", 1796000300, 1),
        ("req-post-nonascii-body", "UTF-8 の非 ASCII を含む本文。ハッシュは本文のバイト列に対して取る", "POST", f"/v1/admin/members/{uuid('m2')}/approve", jb_u, 1796000400, 1),
        ("req-proto-2", "proto が 2 の canonical(末尾の proto が署名に入る)", "POST", "/v1/admin/invites", b"{}", 1796000500, 2),
        ("req-put-credentials", "通常のパスワード変更 PUT /v1/me/credentials(端末署名。本文は資格情報の置き換え)", "PUT", "/v1/me/credentials", jb_cred, 1796000600, 1),
    ]
    first = None
    for vid, desc, m, pq, body, ts, proto in cases:
        v, ctx = req_vector(vid, desc, m, pq, body, ts, proto, vid)
        vs.append(v)
        if first is None:
            first = (v, ctx)
    # 負例: 提示された署名は「改ざん前」の canonical に対するもの。入力を 1 か所変えると検証は失敗する
    base, (pk, sk, canon) = req_vector("neg-base", "", "PUT", f"/v1/vaults/{uuid('v1')}/items/{uuid('i1')}", jb, 1796000200, 1, "req-put-item-json")
    sig_good = ed_sign(canon, sk)
    mutations = [
        ("neg-req-body-changed", "本文を変えた(署名は元の本文のもの)", {"body_hex": (jb + b" ").hex()}),
        ("neg-req-path-changed", "別のアイテムのパスに変えた", {"path_and_query": f"/v1/vaults/{uuid('v1')}/items/{uuid('i2')}"}),
        ("neg-req-ts-changed", "ts を 1 秒進めた", {"ts": 1796000201}),
        ("neg-req-proto-changed", "proto を 2 に変えた(ダウングレード / 取り違えの防止)", {"proto": 2}),
        ("neg-req-method-changed", "メソッドを POST に変えた", {"method": "POST"}),
    ]
    for vid, desc, mut in mutations:
        inp = dict(base["input"])
        inp.update(mut)
        body = bytes.fromhex(inp["body_hex"])
        sha = hashlib.sha256(body).hexdigest()
        canonical = f"{inp['method']}\n{inp['path_and_query']}\n{sha}\n{inp['ts']}\n{inp['nonce_b64']}\n{inp['proto']}".encode()
        assert not ed_verify(sig_good, canonical, pk)
        vs.append({
            "id": vid,
            "description": desc + "。signature_hex は変更前の入力に対する正しい署名で、変更後の canonical では検証に失敗する",
            "source": "ARCH 付録 B.1。負例(署名検証は false でなければならない)",
            "input": inp,
            "expected": {
                "body_sha256_hex": sha,
                "canonical_utf8": canonical.decode("utf-8"),
                "canonical_hex": canonical.hex(),
                "device_pk_hex": pk.hex(),
                "signature_hex": sig_good.hex(),
                "signature_b64": b64(sig_good),
                "signature_verifies": False,
            },
        })
    write(out, "request_signature.json", "request_signature",
          "リクエスト署名の canonical 形式とヘッダ値。Go のサーバーと Kotlin のクライアントが同じ canonical と署名を作る・検証できること。",
          ["docs/design/ARCH_GilKaxa.md 付録 B.1", "libsodium crypto_sign_detached / crypto_sign_verify_detached"],
          vs, ENC_COMMON + " `ts` / `proto` は整数(canonical には 10 進文字列として入る)。`nonce_b64` はヘッダの文字列そのまま canonical に入れる。")


# ---------------------------------------------------------------- enroll_signature


def gen_enroll_signature(out):
    vs = []
    for vid in ["enroll-1", "enroll-2"]:
        member_id = uuid(vid + ":member")
        device_id = uuid(vid + ":device")
        auth_seed = det(vid + ":auth-seed", 32)
        apk, ask = ed_keypair(auth_seed)
        dpk, _ = ed_keypair(det(vid + ":device-seed", 32))
        challenge = det(vid + ":challenge", 32)
        msg = f"GKX-ENROLL-v1\n{member_id}\n{b64(challenge)}\n{device_id}\n{b64(dpk)}".encode()
        sig = ed_sign(msg, ask)
        assert ed_verify(sig, msg, apk)
        vs.append({
            "id": vid,
            "description": "enroll-device の account_auth 署名(署名対象の組み立てを固定する)",
            "source": "OpenAPI protocol/openapi.yaml enrollDevice【仮定】。署名は libsodium crypto_sign_detached",
            "input": {
                "member_id": member_id,
                "challenge_b64": b64(challenge),
                "device_id": device_id,
                "device_sign_pk_b64": b64(dpk),
                "auth_seed_hex": auth_seed.hex(),
            },
            "expected": {
                "message_utf8": msg.decode(),
                "message_hex": msg.hex(),
                "auth_pk_hex": apk.hex(),
                "signature_hex": sig.hex(),
                "signature_b64": b64(sig),
            },
        })
    write(out, "enroll_signature.json", "enroll_signature",
          "新端末登録(enroll-device)の account_auth 署名の署名対象。",
          ["protocol/openapi.yaml enrollDevice", "ARCH 付録 A.4 / A.2(authSeed)"], vs, ENC_COMMON)


# ---------------------------------------------------------------- e_wrap


def ewrap_vector(vid, desc, password_input, opslimit, memlimit, params_note):
    account_id = uuid(vid + ":account")
    sk_secret = det(vid + ":secret-key", 16)
    salt = det(vid + ":salt", 16)
    pw = nfc_trim(password_input).encode("utf-8")
    k1 = nb.crypto_pwhash_alg(32, pw, salt, opslimit, memlimit, nb.crypto_pwhash_ALG_ARGON2ID13)
    sk_x = blake2b256(b"GKX-SK-v1" + account_id.encode("ascii") + sk_secret)
    ak = blake2b256(b"GKX-AK-v1" + k1, key=sk_x)
    wrap_key = kdf_derive(ak, 1, "GKXwrap1", 32)
    auth_seed = kdf_derive(ak, 2, "GKXauth1", 32)
    auth_pk, _ = ed_keypair(auth_seed)
    personal_seed = det(vid + ":personal-seed", 32)
    ppk, psk = box_keypair(personal_seed)
    nonce = det(vid + ":wrap-nonce", 24)
    ad = b"GKX-EWRAP-v1" + account_id.encode("ascii")
    ct = aead_enc(psk, ad, nonce, wrap_key)
    e_wrap = nonce + ct
    assert aead_dec(ct, ad, nonce, wrap_key) == psk
    return {
        "id": vid,
        "mode": "derive_and_wrap",
        "description": desc,
        "source": "ARCH 付録 A.2(2SKD)/ A.3(E_wrap)。E_wrap の AD と UUID・SK のバイト表現は【仮定】(README 参照)。計算はすべて libsodium",
        "input": {
            "password_input": password_input,
            "secret_key_hex": sk_secret.hex(),
            "account_id": account_id,
            "kdf_salt_hex": salt.hex(),
            "kdf_params": {"alg": "argon2id13", "opslimit": opslimit, "memlimit": memlimit, "note": params_note},
            "personal_seed_hex": personal_seed.hex(),
            "wrap_nonce_hex": nonce.hex(),
        },
        "expected": {
            "password_nfc_trimmed_utf8_hex": pw.hex(),
            "k1_hex": k1.hex(),
            "sk_x_hex": sk_x.hex(),
            "ak_hex": ak.hex(),
            "wrap_key_hex": wrap_key.hex(),
            "auth_seed_hex": auth_seed.hex(),
            "auth_pk_hex": auth_pk.hex(),
            "personal_pk_hex": ppk.hex(),
            "personal_sk_hex": psk.hex(),
            "ad_hex": ad.hex(),
            "e_wrap_hex": e_wrap.hex(),
            "e_wrap_b64": b64(e_wrap),
        },
    }


def gen_e_wrap(out):
    vs = []
    vs.append(ewrap_vector("ewrap-fast-ascii", "鍵導出の全段(高速パラメータ: ops 1 / mem 8 KiB の下限)。ASCII のパスワード",
                           "correct horse battery staple", 1, 8192, "libsodium の最小値。テスト用の高速値で本番値ではない"))
    vs.append(ewrap_vector("ewrap-fast-nfc-trim", "NFC 正規化と前後空白除去: 入力は結合文字(e + U+0301)と前後の空白・改行を含む",
                           "  Café über-paßwort \n", 1, 8192, "libsodium の最小値。テスト用の高速値で本番値ではない"))
    vs.append(ewrap_vector("ewrap-a2-target", "付録 A.2 の目標パラメータ(ops 3 / 256 MiB)。実機・CI で重い場合は省略してよいが、1 回は通すこと",
                           "correct horse battery staple", 3, 268435456, "付録 A.2 の既定の目標(MODERATE 相当)。S-3 で確定するまで【仮定】"))
    # 負例
    base = vs[0]
    wk = bytes.fromhex(base["expected"]["wrap_key_hex"])
    ew = bytes.fromhex(base["expected"]["e_wrap_hex"])
    nonce, ct = ew[:24], ew[24:]
    acc = base["input"]["account_id"]
    other_acc = uuid("ewrap-other-account")
    assert aead_dec(ct, b"GKX-EWRAP-v1" + other_acc.encode(), nonce, wk) is None
    tampered = bytearray(ew)
    tampered[30] ^= 1
    assert aead_dec(bytes(tampered[24:]), b"GKX-EWRAP-v1" + acc.encode(), nonce, wk) is None
    wrong_key = det("ewrap-wrong-key", 32)
    assert aead_dec(ct, b"GKX-EWRAP-v1" + acc.encode(), nonce, wrong_key) is None
    for vid, desc, inp in [
        ("neg-ewrap-other-account", "別のアカウント ID の AD では開けない(E_wrap の差し替え防止)",
         {"wrap_key_hex": wk.hex(), "e_wrap_hex": ew.hex(), "account_id": other_acc}),
        ("neg-ewrap-tampered", "暗号文を 1 ビット反転すると開けない",
         {"wrap_key_hex": wk.hex(), "e_wrap_hex": bytes(tampered).hex(), "account_id": acc}),
        ("neg-ewrap-wrong-key", "別の wrapKey では開けない(マスターパスワードまたはシークレットキーが違う場合)",
         {"wrap_key_hex": wrong_key.hex(), "e_wrap_hex": ew.hex(), "account_id": acc}),
    ]:
        vs.append({"id": vid, "mode": "open_fails", "description": desc,
                   "source": "ARCH 付録 A.3。負例(AEAD の検証は失敗しなければならない)",
                   "input": inp, "expected": {"opens": False}})
    write(out, "e_wrap.json", "e_wrap",
          "アカウント鍵の導出(2SKD)から wrapKey / authSeed を経て E_wrap(personal_sk) を作るまでの全段と負例。",
          ["docs/design/ARCH_GilKaxa.md 付録 A.2, A.3", "libsodium crypto_pwhash / crypto_generichash / crypto_kdf_derive_from_key / crypto_aead_xchacha20poly1305_ietf"],
          vs,
          ENC_COMMON + " 入力 `password_input` は正規化前の文字列。`derive_and_wrap` は入力から期待値をすべて再計算できる。`open_fails` は復号が失敗すること。")


# ---------------------------------------------------------------- admin_sign_wrap


def gen_admin_sign_wrap(out):
    """管理者署名鍵の AK 包み(member.admin_sign_wrap)。E_wrap と同じ封筒で、AD だけが違う。"""
    base = ewrap_vector("ewrap-fast-ascii", "(admin_sign_wrap の wrapKey を得るための再計算)", "correct horse battery staple", 1, 8192, "")
    wk = bytes.fromhex(base["expected"]["wrap_key_hex"])
    acc = base["input"]["account_id"]
    ad_admin = b"GKX-ADMINSIGN-v1" + acc.encode("ascii")
    ad_ewrap = b"GKX-EWRAP-v1" + acc.encode("ascii")
    seed = det("adminsign-1:sign-seed", 32)
    pk, _ = ed_keypair(seed)
    nonce = det("adminsign-1:wrap-nonce", 24)
    ct = aead_enc(seed, ad_admin, nonce, wk)
    env = nonce + ct
    assert aead_dec(ct, ad_admin, nonce, wk) == seed
    ct_ewrap_ad = aead_enc(seed, ad_ewrap, nonce, wk)
    assert ct_ewrap_ad != ct
    vs = [{
        "id": "adminsign-wrap-1",
        "mode": "wrap",
        "description": "管理者の署名鍵(Ed25519 の種 32B)を wrapKey で包む。同じ wrapKey・ノンス・平文でも E_wrap の AD で包むと暗号文が変わる(AD の違いを固定する)",
        "source": "ARCH 付録 A.3 / A.5(member.admin_sign_wrap)。AD `GKX-ADMINSIGN-v1` ‖ accountId(ASCII)は Phase 4 で確定。wrapKey は e_wrap の ewrap-fast-ascii と同じ",
        "input": {
            "wrap_key_hex": wk.hex(),
            "account_id": acc,
            "admin_sign_seed_hex": seed.hex(),
            "wrap_nonce_hex": nonce.hex(),
        },
        "expected": {
            "admin_sign_pk_hex": pk.hex(),
            "ad_hex": ad_admin.hex(),
            "admin_sign_wrap_hex": env.hex(),
            "admin_sign_wrap_b64": b64(env),
            "ewrap_ad_hex": ad_ewrap.hex(),
            "envelope_under_ewrap_ad_hex": (nonce + ct_ewrap_ad).hex(),
        },
    }]
    base_ew = bytes.fromhex(base["expected"]["e_wrap_hex"])
    other = uuid("adminsign-other-account")
    tampered = bytearray(env)
    tampered[30] ^= 1
    assert aead_dec(env[24:], ad_ewrap, env[:24], wk) is None
    assert aead_dec(base_ew[24:], ad_admin, base_ew[:24], wk) is None
    assert aead_dec(env[24:], b"GKX-ADMINSIGN-v1" + other.encode(), env[:24], wk) is None
    assert aead_dec(bytes(tampered[24:]), ad_admin, env[:24], wk) is None
    for vid, desc, e, who, a in [
        ("neg-adminsign-opened-with-ewrap-ad", "admin_sign_wrap を E_wrap の AD(GKX-EWRAP-v1)で開こうとすると失敗する", env, "ewrap", acc),
        ("neg-ewrap-opened-with-adminsign-ad", "E_wrap(personal_sk)を admin_sign_wrap の AD(GKX-ADMINSIGN-v1)で開こうとすると失敗する(封筒の取り違え防止)", base_ew, "admin_sign", acc),
        ("neg-adminsign-other-account", "別のアカウント ID の AD では開けない", env, "admin_sign", other),
        ("neg-adminsign-tampered", "暗号文を 1 ビット反転すると開けない", bytes(tampered), "admin_sign", acc),
    ]:
        vs.append({"id": vid, "mode": "open_fails", "description": desc,
                   "source": "ARCH 付録 A.3 / A.5。負例(AEAD の検証は失敗しなければならない)",
                   "input": {"wrap_key_hex": wk.hex(), "envelope_hex": e.hex(), "account_id": a, "open_with_ad": who},
                   "expected": {"opens": False}})
    write(out, "admin_sign_wrap.json", "admin_sign_wrap",
          "管理者署名鍵の AK 包み(member.admin_sign_wrap)。E_wrap と同じ封筒で AD だけが違うことを固定する。",
          ["docs/design/ARCH_GilKaxa.md 付録 A.3, A.5", "libsodium crypto_aead_xchacha20poly1305_ietf"],
          vs,
          ENC_COMMON + " `open_with_ad` は復号に使う AD の種類(`admin_sign` = `GKX-ADMINSIGN-v1` ‖ accountId、`ewrap` = `GKX-EWRAP-v1` ‖ accountId。accountId は小文字ハイフン区切りの ASCII)。")



# ---------------------------------------------------------------- recovery_wrap(復旧コード RC)


def rc_derive(rc: bytes, account_id: str):
    """復旧コード RC(128 ビット)から 2 つの鍵を導く(付録 A.2a)。RC は高エントロピーなので Argon2 は使わない。

    RCm        = BLAKE2b-256(key = RC(16B), msg = "GKX-RC-v1" ‖ accountId(ASCII))
    K_rc_wrap  = crypto_kdf_derive_from_key(RCm, id=1, ctx="GKXrcwr1")      # recovery_wrap を包む鍵
    K_rc_auth  = crypto_kdf_derive_from_key(RCm, id=2, ctx="GKXrcau1")      # recovery 認証 Ed25519 の種
    K_rc_wrap は中間値。recovery_wrap は rcsk_wrap_key で SK も混ぜた K_rcsk_wrap で包む(ADR-016)。
    """
    assert len(rc) == 16
    rcm = blake2b256(b"GKX-RC-v1" + account_id.encode("ascii"), key=rc)
    return rcm, kdf_derive(rcm, 1, "GKXrcwr1", 32), kdf_derive(rcm, 2, "GKXrcau1", 32)


def rcsk_wrap_key(k_rc_wrap: bytes, sk: bytes) -> bytes:
    """K_rcsk_wrap = BLAKE2b-256(key = K_rc_wrap(32B), msg = "GKX-RCSK-v1" ‖ SK(16B))。RC と SK の両方が無いと recovery_wrap を開けない(ADR-016)。"""
    assert len(k_rc_wrap) == 32 and len(sk) == 16
    return blake2b256(b"GKX-RCSK-v1" + sk, key=k_rc_wrap)


AD_RECOVERY = b"GKX-RECOVERY-v1"


def recovery_vector(vid, desc, admin: bool):
    account_id = uuid(vid + ":account")
    rc = det(vid + ":recovery-code", 16)
    sk = det(vid + ":secret-key", 16)
    rcm, k_rc_wrap, k_auth = rc_derive(rc, account_id)
    k_wrap = rcsk_wrap_key(k_rc_wrap, sk)
    auth_pk, _ = ed_keypair(k_auth)
    personal_seed = det(vid + ":personal-seed", 32)
    ppk, psk = box_keypair(personal_seed)
    pt = psk
    inp = {"recovery_code_hex": rc.hex(), "secret_key_hex": sk.hex(), "account_id": account_id, "personal_seed_hex": personal_seed.hex()}
    if admin:
        asd = det(vid + ":admin-sign-seed", 32)
        pt = psk + asd
        inp["admin_sign_seed_hex"] = asd.hex()
    nonce = det(vid + ":wrap-nonce", 24)
    inp["wrap_nonce_hex"] = nonce.hex()
    ad = AD_RECOVERY + account_id.encode("ascii")
    ct = aead_enc(pt, ad, nonce, k_wrap)
    env = nonce + ct
    assert aead_dec(ct, ad, nonce, k_wrap) == pt
    assert len(env) == (104 if admin else 72)
    assert k_wrap != k_auth and k_wrap != k_rc_wrap
    return {
        "id": vid,
        "mode": "derive_and_wrap",
        "description": desc,
        "source": "ARCH 付録 A.2a / A.3(2026-11-28 改訂、Phase 4 の FR-009 復旧コード。2026-11-29 に SK を包みの鍵へ混ぜる改訂 = ADR-016)。導出式と AD は本ベクタで確定。計算はすべて libsodium",
        "input": inp,
        "expected": {
            "rc_master_hex": rcm.hex(),
            "k_rc_wrap_hex": k_rc_wrap.hex(),
            "k_rcsk_wrap_hex": k_wrap.hex(),
            "k_rc_auth_seed_hex": k_auth.hex(),
            "recovery_auth_pk_hex": auth_pk.hex(),
            "personal_pk_hex": ppk.hex(),
            "plaintext_hex": pt.hex(),
            "ad_hex": ad.hex(),
            "recovery_wrap_hex": env.hex(),
            "recovery_wrap_b64": b64(env),
            "recovery_wrap_length": len(env),
        },
    }


def gen_recovery_wrap(out):
    vs = [
        recovery_vector("recovery-member", "member: 個人秘密鍵 32B を K_rcsk_wrap(RC と SK から)で包む(72 バイト)", False),
        recovery_vector("recovery-admin", "admin: 個人秘密鍵 32B に続けて管理者署名鍵の種 32B を包む(104 バイト)", True),
    ]
    base = vs[0]
    k_wrap = bytes.fromhex(base["expected"]["k_rcsk_wrap_hex"])
    k_rc_only = bytes.fromhex(base["expected"]["k_rc_wrap_hex"])
    sk = bytes.fromhex(base["input"]["secret_key_hex"])
    env = bytes.fromhex(base["expected"]["recovery_wrap_hex"])
    acc = base["input"]["account_id"]
    nonce, ct = env[:24], env[24:]
    pt = bytes.fromhex(base["expected"]["plaintext_hex"])
    ad_ewrap = b"GKX-EWRAP-v1" + acc.encode("ascii")
    ad_admin = b"GKX-ADMINSIGN-v1" + acc.encode("ascii")
    ad_rec = AD_RECOVERY + acc.encode("ascii")
    other = uuid("recovery-other-account")
    rc = bytes.fromhex(base["input"]["recovery_code_hex"])
    k_other_acc = rcsk_wrap_key(rc_derive(rc, other)[1], sk)
    k_other_rc = rcsk_wrap_key(rc_derive(det("recovery-other-rc", 16), acc)[1], sk)
    k_other_sk = rcsk_wrap_key(k_rc_only, det("recovery-other-sk", 16))
    env_ewrap_ad = nonce + aead_enc(pt, ad_ewrap, nonce, k_wrap)
    tampered = bytearray(env)
    tampered[30] ^= 1
    # 前提の確認: すべて開けない
    assert aead_dec(ct, ad_ewrap, nonce, k_wrap) is None
    assert aead_dec(ct, ad_admin, nonce, k_wrap) is None
    assert aead_dec(env_ewrap_ad[24:], ad_rec, nonce, k_wrap) is None
    assert aead_dec(ct, AD_RECOVERY + other.encode("ascii"), nonce, k_wrap) is None
    assert aead_dec(bytes(tampered[24:]), ad_rec, nonce, k_wrap) is None
    assert aead_dec(ct, ad_rec, nonce, k_other_acc) is None
    assert aead_dec(ct, ad_rec, nonce, k_other_rc) is None
    assert aead_dec(ct, ad_rec, nonce, k_other_sk) is None
    assert aead_dec(ct, ad_rec, nonce, k_rc_only) is None
    negs = [
        ("neg-recovery-opened-with-ewrap-ad", "recovery_wrap を E_wrap の AD(GKX-EWRAP-v1)で開こうとすると失敗する(封筒の取り違え防止)", k_wrap, env, acc, "ewrap"),
        ("neg-recovery-opened-with-adminsign-ad", "recovery_wrap を admin_sign_wrap の AD(GKX-ADMINSIGN-v1)で開こうとすると失敗する", k_wrap, env, acc, "admin_sign"),
        ("neg-ewrap-ad-envelope-opened-with-recovery-ad", "同じ K_rcsk_wrap・ノンス・平文でも E_wrap の AD で包んだ封筒は recovery の AD では開けない", k_wrap, env_ewrap_ad, acc, "recovery"),
        ("neg-recovery-other-account", "別のアカウント ID の AD では開けない", k_wrap, env, other, "recovery"),
        ("neg-recovery-tampered", "暗号文を 1 ビット反転すると開けない", k_wrap, bytes(tampered), acc, "recovery"),
        ("neg-recovery-key-other-account", "同じ RC・SK でも別のアカウント ID で導いた鍵では開けない(accountId による分離)", k_other_acc, env, acc, "recovery"),
        ("neg-recovery-wrong-rc", "別の復旧コードから導いた鍵では開けない(入力ミス)", k_other_rc, env, acc, "recovery"),
        ("neg-recovery-wrong-sk", "正しい RC でも別のシークレットキー(別のキットの値)から導いた鍵では開けない(ADR-016)", k_other_sk, env, acc, "recovery"),
        ("neg-recovery-rc-only-key", "SK を混ぜる前の K_rc_wrap(RC だけ)では開けない(RC だけの漏洩では開けない)", k_rc_only, env, acc, "recovery"),
    ]
    for vid, desc, k, e, a, who in negs:
        vs.append({"id": vid, "mode": "open_fails", "description": desc,
                   "source": "ARCH 付録 A.2a / A.3。負例(AEAD の検証は失敗しなければならない)",
                   "input": {"wrap_key_hex": k.hex(), "envelope_hex": e.hex(), "account_id": a, "open_with_ad": who},
                   "expected": {"opens": False}})
    write(out, "recovery_wrap.json", "recovery_wrap",
          "復旧コード RC から K_rc_wrap / K_rc_auth を導き、SK を混ぜた K_rcsk_wrap で member.recovery_wrap を作る(個人秘密鍵。管理者は署名鍵の種も)。AD の取り違え・別の SK・RC だけの鍵で開けないことの負例つき。",
          ["docs/design/ARCH_GilKaxa.md 付録 A.2a, A.3", "libsodium crypto_generichash / crypto_kdf_derive_from_key / crypto_aead_xchacha20poly1305_ietf"],
          vs,
          ENC_COMMON + " `derive_and_wrap` は入力(RC・SK・accountId・種・ノンス)から期待値をすべて再計算できる。`open_with_ad` は復号に使う AD の種類(`recovery` = `GKX-RECOVERY-v1` ‖ accountId、`ewrap`、`admin_sign`)。")


# ---------------------------------------------------------------- recover_signature


def creds_canonical(c) -> str:
    """recover が署名で束縛する新しい資格情報。5 要素を "\n" で連結(admin_sign_wrap が無ければ最後は空文字列)。"""
    p = c["kdf_params"]
    return "\n".join([c["kdf_salt_b64"], f"{p['alg']}:{p['opslimit']}:{p['memlimit']}", c["account_auth_pk_b64"],
                      c["e_wrap_personal_sk_b64"], c["admin_sign_wrap_b64"] or ""])


def recover_message(i) -> tuple:
    cc = creds_canonical(i["credentials"])
    sha = hashlib.sha256(cc.encode("utf-8")).hexdigest()
    msg = f"GKX-RECOVER-v1\n{i['member_id']}\n{i['challenge_b64']}\n{i['device_id']}\n{i['device_sign_pk_b64']}\n{sha}"
    return cc, sha, msg


def recover_input(vid, admin: bool):
    member_id = uuid(vid + ":member")
    dpk, _ = ed_keypair(det(vid + ":device-seed", 32))
    return {
        "member_id": member_id,
        "recovery_code_hex": det(vid + ":recovery-code", 16).hex(),
        "challenge_b64": b64(det(vid + ":challenge", 32)),
        "device_id": uuid(vid + ":device"),
        "device_sign_pk_b64": b64(dpk),
        "credentials": {
            "kdf_salt_b64": b64(det(vid + ":new-salt", 16)),
            "kdf_params": {"alg": "argon2id13", "opslimit": 3, "memlimit": 268435456},
            "account_auth_pk_b64": b64(ed_keypair(det(vid + ":new-auth-seed", 32))[0]),
            "e_wrap_personal_sk_b64": b64(det(vid + ":new-ewrap", 72)),
            "admin_sign_wrap_b64": b64(det(vid + ":new-adminsign-wrap", 72)) if admin else None,
        },
    }


def recover_expected(i, rc_for_sig: bytes, sig: bytes, verifies: bool):
    cc, sha, msg = recover_message(i)
    _, _, k_auth = rc_derive(bytes.fromhex(i["recovery_code_hex"]), i["member_id"])
    pk, _ = ed_keypair(k_auth)
    return {
        "credentials_canonical_utf8": cc,
        "credentials_sha256_hex": sha,
        "message_utf8": msg,
        "message_hex": msg.encode("utf-8").hex(),
        "recovery_auth_pk_hex": pk.hex(),
        "signature_hex": sig.hex(),
        "signature_b64": b64(sig),
        "signature_verifies": verifies,
    }


def gen_recover_signature(out):
    vs = []
    src = "ARCH 付録 A.4(復旧)/ protocol/openapi.yaml recover。署名は K_rc_auth の Ed25519(libsodium crypto_sign_detached)"
    for vid, admin, desc in [("recover-member", False, "member の復旧。署名対象に新しい資格情報のハッシュを束縛する(admin_sign_wrap は空要素)"),
                             ("recover-admin", True, "admin の復旧。admin_sign_wrap も資格情報に含めて束縛する")]:
        i = recover_input(vid, admin)
        _, _, msg = recover_message(i)
        _, _, k_auth = rc_derive(bytes.fromhex(i["recovery_code_hex"]), i["member_id"])
        pk, sk = ed_keypair(k_auth)
        sig = ed_sign(msg.encode("utf-8"), sk)
        assert ed_verify(sig, msg.encode("utf-8"), pk)
        vs.append({"id": vid, "description": desc, "source": src, "input": i, "expected": recover_expected(i, None, sig, True)})
    base = vs[1]["input"]
    _, _, msg0 = recover_message(base)
    _, _, k_auth0 = rc_derive(bytes.fromhex(base["recovery_code_hex"]), base["member_id"])
    pk0, sk0 = ed_keypair(k_auth0)
    sig0 = ed_sign(msg0.encode("utf-8"), sk0)

    def mut(f):
        i = json.loads(json.dumps(base))
        f(i)
        return i
    negs = [
        ("neg-recover-ewrap-changed", "新しい E_wrap を差し替えた(署名は元の資格情報のもの)", mut(lambda i: i["credentials"].update(e_wrap_personal_sk_b64=b64(det("neg-rec-ewrap", 72))))),
        ("neg-recover-auth-pk-changed", "新しい account_auth_pk を差し替えた", mut(lambda i: i["credentials"].update(account_auth_pk_b64=b64(ed_keypair(det("neg-rec-auth", 32))[0])))),
        ("neg-recover-kdf-params-changed", "kdf_params(memlimit)を弱いものに差し替えた(ダウングレード防止)", mut(lambda i: i["credentials"]["kdf_params"].update(memlimit=8192))),
        ("neg-recover-admin-wrap-removed", "admin_sign_wrap を外した", mut(lambda i: i["credentials"].update(admin_sign_wrap_b64=None))),
        ("neg-recover-device-changed", "登録する端末の署名公開鍵を差し替えた", mut(lambda i: i.update(device_sign_pk_b64=b64(ed_keypair(det("neg-rec-dev", 32))[0])))),
        ("neg-recover-challenge-changed", "別の challenge に差し替えた(リプレイ防止)", mut(lambda i: i.update(challenge_b64=b64(det("neg-rec-chal", 32))))),
    ]
    for vid, desc, i in negs:
        _, _, m = recover_message(i)
        assert not ed_verify(sig0, m.encode("utf-8"), pk0)
        vs.append({"id": vid, "description": desc + "。signature_hex は変更前の入力に対する正しい署名で、変更後の署名対象では検証に失敗する",
                   "source": src + "。負例", "input": i, "expected": recover_expected(i, None, sig0, False)})
    # 別の RC(別人のキット)の鍵による署名は検証に失敗する
    _, _, k_x = rc_derive(det("neg-rec-other-rc", 16), base["member_id"])
    _, sk_x = ed_keypair(k_x)
    sig_x = ed_sign(msg0.encode("utf-8"), sk_x)
    assert not ed_verify(sig_x, msg0.encode("utf-8"), pk0)
    vs.append({"id": "neg-recover-wrong-rc", "description": "別の復旧コードの鍵で署名した(入力ミス・他人のキット)。登録済みの recovery_auth_pk では検証に失敗する",
               "source": src + "。負例", "input": base, "expected": recover_expected(base, None, sig_x, False)})
    # enroll-device の署名対象で署名しても recover としては通らない(用途の分離)
    enroll_msg = f"GKX-ENROLL-v1\n{base['member_id']}\n{base['challenge_b64']}\n{base['device_id']}\n{base['device_sign_pk_b64']}".encode()
    sig_e = ed_sign(enroll_msg, sk0)
    assert not ed_verify(sig_e, msg0.encode("utf-8"), pk0)
    vs.append({"id": "neg-recover-signed-as-enroll", "description": "enroll-device の署名対象(GKX-ENROLL-v1)で署名した値は recover としては検証に失敗する(署名の用途分離)",
               "source": src + "。負例", "input": base, "expected": recover_expected(base, None, sig_e, False)})
    write(out, "recover_signature.json", "recover_signature",
          "POST /v1/auth/recover の署名対象。K_rc_auth の署名が、challenge・登録する端末・新しい資格情報のハッシュを束縛する。",
          ["protocol/openapi.yaml recover", "ARCH 付録 A.2a / A.4"], vs,
          ENC_COMMON + " `credentials_canonical_utf8` は 5 要素(kdf_salt の Base64、`alg:opslimit:memlimit`、account_auth_pk の Base64、E_wrap の Base64、admin_sign_wrap の Base64 または空)を LF で連結した文字列で、その SHA-256 の小文字 hex を署名対象の末尾に入れる。署名鍵は RC と member_id(= accountId)から導く K_rc_auth の Ed25519。")


# ---------------------------------------------------------------- credentials_change(PUT /v1/me/credentials の current_auth_sig)


def recovery_canonical(r) -> str:
    """復旧コード作り直しの canonical。recovery_wrap と recovery_auth_pk の Base64 を LF で連結。"""
    return r["recovery_wrap_b64"] + "\n" + r["recovery_auth_pk_b64"]


def credchange_message(i) -> tuple:
    """"GKX-CREDCHANGE-v1\n" ‖ member_id ‖ "\n" ‖ device_id ‖ "\n" ‖ sha256hex(credentials の canonical) ‖ "\n" ‖ sha256hex(recovery の canonical)。
    credentials / recovery が無いときは、その canonical を空文字列として SHA-256 を取る(= sha256hex(""))【仮定】。"""
    cc_ = creds_canonical(i["credentials"]) if i["credentials"] else ""
    rc_ = recovery_canonical(i["recovery"]) if i["recovery"] else ""
    ch = hashlib.sha256(cc_.encode("utf-8")).hexdigest()
    rh = hashlib.sha256(rc_.encode("utf-8")).hexdigest()
    return cc_, ch, rc_, rh, f"GKX-CREDCHANGE-v1\n{i['member_id']}\n{i['device_id']}\n{ch}\n{rh}"


def credchange_input(vid, with_creds: bool, with_recovery: bool, admin: bool):
    ri = recover_input(vid, admin)
    return {
        "member_id": ri["member_id"],
        "device_id": ri["device_id"],
        "current_auth_seed_hex": det(vid + ":old-auth-seed", 32).hex(),
        "credentials": ri["credentials"] if with_creds else None,
        "recovery": {
            "recovery_wrap_b64": b64(det(vid + ":new-recovery-wrap", 104 if admin else 72)),
            "recovery_auth_pk_b64": b64(ed_keypair(det(vid + ":new-recovery-auth-seed", 32))[0]),
        } if with_recovery else None,
    }


def credchange_expected(i, sig: bytes, verifies: bool):
    cc_, ch, rc_, rh, msg = credchange_message(i)
    pk, _ = ed_keypair(bytes.fromhex(i["current_auth_seed_hex"]))
    return {
        "credentials_canonical_utf8": cc_, "credentials_sha256_hex": ch,
        "recovery_canonical_utf8": rc_, "recovery_sha256_hex": rh,
        "message_utf8": msg, "message_hex": msg.encode("utf-8").hex(),
        "current_auth_pk_hex": pk.hex(),
        "signature_hex": sig.hex(), "signature_b64": b64(sig), "signature_verifies": verifies,
    }


def gen_credentials_change(out):
    src = "ARCH 付録 A.4(パスワード変更)/ protocol/openapi.yaml updateCredentials。署名は現在の account_auth(旧 AK の authSeed)の Ed25519(libsodium crypto_sign_detached)"
    vs = []
    for vid, wc, wr, admin, desc in [
        ("credchange-both", True, True, False, "パスワード変更と復旧コードの作り直しを同時に行う(member)"),
        ("credchange-creds-only", True, False, False, "パスワード変更だけ(recovery の canonical は空文字列として束縛)"),
        ("credchange-recovery-only", False, True, False, "復旧コードの作り直しだけ(credentials の canonical は空文字列として束縛)"),
        ("credchange-admin", True, True, True, "管理者の変更(admin_sign_wrap と 104 バイトの recovery_wrap を含めて束縛)"),
    ]:
        i = credchange_input(vid, wc, wr, admin)
        _, _, _, _, msg = credchange_message(i)
        pk, sk = ed_keypair(bytes.fromhex(i["current_auth_seed_hex"]))
        sig = ed_sign(msg.encode("utf-8"), sk)
        assert ed_verify(sig, msg.encode("utf-8"), pk)
        vs.append({"id": vid, "description": desc, "source": src, "input": i, "expected": credchange_expected(i, sig, True)})
    base = vs[0]["input"]
    _, _, _, _, msg0 = credchange_message(base)
    pk0, sk0 = ed_keypair(bytes.fromhex(base["current_auth_seed_hex"]))
    sig0 = ed_sign(msg0.encode("utf-8"), sk0)

    def mut(f):
        i = json.loads(json.dumps(base))
        f(i)
        return i
    negs = [
        ("neg-credchange-ewrap-changed", "新しい E_wrap を差し替えた", mut(lambda i: i["credentials"].update(e_wrap_personal_sk_b64=b64(det("neg-cc-ewrap", 72))))),
        ("neg-credchange-auth-pk-changed", "新しい account_auth_pk を差し替えた(攻撃者の鍵への乗っ取り防止)", mut(lambda i: i["credentials"].update(account_auth_pk_b64=b64(ed_keypair(det("neg-cc-auth", 32))[0])))),
        ("neg-credchange-kdf-params-changed", "kdf_params(memlimit)を弱いものに差し替えた", mut(lambda i: i["credentials"]["kdf_params"].update(memlimit=8192))),
        ("neg-credchange-recovery-wrap-changed", "新しい recovery_wrap を差し替えた", mut(lambda i: i["recovery"].update(recovery_wrap_b64=b64(det("neg-cc-rwrap", 72))))),
        ("neg-credchange-recovery-auth-pk-changed", "新しい recovery_auth_pk を差し替えた(復旧コードの乗っ取り防止)", mut(lambda i: i["recovery"].update(recovery_auth_pk_b64=b64(ed_keypair(det("neg-cc-rauth", 32))[0])))),
        ("neg-credchange-recovery-removed", "recovery を外した(署名は両方を束縛した値)", mut(lambda i: i.update(recovery=None))),
        ("neg-credchange-credentials-removed", "credentials を外した(署名は両方を束縛した値)", mut(lambda i: i.update(credentials=None))),
        ("neg-credchange-device-changed", "要求を送る端末 ID を差し替えた(別端末への流用防止)", mut(lambda i: i.update(device_id=uuid("neg-cc-dev")))),
        ("neg-credchange-member-changed", "メンバー ID を差し替えた", mut(lambda i: i.update(member_id=uuid("neg-cc-member")))),
    ]
    for vid, desc, i in negs:
        _, _, _, _, m = credchange_message(i)
        assert not ed_verify(sig0, m.encode("utf-8"), pk0)
        vs.append({"id": vid, "description": desc + "。signature_hex は変更前の入力に対する正しい署名で、変更後の署名対象では検証に失敗する",
                   "source": src + "。負例", "input": i, "expected": credchange_expected(i, sig0, False)})
    # 現在の鍵ではなく、新しい account_auth 鍵(または別の鍵)で署名した値は通らない(旧パスワードを知っている証明)
    new_pk, new_sk = ed_keypair(det("neg-cc-newkey", 32))
    sig_n = ed_sign(msg0.encode("utf-8"), new_sk)
    assert not ed_verify(sig_n, msg0.encode("utf-8"), pk0)
    vs.append({"id": "neg-credchange-signed-by-other-key", "description": "現在の account_auth 以外の鍵で署名した(旧パスワードを知らない者)。登録済みの account_auth_pk では検証に失敗する",
               "source": src + "。負例", "input": base, "expected": credchange_expected(base, sig_n, False)})
    # 用途分離
    enroll_msg = f"GKX-ENROLL-v1\n{base['member_id']}\n{b64(det('neg-cc-chal', 32))}\n{base['device_id']}\n{b64(det('neg-cc-devpk', 32))}".encode()
    sig_e = ed_sign(enroll_msg, sk0)
    assert not ed_verify(sig_e, msg0.encode("utf-8"), pk0)
    vs.append({"id": "neg-credchange-signed-as-enroll", "description": "enroll-device の署名対象(GKX-ENROLL-v1)で署名した値は credentials_change としては検証に失敗する(署名の用途分離)",
               "source": src + "。負例", "input": base, "expected": credchange_expected(base, sig_e, False)})
    write(out, "credentials_change.json", "credentials_change",
          "PUT /v1/me/credentials の current_auth_sig(現在のパスワードを知っている証明)の署名対象。署名鍵は現在の account_auth(旧 AK から導く authSeed の Ed25519)。",
          ["protocol/openapi.yaml updateCredentials", "ARCH 付録 A.3 / A.4"], vs,
          ENC_COMMON + " `credentials_canonical_utf8` は recover と同じ 5 要素(admin_sign_wrap が無ければ最後は空)を LF で連結した文字列、`recovery_canonical_utf8` は recovery_wrap と recovery_auth_pk の Base64 を LF で連結した文字列。"
          "どちらも無いときは空文字列として SHA-256 を取る(sha256hex(\"\") = e3b0c442…)。署名対象 = `GKX-CREDCHANGE-v1\\n` ‖ member_id ‖ `\\n` ‖ device_id ‖ `\\n` ‖ credentials のハッシュ ‖ `\\n` ‖ recovery のハッシュ(末尾改行なし)。")


# ---------------------------------------------------------------- auth_challenge(偽ソルト)


def fake_recovery_wrap(secret: bytes, member_id: str) -> bytes:
    """未知メンバー向けの決定論的な偽 recovery_wrap(列挙対策)。

    長さ = 104(SHA-256(member_id の ASCII) の最終バイトの最下位ビットが 1)または 72(0)。
    本体 = (BLAKE2b-512(key=secret, "GKX-FAKERECOVERY-v1" ‖ member_id ‖ 0x00) ‖ BLAKE2b-512(同 ‖ 0x01)) の先頭 length バイト。
    """
    mid = member_id.encode("ascii")
    n = 104 if hashlib.sha256(mid).digest()[31] & 1 else 72
    stream = gh(b"GKX-FAKERECOVERY-v1" + mid + b"\x00", 64, secret) + gh(b"GKX-FAKERECOVERY-v1" + mid + b"\x01", 64, secret)
    return stream[:n]


def gen_auth_challenge(out):
    """未知メンバー向けの決定論的な偽ソルトと偽 recovery_wrap(列挙対策)。salt = BLAKE2b-128(key=server_secret, "GKX-FAKESALT-v1" ‖ member_id)。"""
    secret = det("fakesalt:server-secret", 32)
    vs = []
    for vid in ["fakesalt-1", "fakesalt-2", "fakesalt-3", "fakesalt-4"]:
        mid = uuid(vid + ":member")
        salt = gh(b"GKX-FAKESALT-v1" + mid.encode("ascii"), 16, secret)
        fw = fake_recovery_wrap(secret, mid)
        vs.append({
            "id": vid,
            "description": "未知のメンバー ID に返す偽ソルトと偽 recovery_wrap。メンバー ID とサーバーの秘密だけで決まり、同じ入力なら毎回同じ値になる",
            "source": "ARCH 付録 A.4(Phase 4 で確定)。BLAKE2b(鍵付き、libsodium crypto_generichash)。偽 recovery_wrap は FR-009 の復旧コードの改訂で追加",
            "input": {"server_secret_hex": secret.hex(), "member_id": mid},
            "expected": {"message_hex": (b"GKX-FAKESALT-v1" + mid.encode("ascii")).hex(), "kdf_salt_hex": salt.hex(), "kdf_salt_b64": b64(salt),
                         "fake_recovery_wrap_hex": fw.hex(), "fake_recovery_wrap_b64": b64(fw), "fake_recovery_wrap_length": len(fw)},
        })
    assert vs[0]["expected"]["kdf_salt_hex"] != vs[1]["expected"]["kdf_salt_hex"]
    assert {v["expected"]["fake_recovery_wrap_length"] for v in vs} == {72, 104}, "72 と 104 の両方が含まれること"
    write(out, "auth_challenge.json", "auth_challenge",
          "POST /v1/auth/challenge が未知のメンバーに返す偽ソルトと、POST /v1/auth/recovery-challenge が返す偽 recovery_wrap の作り方。",
          ["docs/design/ARCH_GilKaxa.md 付録 A.4", "protocol/openapi.yaml authChallenge / recoveryChallenge"],
          vs, ENC_COMMON)


# ---------------------------------------------------------------- item_aead


def item_ad(vault_id, item_id, version, schema_ver) -> bytes:
    return uuid_bytes(vault_id) + uuid_bytes(item_id) + version.to_bytes(8, "big") + schema_ver.to_bytes(4, "big")


def item_vector(vid, desc, plaintext: str, version, schema_ver, vault_label="vault-A", item_label="item-A", key_label="vk-A"):
    vault_id, item_id = uuid(vault_label), uuid(item_label)
    key = det(key_label, 32)
    nonce = det(f"{vid}:nonce", 24)
    padded = nb.sodium_pad(plaintext.encode("utf-8"), 32)
    ad = item_ad(vault_id, item_id, version, schema_ver)
    ct = aead_enc(padded, ad, nonce, key)
    blob = nonce + ct
    assert aead_dec(ct, ad, nonce, key) == padded
    assert nb.sodium_unpad(padded, 32) == plaintext.encode("utf-8")
    return {
        "id": vid,
        "mode": "encrypt",
        "description": desc,
        "source": "ARCH 付録 A.3(AEAD(key=VK, ad = vault_id ‖ item_id ‖ version ‖ schema_ver, pt = pad(JSON)))。AD のバイト表現は【仮定】(README 参照)。libsodium crypto_aead_xchacha20poly1305_ietf_encrypt / sodium_pad",
        "input": {
            "vault_key_hex": key.hex(),
            "vault_id": vault_id,
            "item_id": item_id,
            "version": version,
            "schema_ver": schema_ver,
            "nonce_hex": nonce.hex(),
            "plaintext_utf8": plaintext,
            "pad_block_size": 32,
        },
        "expected": {
            "ad_hex": ad.hex(),
            "padded_plaintext_hex": padded.hex(),
            "blob_hex": blob.hex(),
            "blob_b64": b64(blob),
            "blob_length": len(blob),
        },
    }


def gen_item_aead(out):
    vs = []
    js1 = json.dumps({"type": "login", "name": "Example", "username": "alice", "password": "p@ss"}, separators=(",", ":"), ensure_ascii=False)
    js2 = json.dumps({"type": "login", "name": "例", "username": "花子", "password": "x" * 40}, separators=(",", ":"), ensure_ascii=False)
    vs.append(item_vector("item-v1", "版 1。本文は 32 バイト境界に収まらず ISO/IEC 7816-4 方式でパディングされる", js1, 1, 1))
    vs.append(item_vector("item-v2-same-plaintext", "同じ本文の版 2(版が違うので AD も暗号文も別になる)", js1, 2, 1))
    vs.append(item_vector("item-v1-nonascii", "非 ASCII を含む本文(UTF-8 のバイト長でパディング)", js2, 1, 1))
    # 本文がちょうど 32 バイトの倍数(さらに 32 バイトのパディングブロックが付く)
    exact = "a" * 32
    vs.append(item_vector("item-exact-block", "本文がちょうど 32 バイト。末尾に 32 バイトのパディングブロックが追加される", exact, 3, 1))
    vs.append(item_vector("item-large-version-schema", "大きな版番号とスキーマ版(AD の整数は固定幅のビッグエンディアン)", js1, 4294967297, 7))
    # 負例: 正しい blob を AD の 1 要素だけ変えて開く
    p = vs[0]
    key = bytes.fromhex(p["input"]["vault_key_hex"])
    blob = p["expected"]["blob_hex"]
    nonce_b, ct_b = bytes.fromhex(blob)[:24], bytes.fromhex(blob)[24:]
    base_in = {"vault_key_hex": key.hex(), "blob_hex": blob, "vault_id": p["input"]["vault_id"],
               "item_id": p["input"]["item_id"], "version": 1, "schema_ver": 1}
    muts = [
        ("neg-item-version-swapped", "版を 2 に差し替えて開く(古い暗号文を新しい版として渡す入れ替えの検出)", {"version": 2}),
        ("neg-item-schema-ver", "schema_ver を変えて開く", {"schema_ver": 2}),
        ("neg-item-other-item", "別のアイテム ID で開く(アイテム間の差し替え)", {"item_id": uuid("item-B")}),
        ("neg-item-other-vault", "別の保管庫 ID で開く", {"vault_id": uuid("vault-B")}),
        ("neg-item-wrong-key", "別の保管庫の鍵で開く", {"vault_key_hex": det("vk-B", 32).hex()}),
    ]
    for vid, desc, mut in muts:
        inp = dict(base_in)
        inp.update(mut)
        ad = item_ad(inp["vault_id"], inp["item_id"], inp["version"], inp["schema_ver"])
        assert aead_dec(ct_b, ad, nonce_b, bytes.fromhex(inp["vault_key_hex"])) is None
        vs.append({"id": vid, "mode": "open_fails", "description": desc,
                   "source": "ARCH 付録 A.3。負例(AEAD の検証は失敗しなければならない)",
                   "input": inp, "expected": {"opens": False}})
    t = bytearray(bytes.fromhex(blob))
    t[-1] ^= 1
    inp = dict(base_in)
    inp["blob_hex"] = bytes(t).hex()
    vs.append({"id": "neg-item-tag-flipped", "mode": "open_fails", "description": "タグの末尾 1 ビットを反転すると開けない",
               "source": "ARCH 付録 A.3。負例", "input": inp, "expected": {"opens": False}})
    write(out, "item_aead.json", "item_aead",
          "アイテム AEAD(XChaCha20-Poly1305-IETF)。AD = vault_id(16B)‖ item_id(16B)‖ version(u64 BE)‖ schema_ver(u32 BE)、平文は sodium_pad(ブロック 32)。blob = nonce(24) ‖ ct ‖ tag(16)。",
          ["docs/design/ARCH_GilKaxa.md 付録 A.1, A.3", "libsodium crypto_aead_xchacha20poly1305_ietf_* / sodium_pad"],
          vs,
          ENC_COMMON + " `encrypt` は入力から blob を再計算できる(ノンスは入力で与える固定値。本番はランダム)。`open_fails` は復号が失敗すること。復号の成功側は `encrypt` の blob を同じ入力で開いて `plaintext_utf8` に戻ること。")


# ---------------------------------------------------------------- seal


def gen_seal(out):
    vs = []
    for vid, msg_label, n in [("seal-vk-32", "vk-seal-1", 32), ("seal-64", "msg-seal-2", 64)]:
        rseed = det(vid + ":recipient-seed", 32)
        rpk, rsk = box_keypair(rseed)
        eseed = det(vid + ":ephemeral-seed", 32)
        msg = det(msg_label, n)
        sealed = seal_deterministic(msg, rpk, eseed)
        assert seal_open(sealed, rpk, rsk) == msg  # 本物の crypto_box_seal_open で開く
        assert len(sealed) == n + 48
        vs.append({
            "id": vid, "mode": "seal_open",
            "description": f"{n} バイトを受信者の公開鍵で包んだ封筒。固定鍵で開けること(Kotlin は開く側のみ必須)",
            "source": "ARCH 付録 A.1 / A.3(vault_key_wrap = crypto_box_seal)。封筒は crypto_box_seal と同じ構成(README 参照)で作り、libsodium の crypto_box_seal_open で開けることを生成時に確認",
            "input": {"recipient_seed_hex": rseed.hex(), "ephemeral_seed_hex": eseed.hex(), "message_hex": msg.hex()},
            "expected": {"recipient_pk_hex": rpk.hex(), "recipient_sk_hex": rsk.hex(), "sealed_hex": sealed.hex(),
                         "sealed_length": len(sealed), "opens": True},
        })
    p = vs[0]
    rpk, rsk = bytes.fromhex(p["expected"]["recipient_pk_hex"]), bytes.fromhex(p["expected"]["recipient_sk_hex"])
    sealed = bytes.fromhex(p["expected"]["sealed_hex"])
    opk, osk = box_keypair(det("seal-other-recipient", 32))
    assert seal_open(sealed, opk, osk) is None
    t = bytearray(sealed)
    t[-1] ^= 1
    assert seal_open(bytes(t), rpk, rsk) is None
    t2 = bytearray(sealed)
    t2[0] ^= 1
    assert seal_open(bytes(t2), rpk, rsk) is None
    vs.append({"id": "neg-seal-other-recipient", "mode": "open_fails", "description": "別の受信者の鍵では開けない",
               "source": "libsodium crypto_box_seal_open。負例",
               "input": {"recipient_pk_hex": opk.hex(), "recipient_sk_hex": osk.hex(), "sealed_hex": sealed.hex()},
               "expected": {"opens": False}})
    vs.append({"id": "neg-seal-tampered-tail", "mode": "open_fails", "description": "暗号文の末尾を 1 ビット反転すると開けない",
               "source": "libsodium crypto_box_seal_open。負例",
               "input": {"recipient_pk_hex": rpk.hex(), "recipient_sk_hex": rsk.hex(), "sealed_hex": bytes(t).hex()},
               "expected": {"opens": False}})
    vs.append({"id": "neg-seal-tampered-ephemeral-pk", "mode": "open_fails", "description": "エフェメラル公開鍵の先頭を 1 ビット反転すると開けない",
               "source": "libsodium crypto_box_seal_open。負例",
               "input": {"recipient_pk_hex": rpk.hex(), "recipient_sk_hex": rsk.hex(), "sealed_hex": bytes(t2).hex()},
               "expected": {"opens": False}})
    write(out, "seal.json", "seal",
          "crypto_box_seal の入出力。封筒 = エフェメラル公開鍵(32) ‖ crypto_box(msg)(msg+16)。エフェメラル鍵を固定シードにして決定論的に再生成できる。",
          ["docs/design/ARCH_GilKaxa.md 付録 A.1, A.3", "libsodium crypto_box_seal / crypto_box_seal_open / crypto_box_seed_keypair"],
          vs,
          ENC_COMMON + " 受信者の鍵は `crypto_box_seed_keypair(recipient_seed)`。`seal_open` の封筒は受信者の鍵で開けて `message_hex` に戻ること(ランダムなエフェメラル鍵を使う本番の seal と同じ形式)。")


# ---------------------------------------------------------------- version_sequence / rollback / proto


class Server:
    """付録 B.3 の参照モデル(1 保管庫、seq は全体で単調増加)。"""

    def __init__(self):
        self.seq = 0
        self.items = {}  # item -> list of dict

    def put(self, role, item, base, blob, deleted=False):
        if role == "viewer":
            return {"status": 403, "error_code": "viewer_cannot_write"}
        hist = self.items.get(item)
        if hist is None and deleted:
            return {"status": 404, "error_code": "not_found"}
        head = hist[-1]["version"] if hist else 0
        if base != head:
            return {"status": 409, "error_code": "version_conflict", "latest": dict(hist[-1])} if hist else \
                {"status": 409, "error_code": "version_conflict", "latest": None}
        self.seq += 1
        rec = {"version": head + 1, "seq": self.seq, "blob_hex": blob, "deleted": deleted}
        self.items.setdefault(item, []).append(rec)
        return {"status": 200, "version": rec["version"], "seq": rec["seq"]}


def gen_version_sequence(out):
    vs = []

    def scenario(vid, desc, steps, source):
        srv = Server()
        outsteps = []
        for i, s in enumerate(steps):
            blob = "" if s["op"] == "delete" else det(f"{vid}:blob:{i}", 40).hex()
            res = srv.put(s["role"], s["item"], s["base_version"], blob, deleted=(s["op"] == "delete"))
            st = {"op": s["op"], "actor_role": s["role"], "item": s["item"], "base_version": s["base_version"],
                  "blob_hex": blob}
            exp = {"status": res["status"]}
            for k in ("version", "seq", "error_code"):
                if k in res:
                    exp[k] = res[k]
            if "latest" in res:
                exp["latest"] = res["latest"]
            st["expected"] = exp
            outsteps.append(st)
        hist = {k: list(reversed(v)) for k, v in srv.items.items()}  # version 降順(GET .../versions の順)
        vs.append({"id": vid, "description": desc, "source": source,
                   "input": {"steps": outsteps},
                   "expected": {"final_seq": srv.seq, "histories": hist}})

    E, V = "editor", "viewer"
    scenario("seq-basic-append", "新規作成(base 0)→ 更新 → 更新。version は 1,2,3、seq は全アイテム通しで増える",
             [dict(op="put", role=E, item="i1", base_version=0), dict(op="put", role=E, item="i2", base_version=0),
              dict(op="put", role=E, item="i1", base_version=1), dict(op="put", role=E, item="i1", base_version=2)],
             "ARCH 付録 B.3(version = head + 1、seq 採番)")
    scenario("seq-conflict-lww", "別端末が先に更新した後の PUT は 409 で最新版を返す。M1 のクライアントは base を最新にして再投稿(LWW)し、上書きされた版は履歴に残る",
             [dict(op="put", role=E, item="i1", base_version=0), dict(op="put", role=E, item="i1", base_version=1),
              dict(op="put", role=E, item="i1", base_version=1),
              dict(op="put", role=E, item="i1", base_version=2)],
             "ARCH 付録 B.3(不一致 → 409 + 最新版。M1: 最新の上に再投稿 = LWW)")
    scenario("seq-conflict-edges", "base_version が古い・未来・新規なのに既存、はいずれも 409(一致のみ受理)",
             [dict(op="put", role=E, item="i1", base_version=0), dict(op="put", role=E, item="i1", base_version=0),
              dict(op="put", role=E, item="i1", base_version=5), dict(op="put", role=E, item="i1", base_version=1)],
             "ARCH 付録 B.3")
    scenario("seq-viewer-forbidden", "role=viewer の PUT / DELETE は 403(版も seq も進まない)",
             [dict(op="put", role=E, item="i1", base_version=0), dict(op="put", role=V, item="i1", base_version=1),
              dict(op="delete", role=V, item="i1", base_version=1), dict(op="put", role=E, item="i1", base_version=1)],
             "ARCH 付録 B.3(見るだけ権限)/ §12.4")
    scenario("seq-delete-restore", "削除は deleted=true で空 blob の版を追加(version 3)。復元は deleted=false の新しい版(version 4)。未知のアイテムの削除は 404、古い base の削除は 409",
             [dict(op="put", role=E, item="i1", base_version=0), dict(op="put", role=E, item="i1", base_version=1),
              dict(op="delete", role=E, item="i1", base_version=1), dict(op="delete", role=E, item="i1", base_version=2),
              dict(op="put", role=E, item="i1", base_version=3), dict(op="delete", role=E, item="nope", base_version=1)],
             "ARCH 付録 B.3(tombstone)/ protocol/openapi.yaml deleteItem【仮定: DELETE の blob は空】")
    write(out, "version_sequence.json", "version_sequence",
          "版管理(base_version / version / seq / 409 / 403 / tombstone)の操作列と期待結果。空のサーバーに steps を順に適用する。",
          ["docs/design/ARCH_GilKaxa.md 付録 B.3", "protocol/openapi.yaml putItem / deleteItem / listItemVersions"],
          vs,
          "`blob_hex` は不透明なバイト列(サーバーは中身を見ない)。`actor_role` は保管庫での役割(editor / viewer)。`op=delete` の blob は空。`latest` は 409 の本文の `latest`(vault_id / item_id / author_member / created_at は省略)。`histories` は `GET .../versions` と同じ version 降順。")


def gen_rollback(out):
    vs = []
    cases = [
        ("rb-apply-next", "既知の次の版・進んだ seq は適用", 3, 100, 4, 101, "apply"),
        ("rb-apply-skip", "版が飛んでも(他端末が複数回更新)進んでいれば適用", 3, 100, 7, 130, "apply"),
        ("rb-version-regress", "受信した version が既知より小さい(ロールバック)→ 警告して適用しない", 3, 100, 2, 101, "warn_rollback"),
        ("rb-seq-regress", "seq が既知のカーソルより小さい(サーバーの巻き戻し)→ 警告して適用しない", 3, 100, 4, 99, "warn_rollback"),
        ("rb-both-regress", "version も seq も逆行 → 警告して適用しない", 5, 200, 4, 150, "warn_rollback"),
        ("rb-new-item", "未知のアイテム(known_version = 0)の version 1 は適用", 0, 100, 1, 101, "apply"),
    ]
    for vid, desc, kv, kc, rv, rs, act in cases:
        vs.append({"id": vid, "description": desc, "source": "ARCH 付録 B.3(ロールバック検出)/ §7.2(同期・受信)",
                   "input": {"known_item_version": kv, "known_cursor": kc, "received_version": rv, "received_seq": rs},
                   "expected": {"action": act}})
    write(out, "rollback_detection.json", "rollback_detection",
          "クライアントの受信側の版逆行・seq 逆行の検出。version < 既知 または seq < カーソル なら警告して適用しない。",
          ["docs/design/ARCH_GilKaxa.md 付録 B.3, §7.2"], vs,
          "整数のみ。`known_cursor` は最後に適用した seq。")


def gen_proto(out):
    vs = []
    cases = [
        ("proto-current", 2, 1, "2", 200, None, "ok"),
        ("proto-previous", 2, 1, "1", 200, None, "ok"),
        ("proto-too-old", 2, 1, "0", 426, "unsupported_proto", "app_update_required"),
        ("proto-too-new", 2, 1, "3", 426, "unsupported_proto", "server_update_required"),
        ("proto-m1-current", 1, 1, "1", 200, None, "ok"),
        ("proto-m1-too-new", 1, 1, "2", 426, "unsupported_proto", "server_update_required"),
        ("proto-m1-too-old", 1, 1, "0", 426, "unsupported_proto", "app_update_required"),
        ("proto-missing", 1, 1, None, 426, "invalid_proto", None),
        ("proto-not-integer", 1, 1, "one", 426, "invalid_proto", None),
        ("proto-empty", 1, 1, "", 426, "invalid_proto", None),
    ]
    for vid, sp, smin, hv, status, code, action in cases:
        e = {"status": status}
        if code:
            e["error_code"] = code
            e["body_proto"] = sp
            e["body_min_proto"] = smin
        e["client_action"] = action
        vs.append({"id": vid, "description": f"サーバー proto={sp} / min_proto={smin}、X-GK-Proto={hv!r}",
                   "source": "ARCH 付録 B.2",
                   "input": {"server_proto": sp, "server_min_proto": smin, "x_gk_proto": hv}, "expected": e})
    write(out, "proto_negotiation.json", "proto_negotiation",
          "X-GK-Proto の受理判定(サーバー)とクライアントの表示判定。[min_proto, proto] に入れば受理、外れれば 426。",
          ["docs/design/ARCH_GilKaxa.md 付録 B.2"], vs,
          "`x_gk_proto` はヘッダの生文字列(null はヘッダなし)。`client_action` は 426 を受けたクライアントの表示(自分の版 < min_proto → app_update_required、自分の版 > proto → server_update_required)。ヘッダ不正は null。")


# ---------------------------------------------------------------- restore_declaration / restore_acceptance

CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def crockford(b: bytes) -> str:
    """Crockford Base32(大文字、パディングなし)。ビット数は 5 の倍数であること。"""
    bits = len(b) * 8
    assert bits % 5 == 0
    n = int.from_bytes(b, "big")
    return "".join(CROCKFORD[(n >> s) & 31] for s in range(bits - 5, -1, -5))


def restore_message(i) -> str:
    return f"GKX-RESTORE-v1\n{i['server_id']}\n{i['restore_id']}\n{i['base_restore_id']}\n{i['head_seq']}\n{i['declared_at']}"


def restore_code(i) -> str:
    m = f"GKX-RESTORE-CODE-v1\n{i['server_id']}\n{i['restore_id']}\n{i['base_restore_id']}\n{i['head_seq']}"
    c = crockford(hashlib.sha256(m.encode("utf-8")).digest()[:10])
    return "-".join(c[k:k + 4] for k in range(0, 16, 4))


def restore_expected(i, sig: bytes, verifies: bool):
    msg = restore_message(i)
    pk, _ = ed_keypair(bytes.fromhex(i["admin_sign_seed_hex"]))
    return {
        "message_utf8": msg,
        "message_hex": msg.encode("utf-8").hex(),
        "admin_sign_pk_hex": pk.hex(),
        "confirm_code": restore_code(i),
        "signature_hex": sig.hex(),
        "signature_b64": b64(sig),
        "signature_verifies": verifies,
    }


def gen_restore_declaration(out):
    vs = []
    src = "ARCH 付録 B.3a(復元の宣言)/ protocol/openapi.yaml postRestoreDeclaration。署名は管理者署名鍵の Ed25519(libsodium crypto_sign_detached)"
    admin_seed = det("restore:admin-sign-seed", 32)
    server_id = det("restore:server-id", 16).hex()
    initial = det("restore:lineage-0", 16).hex()
    r1 = det("restore:lineage-1", 16).hex()
    r2 = det("restore:lineage-2", 16).hex()
    pos = [
        ("restore-first", "初回の復元(初期の系統 → 1 回目の復元)", initial, r1, 100, 1795000000),
        ("restore-second", "2 回目の復元(1 回目の復元の系統で取ったバックアップから)", r1, r2, 4321, 1795086400),
        ("restore-same-backup-again", "同じバックアップをもう一度復元した(base と head_seq は初回と同じ、restore_id だけが違う)", initial, r2, 100, 1795090000),
        ("restore-empty-backup", "変更が 1 件もないバックアップ(head_seq = 0)", initial, r1, 0, 1795000001),
        ("restore-large-seq", "大きい head_seq(2^53 - 1。10 進の文字列にする)", r1, r2, 9007199254740991, 1795100000),
    ]
    for vid, desc, base_id, rid, head, at in pos:
        i = {"server_id": server_id, "restore_id": rid, "base_restore_id": base_id, "head_seq": head, "declared_at": at,
             "admin_sign_seed_hex": admin_seed.hex()}
        pk, sk = ed_keypair(admin_seed)
        msg = restore_message(i).encode("utf-8")
        sig = ed_sign(msg, sk)
        assert ed_verify(sig, msg, pk)
        vs.append({"id": vid, "description": desc, "source": src, "input": i, "expected": restore_expected(i, sig, True)})
    base = vs[0]["input"]
    msg0 = restore_message(base).encode("utf-8")
    pk0, sk0 = ed_keypair(admin_seed)
    sig0 = ed_sign(msg0, sk0)

    def mut(**kw):
        i = json.loads(json.dumps(base))
        i.update(kw)
        return i
    negs = [
        ("neg-restore-other-server", "別のサーバー(server_id)に差し替えた", mut(server_id=det("restore:other-server", 16).hex())),
        ("neg-restore-other-restore-id", "別の復元(restore_id)に差し替えた(過去の宣言を別の巻き戻しに使い回す)", mut(restore_id=r2)),
        ("neg-restore-other-base", "base_restore_id を差し替えた(端末に誤った切り戻し点を選ばせる)", mut(base_restore_id=r2)),
        ("neg-restore-head-seq-lowered", "head_seq を小さくした(宣言より古い状態を通す)", mut(head_seq=99)),
        ("neg-restore-head-seq-raised", "head_seq を大きくした", mut(head_seq=101)),
        ("neg-restore-declared-at-raised", "declared_at を新しくした(古い宣言を新しく見せる再利用)", mut(declared_at=1795999999)),
    ]
    for vid, desc, i in negs:
        assert not ed_verify(sig0, restore_message(i).encode("utf-8"), pk0)
        vs.append({"id": vid, "description": desc + "。signature_hex は変更前の入力に対する正しい署名で、変更後の署名対象では検証に失敗する",
                   "source": src + "。負例", "input": i, "expected": restore_expected(i, sig0, False)})
    # 管理者ではない鍵(侵害されたサーバーが作った鍵・一般メンバーの鍵)による署名
    _, sk_x = ed_keypair(det("restore:not-admin-seed", 32))
    sig_x = ed_sign(msg0, sk_x)
    assert not ed_verify(sig_x, msg0, pk0)
    vs.append({"id": "neg-restore-wrong-key", "description": "管理者署名鍵ではない鍵で署名した(偽の宣言)。端末が固定している管理者署名公開鍵では検証に失敗する",
               "source": src + "。負例", "input": base, "expected": restore_expected(base, sig_x, False)})
    # 用途の分離: 同じ管理者鍵でも、別の接頭辞の署名対象に対する署名は宣言として通らない
    other = ("GKX-APPROVE-v1\n" + restore_message(base).split("\n", 1)[1]).encode("utf-8")
    sig_o = ed_sign(other, sk0)
    assert not ed_verify(sig_o, msg0, pk0)
    vs.append({"id": "neg-restore-signed-as-approve", "description": "管理者鍵で、接頭辞だけが違う署名対象(GKX-APPROVE-v1)に署名した値は宣言としては検証に失敗する(署名の用途分離)",
               "source": src + "。負例", "input": base, "expected": restore_expected(base, sig_o, False)})
    write(out, "restore_declaration.json", "restore_declaration",
          "サーバー復元の宣言(管理者署名)の署名対象と確認コード。署名が server_id・restore_id・base_restore_id・head_seq・declared_at を束縛する。",
          ["docs/design/ARCH_GilKaxa.md 付録 B.3a", "protocol/openapi.yaml postRestoreDeclaration / getRestoreDeclaration"], vs,
          ENC_COMMON + " `server_id` / `restore_id` / `base_restore_id` は 16 バイト乱数の小文字 16 進 32 文字(文字列のまま署名対象に入れる)。"
          "`head_seq` / `declared_at`(Unix 秒)は 10 進整数の文字列にする。署名対象は 6 要素を LF で連結(末尾改行なし)。"
          "`confirm_code` は SHA-256(\"GKX-RESTORE-CODE-v1\\n\" ‖ server_id ‖ \"\\n\" ‖ restore_id ‖ \"\\n\" ‖ base_restore_id ‖ \"\\n\" ‖ head_seq)の先頭 10 バイトを"
          " Crockford Base32(大文字 16 文字)にして 4 文字ごとにハイフンで区切ったもの(declared_at は含めない)。")


# ---------------------------------------------------------------- approve_signature


def approve_message(member_id, personal_pk: bytes) -> bytes:
    return b"GKX-APPROVE-v1\n" + member_id.encode("ascii") + b"\n" + personal_pk


def approve_expected(i, sig: bytes, verifies: bool):
    msg = approve_message(i["member_id"], bytes.fromhex(i["personal_pk_hex"]))
    pk, _ = ed_keypair(bytes.fromhex(i["admin_sign_seed_hex"]))
    return {"message_hex": msg.hex(), "admin_sign_pk_hex": pk.hex(), "signature_hex": sig.hex(),
            "signature_b64": b64(sig), "signature_verifies": verifies}


def gen_approve_signature(out):
    vs = []
    src = "protocol/openapi.yaml approveMember【仮定】/ shared/app の ApprovalMessage。署名は管理者署名鍵の Ed25519(libsodium crypto_sign_detached)"
    admin_seed = det("approve:admin-sign-seed", 32)
    apk, ask = ed_keypair(admin_seed)
    for n in ["approve-1", "approve-2", "approve-3"]:
        member_id = uuid(n + ":member")
        ppk, _ = box_keypair(det(n + ":personal-seed", 32))
        i = {"member_id": member_id, "personal_pk_hex": ppk.hex(), "admin_sign_seed_hex": admin_seed.hex()}
        msg = approve_message(member_id, ppk)
        sig = ed_sign(msg, ask)
        assert ed_verify(sig, msg, apk)
        vs.append({"id": n, "description": "メンバーの承認署名(管理者署名鍵が member_id と personal_pk を束縛する)", "source": src, "input": i,
                   "expected": approve_expected(i, sig, True)})
    base = vs[0]["input"]
    msg0 = bytes.fromhex(vs[0]["expected"]["message_hex"])
    sig0 = bytes.fromhex(vs[0]["expected"]["signature_hex"])
    ppk0 = bytes.fromhex(base["personal_pk_hex"])

    def mut(**kw):
        i = dict(base)
        i.update(kw)
        return i
    flipped = bytes([ppk0[0] ^ 1]) + ppk0[1:]
    negs = [
        ("neg-approve-other-member", "別のメンバー ID に差し替えた(承認を他人に使い回す)", mut(member_id=uuid("approve-other:member"))),
        ("neg-approve-other-pk", "personal_pk を差し替えた(承認後に公開鍵をすり替える)", mut(personal_pk_hex=ppk_other_hex(ppk0))),
        ("neg-approve-pk-bitflip", "personal_pk の 1 ビットだけを変えた", mut(personal_pk_hex=flipped.hex())),
    ]
    for vid, desc, i in negs:
        assert not ed_verify(sig0, approve_message(i["member_id"], bytes.fromhex(i["personal_pk_hex"])), apk)
        vs.append({"id": vid, "description": desc + "。signature_hex は変更前の入力に対する正しい署名で、変更後の署名対象では検証に失敗する",
                   "source": src + "。負例", "input": i, "expected": approve_expected(i, sig0, False)})
    bad = bytes([sig0[0] ^ 1]) + sig0[1:]
    assert not ed_verify(bad, msg0, apk)
    vs.append({"id": "neg-approve-sig-bitflip", "description": "署名の 1 ビットだけを変えた", "source": src + "。負例", "input": base,
               "expected": approve_expected(base, bad, False)})
    _, sk_x = ed_keypair(det("approve:not-admin-seed", 32))
    sig_x = ed_sign(msg0, sk_x)
    assert not ed_verify(sig_x, msg0, apk)
    vs.append({"id": "neg-approve-wrong-key", "description": "管理者署名鍵ではない鍵(サーバーが作った鍵・一般メンバーの鍵)で署名した",
               "source": src + "。負例", "input": base, "expected": approve_expected(base, sig_x, False)})
    for vid, prefix, desc in [("neg-approve-signed-as-restore", b"GKX-RESTORE-v1", "復元の宣言の接頭辞"),
                              ("neg-approve-signed-as-enroll", b"GKX-ENROLL-v1", "端末登録の接頭辞")]:
        other = prefix + msg0[len(b"GKX-APPROVE-v1"):]
        sig_o = ed_sign(other, ask)
        assert not ed_verify(sig_o, msg0, apk)
        vs.append({"id": vid, "description": f"管理者鍵で、接頭辞だけが違う署名対象({desc})に署名した値は承認としては検証に失敗する(署名の用途分離)",
                   "source": src + "。負例", "input": base, "expected": approve_expected(base, sig_o, False)})
    write(out, "approve_signature.json", "approve_signature",
          "メンバー承認(approve)の署名対象。管理者署名鍵が member_id と personal_pk を束縛し、端末は共有時に招待 QR の鍵で検証する。",
          ["protocol/openapi.yaml approveMember", "ARCH 付録 A.5"], vs,
          ENC_COMMON + " 署名対象は `\"GKX-APPROVE-v1\\n\" ‖ member_id(ASCII) ‖ \"\\n\" ‖ personal_pk(生 32 バイト)`。"
          "生バイトを含むため UTF-8 文字列ではなく `message_hex` で持つ。末尾改行なし。")


def ppk_other_hex(ppk0: bytes) -> str:
    return box_keypair(det("approve-other:personal-seed", 32))[0].hex()


RESTORE_FUTURE_SKEW = 86400


def restore_decide(i):
    """端末の受け入れ判定(付録 B.3a)。検査の順序も仕様。"""
    loc, srv, d = i["local"], i["server"], i["declaration"]
    if srv["restore_id"] == loc["restore_id"]:
        if srv["head_seq"] < loc["cursor"] or srv["head_seq"] < loc["restore_head_seq"]:
            return {"action": "reject", "reason": "head_seq_regress"}
        return {"action": "proceed"}
    if d is None:
        return {"action": "pending", "reason": "declaration_missing"}
    if d["server_id"] != loc["server_id"]:
        return {"action": "reject", "reason": "server_id_mismatch"}
    if d["restore_id"] != srv["restore_id"]:
        return {"action": "reject", "reason": "restore_id_mismatch"}
    if not d["signature_valid"]:
        return {"action": "reject", "reason": "bad_signature"}
    if d["declared_at"] <= loc["declared_at_floor"]:
        return {"action": "reject", "reason": "declaration_replayed"}
    if d["declared_at"] > loc["now"] + RESTORE_FUTURE_SKEW:
        return {"action": "reject", "reason": "declared_at_in_future"}
    if srv["head_seq"] < d["head_seq"]:
        return {"action": "reject", "reason": "older_than_declared"}
    cut = d["head_seq"] if d["base_restore_id"] == loc["restore_id"] else 0
    return {"action": "accept", "cut_seq": cut, "new_cursor": min(loc["cursor"], cut),
            "new_restore_head_seq": d["head_seq"], "new_declared_at_floor": d["declared_at"]}


def gen_restore_acceptance(out):
    sid = det("restore:server-id", 16).hex()
    r0 = det("restore:lineage-0", 16).hex()
    r1 = det("restore:lineage-1", 16).hex()
    r2 = det("restore:lineage-2", 16).hex()
    now = 1795000600

    def loc(restore_id=r0, head=0, floor=1790000000, cursor=400):
        return {"server_id": sid, "restore_id": restore_id, "restore_head_seq": head, "declared_at_floor": floor, "cursor": cursor, "now": now}

    def decl(restore_id=r1, base=r0, head=100, at=1795000000, ok=True, server_id=sid):
        return {"server_id": server_id, "restore_id": restore_id, "base_restore_id": base, "head_seq": head, "declared_at": at, "signature_valid": ok}
    cases = [
        ("ra-same-proceed", "restore_id が同じで head_seq がカーソル以上 → 通常の同期", loc(), {"restore_id": r0, "head_seq": 450}, None, "proceed"),
        ("ra-same-head-regress", "restore_id が同じなのに head_seq がカーソルより小さい(宣言のない巻き戻し)→ 同期しない", loc(), {"restore_id": r0, "head_seq": 300}, None, "reject"),
        ("ra-same-declaration-ignored", "restore_id が同じなら宣言が添えられていても巻き戻さない(受け入れ済みの宣言の使い回し)", loc(restore_id=r1, head=100, floor=1795000000, cursor=500), {"restore_id": r1, "head_seq": 300}, decl(), "reject"),
        ("ra-same-below-restore-head", "受け入れた復元点(restore_head_seq)より小さい head_seq(カーソルが復元点より手前の端末でも検出する)", loc(restore_id=r1, head=100, floor=1795000000, cursor=40), {"restore_id": r1, "head_seq": 80}, None, "reject"),
        ("ra-pending", "restore_id が変わったが宣言が無い → 管理者の確認待ち(同期しない)", loc(), {"restore_id": r1, "head_seq": 100}, None, "pending"),
        ("ra-pending-device-behind", "カーソルが復元点より手前の端末でも、宣言が無ければ同期しない", loc(cursor=60), {"restore_id": r1, "head_seq": 100}, None, "pending"),
        ("ra-accept-base-current", "宣言が有効で、バックアップが自分の系統で取られた → 復元点まで巻き戻す", loc(), {"restore_id": r1, "head_seq": 100}, decl(), "accept"),
        ("ra-accept-device-behind", "カーソルが復元点より手前 → カーソルは変えない", loc(cursor=60), {"restore_id": r1, "head_seq": 100}, decl(), "accept"),
        ("ra-accept-lineage-advanced", "復元後に他の端末が書いて head_seq が進んでいる → 受け入れる", loc(), {"restore_id": r1, "head_seq": 500}, decl(), "accept"),
        ("ra-accept-base-other", "バックアップが自分の系統ではない(別の系統に戻した)→ カーソル 0 から取り直す", loc(restore_id=r1, head=100, floor=1795000000, cursor=700), {"restore_id": r2, "head_seq": 150}, decl(restore_id=r2, base=r0, head=150, at=1795000500), "accept"),
        ("ra-bad-signature", "宣言の署名が管理者署名公開鍵で検証できない → 同期しない", loc(), {"restore_id": r1, "head_seq": 100}, decl(ok=False), "reject"),
        ("ra-server-id-mismatch", "宣言の server_id が端末の固定値と違う → 同期しない", loc(), {"restore_id": r1, "head_seq": 100}, decl(server_id=det("restore:other-server", 16).hex()), "reject"),
        ("ra-restore-id-mismatch", "宣言の restore_id がサーバーの提示と違う(別の復元の宣言)→ 同期しない", loc(), {"restore_id": r2, "head_seq": 100}, decl(restore_id=r1), "reject"),
        ("ra-replayed-older", "宣言時刻が、受け入れ済みの宣言より古い(過去の宣言の再利用)→ 同期しない", loc(restore_id=r2, head=4321, floor=1795086400, cursor=5000), {"restore_id": r1, "head_seq": 100}, decl(base=r0, at=1795000000), "reject"),
        ("ra-replayed-equal", "宣言時刻が下限と等しい → 同期しない(必ず大きいこと)", loc(floor=1795000000), {"restore_id": r1, "head_seq": 100}, decl(), "reject"),
        ("ra-declared-in-future", "宣言時刻が端末の時計より 1 日を超えて未来 → 同期しない", loc(), {"restore_id": r1, "head_seq": 100}, decl(at=now + 86401), "reject"),
        ("ra-declared-future-within-skew", "宣言時刻が未来でも 1 日以内なら時計のずれとして受け入れる", loc(), {"restore_id": r1, "head_seq": 100}, decl(at=now + 86400), "accept"),
        ("ra-older-than-declared", "サーバーの head_seq が宣言の head_seq より小さい(宣言より古い状態)→ 同期しない", loc(), {"restore_id": r1, "head_seq": 90}, decl(), "reject"),
    ]
    vs = []
    for vid, desc, l, s, d, action in cases:
        i = {"local": l, "server": s, "declaration": d}
        e = restore_decide(i)
        assert e["action"] == action, (vid, e)
        vs.append({"id": vid, "description": desc, "source": "ARCH 付録 B.3a(端末の受け入れ条件)", "input": i, "expected": e})
    write(out, "restore_acceptance.json", "restore_acceptance",
          "サーバーの restore_id と復元の宣言に対する端末の判定(通常の同期 / 確認待ち / 拒否 / 受け入れて巻き戻す)。検査の順序も固定する。",
          ["docs/design/ARCH_GilKaxa.md 付録 B.3a"], vs,
          "ID は小文字 16 進 32 文字。時刻は Unix 秒。`local` は端末の保存値(`now` は端末の時計)、`server` は hello / sync の応答、`declaration` は"
          " GET /v1/restore-declaration の応答(404 は null)。`signature_valid` は restore_declaration.json の方法で検証した結果。"
          "`reason` は拒否・確認待ちの理由。`cut_seq` より大きい seq のローカル確定版を「復元前の版」として退避する。")


# ---------------------------------------------------------------- totp


RFC6238_SECRETS = {
    "SHA1": b"12345678901234567890",
    "SHA256": b"12345678901234567890123456789012",
    "SHA512": b"1234567890123456789012345678901234567890123456789012345678901234",
}
# RFC 6238 付録 B の表(時刻 → SHA1 / SHA256 / SHA512 の 8 桁)。生成した値をこの表と照合する
RFC6238_TABLE = [
    (59, "94287082", "46119246", "90693936"),
    (1111111109, "07081804", "68084774", "25091201"),
    (1111111111, "14050471", "67062674", "99943326"),
    (1234567890, "89005924", "91819424", "93441116"),
    (2000000000, "69279037", "90698825", "38618901"),
    (20000000000, "65353130", "77737706", "47863826"),
]
# RFC 4226 付録 D(カウンター 0〜9 の 6 桁)
RFC4226_TABLE = ["755224", "287082", "359152", "969429", "338314", "254676", "287922", "162583", "399871", "520489"]


def hotp(alg: str, secret: bytes, counter: int, digits: int) -> str:
    mac = hmac.new(secret, counter.to_bytes(8, "big"), getattr(hashlib, alg.lower())).digest()
    o = mac[-1] & 0x0F
    return str((int.from_bytes(mac[o:o + 4], "big") & 0x7FFFFFFF) % (10 ** digits)).zfill(digits)


def totp_vector(vid, desc, source, alg, secret: bytes, t, period, digits):
    counter = t // period
    return {
        "id": vid, "description": desc, "source": source,
        "input": {"algorithm": alg, "secret_hex": secret.hex(),
                  "secret_base32": base64.b32encode(secret).decode().rstrip("="),
                  "unix_time": t, "period": period, "digits": digits},
        "expected": {"counter": counter, "code": hotp(alg, secret, counter, digits)},
    }


def gen_totp(out):
    vs = []
    for t, *codes in RFC6238_TABLE:
        for alg, code in zip(("SHA1", "SHA256", "SHA512"), codes):
            v = totp_vector(f"rfc6238-{alg.lower()}-{t}", f"RFC 6238 付録 B: {alg}、時刻 {t}、8 桁",
                            "RFC 6238 Appendix B", alg, RFC6238_SECRETS[alg], t, 30, 8)
            assert v["expected"]["code"] == code, (alg, t)
            vs.append(v)
    for c, code in enumerate(RFC4226_TABLE):
        v = totp_vector(f"rfc4226-count-{c}", f"RFC 4226 付録 D: カウンター {c}、6 桁(period 1 でカウンター = 時刻)",
                        "RFC 4226 Appendix D", "SHA1", RFC6238_SECRETS["SHA1"], c, 1, 6)
        assert v["expected"]["code"] == code, c
        vs.append(v)
    # よく使われる形(6 桁・30 秒)と、境界(時刻 0、周期の切り替わり、60 秒周期、7 桁、先頭が 0 になる値)
    sec = det("totp:secret-20", 20)
    for vid, desc, alg, t, period, digits in [
        ("common-6-30", "6 桁・30 秒(既定の形)", "SHA1", 1795000000, 30, 6),
        ("time-zero", "時刻 0(カウンター 0)", "SHA1", 0, 30, 6),
        ("period-last-second", "周期の最後の 1 秒(次の 1 秒で変わる)", "SHA1", 1795000019, 30, 6),
        ("period-next-second", "周期の最初の 1 秒", "SHA1", 1795000020, 30, 6),
        ("period-60", "60 秒周期", "SHA256", 1795000000, 60, 6),
        ("digits-7", "7 桁", "SHA512", 1795000000, 30, 7),
    ]:
        vs.append(totp_vector(vid, desc, "RFC 6238 §4(T = floor(時刻 / 周期))", alg, sec, t, period, digits))
    assert vs[-4]["expected"]["code"] != vs[-3]["expected"]["code"]
    zero = next(t for t in range(1795000000, 1795300000, 30) if hotp("SHA1", sec, t // 30, 6).startswith("0"))
    vs.append(totp_vector("leading-zero", "先頭が 0 のコード(桁を落とさない)", "RFC 4226 §5.3", "SHA1", sec, zero, 30, 6))
    write(out, "totp.json", "totp",
          "TOTP(RFC 6238)と HOTP(RFC 4226)。HMAC は Python 標準の hmac / hashlib で計算し、RFC の表と一致することを生成時に確認する。",
          ["RFC 6238 Appendix B", "RFC 4226 Appendix D", "docs/adr/ADR_005_os-crypto.md"],
          vs, ENC_COMMON + " `secret_base32` は RFC 4648 の Base32(パディングなし)。`unix_time` は秒。")


# ---------------------------------------------------------------- passkey(ADR-019)

# P-256(secp256r1)。ベクタの生成専用の素朴な実装(定数時間ではない。製品のコードでは使わない)。
# 正しさは、生成時に RFC 6979 付録 A.2.5 の表と照合し、`check.py` が openssl(別経路)で検証して確かめる
P256_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
P256_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
P256_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
P256_G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
          0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)


def p256_add(a, b):
    if a is None:
        return b
    if b is None:
        return a
    (x1, y1), (x2, y2) = a, b
    if x1 == x2 and (y1 + y2) % P256_P == 0:
        return None
    if a == b:
        lam = (3 * x1 * x1 - 3) * pow(2 * y1, -1, P256_P) % P256_P
    else:
        lam = (y2 - y1) * pow(x2 - x1, -1, P256_P) % P256_P
    x3 = (lam * lam - x1 - x2) % P256_P
    return x3, (lam * (x1 - x3) - y1) % P256_P


def p256_mul(k: int, pt):
    acc = None
    while k:
        if k & 1:
            acc = p256_add(acc, pt)
        pt = p256_add(pt, pt)
        k >>= 1
    return acc


def p256_public(d: int) -> bytes:
    """X9.63 の非圧縮の公開鍵(04 || X || Y。65 バイト)。"""
    x, y = p256_mul(d, P256_G)
    return b"\x04" + x.to_bytes(32, "big") + y.to_bytes(32, "big")


def rfc6979_k(d: int, h1: bytes) -> int:
    """RFC 6979 §3.2(HMAC-SHA-256、P-256)。h1 は SHA-256 のダイジェスト(32 バイト = 位数の長さなので切り詰め不要)。"""
    x = d.to_bytes(32, "big")
    hm = (int.from_bytes(h1, "big") % P256_N).to_bytes(32, "big")
    v, k = b"\x01" * 32, b"\x00" * 32
    k = hmac.new(k, v + b"\x00" + x + hm, hashlib.sha256).digest()
    v = hmac.new(k, v, hashlib.sha256).digest()
    k = hmac.new(k, v + b"\x01" + x + hm, hashlib.sha256).digest()
    v = hmac.new(k, v, hashlib.sha256).digest()
    while True:
        v = hmac.new(k, v, hashlib.sha256).digest()
        cand = int.from_bytes(v, "big")
        if 1 <= cand < P256_N:
            return cand
        k = hmac.new(k, v + b"\x00", hashlib.sha256).digest()
        v = hmac.new(k, v, hashlib.sha256).digest()


def es256_sign(d: int, msg: bytes):
    h1 = hashlib.sha256(msg).digest()
    k = rfc6979_k(d, h1)
    r = p256_mul(k, P256_G)[0] % P256_N
    s = pow(k, -1, P256_N) * (int.from_bytes(h1, "big") + r * d) % P256_N
    assert r and s
    return r, s


def es256_verify(pub: bytes, msg: bytes, r: int, s: int) -> bool:
    if not (1 <= r < P256_N and 1 <= s < P256_N):
        return False
    q = (int.from_bytes(pub[1:33], "big"), int.from_bytes(pub[33:65], "big"))
    e = int.from_bytes(hashlib.sha256(msg).digest(), "big")
    w = pow(s, -1, P256_N)
    pt = p256_add(p256_mul(e * w % P256_N, P256_G), p256_mul(r * w % P256_N, q))
    return pt is not None and pt[0] % P256_N == r


def der_int(v: int) -> bytes:
    b = v.to_bytes((v.bit_length() + 8) // 8 or 1, "big")  # 最上位ビットが立つときは 00 を前に置く
    return b"\x02" + bytes([len(b)]) + b


def der_sig(r: int, s: int) -> bytes:
    body = der_int(r) + der_int(s)
    assert len(body) < 128
    return b"\x30" + bytes([len(body)]) + body


# PKCS#8(RFC 5958)の PrivateKeyInfo。中身は RFC 5915 の ECPrivateKey(公開鍵つき)。全体で 138 バイト
PKCS8_ALG_P256 = bytes.fromhex("301306072a8648ce3d020106082a8648ce3d030107")
PKCS8_ALG_P384 = bytes.fromhex("301006072a8648ce3d020106052b81040022")


def sec1_p256(d: int) -> bytes:
    return bytes.fromhex("306b0201010420") + d.to_bytes(32, "big") + bytes.fromhex("a144034200") + p256_public(d)


def pkcs8_p256(d: int, alg: bytes = PKCS8_ALG_P256, version: int = 0) -> bytes:
    sec1 = sec1_p256(d)
    body = bytes([0x02, 0x01, version]) + alg + b"\x04" + bytes([len(sec1)]) + sec1
    return b"\x30\x81" + bytes([len(body)]) + body


def passkey_d(label: str) -> int:
    return int.from_bytes(det("passkey:" + label, 32), "big") % (P256_N - 1) + 1


def cbor_head(major: int, n: int) -> bytes:
    if n < 24:
        return bytes([(major << 5) | n])
    if n < 256:
        return bytes([(major << 5) | 24, n])
    return bytes([(major << 5) | 25]) + n.to_bytes(2, "big")


def cbor_bstr(b: bytes) -> bytes:
    return cbor_head(2, len(b)) + b


def cbor_tstr(s: str) -> bytes:
    return cbor_head(3, len(s)) + s.encode("ascii")


def cose_es256(pub: bytes) -> bytes:
    """COSE_Key(RFC 9052 §7、WebAuthn §6.5.1.1 の例と同じ並び): {1: 2(EC2), 3: -7(ES256), -1: 1(P-256), -2: x, -3: y}。77 バイト。"""
    return bytes.fromhex("a501020326200121") + cbor_bstr(pub[1:33]) + b"\x22" + cbor_bstr(pub[33:65])


# ADR-019 (d): GilKaxa の認証器の識別子(固定値)
PASSKEY_AAGUID = "3bb30c03-6f3a-4d46-bea7-a41aa5977f33"
# authenticatorData の flags(WebAuthn §6.1): UP 0x01 / UV 0x04 / BE 0x08 / BS 0x10 / AT 0x40
PASSKEY_FLAGS_ASSERT = 0x1D    # UP + UV + BE + BS(同期するパスキー。拡張は毎回生体を通す)
PASSKEY_FLAGS_REGISTER = 0x5D  # 上に AT(登録のときだけ鍵の情報が付く)


def passkey_auth_data(rp_id: str, flags: int, attested: bytes = b"") -> bytes:
    # rpIdHash(32) || flags(1) || signCount(4。常に 0。ADR-019 (c)) || attestedCredentialData
    return hashlib.sha256(rp_id.encode("utf-8")).digest() + bytes([flags]) + b"\x00\x00\x00\x00" + attested


def passkey_registration(vid, desc, rp_id, cred_len):
    d = passkey_d(vid)
    pub = p256_public(d)
    cred = det("passkey:cred:" + vid, cred_len)
    cose = cose_es256(pub)
    assert len(cose) == 77
    attested = uuid_bytes(PASSKEY_AAGUID) + len(cred).to_bytes(2, "big") + cred + cose
    auth = passkey_auth_data(rp_id, PASSKEY_FLAGS_REGISTER, attested)
    # attestationObject(attestation なし): {"fmt": "none", "attStmt": {}, "authData": bstr}。キーは CTAP2 の正規順
    att_obj = b"\xa3" + cbor_tstr("fmt") + cbor_tstr("none") + cbor_tstr("attStmt") + b"\xa0" + cbor_tstr("authData") + cbor_bstr(auth)
    return {
        "id": vid, "mode": "registration", "description": desc, "source": "WebAuthn Level 3 §6.1 / §6.5.1 / §8.7、ADR-019",
        "input": {"rp_id_utf8": rp_id, "credential_id_hex": cred.hex(), "private_key_pkcs8_b64": b64(pkcs8_p256(d)),
                  "aaguid": PASSKEY_AAGUID, "flags_hex": bytes([PASSKEY_FLAGS_REGISTER]).hex()},
        "expected": {"rp_id_hash_hex": auth[:32].hex(), "public_key_x963_hex": pub.hex(), "cose_key_hex": cose.hex(),
                     "sign_count": 0, "auth_data_hex": auth.hex(), "attestation_object_hex": att_obj.hex()},
    }


def passkey_assertion(vid, desc, rp_id, key_label):
    d = passkey_d(key_label)
    pub = p256_public(d)
    cdh = hashlib.sha256(det("passkey:client-data:" + vid, 120)).digest()
    auth = passkey_auth_data(rp_id, PASSKEY_FLAGS_ASSERT)
    assert len(auth) == 37
    signed = auth + cdh
    r, s = es256_sign(d, signed)
    assert es256_verify(pub, signed, r, s)
    return {
        "id": vid, "mode": "assertion", "description": desc, "source": "WebAuthn Level 3 §6.3.3(署名対象 = authenticatorData || clientDataHash)、ADR-019",
        "input": {"rp_id_utf8": rp_id, "private_key_pkcs8_b64": b64(pkcs8_p256(d)), "client_data_hash_hex": cdh.hex(),
                  "flags_hex": bytes([PASSKEY_FLAGS_ASSERT]).hex()},
        "expected": {"auth_data_hex": auth.hex(), "sign_count": 0, "signed_data_hex": signed.hex(), "public_key_x963_hex": pub.hex(),
                     "signature_der_hex": der_sig(r, s).hex()},
    }


def passkey_verify(vid, desc, source, pub: bytes, signed: bytes, sig: bytes, verifies: bool):
    return {
        "id": vid, "mode": "verify", "description": desc, "source": source,
        "input": {"public_key_x963_hex": pub.hex(), "signed_data_hex": signed.hex(), "signature_hex": sig.hex()},
        "expected": {"verifies": verifies},
    }


# RFC 6979 付録 A.2.5(P-256、SHA-256)。秘密鍵・公開鍵と、メッセージごとの (r, s)
RFC6979_D = 0xC9AFA9D845BA75166B5C215767B1D6934E50C3DB36E89B127B8A622B120F6721
RFC6979_PUB = bytes.fromhex("04"
                            "60FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6"
                            "7903FE1008B8BC99A41AE9E95628BC64F2F1B20C2D7E9F5177A3C294D4462299")
RFC6979_SIGS = {
    "sample": (0xEFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716,
               0xF7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8),
    "test": (0xF1ABB023518351CD71D881567B1EA663ED3EFCF6C5132B354F28D3B0B7D38367,
             0x019F4113742A2B14BD25926B49C649155F267E60D3814B4C0CC84250E46F0083),
}


def gen_passkey(out):
    assert (P256_G[1] ** 2 - P256_G[0] ** 3 + 3 * P256_G[0] - P256_B) % P256_P == 0
    assert p256_public(RFC6979_D) == RFC6979_PUB
    vs = [
        passkey_registration("reg-basic", "登録: クレデンシャル ID 16 バイト", "example.com", 16),
        passkey_registration("reg-credential-id-32", "登録: クレデンシャル ID 32 バイト、下位ドメインの RP ID", "login.example.co.jp", 32),
        passkey_registration("reg-credential-id-200", "登録: クレデンシャル ID 200 バイト(authData が 256 バイト以上になり、CBOR の長さが 2 バイトの形になる)", "example.com", 200),
        passkey_assertion("assert-basic", "利用: reg-basic と同じ鍵で署名", "example.com", "reg-basic"),
        passkey_assertion("assert-subdomain-rp", "利用: reg-credential-id-32 と同じ鍵で署名", "login.example.co.jp", "reg-credential-id-32"),
    ]
    assert len(bytes.fromhex(vs[0]["expected"]["auth_data_hex"])) == 148
    assert vs[2]["expected"]["attestation_object_hex"].count("5901") >= 1

    for msg, (r, s) in RFC6979_SIGS.items():
        assert es256_sign(RFC6979_D, msg.encode()) == (r, s), msg
        vs.append(passkey_verify(f"verify-rfc6979-{msg}", f"RFC 6979 付録 A.2.5 の署名(メッセージ \"{msg}\")を DER にしたもの",
                                 "RFC 6979 Appendix A.2.5", RFC6979_PUB, msg.encode(), der_sig(r, s), True))

    # 負例。もとは assert-basic の署名
    base = vs[3]
    pub = bytes.fromhex(base["expected"]["public_key_x963_hex"])
    auth = bytes.fromhex(base["expected"]["auth_data_hex"])
    cdh = bytes.fromhex(base["input"]["client_data_hash_hex"])
    sig = bytes.fromhex(base["expected"]["signature_der_hex"])
    r, s = es256_sign(passkey_d("reg-basic"), auth + cdh)
    src = "WebAuthn Level 3 §7.2(検証の手順)"
    other_cdh = hashlib.sha256(b"passkey:other-client-data").digest()
    no_uv = auth[:32] + bytes([auth[32] & ~0x04]) + auth[33:]
    other_rp = passkey_auth_data("example.org", PASSKEY_FLAGS_ASSERT)
    flipped = sig[:-1] + bytes([sig[-1] ^ 0x01])
    raw = r.to_bytes(32, "big") + s.to_bytes(32, "big")
    negatives = [
        ("verify-fails-other-client-data", "別の clientDataHash(別の問題への署名の使い回し)", pub, auth + other_cdh, sig),
        ("verify-fails-flags-tampered", "authenticatorData の flags から UV を落とした", pub, no_uv + cdh, sig),
        ("verify-fails-other-rp", "別のサイト(RP ID)の authenticatorData", pub, other_rp + cdh, sig),
        ("verify-fails-other-key", "別の鍵の公開鍵", p256_public(passkey_d("reg-credential-id-32")), auth + cdh, sig),
        ("verify-fails-signature-bit-flip", "署名の最後の 1 ビットを反転", pub, auth + cdh, flipped),
        ("verify-fails-raw-r-s", "署名が DER ではなく r || s の 64 バイト(WebAuthn の ES256 は DER)", pub, auth + cdh, raw),
    ]
    vs.append(passkey_verify("verify-assert-basic", "assert-basic の署名(負例のもと)", src, pub, auth + cdh, sig, True))
    for vid, desc, p, signed, sg in negatives:
        if len(sg) != 64:
            body = sg[2:]
            rr = int.from_bytes(body[2:2 + body[1]], "big")
            ss = int.from_bytes(body[4 + body[1]:], "big")
            assert not es256_verify(p, signed, rr, ss), vid
        vs.append(passkey_verify(vid, desc, src, p, signed, sg, False))

    # 保存しない鍵(ADR-019 (b): P-256 の PKCS#8 として読めるものだけを保存する)
    dk = passkey_d("key-rejected")
    good = pkcs8_p256(dk)
    assert len(good) == 138
    for vid, desc, key in [
        ("key-rejected-p384-oid", "曲線の識別子が P-384", pkcs8_p256(dk, alg=PKCS8_ALG_P384)),
        ("key-rejected-version-1", "PKCS#8 の版が 1", pkcs8_p256(dk, version=1)),
        ("key-rejected-sec1", "PKCS#8 で包んでいない SEC1(RFC 5915)の ECPrivateKey", sec1_p256(dk)),
        ("key-rejected-raw-32", "生の値(32 バイト)", dk.to_bytes(32, "big")),
        ("key-rejected-truncated", "末尾が 1 バイト欠けた PKCS#8", good[:-1]),
        ("key-rejected-trailing-byte", "末尾に 1 バイト余分がある PKCS#8", good + b"\x00"),
    ]:
        vs.append({"id": vid, "mode": "key_rejected", "description": desc, "source": "ADR-019 (b)、RFC 5958、RFC 5915",
                   "input": {"private_key_b64": b64(key)}, "expected": {"accepted": False}})

    write(out, "passkey.json", "passkey",
          "パスキー(WebAuthn。ADR-019)。登録の authenticatorData・COSE 公開鍵・attestationObject(attestation なし)、利用の署名対象と ES256 の署名、署名の検証、保存しない鍵。"
          "P-256 は生成スクリプト内の素朴な実装で計算し、RFC 6979 付録 A.2.5 と一致することを生成時に確認する。",
          ["WebAuthn Level 3 §6.1 / §6.3.3 / §6.5.1 / §8.7", "RFC 6979 Appendix A.2.5", "RFC 9052 §7", "RFC 5958", "RFC 5915", "docs/adr/ADR_019_passkey.md"],
          vs, ENC_COMMON + " `private_key_pkcs8_b64` は PKCS#8 の DER(公開鍵つき。138 バイト)。`public_key_x963_hex` は 04 || X || Y の 65 バイト。"
          "`flags_hex` は authenticatorData の flags の 1 バイト。`signature_der_hex` は RFC 6979 の決定論的な署名で、乱数の k を使う実装の出力とは一致しない"
          "(実装は、この値を検証できること・自分の署名が `public_key_x963_hex` で検証できることを確かめる)。"
          "`mode: verify` の `signature_hex` は負例で DER でない値も入る。")


# ---------------------------------------------------------------- vault_key_wrap_v2(ADR-020 判断 1)

VKWRAP_PREFIX = b"GKX-VKWRAP-v2"
VKWRAP_PT_LEN = len(VKWRAP_PREFIX) + 16 + 8 + 32          # 69
VKWRAP_LEN = 24 + VKWRAP_PT_LEN + 16                      # 109


def vkwrap_plaintext(vault_id: str, generation: int, vk: bytes, prefix: bytes = VKWRAP_PREFIX) -> bytes:
    return prefix + uuid_bytes(vault_id) + generation.to_bytes(8, "big") + vk


def vkwrap_open(wrapped: bytes, sender_pk: bytes, recipient_sk: bytes, vault_id: str, generation: int):
    """端末の開き方。戻り値は (VK または None, 理由)。"""
    if len(wrapped) != VKWRAP_LEN:
        return None, "box_open_failed"
    try:
        pt = nb.crypto_box_open(wrapped[24:], wrapped[:24], sender_pk, recipient_sk)
    except Exception:
        return None, "box_open_failed"
    head = VKWRAP_PREFIX + uuid_bytes(vault_id) + generation.to_bytes(8, "big")
    if len(pt) != VKWRAP_PT_LEN or pt[:len(head)] != head:
        return None, "context_mismatch"
    return pt[len(head):], None


def gen_vault_key_wrap_v2(out):
    vs = []
    src = "ADR-020 判断 1(送り主つき・文脈つきの保管庫の鍵の包み)。libsodium crypto_box_easy / crypto_box_open_easy"
    owner_seed = det("vkwrap:owner-seed", 32)
    member_seed = det("vkwrap:member-seed", 32)
    opk, osk = box_keypair(owner_seed)
    mpk, msk = box_keypair(member_seed)
    owner_id = uuid("vkwrap:owner")
    vault = uuid("vkwrap:vault-A")

    def wrap(vid, desc, sender_seed, recipient_seed, vault_id, gen, vk_label):
        spk, ssk = box_keypair(sender_seed)
        rpk, rsk = box_keypair(recipient_seed)
        vk = det(vk_label, 32)
        nonce = det(vid + ":nonce", 24)
        pt = vkwrap_plaintext(vault_id, gen, vk)
        wrapped = nonce + nb.crypto_box(pt, nonce, rpk, ssk)
        assert len(pt) == VKWRAP_PT_LEN and len(wrapped) == VKWRAP_LEN
        got, why = vkwrap_open(wrapped, spk, rsk, vault_id, gen)
        assert got == vk and why is None
        v = {"id": vid, "mode": "wrap", "description": desc, "source": src,
             "input": {"sender_seed_hex": sender_seed.hex(), "recipient_seed_hex": recipient_seed.hex(), "wrapped_by": owner_id,
                       "vault_id": vault_id, "key_generation": gen, "vault_key_hex": vk.hex(), "nonce_hex": nonce.hex()},
             "expected": {"sender_pk_hex": spk.hex(), "recipient_pk_hex": rpk.hex(), "plaintext_hex": pt.hex(),
                          "wrapped_vk_hex": wrapped.hex(), "wrapped_vk_b64": b64(wrapped), "wrapped_length": len(wrapped)}}
        vs.append(v)
        return v

    w1 = wrap("vkwrap-owner-self", "持ち主が自分宛てに包む(保管庫の作成。送り主 = 宛先)", owner_seed, owner_seed, vault, 1, "vkwrap:vk-A-1")
    w2 = wrap("vkwrap-owner-to-member", "持ち主がメンバー宛てに包む(メンバーの追加。世代 1)", owner_seed, member_seed, vault, 1, "vkwrap:vk-A-1")
    wrap("vkwrap-generation-2", "作り直しの後の世代 2(鍵が変わる)", owner_seed, member_seed, vault, 2, "vkwrap:vk-A-2")
    wrap("vkwrap-large-generation", "大きな世代(u64 ビッグエンディアンの固定幅)", owner_seed, member_seed, vault, 4294967297, "vkwrap:vk-A-big")

    wrapped2 = bytes.fromhex(w2["expected"]["wrapped_vk_hex"])
    base = {"wrapped_vk_hex": wrapped2.hex(), "recipient_seed_hex": member_seed.hex(), "sender_pk_hex": opk.hex(),
            "vault_id": vault, "key_generation": 1}

    def neg(vid, desc, reason, **kw):
        i = dict(base)
        i.update(kw)
        _, rsk = box_keypair(bytes.fromhex(i["recipient_seed_hex"]))
        got, why = vkwrap_open(bytes.fromhex(i["wrapped_vk_hex"]), bytes.fromhex(i["sender_pk_hex"]), rsk, i["vault_id"], i["key_generation"])
        assert got is None and why == reason, (vid, why)
        vs.append({"id": vid, "mode": "open_fails", "description": desc, "source": src + "。負例", "input": i,
                   "expected": {"opens": False, "reason": reason}})

    neg("neg-vkwrap-other-vault", "同じメンバー宛ての包みを、別の保管庫の包みとして渡す(保管庫の入れ替え)。箱は開くが文脈が合わない",
        "context_mismatch", vault_id=uuid("vkwrap:vault-B"))
    neg("neg-vkwrap-other-generation", "世代 1 の包みを世代 2 として渡す(世代の入れ替え)", "context_mismatch", key_generation=2)
    spk_x, ssk_x = box_keypair(det("vkwrap:server-made-seed", 32))
    neg("neg-vkwrap-claimed-other-sender", "送り主を別のメンバーと偽る(wrapped_by の書き換え)。その人の公開鍵では開かない",
        "box_open_failed", sender_pk_hex=spk_x.hex())
    forged_nonce = det("neg-vkwrap-forged:nonce", 24)
    forged = forged_nonce + nb.crypto_box(vkwrap_plaintext(vault, 1, det("vkwrap:attacker-vk", 32)), forged_nonce, mpk, ssk_x)
    neg("neg-vkwrap-forged-by-server", "サーバーが自分の鍵で作った包みを持ち主のものとして差し込む(攻撃者の知る VK を使わせる)",
        "box_open_failed", wrapped_vk_hex=forged.hex())
    neg("neg-vkwrap-wrong-recipient", "別のメンバー宛ての包みを開こうとする", "box_open_failed",
        recipient_seed_hex=det("vkwrap:other-member-seed", 32).hex())
    t = bytearray(wrapped2)
    t[-1] ^= 1
    neg("neg-vkwrap-tag-flipped", "末尾 1 ビットを反転した", "box_open_failed", wrapped_vk_hex=bytes(t).hex())
    t = bytearray(wrapped2)
    t[0] ^= 1
    neg("neg-vkwrap-nonce-flipped", "ノンスの先頭 1 ビットを反転した", "box_open_failed", wrapped_vk_hex=bytes(t).hex())
    n3 = det("neg-vkwrap-prefix:nonce", 24)
    other_prefix = n3 + nb.crypto_box(vkwrap_plaintext(vault, 1, det("vkwrap:vk-A-1", 32), b"GKX-FRSHARE-v"), n3, mpk, osk)
    assert len(other_prefix) == VKWRAP_LEN
    neg("neg-vkwrap-other-prefix", "同じ送り主・宛先・長さで、接頭辞だけが違う平文(別の用途の包みの流用)", "context_mismatch",
        wrapped_vk_hex=other_prefix.hex())
    n4 = det("neg-vkwrap-bare:nonce", 24)
    bare = n4 + nb.crypto_box(det("vkwrap:vk-A-1", 32), n4, mpk, osk)
    neg("neg-vkwrap-bare-key", "文脈なしで VK だけを箱に入れた包み(長さが違う)", "box_open_failed", wrapped_vk_hex=bare.hex())
    sealed = seal_deterministic(det("vkwrap:vk-A-1", 32), mpk, det("neg-vkwrap-sealed:eph", 32))
    neg("neg-vkwrap-m1-sealed", "M1 の匿名の包み(crypto_box_seal、80 バイト)を共有の包みとして渡す", "box_open_failed", wrapped_vk_hex=sealed.hex())

    write(out, "vault_key_wrap_v2.json", "vault_key_wrap_v2",
          "共有の保管庫の鍵の包み(ADR-020)。wrapped_vk = nonce(24) ‖ crypto_box(平文, nonce, 宛先の personal_pk, 送り主の personal_sk)。"
          "平文 = \"GKX-VKWRAP-v2\" ‖ vault_id(16B) ‖ key_generation(u64 BE) ‖ VK(32B)= 69 バイト。全体は 109 バイト。",
          ["docs/adr/ADR_020_vault-sharing.md 判断 1", "protocol/openapi.yaml VaultKeyWrap", "libsodium crypto_box_easy"], vs,
          ENC_COMMON + " `wrap` は入力から wrapped_vk を再計算できる(ノンスは入力の固定値。本番はランダム)。`sender_seed_hex` / `recipient_seed_hex` は "
          "crypto_box_seed_keypair の種。`wrapped_by` は送り主のメンバー ID(API の項目。暗号の入力ではない)。"
          "`open_fails` は、宛先の秘密鍵・送り主とされる公開鍵(`sender_pk_hex`)・期待する保管庫 ID と世代で開こうとして失敗すること。"
          "`reason` は `box_open_failed`(長さが 109 でない、または箱が開かない)か `context_mismatch`(箱は開くが、接頭辞・保管庫 ID・世代が期待と違う)。")


# ---------------------------------------------------------------- member_roster(ADR-020 判断 3)

ROSTER_STATUSES = ("active", "disabled")


def roster_message(server_id: str, version: int, members: list) -> str:
    """名簿の署名対象。メンバーは member_id の昇順に並べ直す(入力の順序によらない)。"""
    ms = sorted(members, key=lambda m: m["member_id"])
    lines = ["GKX-ROSTER-v1", server_id, str(version), str(len(ms))]
    for m in ms:
        assert m["status"] in ROSTER_STATUSES
        lines += [m["member_id"], m["personal_pk_b64"], m["status"], b64(m["display_name"].encode("utf-8"))]
    return "\n".join(lines)


def roster_expected(i, sig: bytes, verifies: bool):
    msg = roster_message(i["server_id"], i["version"], i["members"])
    pk, _ = ed_keypair(bytes.fromhex(i["admin_sign_seed_hex"]))
    return {"message_utf8": msg, "message_hex": msg.encode("utf-8").hex(), "admin_sign_pk_hex": pk.hex(),
            "signature_hex": sig.hex(), "signature_b64": b64(sig), "signature_verifies": verifies}


def roster_decide(i):
    """端末の受け入れ判定(検査の順)。"""
    if i["server_id"] != i["pinned_server_id"]:
        return "reject", "server_id_mismatch"
    if not i["signature_verifies"]:
        return "reject", "bad_signature"
    if i["version"] < i["accepted_version"]:
        return "reject", "roster_rollback"
    if i["version"] == i["accepted_version"]:
        if i["same_signature_as_accepted"]:
            return "unchanged", None
        return "reject", "roster_version_reused"
    return "accept", None


def roster_wrap_sender(i):
    """端末が保管庫の鍵の包みを使ってよいかの判定(送り主の規則。2026-12-25 セキュリティ監査 HIGH-1)。"""
    st = i["sender_roster_status"]
    if st == "absent":
        return "reject", "sender_not_in_roster"
    if i["accepted_sender_same"] is False:
        return "reject", "sender_changed"
    if i["accepted_sender_same"] is True:
        return "use", None  # 受け入れ済みの世代: 当時の送り主なら、その後 disabled になっても使う
    current = i["wrap_generation"] >= i["vault_generation"]
    if st == "active":
        return ("accept", None) if i["sender_is_owner"] else ("reject", "sender_not_owner")
    # disabled の送り主: 受け入れてよいのは過去の世代だけ(家族から削除された前の持ち主)
    return ("reject", "sender_disabled") if current else ("accept", None)


def gen_member_roster(out):
    vs = []
    src = "ADR-020 判断 3(管理者が署名した名簿)。署名は管理者署名鍵の Ed25519(libsodium crypto_sign_detached)"
    admin_seed = det("roster:admin-sign-seed", 32)
    apk, ask = ed_keypair(admin_seed)
    server_id = det("roster:server-id", 16).hex()

    def member(label, name, status="active"):
        return {"member_id": uuid("roster:" + label), "personal_pk_b64": b64(box_keypair(det(f"roster:{label}:personal-seed", 32))[0]),
                "display_name": name, "status": status}

    admin, hanako, taro, jiro = member("admin", "管理者"), member("hanako", "花子"), member("taro", "Taro"), member("jiro", "次郎\n(改行と \"引用符\")")

    def pos(vid, desc, version, members):
        i = {"server_id": server_id, "version": version, "members": members, "admin_sign_seed_hex": admin_seed.hex()}
        msg = roster_message(server_id, version, members).encode("utf-8")
        sig = ed_sign(msg, ask)
        assert ed_verify(sig, msg, apk)
        v = {"id": vid, "mode": "sign", "description": desc, "source": src, "input": i, "expected": roster_expected(i, sig, True)}
        vs.append(v)
        return v

    pos("roster-admin-only", "導入直後(管理者 1 人だけ。管理者自身の公開鍵も名簿で確かめる)", 1, [admin])
    three = sorted([admin, hanako, taro], key=lambda m: m["member_id"])
    p3 = pos("roster-three-members", "3 人(member_id の昇順)", 2, three)
    pos("roster-unsorted-input", "入力の順序が昇順でなくても、署名対象は昇順に並べ直す(上と同じ署名対象・同じ署名)", 2, list(reversed(three)))
    assert vs[-1]["expected"]["signature_hex"] == p3["expected"]["signature_hex"]
    pos("roster-disabled-and-odd-name", "家族から外した人(disabled)と、改行・引用符を含む表示名(表示名は Base64 にして連結する)", 3,
        sorted([admin, hanako, dict(taro, status="disabled"), jiro], key=lambda m: m["member_id"]))
    pos("roster-large-version", "大きな版(10 進の文字列)", 4294967297, three)

    base = p3["input"]
    sig0 = bytes.fromhex(p3["expected"]["signature_hex"])
    msg0 = p3["expected"]["message_utf8"].encode("utf-8")

    def mut_members(f):
        ms = [dict(m) for m in base["members"]]
        return f(ms)

    def swap_names(ms):
        ms[0]["display_name"], ms[1]["display_name"] = ms[1]["display_name"], ms[0]["display_name"]
        return ms

    def set_field(idx, key, value):
        def f(ms):
            ms[idx][key] = value
            return ms
        return f
    other_pk = b64(box_keypair(det("roster:attacker:personal-seed", 32))[0])
    negs = [
        ("neg-roster-names-swapped", "2 人の表示名を入れ替えた(画面で選んだ人と鍵の持ち主が食い違う)", {"members": mut_members(swap_names)}),
        ("neg-roster-status-reenabled", "外した人を有効に戻した", None),
        ("neg-roster-pk-replaced", "公開鍵をすり替えた", {"members": mut_members(set_field(1, "personal_pk_b64", other_pk))}),
        ("neg-roster-member-added", "署名に無いメンバーを足した", {"members": sorted(base["members"] + [member("intruder", "侵入者")], key=lambda m: m["member_id"])}),
        ("neg-roster-member-dropped", "メンバーを 1 人落とした", {"members": base["members"][:-1]}),
        ("neg-roster-version-bumped", "古い名簿の版だけを大きくした(外す前の名簿を新しいものとして見せ直す)", {"version": base["version"] + 5}),
        ("neg-roster-other-server", "別のサーバーの名簿を持ち込んだ", {"server_id": det("roster:other-server-id", 16).hex()}),
    ]
    for vid, desc, kw in negs:
        i = dict(base)
        s0 = sig0
        if vid == "neg-roster-status-reenabled":
            dis = vs[3]
            i = dict(dis["input"])
            i["members"] = [dict(m, status="active") for m in i["members"]]
            s0 = bytes.fromhex(dis["expected"]["signature_hex"])
        else:
            i.update(kw)
        assert not ed_verify(s0, roster_message(i["server_id"], i["version"], i["members"]).encode("utf-8"), apk)
        vs.append({"id": vid, "mode": "sign", "description": desc + "。signature_hex は変更前の入力に対する正しい署名で、変更後の署名対象では検証に失敗する",
                   "source": src + "。負例", "input": i, "expected": roster_expected(i, s0, False)})
    bad = bytes([sig0[0] ^ 1]) + sig0[1:]
    assert not ed_verify(bad, msg0, apk)
    vs.append({"id": "neg-roster-sig-bitflip", "mode": "sign", "description": "署名の 1 ビットだけを変えた", "source": src + "。負例",
               "input": base, "expected": roster_expected(base, bad, False)})
    _, sk_x = ed_keypair(det("roster:not-admin-seed", 32))
    sig_x = ed_sign(msg0, sk_x)
    assert not ed_verify(sig_x, msg0, apk)
    vs.append({"id": "neg-roster-wrong-key", "mode": "sign", "description": "管理者署名鍵ではない鍵(サーバーが作った鍵)で署名した",
               "source": src + "。負例", "input": base, "expected": roster_expected(base, sig_x, False)})
    unsorted_msg = "\n".join(msg0.decode("utf-8").split("\n")[:4] + sum([msg0.decode("utf-8").split("\n")[4 + 4 * k:8 + 4 * k] for k in (2, 1, 0)], []))
    sig_u = ed_sign(unsorted_msg.encode("utf-8"), ask)
    assert unsorted_msg != msg0.decode("utf-8") and not ed_verify(sig_u, msg0, apk)
    vs.append({"id": "neg-roster-signed-unsorted", "mode": "sign", "description": "管理者鍵で、メンバーを昇順に並べずに作った署名対象に署名した値は検証に失敗する(並べ方は 1 通り)",
               "source": src + "。負例", "input": base, "expected": roster_expected(base, sig_u, False)})
    for vid, prefix, desc in [("neg-roster-signed-as-approve", "GKX-APPROVE-v1", "承認の接頭辞"),
                              ("neg-roster-signed-as-restore", "GKX-RESTORE-v1", "復元の宣言の接頭辞")]:
        other = (prefix + msg0.decode("utf-8")[len("GKX-ROSTER-v1"):]).encode("utf-8")
        sig_o = ed_sign(other, ask)
        assert not ed_verify(sig_o, msg0, apk)
        vs.append({"id": vid, "mode": "sign", "description": f"管理者鍵で、接頭辞だけが違う署名対象({desc})に署名した値は名簿としては検証に失敗する(署名の用途分離)",
                   "source": src + "。負例", "input": base, "expected": roster_expected(base, sig_o, False)})

    other_server = det("roster:other-server-id", 16).hex()
    cases = [
        ("accept-first", "まだ名簿を受け入れていない端末(受け入れ済みの版 0)が版 1 を受ける", server_id, 1, 0, True, False),
        ("accept-newer", "受け入れ済みより大きい版", server_id, 5, 4, True, False),
        ("accept-skip", "版が飛んでいても、大きければ受け入れる", server_id, 9, 4, True, False),
        ("unchanged-same", "同じ版・同じ署名(読み直し)は何も変えない", server_id, 4, 4, True, True),
        ("reject-rollback", "受け入れ済みより小さい版(サーバーが外す前の名簿を見せ直す)", server_id, 3, 4, True, False),
        ("reject-version-reused", "同じ版で署名が違う(同じ版の別の名簿)", server_id, 4, 4, True, False),
        ("reject-bad-signature", "署名が検証できない(版が大きくても受け入れない)", server_id, 5, 4, False, False),
        ("reject-server-id", "端末が固定している server_id と違う(署名や版より先に見る)", other_server, 5, 4, True, False),
        ("reject-bad-signature-before-rollback", "署名が検証できず、版も小さい(理由は署名)", server_id, 3, 4, False, False),
    ]
    for vid, desc, sid, ver, acc, ok, same in cases:
        i = {"pinned_server_id": server_id, "server_id": sid, "version": ver, "accepted_version": acc,
             "signature_verifies": ok, "same_signature_as_accepted": same}
        action, reason = roster_decide(i)
        e = {"action": action}
        if reason:
            e["reason"] = reason
        vs.append({"id": vid, "mode": "acceptance", "description": desc, "source": "ADR-020 判断 3(端末は受け入れた版より小さい版を拒む)",
                   "input": i, "expected": e})

    src_w = "ADR-020 判断 1 / 3 / 6(2026-12-25 セキュリティ監査を受けた具体化。新しい世代の受け入れと、受け入れ済みの世代の利用を分ける)"
    for vid, desc, wgen, vgen, st, owner, same in [
        ("wrap-accept-current-owner", "今の世代の包みを、今の持ち主(active)から初めて受ける", 2, 2, "active", True, None),
        ("wrap-accept-first-generation", "世代 1 の保管庫に入ったとき(今の持ち主から)", 1, 1, "active", True, None),
        ("wrap-accept-past-from-owner", "途中から入った人が、今の持ち主から過去の世代の包みも受ける", 1, 3, "active", True, None),
        ("wrap-use-accepted-owner", "受け入れ済みの世代を開く(送り主は今も持ち主で active)", 2, 2, "active", True, True),
        ("wrap-use-accepted-owner-disabled", "持ち主が家族から削除された後も、受け入れ済みの今の世代の包みは使い続ける(保管庫を開けなくならない)", 2, 2, "disabled", False, True),
        ("wrap-use-accepted-past-owner-disabled", "前の持ち主(削除済み)が送り主の過去の世代も、受け入れ済みなら使う(履歴と封じ直し前の版)", 1, 2, "disabled", False, True),
        ("wrap-use-accepted-former-owner-active", "受け入れ済みなら、送り主が今は持ち主でなくても使う(判定は受け入れのときに済んでいる)", 1, 2, "active", False, True),
        ("wrap-accept-past-from-disabled-owner", "新しい端末・取り直し: 削除された前の持ち主が送り主の過去の世代は受け入れる", 1, 2, "disabled", False, None),
        ("neg-wrap-current-from-disabled", "今の世代の包みを、disabled の人から新しく受け入れない(削除された人が鍵を差し込めない)", 2, 2, "disabled", False, None),
        ("neg-wrap-newer-from-disabled", "保管庫の世代より先の世代を disabled の人から受け入れない", 3, 2, "disabled", False, None),
        ("neg-wrap-current-from-non-owner", "今の世代の包みを、持ち主でない active の人から受け入れない", 2, 2, "active", False, None),
        ("neg-wrap-past-from-non-owner", "過去の世代でも、持ち主でない active の人からは新しく受け入れない", 1, 2, "active", False, None),
        ("neg-wrap-sender-absent", "送り主が名簿に載っていない(公開鍵を確かめられない)包みは受け入れない", 2, 2, "absent", True, None),
        ("neg-wrap-accepted-sender-absent", "受け入れ済みでも、送り主が名簿から消えていたら使わない(名簿は削除した人を disabled で残すので、起きたら異常)", 2, 2, "absent", False, True),
        ("neg-wrap-sender-changed", "受け入れ済みの世代の包みの送り主が、受け入れたときと違う(すり替え)", 2, 2, "active", True, False),
        ("neg-wrap-sender-changed-disabled", "受け入れ済みの世代の送り主が、別の disabled の人に替わっている", 1, 2, "disabled", False, False),
    ]:
        i = {"wrap_generation": wgen, "vault_generation": vgen, "sender_roster_status": st, "sender_is_owner": owner, "accepted_sender_same": same}
        action, reason = roster_wrap_sender(i)
        e = {"action": action}
        if reason:
            e["reason"] = reason
        vs.append({"id": vid, "mode": "wrap_sender", "description": desc, "source": src_w, "input": i, "expected": e})

    write(out, "member_roster.json", "member_roster",
          "メンバーの名簿(ADR-020)。管理者署名鍵が、全メンバーの member_id・personal_pk・状態・表示名と、名簿の版・server_id を束縛する。"
          "端末は固定済みの管理者署名公開鍵で検証し、受け入れた版より小さい版を拒む。",
          ["docs/adr/ADR_020_vault-sharing.md 判断 3", "protocol/openapi.yaml Roster / getMembers / putRoster"], vs,
          ENC_COMMON + " `sign` の署名対象は UTF-8 で、行を LF でつなぐ(末尾改行なし): `GKX-ROSTER-v1`、server_id、version(10 進)、人数(10 進)、"
          "続けてメンバーごとに 4 行(member_id、personal_pk の Base64、status、表示名の UTF-8 の Base64)。メンバーは member_id の昇順"
          "(入力の順序によらず並べ直す)。status は `active` / `disabled`(承認待ちの人は名簿に入れない)。"
          "`acceptance` は端末の判定で、検査の順は server_id → 署名 → 版。`accepted_version` は端末が保存している版(無ければ 0)。"
          "`wrap_sender` は、保管庫の鍵の包みを使ってよいかの端末の判定(送り主 `wrapped_by` の規則)。`sender_roster_status` は検証済みの名簿での送り主の状態"
          "(`absent` は載っていない)、`sender_is_owner` は送り主が保管庫の今の持ち主か、`accepted_sender_same` は端末がその世代を受け入れ済みなら"
          "受け入れたときの送り主と同じか(まだ受け入れていなければ null)。検査の順は 名簿に居るか → 受け入れ済みか → 今の世代か過去の世代か。"
          "`use` は受け入れ済みの包みを使い続けること、`accept` は新しく受け入れること。")


# ---------------------------------------------------------------- key_rotation(鍵の世代。ADR-020 判断 4 / 5)


def rotation_server_write(i):
    """サーバーの書き込みの判定(権限は別。version_sequence と同じ順のあとに世代を見る)。"""
    head = i["head_version"]
    if i["delete"]:
        if head == 0:
            return {"status": 404, "code": "not_found"}
        if i["base_version"] != head:
            return {"status": 409, "code": "version_conflict"}
        if i["head_deleted"]:
            return {"status": 404, "code": "not_found"}
        # 削除は暗号文を持たないので世代を確かめない。版には保管庫の今の世代を入れる
        return {"status": 200, "version": head + 1, "stored_key_generation": i["vault_generation"], "stored_resealed": False}
    if head == 0 and i["base_version"] != 0:
        return {"status": 404, "code": "not_found"}
    if i["base_version"] != head:
        return {"status": 409, "code": "version_conflict"}
    if i["key_generation"] != i["vault_generation"]:
        return {"status": 409, "code": "stale_key_generation", "key_generation": i["vault_generation"]}
    # 封じ直しの印は「古い世代で封じられた、削除されていない最新版」を今の世代で封じ直すときだけ(2026-12-25 セキュリティ監査)
    if i["resealed"] and (head == 0 or i["head_deleted"] or i["head_key_generation"] >= i["vault_generation"]):
        return {"status": 400, "code": "bad_request"}
    return {"status": 200, "version": head + 1, "stored_key_generation": i["key_generation"], "stored_resealed": i["resealed"]}


def rotation_device_generation(i):
    """端末が同期で受けた保管庫の世代の受け入れ。"""
    if i["incoming_generation"] < i["known_generation"]:
        return {"action": "reject", "reason": "generation_rollback"}
    if i["incoming_generation"] == i["known_generation"]:
        return {"action": "unchanged"}
    return {"action": "accept"}


def rotation_history(i):
    """封じ直しの版の扱い: 更新者・更新日時は封じ直しでない最新の版から取る。封じ直しが要るのは、最新の版の世代が古いとき。"""
    vs = i["versions"]
    head = vs[-1]
    edits = [v for v in vs if not v["resealed"]]
    return {
        "head_version": head["version"],
        "displayed_version": edits[-1]["version"],
        "needs_reseal": (not head["deleted"]) and head["key_generation"] < i["vault_generation"],
    }


def gen_key_rotation(out):
    vs = []
    src_w = "ADR-020 判断 4(書き込みの規則)。判定順は 権限 → 存在 → base_version → 世代 → 封じ直しの印"
    # (id, 説明, 最新版, 最新版が削除済みか, 最新版の世代, base_version, 保管庫の世代, 要求の世代, 封じ直しの印, 削除か)
    w_cases = [
        ("write-current-generation", "今の世代で封じた更新は受け入れる", 3, False, 1, 3, 2, 2, False, False),
        ("write-create-current-generation", "今の世代で封じた新規作成", 0, False, 0, 0, 2, 2, False, False),
        ("write-old-generation", "古い世代で封じた書き込み(作り直しを知らない端末)は 409。本文に今の世代", 3, False, 1, 3, 2, 1, False, False),
        ("write-create-old-generation", "古い世代で封じた新規作成も 409", 0, False, 0, 0, 2, 1, False, False),
        ("write-future-generation", "保管庫より先の世代は 409(サーバーがまだ知らない世代)", 3, False, 1, 3, 2, 3, False, False),
        ("write-default-generation-after-rotation", "世代を省いた書き込み(M1 の形。1 とみなす)は、作り直した後は 409", 3, False, 1, 3, 2, 1, False, False),
        ("write-version-conflict-before-generation", "版も世代も古いときは、版の食い違い(最新版つきの 409)を先に返す", 3, False, 1, 2, 2, 1, False, False),
        ("write-missing-before-generation", "無いアイテムへの更新は、世代が古くても 404", 0, False, 0, 2, 2, 1, False, False),
        ("write-reseal", "封じ直し(中身は同じ。新しい世代・印つき)は新しい版になる", 3, False, 1, 3, 2, 2, True, False),
        ("write-reseal-conflict", "封じ直しが版の食い違いになったら 409(端末はその版をあきらめて次の機会に回す)", 4, False, 1, 3, 2, 2, True, False),
        ("write-reseal-old-generation", "封じ直しの途中でさらに作り直されたら 409(今の世代で作り直す)", 3, False, 1, 3, 3, 2, True, False),
        ("write-reseal-same-generation", "最新版がすでに今の世代なのに封じ直しの印を付けた(編集を封じ直しに見せる)は 400", 3, False, 2, 3, 2, 2, True, False),
        ("write-reseal-never-rotated", "作り直していない保管庫(世代 1)での封じ直しの印は 400", 2, False, 1, 2, 1, 1, True, False),
        ("write-reseal-create", "新規作成に封じ直しの印は付けられない(400)", 0, False, 0, 0, 2, 2, True, False),
        ("write-reseal-after-delete", "削除済みからの復活に封じ直しの印は付けられない(400)", 3, True, 1, 3, 2, 2, True, False),
        ("write-edit-same-generation", "今の世代の最新版への編集(印なし)は受け入れる", 3, False, 2, 3, 2, 2, False, False),
        ("delete-ignores-generation", "削除は世代を問わない。版には保管庫の今の世代が入る", 3, False, 1, 3, 2, 1, False, True),
        ("delete-version-conflict", "削除でも版の食い違いは 409", 3, False, 1, 2, 2, 2, False, True),
        ("delete-already-deleted", "削除済みの削除は 404", 3, True, 1, 3, 2, 2, False, True),
        ("write-restore-after-delete", "tombstone への書き込み(復活)も今の世代が要る", 3, True, 1, 3, 2, 2, False, False),
    ]
    for vid, desc, head, head_del, head_gen, base, vgen, kgen, resealed, delete in w_cases:
        i = {"head_version": head, "head_deleted": head_del, "head_key_generation": head_gen, "base_version": base, "vault_generation": vgen,
             "key_generation": kgen, "resealed": resealed, "delete": delete}
        vs.append({"id": vid, "mode": "server_write", "description": desc, "source": src_w, "input": i, "expected": rotation_server_write(i)})

    src_d = "ADR-020 判断 4 / 5(世代は増えるだけ。端末は受け入れた世代より小さい世代を拒む)"
    for vid, desc, known, incoming in [
        ("generation-first", "初めて受ける保管庫(受け入れ済みの世代 0)", 0, 1),
        ("generation-same", "同じ世代(読み直し・作り直し待ちの印だけの変更)", 2, 2),
        ("generation-next", "作り直し(+1)", 2, 3),
        ("generation-skip", "しばらく同期していない端末(複数回の作り直し)", 2, 5),
        ("generation-rollback", "受け入れ済みより小さい世代(サーバーが古い世代を見せ直す)は拒む", 3, 2),
        ("generation-rollback-to-first", "世代 1 への逆行", 2, 1),
    ]:
        i = {"known_generation": known, "incoming_generation": incoming}
        vs.append({"id": vid, "mode": "device_generation", "description": desc, "source": src_d, "input": i, "expected": rotation_device_generation(i)})

    src_h = "ADR-020 判断 5(封じ直しの版は編集として数えない。FR-006 の更新者・更新日時、FR-024 の衝突)"

    def ver(n, gen, resealed=False, deleted=False):
        return {"version": n, "key_generation": gen, "resealed": resealed, "deleted": deleted}

    for vid, desc, vgen, versions in [
        ("history-no-rotation", "作り直しなし", 1, [ver(1, 1), ver(2, 1)]),
        ("history-needs-reseal", "作り直した後、まだ封じ直していない(最新の版が古い世代)", 2, [ver(1, 1), ver(2, 1)]),
        ("history-resealed", "封じ直した後: 表示する更新者・更新日時は版 2(封じ直しの版 3 ではない)", 2, [ver(1, 1), ver(2, 1), ver(3, 2, True)]),
        ("history-edit-after-reseal", "封じ直しの後の編集は編集として数える", 2, [ver(1, 1), ver(2, 2, True), ver(3, 2)]),
        ("history-edit-instead-of-reseal", "封じ直す前に編集された(新しい世代で書かれるので封じ直しは要らない)", 2, [ver(1, 1), ver(2, 2)]),
        ("history-resealed-twice", "2 回の作り直しで 2 回封じ直された: 表示は版 1 のまま", 3, [ver(1, 1), ver(2, 2, True), ver(3, 3, True)]),
        ("history-second-rotation", "封じ直しの後にもう一度作り直された: また封じ直しが要る", 3, [ver(1, 1), ver(2, 2, True)]),
        ("history-deleted", "削除済み(tombstone)は封じ直さない", 2, [ver(1, 1), ver(2, 1, False, True)]),
    ]:
        i = {"vault_generation": vgen, "versions": versions}
        vs.append({"id": vid, "mode": "history", "description": desc, "source": src_h, "input": i, "expected": rotation_history(i)})

    # 世代が違えば鍵が違う: 別の世代の鍵では開けない(AD は item_aead と同じで、世代を含まない)
    vault_id, item_id = uuid("rotation-vault"), uuid("rotation-item")
    keys = {g: det(f"rotation-vk-gen{g}", 32) for g in (1, 2, 3)}
    src_o = "ADR-020 判断 4(AD に世代を入れない。世代を取り違えた暗号文は AEAD の検証で落ちる)。libsodium crypto_aead_xchacha20poly1305_ietf_*"
    for vid, desc, sealed_gen, open_gen, version in [
        ("open-same-generation-1", "世代 1 で封じた版を世代 1 の鍵で開く", 1, 1, 4),
        ("open-same-generation-2", "世代 2 で封じ直した版を世代 2 の鍵で開く", 2, 2, 5),
        ("open-old-version-with-new-key", "世代 1 の版(履歴)は世代 2 の鍵では開けない(古い世代の鍵を持ち続ける理由)", 1, 2, 4),
        ("open-new-version-with-old-key", "世代 2 の版は世代 1 の鍵では開けない(外された人が古い鍵で読めない)", 2, 1, 5),
        ("open-server-lies-about-generation", "サーバーが版の世代を偽っても(世代 3 と言う)、開けないだけで別の内容にはならない", 2, 3, 5),
    ]:
        nonce = det(f"{vid}:nonce", 24)
        padded = nb.sodium_pad('{"t":"login","n":"rotation"}'.encode("utf-8"), 32)
        ad = item_ad(vault_id, item_id, version, 1)
        blob = nonce + aead_enc(padded, ad, nonce, keys[sealed_gen])
        got = aead_dec(blob[24:], ad, nonce, keys[open_gen])
        assert (got == padded) == (sealed_gen == open_gen)
        i = {"vault_id": vault_id, "item_id": item_id, "version": version, "schema_ver": 1,
             "sealed_key_generation": sealed_gen, "open_key_generation": open_gen,
             "vault_keys_hex": {str(g): k.hex() for g, k in keys.items()}, "blob_hex": blob.hex()}
        e = {"opens": got is not None}
        if got is not None:
            e["padded_plaintext_hex"] = got.hex()
        vs.append({"id": vid, "mode": "open", "description": desc, "source": src_o, "input": i, "expected": e})

    write(out, "key_rotation.json", "key_rotation",
          "保管庫の鍵の世代(ADR-020 判断 4 / 5)。サーバーの書き込みの判定(世代の食い違いは 409 stale_key_generation)、"
          "端末の世代の受け入れ(逆行を拒む)、封じ直しの版の扱い、世代の違う鍵で開けないこと。",
          ["docs/adr/ADR_020_vault-sharing.md 判断 4 / 5", "protocol/openapi.yaml putItem / deleteItem / rotateVaultKey"], vs,
          ENC_COMMON + " `server_write` は権限(403)を通った後のサーバーの判定で、順は 存在(404)→ `base_version`(409 `version_conflict`)→ 世代(409 `stale_key_generation`)。"
          "そのあと封じ直しの印を見る: `resealed` が true なのに、アイテムが無い・最新版が削除済み・最新版の世代 `head_key_generation` が保管庫の世代以上なら 400 `bad_request`。"
          "`head_version` 0 はアイテムが無いこと(`head_key_generation` は 0)。`key_generation` を省いた要求は 1 として扱う。削除は世代を確かめず、版に保管庫の今の世代を入れる。"
          "`device_generation` の `known_generation` は端末が受け入れ済みの世代(無ければ 0)。"
          "`history` の `versions` は版の昇順で、`displayed_version` は更新者・更新日時の表示に使う版(封じ直しでない最新の版)。"
          "`open` の AD は item_aead と同じ(vault_id ‖ item_id ‖ version ‖ schema_ver。世代を含まない)。")


# ---------------------------------------------------------------- item_retention(版の保持と、封じ直しの版の元の更新者。ADR-020 判断 5 / R-5)


def retention_purge(i):
    """サーバーの削除ジョブ: 上書きされてから保持期間を過ぎた版のうち、履歴・古い世代・ゴミ箱のどれかに当たるものを消す。"""
    vs = i["versions"]
    head = vs[-1]
    cutoff = i["now"] - i["retention_seconds"]
    kept, purged = [], []
    for n, v in enumerate(vs):
        if v is head:
            kept.append(v["version"])
            continue
        overwritten_at = vs[n + 1]["created_at"]
        history = v["version"] < head["version"] - 1
        old_generation = v["key_generation"] < i["vault_generation"]
        trash = head["deleted"]
        if overwritten_at < cutoff and (history or old_generation or trash):
            purged.append(v["version"])
        else:
            kept.append(v["version"])
    return {"kept_versions": kept, "purged_versions": purged}


def retention_reseal(i):
    """サーバーが封じ直しの版に持たせる元の更新者・更新日時: 前の版が封じ直しで元の値を持っていれば引き継ぐ。そうでなければ前の版の値。"""
    h = i["head"]
    if h["resealed"] and h["original_author_member"] is not None and h["original_created_at"] is not None:
        return {"original_author_member": h["original_author_member"], "original_created_at": h["original_created_at"]}
    return {"original_author_member": h["author_member"], "original_created_at": h["created_at"]}


def retention_display(i):
    """端末が表示する更新者・更新日時(FR-006): 封じ直しの版は元の値。元の値が無い封じ直し(0005 より前)は、残っている封じ直しでない最新の版。"""
    vs = i["versions"]
    head = vs[-1]
    if not head["resealed"]:
        return {"author_member": head["author_member"], "updated_at": head["created_at"]}
    if "original_author_member" in head:
        return {"author_member": head["original_author_member"], "updated_at": head["original_created_at"]}
    edits = [v for v in vs if not v["resealed"]]
    src = edits[-1] if edits else head
    return {"author_member": src["author_member"], "updated_at": src["created_at"]}


def gen_item_retention(out):
    vs = []
    day = 86400
    now = 1800000000
    old, recent = now - 31 * day, now - 29 * day
    src_p = "ADR-020 R-5、ARCH B.3(2026-12-25 人間の決定: 古い世代の版とゴミ箱は 30 日でサーバーが消す)"

    def ver(n, gen, at, deleted=False):
        return {"version": n, "key_generation": gen, "deleted": deleted, "created_at": at}

    for vid, desc, vgen, versions in [
        ("purge-history", "履歴: 現行値と直前版を残し、上書きから 30 日を過ぎたそれ以前の版を消す", 1,
         [ver(1, 1, old - 3), ver(2, 1, old - 2), ver(3, 1, old - 1), ver(4, 1, old)]),
        ("purge-history-recent-overwrite", "大昔の版でも、上書きが 30 日以内なら残す(基準は上書きされた時刻)", 1,
         [ver(1, 1, old - 9 * day), ver(2, 1, recent), ver(3, 1, recent + 1)]),
        ("purge-old-generation-previous", "封じ直しの後: 古い世代の直前版も、上書き(封じ直し)から 30 日で消す", 2,
         [ver(1, 1, old - 1), ver(2, 2, old)]),
        ("purge-old-generation-recent", "封じ直しから 30 日以内は、古い世代の直前版を残す", 2,
         [ver(1, 1, old), ver(2, 2, recent)]),
        ("purge-old-generation-boundary", "上書きがちょうど 30 日前(now - 保持期間)の版は、まだ残す(それより古いときに消す)", 2,
         [ver(1, 1, old), ver(2, 2, now - 30 * day)]),
        ("purge-old-generation-head-kept", "作り直した後、まだ封じ直していない現行値(古い世代)は消さない。その直前版は古い世代なので消す", 2,
         [ver(1, 1, old - 1), ver(2, 1, old)]),
        ("purge-current-generation-previous-kept", "今の世代の直前版は、古くても残す(今までどおり)", 2,
         [ver(1, 2, old - 1), ver(2, 2, old)]),
        ("purge-trash", "ゴミ箱: 削除から 30 日を過ぎたら、tombstone より前の版を全部消す(tombstone は残る)", 1,
         [ver(1, 1, old - 2), ver(2, 1, old - 1), ver(3, 1, old, True)]),
        ("purge-trash-recent", "削除から 30 日以内は、削除の前の最後の暗号文を残す(ゴミ箱から戻せる)", 1,
         [ver(1, 1, old - 2), ver(2, 1, old - 1), ver(3, 1, recent, True)]),
        ("purge-restored-from-trash", "ゴミ箱から戻した(tombstone の上に新しい版): 現行値と直前版(tombstone)が残る", 1,
         [ver(1, 1, old - 2), ver(2, 1, old - 1, True), ver(3, 1, old)]),
        ("purge-single-version", "版が 1 つだけのアイテムは何も消えない", 2, [ver(1, 1, old)]),
        ("purge-two-rotations", "2 回の作り直しと封じ直し: 古い世代の版がすべて消え、今の世代の現行値だけが残る", 3,
         [ver(1, 1, old - 2), ver(2, 2, old - 1), ver(3, 3, old)]),
    ]:
        i = {"vault_generation": vgen, "now": now, "retention_seconds": 30 * day, "versions": versions}
        vs.append({"id": vid, "mode": "server_purge", "description": desc, "source": src_p, "input": i, "expected": retention_purge(i)})

    a, b = uuid("retention-member-a"), uuid("retention-member-b")
    src_r = "ADR-020 判断 5(封じ直しの版に、サーバーが元の更新者・更新日時を持たせる。端末は申告しない)"
    for vid, desc, head in [
        ("reseal-from-edit", "編集の版を封じ直す: 元の値は、その版の更新者・更新日時",
         {"author_member": a, "created_at": 1700000000, "resealed": False, "original_author_member": None, "original_created_at": None}),
        ("reseal-from-reseal", "封じ直しの版をもう一度封じ直す(2 回めの作り直し): 元の値を引き継ぐ(封じ直した人と時刻にしない)",
         {"author_member": b, "created_at": 1710000000, "resealed": True, "original_author_member": a, "original_created_at": 1700000000}),
        ("reseal-from-legacy-reseal", "元の値を持たない封じ直しの版(0005 より前)を封じ直す: 分かるいちばん近い値として、その版の更新者・更新日時",
         {"author_member": b, "created_at": 1710000000, "resealed": True, "original_author_member": None, "original_created_at": None}),
    ]:
        i = {"head": head}
        vs.append({"id": vid, "mode": "server_reseal", "description": desc, "source": src_r, "input": i, "expected": retention_reseal(i)})

    src_d = "FR-006(更新者・更新日時の表示)。ADR-020 判断 5。古い世代の版が消えた後も、封じ直しの版の元の値から表示する"

    def dv(n, author, at, resealed=False, orig=None):
        v = {"version": n, "author_member": author, "created_at": at, "resealed": resealed}
        if orig is not None:
            v["original_author_member"], v["original_created_at"] = orig
        return v

    for vid, desc, versions in [
        ("display-edit", "封じ直しでない版: その版の更新者・更新日時", [dv(1, a, 1700000000), dv(2, b, 1700000100)]),
        ("display-resealed", "封じ直しの版: 元の値(封じ直した人と時刻ではない)", [dv(1, a, 1700000000), dv(2, b, 1710000000, True, (a, 1700000000))]),
        ("display-resealed-after-purge", "古い世代の版がサーバーから消えた後(封じ直しの版だけが届く): 元の値から表示できる",
         [dv(2, b, 1710000000, True, (a, 1700000000))]),
        ("display-resealed-twice-after-purge", "2 回封じ直された版だけが残っている: 最後の編集の人と時刻",
         [dv(3, b, 1720000000, True, (a, 1700000000))]),
        ("display-legacy-reseal-with-history", "元の値の無い封じ直しの版(0005 より前): 残っている封じ直しでない最新の版から",
         [dv(1, a, 1700000000), dv(2, b, 1710000000, True)]),
        ("display-legacy-reseal-alone", "元の値の無い封じ直しの版だけが残っている: その版の値に倒す(ほかに分からない)",
         [dv(2, b, 1710000000, True)]),
        ("display-edit-after-reseal", "封じ直しの後の編集: 編集の版の値", [dv(2, b, 1710000000, True, (a, 1700000000)), dv(3, b, 1710000500)]),
    ]:
        i = {"versions": versions}
        vs.append({"id": vid, "mode": "display", "description": desc, "source": src_d, "input": i, "expected": retention_display(i)})

    write(out, "item_retention.json", "item_retention",
          "アイテムの版の保持(サーバーの削除ジョブが消す版)と、封じ直しの版の元の更新者・更新日時(サーバーが持たせる値と、端末の表示)。",
          ["docs/adr/ADR_020_vault-sharing.md 判断 5 / R-5", "protocol/openapi.yaml ItemVersion"], vs,
          ENC_COMMON + " 時刻は Unix 秒。`server_purge` の `versions` は版の昇順(最後が現行値)。上書きされた時刻は、次の版の `created_at`。"
          "消すのは、上書きされた時刻が `now - retention_seconds` より小さい版のうち、(1) 現行値でも直前版でもない、"
          "(2) `key_generation` が `vault_generation` より小さい、(3) 現行値が tombstone、のどれかに当たるもの。現行値は消さない。"
          " `server_reseal` の `head` は封じ直す前の最新版。`display` の `versions` は端末に有る版(昇順。最後が現行値)で、"
          "`original_author_member` / `original_created_at` はキーが有るときだけ有る(封じ直しの版にサーバーが入れる)。")


# ---------------------------------------------------------------- family_recovery_*(家族リカバリー。ADR-004 改訂)

AD_FAMILY = b"GKX-FAMILY-v1"
FRSHARE_PREFIX = b"GKX-FRSHARE-v1"     # 承認者宛ての断片の包み(本人 → 承認者)
FRHAND_PREFIX = b"GKX-FRHAND-v1"       # 一時公開鍵宛ての包み直し(承認者 → 新しい端末)
FRSRV_PREFIX = b"GKX-FRSRV-v1"         # サーバーの断片の封(サーバー → 新しい端末)
FRSHARE_LEN = 24 + len(FRSHARE_PREFIX) + 16 + 8 + 32 + 16   # 110
FRHAND_LEN = 24 + len(FRHAND_PREFIX) + 16 + 16 + 32 + 16    # 117
FRSRV_LEN = 32 + (len(FRSRV_PREFIX) + 16 + 16 + 32) + 16     # 124(crypto_box_seal: 1 回限りの公開鍵 32 ‖ 平文 76 ‖ MAC 16)
FR_WAIT_SECONDS = 48 * 3600
FR_COLLECT_WINDOW_SECONDS = 7 * 86400
FP_ONSETS = ["b", "d", "f", "g", "h", "k", "l", "m", "n", "p", "r", "s", "t", "v", "w", "z"]
FP_RIMES = ["an", "el", "in", "ob", "um", "ar", "ek", "il", "or", "us", "ay", "ow", "ep", "ib", "ot", "ak"]
FP_WORDS = [o + r for o in FP_ONSETS for r in FP_RIMES]   # 公開鍵の指紋(shared/app の PublicKeyFingerprint)と同じ 256 語


def fr_derive(rs: bytes, account_id: str):
    """RS(32B)から封筒の鍵と完了の署名鍵の種を導く(ADR-004 改訂 判断 1。復旧コード rc_derive と同じ形)。

    RSm       = BLAKE2b-256(key = RS, msg = "GKX-FR-v1" ‖ accountId(ASCII))
    K_fr_wrap = crypto_kdf_derive_from_key(RSm, id=1, ctx="GKXfrwr1")
    K_fr_auth = crypto_kdf_derive_from_key(RSm, id=2, ctx="GKXfrau1")   # Ed25519 の種。公開鍵が family_auth_pk
    """
    assert len(rs) == 32
    rsm = blake2b256(b"GKX-FR-v1" + account_id.encode("ascii"), key=rs)
    return rsm, kdf_derive(rsm, 1, "GKXfrwr1", 32), kdf_derive(rsm, 2, "GKXfrau1", 32)


def xor32(a: bytes, b: bytes) -> bytes:
    assert len(a) == len(b) == 32
    return bytes(x ^ y for x, y in zip(a, b))


def fr_wrap_vector(vid, desc, admin: bool):
    account_id = uuid(vid + ":account")
    rs = det(vid + ":rs", 32)
    share_srv = det(vid + ":share-srv", 32)
    share_appr = xor32(rs, share_srv)
    rsm, k_wrap, k_auth = fr_derive(rs, account_id)
    auth_pk, _ = ed_keypair(k_auth)
    personal_seed = det(vid + ":personal-seed", 32)
    ppk, psk = box_keypair(personal_seed)
    pt = psk
    inp = {"rs_hex": rs.hex(), "account_id": account_id, "personal_seed_hex": personal_seed.hex()}
    if admin:
        asd = det(vid + ":admin-sign-seed", 32)
        pt = psk + asd
        inp["admin_sign_seed_hex"] = asd.hex()
    nonce = det(vid + ":wrap-nonce", 24)
    inp["wrap_nonce_hex"] = nonce.hex()
    ad = AD_FAMILY + account_id.encode("ascii")
    env = nonce + aead_enc(pt, ad, nonce, k_wrap)
    assert aead_dec(env[24:], ad, nonce, k_wrap) == pt and len(env) == (104 if admin else 72)
    return {
        "id": vid, "mode": "derive_and_wrap", "description": desc,
        "source": "ADR-004 改訂 判断 1(RS から K_fr_wrap / K_fr_auth を導き、個人秘密鍵を包む。封筒は recovery_wrap と同じ形で鍵と AD だけが違う)。計算はすべて libsodium",
        "input": inp,
        "expected": {
            "rs_master_hex": rsm.hex(), "k_fr_wrap_hex": k_wrap.hex(), "k_fr_auth_seed_hex": k_auth.hex(), "family_auth_pk_hex": auth_pk.hex(),
            "personal_pk_hex": ppk.hex(), "plaintext_hex": pt.hex(), "ad_hex": ad.hex(),
            "family_wrap_hex": env.hex(), "family_wrap_b64": b64(env), "family_wrap_length": len(env),
        },
    }, share_srv, share_appr


def gen_family_recovery_wrap(out):
    v_member, share_srv, share_appr = fr_wrap_vector("family-member", "member: 個人秘密鍵 32B を K_fr_wrap(RS から)で包む(72 バイト)", False)
    v_admin, _, _ = fr_wrap_vector("family-admin", "admin: 個人秘密鍵 32B に続けて管理者署名鍵の種 32B を包む(104 バイト)", True)
    vs = [v_member, v_admin]
    rs = bytes.fromhex(v_member["input"]["rs_hex"])
    acc = v_member["input"]["account_id"]
    env = bytes.fromhex(v_member["expected"]["family_wrap_hex"])
    pt = bytes.fromhex(v_member["expected"]["plaintext_hex"])
    nonce = env[:24]
    other = uuid("family-other-account")
    k_wrap = bytes.fromhex(v_member["expected"]["k_fr_wrap_hex"])
    tampered = bytearray(env)
    tampered[30] ^= 1
    env_recovery_ad = nonce + aead_enc(pt, AD_RECOVERY + acc.encode("ascii"), nonce, k_wrap)
    ads = {"family": AD_FAMILY, "recovery": AD_RECOVERY, "ewrap": b"GKX-EWRAP-v1", "admin_sign": b"GKX-ADMINSIGN-v1"}
    assert xor32(share_srv, share_appr) == rs and share_srv != rs and share_appr != rs
    negs = [
        ("neg-family-share-srv-only", "サーバーの断片だけ(share_srv を RS とみなして鍵を導く)では開けない。片方の断片だけでは復号できない", share_srv, acc, env, acc, "family"),
        ("neg-family-share-appr-only", "承認者の断片だけ(share_appr を RS とみなす)では開けない", share_appr, acc, env, acc, "family"),
        ("neg-family-zero-rs", "断片を合わせずに 0 の RS で導いた鍵では開けない", bytes(32), acc, env, acc, "family"),
        ("neg-family-other-rs", "別の RS(古い設定の RS)では開けない", det("family-other-rs", 32), acc, env, acc, "family"),
        ("neg-family-key-other-account", "同じ RS でも別のアカウント ID で導いた鍵では開けない(accountId による分離)", rs, other, env, acc, "family"),
        ("neg-family-ad-other-account", "別のアカウント ID の AD では開けない(別の人の封筒との取り違え)", rs, acc, env, other, "family"),
        ("neg-family-opened-with-recovery-ad", "family_wrap を recovery_wrap の AD(GKX-RECOVERY-v1)で開こうとすると失敗する", rs, acc, env, acc, "recovery"),
        ("neg-family-opened-with-ewrap-ad", "family_wrap を E_wrap の AD(GKX-EWRAP-v1)で開こうとすると失敗する", rs, acc, env, acc, "ewrap"),
        ("neg-family-opened-with-adminsign-ad", "family_wrap を admin_sign_wrap の AD で開こうとすると失敗する", rs, acc, env, acc, "admin_sign"),
        ("neg-recovery-ad-envelope-opened-with-family-ad", "同じ鍵・ノンス・平文でも recovery の AD で包んだ封筒は family の AD では開けない", rs, acc, env_recovery_ad, acc, "family"),
        ("neg-family-tampered", "暗号文を 1 ビット反転すると開けない", rs, acc, bytes(tampered), acc, "family"),
    ]
    for vid, desc, cand, key_acc, e, ad_acc, who in negs:
        k = fr_derive(cand, key_acc)[1]
        assert aead_dec(e[24:], ads[who] + ad_acc.encode("ascii"), e[:24], k) is None
        vs.append({"id": vid, "mode": "open_fails", "description": desc,
                   "source": "ADR-004 改訂 判断 1 / 2。負例(AEAD の検証は失敗しなければならない)",
                   "input": {"rs_candidate_hex": cand.hex(), "key_account_id": key_acc, "envelope_hex": e.hex(), "ad_account_id": ad_acc, "open_with_ad": who},
                   "expected": {"opens": False}})
    write(out, "family_recovery_wrap.json", "family_recovery_wrap",
          "家族リカバリーの封筒(ADR-004 改訂)。復旧の秘密 RS から K_fr_wrap / K_fr_auth を導き、個人秘密鍵(管理者は署名鍵の種も)を family_wrap に包む。"
          "片方の断片だけ・別のアカウント・AD の取り違え・改ざんで開けないことの負例つき。",
          ["docs/adr/ADR_004_family-recovery.md 改訂 判断 1 / 2", "libsodium crypto_generichash / crypto_kdf_derive_from_key / crypto_aead_xchacha20poly1305_ietf"], vs,
          ENC_COMMON + " `derive_and_wrap` は入力(RS・accountId・種・ノンス)から期待値をすべて再計算できる。accountId はメンバー ID の文字列(ASCII)。"
          "`open_fails` は `rs_candidate_hex` と `key_account_id` から K_fr_wrap を導き、`open_with_ad` の接頭辞(`family` = `GKX-FAMILY-v1`、`recovery`、`ewrap`、`admin_sign`)‖ `ad_account_id` を AD にして開く。")


def frshare_open(wrapped: bytes, sender_pk: bytes, recipient_sk: bytes, member_id: str, version: int):
    """承認者の端末の開き方。戻り値は (share_appr または None, 理由)。"""
    if len(wrapped) != FRSHARE_LEN:
        return None, "box_open_failed"
    try:
        pt = nb.crypto_box_open(wrapped[24:], wrapped[:24], sender_pk, recipient_sk)
    except Exception:
        return None, "box_open_failed"
    head = FRSHARE_PREFIX + uuid_bytes(member_id) + version.to_bytes(8, "big")
    if pt[:len(head)] != head:
        return None, "context_mismatch"
    return pt[len(head):], None


def frhand_open(wrapped: bytes, sender_pk: bytes, eph_sk: bytes, member_id: str, request_id: str):
    """新しい端末の開き方。戻り値は (share_appr または None, 理由)。"""
    if len(wrapped) != FRHAND_LEN:
        return None, "box_open_failed"
    try:
        pt = nb.crypto_box_open(wrapped[24:], wrapped[:24], sender_pk, eph_sk)
    except Exception:
        return None, "box_open_failed"
    head = FRHAND_PREFIX + uuid_bytes(member_id) + uuid_bytes(request_id)
    if pt[:len(head)] != head:
        return None, "context_mismatch"
    return pt[len(head):], None


def frsrv_plain(share_srv: bytes, member_id: str, request_id: str) -> bytes:
    return FRSRV_PREFIX + uuid_bytes(member_id) + uuid_bytes(request_id) + share_srv


def frsrv_seal(share_srv: bytes, recipient_pk: bytes, server_eph_sk: bytes, member_id: str, request_id: str) -> bytes:
    """サーバーの断片の封 = crypto_box_seal("GKX-FRSRV-v1" ‖ member_id(16B) ‖ request_id(16B) ‖ share_srv, 一時公開鍵)。

    匿名の封には AD が無いので、文脈(誰の・どの要求の断片か)は平文の先頭に入れ、開いた側が確かめる(vault_key_wrap_v2 と同じ考え方)。
    ベクタでは、1 回限りの秘密鍵だけを固定して同じ構成を組む(nonce = BLAKE2b-24(epk ‖ recipient_pk))。
    出力は、本物の crypto_box_seal_open で開けることを確かめてから採用する。
    """
    epk = nb.crypto_scalarmult_base(server_eph_sk)
    nonce = gh(epk + recipient_pk, 24)
    return epk + nb.crypto_box(frsrv_plain(share_srv, member_id, request_id), nonce, recipient_pk, server_eph_sk)


def frsrv_open(sealed: bytes, eph_pk: bytes, eph_sk: bytes, member_id: str, request_id: str):
    """新しい端末の開き方。戻り値は (share_srv または None, 理由)。長さ → 復号 → 文脈の順に確かめる。"""
    if len(sealed) != FRSRV_LEN:
        return None, "seal_open_failed"
    pt = seal_open(sealed, eph_pk, eph_sk)
    if pt is None:
        return None, "seal_open_failed"
    head = FRSRV_PREFIX + uuid_bytes(member_id) + uuid_bytes(request_id)
    if pt[:len(head)] != head:
        return None, "context_mismatch"
    return pt[len(head):], None


def fr_collect_verify(i):
    """新しい端末が、受け取った材料を完了の前に確かめる(検査の順)。"""
    if not i["roster_present"]:
        return "abort", "roster_missing"
    if not i["roster_signature_verifies"]:
        return "abort", "roster_bad_signature"
    if i["approver_roster_status"] != "active":
        return "abort", "approver_not_in_roster"
    if not i["handoff_opens_with_roster_pk"]:
        return "abort", "handoff_sender_mismatch"
    if not i["recovered_pk_matches_roster"]:
        return "abort", "personal_pk_mismatch"
    if i["is_admin"] and not i["admin_sign_pk_matches"]:
        return "abort", "admin_sign_pk_mismatch"
    return "complete", None


def gen_family_recovery_share(out):
    vs = []
    src = "ADR-004 改訂 判断 2 / 4"
    principal_seed, approver_seed, eph_seed = det("frshare:principal-seed", 32), det("frshare:approver-seed", 32), det("frshare:ephemeral-seed", 32)
    ppk, psk = box_keypair(principal_seed)
    apk, ask = box_keypair(approver_seed)
    epk, esk = box_keypair(eph_seed)
    member_id, approver_id, request_id = uuid("frshare:principal"), uuid("frshare:approver"), uuid("frshare:request")
    rs = det("frshare:rs", 32)

    # 1. XOR の分割と合成
    for vid, desc, r, srv in [
        ("split-basic", "share_appr = RS XOR share_srv。2 つを合わせると RS に戻る", rs, det("frshare:share-srv", 32)),
        ("split-zero-share", "share_srv が 0 でも式は同じ(乱数で作るので実際には起きない)", rs, bytes(32)),
        ("split-all-ones", "share_srv がすべて 1 のビット", rs, b"\xff" * 32),
    ]:
        appr = xor32(r, srv)
        assert xor32(appr, srv) == r
        vs.append({"id": vid, "mode": "split", "description": desc, "source": src + "(2-of-2 の XOR 分割)",
                   "input": {"rs_hex": r.hex(), "share_srv_hex": srv.hex()},
                   "expected": {"share_appr_hex": appr.hex(), "combined_hex": xor32(appr, srv).hex()}})
    share_srv = det("frshare:share-srv", 32)
    share_appr = xor32(rs, share_srv)

    # 2. 承認者宛ての包み(本人 → 承認者。送り主つき・文脈つき。ADR-020 判断 1 と同じ作り)
    def approver_wrap(vid, sender_sk, recipient_pk, mid, version, share, prefix=FRSHARE_PREFIX):
        nonce = det(vid + ":nonce", 24)
        pt = prefix + uuid_bytes(mid) + version.to_bytes(8, "big") + share
        return nonce, pt, nonce + nb.crypto_box(pt, nonce, recipient_pk, sender_sk)

    src_a = src + "(承認者宛ての包み。libsodium crypto_box_easy / crypto_box_open_easy)"
    for vid, desc, version in [("approver-wrap-v1", "設定の版 1", 1), ("approver-wrap-v7", "設定し直した後(版 7)", 7)]:
        nonce, pt, w = approver_wrap(vid, psk, apk, member_id, version, share_appr)
        got, why = frshare_open(w, ppk, ask, member_id, version)
        assert got == share_appr and why is None and len(w) == FRSHARE_LEN
        vs.append({"id": vid, "mode": "approver_wrap", "description": desc, "source": src_a,
                   "input": {"sender_seed_hex": principal_seed.hex(), "recipient_seed_hex": approver_seed.hex(), "member_id": member_id,
                             "config_version": version, "share_appr_hex": share_appr.hex(), "nonce_hex": nonce.hex()},
                   "expected": {"sender_pk_hex": ppk.hex(), "recipient_pk_hex": apk.hex(), "plaintext_hex": pt.hex(),
                                "wrapped_hex": w.hex(), "wrapped_b64": b64(w), "wrapped_length": len(w)}})
    _, _, good = approver_wrap("approver-wrap-v1", psk, apk, member_id, 1, share_appr)
    other_member = uuid("frshare:other-principal")
    xpk, xsk = box_keypair(det("frshare:stranger-seed", 32))
    _, _, by_stranger = approver_wrap("neg-approver-stranger", xsk, apk, member_id, 1, share_appr)
    _, _, vk_prefix = approver_wrap("neg-approver-prefix", psk, apk, member_id, 1, share_appr, prefix=b"GKX-VKWRAP-v2x")
    sealed_anon = seal_deterministic(FRSHARE_PREFIX + uuid_bytes(member_id) + (1).to_bytes(8, "big") + share_appr, apk, det("neg-approver-seal", 32))
    t = bytearray(good)
    t[40] ^= 1
    for vid, desc, w, spk, rsk, mid, version, reason in [
        ("neg-approver-other-member", "別の本人の包みとして開く(サーバーが 2 人の包みを入れ替える)。文脈が合わない", good, ppk, ask, other_member, 1, "context_mismatch"),
        ("neg-approver-other-version", "別の版の包みとして開く(設定し直す前の断片を見せ直す)。文脈が合わない", good, ppk, ask, member_id, 2, "context_mismatch"),
        ("neg-approver-claimed-sender", "名簿の本人ではない人が作った包み(送り主の偽り)は開けない", by_stranger, ppk, ask, member_id, 1, "box_open_failed"),
        ("neg-approver-other-recipient", "承認者ではない人の鍵では開けない", good, ppk, xsk, member_id, 1, "box_open_failed"),
        ("neg-approver-tampered", "暗号文を 1 ビット反転すると開けない", bytes(t), ppk, ask, member_id, 1, "box_open_failed"),
        ("neg-approver-other-prefix", "別の用途の接頭辞で作った包み(同じ長さ)は文脈が合わない", vk_prefix, ppk, ask, member_id, 1, "context_mismatch"),
        ("neg-approver-anonymous-seal", "匿名の包み(crypto_box_seal)は受け付けない(長さが違う)", sealed_anon, ppk, ask, member_id, 1, "box_open_failed"),
    ]:
        got, why = frshare_open(w, spk, rsk, mid, version)
        assert got is None and why == reason, (vid, why)
        vs.append({"id": vid, "mode": "approver_wrap_fails", "description": desc, "source": src_a + "。負例",
                   "input": {"wrapped_hex": w.hex(), "sender_pk_hex": spk.hex(), "recipient_sk_hex": rsk.hex(), "member_id": mid, "config_version": version},
                   "expected": {"opens": False, "reason": reason}})

    # 3. 一時公開鍵宛ての包み直し(承認者 → 新しい端末)
    def handoff(vid, sender_sk, recipient_pk, mid, rid, share):
        nonce = det(vid + ":nonce", 24)
        pt = FRHAND_PREFIX + uuid_bytes(mid) + uuid_bytes(rid) + share
        return nonce, pt, nonce + nb.crypto_box(pt, nonce, recipient_pk, sender_sk)

    src_h = src + "(承認者が一時公開鍵宛てに包み直す。libsodium crypto_box_easy)"
    nonce, pt, hw = handoff("handoff-basic", ask, epk, member_id, request_id, share_appr)
    got, why = frhand_open(hw, apk, esk, member_id, request_id)
    assert got == share_appr and why is None and len(hw) == FRHAND_LEN
    vs.append({"id": "handoff-basic", "mode": "handoff", "description": "承認者の個人鍵から、復旧の QR の一時公開鍵宛てに包む", "source": src_h,
               "input": {"sender_seed_hex": approver_seed.hex(), "ephemeral_seed_hex": eph_seed.hex(), "member_id": member_id, "request_id": request_id,
                         "share_appr_hex": share_appr.hex(), "nonce_hex": nonce.hex()},
               "expected": {"sender_pk_hex": apk.hex(), "ephemeral_pk_hex": epk.hex(), "plaintext_hex": pt.hex(),
                            "wrapped_hex": hw.hex(), "wrapped_b64": b64(hw), "wrapped_length": len(hw)}})
    other_request = uuid("frshare:other-request")
    e2pk, e2sk = box_keypair(det("frshare:other-ephemeral", 32))
    t = bytearray(hw)
    t[60] ^= 1
    # サーバーが自分の鍵(xsk)で作った包み: サーバーが申告した公開鍵(xpk)なら開くが、名簿の承認者の公開鍵(apk)では開かない
    _, _, forged_hw = handoff("neg-handoff-forged-by-server", xsk, epk, member_id, request_id, det("frshare:forged-share", 32))
    assert frhand_open(forged_hw, xpk, esk, member_id, request_id)[0] == det("frshare:forged-share", 32)
    for vid, desc, w, spk, rsk, mid, rid, reason in [
        ("neg-handoff-forged-by-server", "サーバーが自分の鍵で作った包み(一時公開鍵を知っているので作れる)。サーバーが申告した公開鍵では開くが、"
         "名簿で確かめた承認者の公開鍵では開かない(送り主の公開鍵は、必ず名簿から取る)", forged_hw, apk, esk, member_id, request_id, "box_open_failed"),
        ("neg-handoff-other-request", "別の要求の包みとして開く(古い要求の包みの使い回し)", hw, apk, esk, member_id, other_request, "context_mismatch"),
        ("neg-handoff-other-member", "別の本人の包みとして開く", hw, apk, esk, other_member, request_id, "context_mismatch"),
        ("neg-handoff-other-ephemeral", "QR をすり替えた第三者の一時鍵では開けない(包みは承認者が読んだ一時公開鍵宛て)", hw, apk, e2sk, member_id, request_id, "box_open_failed"),
        ("neg-handoff-claimed-sender", "承認者ではない送り主として検証すると開けない", hw, xpk, esk, member_id, request_id, "box_open_failed"),
        ("neg-handoff-tampered", "暗号文を 1 ビット反転すると開けない", bytes(t), apk, esk, member_id, request_id, "box_open_failed"),
        ("neg-handoff-approver-wrap-reused", "承認者宛ての包みをそのまま渡しても開けない(長さも鍵も違う)", good, ppk, esk, member_id, request_id, "box_open_failed"),
    ]:
        got, why = frhand_open(w, spk, rsk, mid, rid)
        assert got is None and why == reason, (vid, why)
        vs.append({"id": vid, "mode": "handoff_fails", "description": desc, "source": src_h + "。負例",
                   "input": {"wrapped_hex": w.hex(), "sender_pk_hex": spk.hex(), "ephemeral_sk_hex": rsk.hex(), "member_id": mid, "request_id": rid},
                   "expected": {"opens": False, "reason": reason}})

    # 4. サーバーの断片の封(サーバー → 新しい端末。48 時間後の受け取り)
    src_s = src + "(サーバーの断片を一時公開鍵宛てに封じる。libsodium crypto_box_seal / crypto_box_seal_open。2026-12-25 人間の決定 I-1)"
    srv_esk = det("frshare:server-ephemeral-sk", 32)
    sealed = frsrv_seal(share_srv, epk, srv_esk, member_id, request_id)
    assert frsrv_open(sealed, epk, esk, member_id, request_id) == (share_srv, None) and len(sealed) == FRSRV_LEN
    vs.append({"id": "server-seal-basic", "mode": "server_seal",
               "description": "サーバーが share_srv を、文脈(接頭辞・本人・要求)を前に付けて crypto_box_seal で封じる。新しい端末は一時秘密鍵で開き、文脈を確かめる", "source": src_s,
               "input": {"share_srv_hex": share_srv.hex(), "ephemeral_seed_hex": eph_seed.hex(), "server_ephemeral_sk_hex": srv_esk.hex(),
                         "member_id": member_id, "request_id": request_id},
               "expected": {"ephemeral_pk_hex": epk.hex(), "server_ephemeral_pk_hex": sealed[:32].hex(),
                            "plaintext_hex": frsrv_plain(share_srv, member_id, request_id).hex(),
                            "sealed_hex": sealed.hex(), "sealed_b64": b64(sealed), "sealed_length": len(sealed)}})
    t = bytearray(sealed)
    t[70] ^= 1
    # 文脈を付けない封(share_srv だけ)と、別の用途の接頭辞の封(長さは同じ)
    bare = seal_deterministic(share_srv, epk, det("neg-server-seal-bare", 32))
    other_prefix = seal_deterministic(b"GKX-FRHAND-v" + uuid_bytes(member_id) + uuid_bytes(request_id) + share_srv, epk, det("neg-server-seal-prefix", 32))
    assert len(other_prefix) == FRSRV_LEN
    for vid, desc, sl, pk, sk, mid, rid, reason in [
        ("neg-server-seal-other-ephemeral", "別の一時鍵では開けない", sealed, e2pk, e2sk, member_id, request_id, "seal_open_failed"),
        ("neg-server-seal-other-request", "別の要求の封として開く(古い要求の封の使い回し)。封は開くが、文脈が合わない", sealed, epk, esk, member_id, other_request, "context_mismatch"),
        ("neg-server-seal-other-member", "別の本人の封として開く。封は開くが、文脈が合わない", sealed, epk, esk, other_member, request_id, "context_mismatch"),
        ("neg-server-seal-tampered", "暗号文を 1 ビット反転すると開けない", bytes(t), epk, esk, member_id, request_id, "seal_open_failed"),
        ("neg-server-seal-no-context", "文脈を付けずに share_srv だけを封じたもの(長さが違う)は受け付けない", bare, epk, esk, member_id, request_id, "seal_open_failed"),
        ("neg-server-seal-other-prefix", "別の接頭辞で作った封(同じ長さ)は、開いても文脈が合わない", other_prefix, epk, esk, member_id, request_id, "context_mismatch"),
    ]:
        got, why = frsrv_open(sl, pk, sk, mid, rid)
        assert got is None and why == reason, (vid, why)
        vs.append({"id": vid, "mode": "server_seal_fails", "description": desc, "source": src_s + "。負例",
                   "input": {"sealed_hex": sl.hex(), "ephemeral_pk_hex": pk.hex(), "ephemeral_sk_hex": sk.hex(), "member_id": mid, "request_id": rid},
                   "expected": {"opens": False, "reason": reason}})

    # 4b. 受け取った材料の確かめ(新しい端末。完了の前)。サーバーは一時公開鍵を知っているので、自分で選んだ RS から
    #     server_share・handoff_share・family_wrap を作れ、すべて正常に開く。名簿(管理者署名)で確かめないと見分けられない
    src_v = "ADR-004 改訂 判断 4 / 5(2026-12-25 セキュリティ監査 H-2 を受けた具体化)。信頼の起点は接続 QR / キットの管理者署名公開鍵"
    for vid, desc, kw in [
        ("verify-ok-member", "すべて確かめられた(メンバー)", {}),
        ("verify-ok-admin", "すべて確かめられた(管理者。種から導いた管理者署名公開鍵も一致)", {"is_admin": True, "admin_sign_pk_matches": True}),
        ("neg-verify-no-roster", "応答に名簿が無い(確かめようがないので完了しない)", {"roster_present": False}),
        ("neg-verify-roster-signature", "名簿の署名が、端末の持つ管理者署名公開鍵で検証できない(サーバーが作った名簿)", {"roster_signature_verifies": False}),
        ("neg-verify-approver-absent", "承認者が名簿に居ない", {"approver_roster_status": "absent"}),
        ("neg-verify-approver-disabled", "承認者が名簿で disabled", {"approver_roster_status": "disabled"}),
        ("neg-verify-handoff-sender", "承認者の包みが、名簿の承認者の公開鍵では開かない(サーバーが自分の鍵で作った包み)", {"handoff_opens_with_roster_pk": False}),
        ("neg-verify-personal-pk", "復元した個人秘密鍵から導いた公開鍵が、名簿の本人の personal_pk と違う(サーバーが選んだ鍵を復元させられた)",
         {"recovered_pk_matches_roster": False}),
        ("neg-verify-all-forged", "全部偽造: サーバーが自分で選んだ RS から 3 つの材料を作り、どれも正常に開く。名簿はサーバーには署名できないので、ここで止まる",
         {"roster_signature_verifies": False, "handoff_opens_with_roster_pk": False, "recovered_pk_matches_roster": False}),
        ("neg-verify-forged-with-real-roster", "全部偽造 + 本物の名簿: 名簿は検証できるが、包みの送り主と復元した鍵が名簿と合わない",
         {"handoff_opens_with_roster_pk": False, "recovered_pk_matches_roster": False}),
        ("neg-verify-admin-seed", "管理者: 個人秘密鍵は合うが、種から導いた管理者署名公開鍵が端末の持つ値と違う", {"is_admin": True, "admin_sign_pk_matches": False}),
    ]:
        i = {"roster_present": True, "roster_signature_verifies": True, "approver_roster_status": "active", "handoff_opens_with_roster_pk": True,
             "recovered_pk_matches_roster": True, "is_admin": False, "admin_sign_pk_matches": None}
        i.update(kw)
        action, reason = fr_collect_verify(i)
        e = {"action": action}
        if reason:
            e["reason"] = reason
        vs.append({"id": vid, "mode": "collect_verify", "description": desc, "source": src_v, "input": i, "expected": e})

    # 5. 通し: 2 つの包みを開き、合わせた RS で family_wrap が開く
    _, k_wrap, _ = fr_derive(rs, member_id)
    fnonce = det("frshare:family-nonce", 24)
    family_wrap = fnonce + aead_enc(psk, AD_FAMILY + member_id.encode("ascii"), fnonce, k_wrap)
    vs.append({"id": "end-to-end", "mode": "recover", "description": "新しい端末: サーバーの封と承認者の包みを一時秘密鍵で開き、XOR で RS を得て family_wrap を開く",
               "source": src + "(復旧の手順 7〜8)",
               "input": {"ephemeral_seed_hex": eph_seed.hex(), "approver_pk_hex": apk.hex(), "member_id": member_id, "request_id": request_id,
                         "server_share_hex": sealed.hex(), "handoff_share_hex": hw.hex(), "family_wrap_hex": family_wrap.hex()},
               "expected": {"share_srv_hex": share_srv.hex(), "share_appr_hex": share_appr.hex(), "rs_hex": rs.hex(), "personal_sk_hex": psk.hex()}})

    write(out, "family_recovery_share.json", "family_recovery_share",
          "家族リカバリーの断片(ADR-004 改訂)。XOR の分割と合成、承認者宛ての包み、一時公開鍵宛ての包み直し、サーバーの断片の封、通しの復旧。",
          ["docs/adr/ADR_004_family-recovery.md 改訂 判断 2 / 4", "protocol/openapi.yaml /v1/recovery/*",
           "libsodium crypto_box_easy / crypto_box_seal / crypto_aead_xchacha20poly1305_ietf"], vs,
          ENC_COMMON + " 鍵の対は `*_seed_hex` から `crypto_box_seed_keypair` で作る。"
          "承認者宛ての包み(110 バイト)= nonce(24) ‖ crypto_box(`GKX-FRSHARE-v1` ‖ 本人のメンバー ID(16B)‖ 設定の版(u64 BE)‖ share_appr)。送り主は本人、宛先は承認者。"
          "包み直し(117 バイト)= nonce(24) ‖ crypto_box(`GKX-FRHAND-v1` ‖ 本人のメンバー ID(16B)‖ 要求 ID(16B)‖ share_appr)。送り主は承認者、宛先は一時公開鍵。"
          "サーバーの封(124 バイト)= crypto_box_seal(`GKX-FRSRV-v1` ‖ 本人のメンバー ID(16B)‖ 要求 ID(16B)‖ share_srv, 宛先 = 一時公開鍵)。匿名の封には AD が無いので、文脈は平文に入れる。"
          "開く側は、長さ → 復号 → 文脈(接頭辞・ID・版)の順に確かめ、理由は `box_open_failed`(サーバーの封は `seal_open_failed`)/ `context_mismatch`。")


def fr_complete_message(i) -> tuple:
    cc = creds_canonical(i["credentials"])
    rc = recovery_canonical(i["recovery"])
    csha, rsha = hashlib.sha256(cc.encode("utf-8")).hexdigest(), hashlib.sha256(rc.encode("utf-8")).hexdigest()
    msg = f"GKX-FRCOMPLETE-v1\n{i['member_id']}\n{i['request_id']}\n{i['device_id']}\n{i['device_sign_pk_b64']}\n{csha}\n{rsha}"
    return cc, rc, csha, rsha, msg


def fr_verification_words(server_id: str, member_id: str, request_id: str, eph_pk: bytes):
    digest = hashlib.sha256(f"GKX-FRVERIFY-v1\n{server_id}\n{member_id}\n{request_id}\n".encode("ascii") + eph_pk).digest()
    return digest, [FP_WORDS[b] for b in digest[:10]]


def gen_family_recovery_complete(out):
    vs = []
    src = "ADR-004 改訂 判断 6 / protocol/openapi.yaml completeFamilyRecovery。署名は K_fr_auth の Ed25519(libsodium crypto_sign_detached)"

    def make(vid, admin):
        ri = recover_input(vid, admin)
        return {
            "member_id": ri["member_id"], "request_id": uuid(vid + ":request"), "rs_hex": det(vid + ":rs", 32).hex(),
            "device_id": ri["device_id"], "device_sign_pk_b64": ri["device_sign_pk_b64"], "credentials": ri["credentials"],
            "recovery": {"recovery_wrap_b64": b64(det(vid + ":new-recovery-wrap", 104 if admin else 72)),
                         "recovery_auth_pk_b64": b64(ed_keypair(det(vid + ":new-recovery-auth-seed", 32))[0])},
        }

    def expected(i, sig, verifies):
        cc, rc, csha, rsha, msg = fr_complete_message(i)
        pk, _ = ed_keypair(fr_derive(bytes.fromhex(i["rs_hex"]), i["member_id"])[2])
        return {"credentials_canonical_utf8": cc, "recovery_canonical_utf8": rc, "credentials_sha256_hex": csha, "recovery_sha256_hex": rsha,
                "message_utf8": msg, "message_hex": msg.encode("utf-8").hex(), "family_auth_pk_hex": pk.hex(),
                "signature_hex": sig.hex(), "signature_b64": b64(sig), "signature_verifies": verifies}

    def sign(i):
        _, sk = ed_keypair(fr_derive(bytes.fromhex(i["rs_hex"]), i["member_id"])[2])
        return ed_sign(fr_complete_message(i)[4].encode("utf-8"), sk)

    for vid, admin, desc in [("complete-member", False, "member の完了。新しい資格情報と新しい復旧コードの両方のハッシュを束縛する"),
                             ("complete-admin", True, "admin の完了。admin_sign_wrap も資格情報に含めて束縛する")]:
        i = make(vid, admin)
        vs.append({"id": vid, "mode": "sign", "description": desc, "source": src, "input": i, "expected": expected(i, sign(i), True)})
    base = vs[1]["input"]
    sig0 = sign(base)

    def mut(f):
        j = json.loads(json.dumps(base))
        f(j)
        return j

    def setk(path, value):
        def f(j):
            d = j
            for k in path[:-1]:
                d = d[k]
            d[path[-1]] = value
        return f

    for vid, desc, f in [
        ("neg-complete-other-request", "別の要求 ID にすり替える(古い要求の署名の使い回し)", setk(["request_id"], uuid("complete:other-request"))),
        ("neg-complete-other-device", "端末 ID をすり替える", setk(["device_id"], uuid("complete:other-device"))),
        ("neg-complete-other-device-key", "端末の署名公開鍵をすり替える(攻撃者の端末を登録させる)", setk(["device_sign_pk_b64"], b64(ed_keypair(det("complete:evil-device", 32))[0]))),
        ("neg-complete-swapped-auth-pk", "新しい account_auth_pk をすり替える", setk(["credentials", "account_auth_pk_b64"], b64(ed_keypair(det("complete:evil-auth", 32))[0]))),
        ("neg-complete-swapped-ewrap", "新しい E_wrap をすり替える", setk(["credentials", "e_wrap_personal_sk_b64"], b64(det("complete:evil-ewrap", 72)))),
        ("neg-complete-swapped-salt", "新しい kdf_salt をすり替える", setk(["credentials", "kdf_salt_b64"], b64(det("complete:evil-salt", 16)))),
        ("neg-complete-weakened-kdf", "kdf_params を弱める", setk(["credentials", "kdf_params"], {"alg": "argon2id13", "opslimit": 1, "memlimit": 8192})),
        ("neg-complete-dropped-adminsign", "admin_sign_wrap を落とす", setk(["credentials", "admin_sign_wrap_b64"], None)),
        ("neg-complete-swapped-recovery-wrap", "新しい recovery_wrap をすり替える(復旧コードの束縛)", setk(["recovery", "recovery_wrap_b64"], b64(det("complete:evil-rwrap", 104)))),
        ("neg-complete-swapped-recovery-auth-pk", "新しい recovery_auth_pk をすり替える(攻撃者の復旧コードを登録させる)", setk(["recovery", "recovery_auth_pk_b64"], b64(ed_keypair(det("complete:evil-rauth", 32))[0]))),
        ("neg-complete-other-member", "別のメンバー ID(鍵の導出も変わるので検証できない)", setk(["member_id"], uuid("complete:other-member"))),
    ]:
        j = mut(f)
        pk, _ = ed_keypair(fr_derive(bytes.fromhex(j["rs_hex"]), j["member_id"])[2])
        assert not ed_verify(sig0, fr_complete_message(j)[4].encode("utf-8"), pk)
        vs.append({"id": vid, "mode": "sign", "description": desc + "。元の署名は検証できない", "source": src + "。負例", "input": j, "expected": expected(j, sig0, False)})
    # 片方の断片だけから導いた鍵の署名は、登録済みの family_auth_pk では検証できない
    j = mut(lambda x: None)
    wrong_rs = det("complete:share-only", 32)
    _, wsk = ed_keypair(fr_derive(wrong_rs, j["member_id"])[2])
    wsig = ed_sign(fr_complete_message(j)[4].encode("utf-8"), wsk)
    vs.append({"id": "neg-complete-wrong-rs", "mode": "sign", "description": "正しい RS を持たない者(片方の断片だけ)の署名は、登録済みの family_auth_pk では検証できない",
               "source": src + "。負例", "input": j, "expected": expected(j, wsig, False)})
    # RECOVER / CREDCHANGE の署名対象との取り違え(接頭辞が違う)
    _, sk0 = ed_keypair(fr_derive(bytes.fromhex(base["rs_hex"]), base["member_id"])[2])
    msg_other = fr_complete_message(base)[4].replace("GKX-FRCOMPLETE-v1", "GKX-RECOVER-v1", 1)
    vs.append({"id": "neg-complete-recover-prefix", "mode": "sign", "description": "同じ鍵で GKX-RECOVER-v1 の接頭辞に署名したものは検証できない(用途の分離)",
               "source": src + "。負例", "input": mut(lambda x: None), "expected": expected(base, ed_sign(msg_other.encode("utf-8"), sk0), False)})

    src_v = "ADR-004 改訂 判断 5(照合の文字列。新しい端末と承認者の端末に同じ単語列を出す)。SHA-256 は libsodium crypto_hash_sha256"
    server_id = det("complete:server-id", 16).hex()
    mid, rid = uuid("verify:member"), uuid("verify:request")
    epk, _ = box_keypair(det("verify:ephemeral", 32))
    cases = [
        ("verify-basic", "復旧の QR の内容(本人・要求 ID・一時公開鍵)とサーバー ID から 10 語", server_id, mid, rid, epk),
        ("verify-other-ephemeral", "一時公開鍵が違えば単語列が変わる(QR のすり替え)", server_id, mid, rid, box_keypair(det("verify:evil-ephemeral", 32))[0]),
        ("verify-other-member", "本人が違えば単語列が変わる", server_id, uuid("verify:other-member"), rid, epk),
        ("verify-other-request", "要求 ID が違えば単語列が変わる", server_id, mid, uuid("verify:other-request"), epk),
        ("verify-other-server", "サーバー ID が違えば単語列が変わる", det("complete:other-server-id", 16).hex(), mid, rid, epk),
    ]
    seen = set()
    for vid, desc, sid, m, r, pk in cases:
        digest, words = fr_verification_words(sid, m, r, pk)
        assert tuple(words) not in seen
        seen.add(tuple(words))
        vs.append({"id": vid, "mode": "verification_words", "description": desc, "source": src_v,
                   "input": {"server_id": sid, "member_id": m, "request_id": r, "ephemeral_pk_hex": pk.hex()},
                   "expected": {"digest_hex": digest.hex(), "words": words, "display": " ".join(words)}})

    # 設定の変更の current_auth_sig(M-1)と、取り消しの old_auth_sig(H-1)。どちらも account_auth 鍵(パスワードと SK から導く)の Ed25519
    src_c = "ADR-004 改訂 2026-12-25 人間の決定 M-1 / protocol/openapi.yaml putRecoveryConfig。署名は今の account_auth 鍵(libsodium crypto_sign_detached)"

    def cfg_message(i):
        content = "\n".join([i["share_srv_b64"], i["approver_share_b64"], i["family_wrap_b64"], i["family_auth_pk_b64"]])
        csha = hashlib.sha256(content.encode("utf-8")).hexdigest()
        return csha, "\n".join(["GKX-FRCONFIG-v1", i["member_id"], i["device_id"], str(i["version"]), i["approver_member_id"], csha])

    def cfg_expected(i, sig):
        csha, msg = cfg_message(i)
        pk, _ = ed_keypair(bytes.fromhex(i["account_auth_seed_hex"]))
        return {"content_sha256_hex": csha, "message_utf8": msg, "message_hex": msg.encode("utf-8").hex(), "account_auth_pk_hex": pk.hex(),
                "signature_hex": sig.hex(), "signature_b64": b64(sig), "signature_verifies": ed_verify(sig, msg.encode("utf-8"), pk)}

    def cfg_sign(i):
        return ed_sign(cfg_message(i)[1].encode("utf-8"), ed_keypair(bytes.fromhex(i["account_auth_seed_hex"]))[1])

    def cfg_make(vid, admin, version):
        return {"member_id": uuid(vid + ":member"), "device_id": uuid(vid + ":device"), "version": version, "approver_member_id": uuid(vid + ":approver"),
                "share_srv_b64": b64(det(vid + ":share-srv", 32)), "approver_share_b64": b64(det(vid + ":approver-share", FRSHARE_LEN)),
                "family_wrap_b64": b64(det(vid + ":family-wrap", 104 if admin else 72)),
                "family_auth_pk_b64": b64(ed_keypair(det(vid + ":family-auth-seed", 32))[0]), "account_auth_seed_hex": det(vid + ":account-auth-seed", 32).hex()}

    for vid, admin, version, desc in [("config-member", False, 1, "member の設定。承認者・版・断片・封筒・family_auth_pk をすべて束縛する"),
                                      ("config-admin-v7", True, 7, "admin の設定し直し(版 7。封筒は 104 バイト)")]:
        i = cfg_make(vid, admin, version)
        vs.append({"id": vid, "mode": "config_sign", "description": desc, "source": src_c, "input": i, "expected": cfg_expected(i, cfg_sign(i))})
    cbase = cfg_make("config-member", False, 1)
    csig0 = cfg_sign(cbase)
    for vid, desc, key, value in [
        ("neg-config-other-approver", "承認者をすり替える(解錠したままの端末を手にした相手が、自分を承認者にする)", "approver_member_id", uuid("config:evil-approver")),
        ("neg-config-other-version", "版をすり替える", "version", 2),
        ("neg-config-swapped-share-srv", "サーバーの断片をすり替える", "share_srv_b64", b64(det("config:evil-share-srv", 32))),
        ("neg-config-swapped-approver-share", "承認者宛ての包みをすり替える", "approver_share_b64", b64(det("config:evil-approver-share", FRSHARE_LEN))),
        ("neg-config-swapped-family-wrap", "封筒をすり替える", "family_wrap_b64", b64(det("config:evil-family-wrap", 72))),
        ("neg-config-swapped-family-auth-pk", "family_auth_pk をすり替える(相手の RS で完了できる設定にする)", "family_auth_pk_b64", b64(ed_keypair(det("config:evil-family-auth", 32))[0])),
        ("neg-config-other-device", "別の端末から送る(署名の使い回し)", "device_id", uuid("config:other-device")),
        ("neg-config-other-member", "別のメンバーの設定として送る", "member_id", uuid("config:other-member")),
    ]:
        j = dict(cbase)
        j[key] = value
        e = cfg_expected(j, csig0)
        assert not e["signature_verifies"], vid
        vs.append({"id": vid, "mode": "config_sign", "description": desc + "。元の署名は検証できない", "source": src_c + "。負例", "input": j, "expected": e})
    j = dict(cbase)
    j["account_auth_seed_hex"] = det("config:other-account-auth", 32).hex()
    e = cfg_expected(cbase, cfg_sign(j))
    assert not e["signature_verifies"]
    vs.append({"id": "neg-config-wrong-key", "mode": "config_sign", "description": "今の account_auth 鍵ではない鍵(端末の署名鍵など)の署名は検証できない",
               "source": src_c + "。負例", "input": cbase, "expected": e})
    cred_like = cfg_message(cbase)[1].replace("GKX-FRCONFIG-v1", "GKX-CREDCHANGE-v1", 1)
    e = cfg_expected(cbase, ed_sign(cred_like.encode("utf-8"), ed_keypair(bytes.fromhex(cbase["account_auth_seed_hex"]))[1]))
    assert not e["signature_verifies"]
    vs.append({"id": "neg-config-credchange-prefix", "mode": "config_sign", "description": "同じ鍵で GKX-CREDCHANGE-v1 の接頭辞に署名したものは検証できない(用途の分離)",
               "source": src_c + "。負例", "input": cbase, "expected": e})

    src_u = "ADR-004 改訂 2026-12-25 人間の決定 H-1 / protocol/openapi.yaml undoFamilyRecovery。署名は復旧の前の account_auth 鍵"

    def undo_message(i):
        return "\n".join(["GKX-FRUNDO-v1", i["member_id"], i["request_id"], i["device_id"]])

    def undo_expected(i, sig):
        msg = undo_message(i)
        pk, _ = ed_keypair(bytes.fromhex(i["old_account_auth_seed_hex"]))
        return {"message_utf8": msg, "message_hex": msg.encode("utf-8").hex(), "old_account_auth_pk_hex": pk.hex(),
                "signature_hex": sig.hex(), "signature_b64": b64(sig), "signature_verifies": ed_verify(sig, msg.encode("utf-8"), pk)}

    ubase = {"member_id": uuid("undo:member"), "request_id": uuid("undo:request"), "device_id": uuid("undo:device"),
             "old_account_auth_seed_hex": det("undo:old-account-auth-seed", 32).hex()}
    usk = ed_keypair(bytes.fromhex(ubase["old_account_auth_seed_hex"]))[1]
    usig0 = ed_sign(undo_message(ubase).encode("utf-8"), usk)
    vs.append({"id": "undo-basic", "mode": "undo_sign", "description": "復旧の前の account_auth 鍵で、本人・完了した要求・取り消す端末を束縛して署名する",
               "source": src_u, "input": ubase, "expected": undo_expected(ubase, usig0)})
    for vid, desc, key, value in [
        ("neg-undo-other-request", "別の要求 ID(古い取り消しの署名の使い回し)", "request_id", uuid("undo:other-request")),
        ("neg-undo-other-device", "別の端末から送る(復旧で登録された端末が、盗んだ署名を使う)", "device_id", uuid("undo:other-device")),
        ("neg-undo-other-member", "別のメンバーの取り消しとして送る", "member_id", uuid("undo:other-member")),
    ]:
        j = dict(ubase)
        j[key] = value
        e = undo_expected(j, usig0)
        assert not e["signature_verifies"], vid
        vs.append({"id": vid, "mode": "undo_sign", "description": desc + "。元の署名は検証できない", "source": src_u + "。負例", "input": j, "expected": e})
    new_sk = ed_keypair(det("undo:new-account-auth-seed", 32))[1]
    e = undo_expected(ubase, ed_sign(undo_message(ubase).encode("utf-8"), new_sk))
    assert not e["signature_verifies"]
    vs.append({"id": "neg-undo-new-key", "mode": "undo_sign", "description": "復旧で置き換えた後の account_auth 鍵(乗っ取った相手の鍵)の署名は検証できない",
               "source": src_u + "。負例", "input": ubase, "expected": e})

    write(out, "family_recovery_complete.json", "family_recovery_complete",
          "家族リカバリーの完了の署名対象と、照合の文字列(ADR-004 改訂)。完了は新しい資格情報と新しい復旧コードの両方のハッシュを束縛し、K_fr_auth(RS から)で署名する。",
          ["docs/adr/ADR_004_family-recovery.md 改訂 判断 5 / 6", "protocol/openapi.yaml completeFamilyRecovery"], vs,
          ENC_COMMON + " `sign` の署名対象は UTF-8 で、行を LF でつなぐ(末尾改行なし): `GKX-FRCOMPLETE-v1`、member_id、request_id、device_id、device_sign_pk の Base64、"
          "資格情報の canonical の SHA-256(16 進)、復旧コードの canonical の SHA-256(16 進)。canonical は recover_signature / credentials_change と同じ。"
          "署名鍵は `rs_hex` と member_id から family_recovery_wrap の導出で作る(K_fr_auth)。"
          "`config_sign` は設定の変更の `current_auth_sig`: `GKX-FRCONFIG-v1`、member_id、device_id、版(10 進)、approver_member_id、"
          "SHA-256(share_srv ‖ LF ‖ approver_share ‖ LF ‖ family_wrap ‖ LF ‖ family_auth_pk。4 つは Base64 の文字列)の 16 進を LF でつなぐ。署名鍵は今の account_auth 鍵(`account_auth_seed_hex` から)。"
          "`undo_sign` は取り消しの `old_auth_sig`: `GKX-FRUNDO-v1`、member_id、request_id、device_id を LF でつなぐ。署名鍵は復旧の前の account_auth 鍵。"
          "`verification_words` は SHA-256(`GKX-FRVERIFY-v1\\n` ‖ server_id ‖ `\\n` ‖ member_id ‖ `\\n` ‖ request_id ‖ `\\n` ‖ 一時公開鍵(32 バイトの生値))の先頭 10 バイトを、"
          "公開鍵の指紋と同じ 256 語の表(子音 b d f g h k l m n p r s t v w z × 語尾 an el in ob um ar ek il or us ay ow ep ib ot ak。添字 = 子音 × 16 + 語尾)で引く。")


def fr_effective_state(stored: str, requested_at: int, now: int) -> str:
    if stored in ("cancelled", "completed", "expired"):
        return stored
    if now >= requested_at + FR_WAIT_SECONDS + FR_COLLECT_WINDOW_SECONDS:
        return "expired"
    if stored == "collected":
        return "collected"
    return "ready" if now >= requested_at + FR_WAIT_SECONDS else "waiting"


def fr_transition(i):
    """要求への操作の結果。config_removed は、その操作で本人の設定(断片と封筒)が消えるか。"""
    stored = i["stored_state"]
    eff = fr_effective_state(stored, i["requested_at"], i["now"])
    a = i["action"]
    out = {"effective_state": eff, "config_removed": False}
    if a == "view":
        out.update(allowed=True, next_state=stored)
    elif a in ("collect", "complete"):
        ok = eff in ("ready", "collected")
        out.update(allowed=ok, next_state=({"collect": "collected", "complete": "completed"}[a] if ok else stored))
        if not ok:
            out["error"] = "recovery_not_available" if a == "collect" else "bad_signature"
        elif a == "complete":
            out["config_removed"] = True   # 完了で設定は「未設定」に戻る(判断 6)
    elif a == "cancel":
        if eff in ("waiting", "ready", "collected"):
            # 断片が渡った後の停止は、設定も消す(同じ RS で次の要求を狙わせない)
            out.update(allowed=True, next_state="cancelled", config_removed=(stored == "collected"))
        elif eff == "cancelled":
            out.update(allowed=True, next_state="cancelled")
        else:
            out.update(allowed=False, next_state=stored, error="recovery_request_closed")
    elif a == "start":   # 同じ本人への新しい要求を始められるか
        if eff in ("waiting", "ready", "collected"):
            out.update(allowed=False, next_state=stored, error="recovery_request_exists")
        elif eff == "expired" and stored == "collected":
            # 断片が渡ったまま時間で失効した: 失効を書き込むときに設定も消すので、設定し直すまで始められない
            out.update(allowed=False, next_state="expired", error="not_approver", config_removed=True)
        else:
            # 時間で失効していた要求は、ここで失効を書き込む(一時公開鍵と承認者の包みを消す)
            out.update(allowed=True, next_state=("expired" if eff == "expired" else stored))
    return out


def gen_family_recovery_state(out):
    vs = []
    t0 = 1_800_000_000
    W, X = FR_WAIT_SECONDS, FR_COLLECT_WINDOW_SECONDS
    src = "ADR-004 改訂 判断 4(48 時間は承認の時刻から。サーバーの時計。待機が明けてから 7 日で失効)"
    cases = [
        ("collect-just-started", "承認の直後は渡さない", "waiting", 0, "collect"),
        ("collect-one-second-early", "48 時間の 1 秒前は渡さない", "waiting", W - 1, "collect"),
        ("collect-at-48h", "ちょうど 48 時間で渡す", "waiting", W, "collect"),
        ("collect-after-48h", "48 時間を過ぎたら渡す", "waiting", W + 3600, "collect"),
        ("collect-again", "受け取り済みでも、失効までは何度でも受け取れる(通信の失敗のやり直し)", "collected", W + 7200, "collect"),
        ("collect-last-second", "失効の 1 秒前", "waiting", W + X - 1, "collect"),
        ("collect-expired", "待機が明けてから 7 日で失効する", "waiting", W + X, "collect"),
        ("collect-expired-after-collected", "受け取り済みでも 7 日で失効する(完了できなくなる)", "collected", W + X, "collect"),
        ("collect-cancelled", "停止した要求は、48 時間を過ぎても渡さない", "cancelled", W + 10, "collect"),
        ("collect-cancelled-early", "停止した要求(48 時間より前)", "cancelled", 100, "collect"),
        ("collect-completed", "完了した要求は 2 度と渡さない", "completed", W + 10, "collect"),
        ("collect-clock-backwards", "時計が承認より前に戻っても渡さない", "waiting", -3600, "collect"),
        ("cancel-waiting", "待機中に止める(本人か承認者)", "waiting", 3600, "cancel"),
        ("cancel-ready", "48 時間を過ぎていても、受け取られる前なら止められる", "waiting", W + 10, "cancel"),
        ("cancel-collected", "受け取られた後でも止められる(完了 = 資格情報の置き換えを止める。断片は渡ってしまっているので、設定も消す)", "collected", W + 10, "cancel"),
        ("cancel-twice", "停止済みをもう一度止めても成功(冪等)", "cancelled", 3600, "cancel"),
        ("cancel-completed", "完了した要求は止められない", "completed", W + 10, "cancel"),
        ("cancel-expired", "失効した要求は止められない(すでに使えない)", "waiting", W + X + 5, "cancel"),
        ("complete-early", "48 時間より前の完了は拒む(署名が正しくても)", "waiting", W - 1, "complete"),
        ("complete-ready", "48 時間を過ぎていれば完了できる", "waiting", W, "complete"),
        ("complete-collected", "受け取り済みからの完了", "collected", W + 60, "complete"),
        ("complete-cancelled", "停止した要求は完了できない", "cancelled", W + 60, "complete"),
        ("complete-twice", "完了は 1 度だけ", "completed", W + 60, "complete"),
        ("complete-expired", "失効した要求は完了できない", "collected", W + X, "complete"),
        ("start-while-waiting", "待機中の要求がある本人には、新しい要求を始められない(同時に 1 件)", "waiting", 3600, "start"),
        ("start-while-ready", "受け取り待ちのあいだも始められない", "waiting", W + 10, "start"),
        ("start-while-collected", "受け取り済み(完了前)のあいだも始められない", "collected", W + 10, "start"),
        ("start-after-cancel", "停止の後は始められる", "cancelled", 3600, "start"),
        ("start-after-expiry", "失効の後は始められる", "waiting", W + X, "start"),
        ("start-after-expiry-collected", "断片が渡ったまま失効した後は、設定が消えているので始められない(本人が設定し直す)", "collected", W + X, "start"),
        ("start-after-cancel-late", "停止の後は、時間がたっても始められる", "cancelled", W + X + 10, "start"),
        ("start-after-complete", "完了の後は始められる(完了で設定が消えるので、設定し直してから)", "completed", W + 60, "start"),
        ("view-waiting", "表示: 待機中", "waiting", 3600, "view"),
        ("view-ready", "表示: 受け取れる(保存された状態は waiting のまま。時刻から決まる)", "waiting", W, "view"),
        ("view-expired", "表示: 失効(保存された状態は waiting のまま。時刻から決まる)", "waiting", W + X, "view"),
    ]
    for vid, desc, stored, dt, action in cases:
        i = {"stored_state": stored, "requested_at": t0, "now": t0 + dt, "action": action}
        vs.append({"id": vid, "mode": "transition", "description": desc, "source": src, "input": i, "expected": fr_transition(i)})
    write(out, "family_recovery_state.json", "family_recovery_state",
          "家族リカバリーの要求の状態(ADR-004 改訂 判断 4)。48 時間より前は断片を渡さない・停止の後は渡さない・7 日で失効・同じ本人への要求は同時に 1 件。",
          ["docs/adr/ADR_004_family-recovery.md 改訂 判断 4", "protocol/openapi.yaml /v1/recovery/requests"], vs,
          ENC_COMMON + " 時刻は Unix 秒(サーバーの時計)。保存する状態は `waiting` / `collected` / `cancelled` / `completed` / `expired`。"
          "`config_removed` は、その操作で本人の設定(サーバーの断片・承認者宛ての包み・封筒)が消えるか: 完了、断片が渡った後の停止、"
          "断片が渡ったまま時間で失効した要求の片付け(次の `start`・定期の掃除)で消える。"
          "時間で失効した要求は、次の `start` か定期の掃除で `expired` と書き込まれ、一時公開鍵と承認者の包みが消える。"
          "表示・判定に使う状態 `effective_state` は、保存された状態と時刻から決める: 終わった状態(`cancelled` / `completed` / `expired`)はそのまま、"
          "`now >= requested_at + 172800 + 604800` なら `expired`、`collected` はそのまま、`now >= requested_at + 172800` なら `ready`、それ以外は `waiting`。"
          "`collect` と `complete` は `ready` / `collected` のときだけ通る(失敗は外から区別できない: collect は 404 `recovery_not_available`、complete は 401 `bad_signature`)。"
          "`cancel` は `waiting` / `ready` / `collected` / `cancelled`(冪等)で通り、それ以外は 409 `recovery_request_closed`。"
          "`start` は、同じ本人の既存の要求がこの状態のときに新しい要求を始められるか(`waiting` / `ready` / `collected` なら 409 `recovery_request_exists`)。")


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    gen_request_signature(out)
    gen_enroll_signature(out)
    gen_e_wrap(out)
    gen_admin_sign_wrap(out)
    gen_recovery_wrap(out)
    gen_recover_signature(out)
    gen_credentials_change(out)
    gen_auth_challenge(out)
    gen_item_aead(out)
    gen_seal(out)
    gen_version_sequence(out)
    gen_rollback(out)
    gen_proto(out)
    gen_approve_signature(out)
    gen_restore_declaration(out)
    gen_restore_acceptance(out)
    gen_totp(out)
    gen_passkey(out)
    gen_vault_key_wrap_v2(out)
    gen_member_roster(out)
    gen_key_rotation(out)
    gen_family_recovery_wrap(out)
    gen_family_recovery_share(out)
    gen_family_recovery_complete(out)
    gen_family_recovery_state(out)
    gen_item_retention(out)


if __name__ == "__main__":
    main()
