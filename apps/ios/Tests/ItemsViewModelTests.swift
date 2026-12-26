import GkxApp
import XCTest
@testable import GilKaxa

@MainActor
final class SpyCopier: SecretCopying {
    var copied: [(String, Bool)] = []
    func copy(_ value: String, isSecret: Bool) { copied.append((value, isSecret)) }
}

@MainActor
final class ItemsViewModelTests: XCTestCase {
    private func gateway() -> InMemoryItemsGateway {
        let g = InMemoryItemsGateway(memberId: "me")
        g.seed(.login(name: "GitHub", username: "taro", password: "pw-1", url: "https://github.com"))
        g.seed(.login(name: "銀行", username: "hanako", password: "pw-2", url: "https://bank.example.jp"))
        g.seed(.secureNote(name: "Wi-Fi", body: "secret body"))
        return g
    }

    /// 保存していない変更の有無(閉じるときの破棄の確認に使う)。読み込んだ内容に戻せば変更なし。
    func testHasChangesTracksUnsavedEdits() throws {
        let g = InMemoryItemsGateway(memberId: "me")
        let new = ItemEditViewModel(itemId: nil, gateway: g)
        XCTAssertFalse(new.hasChanges, "開いた直後の新規は変更なし")
        new.draft.name = "A"
        XCTAssertTrue(new.hasChanges)

        new.draft = .login(name: "A", username: "u", password: "p")
        XCTAssertTrue(new.save())
        let id = try XCTUnwrap(g.list().first?.itemId)
        let edit = ItemEditViewModel(itemId: id, gateway: g)
        edit.load()
        XCTAssertFalse(edit.hasChanges, "読み込んだ直後は変更なし")
        edit.draft.username = "u2"
        XCTAssertTrue(edit.hasChanges)
        edit.draft.username = "u"
        XCTAssertFalse(edit.hasChanges, "元に戻せば変更なし")
    }

    // 作成・閲覧・編集・削除
    func testCreateViewEditDelete() throws {
        let g = InMemoryItemsGateway(memberId: "me")
        let edit = ItemEditViewModel(itemId: nil, gateway: g)
        edit.draft = .login(name: "A", username: "u", password: "p")
        XCTAssertTrue(edit.save())
        let list = ItemListViewModel(gateway: g); list.reload()
        XCTAssertEqual(list.items.map(\.name), ["A"])
        let id = list.items[0].itemId

        let note = ItemEditViewModel(itemId: nil, gateway: g)
        note.draft = .secureNote(name: "N", body: "b")
        XCTAssertTrue(note.save())

        let e2 = ItemEditViewModel(itemId: id, gateway: g); e2.load()
        XCTAssertEqual(e2.draft.username, "u")
        e2.draft.name = "A2"
        XCTAssertTrue(e2.save())
        let detail = ItemDetailViewModel(itemId: id, gateway: g, copier: SpyCopier()); detail.reload()
        XCTAssertEqual(detail.detail?.summary.name, "A2")
        XCTAssertEqual(g.history(itemId: id).count, 2)

        XCTAssertTrue(detail.delete())
        list.reload()
        XCTAssertEqual(list.items.map(\.name), ["N"])
    }

    func testValidationErrorsShown() {
        let g = InMemoryItemsGateway()
        let edit = ItemEditViewModel(itemId: nil, gateway: g)
        edit.draft = .login(name: "  ", username: "", password: String(repeating: "x", count: 4097))
        XCTAssertFalse(edit.save())
        // 規則と説明は Kotlin(ItemSchema.validate)が正
        XCTAssertEqual(edit.errors.map(\.field), [.name, .password])
        XCTAssertEqual(edit.errors.map(\.message), ["名前が空", "パスワードが長すぎる(最大 4096)"])
        XCTAssertTrue(g.list().isEmpty)
    }

