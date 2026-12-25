import CoreGraphics
import Foundation
import RemoteCoreKit
import UIKit
import UltraViewerProtocol

/// A chat line, or a file sent or received (state in `SessionModel.transfers`).
struct ChatItem: Identifiable, Equatable {
    let id = UUID()
    let date = Date()
    let text: String
    let outgoing: Bool
    var transferID: String?
}

struct FileTransfer: Equatable {
    enum State: Equatable { case waiting, moving, done, canceled, failed(String) }
    let name: String
    let size: Int64
    let outgoing: Bool
    /// Received files: where the file is saved.
    var url: URL?
    var bytes: Int64 = 0
    var state = State.waiting

    var finished: Bool {
        switch state {
        case .done, .canceled, .failed: true
        default: false
        }
    }
    var fraction: Double { size > 0 ? min(1, Double(bytes) / Double(size)) : (state == .done ? 1 : 0) }
}

/// One remote session: connects through the UltraViewer relay, or directly by
/// VNC/RDP (RemoteCore), publishes frames and status for the UI, and sends
/// mouse and keyboard input in order.
@MainActor
final class SessionModel: ObservableObject {
    enum Phase: Equatable { case connecting, connected, ended(String) }

    @Published private(set) var phase = Phase.connecting
    @Published private(set) var status = ""
    @Published private(set) var image: CGImage?
    @Published private(set) var viewOnly = false
    /// UltraViewer answered the registration with a security check; the
    /// session screen shows it and the connection is retried once it passes.
    @Published private(set) var securityCheck: UltraViewerVerification.Challenge?
    private var retryConnect: (() -> Void)?
    @Published var sharpImage = false {
        didSet { applyQuality() }
    }

