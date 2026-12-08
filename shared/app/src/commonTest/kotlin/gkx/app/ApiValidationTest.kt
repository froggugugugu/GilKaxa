package gkx.app

import gkx.app.admin.AdminApi
import gkx.app.device.RandomNonceSource
import gkx.app.onboarding.OnboardingApi
import gkx.app.onboarding.OnboardingError
import gkx.app.onboarding.toOnboarding
import gkx.app.vault.CountingNonces
import gkx.app.vault.FakeSigner
import gkx.app.vault.runSync
import gkx.platform.ManualClock
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.HttpResponseData
import gkx.sync.SignedCaller
import gkx.sync.Transport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 導入・管理の API クライアントも、同期と同じ共通部品(`SignedCaller` / `Json`)で応答を検証する(MUST-7 / 段 2-6)。 */
class ApiValidationTest {
    private val member = "00000000-0000-4000-9000-0000000000aa"
    private val device = "00000000-0000-4000-9000-0000000000dd"
    private val clock = ManualClock(1_800_000_000_000)

    private fun fixed(status: Int, body: String) = Transport { HttpResponseData(status, emptyMap(), body.encodeToByteArray()) }
    private fun admin(t: Transport) = AdminApi(t, FakeSigner(device), CountingNonces(), clock)
    private fun onboarding(t: Transport) = OnboardingApi(t, RandomNonceSource(), clock)

    private fun statusBody(memberId: String = member, deviceId: String = device, deviceMember: String = member, role: String = "member") =
        """{"server_id":"s","server_version":"1","members":[{"id":"$memberId","display_name":"a","role":"$role","personal_pk":"${"A".repeat(43)}=","approval_sig":null,"status":"active","created_at":1}],""" +
            """"devices":[{"id":"$deviceId","member_id":"$deviceMember","name":"d","status":"active","last_seen":null}],"last_backup":null,"last_recovery":null}"""

    @Test
    fun adminApiRejectsNonCanonicalIds() = runSync<Unit> {
        assertIs<ApiResult.Ok<*>>(admin(fixed(200, statusBody())).status())
        for (body in listOf(
            statusBody(memberId = member.uppercase()),
            statusBody(deviceId = "dev-1"),
            statusBody(deviceMember = member.replace('-', ' ')),
            statusBody(role = "superuser"),
        )) {
            assertIs<ApiError.MalformedResponse>((admin(fixed(200, body)).status() as ApiResult.Failure).error, body)
        }
    }

    @Test
    fun onboardingApiRejectsNonCanonicalIds() = runSync<Unit> {
        fun me(id: String, role: String = "member") =
            """{"member":{"id":"$id","display_name":"x","role":"$role","personal_pk":"pk","status":"active"},"e_wrap_personal_sk":"AAAA","admin_sign_wrap":null,""" +
                """"kdf_salt":"AAAAAAAAAAAAAAAAAAAAAA==","kdf_params":{"alg":"${gkx.crypto.KdfParams.WIRE_ALG}","opslimit":3,"memlimit":268435456}}"""
        assertIs<ApiResult.Ok<*>>(onboarding(fixed(200, me(member))).me(FakeSigner(device)))
        assertIs<ApiError.MalformedResponse>((onboarding(fixed(200, me(member.uppercase()))).me(FakeSigner(device)) as ApiResult.Failure).error)
        assertIs<ApiError.MalformedResponse>((onboarding(fixed(200, me(member, role = "owner"))).me(FakeSigner(device)) as ApiResult.Failure).error)
        // 重複キーは厳格な JSON パーサが拒否する(以前の導入用パーサは後勝ちで受けていた)
        val dup = me(member).replace("\"e_wrap_personal_sk\":\"AAAA\"", "\"e_wrap_personal_sk\":\"AAAA\",\"e_wrap_personal_sk\":\"BBBB\"")
        assertIs<ApiError.MalformedResponse>((onboarding(fixed(200, dup)).me(FakeSigner(device)) as ApiResult.Failure).error)
    }

    @Test
    fun networkFailureNeverCarriesUrlOrInviteToken() = runSync<Unit> {
        val token = "dGVzdC1pbnZpdGUtdG9rZW4tU0VDUkVU"
        // Ktor などの通信例外は文面に URL を含むことがある。招待トークンはパスに入る
        val boom = Transport { req -> throw RuntimeException("Failed to connect to https://gk.example${req.pathAndQuery}") }
        val r = onboarding(boom).hello()
        val viaToken = onboarding(Transport { throw RuntimeException("timeout: /v1/invites/$token/redeem") }).challenge(member)
        for (res in listOf(r, viaToken, admin(boom).status())) {
            val e = (res as ApiResult.Failure).error
            assertEquals(ApiError.Network(SignedCaller.NETWORK_ERROR), e)
            assertTrue(token !in e.toString() && "gk.example" !in e.toString())
            val mapped = e.toOnboarding(CLIENT_PROTO)
            assertEquals(OnboardingError.Network(SignedCaller.NETWORK_ERROR), mapped, "UI に渡るエラーにも URL・トークンが出ない")
        }
    }
}