    func testReadOnlyShowsFailure() {
        let g = InMemoryItemsGateway(); g.canWrite = false
        let edit = ItemEditViewModel(itemId: nil, gateway: g)
        edit.draft = .secureNote(name: "x", body: "")
        XCTAssertFalse(edit.save())
        XCTAssertEqual(edit.failure, ItemsGatewayError.readOnly.message)
    }

    // 検索: タイトル・URL・ユーザー名
    func testSearchByTitleUrlUsername() {
        let list = ItemListViewModel(gateway: gateway()); list.reload()
        list.query = "git"; XCTAssertEqual(list.filtered.map(\.name), ["GitHub"])
        list.query = "BANK.example"; XCTAssertEqual(list.filtered.map(\.name), ["銀行"])
        list.query = "hanako"; XCTAssertEqual(list.filtered.map(\.name), ["銀行"])
        list.query = "wi-fi"; XCTAssertEqual(list.filtered.map(\.name), ["Wi-Fi"])
        list.query = "taro github"; XCTAssertEqual(list.filtered.map(\.name), ["GitHub"])
        list.query = "pw-1"; XCTAssertTrue(list.filtered.isEmpty, "パスワードは検索の対象にしない")
        list.query = ""; XCTAssertEqual(list.filtered.count, 3)
    }

    // 誰がいつ更新したか(FR-006)
    func testUpdatedBy() {
        let g = InMemoryItemsGateway(memberId: "me")
        let mine = g.seed(.secureNote(name: "a", body: ""), author: "me", updatedAt: Date(timeIntervalSince1970: 1_700_000_000))
        let theirs = g.seed(.secureNote(name: "b", body: ""), author: "member-abcdef123456", updatedAt: Date(timeIntervalSince1970: 1_700_000_000), pending: true)
        let d1 = ItemDetailViewModel(itemId: mine, gateway: g, copier: SpyCopier()); d1.reload()
        XCTAssertTrue(d1.updatedByText!.hasPrefix("あなたが "))
        XCTAssertTrue(d1.updatedByText!.contains("2023"))
        let d2 = ItemDetailViewModel(itemId: theirs, gateway: g, copier: SpyCopier()); d2.reload()
        XCTAssertTrue(d2.updatedByText!.hasPrefix("メンバー member-a"))
        XCTAssertTrue(d2.updatedByText!.hasSuffix("(未送信)"))
    }

    // ワンタイムコード: 詳細はコードを出し、設定の文字列は項目に出さない。コピーは秘密として扱う
    func testTotpCodeIsShownAndCopiedAsSecret() {
        let g = InMemoryItemsGateway(memberId: "me"); let spy = SpyCopier()
        var d = ItemDraft.login(name: "GitHub", username: "taro", password: "pw")
        d.totp = "gezd gnbv gy3t qojq gezd gnbv gy3t qojq" // RFC 6238 付録 B の秘密(設定キーだけの入力)
        XCTAssertTrue(d.validate().isEmpty)
        let id = g.seed(d)
        let m = ItemDetailViewModel(itemId: id, gateway: g, copier: spy); m.reload()
        let at59 = Date(timeIntervalSince1970: 59)
        XCTAssertEqual(m.totpCode(at: at59), TotpCodeModel(code: "287082", secondsRemaining: 1, periodSeconds: 30))
        XCTAssertEqual(m.totpCode(at: at59)?.displayText, "287 082")
        XCTAssertNotEqual(m.totpCode(at: Date(timeIntervalSince1970: 60))?.code, "287082", "次の周期で変わる")
        XCTAssertFalse(m.fields.contains { $0.field == .totp }, "設定の文字列は項目に出さない")
        m.toggleReveal()
        XCTAssertFalse(m.fields.contains { $0.field == .totp })
        m.copyTotp(at: at59)
        XCTAssertEqual(spy.copied.last?.0, "287082")
        XCTAssertEqual(spy.copied.last?.1, true)
        XCTAssertTrue(m.copiedTotp)
        m.copy(m.fields.first { $0.field == .username }!)
        XCTAssertFalse(m.copiedTotp)

        // 設定が無いログイン・読めない設定
        let plain = ItemDetailViewModel(itemId: g.seed(.login(name: "x", username: "u", password: "p")), gateway: g, copier: spy); plain.reload()
        XCTAssertNil(plain.totpCode(at: at59))
        var bad = ItemDraft.login(name: "x", username: "u", password: "p"); bad.totp = "!!"
        XCTAssertEqual(bad.validate().map(\.field), [.totp])
        XCTAssertNil(bad.totpCode(at: at59))
    }

