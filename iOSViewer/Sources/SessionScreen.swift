import SwiftUI
import UltraViewerProtocol
import UniformTypeIdentifiers
import UIKit

/// Keeps one RemoteScreenView for the life of the session screen.
@MainActor
final class ScreenHolder: ObservableObject {
    let view = RemoteScreenView()
}

private struct RemoteScreen: UIViewRepresentable {
    let holder: ScreenHolder
    let model: SessionModel
    let image: CGImage?

    func makeUIView(context: Context) -> RemoteScreenView {
        holder.view.model = model
        return holder.view
    }

    func updateUIView(_ view: RemoteScreenView, context: Context) {
        if view.image !== image { view.image = image }
    }
}

/// Identifies a security check for `sheet(item:)`.
private struct SecurityCheckItem: Identifiable {
    let challenge: UltraViewerVerification.Challenge
    var id: String { challenge.esc + "\u{1F}" + challenge.extra }
}

/// Full-screen session with a floating toolbar.
struct SessionScreen: View {
    let id: String
    let password: String
    @Environment(\.dismiss) private var dismiss
    @StateObject private var model = SessionModel()
    @StateObject private var holder = ScreenHolder()
    @State private var showToolbar = true
    @State private var touchpad = true
    @State private var fill = UserDefaults.standard.object(forKey: "fillScreen") as? Bool ?? true
    @State private var confirmDisconnect = false

