import Foundation

/// 生体認証の呼び名とアイコン(iOS は Face ID、Mac は Touch ID。ADR-022 (c))。画面の文言はここから作る。
enum BiometryWording {
    #if os(macOS)
    static let name = "Touch ID"
    static let symbol = "touchid"
    /// OS の確認の画面に出る理由。macOS は「"GilKaxa"が〜しようとしています。」の「〜」に入るので、言い切らない形にする。
    static let unlockReason = "保管庫を解錠"
    #else
    static let name = "Face ID"
    static let symbol = "faceid"
    static let unlockReason = "保管庫を解錠します"
    #endif
}