    // 編集してもワンタイムコードの設定は残る(Kotlin との往復)
    func testTotpSurvivesKotlinRoundTrip() {
        var d = ItemDraft.login(name: "n", username: "u", password: "p")
        d.totp = "otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        XCTAssertEqual(ItemDraft(kotlin: d.kotlinForm), d)
    }

    // カード: 保存値(数字だけ)と表示値(下 4 桁・区切り)は別。入力の誤りは警告だけ
    func testCreditCardDisplayAndWarning() {
        let g = InMemoryItemsGateway(memberId: "me")
        let edit = ItemEditViewModel(itemId: nil, gateway: g)
        edit.draft = .creditCard(name: "メイン", number: "4111 1111 1111 1111", expiry: "07/31", holder: "TARO", code: "123")
        XCTAssertFalse(edit.draft.cardNumberLooksMistyped)
        XCTAssertTrue(edit.save())
        let item = g.list().first { $0.name == "メイン" }!
        XCTAssertEqual(item.kind, .creditCard)
        let m = ItemDetailViewModel(itemId: item.itemId, gateway: g, copier: SpyCopier()); m.reload()
        XCTAssertEqual(m.fields.map(\.field), [.number, .expiry, .holder, .code])
        XCTAssertEqual(m.fields.first { $0.field == .number }?.displayText, "•••• 1111")
        XCTAssertEqual(m.fields.first { $0.field == .expiry }?.displayText, "07/31")
        XCTAssertEqual(m.fields.first { $0.field == .code }?.displayText, ItemDisplayFormatter.mask)
        m.toggleReveal()
        XCTAssertEqual(m.fields.first { $0.field == .number }?.displayText, "4111 1111 1111 1111")
        XCTAssertEqual(m.fields.first { $0.field == .code }?.displayText, "123")

        var typo = ItemDraft.creditCard(name: "c", number: "4111 1111 1111 1112")
        XCTAssertTrue(typo.cardNumberLooksMistyped)
        XCTAssertTrue(typo.validate().isEmpty, "警告だけで保存は止めない")
        typo.cardNumber = "4111-xxxx"; typo.cardExpiry = "13/31"; typo.cardCode = "12"
        XCTAssertEqual(typo.validate().map(\.field), [.number, .expiry, .code])
        XCTAssertFalse(ItemDraft.login(name: "n", username: "u", password: "p").cardNumberLooksMistyped)
    }

    // Kotlin の実物の保管庫を通すと、カード番号は数字だけの保存値で返る
    func testCreditCardSurvivesKotlinRoundTrip() {
        let d = ItemDraft.creditCard(name: "c", number: "4111111111111111", expiry: "2031-07", holder: "TARO", code: "123", notes: "m")
        XCTAssertEqual(ItemDraft(kotlin: d.kotlinForm), d)
    }

    // 伏せ字とコピー
    func testSecretsMaskedByDefaultAndCopy() {
        let g = gateway(); let spy = SpyCopier()
        let id = g.list().first { $0.name == "GitHub" }!.itemId
        let m = ItemDetailViewModel(itemId: id, gateway: g, copier: spy); m.reload()
        XCTAssertEqual(m.fields.first { $0.field == .password }?.displayText, ItemDisplayFormatter.mask)
        XCTAssertEqual(m.fields.first { $0.field == .username }?.displayText, "taro")
        m.toggleReveal()
        XCTAssertEqual(m.fields.first { $0.field == .password }?.displayText, "pw-1")
        m.toggleReveal()
        m.copy(m.fields.first { $0.field == .password }!)
        XCTAssertEqual(spy.copied.first?.0, "pw-1")
        XCTAssertEqual(spy.copied.first?.1, true)
    }

