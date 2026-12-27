# GilKaxa 開発用 Makefile(ARCH §13.2)
# Go はホストに導入せず Docker の golang イメージで動かす。
# server/go.mod が無い環境では server-* ターゲットは「未実装」を出して非ゼロ終了する(空のまま緑になる誤認を防ぐ)。

# Go ツールチェーンの固定タグ(S-5 で確定。Dockerfile は同じイメージを digest 固定)
GO_IMAGE   ?= golang:1.26.12-bookworm
# govulncheck の版固定(再現性のため @latest を使わない)
GOVULNCHECK_VERSION ?= v1.1.4
# gosec の版固定(Docker Hub に版タグのイメージが無いため、固定した golang イメージで go install する)
GOSEC_VERSION ?= v2.30.0
SERVER_DIR := server
# リポジトリ全体を読み取り専用で /repo に、server/ だけを書き込み可で /repo/server に重ねる。
# テストが ../../../protocol/vectors/ の原本を読むため。go のビルド / モジュールキャッシュはコンテナ内(書込可)に置かれる。
DOCKER_GO  := docker run --rm -v "$(CURDIR)":/repo:ro -v "$(CURDIR)/$(SERVER_DIR)":/repo/$(SERVER_DIR) -w /repo/$(SERVER_DIR) $(GO_IMAGE)
# go test -fuzz は 1 パッケージ・1 ターゲットしか指定できない(上書き: make server-fuzz FUZZ_PKG=... FUZZ_TARGET=...)
FUZZ_PKG    ?= ./internal/auth
FUZZ_TARGET ?= FuzzParseHeaders
FUZZ_TIME   ?= 30s
# server-fuzz-all が順に回す Fuzz ターゲット(パッケージ:ターゲット)。Fuzz を足したらここにも足す
FUZZ_ALL    ?= ./internal/auth:FuzzParseHeaders \
               ./internal/api:FuzzPutItemRequest \
               ./internal/api:FuzzParseRecoverRequest \
               ./internal/api:FuzzParseUpdateCredentials \
               ./internal/api:FuzzRestoreDeclarationBody \
               ./internal/api:FuzzParseCompleteRecovery
FUZZ_ALL_TIME ?= 60s
IMAGE_TAG   ?= gilkaxa-server:dev
IMAGE_OCI   ?= $(SERVER_DIR)/dist/gilkaxa-server-oci.tar

.PHONY: help check-layers shared-check-layers test-tools secrets-scan deps-scan server-test server-vet server-build server-image server-image-load server-up server-fuzz server-fuzz-all

help:
	@echo "検査:   check-layers shared-check-layers test-tools secrets-scan deps-scan"
	@echo "サーバー: server-test server-vet server-build server-image server-image-load server-image-smoke server-up server-fuzz server-fuzz-all"
	@echo "契約:   protocol-validate vectors-gen vectors-check interop-test restore-interop-test family-recovery-interop-test"
	@echo "iOS:    ios-xcframework ios-build ios-test ios-check ios-uitest ios-uitest-server"
	@echo "Mac:    mac-build mac-test mac-bridge-test(署名なし。mac-bridge-test は node も要る)"
	@echo "実機:   ios-devices ios-spike-s3 ios-spike-s2(IOS_DEVICE= IOS_TEAM= STEP=) ios-spike-s4(IOS_DEVICE= COUNT=)"
	@echo "CI:     ci-lock-gradle ci-lock-go"

# --- 依存方向の検査 ---
# check-layers: apps/ から暗号への import + サーバー(Go)の依存方向(Docker の go list -deps)
check-layers:
	@tools/check-layers.sh

# shared-check-layers: shared/*(Kotlin)のモジュール依存・暗号プリミティブの置き場・ユースケース間の import(Gradle)
shared-check-layers:
	./gradlew checkLayers checkLayersSelfTest :shared:crypto:checkNoPrimitivesOutsideCrypto :shared:crypto:checkNoPrimitivesSelfTest :shared:app:checkUseCaseImports

test-tools:
	@tools/tests/check-layers_test.sh
	@tools/tests/check-ios-rules_test.sh
	@tools/tests/check-keychain_test.sh