    // Chat, files and clipboard (UltraViewer; VNC has the clipboard only).
    @Published private(set) var chat: [ChatItem] = []
    @Published private(set) var transfers: [String: FileTransfer] = [:]
    @Published private(set) var unreadChat = 0
    @Published private(set) var peerTyping = false
    /// Incoming file offers waiting for Accept/Decline, oldest first.
    @Published private(set) var fileOffers: [FileTransferOffer] = []
    /// Short message shown over the screen ("Copied from the computer"…).
    @Published private(set) var notice: String?
    @Published var chatVisible = false {
        didSet { if chatVisible { unreadChat = 0 } }
    }
    /// The other computer's copied text lands on this device's clipboard.
    @Published var clipboardSharing = UserDefaults.standard.object(forKey: "shareClipboard") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(clipboardSharing, forKey: "shareClipboard")
            applyClipboardSharing()
        }
    }
    private var noticeTask: Task<Void, Never>?
    private var typingTask: Task<Void, Never>?

    private let session = UltraViewerRelaySession()
    private var reader: Task<Void, Never>?
    private var origin = (x: Int32(0), y: Int32(0))
    private var keyboardSupported = false
    private var buttons: Int32 = 0
    private var position = (x: Int32(0), y: Int32(0))
    private var wheelRemainder = 0.0
    // Input goes out one payload at a time; only the newest pointer move waits.
    private var outbox: [(payload: Data, pause: Bool)] = []
    private var pendingMove: Data?
    private var sending = false
    /// Set for VNC and RDP sessions; UltraViewer uses `session`.
    private var direct: DirectSession?

    var isDirect: Bool { direct != nil }
    /// Chat and file transfer are UltraViewer features.
    var supportsChat: Bool { direct == nil }
    var supportsClipboard: Bool { direct == nil || directProtocol == .vnc }
    private var directProtocol: DirectProtocol?

    /// `id` is an UltraViewer partner ID or a `DirectTarget.label` ("vnc://host").
    func connect(id: String, password: String, screenWidth: Int, screenHeight: Int) {
        if let target = DirectTarget(label: id) {
            connectDirect(target, password: password, width: screenWidth, height: screenHeight)
            return
        }
        reader = Task {
            do {
                let profile = try RegistrationProfile.loadOrCreate()
                let configuration = UltraViewerRelaySession.Configuration(registration: profile,
                    localScreenWidth: Int32(screenWidth), localScreenHeight: Int32(screenHeight),
                    displayName: RegistrationProfile.loginDisplayName)
                let events = try await session.connect(configuration: configuration, partnerID: id, password: password)
                for try await event in events { handle(event) }
                end(String(localized: "The session ended."))
            } catch is CancellationError {
            } catch UltraViewerRelaySession.Failure.verificationRequired(let challenge) {
                retryConnect = { [weak self] in
                    self?.connect(id: id, password: password, screenWidth: screenWidth, screenHeight: screenHeight)
                }
                securityCheck = challenge
            } catch {
                end(error.localizedDescription)
            }
        }
    }

    /// The check passed: keep its answer for registration and connect again.
    func completeSecurityCheck(answer: String) {
        guard securityCheck != nil, let answer = UltraViewerVerification.validAnswer(answer) else { return }
        SecurityCheckAnswer.store(answer)
        securityCheck = nil
        status = ""
        let retry = retryConnect
        retryConnect = nil
        retry?()
    }

    func cancelSecurityCheck() {
        guard securityCheck != nil else { return }
        securityCheck = nil
        retryConnect = nil
        end(UltraViewerVerification.message)
    }

    private func connectDirect(_ target: DirectTarget, password: String, width: Int, height: Int) {
        guard DirectSession.isAvailable else { end(String(localized: "VNC and RDP are not included in this build.")); return }
        let direct = DirectSession(target: target, password: password, width: width, height: height)
        self.direct = direct
        directProtocol = target.proto
        reader = Task {
            while !Task.isCancelled {
                // Copy the frame off the main thread; it can be several megabytes.
                let batch = await Task.detached { () -> ([DirectEvent], CGImage?, String?) in
                    var events: [DirectEvent] = []
                    while let event = direct.pollEvent() { events.append(event) }
                    return (events, direct.copyFrame(), direct.takeClipboard())
                }.value
                guard !Task.isCancelled else { return }
                if let text = batch.2 { receiveClipboard(text) }
                for event in batch.0 {
                    switch event {
                    case let .status(text): status = text
                    case .connected: phase = .connected
                    case let .closed(reason):
                        end(phase == .connected ? String(localized: "The session ended.") : reason)
                        return
                    }
                }
                if let next = batch.1 { image = next }
                try? await Task.sleep(nanoseconds: 8_000_000)
            }
        }
    }

    func disconnect() {
        releaseAllKeys()
        reader?.cancel()
        if let direct {
            direct.pointer(x: Int(position.x), y: Int(position.y), buttons: 0)
            direct.close()
            end(String(localized: "Disconnected."))
            return
        }
        let session = session
        Task { await session.close() }
        end(String(localized: "Disconnected."))
    }

    private func end(_ reason: String) {
        if case .ended = phase { return }
        phase = .ended(reason)
        for (id, transfer) in transfers where !transfer.finished {
            transfers[id]?.state = .failed(String(localized: "The connection ended."))
        }
        fileOffers = []
    }

    private func handle(_ event: UltraViewerRelaySession.Event) {
        switch event {
        case let .status(text):
            status = text
        case let .accepted(peer), let .screenChanged(peer):
            origin = (peer.virtualLeft, peer.virtualTop)
            keyboardSupported = peer.supportsBinaryKeyboard
            viewOnly = !peer.allowsRemoteInput
            phase = .connected
            applyQuality()
            command(RemoteControlCommands.wallpaper(visible: false))
            command(RemoteControlCommands.cursorPositions(enabled: true))
            applyClipboardSharing()
        case let .frame(latest):
            if let next = latest.take()?.makeCGImage() { image = next }
        case let .inputPermission(allowed):
            viewOnly = !allowed
        case let .chat(text):
            peerTyping = false
            chat.append(ChatItem(text: text, outgoing: false))
            if !chatVisible {
                unreadChat += 1
                show(String(localized: "Message: \(text)"))
            }
        case let .typing(active):
            peerTyping = active
        case let .clipboard(text):
            receiveClipboard(text)
        case let .fileOffer(offer):
            fileOffers.append(offer)
        case let .fileProgress(id, bytes):
            transfers[id]?.bytes = bytes
            if transfers[id]?.state == .waiting { transfers[id]?.state = .moving }
        case let .fileCompleted(id):
            guard var transfer = transfers[id] else { break }
            transfer.state = .done
            transfer.bytes = transfer.size
            transfers[id] = transfer
            show(transfer.outgoing ? String(localized: "Sent \(transfer.name)")
                                   : String(localized: "Received \(transfer.name)"))
        case let .fileCanceled(id):
            transfers[id]?.state = .canceled
            fileOffers.removeAll { $0.transferID == id }
        case let .fileFailed(id, reason):
            transfers[id]?.state = .failed(reason)
            fileOffers.removeAll { $0.transferID == id }
        default:
            break
        }
    }

    // MARK: Notices, chat, files, clipboard

    func show(_ text: String) {
        notice = text
        noticeTask?.cancel()
        noticeTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            self?.notice = nil
        }
    }

    func sendChat(_ text: String) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, phase == .connected, direct == nil else { return }
        let session = session
        Task {
            do {
                try await session.sendChat(text)
                chat.append(ChatItem(text: text, outgoing: true))
            } catch {
                show(String(localized: "The message could not be sent."))
            }
        }
    }

    /// Tells the other side this user is typing; stops after a pause.
    func draftChanged(_ draft: String) {
        guard direct == nil, phase == .connected else { return }
        typingTask?.cancel()
        let session = session, typing = !draft.isEmpty
        typingTask = Task {
            try? await Task.sleep(nanoseconds: 250_000_000)
            guard !Task.isCancelled else { return }
            try? await session.sendTyping(typing)
        }
    }

    /// Sends a picked file. It is copied first: the picker's URL is only
    /// readable for a moment, and the transfer reads it part by part.
    func sendFile(_ picked: URL) {
        guard direct == nil, phase == .connected else { return }
        let scoped = picked.startAccessingSecurityScopedResource()
        defer { if scoped { picked.stopAccessingSecurityScopedResource() } }
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("Outgoing/\(UUID().uuidString)")
        let copy = folder.appendingPathComponent(picked.lastPathComponent)
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try FileManager.default.copyItem(at: picked, to: copy)
        } catch {
            show(String(localized: "The file could not be read."))
            return
        }
        let size = (try? copy.resourceValues(forKeys: [.fileSizeKey]).fileSize).map { Int64($0) } ?? 0
        let session = session
        Task {
            do {
                let offer = try await session.sendFile(copy)
                transfers[offer.transferID] = FileTransfer(name: offer.fileName, size: offer.size == 0 ? size : offer.size,
                                                           outgoing: true)
                chat.append(ChatItem(text: offer.fileName, outgoing: true, transferID: offer.transferID))
                show(String(localized: "Waiting for the other computer to accept \(offer.fileName)…"))
            } catch {
                show(String(localized: "The file could not be sent."))
            }
        }
    }

    /// Received files go to the app's Documents/Received folder (Files app →
    /// On My iPhone → HRemote).
    func acceptFile(_ offer: FileTransferOffer) {
        fileOffers.removeAll { $0.transferID == offer.transferID }
        guard direct == nil else { return }
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let folder = documents.appendingPathComponent("Received", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let safeName = offer.fileName.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_")
        let base = (safeName as NSString).deletingPathExtension, ext = (safeName as NSString).pathExtension
        var destination = folder.appendingPathComponent(safeName.isEmpty ? "file" : safeName)
        var n = 2
        while FileManager.default.fileExists(atPath: destination.path) {
            destination = folder.appendingPathComponent(ext.isEmpty ? "\(base) (\(n))" : "\(base) (\(n)).\(ext)")
            n += 1
        }
        transfers[offer.transferID] = FileTransfer(name: offer.fileName, size: offer.size, outgoing: false,
                                                   url: destination, state: .moving)
        chat.append(ChatItem(text: offer.fileName, outgoing: false, transferID: offer.transferID))
        let session = session, target = destination
        Task {
            do { try await session.acceptFile(offer.transferID, to: target) }
            catch { transfers[offer.transferID]?.state = .failed(error.localizedDescription) }
        }
    }

    func declineFile(_ offer: FileTransferOffer) {
        fileOffers.removeAll { $0.transferID == offer.transferID }
        let session = session
        Task { try? await session.cancelFile(offer.transferID) }
    }

    func cancelTransfer(_ id: String) {
        transfers[id]?.state = .canceled
        let session = session
        Task { try? await session.cancelFile(id) }
    }

    private func applyClipboardSharing() {
        guard phase == .connected, direct == nil else { return }
        let session = session, enabled = clipboardSharing
        Task { try? await session.setClipboardSharing(enabled) }
    }

    private func receiveClipboard(_ text: String) {
        guard clipboardSharing, !text.isEmpty else { return }
        UIPasteboard.general.string = text
        show(String(localized: "Copied from the computer — paste it on this device."))
    }

    /// Puts this device's text on the other computer's clipboard and, with
    /// `paste`, presses Ctrl+V there.
    func sendClipboard(_ text: String, paste: Bool) {
        guard !text.isEmpty, phase == .connected, !viewOnly || !paste else { return }
        if !clipboardSharing { clipboardSharing = true }
        if let direct {
            guard directProtocol == .vnc else {
                // RDP has no clipboard channel yet: type the text instead.
                if paste { direct.text(text) }
                return
            }
            direct.sendClipboard(text)
            if paste {
                // ⌘V on a hardware keyboard already holds Control there.
                if holds(.control) { direct.text("v") }
                else { direct.key(.control, down: true); direct.text("v"); direct.key(.control, down: false) }
            }
            show(String(localized: "Sent to the computer's clipboard."))
            return
        }
        let session = session
        Task {
            do {
                try? await session.setClipboardSharing(true)
                try await session.sendClipboard(text)
                show(paste ? String(localized: "Pasted on the computer.")
                           : String(localized: "Sent to the computer's clipboard."))
                guard paste else { return }
                // Let Windows take the clipboard before Ctrl+V reads it.
                try? await Task.sleep(nanoseconds: 150_000_000)
                let strokes: [(WindowsKey, Bool)] = holds(.control)
                    ? [(.vKey, true), (.vKey, false)]
                    : [(.ctrlKey, true), (.vKey, true), (.vKey, false), (.ctrlKey, false)]
                for (key, down) in strokes {
                    sendWindowsKey(key, down: down, character: 0, system: false)
                }
            } catch {
                show(String(localized: "The clipboard could not be sent."))
            }
        }
    }

    /// Fast (30) for slower phone links unless the user picked a sharp image.
    private func applyQuality() {
        guard phase == .connected, direct == nil else { return }
        for message in RemoteControlCommands.qualityPreset(sharpImage ? .quality : .speed) { command(message) }
    }

    private func command(_ message: RemoteControlCommands.Message) {
        let session = session
        Task { try? await session.sendCommand(message, requiresControl: false) }
    }

    // MARK: Input (remote screen pixels)

    private var flags: Int32 {
        (buttons & 1 != 0 ? 0x01 : 0) | (buttons & 2 != 0 ? 0x02 : 0) | (buttons & 4 != 0 ? 0x10 : 0)
    }

    private func remote(_ x: Int, _ y: Int) -> (x: Int32, y: Int32) {
        (Int32(x) + origin.x, Int32(y) + origin.y)
    }

    func pointer(x: Int, y: Int) {
        position = remote(x, y)
        if let direct { direct.pointer(x: x, y: y, buttons: UInt8(buttons)); return }
        pendingMove = MouseMessage.move(wParam: flags, x: position.x, y: position.y).encode()
        pump()
    }

    /// button: 0 left, 1 right.
    func button(_ button: Int, pressed: Bool, x: Int, y: Int) {
        position = remote(x, y)
        if let direct {
            let bit: Int32 = button == 0 ? 1 : 4
            if pressed { buttons |= bit } else { buttons &= ~bit }
            direct.pointer(x: x, y: y, buttons: UInt8(buttons))
            return
        }
        pendingMove = nil
        enqueue(MouseMessage.move(wParam: flags, x: position.x, y: position.y).encode())
        let bit: Int32 = button == 0 ? 1 : 2
        if pressed { buttons |= bit } else { buttons &= ~bit }
        let kind: MouseMessage.Button = switch (button, pressed) {
        case (0, true): .leftDown
        case (0, false): .leftUp
        case (_, true): .rightDown
        case (_, false): .rightUp
        }
        let packed = MouseMessage.packedPosition(x: Int16(truncatingIfNeeded: position.x),
                                                 y: Int16(truncatingIfNeeded: position.y))
        enqueue(MouseMessage.button(kind, wParam: flags, lParam: packed).encode())
    }

    /// Wheel steps, positive scrolls up; fractions carry over.
    func scroll(_ steps: Double) {
        let total = wheelRemainder + max(-64, min(64, steps))
        let whole = total.rounded(.towardZero)
        wheelRemainder = total - whole
        guard whole != 0 else { return }
        if let direct { direct.scroll(whole); return }
        let packed = MouseMessage.packedPosition(x: Int16(truncatingIfNeeded: position.x),
                                                 y: Int16(truncatingIfNeeded: position.y))
        enqueue(MouseMessage.verticalWheel(wParam: MouseMessage.wheelWParam(delta: Int16(whole * 120),
            keyFlags: UInt16(truncatingIfNeeded: flags)), lParam: packed).encode())
    }

    /// Text as VK_PACKET key pairs, one UTF-16 unit each.
    func type(_ text: String) {
        if let direct { direct.text(text); return }
        guard keyboardSupported else { return }
        for unit in text.utf16 where unit >= 0x20 && !(0xd800...0xdfff).contains(unit) {
            enqueue(KeyboardMessage(kind: .keyDown, virtualKey: 0xe7, scanCode: 0, character: unit, capsLockOn: false).encode())
            // The Windows host loses and repeats characters when a long run
            // of these pairs arrives in one burst, so pause after each pair.
            enqueue(KeyboardMessage(kind: .keyUp, virtualKey: 0xe7, scanCode: 0, character: unit, capsLockOn: false).encode(),
                    pause: true)
        }
    }

    func key(_ key: RemoteKey) {
        if !armedModifiers.isEmpty {
            tap(WindowsKey(virtualKey: key.virtualKey, scanCode: key.scanCode,
                           control: key.character == 0 ? nil : key.character, direct: key.direct))
            return
        }
        if let direct {
            direct.key(key.direct, down: true)
            direct.key(key.direct, down: false)
            return
        }
        guard keyboardSupported else { return }
        for kind in [KeyboardMessage.Kind.keyDown, .keyUp] {
            enqueue(KeyboardMessage(kind: kind, virtualKey: key.virtualKey, scanCode: key.scanCode,
                                    character: key.character, capsLockOn: false).encode())
        }
    }

    // MARK: On-screen key bar

    /// Ctrl, Alt, Shift and Win on the key bar: tapped, they wait for the next key.
    enum BarModifier: CaseIterable {
        case control, alt, shift, windows

        var key: WindowsKey {
            switch self {
            case .control: .ctrlKey
            case .alt: .altKey
            case .shift: .shiftKey
            case .windows: .windowsKey
            }
        }
    }

    /// Modifiers that go with the next key; those also locked stay on after it.
    @Published private(set) var armedModifiers: Set<BarModifier> = []
    @Published private(set) var lockedModifiers: Set<BarModifier> = []

    func toggle(_ modifier: BarModifier) {
        if armedModifiers.remove(modifier) == nil { armedModifiers.insert(modifier) }
        lockedModifiers.remove(modifier)
    }

    func lock(_ modifier: BarModifier) {
        armedModifiers.insert(modifier)
        lockedModifiers.insert(modifier)
    }

    /// Presses `key` with the waiting modifiers held around it, then lets go of those not locked.
    func tap(_ key: WindowsKey, text: String? = nil) {
        let modifiers = BarModifier.allCases.filter(armedModifiers.contains)
        let shortcut = modifiers.contains { $0 != .shift }
        let system = modifiers.contains(.alt)
        let held = modifiers.map { HeldKey(key: $0.key, character: 0, system: $0 == .alt, text: nil) }
        held.forEach(press)
        let main = HeldKey(key: key, character: shortcut ? 0 : (key.control ?? 0), system: system, text: text)
        press(main)
        release(main)
        held.reversed().forEach(release)
        armedModifiers.formIntersection(lockedModifiers)
    }

    /// Text from the on-screen keyboard: with a modifier waiting, a character is that key's shortcut.
    func keyboardText(_ text: String) {
        if !armedModifiers.isEmpty, text.count == 1, let key = HardwareKeyboard.key(typing: Character(text)) {
            tap(key, text: text.lowercased())
        } else {
            type(text)
        }
    }

    // MARK: Hardware keyboard

    private struct HeldKey {
        let key: WindowsKey
        let character: UInt16
        let system: Bool
        let text: String?
    }
    private var heldKeys: [Int: HeldKey] = [:]

    private func holds(_ modifier: WindowsKey.Modifier) -> Bool {
        heldKeys.values.contains { $0.key.modifier == modifier }
    }

    /// A physical key went down or up. `characters` is what the key types with
    /// the current modifiers, `unmodified` without them.
    func hardwareKey(usage: Int, key: WindowsKey, characters: String, unmodified: String, down: Bool) {
        if !down {
            guard let held = heldKeys.removeValue(forKey: usage) else { return }
            release(held)
            return
        }
        if let held = heldKeys[usage] { release(held) }
        let shortcut = holds(.control) || holds(.alt) || holds(.windows)
        let printable = characters.unicodeScalars.allSatisfy { $0.value >= 0x20 && $0.value != 0x7f
            && !(0xf700...0xf8ff).contains($0.value) }
        var character: UInt16 = 0
        if !shortcut, key.modifier == nil {
            if let control = key.control { character = control }
            else if key.text, printable, characters.utf16.count == 1, let unit = characters.utf16.first { character = unit }
        }
        var text: String?
        if key.direct == nil, key.modifier == nil, key.text {
            text = shortcut ? unmodified.lowercased() : (printable ? characters : nil)
        }
        let held = HeldKey(key: key, character: character, system: key.modifier == .alt || holds(.alt), text: text)
        heldKeys[usage] = held
        press(held)
    }

    /// Auto-repeat while a key stays down (Windows only repeats real keyboards).
    func repeatKey(usage: Int) {
        guard let held = heldKeys[usage], held.key.modifier == nil else { return }
        press(held)
    }

    func releaseAllKeys() {
        let held = heldKeys
        heldKeys = [:]
        for value in held.values where value.key.modifier == nil { release(value) }
        for value in held.values where value.key.modifier != nil { release(value) }
    }

    private func press(_ held: HeldKey) {
        if let direct {
            if let key = held.key.direct { direct.key(key, down: true) }
            else if let text = held.text, !text.isEmpty { direct.text(text) }
            return
        }
        sendWindowsKey(held.key, down: true, character: held.character, system: held.system)
    }

    private func release(_ held: HeldKey) {
        if let direct {
            if let key = held.key.direct { direct.key(key, down: false) }
            return
        }
        sendWindowsKey(held.key, down: false, character: held.character, system: held.system)
    }

    private func sendWindowsKey(_ key: WindowsKey, down: Bool, character: UInt16, system: Bool) {
        guard keyboardSupported else { return }
        let kind: KeyboardMessage.Kind = system ? (down ? .systemKeyDown : .systemKeyUp) : (down ? .keyDown : .keyUp)
        enqueue(KeyboardMessage(kind: kind, virtualKey: key.virtualKey, scanCode: key.scanCode,
                                character: character, capsLockOn: false).encode())
    }

    private func enqueue(_ payload: Data, pause: Bool = false) {
        guard !viewOnly else { return }
        if let move = pendingMove { outbox.append((move, false)); pendingMove = nil }
        outbox.append((payload, pause))
        pump()
    }

    private func pump() {
        guard !sending, !viewOnly else { return }
        let next: Data
        var pause = false
        if !outbox.isEmpty { let item = outbox.removeFirst(); next = item.payload; pause = item.pause }
        else if let move = pendingMove { next = move; pendingMove = nil }
        else { return }
        sending = true
        let session = session
        Task {
            try? await session.send(next)
            if pause { try? await Task.sleep(nanoseconds: 5_000_000) }
            sending = false
            pump()
        }
    }
}