    var body: some View {
        ZStack(alignment: .top) {
            Color.black.ignoresSafeArea()
            RemoteScreen(holder: holder, model: model, image: model.image).ignoresSafeArea()
            if model.image == nil {
                VStack(spacing: 12) {
                    ProgressView().tint(.white)
                    Text(model.status.isEmpty ? String(localized: "Connecting…") : model.status)
                        .foregroundStyle(.white).multilineTextAlignment(.center).padding(.horizontal)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .allowsHitTesting(false)
            }
            HStack(alignment: .top) {
                Spacer()
                if showToolbar { toolbar }
                Spacer()
                Button { showToolbar.toggle() } label: {
                    Image(systemName: "ellipsis.circle.fill").font(.title2).foregroundStyle(.white)
                        .padding(8).background(.black.opacity(0.5), in: Circle())
                }
            }
            .padding(.horizontal, 8)
            if let notice = model.notice {
                VStack {
                    Spacer()
                    Text(notice)
                        .font(.footnote.weight(.medium)).foregroundStyle(.white).multilineTextAlignment(.center)
                        .lineLimit(3)
                        .padding(.horizontal, 14).padding(.vertical, 10)
                        .background(.black.opacity(0.75), in: Capsule())
                        .padding(.bottom, 24).padding(.horizontal, 16)
                        .onTapGesture { if model.supportsChat { model.chatVisible = true } }
                }
                .transition(.opacity)
            }
        }
        .animation(.easeInOut(duration: 0.2), value: model.notice)
        .sheet(isPresented: $model.chatVisible, onDismiss: { holder.view.focusHardwareKeyboard() }) {
            ChatSheet(model: model)
        }
        .sheet(item: Binding(get: { model.securityCheck.map(SecurityCheckItem.init) }, set: { _ in })) { item in
            SecurityCheckSheet(challenge: item.challenge,
                               onAnswer: { model.completeSecurityCheck(answer: $0) },
                               onCancel: { model.cancelSecurityCheck() })
        }
        .background(
            Color.clear.alert("Receive a file?", isPresented: Binding(
                get: { model.fileOffers.first != nil && endReason == nil && !model.chatVisible },
                set: { _ in }), presenting: model.fileOffers.first) { offer in
                Button("Receive") { model.acceptFile(offer) }
                Button("Decline", role: .cancel) { model.declineFile(offer) }
            } message: { offer in
                Text("\(offer.fileName) (\(ByteCountFormatter.string(fromByteCount: offer.size, countStyle: .file))) from the other computer.")
            }
        )
        .statusBarHidden()
        .persistentSystemOverlays(.hidden)
        .onAppear {
            let size = UIScreen.main.nativeBounds.size
            model.connect(id: id, password: password,
                          screenWidth: Int(max(size.width, size.height)), screenHeight: Int(min(size.width, size.height)))
        }
        .onChange(of: model.phase) { phase in
            // Fitted on a phone a whole desktop is tiny: start zoomed in around the cursor.
            if phase == .connected, !fill, holder.view.zoom == 1, UIDevice.current.userInterfaceIdiom == .phone {
                holder.view.zoom = 2
            }
        }
        .alert("Disconnect from the other computer?", isPresented: $confirmDisconnect) {
            Button("Disconnect", role: .destructive) { model.disconnect(); dismiss() }
            Button("Cancel", role: .cancel) {}
        }
        .alert("Session ended", isPresented: Binding(get: { endReason != nil && !confirmDisconnect }, set: { _ in })) {
            Button("OK") { dismiss() }
        } message: {
            Text(endReason ?? "")
        }
    }

    private var endReason: String? {
        if case let .ended(reason) = model.phase { return reason }
        return nil
    }

    private var toolbar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 2) {
                tool("keyboard", "Keyboard") {
                    if holder.view.isFirstResponder { holder.view.resignFirstResponder() } else { holder.view.becomeFirstResponder() }
                }
                tool(touchpad ? "rectangle.and.hand.point.up.left" : "hand.tap", touchpad ? "Touchpad" : "Direct touch") {
                    touchpad.toggle(); holder.view.touchpadMode = touchpad
                }
                tool(fill ? "rectangle.inset.filled" : "rectangle.arrowtriangle.2.inward", fill ? "Fill" : "Fit") {
                    fill.toggle(); holder.view.fillScreen = fill
                }
                tool("plus.magnifyingglass", "Zoom") { holder.view.zoom = holder.view.zoom > 1.05 ? 1 : 2.5 }
                if model.supportsChat {
                    tool("bubble.left.and.bubble.right", "Chat") { model.chatVisible = true }
                        .overlay(alignment: .topTrailing) {
                            if model.unreadChat > 0 {
                                Text("\(model.unreadChat)").font(.caption2.bold()).foregroundStyle(.white)
                                    .padding(.horizontal, 5).padding(.vertical, 1)
                                    .background(.red, in: Capsule())
                            }
                        }
                }
                // Pastes this device's copied text on the computer (RDP types it).
                PasteButton(payloadType: String.self) { strings in
                    let text = strings.joined(separator: "\n")
                    Task { @MainActor in model.sendClipboard(text, paste: true) }
                }
                .labelStyle(.titleAndIcon)
                .buttonBorderShape(.capsule)
                .controlSize(.small)
                .tint(.blue)
                if model.supportsClipboard {
                    Menu {
                        Toggle("Receive the computer's clipboard", isOn: $model.clipboardSharing)
                    } label: {
                        Image(systemName: model.clipboardSharing ? "doc.on.clipboard.fill" : "doc.on.clipboard")
                            .font(.footnote.weight(.medium)).foregroundStyle(.white)
                            .padding(.horizontal, 8).padding(.vertical, 8)
                    }
                }
                if !model.isDirect {
                    tool(model.sharpImage ? "sparkles" : "hare", model.sharpImage ? "Sharp" : "Fast") { model.sharpImage.toggle() }
                }
                tool(nil, "Esc") { model.key(.escape) }
                tool(nil, "Tab") { model.key(.tab) }
                tool("square.grid.2x2", "Win") { model.key(.windows) }
                tool("arrow.left", nil) { model.key(.left) }
                tool("arrow.right", nil) { model.key(.right) }
                tool("arrow.up", nil) { model.key(.up) }
                tool("arrow.down", nil) { model.key(.down) }
                tool("xmark.circle", "Disconnect") { confirmDisconnect = true }
            }
            .padding(.horizontal, 6)
        }
        .frame(maxWidth: 640)
        .background(.black.opacity(0.6), in: Capsule())
        .padding(.top, 4)
    }

    private func tool(_ symbol: String?, _ title: LocalizedStringKey?, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 4) {
                if let symbol { Image(systemName: symbol) }
                if let title { Text(title) }
            }
            .font(.footnote.weight(.medium))
            .foregroundStyle(.white)
            .padding(.horizontal, 8).padding(.vertical, 8)
        }
    }
}

