package gkx.sync

/**
 * 規約バージョンの確認(FR-013、付録 B.2。正は `protocol/vectors/proto_negotiation.json`)。
 * 受理範囲は `[min_proto, proto]`。外れたら同期せず更新を促す。
 */
object ProtocolNegotiator {
    sealed interface Decision {
        data object Compatible : Decision

        /** 自分が古すぎる(自分 < min_proto)。「アプリの更新が必要」。 */
        data class AppUpdateRequired(val serverProto: Int, val minProto: Int) : Decision

        /** 自分が新しすぎる(自分 > proto)。「サーバーの更新が必要」。 */
        data class ServerUpdateRequired(val serverProto: Int, val minProto: Int) : Decision
    }

    fun decide(clientProto: Int, serverProto: Int, serverMinProto: Int): Decision = when {
        clientProto < serverMinProto -> Decision.AppUpdateRequired(serverProto, serverMinProto)
        clientProto > serverProto -> Decision.ServerUpdateRequired(serverProto, serverMinProto)
        else -> Decision.Compatible
    }

    /** `GET /v1/hello` で確認する。通信失敗・応答不正は [ApiError] を返す。 */
    suspend fun negotiate(api: ApiClient, clientProto: Int = CLIENT_PROTO): ApiResult<Decision> =
        when (val r = api.hello()) {
            is ApiResult.Ok -> ApiResult.Ok(decide(clientProto, r.value.proto, r.value.minProto))
            is ApiResult.Failure -> r
        }

    /** 426 を [Decision] に直す(`invalid_proto` は null: 自分の実装の不具合で、更新では直らない)。 */
    fun fromError(clientProto: Int, e: ApiError.ProtoUnsupported): Decision? =
        if (e.code == "unsupported_proto") decide(clientProto, e.serverProto, e.minProto) else null

    /** サーバー側の受理判定の参照実装(模擬サーバーとベクタ検証用)。200 なら null、拒否なら 426 の `error.code`。 */
    fun serverRejection(header: String?, serverProto: Int, serverMinProto: Int): String? {
        val v = header?.trim()?.toIntOrNull() ?: return "invalid_proto"
        return if (v in serverMinProto..serverProto) null else "unsupported_proto"
    }
}
