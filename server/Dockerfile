# 基盤イメージは digest 固定(マルチアーキ index digest。2026-12-19 に docker buildx imagetools inspect golang:1.26.12-bookworm で確認。
# 更新するときは Makefile の GO_IMAGE・tools/check-layers.sh・go.mod の toolchain も同じ版にそろえる)
FROM --platform=$BUILDPLATFORM golang:1.26.12-bookworm@sha256:3b99e9aac875be108f84977411858dff8155b1ee26f154a4c025139f7b3353ff AS build
ARG TARGETOS=linux
ARG TARGETARCH
WORKDIR /src
COPY go.mod go.sum* ./
RUN go mod download
COPY . .
# GKX_BUILD_TAGS は既定で空(配布するイメージ)。結合テスト用のイメージだけ gkxtest を渡す(時計を進める口が付く。T130)。
# 配布するバイナリに口が入っていないことは scripts/check-testhooks.sh が確かめる。
ARG GKX_BUILD_TAGS=""
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH \
    go build -trimpath -ldflags="-s -w" -tags "$GKX_BUILD_TAGS" -o /out/gilkaxad ./cmd/gilkaxad
RUN mkdir -p /out/data

# distroless static(nonroot)は S-6 で使った digest(index)
FROM gcr.io/distroless/static-debian12:nonroot@sha256:afa5c872c891853ca7fcf1f12c3edb23f7eeef36189728842dd51042ff57f7ab
COPY --from=build /out/gilkaxad /gilkaxad
# 名前付きボリュームは初回にこの所有者を引き継ぐ
COPY --from=build --chown=65532:65532 /out/data /data
ENV GILKAXA_DATA_DIR=/data
USER 65532:65532
VOLUME ["/data"]
ENTRYPOINT ["/gilkaxad"]