# secrets-scan: Git の履歴のシークレット検出(gitleaks。偽陽性の場所は .gitleaks.toml)
secrets-scan:
	@tools/secrets-scan.sh

# deps-scan: Gradle のロックファイルと server/go.mod の既知の脆弱性(osv-scanner。除外は理由付きで osv-scanner.toml)
deps-scan:
	@tools/deps-scan.sh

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
	$(DOCKER_GO) sh -c 'go vet ./... && go install golang.org/x/vuln/cmd/govulncheck@$(GOVULNCHECK_VERSION) && govulncheck ./... && go install github.com/securego/gosec/v2/cmd/gosec@$(GOSEC_VERSION) && gosec -quiet ./...'

server-build:
	$(call require_server,server-build)
	@for arch in amd64 arm64; do \
	  $(DOCKER_GO) sh -c "CGO_ENABLED=0 GOOS=linux GOARCH=$$arch go build -buildvcs=false -trimpath -o /repo/$(SERVER_DIR)/dist/gilkaxad-linux-$$arch ./cmd/gilkaxad" || exit 1; \
	done

server-image:
	$(call require_server,server-image)
	# マルチアーキの結果はローカルのイメージストアに載らない(--load は単一アーキのみ)ため、OCI の tar に出力する。
	@mkdir -p $(SERVER_DIR)/dist
	docker buildx build --platform linux/amd64,linux/arm64 --build-arg GKX_BUILD_TAGS= --output type=oci,dest=$(IMAGE_OCI) -t $(IMAGE_TAG) $(SERVER_DIR)

# 単一アーキをローカルに載せる(例: make server-image-load ARCH=amd64)
ARCH ?= arm64
server-image-load:
	$(call require_server,server-image-load)
	docker buildx build --platform linux/$(ARCH) --build-arg GKX_BUILD_TAGS= --load -t $(IMAGE_TAG)-$(ARCH) $(SERVER_DIR)

server-up:
	$(call require_server,server-up)
	docker compose -f $(SERVER_DIR)/compose.yaml up -d

server-fuzz:
	$(call require_server,server-fuzz)
	$(DOCKER_GO) go test -run '^$$' -fuzz '^$(FUZZ_TARGET)$$' -fuzztime $(FUZZ_TIME) $(FUZZ_PKG)