    // 履歴から取り出す(FR-008)
    func testRestoreFromHistory() throws {
        let g = InMemoryItemsGateway()
        let id = g.seed(.login(name: "x", username: "u", password: "old"))
        try g.update(itemId: id, .login(name: "x", username: "u", password: "new"))
        let m = ItemDetailViewModel(itemId: id, gateway: g, copier: SpyCopier()); m.reload(); m.loadHistory()
        XCTAssertEqual(m.history.map(\.version), [2, 1])
        XCTAssertTrue(m.restore(m.history[1]))
        XCTAssertEqual(g.detail(itemId: id)?.draft?.password, "old")
        XCTAssertEqual(g.history(itemId: id).count, 3)
    }

    // バッジ: 送信待ち・整合性・復元の印
    func testBadgesAndRestoreBanner() {
        let g = InMemoryItemsGateway()
        let id = g.seed(.secureNote(name: "x", body: ""), pending: true)
        g.integrityWarnings = [id]
        g.restoreMarks[id] = [PreRestoreVersionModel(orphanId: 5, version: ItemVersionModel(version: 3, draft: .secureNote(name: "x", body: "old"), deleted: false, authorMember: "me", updatedAt: Date(), isPending: false, issue: nil), marked: true)]
        let l = ItemListViewModel(gateway: g); l.reload()
        XCTAssertTrue(l.items[0].isPending && l.items[0].integrityWarning && l.items[0].restoreMarked)
        XCTAssertEqual(l.restoreMarkedCount, 1)
    }

    // 復元の印の解消
    func testResolveRestoreMarks() {
        let g = InMemoryItemsGateway()
        let a = g.seed(.secureNote(name: "a", body: "now"))
        let b = g.seed(.secureNote(name: "b", body: "now"))
        for id in [a, b] {
            g.restoreMarks[id] = [PreRestoreVersionModel(orphanId: id == a ? 1 : 2, version: ItemVersionModel(version: 9, draft: .secureNote(name: "x", body: "before"), deleted: false, authorMember: "me", updatedAt: Date(), isPending: false, issue: nil), marked: true)]
        }
        let m = RestoreResolveViewModel(gateway: g); m.reload()
        XCTAssertEqual(m.items.count, 2)
        m.keepCurrent(itemId: a)
        XCTAssertEqual(m.items.map(\.itemId), [b])
        m.restore(orphanId: 2)
        XCTAssertTrue(m.items.isEmpty)
        XCTAssertEqual(g.detail(itemId: b)?.draft?.body, "before")
    }

    // 送れなかった変更の再送・破棄 / 同期状態
    func testRejectedRetryDiscardAndStatusFollowing() async {
        let g = InMemoryItemsGateway()
        g.rejected = [RejectedChangeModel(id: 1, kind: .put, itemId: "i", reason: "viewer_cannot_write", attempts: 1, createdAt: Date()),
                      RejectedChangeModel(id: 2, kind: .delete, itemId: "j", reason: "not_found", attempts: 2, createdAt: Date())]
        let src = ManualSyncSource(.idle(lastSyncedAt: Date()))
        let m = SyncStatusViewModel(source: src, gateway: g)
        m.start()
        XCTAssertEqual(m.rejected.count, 2)
        m.retry(m.rejected[0]); m.discard(m.rejected[0])
        XCTAssertEqual(g.retried, [1]); XCTAssertEqual(g.discarded, [2])
        XCTAssertTrue(m.rejected.isEmpty)
        src.emit(.offline(reason: "x"))
        XCTAssertEqual(m.state, .offline(reason: "x"))
        XCTAssertTrue(m.presentation.barText.contains("オフラインでも使えます"))
        await m.syncNow()
        XCTAssertEqual(src.syncNowCount, 1)
        m.stop()
        XCTAssertEqual(src.observerCount, 0)
    }

