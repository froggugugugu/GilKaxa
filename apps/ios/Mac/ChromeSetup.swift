import Foundation

// Chrome へのホストの登録(ADR-025 (b))。利用者が選んだ Chrome のフォルダに、ホストのマニフェスト
//(中継ヘルパーの絶対パスと、呼んでよい拡張 1 つ)を書く・消す。利用者の操作なしに書かない。ほかのブラウザへは書かない。
// 拡張 ID はビルド設定 `GKX_CHROME_EXTENSION_ID` の 1 か所(同梱のヘルパーの Info.plist から読む = ヘルパーが確かめる値と必ず同じ)。

enum ChromeHostError: Error, Equatable {
    /// 拡張 ID が決まっていない・ヘルパーが同梱されていない・署名なしのビルド。
    case unavailable
    /// 選ばれたのが Chrome のフォルダではない。
    case notChromeFolder
    /// 同じ名前のファイルが GilKaxa のものではない(上書きも削除もしない)。
    case foreignFile
    case writeFailed
    /// アプリが App Translocation の場所(ダウンロードしたまま開いたときの、一時的な読み取り専用の写し)から動いている。
    /// その場所は次の起動で変わるので、マニフェストに書かない。
    case translocated
}

struct ChromeHostRegistration {
    enum Status: Equatable {
        case notRegistered
        /// この Mac のこのアプリを指すマニフェストがある。
        case registered
        /// GilKaxa のマニフェストだが、中身が今と違う(アプリの置き場や拡張 ID が変わった)。登録し直す。
        case outdated
        /// GilKaxa のものではない。
        case foreign
    }

    static let fileName = BridgeWire.hostName + ".json"
    static let hostsFolderName = "NativeMessagingHosts"

    /// 呼んでよい拡張の ID(a〜p の 32 文字)。未定なら nil。
    let extensionId: String?
    /// 中継ヘルパーの実行ファイル(絶対パス)。
    let helperExecutable: URL?

    /// このアプリに同梱されたヘルパーから作る。
    static func bundled(in app: Bundle = .main) -> ChromeHostRegistration {
        let helper = app.bundleURL.appendingPathComponent("Contents/Helpers/GilKaxaNativeHost.app")
        let id = Bundle(url: helper)?.object(forInfoDictionaryKey: "GKXChromeExtensionID") as? String
        let executable = helper.appendingPathComponent("Contents/MacOS/GilKaxaNativeHost")
        return ChromeHostRegistration(
            extensionId: id.flatMap { BridgeWire.extensionOrigin(id: $0) == nil ? nil : $0 },
            helperExecutable: FileManager.default.isExecutableFile(atPath: executable.path) ? executable : nil
        )
    }

    var isAvailable: Bool { manifest() != nil }

    /// ヘルパーが App Translocation の場所にある(パスに `/AppTranslocation/`)。
    var isTranslocated: Bool { helperExecutable?.path.contains("/AppTranslocation/") ?? false }

