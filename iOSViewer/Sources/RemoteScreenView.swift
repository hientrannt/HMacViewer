import GameController
import UIKit

/**
 Shows the remote screen and turns touches into mouse input.

 Touchpad mode (default) works like a laptop trackpad: sliding moves the
 cursor and a tap clicks at the cursor. Direct mode puts the cursor under
 the finger and a tap clicks where the finger came down. In both, pressing
 and holding and then letting go is a right click (as is a two-finger tap),
 pressing and holding and then sliding drags with the left button, two
 fingers scroll, pinch zooms around the cursor, and a zoomed view follows
 the cursor. A slide without holding first never presses a button, so a
 tap that slips cannot drag anything. Typing goes through UIKeyInput, with
 a bar of the keys a phone's keyboard lacks above it (KeyBar).

 A mouse or trackpad (iPad, or a Bluetooth mouse on iPhone) points
 directly: the remote cursor follows it, clicks and right clicks go through
 as they are, and its wheel scrolls. Hardware keyboards send real key downs
 and ups (with auto-repeat), so shortcuts such as Ctrl/⌘+C work.
 */
final class RemoteScreenView: UIView, UIKeyInput {
    weak var model: SessionModel?

    var image: CGImage? {
        didSet {
            if image?.width != oldValue?.width || image?.height != oldValue?.height, let image {
                cursor = CGPoint(x: CGFloat(image.width) / 2, y: CGFloat(image.height) / 2)
                pan = .zero
            }
            imageLayer.contents = image
            layoutScreen()
        }
    }
    var touchpadMode = true
    /// Fill crops the remote desktop to cover the whole display (foldables and
    /// tall phones); off fits it inside with black bars.
    var fillScreen = UserDefaults.standard.object(forKey: "fillScreen") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(fillScreen, forKey: "fillScreen")
            followCursor(); layoutScreen()
        }
    }
    var zoom: CGFloat = 1 {
        didSet { zoom = min(max(zoom, 1), Self.maxZoom); followCursor(); layoutScreen() }
    }

    private static let maxZoom: CGFloat = 6
    private let imageLayer = CALayer()
    private let cursorLayer = CAShapeLayer()
    private var pan = CGPoint.zero
    private var cursor = CGPoint.zero

    // Gesture state.
    private var touches = Set<UITouch>()
    private var downPoint = CGPoint.zero
    private var lastPoint = CGPoint.zero
    private var moved = false
    /// The finger has been held still long enough: letting go is a right click, sliding drags.
    private var armed = false
    /// The left button is down for a drag.
    private var dragging = false
    /// Height of the on-screen keyboard over this view; the cursor is kept above it.
    private var bottomInset: CGFloat = 0
    private lazy var keyBar = KeyBar { [weak self] in self?.model }
    private var multiTouch = false
    private var multiStart = Date()
    private var multiMode: MultiMode = .undecided
    private var lastDistance: CGFloat = 0
    private var lastFocusY: CGFloat = 0
    private var holdTimer: Timer?
    /// Mouse buttons held per pointer touch (0 left, 1 right, 2 middle).
    private var pointerButtons: [ObjectIdentifier: Int] = [:]
    private var repeatTimers: [Int: Timer] = [:]
    /// Presses handed to UIKit (system shortcuts), so their ends go there too.
    private var systemPresses = Set<UIKeyboardHIDUsage>()

    private enum MultiMode { case undecided, scroll, pinch }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isMultipleTouchEnabled = true
        imageLayer.magnificationFilter = .linear
        imageLayer.minificationFilter = .trilinear
        imageLayer.actions = ["contents": NSNull(), "frame": NSNull(), "bounds": NSNull(), "position": NSNull()]
        layer.addSublayer(imageLayer)
        let arrow = UIBezierPath()
        arrow.move(to: .zero)
        for p in [(0, 22), (5.5, 17), (9.5, 25.5), (13, 24), (9, 15.5), (16, 15.5)] {
            arrow.addLine(to: CGPoint(x: p.0, y: p.1))
        }
        arrow.close()
        cursorLayer.path = arrow.cgPath
        cursorLayer.fillColor = UIColor.white.cgColor
        cursorLayer.strokeColor = UIColor.black.cgColor
        cursorLayer.lineWidth = 1.5
        cursorLayer.lineJoin = .round
        cursorLayer.actions = ["position": NSNull()]
        layer.addSublayer(cursorLayer)

        let hover = UIHoverGestureRecognizer(target: self, action: #selector(hovered(_:)))
        hover.cancelsTouchesInView = false
        addGestureRecognizer(hover)
        let wheel = UIPanGestureRecognizer(target: self, action: #selector(wheelScrolled(_:)))
        wheel.allowedScrollTypesMask = .all
        wheel.allowedTouchTypes = []
        wheel.cancelsTouchesInView = false
        addGestureRecognizer(wheel)
        addInteraction(UIPointerInteraction(delegate: self))
        inputAssistantItem.leadingBarButtonGroups = []
        inputAssistantItem.trailingBarButtonGroups = []
        NotificationCenter.default.addObserver(self, selector: #selector(focusHardwareKeyboard),
                                               name: .GCKeyboardDidConnect, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(releaseKeys),
                                               name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(keyboardMoved(_:)),
                                               name: UIResponder.keyboardWillChangeFrameNotification, object: nil)
    }

    /// The on-screen keyboard (with the key bar) appeared, moved or left.
    @objc private func keyboardMoved(_ note: Notification) {
        guard let window, let frame = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect else { return }
        let keyboard = convert(window.convert(frame, from: nil), from: window)
        bottomInset = max(0, bounds.maxY - max(keyboard.minY, bounds.minY))
        followCursor()
        layoutScreen()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil { focusHardwareKeyboard() }
    }

    /// With a hardware keyboard the view takes key presses at once; no
    /// on-screen keyboard appears for it.
    @objc func focusHardwareKeyboard() {
        guard window != nil, GCKeyboard.coalesced != nil, !isFirstResponder else { return }
        becomeFirstResponder()
    }

    @objc private func releaseKeys() {
        for timer in repeatTimers.values { timer.invalidate() }
        repeatTimers = [:]
        model?.releaseAllKeys()
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    // MARK: Geometry

    private var imageSize: CGSize {
        guard let image else { return .zero }
        return CGSize(width: image.width, height: image.height)
    }

    /// View points per remote pixel.
    private var scale: CGFloat {
        let size = imageSize
        guard size.width > 0, size.height > 0 else { return 1 }
        let x = bounds.width / size.width, y = bounds.height / size.height
        return (fills ? max(x, y) : min(x, y)) * zoom
    }

    /// Fill only when the display and the desktop face the same way: a
    /// landscape desktop filled onto a portrait phone would show a third of it.
    private var fills: Bool {
        let size = imageSize
        return fillScreen && (bounds.width >= bounds.height) == (size.width >= size.height)
    }

    private var origin: CGPoint {
        let size = imageSize
        return CGPoint(x: (bounds.width - size.width * scale) / 2 + pan.x,
                       y: (bounds.height - size.height * scale) / 2 + pan.y)
    }

    private func clampPan() {
        let size = imageSize
        let spareX = max(0, (size.width * scale - bounds.width) / 2)
        let spareY = max(0, (size.height * scale - bounds.height) / 2)
        pan.x = min(max(pan.x, -spareX), spareX)
        // The bottom of the desktop can rise above the keyboard.
        pan.y = min(max(pan.y, -spareY - bottomInset), spareY)
    }

    /// Pans a zoomed view so the cursor stays inside a margin of the screen.
    private func followCursor(margin fraction: CGFloat = 0.2) {
        let visible = max(bounds.height - bottomInset, 1)
        let margin = min(bounds.width, visible) * fraction
        let p = CGPoint(x: origin.x + cursor.x * scale, y: origin.y + cursor.y * scale)
        if p.x < margin { pan.x += margin - p.x } else if p.x > bounds.width - margin { pan.x -= p.x - (bounds.width - margin) }
        if p.y < margin { pan.y += margin - p.y } else if p.y > visible - margin { pan.y -= p.y - (visible - margin) }
        clampPan()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        clampPan()
        layoutScreen()
    }

    private func layoutScreen() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let size = imageSize
        imageLayer.frame = CGRect(origin: origin, size: CGSize(width: size.width * scale, height: size.height * scale))
        cursorLayer.position = CGPoint(x: origin.x + cursor.x * scale, y: origin.y + cursor.y * scale)
        cursorLayer.isHidden = image == nil
        CATransaction.commit()
    }

    private func place(at point: CGPoint) {
        let size = imageSize
        guard size.width > 0 else { return }
        cursor.x = min(max((point.x - origin.x) / scale, 0), size.width - 1)
        cursor.y = min(max((point.y - origin.y) / scale, 0), size.height - 1)
    }

    private func move(by delta: CGPoint) {
        let size = imageSize
        guard size.width > 0 else { return }
        // Faster finger movement travels further, like a trackpad.
        let gain = (1 + min(hypot(delta.x, delta.y) / 12, 1.5)) / scale
        cursor.x = min(max(cursor.x + delta.x * gain, 0), size.width - 1)
        cursor.y = min(max(cursor.y + delta.y * gain, 0), size.height - 1)
    }

    private func sendCursor() {
        model?.pointer(x: Int(cursor.x), y: Int(cursor.y))
        followCursor()
        layoutScreen()
    }

    private func click(_ button: Int) {
        model?.button(button, pressed: true, x: Int(cursor.x), y: Int(cursor.y))
        model?.button(button, pressed: false, x: Int(cursor.x), y: Int(cursor.y))
        followCursor()
        layoutScreen()
    }

    // MARK: Mouse and trackpad

    @objc private func hovered(_ recognizer: UIHoverGestureRecognizer) {
        guard recognizer.state == .began || recognizer.state == .changed else { return }
        pointerMoved(to: recognizer.location(in: self))
    }

    private func pointerMoved(to point: CGPoint) {
        guard image != nil else { return }
        place(at: point)
        model?.pointer(x: Int(cursor.x), y: Int(cursor.y))
        // A cropped or zoomed screen scrolls when the pointer reaches its edge.
        followCursor(margin: 0.03)
        layoutScreen()
    }

    @objc private func wheelScrolled(_ recognizer: UIPanGestureRecognizer) {
        guard recognizer.state == .changed else { return }
        let delta = recognizer.translation(in: self).y
        recognizer.setTranslation(.zero, in: self)
        // About one wheel notch per 24 pt of trackpad travel or wheel turn.
        model?.scroll(Double(delta / 24))
    }

    private func pointerButton(_ event: UIEvent?) -> Int {
        guard let mask = event?.buttonMask else { return 0 }
        if mask.contains(.secondary) { return 1 }
        if mask.contains(.button(3)) { return 2 }
        return 0
    }

    private func pointerBegan(_ touch: UITouch, _ event: UIEvent?) {
        let button = pointerButton(event)
        pointerButtons[ObjectIdentifier(touch)] = button
        place(at: touch.location(in: self))
        model?.button(button, pressed: true, x: Int(cursor.x), y: Int(cursor.y))
        layoutScreen()
    }

    private func pointerEnded(_ touch: UITouch) {
        guard let button = pointerButtons.removeValue(forKey: ObjectIdentifier(touch)) else { return }
        place(at: touch.location(in: self))
        model?.button(button, pressed: false, x: Int(cursor.x), y: Int(cursor.y))
        layoutScreen()
    }

    // MARK: Touches

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        let pointer = touches.filter { $0.type == .indirectPointer }
        for touch in pointer { pointerBegan(touch, event) }
        let fingers = touches.subtracting(pointer)
        if !fingers.isEmpty { fingersBegan(fingers) }
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        let pointer = touches.filter { $0.type == .indirectPointer }
        if let touch = pointer.first { pointerMoved(to: touch.location(in: self)) }
        let fingers = touches.subtracting(pointer)
        if !fingers.isEmpty { fingersMoved(fingers) }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        let pointer = touches.filter { $0.type == .indirectPointer }
        for touch in pointer { pointerEnded(touch) }
        let fingers = touches.subtracting(pointer)
        if !fingers.isEmpty { finish(fingers, cancelled: false) }
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        let pointer = touches.filter { $0.type == .indirectPointer }
        for touch in pointer { pointerEnded(touch) }
        let fingers = touches.subtracting(pointer)
        if !fingers.isEmpty { finish(fingers, cancelled: true) }
    }

    private func fingersBegan(_ touches: Set<UITouch>) {
        self.touches.formUnion(touches)
        if self.touches.count == 1, !multiTouch {
            let t = touches.first!
            downPoint = t.location(in: self); lastPoint = downPoint
            moved = false; armed = false; dragging = false
            holdTimer?.invalidate()
            holdTimer = Timer.scheduledTimer(withTimeInterval: 0.45, repeats: false) { [weak self] _ in self?.holdBegan() }
        } else if self.touches.count >= 2 {
            holdTimer?.invalidate()
            if !multiTouch {
                multiTouch = true; multiStart = Date(); multiMode = .undecided
            }
            if dragging { model?.button(0, pressed: false, x: Int(cursor.x), y: Int(cursor.y)) }
            dragging = false; armed = false
            (lastDistance, lastFocusY) = pairMetrics()
        }
    }

    private func holdBegan() {
        guard !moved, !multiTouch, !touches.isEmpty else { return }
        armed = true
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        if !touchpadMode {
            place(at: downPoint)
            sendCursor()
        }
    }

    private func pairMetrics() -> (CGFloat, CGFloat) {
        let points = touches.prefix(2).map { $0.location(in: self) }
        guard points.count == 2 else { return (lastDistance, lastFocusY) }
        return (hypot(points[0].x - points[1].x, points[0].y - points[1].y), (points[0].y + points[1].y) / 2)
    }

    private func fingersMoved(_ touches: Set<UITouch>) {
        if multiTouch {
            guard self.touches.count >= 2 else { return }
            let (distance, focusY) = pairMetrics()
            let dd = distance - lastDistance
            let dy = focusY - lastFocusY
            if multiMode == .undecided, abs(dd) + abs(dy) > 8 {
                multiMode = abs(dd) > abs(dy) ? .pinch : .scroll
            }
            switch multiMode {
            case .pinch where lastDistance > 0:
                // Zoom around the cursor so the point being worked on stays put.
                let before = CGPoint(x: origin.x + cursor.x * scale, y: origin.y + cursor.y * scale)
                zoom *= distance / lastDistance
                pan.x += before.x - (origin.x + cursor.x * scale)
                pan.y += before.y - (origin.y + cursor.y * scale)
                clampPan(); layoutScreen()
            case .scroll:
                // About one wheel step per 30 pt; fingers up scroll the content down.
                model?.scroll(Double(dy / 30))
            default: break
            }
            lastDistance = distance; lastFocusY = focusY
            return
        }
        guard let t = touches.first else { return }
        let p = t.location(in: self)
        // A fingertip rolls as it taps: in direct mode a tap may slip further
        // before it counts as a slide.
        let limit: CGFloat = touchpadMode || armed ? 8 : 16
        if !moved, hypot(p.x - downPoint.x, p.y - downPoint.y) > limit {
            moved = true
            holdTimer?.invalidate()
            if armed {
                // Held, then slid: drag with the left button from where it was held.
                if !touchpadMode { place(at: downPoint) }
                dragging = true
                model?.button(0, pressed: true, x: Int(cursor.x), y: Int(cursor.y))
            }
        }
        if moved {
            if touchpadMode { move(by: CGPoint(x: p.x - lastPoint.x, y: p.y - lastPoint.y)) } else { place(at: p) }
            sendCursor()
        }
        lastPoint = p
    }

    private func finish(_ ended: Set<UITouch>, cancelled: Bool) {
        self.touches.subtract(ended)
        guard self.touches.isEmpty else {
            (lastDistance, lastFocusY) = pairMetrics()
            return
        }
        holdTimer?.invalidate()
        let quick = Date().timeIntervalSince(multiStart) < 0.3
        if dragging {
            model?.button(0, pressed: false, x: Int(cursor.x), y: Int(cursor.y))
        } else if cancelled {
            // Nothing was pressed.
        } else if multiTouch {
            if multiMode == .undecided, quick { click(1) }
        } else if !moved {
            // Where the finger came down, not where it rolled to as it lifted.
            if !touchpadMode { place(at: downPoint) }
            click(armed ? 1 : 0)
        }
        dragging = false; armed = false
        multiTouch = false
    }

    // MARK: Keyboard

    override var canBecomeFirstResponder: Bool { true }
    var hasText: Bool { true }
    var autocorrectionType: UITextAutocorrectionType = .no
    var autocapitalizationType: UITextAutocapitalizationType = .none
    var spellCheckingType: UITextSpellCheckingType = .no
    var smartQuotesType: UITextSmartQuotesType = .no
    var smartDashesType: UITextSmartDashesType = .no

    func insertText(_ text: String) {
        if text == "\n" { model?.key(.enter) } else { model?.keyboardText(text) }
        keyBar.refresh()
    }

    /// The keys a phone's keyboard lacks sit on top of it. A hardware keyboard has them itself.
    override var inputAccessoryView: UIView? {
        GCKeyboard.coalesced == nil ? keyBar : nil
    }

    func deleteBackward() {
        model?.key(.backspace)
        keyBar.refresh()
    }

    // MARK: Hardware keyboard

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        var system = Set<UIPress>()
        for press in presses {
            guard let key = press.key, let model, let mapped = HardwareKeyboard.key(key.keyCode),
                  // ⌘V pastes this device's clipboard on the computer (see paste(_:)).
                  !(key.modifierFlags.contains(.command) && key.charactersIgnoringModifiers.lowercased() == "v")
            else {
                system.insert(press)
                if let code = press.key?.keyCode { systemPresses.insert(code) }
                continue
            }
            let usage = key.keyCode.rawValue
            model.hardwareKey(usage: usage, key: mapped, characters: key.characters,
                              unmodified: key.charactersIgnoringModifiers, down: true)
            if mapped.modifier == nil { startRepeat(usage) }
        }
        if !system.isEmpty { super.pressesBegan(system, with: event) }
    }

    override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        endPresses(presses, with: event, cancelled: false)
    }

    override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        endPresses(presses, with: event, cancelled: true)
    }

    private func endPresses(_ presses: Set<UIPress>, with event: UIPressesEvent?, cancelled: Bool) {
        var system = Set<UIPress>()
        for press in presses {
            guard let key = press.key, !systemPresses.contains(key.keyCode) else {
                system.insert(press)
                if let code = press.key?.keyCode { systemPresses.remove(code) }
                continue
            }
            let usage = key.keyCode.rawValue
            repeatTimers.removeValue(forKey: usage)?.invalidate()
            if let mapped = HardwareKeyboard.key(key.keyCode) {
                model?.hardwareKey(usage: usage, key: mapped, characters: "", unmodified: "", down: false)
            }
        }
        guard !system.isEmpty else { return }
        if cancelled { super.pressesCancelled(system, with: event) } else { super.pressesEnded(system, with: event) }
    }

    private func startRepeat(_ usage: Int) {
        repeatTimers[usage]?.invalidate()
        repeatTimers[usage] = Timer.scheduledTimer(withTimeInterval: 0.45, repeats: false) { [weak self] _ in
            self?.beginRepeating(usage)
        }
    }

    private func beginRepeating(_ usage: Int) {
        guard repeatTimers[usage] != nil else { return }
        repeatTimers[usage] = Timer.scheduledTimer(withTimeInterval: 0.035, repeats: true) { [weak self] _ in
            self?.repeatTick(usage)
        }
    }

    private func repeatTick(_ usage: Int) {
        model?.repeatKey(usage: usage)
    }

    // MARK: Clipboard

    override func canPerformAction(_ action: Selector, withSender sender: Any?) -> Bool {
        action == #selector(paste(_:)) && UIPasteboard.general.hasStrings
    }

    /// ⌘V or the edit menu: put this device's text on the computer and paste it there.
    override func paste(_ sender: Any?) {
        guard let text = UIPasteboard.general.string, !text.isEmpty else { return }
        model?.sendClipboard(text, paste: true)
    }
}

extension RemoteScreenView: UIPointerInteractionDelegate {
    /// The remote cursor is drawn instead of the iPad pointer.
    func pointerInteraction(_ interaction: UIPointerInteraction, styleFor region: UIPointerRegion) -> UIPointerStyle? {
        .hidden()
    }
}