    func testListReloadsOnSyncChange() {
        let g = InMemoryItemsGateway(); let src = ManualSyncSource()
        let l = ItemListViewModel(gateway: g, source: src); l.start()
        XCTAssertTrue(l.items.isEmpty)
        g.seed(.secureNote(name: "new", body: ""))
        src.emit(.syncing)
        XCTAssertEqual(l.items.count, 1)
        l.stop()
    }

    // MARK: 自動入力で保存したパスキーの知らせ(T119)

    func testPasskeyImportNoticeFollowsTheGatewayAndHidesWhileSearching() {
        let g = gateway(); let src = ManualSyncSource()
        let l = ItemListViewModel(gateway: g, source: src); l.start()
        XCTAssertNil(l.passkeyImportNotice, "知らせることが無ければ出さない")
        XCTAssertNil(l.visiblePasskeyImportNotice)

        // 取り込み(解錠の直後・前面への復帰)の結果は、同期の状態が変わったときの読み直しで拾う
        g.passkeyNotice = .leftover(count: 2)
        src.emit(.syncing)
        XCTAssertEqual(l.visiblePasskeyImportNotice, .leftover(count: 2))
        l.query = "銀行"
        XCTAssertNil(l.visiblePasskeyImportNotice, "検索中は隠す")
        XCTAssertEqual(l.passkeyImportNotice, .leftover(count: 2), "消えたわけではない")
        l.query = ""
        g.passkeyNotice = .notImportedYet
        l.reload()
        XCTAssertEqual(l.visiblePasskeyImportNotice, .notImportedYet)
        g.passkeyNotice = nil
        src.emit(.idle(lastSyncedAt: Date()))
        XCTAssertNil(l.visiblePasskeyImportNotice, "取り込めたら消える")
        l.stop()
        XCTAssertNil(ItemListViewModel(gateway: UnavailableItemsGateway()).passkeyImportNotice)
    }

    func testPasskeyImportNoticeIsBuiltFromTheCountAndTheFailure() {
        XCTAssertNil(PasskeyImportNotice.from(remaining: 0, failed: false))
        XCTAssertEqual(PasskeyImportNotice.from(remaining: 3, failed: false), .leftover(count: 3))
        XCTAssertEqual(PasskeyImportNotice.from(remaining: 0, failed: true), .notImportedYet)
        XCTAssertEqual(PasskeyImportNotice.from(remaining: 1, failed: true), .leftover(count: 1), "残った件数を優先する")
        XCTAssertEqual(
            PasskeyImportNotice.leftover(count: 3).message,
            "自動入力で保存したパスキーのうち、3 件を保管庫に入れられませんでした。サイトでパスキーを登録し直してください。"
        )
        XCTAssertEqual(
            PasskeyImportNotice.notImportedYet.message,
            "自動入力で保存したパスキーを、まだ保管庫に入れられていません。同期が終わってから、もう一度 GilKaxa を開いてください。"
        )
    }

    // MARK: パスワード変更を促す一覧(FR-011)

    func testPasswordReviewEntryCountsLoginsAndHidesWhenNoneOrSearching() {
        let empty = ItemListViewModel(gateway: InMemoryItemsGateway()); empty.reload()
        XCTAssertEqual(empty.passwordReviewCount, 0)
        XCTAssertFalse(empty.showsPasswordReviewEntry, "該当が無いときは入口を出さない")

        let onlyNote = InMemoryItemsGateway(); onlyNote.seed(.secureNote(name: "Wi-Fi", body: "x"))
        let n = ItemListViewModel(gateway: onlyNote); n.reload()
        XCTAssertFalse(n.showsPasswordReviewEntry, "セキュアメモは数えない")

        let l = ItemListViewModel(gateway: gateway()); l.reload()
        XCTAssertEqual(l.passwordReviewCount, 2)
        XCTAssertTrue(l.showsPasswordReviewEntry)
        l.query = "銀行"
        XCTAssertFalse(l.showsPasswordReviewEntry, "検索中は入口を隠す")
        l.query = "  "
        XCTAssertTrue(l.showsPasswordReviewEntry)
    }