/// Chat with the other computer, files sent and received, and the file picker.
struct ChatSheet: View {
    @ObservedObject var model: SessionModel
    @Environment(\.dismiss) private var dismiss
    @State private var draft = ""
    @State private var picking = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                ScrollViewReader { proxy in
                    List {
                        if model.chat.isEmpty {
                            Text("Messages and files with the other computer appear here.")
                                .font(.footnote).foregroundStyle(.secondary).listRowSeparator(.hidden)
                        }
                        ForEach(model.chat) { item in
                            row(item).id(item.id).listRowSeparator(.hidden)
                        }
                        if model.peerTyping {
                            Text("Typing…").font(.footnote).foregroundStyle(.secondary).listRowSeparator(.hidden)
                        }
                    }
                    .listStyle(.plain)
                    .onAppear { if let last = model.chat.last { proxy.scrollTo(last.id, anchor: .bottom) } }
                    .onChange(of: model.chat.count) { _ in
                        if let last = model.chat.last { withAnimation { proxy.scrollTo(last.id, anchor: .bottom) } }
                    }
                }
                Divider()
                HStack(spacing: 10) {
                    Button { picking = true } label: {
                        Image(systemName: "paperclip").font(.title3)
                    }
                    .accessibilityLabel(Text("Send a file"))
                    TextField("Message", text: $draft)
                        .textFieldStyle(.roundedBorder)
                        .submitLabel(.send)
                        .onSubmit(send)
                        .onChange(of: draft) { model.draftChanged($0) }
                    Button(action: send) { Image(systemName: "paperplane.fill").font(.title3) }
                        .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
                .padding(10)
            }
            .navigationTitle("Chat & files")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
            .fileImporter(isPresented: $picking, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
                if case let .success(urls) = result { for url in urls { model.sendFile(url) } }
            }
        }
    }

    private func send() {
        model.sendChat(draft)
        draft = ""
        model.draftChanged("")
    }

    @ViewBuilder
    private func row(_ item: ChatItem) -> some View {
        HStack {
            if item.outgoing { Spacer(minLength: 40) }
            if let id = item.transferID, let transfer = model.transfers[id] {
                fileRow(id, transfer)
            } else {
                Text(item.text)
                    .textSelection(.enabled)
                    .padding(.horizontal, 12).padding(.vertical, 8)
                    .foregroundStyle(item.outgoing ? .white : .primary)
                    .background(item.outgoing ? Color.accentColor : Color(.secondarySystemBackground),
                                in: RoundedRectangle(cornerRadius: 16))
            }
            if !item.outgoing { Spacer(minLength: 40) }
        }
    }

    private func fileRow(_ id: String, _ transfer: FileTransfer) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Image(systemName: transfer.outgoing ? "arrow.up.doc" : "arrow.down.doc").font(.title3)
                VStack(alignment: .leading, spacing: 2) {
                    Text(transfer.name).font(.subheadline.weight(.medium)).lineLimit(2)
                    Text(status(transfer)).font(.caption).foregroundStyle(.secondary)
                }
                Spacer(minLength: 4)
                if !transfer.finished {
                    Button { model.cancelTransfer(id) } label: { Image(systemName: "xmark.circle.fill") }
                        .buttonStyle(.borderless).foregroundStyle(.secondary)
                } else if transfer.state == .done, let url = transfer.url {
                    ShareLink(item: url) { Image(systemName: "square.and.arrow.up") }
                        .buttonStyle(.borderless)
                }
            }
            if !transfer.finished { ProgressView(value: transfer.fraction) }
        }
        .padding(10)
        .frame(maxWidth: 320)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }

    private func status(_ transfer: FileTransfer) -> String {
        let size = ByteCountFormatter.string(fromByteCount: transfer.size, countStyle: .file)
        switch transfer.state {
        case .waiting: return String(localized: "Waiting for the other computer… · \(size)")
        case .moving:
            let done = ByteCountFormatter.string(fromByteCount: transfer.bytes, countStyle: .file)
            return "\(done) / \(size)"
        case .done:
            return transfer.outgoing ? String(localized: "Sent · \(size)")
                                     : String(localized: "Saved in Files → HRemote → Received · \(size)")
        case .canceled: return String(localized: "Canceled")
        case let .failed(reason): return reason
        }
    }
}
