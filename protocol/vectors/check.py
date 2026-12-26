#!/usr/bin/env python3
"""ベクタの検証(T3)。使い方: python check.py <vectors_dir>

1. 全 JSON を schema/vector-file.schema.json で検証する(jsonschema)。
2. ベクタの期待値を、生成に使った PyNaCl とは別経路の libsodium(Debian の libsodium23 を ctypes で直接呼ぶ)で再検証する。
   - 署名の検証、鍵導出(crypto_pwhash / crypto_generichash / crypto_kdf_derive_from_key)、E_wrap・アイテム AEAD の復号、
     crypto_box_seal_open、sodium_unpad。負例は「失敗すること」を確認する。
3. version_sequence / rollback_detection / proto_negotiation / restore_acceptance を、生成器とは別に書いた小さなモデルで再生する。
"""
import base64
import ctypes
import ctypes.util
import glob
import hashlib
import json
import os
import sys
import unicodedata

import jsonschema

vdir = sys.argv[1]
errors = []


def fail(msg):
    errors.append(msg)
    print("FAIL:", msg)


# ---- 1. スキーマ検証
schema = json.load(open(os.path.join(vdir, "schema", "vector-file.schema.json"), encoding="utf-8"))
jsonschema.Draft202012Validator.check_schema(schema)
validator = jsonschema.Draft202012Validator(schema)
files = sorted(glob.glob(os.path.join(vdir, "*.json")))
docs = {}
for f in files:
    d = json.load(open(f, encoding="utf-8"))
    docs[d["kind"]] = d
    errs = list(validator.iter_errors(d))
    for e in errs[:5]:
        fail(f"{os.path.basename(f)}: schema: {list(e.absolute_path)}: {e.message[:200]}")
    ids = [v["id"] for v in d["vectors"]]
    if len(ids) != len(set(ids)):
        fail(f"{os.path.basename(f)}: id 重複")
    if os.path.basename(f) != d["kind"] + ".json":
        fail(f"{f}: ファイル名と kind が不一致")
print(f"schema OK: {len(files)} files, {sum(len(d['vectors']) for d in docs.values())} vectors")
expected_kinds = set(schema["properties"]["kind"]["enum"])
if set(docs) != expected_kinds:
    fail(f"kind 不足: {expected_kinds ^ set(docs)}")

# ---- 2. libsodium(ctypes)
libpath = ctypes.util.find_library("sodium") or (glob.glob("/usr/lib/*/libsodium.so.23") or [None])[0]
S = ctypes.CDLL(libpath)
assert S.sodium_init() >= 0
S.sodium_version_string.restype = ctypes.c_char_p
print("libsodium(ctypes):", S.sodium_version_string().decode(), libpath)
B = ctypes.create_string_buffer
U64 = ctypes.c_ulonglong
H = bytes.fromhex


def sign_verify(sig, msg, pk):
    return S.crypto_sign_verify_detached(sig, msg, U64(len(msg)), pk) == 0


def ed_pk(seed):
    pk, sk = B(32), B(64)
    S.crypto_sign_ed25519_seed_keypair(pk, sk, seed)
    return pk.raw


def box_kp(seed):
    pk, sk = B(32), B(32)
    S.crypto_box_seed_keypair(pk, sk, seed)
    return pk.raw, sk.raw


def gh(msg, n=32, key=b""):
    out = B(n)
    S.crypto_generichash(out, ctypes.c_size_t(n), msg, U64(len(msg)), key if key else None, ctypes.c_size_t(len(key)))
    return out.raw


def kdf(master, sid, ctx, n):
    out = B(n)
    assert S.crypto_kdf_derive_from_key(out, ctypes.c_size_t(n), U64(sid), ctx.encode(), master) == 0
    return out.raw


def pwhash(pw, salt, ops, mem):
    out = B(32)
    r = S.crypto_pwhash(out, U64(32), pw, U64(len(pw)), salt, U64(ops), ctypes.c_size_t(mem), ctypes.c_int(2))
    assert r == 0, "pwhash failed"
    return out.raw


def aead_open(ct, ad, nonce, key):
    out = B(max(len(ct), 1))
    mlen = U64(0)
    r = S.crypto_aead_xchacha20poly1305_ietf_decrypt(out, ctypes.byref(mlen), None, ct, U64(len(ct)), ad, U64(len(ad)), nonce, key)
    return out.raw[:mlen.value] if r == 0 else None


def seal_open(sealed, pk, sk):
    if len(sealed) < 48:
        return None
    out = B(len(sealed) - 48 or 1)
    r = S.crypto_box_seal_open(out, sealed, U64(len(sealed)), pk, sk)
    return out.raw[:len(sealed) - 48] if r == 0 else None


def unpad(buf, block):
    n = ctypes.c_size_t(0)
    b = B(len(buf))
    b.raw = buf
    r = S.sodium_unpad(ctypes.byref(n), b, ctypes.c_size_t(len(buf)), ctypes.c_size_t(block))
    return b.raw[:n.value] if r == 0 else None


def item_ad(i):
    return (H(i["vault_id"].replace("-", "")) + H(i["item_id"].replace("-", "")) +
            i["version"].to_bytes(8, "big") + i["schema_ver"].to_bytes(4, "big"))


# request_signature
for v in docs["request_signature"]["vectors"]:
    i, e = v["input"], v["expected"]
    body = H(i["body_hex"])
    sha = hashlib.sha256(body).hexdigest()
    canon = f"{i['method']}\n{i['path_and_query']}\n{sha}\n{i['ts']}\n{i['nonce_b64']}\n{i['proto']}".encode()
    if sha != e["body_sha256_hex"] or canon.hex() != e["canonical_hex"] or canon.decode() != e["canonical_utf8"]:
        fail(f"{v['id']}: canonical 不一致")
    pk = ed_pk(H(i["device_seed_hex"]))
    if pk.hex() != e["device_pk_hex"]:
        fail(f"{v['id']}: device_pk 不一致")
    if sign_verify(H(e["signature_hex"]), canon, pk) != e["signature_verifies"]:
        fail(f"{v['id']}: 署名検証の結果が期待と違う")
    import base64
    if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
        fail(f"{v['id']}: signature_b64")

# enroll_signature
import base64
for v in docs["enroll_signature"]["vectors"]:
    i, e = v["input"], v["expected"]
    msg = f"GKX-ENROLL-v1\n{i['member_id']}\n{i['challenge_b64']}\n{i['device_id']}\n{i['device_sign_pk_b64']}".encode()
    pk = ed_pk(H(i["auth_seed_hex"]))
    if msg.hex() != e["message_hex"] or pk.hex() != e["auth_pk_hex"] or not sign_verify(H(e["signature_hex"]), msg, pk):
        fail(f"{v['id']}: enroll 署名")