    func testPasswordReviewListsLoginsWithoutPasswordsAndFollowsChanges() throws {
        let g = gateway()
        let m = PasswordReviewViewModel(gateway: g)
        m.reload()
        XCTAssertEqual(m.items.map(\.name), ["GitHub", "銀行"])
        XCTAssertEqual(m.items.map(\.username), ["taro", "hanako"])
        XCTAssertEqual(m.items.first?.url, "https://github.com")
        XCTAssertFalse(String(describing: m.items).contains("pw-1"), "パスワードは含めない")
        // 各行の itemId で詳細が開ける
        XCTAssertEqual(g.detail(itemId: m.items[1].itemId)?.draft?.name, "銀行")
        // 削除したアイテムは読み直しで消える
        try g.delete(itemId: m.items[0].itemId)
        m.reload()
        XCTAssertEqual(m.items.map(\.name), ["銀行"])
        XCTAssertTrue(UnavailableItemsGateway().passwordChangeReview().isEmpty, "解錠中でなければ空")
    }

    // MARK: Kotlin の型からの変換(ItemView / RejectedChange など)

    func testKotlinMapping() {
        let v = ItemView(vaultId: "v", itemId: "i", version: 2, content: nil, failure: ItemReadFailure.authenticationFailed,
                         deleted: false, authorMember: "m", updatedAt: 1_700_000_000, isPending: true, integrityWarning: true, restoreMarked: true, resealed: false)
        let s = KotlinItemsGateway.summary(from: v, form: nil)
        XCTAssertEqual(s.issue, .authenticationFailed)
        XCTAssertTrue(s.isPending && s.integrityWarning && s.restoreMarked)
        XCTAssertEqual(s.updatedAt, Date(timeIntervalSince1970: 1_700_000_000))
        XCTAssertEqual(s.authorMember, "m")
        let r = RejectedChange(id: 7, kind: SyncPendingKind.delete_, vaultId: "v", itemId: "i", baseVersion: 1, reason: "not_member", attempts: 3, createdAt: 10)
        let rm = KotlinItemsGateway.rejected(from: r)
        XCTAssertEqual(rm.kind, .delete); XCTAssertEqual(rm.id, 7); XCTAssertEqual(rm.reason, "not_member")
        let p = PreRestoreVersion(orphanId: 4, view: v, marked: true)
        XCTAssertEqual(KotlinItemsGateway.preRestore(from: p, form: nil).orphanId, 4)
        // 内容は ItemForm から(ユーザー名と URL は検索用に一覧の行へ載る)
        let withForm = KotlinItemsGateway.summary(from: v, form: ItemForm.companion.login(name: "銀行", username: "hanako", password: "p", url: "https://bank.example", notes: ""))
        XCTAssertEqual(withForm.name, "銀行"); XCTAssertEqual(withForm.username, "hanako"); XCTAssertEqual(withForm.url, "https://bank.example")
        XCTAssertEqual(KotlinItemsGateway.issue(ItemReadFailure.noVaultKey), .noVaultKey)
        let review = KotlinItemsGateway.review(from: ReviewLogin(itemId: "i", name: "銀行", username: "hanako", url: nil))
        XCTAssertEqual(review, PasswordReviewModel(itemId: "i", name: "銀行", username: "hanako", url: nil))
        // 画面の名前は Kotlin が正(管理者の案内もこの名前で指す)
        XCTAssertEqual(PasswordReviewText.title, "パスワード変更を促す一覧")
        XCTAssertTrue(RevocationNotices.shared.passwordChangePrompt(memberDisplayName: "子").contains("「\(PasswordReviewText.title)」"))
    }
}
