cert_testvector.pem はテスト専用の使い捨て自己署名証明書(公開してよい。対応する秘密鍵は破棄済みで、どこにも存在しない)。
SPKI 指紋の期待値は openssl で独立に算出した:
  openssl x509 -in cert_testvector.pem -pubkey -noout | openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | base64
