import AppKit
import SwiftUI

// Chrome 拡張からの要求の承認パネル(ADR-023 (b))。要求ごとに開いて閉じる。文言は docs/ui-glossary.md に合わせる。

struct BridgeApprovalView: View {
    @ObservedObject var model: BridgeApprovalModel

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text("Chrome からの入力の依頼").font(.headline)
                Text(model.host).font(.title3.weight(.semibold)).textSelection(.enabled)
                    .accessibilityIdentifier("bridge.host")
                Text(model.request.origin).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("bridge.origin")
                if model.isInsecure {
                    Label("暗号化されていない接続(http)です", systemImage: Theme.Symbol.failure)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("bridge.insecure")
                }
            }
            Divider()
            content
            Spacer(minLength: 0)
            HStack {
                Spacer()
                Button("キャンセル", role: .cancel) { model.cancel() }
                    .keyboardShortcut(.cancelAction)
                    .accessibilityIdentifier("bridge.cancel")
            }
        }
        .padding(Theme.Spacing.l)
        .frame(width: 420, height: 440)
    }

    @ViewBuilder private var content: some View {
        switch model.state {
        case .unlocking:
            ProgressView("\(BiometryWording.name) で解錠しています").accessibilityIdentifier("bridge.unlocking")
        case .retry:
            VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                Label("解錠できませんでした", systemImage: BiometryWording.symbol)
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("bridge.retry.note")
                Button("再試行") { Task { await model.retry() } }.accessibilityIdentifier("bridge.retry")
            }
        case .choose:
            VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                Text("入力するログインを選んでください。選んだ 1 件だけを Chrome に渡します。")
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                List(model.candidates) { candidate in
                    Button {
                        model.select(candidate)
                    } label: {
                        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                            Text(candidate.name).font(.body).foregroundStyle(Theme.Palette.primaryText)
                            Text(candidate.username.isEmpty ? candidate.url : candidate.username)
                                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("bridge.row.\(candidate.id)")
                }
            }
        }
    }
}

/// 承認パネルの窓。ほかのアプリ(Chrome)の前に出す。閉じるボタンは取り消しと同じ。
@MainActor
final class BridgePanelController: NSObject, BridgePanelPresenting, NSWindowDelegate {
    private var panel: NSPanel?
    private weak var model: BridgeApprovalModel?

    func show(_ model: BridgeApprovalModel) {
        close()
        self.model = model
        let panel = NSPanel(
            contentRect: NSRect(x: 0, y: 0, width: 420, height: 440),
            styleMask: [.titled, .closable], backing: .buffered, defer: false
        )
        panel.title = "GilKaxa"
        panel.isReleasedWhenClosed = false
        panel.level = .modalPanel
        panel.hidesOnDeactivate = false
        panel.contentView = NSHostingView(rootView: BridgeApprovalView(model: model))
        panel.delegate = self
        panel.center()
        self.panel = panel
        NSApp.activate(ignoringOtherApps: true)
        panel.makeKeyAndOrderFront(nil)
    }

    func close() {
        guard let panel else { return }
        self.panel = nil
        model = nil
        panel.delegate = nil
        panel.close()
    }

    func windowWillClose(_ notification: Notification) {
        // 窓はもう閉じている途中。先に手放してから取り消す(取り消しの中で、もう一度閉じに来ない)
        let closing = model
        panel?.delegate = nil
        panel = nil
        model = nil
        closing?.cancel()
    }
}
