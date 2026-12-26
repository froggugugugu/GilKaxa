package gkx.sync

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class ProtocolNegotiatorTest {
    private fun vectors() = Json.parse(VectorFiles.protoNegotiation).obj("v")["vectors"].list("vectors").map { it.obj("vec") }

    /** proto_negotiation.json の全ベクタ: サーバーの受理判定(status / error_code)とクライアントの表示判定(client_action)。 */
    @Test
    fun matchesProtoNegotiationVectors() {
        var n = 0
        for (v in vectors()) {
            val i = v["input"].obj("input")
            val e = v["expected"].obj("expected")
            val serverProto = i.long("server_proto").toInt()
            val min = i.long("server_min_proto").toInt()
            val header = i.strOrNull("x_gk_proto")
            val rejection = ProtocolNegotiator.serverRejection(header, serverProto, min)
            assertEquals(e.long("status").toInt(), if (rejection == null) 200 else 426, v.str("id"))
            assertEquals(e.strOrNull("error_code"), rejection, v.str("id"))
            val clientProto = header?.toIntOrNull()
            val action = when (clientProto?.let { ProtocolNegotiator.decide(it, serverProto, min) }) {
                null -> null
                ProtocolNegotiator.Decision.Compatible -> "ok"
                is ProtocolNegotiator.Decision.AppUpdateRequired -> "app_update_required"
                is ProtocolNegotiator.Decision.ServerUpdateRequired -> "server_update_required"
            }
            assertEquals(e.strOrNull("client_action"), action, v.str("id"))
            n++
        }
        assertEquals(10, n)
    }

    @Test
    fun negotiateReadsHello() = runTest {
        suspend fun decision(serverProto: Int, min: Int, client: Int): ProtocolNegotiator.Decision {
            val server = MockServer(serverProto, min)
            val api = ApiClient(server, RecordingSigner("d"), CountingNonces(), gkx.platform.ManualClock(0), proto = client)
            return (ProtocolNegotiator.negotiate(api, client) as ApiResult.Ok).value
        }
        assertEquals(ProtocolNegotiator.Decision.Compatible, decision(1, 1, 1))
        assertIs<ProtocolNegotiator.Decision.ServerUpdateRequired>(decision(1, 1, 2))
        assertIs<ProtocolNegotiator.Decision.AppUpdateRequired>(decision(3, 2, 1))
    }

    @Test
    fun invalidProtoIsNotAnUpdateRequest() {
        assertNull(ProtocolNegotiator.fromError(1, ApiError.ProtoUnsupported("invalid_proto", 1, 1)))
        assertIs<ProtocolNegotiator.Decision.ServerUpdateRequired>(
            ProtocolNegotiator.fromError(2, ApiError.ProtoUnsupported("unsupported_proto", 1, 1)),
        )
    }
}
