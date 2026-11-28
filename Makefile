# GilKaxa 開発用 Makefile(ARCH §13.2)
# Go はホストに導入せず Docker の golang イメージで動かす。
# server/go.mod が無い環境では server-* ターゲットは「未実装」を出して非ゼロ終了する(空のまま緑になる誤認を防ぐ)。

# Go ツールチェーンの固定タグ(S-5 で確定。Dockerfile は同じイメージを digest 固定)
GO_IMAGE   ?= golang:1.26.11-bookworm
# govulncheck の版固定(再現性のため @latest を使わない)
GOVULNCHECK_VERSION ?= v1.1.4
SERVER_DIR := server
# リポジトリ全体を読み取り専用で /repo に、server/ だけを書き込み可で /repo/server に重ねる。
# テストが ../../../protocol/vectors/ の原本を読むため。go のビルド / モジュールキャッシュはコンテナ内(書込可)に置かれる。
DOCKER_GO  := docker run --rm -v "$(CURDIR)":/repo:ro -v "$(CURDIR)/$(SERVER_DIR)":/repo/$(SERVER_DIR) -w /repo/$(SERVER_DIR) $(GO_IMAGE)
# go test -fuzz は 1 パッケージ・1 ターゲットしか指定できない(上書き: make server-fuzz FUZZ_PKG=... FUZZ_TARGET=...)
FUZZ_PKG    ?= ./internal/auth
FUZZ_TARGET ?= FuzzParseHeaders
FUZZ_TIME   ?= 30s

.PHONY: help check-layers shared-check-layers test-tools server-test server-vet server-build server-image server-up server-fuzz

help:
	@echo "ターゲット: check-layers shared-check-layers test-tools server-test server-vet server-build server-image server-up server-fuzz"

# --- 依存方向の検査 ---
# check-layers: apps/ から暗号への import + サーバー(Go)の依存方向(Docker の go list -deps)
check-layers:
	@tools/check-layers.sh

# shared-check-layers: shared/*(Kotlin)のモジュール依存・暗号プリミティブの置き場・ユースケース間の import(Gradle)
shared-check-layers:
	./gradlew checkLayers checkLayersSelfTest :shared:crypto:checkNoPrimitivesOutsideCrypto :shared:crypto:checkNoPrimitivesSelfTest :shared:app:checkUseCaseImports

test-tools:
	@tools/tests/check-layers_test.sh

# --- サーバー(server/go.mod が前提) ---
define require_server
	@if [ ! -f $(SERVER_DIR)/go.mod ]; then \
	  echo "未実装: $(1) ($(SERVER_DIR)/go.mod がまだありません)" >&2; exit 1; \
	fi
endef

server-test:
	$(call require_server,server-test)
	$(DOCKER_GO) go test ./...

server-vet:
	$(call require_server,server-vet)
	$(DOCKER_GO) sh -c 'go vet ./... && go install golang.org/x/vuln/cmd/govulncheck@$(GOVULNCHECK_VERSION) && govulncheck ./...'

server-build:
	$(call require_server,server-build)
	@for arch in amd64 arm64; do \
	  $(DOCKER_GO) sh -c "CGO_ENABLED=0 GOOS=linux GOARCH=$$arch go build -trimpath -o /repo/$(SERVER_DIR)/dist/gilkaxad-linux-$$arch ./cmd/gilkaxad" || exit 1; \
	done

server-image:
	$(call require_server,server-image)
	docker buildx build --platform linux/amd64,linux/arm64 -t gilkaxa-server:dev $(SERVER_DIR)

server-up:
	$(call require_server,server-up)
	docker compose -f $(SERVER_DIR)/compose.yaml up -d

server-fuzz:
	$(call require_server,server-fuzz)
	$(DOCKER_GO) go test -run '^$$' -fuzz '^$(FUZZ_TARGET)$$' -fuzztime $(FUZZ_TIME) $(FUZZ_PKG)

# --- protocol/(HTTP 契約とテストベクタ。Docker のみで動く。イメージのタグは固定) ---
OPENAPI_IMAGE ?= openapitools/openapi-generator-cli:v7.12.0
PY_IMAGE      ?= python:3.13.1-slim-bookworm

.PHONY: protocol-validate vectors-gen vectors-check

protocol-validate:
	docker run --rm -v "$(CURDIR)/protocol":/p:ro $(OPENAPI_IMAGE) validate -i /p/openapi.yaml

# 固定シードでベクタを再生成する(PyNaCl 1.5.0 = libsodium)。2 回実行して git diff が空なら再現性あり
vectors-gen:
	docker run --rm --user "$$(id -u):$$(id -g)" -e HOME=/tmp -e PIP_DISABLE_PIP_VERSION_CHECK=1 -e PYTHONDONTWRITEBYTECODE=1 \
	  -v "$(CURDIR)/protocol/vectors":/v $(PY_IMAGE) \
	  sh -c 'pip install -q --target /tmp/l pynacl==1.5.0 >/dev/null && PYTHONPATH=/tmp/l python /v/generate.py /v'

# 再生成の一致 + JSON Schema 検証 + 別経路の libsodium での再検証(ベクタは読み取り専用でマウント)
vectors-check:
	docker run --rm -v "$(CURDIR)/protocol/vectors":/v:ro $(PY_IMAGE) sh /v/check.sh

# --- iOS アプリ(apps/ios。Xcode と iOS シミュレータが前提。KMP の XCFramework は Xcode のビルド中に Gradle が作る) ---
IOS_DIR   := apps/ios
IOS_DEST  ?= platform=iOS Simulator,name=iPhone 17
IOS_DD    ?= $(CURDIR)/$(IOS_DIR)/build/DerivedData

.PHONY: ios-xcframework ios-build ios-test ios-check

# shared/app を XCFramework(GkxApp)として書き出す(Debug)。成果物は shared/app/build/XCFrameworks/debug/
ios-xcframework:
	$(IOS_DIR)/scripts/build-gkx-framework.sh Debug

ios-build:
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxa -destination '$(IOS_DEST)' -derivedDataPath '$(IOS_DD)' build

ios-test:
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxa -destination '$(IOS_DEST)' -derivedDataPath '$(IOS_DD)' test

# ハードコード色・URL 手入力欄の検査(apps/ios のソース)
ios-check:
	@$(IOS_DIR)/scripts/check-ios-rules.sh
