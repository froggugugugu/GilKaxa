package gkx.domain

import gkx.crypto.Uuid

/**
 * UUID の正規形(小文字の ASCII 16 進、ハイフン位置 8-4-4-4-12、全長 36)かどうか。
 *
 * アイテム・保管庫・アカウントの ID は AEAD の AD に入る(付録 A.3)。大文字や全角英数字を
 * 同じ ID として受けると AD が単射でなくなり、サーバーが古い暗号文を「別のアイテム」として
 * 配れてしまう。受信した ID はこの関数で検査し、正規形でなければ拒否する。
 * 判定の実体は `shared/crypto` の [Uuid.isCanonical](AD の組み立てと同じ規則)。crypto に依存できない層のための口。
 */
fun isCanonicalUuid(s: String): Boolean = Uuid.isCanonical(s)

/**
 * `restore_id` / `server_id` の正規形(小文字の ASCII 16 進 32 文字。UUID ではない)かどうか。
 * 判定の実体は `shared/crypto` の [gkx.crypto.RestoreIds.isCanonical](署名対象の組み立てと同じ規則)。
 */
fun isCanonicalRestoreId(s: String): Boolean = gkx.crypto.RestoreIds.isCanonical(s)
