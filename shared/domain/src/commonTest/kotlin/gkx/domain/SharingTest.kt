package gkx.domain

import gkx.crypto.Signer
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 共有の保管庫(ADR-020)の判定のベクタ: `member_roster.json`(`sign` / `acceptance` / `wrap_sender`)と `key_rotation.json`。 */
@OptIn(ExperimentalEncodingApi::class)
class SharingTest {
    private fun members(list: List<J>) = list.map {
        RosterMember(it["member_id"].str, Base64.decode(it["personal_pk_b64"].str), it["display_name"].str, RosterStatus.fromWire(it["status"].str)!!)
    }

    @Test
    fun roster_verifyMatchesVectors() {
        var pos = 0
        var neg = 0
        for (v in vectors(VectorFiles.memberRoster)) {
            if (v["mode"].str != "sign") continue
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val roster = Roster(i["version"].long, members(i["members"].list), e["signature_hex"].bytes)
            val ok = roster.verify(i["server_id"].str, e["admin_sign_pk_hex"].bytes)
            assertEquals(e["signature_verifies"].bool, ok, id)
            if (ok) {
                val kp = Signer.keyPairFromSeed(i["admin_sign_seed_hex"].bytes)
                val signed = Roster.sign(i["server_id"].str, i["version"].long, members(i["members"].list), kp.secretKey)
                assertContentEquals(roster.signature, signed.signature, "$id: 署名")
                assertEquals(signed.members.map { it.memberId }.sorted(), signed.members.map { it.memberId }, "$id: 昇順")
                assertFalse(roster.verify("0".repeat(32), e["admin_sign_pk_hex"].bytes), "$id: 別の server_id")
                pos++
            } else {
                neg++
            }
        }
        assertEquals(5, pos)
        assertEquals(12, neg)
    }

    @Test
    fun roster_malformedIsNotVerifiedAndDoesNotThrow() {
        val pk = ByteArray(32) { 1 }
        val m = "7cc2db1d-c88d-47cf-9e3f-4e73dc9a0572"
        val sid = "7f6da245c43917730cc02eed45b218b2"
        fun r(vararg ms: RosterMember) = Roster(1, ms.toList(), ByteArray(64))
        assertFalse(r().verify(sid, pk))
        assertFalse(r(RosterMember(m, pk, "a", RosterStatus.ACTIVE), RosterMember(m, pk, "a", RosterStatus.ACTIVE)).verify(sid, pk))
        assertFalse(r(RosterMember("x", pk, "a", RosterStatus.ACTIVE)).verify(sid, pk))
        assertFalse(r(RosterMember(m, ByteArray(3), "a", RosterStatus.ACTIVE)).verify(sid, pk))
        assertFalse(r(RosterMember(m, pk, "a", RosterStatus.ACTIVE)).verify("not-a-server-id", pk))
        assertNull(RosterStatus.fromWire("pending"))
    }

    @Test
    fun roster_acceptanceVectors() {
        val counts = HashMap<String, Int>()
        for (v in vectors(VectorFiles.memberRoster)) {
            if (v["mode"].str != "acceptance") continue
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val got = RosterAcceptance.decide(
                i["pinned_server_id"].str, i["server_id"].str, i["version"].long, i["accepted_version"].long,
                i["signature_verifies"].bool, i["same_signature_as_accepted"].bool,
            )
            val action = e["action"].str
            counts[action] = (counts[action] ?: 0) + 1
            when (action) {
                "accept" -> assertEquals(RosterDecision.Accept, got, id)
                "unchanged" -> assertEquals(RosterDecision.Unchanged, got, id)
                "reject" -> {
                    assertIs<RosterDecision.Reject>(got, id)
                    assertEquals(e["reason"].str, got.reason.wire, id)
                }
                else -> error("未知の action")
            }
        }
        assertEquals(mapOf("accept" to 3, "unchanged" to 1, "reject" to 5), counts)
    }