/// Windows virtual keys with set-1 scan codes and the character Windows reports.
enum RemoteKey {
    case backspace, tab, enter, escape, delete, left, right, up, down, windows

    var virtualKey: UInt8 {
        switch self {
        case .backspace: 0x08
        case .tab: 0x09
        case .enter: 0x0d
        case .escape: 0x1b
        case .delete: 0x2e
        case .left: 0x25
        case .up: 0x26
        case .right: 0x27
        case .down: 0x28
        case .windows: 0x5b
        }
    }

    var direct: DirectKey {
        switch self {
        case .backspace: .backspace
        case .tab: .tab
        case .enter: .enter
        case .escape: .escape
        case .delete: .delete
        case .left: .left
        case .up: .up
        case .right: .right
        case .down: .down
        case .windows: .windows
        }
    }

    var scanCode: UInt16 {
        switch self {
        case .backspace: 0x0e
        case .tab: 0x0f
        case .enter: 0x1c
        case .escape: 0x01
        case .delete: 0xe053
        case .left: 0xe04b
        case .up: 0xe048
        case .right: 0xe04d
        case .down: 0xe050
        case .windows: 0xe05b
        }
    }

    var character: UInt16 {
        switch self {
        case .backspace: 8
        case .tab: 9
        case .enter: 13
        case .escape: 27
        default: 0
        }
    }
}