    /// マニフェストの中身(Chrome の Native Messaging の形)。作れなければ nil。
    func manifest() -> Data? {
        guard let extensionId, let origin = BridgeWire.extensionOrigin(id: extensionId),
              let path = helperExecutable?.path, path.hasPrefix("/")
        else { return nil }
        let object: [String: Any] = [
            "name": BridgeWire.hostName,
            "description": "GilKaxa",
            "path": path,
            "type": "stdio",
            "allowed_origins": [origin],
        ]
        return try? JSONSerialization.data(withJSONObject: object, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes])
    }

    /// 利用者が選んだフォルダから、マニフェストを置くフォルダを決める。
    /// 受け付けるのは Chrome のフォルダ(`…/Google/Chrome`)か、その中の `NativeMessagingHosts` だけ。
    static func hostsFolder(for chosen: URL) -> URL? {
        let parts = chosen.standardizedFileURL.pathComponents
        if parts.suffix(3) == ["Google", "Chrome", hostsFolderName] { return chosen.standardizedFileURL }
        if parts.suffix(2) == ["Google", "Chrome"] { return chosen.standardizedFileURL.appendingPathComponent(hostsFolderName, isDirectory: true) }
        return nil
    }

    func status(inChosenFolder chosen: URL) -> Status {
        guard let folder = Self.hostsFolder(for: chosen) else { return .notRegistered }
        let file = folder.appendingPathComponent(Self.fileName)
        guard FileManager.default.fileExists(atPath: file.path) else { return .notRegistered }
        guard let data = try? Data(contentsOf: file), Self.isOurs(data) else { return .foreign }
        guard let expected = manifest(), Self.object(data) == Self.object(expected) else { return .outdated }
        return .registered
    }

    /// マニフェストを書く。GilKaxa のものでないファイルがあれば上書きしない。
    func register(inChosenFolder chosen: URL) throws {
        guard let data = manifest() else { throw ChromeHostError.unavailable }
        guard !isTranslocated else { throw ChromeHostError.translocated }
        guard let folder = Self.hostsFolder(for: chosen) else { throw ChromeHostError.notChromeFolder }
        guard status(inChosenFolder: chosen) != .foreign else { throw ChromeHostError.foreignFile }
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try data.write(to: folder.appendingPathComponent(Self.fileName), options: .atomic)
        } catch {
            throw ChromeHostError.writeFailed
        }
    }

    /// マニフェストを消す(GilKaxa のものだけ。フォルダは残す)。無ければ何もしない。
    func unregister(inChosenFolder chosen: URL) throws {
        guard let folder = Self.hostsFolder(for: chosen) else { throw ChromeHostError.notChromeFolder }
        switch status(inChosenFolder: chosen) {
        case .notRegistered: return
        case .foreign: throw ChromeHostError.foreignFile
        case .registered, .outdated:
            do { try FileManager.default.removeItem(at: folder.appendingPathComponent(Self.fileName)) } catch { throw ChromeHostError.writeFailed }
        }
    }

    /// GilKaxa のホストのマニフェストか(`name` が GilKaxa のホスト名)。
    private static func isOurs(_ data: Data) -> Bool {
        object(data)?["name"] as? String == BridgeWire.hostName
    }

    private static func object(_ data: Data) -> NSDictionary? {
        (try? JSONSerialization.jsonObject(with: data)) as? NSDictionary
    }
}

/// 「Chrome の連携」の画面の状態。フォルダを選ぶのは利用者(`pickFolder`。本番は `NSOpenPanel`)。
@MainActor
final class ChromeSetupModel: ObservableObject {
    enum Notice: Equatable {
        case registered
        case unregistered
        case nothingToUnregister
        case failed(ChromeHostError)
    }

    @Published private(set) var notice: Notice?
    let isAvailable: Bool

    private let registration: ChromeHostRegistration
    private let pickFolder: () async -> URL?

    /// `enabled` が false(署名なしのビルド・テストのホスト)なら、フォルダも選ばせず、どこにも書かない。
    init(registration: ChromeHostRegistration, enabled: Bool, pickFolder: @escaping () async -> URL?) {
        self.registration = registration
        self.pickFolder = pickFolder
        isAvailable = enabled && registration.isAvailable
    }

    func register() async {
        await withChosenFolder { folder in
            try registration.register(inChosenFolder: folder)
            return .registered
        }
    }

    func unregister() async {
        await withChosenFolder { folder in
            let had = registration.status(inChosenFolder: folder) != .notRegistered
            try registration.unregister(inChosenFolder: folder)
            return had ? .unregistered : .nothingToUnregister
        }
    }

    private func withChosenFolder(_ work: (URL) throws -> Notice) async {
        guard isAvailable else { notice = .failed(.unavailable); return }
        guard let folder = await pickFolder() else { return } // 選ばずに閉じた
        let scoped = folder.startAccessingSecurityScopedResource()
        defer { if scoped { folder.stopAccessingSecurityScopedResource() } }
        do { notice = try work(folder) } catch let error as ChromeHostError { notice = .failed(error) } catch { notice = .failed(.writeFailed) }
    }
}