    @Test
    fun wrapSenderVectors() {
        val counts = HashMap<String, Int>()
        for (v in vectors(VectorFiles.memberRoster)) {
            if (v["mode"].str != "wrap_sender") continue
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val status = i["sender_roster_status"].str.let { if (it == "absent") null else RosterStatus.fromWire(it)!! }
            val accepted = i["accepted_sender_same"].raw.let { if (it is JsonBool) it.value else null }
            val got = WrapSenderRule.decide(i["wrap_generation"].long, i["vault_generation"].long, status, i["sender_is_owner"].bool, accepted)
            val action = e["action"].str
            counts[action] = (counts[action] ?: 0) + 1
            when (action) {
                "accept" -> assertEquals(WrapSenderDecision.Accept, got, id)
                "use" -> assertEquals(WrapSenderDecision.Use, got, id)
                "reject" -> {
                    assertIs<WrapSenderDecision.Reject>(got, id)
                    assertEquals(e["reason"].str, got.reason.wire, id)
                }
                else -> error("未知の action")
            }
        }
        assertEquals(mapOf("accept" to 4, "use" to 4, "reject" to 8), counts)
    }

    @Test
    fun keyRotation_deviceGenerationAndHistoryAndServerWrite() {
        val modes = HashMap<String, Int>()
        for (v in vectors(VectorFiles.keyRotation)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val mode = v["mode"].str
            modes[mode] = (modes[mode] ?: 0) + 1
            when (mode) {
                "device_generation" -> {
                    val got = KeyGenerationRule.decide(i["known_generation"].long, i["incoming_generation"].long)
                    when (e["action"].str) {
                        "accept" -> assertEquals(GenerationDecision.Accept, got, id)
                        "unchanged" -> assertEquals(GenerationDecision.Unchanged, got, id)
                        "reject" -> {
                            assertEquals(GenerationDecision.Reject, got, id)
                            assertEquals(e["reason"].str, GenerationDecision.Reject.REASON, id)
                        }
                        else -> error("未知の action")
                    }
                }
                "history" -> {
                    val versions = i["versions"].list.map { VersionGeneration(it["version"].long, it["key_generation"].long, it["resealed"].bool, it["deleted"].bool) }
                    val expected = ResealSummary(e["head_version"].long, e["displayed_version"].long, e["needs_reseal"].bool)
                    assertEquals(expected, ResealHistory.summarize(i["vault_generation"].long, versions), id)
                    assertEquals(expected, ResealHistory.summarize(i["vault_generation"].long, versions.reversed()), "$id: 順不同")
                }
                "server_write" -> {
                    val got = ServerWriteRule.decide(
                        i["head_version"].long, i["head_deleted"].bool, i["head_key_generation"].long, i["base_version"].long,
                        i["vault_generation"].long, i["key_generation"].long, i["resealed"].bool, i["delete"].bool,
                    )
                    val status = e["status"].long.toInt()
                    when (got) {
                        is ServerWriteOutcome.Ok -> {
                            assertEquals(200, status, id)
                            assertEquals(ServerWriteOutcome.Ok(e["version"].long, e["stored_key_generation"].long, e["stored_resealed"].bool), got, id)
                        }
                        ServerWriteOutcome.NotFound -> assertEquals(404 to "not_found", status to e["code"].str, id)
                        ServerWriteOutcome.VersionConflict -> assertEquals(409 to "version_conflict", status to e["code"].str, id)
                        is ServerWriteOutcome.StaleKeyGeneration -> {
                            assertEquals(409 to "stale_key_generation", status to e["code"].str, id)
                            assertEquals(e["key_generation"].long, got.keyGeneration, id)
                        }
                        ServerWriteOutcome.BadRequest -> assertEquals(400 to "bad_request", status to e["code"].str, id)
                    }
                }
                "open" -> {
                    val vk = VaultKey(i["vault_keys_hex"][i["open_key_generation"].long.toString()].bytes)
                    val plain = KeyHierarchy().openItemBytes(vk, i["vault_id"].str, i["item_id"].str, i["version"].long, i["schema_ver"].long.toInt(), i["blob_hex"].bytes)
                    assertEquals(e["opens"].bool, plain != null, id)
                }
                else -> error("未知の mode $mode")
            }
        }
        assertEquals(mapOf("server_write" to 20, "device_generation" to 6, "history" to 8, "open" to 5), modes)
        assertNull(ResealHistory.summarize(1, emptyList()))
    }

