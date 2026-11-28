# コントリビューションガイド(最小)

- コミットメッセージは Conventional Commits(`feat:` / `fix:` / `docs:` / `refactor:` / `test:` / `chore:` など)。形式は `<type>: <日本語の簡潔な説明>`。詳細は `.agents/rules/git-conventions.md`。
- `git commit --no-verify` は禁止。フックが失敗したら無効化せず原因を直す。`--force` 付きの push は原則禁止。
- 依存方向の検査を通すこと: `make check-layers`(検査スクリプト自体のテストは `make test-tools`)。UI(`apps/**`)から暗号コア(`sodium` / `shared.crypto`)を直接 import しない。
- `.env` や秘密鍵(`*.pem` など)はコミットしない。
- ライセンスは MIT。
