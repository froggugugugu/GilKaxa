# 基盤イメージは digest 固定(golang:1.26.11-bookworm は S-5 で記録したマルチアーキ index digest)
FROM --platform=$BUILDPLATFORM golang:1.26.11-bookworm@sha256:ea47ee45f1284d60f9cc09cb2c3bb4f508c256b640bd8bb30342ff13d1adcb52 AS build
ARG TARGETOS=linux
ARG TARGETARCH
WORKDIR /src
COPY go.mod go.sum* ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH \
    go build -trimpath -ldflags="-s -w" -o /out/gilkaxad ./cmd/gilkaxad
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
