FROM golang:1.26.11-bookworm AS build
WORKDIR /src
COPY hello/go.mod ./
COPY hello/main.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/hello .
RUN mkdir -p /out/data

FROM gcr.io/distroless/static-debian12:nonroot@sha256:afa5c872c891853ca7fcf1f12c3edb23f7eeef36189728842dd51042ff57f7ab
COPY --from=build /out/hello /hello
# 名前付きボリュームは初回にこの所有者を引き継ぐ
COPY --from=build --chown=65532:65532 /out/data /data
ENV DATA_DIR=/data
USER 65532:65532
VOLUME ["/data"]
ENTRYPOINT ["/hello"]
