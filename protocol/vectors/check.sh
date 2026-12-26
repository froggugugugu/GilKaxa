#!/bin/sh
# コンテナ内で実行する(Makefile の vectors-check から呼ぶ)。/v = protocol/vectors(読み取り専用)
# 1. 生成を 2 回行い、コミット済みのベクタ・2 回の出力が一致すること(再現性)
# 2. schema 検証と、別経路の libsodium による再検証
set -eu
export PIP_DISABLE_PIP_VERSION_CHECK=1 PYTHONDONTWRITEBYTECODE=1
pip install -q --root-user-action=ignore --target /tmp/l pynacl==1.5.0 jsonschema==4.23.0 >/dev/null
apt-get update -qq >/dev/null && apt-get install -y -qq --no-install-recommends libsodium23 >/dev/null
export PYTHONPATH=/tmp/l
python /v/generate.py /tmp/out1
python /v/generate.py /tmp/out2
diff -r /tmp/out1 /tmp/out2 && echo "再生成: 2 回の出力が一致"
for f in /tmp/out1/*.json; do
  diff -q "$f" "/v/$(basename "$f")" >/dev/null || { echo "コミット済みと生成結果が違う: $(basename "$f")"; exit 1; }
done
[ "$(ls /tmp/out1 | wc -l)" = "$(ls /v/*.json | wc -l)" ] || { echo "ファイル数が違う"; exit 1; }
echo "コミット済みのベクタ = 生成結果"
python /v/check.py /v