# 全 Fuzz ターゲットを FUZZ_ALL_TIME ずつ順に回す(1 つでもクラッシュすれば止まる)
server-fuzz-all:
	$(call require_server,server-fuzz-all)
	@for e in $(FUZZ_ALL); do \
	  pkg=$${e%%:*}; tgt=$${e##*:}; echo "== fuzz $$pkg $$tgt ($(FUZZ_ALL_TIME))"; \
	  $(DOCKER_GO) go test -run '^$$' -fuzz "^$$tgt\$$" -fuzztime $(FUZZ_ALL_TIME) $$pkg || exit 1; \
	done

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
# xcodebuild へ足す引数(ios-* と mac-* の両方)。XCODE_ARGS=GKX_SKIP_GRADLE=1 で、すでにある XCFramework を使い Gradle を回さない
# (共通部をほかの人が編集している途中に Swift だけを確かめるとき。scripts/build-gkx-framework.sh)。-only-testing もここへ
XCODE_ARGS ?=

.PHONY: ios-xcframework ios-build ios-test ios-check

# shared/app を XCFramework(GkxApp)として書き出す(Debug)。成果物は shared/app/build/XCFrameworks/debug/
ios-xcframework:
	$(IOS_DIR)/scripts/build-gkx-framework.sh Debug

ios-build:
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxa -destination '$(IOS_DEST)' -derivedDataPath '$(IOS_DD)' $(XCODE_ARGS) build

ios-test:
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxa -destination '$(IOS_DEST)' -derivedDataPath '$(IOS_DD)' $(XCODE_ARGS) test

# ハードコード色・URL 手入力欄の検査(apps/ios のソース)+ Keychain の指定の検査(apps/ と shared/。ADR-022)
ios-check:
	@$(IOS_DIR)/scripts/check-ios-rules.sh
	@tools/check-keychain.sh

# --- Mac アプリ(apps/ios の GilKaxaMac ターゲット。ADR-021。arm64・macOS 14 以降) ---
# 署名なしで作る(MAC_SIGN)。署名なしではエンタイトルメント(App Sandbox・App Group・Keychain のグループ)が付かないので、
# Keychain・App Group・Touch ID・自動入力の実際の挙動はここでは確かめられない(署名した版での確認は人間の作業)。
# derivedData は iOS と分ける。xcodebuild は同時に 1 つ(docs/development-patterns.md §8)。
MAC_DEST ?= platform=macOS,arch=arm64
MAC_DD   ?= $(CURDIR)/$(IOS_DIR)/build/DerivedDataMac
MAC_SIGN ?= CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY=

.PHONY: mac-build mac-test mac-bridge-test

mac-build:
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxaMac -destination '$(MAC_DEST)' -derivedDataPath '$(MAC_DD)' $(MAC_SIGN) $(XCODE_ARGS) build

mac-test:
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxaMac -destination '$(MAC_DEST)' -derivedDataPath '$(MAC_DD)' $(MAC_SIGN) $(XCODE_ARGS) test

# 拡張からアプリまでの結合(tools/chrome-bridge-test/README.md)。拡張の service_worker.js(node)→ 実物の中継ヘルパー →
# テストのホストの受け口(モックの生体・合成のデータ)。node が無ければ失敗にする(mac-test の中では Skip)。
mac-bridge-test:
	@command -v node >/dev/null || { echo "mac-bridge-test: node が見つかりません"; exit 1; }
	TEST_RUNNER_GKX_BRIDGE_REQUIRED=1 TEST_RUNNER_GKX_NODE="$$(command -v node)" \
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxaMac -destination '$(MAC_DEST)' -derivedDataPath '$(MAC_DD)' $(MAC_SIGN) $(XCODE_ARGS) \
		-only-testing:GilKaxaMacTests/ChromeBridgeIntegrationTests test

# --- CI(.github/workflows/ci.yml が呼ぶ。ロックファイルの再生成。差分の判定は CI 側の git diff --exit-code) ---
CI_GRADLE_MODULES := crypto domain storage sync app platform testvectors
CI_GO_TIDY ?= $(DOCKER_GO) go mod tidy

.PHONY: ci-lock-gradle ci-lock-go

ci-lock-gradle:
	./gradlew $(foreach m,$(CI_GRADLE_MODULES),:shared:$(m):dependencies) --write-locks -q >/dev/null

ci-lock-go:
	$(call require_server,ci-lock-go)
	$(CI_GO_TIDY)

# --- 相互運用テスト(T39。Kotlin ↔ Go)。Docker が使えない環境(CI の macOS ジョブなど)では理由を出して Skip する ---
# 1. Go が固定鍵で署名を作る(emit)→ 2. Kotlin が検証し、Kotlin の署名を作る → 3. Go が検証する(verify)
# 4. Kotlin のクライアントを Docker 上の実 gilkaxad(一時ポート・一時ボリューム。tailscale なし)に通す。コンテナとボリュームはテストが片付ける
INTEROP_DIR   := $(CURDIR)/shared/sync/build/interop
INTEROP_IMAGE ?= gilkaxa-server:interop
INTEROP_GO    := docker run --rm -v "$(CURDIR)":/repo:ro -v "$(CURDIR)/$(SERVER_DIR)":/repo/$(SERVER_DIR) -v "$(INTEROP_DIR)":/interop -e GKX_INTEROP_DIR=/interop -w /repo/$(SERVER_DIR)
INTEROP_REAL_XML := shared/sync/build/test-results/jvmTest/TEST-gkx.sync.interop.RealServerInteropTest.xml

.PHONY: interop-test

interop-test:
	$(call require_server,interop-test)
	@if ! docker info >/dev/null 2>&1; then echo "interop-test: Docker が使えないので Skip(署名の相互確認も実サーバーとの結合も Docker が要る)"; exit 0; fi; \
	set -e; \
	mkdir -p $(INTEROP_DIR); \
	echo "== 1/4 Go が署名を作る"; \
	$(INTEROP_GO) -e GKX_INTEROP_PHASE=emit $(GO_IMAGE) go test ./internal/auth -run 'TestInteropEmit|TestApproveSignatureVectors' -count=1; \
	echo "== 2/4 サーバーのイメージを作る($(INTEROP_IMAGE))"; \
	docker buildx build --load -t $(INTEROP_IMAGE) $(SERVER_DIR); \
	echo "== 3/4 Kotlin が Go の署名を検証し、Kotlin の署名を作る + 実サーバーとの結合"; \
	GKX_INTEROP_DIR=$(INTEROP_DIR) GKX_INTEROP_IMAGE=$(INTEROP_IMAGE) GKX_INTEROP_NONCE=$$(date +%s) \
	  ./gradlew :shared:sync:jvmTest --tests 'gkx.sync.interop.*'; \
	if grep -q '<skipped' $(INTEROP_REAL_XML) 2>/dev/null; then echo "interop-test: 実サーバーとの結合が Skip された"; exit 1; fi; \
	echo "== 4/4 Go が Kotlin の署名を検証する"; \
	$(INTEROP_GO) -e GKX_INTEROP_PHASE=verify $(GO_IMAGE) go test ./internal/auth -run 'TestInteropVerify' -count=1 -v

# --- サーバー復元後の再同期の結合検証(T77。Kotlin ↔ Docker の実 gilkaxad。tailscale なし) ---
# 導入 → 同期 → バックアップ → さらに編集 → 空のボリュームへ gilkaxad restore → 宣言の前は止まる → 宣言 → 再同期、
# 攻撃 4 通り(偽の署名・宣言の再利用・宣言より古い状態・宣言のない巻き戻し)、家全体の被災(キットで復旧 → 宣言)を通す。
# コンテナ・ボリューム・一時ファイルはテストが片付ける(終わりに残りが無いことも確かめる)。Docker が無ければ理由を出して Skip(exit 0)
RESTORE_INTEROP_XML := shared/sync/build/test-results/jvmTest/TEST-gkx.sync.interop.RestoreInteropTest.xml

.PHONY: restore-interop-test

restore-interop-test:
	$(call require_server,restore-interop-test)
	@if ! docker info >/dev/null 2>&1; then echo "restore-interop-test: Docker が使えないので Skip(実サーバーとの結合は Docker が要る)"; exit 0; fi; \
	set -e; \
	echo "== 1/2 サーバーのイメージを作る($(INTEROP_IMAGE))"; \
	docker buildx build --load -t $(INTEROP_IMAGE) $(SERVER_DIR); \
	echo "== 2/2 復元後の再同期の結合(実 gilkaxad)"; \
	GKX_INTEROP_IMAGE=$(INTEROP_IMAGE) ./gradlew :shared:sync:jvmTest --tests 'gkx.sync.interop.RestoreInteropTest' --rerun-tasks -q || { echo "restore-interop-test: 失敗"; exit 1; }; \
	if [ ! -f $(RESTORE_INTEROP_XML) ] || grep -q '<skipped' $(RESTORE_INTEROP_XML); then echo "restore-interop-test: 結合が Skip された(または結果が無い)"; exit 1; fi; \
	left=$$(docker ps -aq --filter name=gkx-interop | wc -l | tr -d ' '); vols=$$(docker volume ls -q --filter name=gkx-interop | wc -l | tr -d ' '); \
	if [ "$$left" != "0" ] || [ "$$vols" != "0" ]; then echo "restore-interop-test: コンテナ $$left 個・ボリューム $$vols 個が残った"; exit 1; fi; \
	echo "restore-interop-test: OK ($$(grep -o 'tests="[0-9]*"' $(RESTORE_INTEROP_XML) | head -1))"

# --- 家族リカバリーの結合検証(T130。Kotlin ↔ Docker の実 gilkaxad。tailscale なし) ---
# 設定 → 対面の承認 → 48 時間 → 受け取り → 名簿で確かめる → 完了 → 取り消し、停止、無効化された本人の端末からの検知、
# すり替えられた材料の拒否を通す。48 時間は、テスト用ビルド(ビルドタグ gkxtest。配布しない)の「時計を進める口」で進める。
# コンテナ・ボリューム・一時ファイルはテストが片付ける(終わりに残りが無いことも確かめる)。Docker が無ければ理由を出して Skip(exit 0)
FAMILY_INTEROP_IMAGE ?= gilkaxa-server:interop-gkxtest
FAMILY_INTEROP_XML := shared/sync/build/test-results/jvmTest/TEST-gkx.sync.interop.FamilyRecoveryInteropTest.xml

.PHONY: family-recovery-interop-test

family-recovery-interop-test:
	$(call require_server,family-recovery-interop-test)
	@if ! docker info >/dev/null 2>&1; then echo "family-recovery-interop-test: Docker が使えないので Skip(実サーバーとの結合は Docker が要る)"; exit 0; fi; \
	set -e; \
	echo "== 1/2 サーバーのテスト用イメージを作る($(FAMILY_INTEROP_IMAGE)。ビルドタグ gkxtest)"; \
	docker buildx build --load --build-arg GKX_BUILD_TAGS=gkxtest -t $(FAMILY_INTEROP_IMAGE) $(SERVER_DIR); \
	echo "== 2/2 家族リカバリーの結合(実 gilkaxad)"; \
	GKX_FR_INTEROP_IMAGE=$(FAMILY_INTEROP_IMAGE) ./gradlew :shared:sync:jvmTest --tests 'gkx.sync.interop.FamilyRecoveryInteropTest' --rerun-tasks -q || { echo "family-recovery-interop-test: 失敗"; exit 1; }; \
	if [ ! -f $(FAMILY_INTEROP_XML) ] || grep -q '<skipped' $(FAMILY_INTEROP_XML); then echo "family-recovery-interop-test: 結合が Skip された(または結果が無い)"; exit 1; fi; \
	left=$$(docker ps -aq --filter name=gkx-interop | wc -l | tr -d ' '); vols=$$(docker volume ls -q --filter name=gkx-interop | wc -l | tr -d ' '); \
	if [ "$$left" != "0" ] || [ "$$vols" != "0" ]; then echo "family-recovery-interop-test: コンテナ $$left 個・ボリューム $$vols 個が残った"; exit 1; fi; \
	echo "family-recovery-interop-test: OK ($$(grep -o 'tests="[0-9]*"' $(FAMILY_INTEROP_XML) | head -1))"

# --- iOS の XCUITest(T55) ---
# ios-uitest: 通信なし(DEBUG の起動引数 -gkxLoopback 1。プロセス内の模擬サーバーと本物の組み立て)で全シナリオ
#   (導入・解錠と Face ID・アイテムの CRUD・オフライン → 復帰後の同期・管理者による端末の無効化)を通す。make ios-test にも含まれる
# ios-uitest-server: Docker の実 gilkaxad(一時ポート・一時ボリューム。tailscale なし)で導入・CRUD・オフライン → 復帰を通す。
#   Docker が無ければ理由を出して Skip(exit 0)。コンテナとボリュームは終わりに片付け、残っていないことを確かめる
.PHONY: ios-uitest ios-uitest-server

ios-uitest:
	xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxa -destination '$(IOS_DEST)' -derivedDataPath '$(IOS_DD)' $(XCODE_ARGS) test \
	  -only-testing:GilKaxaUITests/LoopbackUITests

ios-uitest-server:
	$(IOS_DIR)/scripts/uitest-server.sh '$(IOS_DEST)' '$(IOS_DD)'

# --- 実機(H4)。スパイク S-2 / S-3 を実機の単体テストとして流す ---
# ios-devices: つながっている実機と UDID を出す(IOS_DEVICE に入れる。一覧には Mac 自身も出る)
# ios-spike-s3: KDF(Argon2id)の実機ベンチ。結果は GKX-S3 の行(docs/spikes/S-3.md に転記する)
# ios-spike-s2: Secure Enclave の包みと Face ID の登録の変更での無効化。STEP=1(作って包む)→ 登録を変える → STEP=2(開けない)→ STEP=3(片付け)
# 署名は自動署名。IOS_TEAM に Apple Developer の Team ID(10 文字)を入れる。xcodebuild の出力の全体は IOS_DEVICE_LOG に残る
IOS_DEVICE ?=
IOS_TEAM   ?=
IOS_DD_DEVICE ?= $(CURDIR)/$(IOS_DIR)/build/DD-DEVICE
IOS_DEVICE_LOG ?= $(CURDIR)/$(IOS_DIR)/build/ios-device-test.log
STEP ?= 1
S2_TESTS := 1:test1_createKeyAndWrap 2:test2_unwrapAfterEnrollmentChange 3:test3_cleanup
define ios_device_test
	@[ -n "$(IOS_DEVICE)" ] || { echo "IOS_DEVICE=<UDID> を指定する(make ios-devices で一覧)"; exit 2; }
	@[ -n "$(IOS_TEAM)" ] || { echo "IOS_TEAM=<Team ID> を指定する(Xcode の Signing & Capabilities の Team)"; exit 2; }
	@[ -n "$(1)" ] || { echo "STEP は 1 / 2 / 3 のどれか"; exit 2; }
	@mkdir -p "$(dir $(IOS_DEVICE_LOG))"
	@set -o pipefail; xcodebuild -project $(IOS_DIR)/GilKaxa.xcodeproj -scheme GilKaxa -destination 'platform=iOS,id=$(IOS_DEVICE)' \
	  -derivedDataPath '$(IOS_DD_DEVICE)' -allowProvisioningUpdates DEVELOPMENT_TEAM=$(IOS_TEAM) test -only-testing:$(1) 2>&1 \
	  | tee "$(IOS_DEVICE_LOG)" | grep -E "GKX-S[23]|^Test Case|error:|\*\* TEST"
endef
.PHONY: ios-devices ios-spike-s2 ios-spike-s3 ios-spike-s4

ios-devices:
	@xcrun xctrace list devices 2>&1 | sed -n '/== Devices ==/,/== Simulators ==/p' | grep -v '=='

ios-spike-s3:
	$(call ios_device_test,GilKaxaTests/S3KdfBenchmarkTests/testKdfTimings)

ios-spike-s2:
	$(call ios_device_test,$(if $(filter $(STEP):%,$(S2_TESTS)),GilKaxaTests/S2SecureEnclaveTests/$(patsubst $(STEP):%,%,$(filter $(STEP):%,$(S2_TESTS)))))

# ios-spike-s4: 実機に入っている Debug ビルドを、S-4 の計測の用意(合成のログインを COUNT 件)で起動する(docs/spikes/S-4.md)。
#   先に Xcode で実機に入れておく(ビルドはしない)。端末はロックを解除しておく。実データと実サーバーには触れない
COUNT ?= 2000
ios-spike-s4:
	@[ -n "$(IOS_DEVICE)" ] || { echo "IOS_DEVICE=<UDID> を指定する(make ios-devices で一覧)"; exit 2; }
	xcrun devicectl device process launch --device '$(IOS_DEVICE)' --terminate-existing app.gilkaxa.ios -gkxSpikeS4 $(COUNT)

# --- イメージの起動の煙テスト(G3) ---
# server-image-smoke: server-image-load(ARCH=amd64|arm64)で載せたイメージを、一時ボリューム・一時ポート(tailscale なし)で起動し、
#   /v1/hello への HTTPS 到達、起動ログの SPKI 指紋と実際の証明書(openssl で計算)の一致を確かめて片付ける。
#   GKX_SMOKE_REQUIRE_NATIVE=1 でホストと同じアーキ(エミュレーションでない)を要求する(CI で使う)。Docker が無ければ Skip(CI=true なら失敗)
.PHONY: server-image-smoke

server-image-smoke: server-image-load
	@tools/server-image-smoke.sh $(ARCH) $(IMAGE_TAG)-$(ARCH)

# --- テスト用の口が配布物に入っていないことの確認(T130) ---
# server-check-testhooks: タグなしのバイナリに「時計を進める口」が無い・タグ gkxtest のバイナリにはある・その口のテストが通る
#   (server/scripts/check-testhooks.sh)。配布するイメージ側の確認は server-image-smoke が行う。
.PHONY: server-check-testhooks

server-check-testhooks:
	$(call require_server,server-check-testhooks)
	$(DOCKER_GO) sh scripts/check-testhooks.sh

# --- Chrome 拡張(apps/extensions/chrome。node と zip だけ。npm の依存なし) ---
EXT_DIR := apps/extensions/chrome

.PHONY: ext-test ext-package

ext-test:
	node --test $(EXT_DIR)/test/*.test.js

# ウェブストアへ上げる zip を $(EXT_DIR)/dist/ に作り、中身の一覧を出す
ext-package:
	@$(EXT_DIR)/scripts/package.sh