    @Test
    fun keyHierarchy_wrapV2MatchesVectorsAndChecksContext() {
        var wraps = 0
        var fails = 0
        for (v in vectors(VectorFiles.vaultKeyWrapV2)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            when (v["mode"].str) {
                "wrap" -> {
                    val senderKp = gkx.crypto.SealedBox.keyPairFromSeed(i["sender_seed_hex"].bytes)
                    val recipientKp = gkx.crypto.SealedBox.keyPairFromSeed(i["recipient_seed_hex"].bytes)
                    val keys = KeyHierarchy(FixedRandom(i["nonce_hex"].bytes))
                    val wrapped = keys.wrapVaultKeyV2(
                        VaultKey(i["vault_key_hex"].bytes), i["vault_id"].str, i["key_generation"].long, recipientKp.publicKey,
                        PersonalKeys(senderKp.publicKey, senderKp.secretKey),
                    )
                    assertEquals(e["wrapped_vk_hex"].str, wrapped.hex(), id)
                    assertEquals(VAULT_KEY_WRAP_V2_SIZE, wrapped.size)
                    val opened = keys.openVaultKeyV2(wrapped, i["vault_id"].str, i["key_generation"].long, senderKp.publicKey, PersonalKeys(recipientKp.publicKey, recipientKp.secretKey))
                    assertIs<VaultKeyV2Open.Opened>(opened, id)
                    assertEquals(i["vault_key_hex"].str, opened.key.bytes.hex(), id)
                    wraps++
                }
                "open_fails" -> {
                    val recipientKp = gkx.crypto.SealedBox.keyPairFromSeed(i["recipient_seed_hex"].bytes)
                    val got = KeyHierarchy().openVaultKeyV2(
                        i["wrapped_vk_hex"].bytes, i["vault_id"].str, i["key_generation"].long, i["sender_pk_hex"].bytes,
                        PersonalKeys(recipientKp.publicKey, recipientKp.secretKey),
                    )
                    when (e["reason"].str) {
                        "box_open_failed" -> assertEquals(VaultKeyV2Open.BoxOpenFailed, got, id)
                        "context_mismatch" -> assertEquals(VaultKeyV2Open.ContextMismatch, got, id)
                        else -> error("未知の reason")
                    }
                    fails++
                }
            }
        }
        assertEquals(4, wraps)
        assertEquals(10, fails)
        assertTrue(VAULT_KEY_WRAP_V2_SIZE == 109)
    }

    /** `item_retention.json`: 封じ直しの版の元の更新者と日時(端末の表示と、サーバーが持たせる値)。削除の判定(`server_purge`)はサーバーだけが行う。 */
    @Test
    fun itemRetention_displayAndServerResealMatchVectors() {
        fun authorship(v: J) = VersionAuthorship(
            v["author_member"].str, v["created_at"].long, v["resealed"].bool,
            (v["original_author_member"].raw as? JsonString)?.value, (v["original_created_at"].raw as? JsonNumber)?.raw?.toLong(),
        )
        val modes = HashMap<String, Int>()
        for (v in vectors(VectorFiles.itemRetention)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val mode = v["mode"].str
            modes[mode] = (modes[mode] ?: 0) + 1
            when (mode) {
                "display" -> assertEquals(
                    UpdatedBy(e["author_member"].str, e["updated_at"].long), ResealAuthorship.displayed(i["versions"].list.map(::authorship)), id,
                )
                "server_reseal" -> assertEquals(
                    UpdatedBy(e["original_author_member"].str, e["original_created_at"].long), ResealAuthorship.originalFor(authorship(i["head"])), id,
                )
                "server_purge" -> Unit
                else -> error("未知の mode: $mode")
            }
        }
        assertTrue((modes["display"] ?: 0) >= 7 && (modes["server_reseal"] ?: 0) >= 3, modes.toString())
        assertNull(ResealAuthorship.displayed(emptyList()))
    }
}