# e_wrap
for v in docs["e_wrap"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "derive_and_wrap":
        pw = unicodedata.normalize("NFC", i["password_input"]).strip(" \t\r\n").encode()
        if pw.hex() != e["password_nfc_trimmed_utf8_hex"]:
            fail(f"{v['id']}: NFC/trim")
        p = i["kdf_params"]
        k1 = pwhash(pw, H(i["kdf_salt_hex"]), p["opslimit"], p["memlimit"])
        skx = gh(b"GKX-SK-v1" + i["account_id"].encode() + H(i["secret_key_hex"]))
        ak = gh(b"GKX-AK-v1" + k1, 32, skx)
        wk, aseed = kdf(ak, 1, "GKXwrap1", 32), kdf(ak, 2, "GKXauth1", 32)
        ppk, psk = box_kp(H(i["personal_seed_hex"]))
        got = dict(k1_hex=k1.hex(), sk_x_hex=skx.hex(), ak_hex=ak.hex(), wrap_key_hex=wk.hex(), auth_seed_hex=aseed.hex(),
                   auth_pk_hex=ed_pk(aseed).hex(), personal_pk_hex=ppk.hex(), personal_sk_hex=psk.hex())
        for k, x in got.items():
            if x != e[k]:
                fail(f"{v['id']}: {k} 不一致")
        ew = H(e["e_wrap_hex"])
        ad = b"GKX-EWRAP-v1" + i["account_id"].encode()
        if ad.hex() != e["ad_hex"] or aead_open(ew[24:], ad, ew[:24], wk) != psk:
            fail(f"{v['id']}: E_wrap を開けない")
    else:
        ew = H(i["e_wrap_hex"])
        if aead_open(ew[24:], b"GKX-EWRAP-v1" + i["account_id"].encode(), ew[:24], H(i["wrap_key_hex"])) is not None:
            fail(f"{v['id']}: 負例が開いてしまった")

# admin_sign_wrap(E_wrap と AD だけが違う封筒)
AD_ADMIN, AD_EWRAP = b"GKX-ADMINSIGN-v1", b"GKX-EWRAP-v1"
for v in docs["admin_sign_wrap"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "wrap":
        wk = H(i["wrap_key_hex"])
        env = H(e["admin_sign_wrap_hex"])
        ad = AD_ADMIN + i["account_id"].encode()
        seed = H(i["admin_sign_seed_hex"])
        if ad.hex() != e["ad_hex"] or aead_open(env[24:], ad, env[:24], wk) != seed or env[:24].hex() != i["wrap_nonce_hex"]:
            fail(f"{v['id']}: admin_sign_wrap を開けない")
        if ed_pk(seed).hex() != e["admin_sign_pk_hex"]:
            fail(f"{v['id']}: admin_sign_pk")
        ad2 = AD_EWRAP + i["account_id"].encode()
        env2 = H(e["envelope_under_ewrap_ad_hex"])
        if ad2.hex() != e["ewrap_ad_hex"] or env2 == env or aead_open(env2[24:], ad2, env2[:24], wk) != seed or aead_open(env[24:], ad2, env[:24], wk) is not None:
            fail(f"{v['id']}: E_wrap の AD との違い")
    else:
        env = H(i["envelope_hex"])
        ad = (AD_ADMIN if i["open_with_ad"] == "admin_sign" else AD_EWRAP) + i["account_id"].encode()
        if aead_open(env[24:], ad, env[:24], H(i["wrap_key_hex"])) is not None:
            fail(f"{v['id']}: 負例が開いてしまった")

# recovery_wrap(復旧コード RC。付録 A.2a)
AD_RECOVERY = b"GKX-RECOVERY-v1"
RC_ADS = {"recovery": AD_RECOVERY, "ewrap": AD_EWRAP, "admin_sign": AD_ADMIN}


def rc_keys(rc, account_id):
    rcm = gh(b"GKX-RC-v1" + account_id.encode(), 32, rc)
    return rcm, kdf(rcm, 1, "GKXrcwr1", 32), kdf(rcm, 2, "GKXrcau1", 32)


def rcsk_key(k_rc_wrap, sk):
    return gh(b"GKX-RCSK-v1" + sk, 32, k_rc_wrap)


for v in docs["recovery_wrap"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "derive_and_wrap":
        rcm, krc, ka = rc_keys(H(i["recovery_code_hex"]), i["account_id"])
        kw = rcsk_key(krc, H(i["secret_key_hex"]))
        env = H(e["recovery_wrap_hex"])
        ad = AD_RECOVERY + i["account_id"].encode()
        _, psk = box_kp(H(i["personal_seed_hex"]))
        pt = psk + (H(i["admin_sign_seed_hex"]) if "admin_sign_seed_hex" in i else b"")
        got = dict(rc_master_hex=rcm.hex(), k_rc_wrap_hex=krc.hex(), k_rcsk_wrap_hex=kw.hex(), k_rc_auth_seed_hex=ka.hex(), recovery_auth_pk_hex=ed_pk(ka).hex(),
                   personal_pk_hex=box_kp(H(i["personal_seed_hex"]))[0].hex(), plaintext_hex=pt.hex(), ad_hex=ad.hex())
        for k, x in got.items():
            if x != e[k]:
                fail(f"{v['id']}: {k} 不一致")
        if aead_open(env[24:], ad, env[:24], kw) != pt or env[:24].hex() != i["wrap_nonce_hex"] or len(env) != e["recovery_wrap_length"]:
            fail(f"{v['id']}: recovery_wrap を開けない / 長さ")
        if aead_open(env[24:], ad, env[:24], krc) is not None:
            fail(f"{v['id']}: SK を混ぜる前の鍵で開けてしまった")
        if kw == ka or base64.b64encode(env).decode() != e["recovery_wrap_b64"]:
            fail(f"{v['id']}: 鍵の分離 / b64")
    else:
        env = H(i["envelope_hex"])
        if aead_open(env[24:], RC_ADS[i["open_with_ad"]] + i["account_id"].encode(), env[:24], H(i["wrap_key_hex"])) is not None:
            fail(f"{v['id']}: 負例が開いてしまった")

# recover_signature(新しい資格情報を束縛する署名)
for v in docs["recover_signature"]["vectors"]:
    i, e = v["input"], v["expected"]
    c = i["credentials"]
    cc = "\n".join([c["kdf_salt_b64"], f"{c['kdf_params']['alg']}:{c['kdf_params']['opslimit']}:{c['kdf_params']['memlimit']}",
                    c["account_auth_pk_b64"], c["e_wrap_personal_sk_b64"], c["admin_sign_wrap_b64"] or ""])
    sha = hashlib.sha256(cc.encode()).hexdigest()
    msg = f"GKX-RECOVER-v1\n{i['member_id']}\n{i['challenge_b64']}\n{i['device_id']}\n{i['device_sign_pk_b64']}\n{sha}".encode()
    pk = ed_pk(rc_keys(H(i["recovery_code_hex"]), i["member_id"])[2])
    if cc != e["credentials_canonical_utf8"] or sha != e["credentials_sha256_hex"] or msg.hex() != e["message_hex"] or pk.hex() != e["recovery_auth_pk_hex"]:
        fail(f"{v['id']}: recover の署名対象")
    if sign_verify(H(e["signature_hex"]), msg, pk) != e["signature_verifies"]:
        fail(f"{v['id']}: recover 署名検証の結果が期待と違う")
    if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
        fail(f"{v['id']}: signature_b64")

# credentials_change(現在のパスワードを知っている証明。PUT /v1/me/credentials)
for v in docs["credentials_change"]["vectors"]:
    i, e = v["input"], v["expected"]
    c, r = i["credentials"], i["recovery"]
    cc = "\n".join([c["kdf_salt_b64"], f"{c['kdf_params']['alg']}:{c['kdf_params']['opslimit']}:{c['kdf_params']['memlimit']}",
                    c["account_auth_pk_b64"], c["e_wrap_personal_sk_b64"], c["admin_sign_wrap_b64"] or ""]) if c else ""
    rc = (r["recovery_wrap_b64"] + "\n" + r["recovery_auth_pk_b64"]) if r else ""
    ch, rh = hashlib.sha256(cc.encode()).hexdigest(), hashlib.sha256(rc.encode()).hexdigest()
    msg = f"GKX-CREDCHANGE-v1\n{i['member_id']}\n{i['device_id']}\n{ch}\n{rh}".encode()
    pk = ed_pk(H(i["current_auth_seed_hex"]))
    if (cc, ch, rc, rh) != (e["credentials_canonical_utf8"], e["credentials_sha256_hex"], e["recovery_canonical_utf8"], e["recovery_sha256_hex"]) \
            or msg.hex() != e["message_hex"] or pk.hex() != e["current_auth_pk_hex"]:
        fail(f"{v['id']}: credentials_change の署名対象")
    if sign_verify(H(e["signature_hex"]), msg, pk) != e["signature_verifies"]:
        fail(f"{v['id']}: credentials_change 署名検証の結果が期待と違う")
    if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
        fail(f"{v['id']}: signature_b64")
if not any(v["input"]["credentials"] is None for v in docs["credentials_change"]["vectors"] if v["expected"]["signature_verifies"]):
    fail("credentials_change: credentials なしの正例が無い")
if not any(v["input"]["recovery"] is None for v in docs["credentials_change"]["vectors"] if v["expected"]["signature_verifies"]):
    fail("credentials_change: recovery なしの正例が無い")

# auth_challenge(偽ソルトと偽 recovery_wrap)
for v in docs["auth_challenge"]["vectors"]:
    i, e = v["input"], v["expected"]
    mid = i["member_id"].encode()
    salt = gh(b"GKX-FAKESALT-v1" + mid, 16, H(i["server_secret_hex"]))
    if salt.hex() != e["kdf_salt_hex"] or base64.b64encode(salt).decode() != e["kdf_salt_b64"]:
        fail(f"{v['id']}: 偽ソルト")
    n = 104 if hashlib.sha256(mid).digest()[31] & 1 else 72
    fw = (gh(b"GKX-FAKERECOVERY-v1" + mid + b"\x00", 64, H(i["server_secret_hex"])) + gh(b"GKX-FAKERECOVERY-v1" + mid + b"\x01", 64, H(i["server_secret_hex"])))[:n]
    if fw.hex() != e["fake_recovery_wrap_hex"] or base64.b64encode(fw).decode() != e["fake_recovery_wrap_b64"] or len(fw) != e["fake_recovery_wrap_length"]:
        fail(f"{v['id']}: 偽 recovery_wrap")

# item_aead
for v in docs["item_aead"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "encrypt":
        blob = H(e["blob_hex"])
        ad = item_ad(i)
        pt = aead_open(blob[24:], ad, blob[:24], H(i["vault_key_hex"]))
        if ad.hex() != e["ad_hex"] or blob[:24].hex() != i["nonce_hex"] or len(blob) != e["blob_length"]:
            fail(f"{v['id']}: AD / nonce / 長さ")
        if pt is None or pt.hex() != e["padded_plaintext_hex"] or len(pt) % 32 != 0:
            fail(f"{v['id']}: 復号またはパディング長")
        elif unpad(pt, 32) != i["plaintext_utf8"].encode():
            fail(f"{v['id']}: unpad")
    else:
        blob = H(i["blob_hex"])
        if aead_open(blob[24:], item_ad(i), blob[:24], H(i["vault_key_hex"])) is not None:
            fail(f"{v['id']}: 負例が開いてしまった")

# seal
for v in docs["seal"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "seal_open":
        pk, sk = box_kp(H(i["recipient_seed_hex"]))
        s = H(e["sealed_hex"])
        if pk.hex() != e["recipient_pk_hex"] or sk.hex() != e["recipient_sk_hex"] or len(s) != e["sealed_length"]:
            fail(f"{v['id']}: 鍵 / 長さ")
        if seal_open(s, pk, sk) != H(i["message_hex"]):
            fail(f"{v['id']}: crypto_box_seal_open で開けない")
    else:
        if seal_open(H(i["sealed_hex"]), H(i["recipient_pk_hex"]), H(i["recipient_sk_hex"])) is not None:
            fail(f"{v['id']}: 負例が開いてしまった")

# totp: 生成器(Python の hmac)とは別経路 = RFC の表の写しと、openssl の HMAC で再計算
import subprocess  # noqa: E402

RFC6238 = {59: ("94287082", "46119246", "90693936"), 1111111109: ("07081804", "68084774", "25091201"),
           1111111111: ("14050471", "67062674", "99943326"), 1234567890: ("89005924", "91819424", "93441116"),
           2000000000: ("69279037", "90698825", "38618901"), 20000000000: ("65353130", "77737706", "47863826")}
RFC4226 = ["755224", "287082", "359152", "969429", "338314", "254676", "287922", "162583", "399871", "520489"]
seen_rfc = 0
for v in docs["totp"]["vectors"]:
    i, e = v["input"], v["expected"]
    counter = i["unix_time"] // i["period"]
    if counter != e["counter"] or len(e["code"]) != i["digits"]:
        fail(f"{v['id']}: counter / 桁数")
    pad = "=" * (-len(i["secret_base32"]) % 8)
    if base64.b32decode(i["secret_base32"] + pad).hex() != i["secret_hex"]:
        fail(f"{v['id']}: Base32")
    r = subprocess.run(["openssl", "dgst", "-" + i["algorithm"].lower(), "-mac", "HMAC", "-macopt", "hexkey:" + i["secret_hex"], "-binary"],
                       input=counter.to_bytes(8, "big"), capture_output=True, check=True)
    mac = r.stdout
    o = mac[-1] & 0x0F
    code = str((int.from_bytes(mac[o:o + 4], "big") & 0x7FFFFFFF) % 10 ** i["digits"]).zfill(i["digits"])
    if code != e["code"]:
        fail(f"{v['id']}: openssl の HMAC と不一致")
    if v["id"].startswith("rfc6238-"):
        if e["code"] != RFC6238[i["unix_time"]][["SHA1", "SHA256", "SHA512"].index(i["algorithm"])]:
            fail(f"{v['id']}: RFC 6238 の表と不一致")
        seen_rfc += 1
    if v["id"].startswith("rfc4226-"):
        if e["code"] != RFC4226[counter]:
            fail(f"{v['id']}: RFC 4226 の表と不一致")
        seen_rfc += 1
if seen_rfc != 28:
    fail(f"totp: RFC のベクタが {seen_rfc} 件(28 件のはず)")

# passkey: 生成器(スクリプト内の P-256)とは別経路 = openssl で鍵を読み、公開鍵を導き、署名を検証する。
# authenticatorData と CBOR は、組み立てではなく読み解く側から確かめる
import tempfile  # noqa: E402

SPKI_P256 = H("3059301306072a8648ce3d020106082a8648ce3d030107034200")
tmpdir = tempfile.mkdtemp()


def tmpfile(name, data):
    path = os.path.join(tmpdir, name)
    with open(path, "wb") as f:
        f.write(data)
    return path


def openssl_pub_x963(pkcs8):
    """PKCS#8 を openssl に読ませて公開鍵を導く(04 || X || Y)。読めなければ None。"""
    r = subprocess.run(["openssl", "pkey", "-inform", "DER", "-in", tmpfile("k.der", pkcs8), "-pubout", "-outform", "DER"], capture_output=True)
    if r.returncode != 0 or not r.stdout.startswith(SPKI_P256):
        return None
    return r.stdout[len(SPKI_P256):]


def openssl_verify(pub, msg, sig):
    r = subprocess.run(["openssl", "dgst", "-sha256", "-verify", tmpfile("p.der", SPKI_P256 + pub), "-keyform", "DER",
                        "-signature", tmpfile("s.bin", sig)], input=msg, capture_output=True)
    return r.returncode == 0


def cbor_read(buf, pos):
    """必要な型だけの CBOR の読み取り(符号なし・負の整数、バイト列、文字列、マップ)。最短の符号化でなければ例外。"""
    major, info = buf[pos] >> 5, buf[pos] & 0x1F
    pos += 1
    if info < 24:
        n = info
    elif info == 24:
        n = buf[pos]
        pos += 1
        assert n >= 24
    elif info == 25:
        n = int.from_bytes(buf[pos:pos + 2], "big")
        pos += 2
        assert n >= 256
    else:
        raise ValueError("長さの形")
    if major == 0:
        return n, pos
    if major == 1:
        return -1 - n, pos
    if major == 2:
        assert pos + n <= len(buf)
        return bytes(buf[pos:pos + n]), pos + n
    if major == 3:
        assert pos + n <= len(buf)
        return buf[pos:pos + n].decode("ascii"), pos + n
    if major == 5:
        items = []
        for _ in range(n):
            k, pos = cbor_read(buf, pos)
            val, pos = cbor_read(buf, pos)
            items.append((k, val))
        return items, pos
    raise ValueError("型")


def pkcs8_strict_shape(der):
    """全体がちょうど 1 つの SEQUENCE で、版が 0。"""
    if len(der) < 5 or der[0] != 0x30:
        return False
    if der[1] < 0x80:
        n, h = der[1], 2
    elif der[1] == 0x81:
        n, h = der[2], 3
    else:
        return False
    return h + n == len(der) and der[h:h + 3] == b"\x02\x01\x00"


passkey_modes = {}
for v in docs["passkey"]["vectors"]:
    i, e, mode = v["input"], v["expected"], v["mode"]
    passkey_modes[mode] = passkey_modes.get(mode, 0) + 1
    try:
        if mode in ("registration", "assertion"):
            pkcs8 = base64.b64decode(i["private_key_pkcs8_b64"])
            pub = openssl_pub_x963(pkcs8)
            if pub is None or not pkcs8_strict_shape(pkcs8) or pub.hex() != e["public_key_x963_hex"]:
                fail(f"{v['id']}: openssl で導いた公開鍵と不一致")
                continue
            auth = H(e["auth_data_hex"])
            want_flags = 0x5D if mode == "registration" else 0x1D
            if auth[:32] != hashlib.sha256(i["rp_id_utf8"].encode()).digest():
                fail(f"{v['id']}: rpIdHash")
            if auth[32] != want_flags or i["flags_hex"] != "%02x" % want_flags:
                fail(f"{v['id']}: flags")
            if auth[33:37] != b"\x00\x00\x00\x00" or e["sign_count"] != 0:
                fail(f"{v['id']}: 署名の回数が 0 でない")
        if mode == "registration":
            if e["rp_id_hash_hex"] != auth[:32].hex():
                fail(f"{v['id']}: rp_id_hash_hex")
            cred = H(i["credential_id_hex"])
            if auth[37:53].hex() != i["aaguid"].replace("-", "") or i["aaguid"] != "3bb30c03-6f3a-4d46-bea7-a41aa5977f33":
                fail(f"{v['id']}: AAGUID")
            if int.from_bytes(auth[53:55], "big") != len(cred) or auth[55:55 + len(cred)] != cred:
                fail(f"{v['id']}: クレデンシャル ID")
            cose_raw = auth[55 + len(cred):]
            cose, end = cbor_read(cose_raw, 0)
            if end != len(cose_raw) or cose_raw.hex() != e["cose_key_hex"]:
                fail(f"{v['id']}: COSE 公開鍵の後ろに余分 / cose_key_hex と不一致")
            if cose != [(1, 2), (3, -7), (-1, 1), (-2, pub[1:33]), (-3, pub[33:65])]:
                fail(f"{v['id']}: COSE 公開鍵の中身(EC2 / ES256 / P-256 / x / y)")
            att_raw = H(e["attestation_object_hex"])
            att, end = cbor_read(att_raw, 0)
            if end != len(att_raw) or att != [("fmt", "none"), ("attStmt", []), ("authData", auth)]:
                fail(f"{v['id']}: attestationObject")
        elif mode == "assertion":
            if len(auth) != 37:
                fail(f"{v['id']}: 利用の authenticatorData は 37 バイト")
            signed = H(e["signed_data_hex"])
            if signed != auth + H(i["client_data_hash_hex"]):
                fail(f"{v['id']}: 署名対象 = authenticatorData || clientDataHash")
            if not openssl_verify(pub, signed, H(e["signature_der_hex"])):
                fail(f"{v['id']}: openssl で署名を検証できない")
        elif mode == "verify":
            got = openssl_verify(H(i["public_key_x963_hex"]), H(i["signed_data_hex"]), H(i["signature_hex"]))
            if got != e["verifies"]:
                fail(f"{v['id']}: openssl の検証結果 {got}(期待 {e['verifies']})")
        elif mode == "key_rejected":
            # openssl は版 1(RFC 5958 の v2)と末尾の余分を受け入れる。GilKaxa はそれも保存しない(ADR-019 (b))ので、形も確かめる
            key = base64.b64decode(i["private_key_b64"])
            if openssl_pub_x963(key) is not None and pkcs8_strict_shape(key):
                fail(f"{v['id']}: 保存しないはずの鍵が P-256 の PKCS#8 として読めた")
    except (AssertionError, ValueError, IndexError) as ex:
        fail(f"{v['id']}: 読み解けない: {ex!r}")
if passkey_modes != {"registration": 3, "assertion": 2, "verify": 9, "key_rejected": 6}:
    fail(f"passkey: 件数が違う {passkey_modes}")

# ---- 3. 別実装のモデルで再生
for v in docs["version_sequence"]["vectors"]:
    head, seq, hist = {}, 0, {}
    for n, st in enumerate(v["input"]["steps"]):
        it = st["item"]
        exp = st["expected"]
        if st["actor_role"] == "viewer":
            got = {"status": 403, "error_code": "viewer_cannot_write"}
        elif st["op"] == "delete" and it not in head:
            got = {"status": 404, "error_code": "not_found"}
        elif st["base_version"] != head.get(it, 0):
            got = {"status": 409, "error_code": "version_conflict", "latest": hist[it][0]}
        else:
            seq += 1
            head[it] = head.get(it, 0) + 1
            rec = {"version": head[it], "seq": seq, "blob_hex": st["blob_hex"], "deleted": st["op"] == "delete"}
            hist.setdefault(it, []).insert(0, rec)
            got = {"status": 200, "version": head[it], "seq": seq}
        if got != exp:
            fail(f"{v['id']} step {n}: {got} != {exp}")
        if st["op"] == "delete" and st["blob_hex"] != "":
            fail(f"{v['id']} step {n}: tombstone の blob は空")
    if hist != v["expected"]["histories"] or seq != v["expected"]["final_seq"]:
        fail(f"{v['id']}: 最終状態")

for v in docs["rollback_detection"]["vectors"]:
    i = v["input"]
    act = "warn_rollback" if (i["received_version"] < i["known_item_version"] or i["received_seq"] < i["known_cursor"]) else "apply"
    if act != v["expected"]["action"]:
        fail(f"{v['id']}: {act}")

for v in docs["proto_negotiation"]["vectors"]:
    i, e = v["input"], v["expected"]
    h = i["x_gk_proto"]
    if h is None or not h.isdigit():
        got = {"status": 426, "error_code": "invalid_proto", "client_action": None,
               "body_proto": i["server_proto"], "body_min_proto": i["server_min_proto"]}
    else:
        c = int(h)
        if i["server_min_proto"] <= c <= i["server_proto"]:
            got = {"status": 200, "client_action": "ok"}
        else:
            got = {"status": 426, "error_code": "unsupported_proto", "body_proto": i["server_proto"],
                   "body_min_proto": i["server_min_proto"],
                   "client_action": "app_update_required" if c < i["server_min_proto"] else "server_update_required"}
    if got != e:
        fail(f"{v['id']}: {got} != {e}")

# approve_signature(メンバー承認。管理者署名)
for v in docs["approve_signature"]["vectors"]:
    i, e = v["input"], v["expected"]
    msg = b"GKX-APPROVE-v1\n" + i["member_id"].encode() + b"\n" + H(i["personal_pk_hex"])
    pk = ed_pk(H(i["admin_sign_seed_hex"]))
    if msg.hex() != e["message_hex"] or pk.hex() != e["admin_sign_pk_hex"]:
        fail(f"{v['id']}: 承認の署名対象")
    if sign_verify(H(e["signature_hex"]), msg, pk) != e["signature_verifies"]:
        fail(f"{v['id']}: 承認の署名検証の結果が期待と違う")
    if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
        fail(f"{v['id']}: signature_b64")

# restore_declaration(復元の宣言。管理者署名)
_CROCK = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
for v in docs["restore_declaration"]["vectors"]:
    i, e = v["input"], v["expected"]
    msg = "\n".join(["GKX-RESTORE-v1", i["server_id"], i["restore_id"], i["base_restore_id"], str(i["head_seq"]), str(i["declared_at"])]).encode()
    pk = ed_pk(H(i["admin_sign_seed_hex"]))
    if msg.hex() != e["message_hex"] or msg.decode() != e["message_utf8"] or pk.hex() != e["admin_sign_pk_hex"]:
        fail(f"{v['id']}: 宣言の署名対象")
    if sign_verify(H(e["signature_hex"]), msg, pk) != e["signature_verifies"]:
        fail(f"{v['id']}: 宣言の署名検証の結果が期待と違う")
    if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
        fail(f"{v['id']}: signature_b64")
    dg = hashlib.sha256("\n".join(["GKX-RESTORE-CODE-v1", i["server_id"], i["restore_id"], i["base_restore_id"], str(i["head_seq"])]).encode()).digest()[:10]
    bits = "".join(f"{b:08b}" for b in dg)
    code = "".join(_CROCK[int(bits[k:k + 5], 2)] for k in range(0, 80, 5))
    if "-".join([code[0:4], code[4:8], code[8:12], code[12:16]]) != e["confirm_code"]:
        fail(f"{v['id']}: confirm_code")

# restore_acceptance(端末の受け入れ判定。生成器とは別に書いたモデル)
for v in docs["restore_acceptance"]["vectors"]:
    L, Sv, D = v["input"]["local"], v["input"]["server"], v["input"]["declaration"]
    if Sv["restore_id"] == L["restore_id"]:
        got = {"action": "proceed"} if Sv["head_seq"] >= max(L["cursor"], L["restore_head_seq"]) else {"action": "reject", "reason": "head_seq_regress"}
    elif D is None:
        got = {"action": "pending", "reason": "declaration_missing"}
    else:
        checks = [
            ("server_id_mismatch", D["server_id"] == L["server_id"]),
            ("restore_id_mismatch", D["restore_id"] == Sv["restore_id"]),
            ("bad_signature", D["signature_valid"]),
            ("declaration_replayed", D["declared_at"] > L["declared_at_floor"]),
            ("declared_at_in_future", D["declared_at"] - L["now"] <= 86400),
            ("older_than_declared", Sv["head_seq"] >= D["head_seq"]),
        ]
        bad = [name for name, ok in checks if not ok]
        if bad:
            got = {"action": "reject", "reason": bad[0]}
        else:
            cut = D["head_seq"] if D["base_restore_id"] == L["restore_id"] else 0
            got = {"action": "accept", "cut_seq": cut, "new_cursor": L["cursor"] if L["cursor"] < cut else cut,
                   "new_restore_head_seq": D["head_seq"], "new_declared_at_floor": D["declared_at"]}
    if got != v["expected"]:
        fail(f"{v['id']}: {got} != {v['expected']}")

# vault_key_wrap_v2(共有の保管庫の鍵の包み。ADR-020)。生成器(PyNaCl)とは別経路 = libsodium 本体の crypto_box_open_easy
def box_open(ct, nonce, pk, sk):
    if len(ct) < 16:
        return None
    out = B(len(ct) - 16 or 1)
    r = S.crypto_box_open_easy(out, ct, U64(len(ct)), nonce, pk, sk)
    return out.raw[:len(ct) - 16] if r == 0 else None


def vkwrap_open(wrapped, sender_pk, recipient_sk, vault_id, generation):
    pt = box_open(wrapped[24:], wrapped[:24], sender_pk, recipient_sk) if len(wrapped) == 109 else None
    if pt is None:
        return None, "box_open_failed"
    head = b"GKX-VKWRAP-v2" + H(vault_id.replace("-", "")) + generation.to_bytes(8, "big")
    if len(pt) != 69 or not pt.startswith(head):
        return None, "context_mismatch"
    return pt[len(head):], None


for v in docs["vault_key_wrap_v2"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "wrap":
        spk, _ = box_kp(H(i["sender_seed_hex"]))
        rpk, rsk = box_kp(H(i["recipient_seed_hex"]))
        w = H(e["wrapped_vk_hex"])
        vk, why = vkwrap_open(w, spk, rsk, i["vault_id"], i["key_generation"])
        if (spk.hex(), rpk.hex()) != (e["sender_pk_hex"], e["recipient_pk_hex"]) or vk is None or vk.hex() != i["vault_key_hex"]:
            fail(f"{v['id']}: 包みが開かない・鍵が違う({why})")
        if w[:24].hex() != i["nonce_hex"] or len(w) != e["wrapped_length"] or base64.b64encode(w).decode() != e["wrapped_vk_b64"]:
            fail(f"{v['id']}: ノンス・長さ・Base64")
        if H(e["plaintext_hex"]) != b"GKX-VKWRAP-v2" + H(i["vault_id"].replace("-", "")) + i["key_generation"].to_bytes(8, "big") + H(i["vault_key_hex"]):
            fail(f"{v['id']}: 平文の組み立て")
    else:
        _, rsk = box_kp(H(i["recipient_seed_hex"]))
        vk, why = vkwrap_open(H(i["wrapped_vk_hex"]), H(i["sender_pk_hex"]), rsk, i["vault_id"], i["key_generation"])
        if vk is not None or why != e["reason"]:
            fail(f"{v['id']}: 開けてはいけない包みの結果が期待と違う({why})")

# member_roster(名簿。管理者署名。ADR-020)。署名対象を生成器とは別に組み立てる
for v in docs["member_roster"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "sign":
        ms = sorted(i["members"], key=lambda m: m["member_id"])
        if len({m["member_id"] for m in ms}) != len(ms):
            fail(f"{v['id']}: member_id の重複")
        msg = f"GKX-ROSTER-v1\n{i['server_id']}\n{i['version']}\n{len(ms)}"
        for m in ms:
            msg += f"\n{m['member_id']}\n{m['personal_pk_b64']}\n{m['status']}\n" + base64.b64encode(m["display_name"].encode()).decode()
        pk = ed_pk(H(i["admin_sign_seed_hex"]))
        if msg != e["message_utf8"] or msg.encode().hex() != e["message_hex"] or pk.hex() != e["admin_sign_pk_hex"]:
            fail(f"{v['id']}: 署名対象または公開鍵の不一致")
        if sign_verify(H(e["signature_hex"]), msg.encode(), pk) != e["signature_verifies"]:
            fail(f"{v['id']}: 署名検証の結果が期待と違う")
        if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
            fail(f"{v['id']}: signature_b64")
    elif v["mode"] == "wrap_sender":
        # 生成器とは別の書き方: 「使ってよい条件」を 1 つの式で書き、理由は拒否のときだけ求める
        st, same = i["sender_roster_status"], i["accepted_sender_same"]
        past = i["wrap_generation"] < i["vault_generation"]
        ok = st != "absent" and (same is True or (same is None and (
            (st == "active" and i["sender_is_owner"]) or (st == "disabled" and past))))
        if ok:
            got = {"action": "use" if same is True else "accept"}
        else:
            reason = ("sender_not_in_roster" if st == "absent" else "sender_changed" if same is False
                      else "sender_not_owner" if st == "active" else "sender_disabled")
            got = {"action": "reject", "reason": reason}
        if got != e:
            fail(f"{v['id']}: 包みの送り主の判定が期待と違う: {got}")
    else:
        if i["server_id"] != i["pinned_server_id"]:
            got = {"action": "reject", "reason": "server_id_mismatch"}
        elif not i["signature_verifies"]:
            got = {"action": "reject", "reason": "bad_signature"}
        elif i["version"] < i["accepted_version"]:
            got = {"action": "reject", "reason": "roster_rollback"}
        elif i["version"] > i["accepted_version"]:
            got = {"action": "accept"}
        else:
            got = {"action": "unchanged"} if i["same_signature_as_accepted"] else {"action": "reject", "reason": "roster_version_reused"}
        if got != e:
            fail(f"{v['id']}: {got} != {e}")

# key_rotation(鍵の世代。ADR-020 判断 4 / 5)。判定を生成器とは別の書き方でたどり直し、暗号は libsodium で開き直す
for v in docs["key_rotation"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "server_write":
        head, base = i["head_version"], i["base_version"]
        missing = head == 0 and (i["delete"] or base != 0)
        if missing:
            got = {"status": 404, "code": "not_found"}
        elif base != head:
            got = {"status": 409, "code": "version_conflict"}
        elif i["delete"] and i["head_deleted"]:
            got = {"status": 404, "code": "not_found"}
        elif not i["delete"] and i["key_generation"] != i["vault_generation"]:
            got = {"status": 409, "code": "stale_key_generation", "key_generation": i["vault_generation"]}
        elif not i["delete"] and i["resealed"] and not (head > 0 and not i["head_deleted"] and i["head_key_generation"] < i["vault_generation"]):
            got = {"status": 400, "code": "bad_request"}
        else:
            got = {"status": 200, "version": head + 1,
                   "stored_key_generation": i["vault_generation"] if i["delete"] else i["key_generation"],
                   "stored_resealed": (not i["delete"]) and i["resealed"]}
    elif v["mode"] == "device_generation":
        k, n = i["known_generation"], i["incoming_generation"]
        got = {"action": "reject", "reason": "generation_rollback"} if n < k else ({"action": "unchanged"} if n == k else {"action": "accept"})
    elif v["mode"] == "history":
        vs = i["versions"]
        if [x["version"] for x in vs] != list(range(1, len(vs) + 1)) or vs[0]["resealed"]:
            fail(f"{v['id']}: 版の並びが 1 からの連番でない、または最初の版が封じ直し")
        if any(a["key_generation"] > b["key_generation"] for a, b in zip(vs, vs[1:])) or vs[-1]["key_generation"] > i["vault_generation"]:
            fail(f"{v['id']}: 世代が逆行している")
        got = {"head_version": len(vs), "displayed_version": max(x["version"] for x in vs if not x["resealed"]),
               "needs_reseal": vs[-1]["key_generation"] < i["vault_generation"] and not vs[-1]["deleted"]}
    else:
        blob = H(i["blob_hex"])
        pt = aead_open(blob[24:], item_ad(i), blob[:24], H(i["vault_keys_hex"][str(i["open_key_generation"])]))
        got = {"opens": pt is not None}
        if pt is not None:
            got["padded_plaintext_hex"] = pt.hex()
        if (i["sealed_key_generation"] == i["open_key_generation"]) != got["opens"]:
            fail(f"{v['id']}: 世代が同じときだけ開くはず")
        if len({k for k in i["vault_keys_hex"].values()}) != len(i["vault_keys_hex"]):
            fail(f"{v['id']}: 世代ごとの鍵が同じ")
    if got != e:
        fail(f"{v['id']}: {got} != {e}")

# item_retention(版の保持と、封じ直しの版の元の更新者。ADR-020 判断 5 / R-5)。生成器とは別の書き方でたどり直す
for v in docs["item_retention"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "server_purge":
        vs = i["versions"]
        if [x["version"] for x in vs] != sorted({x["version"] for x in vs}) or any(a["created_at"] > b["created_at"] for a, b in zip(vs, vs[1:])):
            fail(f"{v['id']}: 版が昇順でない、または時刻が逆行している")
        top, limit = vs[-1], i["now"] - i["retention_seconds"]
        gone = set()
        for older, newer in zip(vs, vs[1:]):
            if newer["created_at"] >= limit:
                continue
            if older["version"] <= top["version"] - 2 or older["key_generation"] < i["vault_generation"] or top["deleted"]:
                gone.add(older["version"])
        got = {"kept_versions": [x["version"] for x in vs if x["version"] not in gone], "purged_versions": sorted(gone)}
        if top["version"] in gone:
            fail(f"{v['id']}: 現行値が消えている")
    elif v["mode"] == "server_reseal":
        h = i["head"]
        carried = h["resealed"] and None not in (h["original_author_member"], h["original_created_at"])
        got = {"original_author_member": h["original_author_member"] if carried else h["author_member"],
               "original_created_at": h["original_created_at"] if carried else h["created_at"]}
    else:
        vs = i["versions"]
        top = vs[-1]
        for x in vs:
            if ("original_author_member" in x) != ("original_created_at" in x) or ("original_author_member" in x and not x["resealed"]):
                fail(f"{v['id']}: 元の値は封じ直しの版にだけ、2 つそろって入る")
        if top["resealed"] and "original_author_member" in top:
            got = {"author_member": top["original_author_member"], "updated_at": top["original_created_at"]}
        else:
            src = top
            if top["resealed"]:
                src = next((x for x in reversed(vs) if not x["resealed"]), top)
            got = {"author_member": src["author_member"], "updated_at": src["created_at"]}
    if got != e:
        fail(f"{v['id']}: {got} != {e}")

# family_recovery_*(家族リカバリー。ADR-004 改訂)。導出・封筒・包み・署名を libsodium 本体でたどり直す
def fr_keys(rs, account_id):
    rsm = gh(b"GKX-FR-v1" + account_id.encode(), 32, rs)
    return rsm, kdf(rsm, 1, "GKXfrwr1", 32), kdf(rsm, 2, "GKXfrau1", 32)


def x25519(sk, pk):
    out = B(32)
    return out.raw if S.crypto_scalarmult(out, sk, pk) == 0 else None


def xor(a, b):
    return bytes(x ^ y for x, y in zip(a, b))


def uid(u):
    return H(u.replace("-", ""))


FR_ADS = {"family": b"GKX-FAMILY-v1", "recovery": b"GKX-RECOVERY-v1", "ewrap": b"GKX-EWRAP-v1", "admin_sign": b"GKX-ADMINSIGN-v1"}
share_only = 0
for v in docs["family_recovery_wrap"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "derive_and_wrap":
        rsm, kw, ka = fr_keys(H(i["rs_hex"]), i["account_id"])
        ppk, psk = box_kp(H(i["personal_seed_hex"]))
        pt = psk + H(i.get("admin_sign_seed_hex", ""))
        env = H(e["family_wrap_hex"])
        ad = FR_ADS["family"] + i["account_id"].encode()
        if (rsm.hex(), kw.hex(), ka.hex(), ed_pk(ka).hex(), ppk.hex()) != (e["rs_master_hex"], e["k_fr_wrap_hex"], e["k_fr_auth_seed_hex"], e["family_auth_pk_hex"], e["personal_pk_hex"]):
            fail(f"{v['id']}: 鍵の導出")
        if aead_open(env[24:], ad, env[:24], kw) != pt or pt.hex() != e["plaintext_hex"] or ad.hex() != e["ad_hex"]:
            fail(f"{v['id']}: family_wrap が開かない・平文が違う")
        if env[:24].hex() != i["wrap_nonce_hex"] or len(env) != e["family_wrap_length"] or base64.b64encode(env).decode() != e["family_wrap_b64"]:
            fail(f"{v['id']}: ノンス・長さ・Base64")
        if len({kw, ka, rsm, H(i["rs_hex"])}) != 4:
            fail(f"{v['id']}: 鍵が分かれていない")
    else:
        env = H(i["envelope_hex"])
        kw = fr_keys(H(i["rs_candidate_hex"]), i["key_account_id"])[1]
        if aead_open(env[24:], FR_ADS[i["open_with_ad"]] + i["ad_account_id"].encode(), env[:24], kw) is not None:
            fail(f"{v['id']}: 負例が開いてしまった")
        share_only += "share" in v["id"]
if share_only < 2:
    fail("family_recovery_wrap: 片方の断片だけでは開けない負例が足りない")


def fr_box_open(w, n, spk, rsk, head):
    pt = box_open(w[24:], w[:24], spk, rsk) if len(w) == n else None
    if pt is None:
        return None, "box_open_failed"
    return (pt[len(head):], None) if pt.startswith(head) else (None, "context_mismatch")


def fr_srv_open(sealed, epk, esk, member_id, request_id):
    """サーバーの封を libsodium の crypto_box_seal_open で開き、文脈を確かめる。戻り値は (share_srv または None, 理由)。"""
    if len(sealed) != 124:
        return None, "seal_open_failed"
    pt = seal_open(sealed, epk, esk)
    if pt is None:
        return None, "seal_open_failed"
    head = b"GKX-FRSRV-v1" + uid(member_id) + uid(request_id)
    if pt[:len(head)] != head:
        return None, "context_mismatch"
    return pt[len(head):], None


for v in docs["family_recovery_share"]["vectors"]:
    i, e, m = v["input"], v["expected"], v["mode"]
    if m == "split":
        appr = xor(H(i["rs_hex"]), H(i["share_srv_hex"]))
        if appr.hex() != e["share_appr_hex"] or xor(appr, H(i["share_srv_hex"])).hex() != e["combined_hex"] or e["combined_hex"] != i["rs_hex"]:
            fail(f"{v['id']}: XOR の分割・合成")
    elif m == "approver_wrap":
        spk, _ = box_kp(H(i["sender_seed_hex"]))
        rpk, rsk = box_kp(H(i["recipient_seed_hex"]))
        w = H(e["wrapped_hex"])
        head = b"GKX-FRSHARE-v1" + uid(i["member_id"]) + i["config_version"].to_bytes(8, "big")
        got, why = fr_box_open(w, 110, spk, rsk, head)
        if got is None or got.hex() != i["share_appr_hex"] or (spk.hex(), rpk.hex()) != (e["sender_pk_hex"], e["recipient_pk_hex"]):
            fail(f"{v['id']}: 承認者宛ての包みが開かない({why})")
        if w[:24].hex() != i["nonce_hex"] or len(w) != e["wrapped_length"] or base64.b64encode(w).decode() != e["wrapped_b64"] or (head + got).hex() != e["plaintext_hex"]:
            fail(f"{v['id']}: ノンス・長さ・Base64・平文")
    elif m == "approver_wrap_fails":
        head = b"GKX-FRSHARE-v1" + uid(i["member_id"]) + i["config_version"].to_bytes(8, "big")
        got, why = fr_box_open(H(i["wrapped_hex"]), 110, H(i["sender_pk_hex"]), H(i["recipient_sk_hex"]), head)
        if got is not None or why != e["reason"]:
            fail(f"{v['id']}: 開けてはいけない包みの結果が期待と違う({why})")
    elif m == "handoff":
        spk, _ = box_kp(H(i["sender_seed_hex"]))
        epk, esk = box_kp(H(i["ephemeral_seed_hex"]))
        w = H(e["wrapped_hex"])
        head = b"GKX-FRHAND-v1" + uid(i["member_id"]) + uid(i["request_id"])
        got, why = fr_box_open(w, 117, spk, esk, head)
        if got is None or got.hex() != i["share_appr_hex"] or (spk.hex(), epk.hex()) != (e["sender_pk_hex"], e["ephemeral_pk_hex"]):
            fail(f"{v['id']}: 包み直しが開かない({why})")
        if w[:24].hex() != i["nonce_hex"] or len(w) != e["wrapped_length"] or base64.b64encode(w).decode() != e["wrapped_b64"] or (head + got).hex() != e["plaintext_hex"]:
            fail(f"{v['id']}: ノンス・長さ・Base64・平文")
    elif m == "collect_verify":
        checks = [(i["roster_present"], "roster_missing"), (i["roster_signature_verifies"], "roster_bad_signature"),
                  (i["approver_roster_status"] == "active", "approver_not_in_roster"), (i["handoff_opens_with_roster_pk"], "handoff_sender_mismatch"),
                  (i["recovered_pk_matches_roster"], "personal_pk_mismatch"), (not i["is_admin"] or i["admin_sign_pk_matches"] is True, "admin_sign_pk_mismatch")]
        bad = [r for okc, r in checks if not okc]
        got = {"action": "abort", "reason": bad[0]} if bad else {"action": "complete"}
        if got != e:
            fail(f"{v['id']}: 受け取った材料の確かめが期待と違う: {got}")
    elif m == "handoff_fails":
        head = b"GKX-FRHAND-v1" + uid(i["member_id"]) + uid(i["request_id"])
        got, why = fr_box_open(H(i["wrapped_hex"]), 117, H(i["sender_pk_hex"]), H(i["ephemeral_sk_hex"]), head)
        if got is not None or why != e["reason"]:
            fail(f"{v['id']}: 開けてはいけない包み直しの結果が期待と違う({why})")
    elif m == "server_seal":
        epk, esk = box_kp(H(i["ephemeral_seed_hex"]))
        sealed = H(e["sealed_hex"])
        base_pk = B(32)
        S.crypto_scalarmult_base(base_pk, H(i["server_ephemeral_sk_hex"]))
        if fr_srv_open(sealed, epk, esk, i["member_id"], i["request_id"]) != (H(i["share_srv_hex"]), None):
            fail(f"{v['id']}: サーバーの封が crypto_box_seal_open で開かない")
        if seal_open(sealed, epk, esk) != H(e["plaintext_hex"]) or \
                (b"GKX-FRSRV-v1" + uid(i["member_id"]) + uid(i["request_id"]) + H(i["share_srv_hex"])).hex() != e["plaintext_hex"]:
            fail(f"{v['id']}: 平文(接頭辞 ‖ 本人 ‖ 要求 ‖ share_srv)")
        if (epk.hex(), base_pk.raw.hex(), sealed[:32].hex()) != (e["ephemeral_pk_hex"], e["server_ephemeral_pk_hex"], e["server_ephemeral_pk_hex"]):
            fail(f"{v['id']}: 公開鍵")
        if len(sealed) != e["sealed_length"] or base64.b64encode(sealed).decode() != e["sealed_b64"]:
            fail(f"{v['id']}: 長さ・Base64")
    elif m == "server_seal_fails":
        got, why = fr_srv_open(H(i["sealed_hex"]), H(i["ephemeral_pk_hex"]), H(i["ephemeral_sk_hex"]), i["member_id"], i["request_id"])
        if got is not None or why != e["reason"]:
            fail(f"{v['id']}: 開けてはいけない封の結果が期待と違う({why})")
    else:
        epk, esk = box_kp(H(i["ephemeral_seed_hex"]))
        srv, _ = fr_srv_open(H(i["server_share_hex"]), epk, esk, i["member_id"], i["request_id"])
        appr, why = fr_box_open(H(i["handoff_share_hex"]), 117, H(i["approver_pk_hex"]), esk, b"GKX-FRHAND-v1" + uid(i["member_id"]) + uid(i["request_id"]))
        if srv is None or appr is None:
            fail(f"{v['id']}: 断片が開かない({why})")
            continue
        rs = xor(srv, appr)
        env = H(i["family_wrap_hex"])
        ad = FR_ADS["family"] + i["member_id"].encode()
        psk = aead_open(env[24:], ad, env[:24], fr_keys(rs, i["member_id"])[1])
        if (srv.hex(), appr.hex(), rs.hex()) != (e["share_srv_hex"], e["share_appr_hex"], e["rs_hex"]) or psk is None or psk.hex() != e["personal_sk_hex"]:
            fail(f"{v['id']}: 通しの復旧")
        for one in (srv, appr):  # 片方の断片だけでは開けない
            if aead_open(env[24:], ad, env[:24], fr_keys(one, i["member_id"])[1]) is not None:
                fail(f"{v['id']}: 片方の断片だけで開いてしまった")

FP_WORDS = [o + r for o in "b d f g h k l m n p r s t v w z".split() for r in "an el in ob um ar ek il or us ay ow ep ib ot ak".split()]
for v in docs["family_recovery_complete"]["vectors"]:
    i, e = v["input"], v["expected"]
    if v["mode"] == "sign":
        c, r = i["credentials"], i["recovery"]
        p = c["kdf_params"]
        cc = "\n".join([c["kdf_salt_b64"], f"{p['alg']}:{p['opslimit']}:{p['memlimit']}", c["account_auth_pk_b64"], c["e_wrap_personal_sk_b64"], c["admin_sign_wrap_b64"] or ""])
        rc = r["recovery_wrap_b64"] + "\n" + r["recovery_auth_pk_b64"]
        msg = "\n".join(["GKX-FRCOMPLETE-v1", i["member_id"], i["request_id"], i["device_id"], i["device_sign_pk_b64"],
                         hashlib.sha256(cc.encode()).hexdigest(), hashlib.sha256(rc.encode()).hexdigest()])
        pk = ed_pk(fr_keys(H(i["rs_hex"]), i["member_id"])[2])
        if (cc, rc, msg, msg.encode().hex(), pk.hex()) != (e["credentials_canonical_utf8"], e["recovery_canonical_utf8"], e["message_utf8"], e["message_hex"], e["family_auth_pk_hex"]):
            fail(f"{v['id']}: 署名対象または公開鍵の不一致")
        if sign_verify(H(e["signature_hex"]), msg.encode(), pk) != e["signature_verifies"]:
            fail(f"{v['id']}: 署名検証の結果が期待と違う")
        if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
            fail(f"{v['id']}: signature_b64")
    elif v["mode"] in ("config_sign", "undo_sign"):
        if v["mode"] == "config_sign":
            content = "\n".join([i["share_srv_b64"], i["approver_share_b64"], i["family_wrap_b64"], i["family_auth_pk_b64"]])
            csha = hashlib.sha256(content.encode()).hexdigest()
            msg = "\n".join(["GKX-FRCONFIG-v1", i["member_id"], i["device_id"], str(i["version"]), i["approver_member_id"], csha])
            pk = ed_pk(H(i["account_auth_seed_hex"]))
            if csha != e["content_sha256_hex"] or pk.hex() != e["account_auth_pk_hex"]:
                fail(f"{v['id']}: 内容のハッシュまたは公開鍵の不一致")
        else:
            msg = "\n".join(["GKX-FRUNDO-v1", i["member_id"], i["request_id"], i["device_id"]])
            pk = ed_pk(H(i["old_account_auth_seed_hex"]))
            if pk.hex() != e["old_account_auth_pk_hex"]:
                fail(f"{v['id']}: 公開鍵の不一致")
        if (msg, msg.encode().hex()) != (e["message_utf8"], e["message_hex"]):
            fail(f"{v['id']}: 署名対象の不一致")
        if sign_verify(H(e["signature_hex"]), msg.encode(), pk) != e["signature_verifies"]:
            fail(f"{v['id']}: 署名検証の結果が期待と違う")
        if base64.b64encode(H(e["signature_hex"])).decode() != e["signature_b64"]:
            fail(f"{v['id']}: signature_b64")
    else:
        d = hashlib.sha256(f"GKX-FRVERIFY-v1\n{i['server_id']}\n{i['member_id']}\n{i['request_id']}\n".encode() + H(i["ephemeral_pk_hex"])).digest()
        words = [FP_WORDS[b] for b in d[:10]]
        if d.hex() != e["digest_hex"] or words != e["words"] or " ".join(words) != e["display"]:
            fail(f"{v['id']}: 照合の文字列")
if len(set(FP_WORDS)) != 256:
    fail("照合の文字列の単語表が 256 語でない")

for v in docs["family_recovery_state"]["vectors"]:
    i, e = v["input"], v["expected"]
    st, age = i["stored_state"], i["now"] - i["requested_at"]
    eff = st
    if st in ("waiting", "collected"):
        if age >= 172800 + 604800:
            eff = "expired"
        elif st == "waiting" and age >= 172800:
            eff = "ready"
    live = eff in ("waiting", "ready", "collected")
    timed_out = eff == "expired" and st in ("waiting", "collected")   # 時間で失効したが、まだ書き込まれていない
    table = {
        "view": (True, st, None, False),
        "collect": (eff in ("ready", "collected"), "collected", "recovery_not_available", False),
        "complete": (eff in ("ready", "collected"), "completed", "bad_signature", eff in ("ready", "collected")),
        "cancel": (live or eff == "cancelled", "cancelled", "recovery_request_closed", live and st == "collected"),
        "start": (not live and not (timed_out and st == "collected"), "expired" if timed_out else st,
                  "recovery_request_exists" if live else "not_approver", timed_out and st == "collected"),
    }
    ok, nxt, err, removed = table[i["action"]]
    got = {"effective_state": eff, "allowed": ok, "next_state": nxt if (ok or (i["action"] == "start" and timed_out)) else st,
           "config_removed": removed}
    if not ok:
        got["error"] = err
    if got != e:
        fail(f"{v['id']}: {got} != {e}")

print("FAILED" if errors else "ALL OK", len(errors))
sys.exit(1 if errors else 0)
