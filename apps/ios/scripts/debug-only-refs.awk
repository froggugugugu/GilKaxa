# check-ios-rules.sh の検査 3(L-4)。模擬サーバーへの参照のうち、DEBUG 限定の枝の外にある行を「ファイル:行:本文」で出す。
# POSIX awk の範囲で書く(macOS の BSD awk と Ubuntu の mawk / gawk の両方で動かす)。
#
# 条件コンパイルの扱い(安全側に倒す。迷ったら DEBUG の外 = 検出する):
#   - `#if` の条件が DEBUG 限定とみなせるのは、`||` と `!` を含まず、`&&` で区切った項のどれかが DEBUG のときだけ
#   - DEBUG 限定の枝の `#else` / `#elseif` は Release 側の枝。その中の入れ子は、内側に `#if DEBUG` があっても DEBUG の外として扱う
#   - それ以外の `#if` の `#elseif <条件>` は、その条件で判定し直す(`#else` は DEBUG の外)
#   - コメント(`//` の後ろ、`/* */` の中)は見ない。ファイルが変わったら状態を初期化する
# 状態: st[d] = 1(DEBUG 限定の枝)/ 0(関係のない枝)/ -1(DEBUG 限定の枝の反対側 = Release 側)

function debug_only(cond,    c, n, i, terms) {
  c = cond
  sub(/\/\/.*/, "", c)
  gsub(/[[:space:]()]/, "", c)
  if (c ~ /\|\|/ || c ~ /!/) return 0
  n = split(c, terms, "&&")
  for (i = 1; i <= n; i++) if (terms[i] == "DEBUG") return 1
  return 0
}

function strip_comments(line,    out, p, q) {
  out = ""
  while (length(line) > 0) {
    if (in_block) {
      q = index(line, "*/")
      if (q == 0) return out
      line = substr(line, q + 2); in_block = 0
      continue
    }
    p = index(line, "/*"); q = index(line, "//")
    if (q > 0 && (p == 0 || q < p)) return out substr(line, 1, q - 1)
    if (p == 0) return out line
    out = out substr(line, 1, p - 1); line = substr(line, p + 2); in_block = 1
  }
  return out
}

FNR == 1 { depth = 0; in_block = 0 }

{
  code = strip_comments($0)
  directive = code
  sub(/^[[:space:]]*/, "", directive)
}

directive ~ /^#if([[:space:]]|$)/ {
  cond = directive; sub(/^#if/, "", cond)
  st[++depth] = debug_only(cond)
  next
}
directive ~ /^#elseif([[:space:]]|$)/ {
  if (depth > 0) {
    if (st[depth] == 1 || st[depth] == -1) st[depth] = -1
    else { cond = directive; sub(/^#elseif/, "", cond); st[depth] = debug_only(cond) }
  }
  next
}
directive ~ /^#else([[:space:]]|$)/ {
  if (depth > 0) st[depth] = (st[depth] == 0) ? 0 : -1
  next
}
directive ~ /^#endif/ { if (depth > 0) depth--; next }

code ~ /LoopbackServer|LoopbackHarness|loopback:|DebugLaunch/ {
  dbg = 0
  for (i = 1; i <= depth; i++) {
    if (st[i] == -1) { dbg = 0; break }
    if (st[i] == 1) dbg = 1
  }
  if (!dbg) print FILENAME ":" FNR ":" $0
}
