import UIKit

/**
 The keys a phone's keyboard does not have, shown on top of it: Esc, Tab,
 the modifiers, arrows, editing keys and F1-F12.

 Ctrl, Alt, Shift and Win wait for the next key, from this bar or typed on
 the keyboard, so Ctrl then C is Ctrl+C. A second tap takes a modifier back;
 a long press keeps it on until it is tapped again.
 */
final class KeyBar: UIInputView {
    private let model: () -> SessionModel?
    private var modifierButtons: [(SessionModel.BarModifier, UIButton)] = []
    private var keys: [WindowsKey] = []

    init(model: @escaping () -> SessionModel?) {
        self.model = model
        super.init(frame: CGRect(x: 0, y: 0, width: 320, height: 46), inputViewStyle: .keyboard)
        allowsSelfSizing = true
        autoresizingMask = .flexibleWidth

        let row = UIStackView()
        row.axis = .horizontal
        row.spacing = 6
        row.translatesAutoresizingMaskIntoConstraints = false
        let scroll = UIScrollView()
        scroll.showsHorizontalScrollIndicator = false
        scroll.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(row)
        addSubview(scroll)
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 46),
            scroll.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor),
            scroll.topAnchor.constraint(equalTo: topAnchor),
            scroll.bottomAnchor.constraint(equalTo: bottomAnchor),
            row.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor, constant: 6),
            row.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor, constant: -6),
            row.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 5),
            row.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -5),
            row.heightAnchor.constraint(equalTo: scroll.frameLayoutGuide.heightAnchor, constant: -10),
        ])

        func add(_ title: String) -> UIButton {
            var style = UIButton.Configuration.gray()
            style.title = title
            style.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 12, bottom: 0, trailing: 12)
            style.cornerStyle = .medium
            let button = UIButton(configuration: style)
            button.widthAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
            row.addArrangedSubview(button)
            return button
        }
        func key(_ title: String, _ key: WindowsKey) {
            let button = add(title)
            button.tag = keys.count
            keys.append(key)
            button.addTarget(self, action: #selector(keyTapped(_:)), for: .touchUpInside)
        }
        func modifier(_ title: String, _ modifier: SessionModel.BarModifier) {
            let button = add(title)
            button.tag = modifierButtons.count
            modifierButtons.append((modifier, button))
            button.addTarget(self, action: #selector(modifierTapped(_:)), for: .touchUpInside)
            button.addGestureRecognizer(UILongPressGestureRecognizer(target: self, action: #selector(modifierHeld(_:))))
        }

        key("Esc", WindowsKey(virtualKey: 0x1b, scanCode: 0x01, control: 27, direct: .escape))
        key("Tab", WindowsKey(virtualKey: 0x09, scanCode: 0x0f, control: 9, direct: .tab))
        modifier("Ctrl", .control)
        modifier("Alt", .alt)
        modifier("Shift", .shift)
        modifier("Win", .windows)
        key("←", WindowsKey(virtualKey: 0x25, scanCode: 0xe04b, direct: .left))
        key("↓", WindowsKey(virtualKey: 0x28, scanCode: 0xe050, direct: .down))
        key("↑", WindowsKey(virtualKey: 0x26, scanCode: 0xe048, direct: .up))
        key("→", WindowsKey(virtualKey: 0x27, scanCode: 0xe04d, direct: .right))
        key("Del", WindowsKey(virtualKey: 0x2e, scanCode: 0xe053, direct: .delete))
        key("Home", WindowsKey(virtualKey: 0x24, scanCode: 0xe047, direct: .home))
        key("End", WindowsKey(virtualKey: 0x23, scanCode: 0xe04f, direct: .end))
        key("PgUp", WindowsKey(virtualKey: 0x21, scanCode: 0xe049, direct: .pageUp))
        key("PgDn", WindowsKey(virtualKey: 0x22, scanCode: 0xe051, direct: .pageDown))
        // F1-F12 are HID usages 58-69.
        for number in 1...12 {
            if let mapped = UIKeyboardHIDUsage(rawValue: 57 + number).flatMap(HardwareKeyboard.key) {
                key("F\(number)", mapped)
            }
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    @objc private func keyTapped(_ sender: UIButton) {
        UIDevice.current.playInputClick()
        model()?.tap(keys[sender.tag])
        refresh()
    }

    @objc private func modifierTapped(_ sender: UIButton) {
        UIDevice.current.playInputClick()
        model()?.toggle(modifierButtons[sender.tag].0)
        refresh()
    }

    @objc private func modifierHeld(_ recognizer: UILongPressGestureRecognizer) {
        guard recognizer.state == .began, let button = recognizer.view as? UIButton else { return }
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        model()?.lock(modifierButtons[button.tag].0)
        refresh()
    }

    /// Shows which modifiers are waiting (tinted) or locked (filled).
    func refresh() {
        guard let model = model() else { return }
        for (modifier, button) in modifierButtons {
            var style: UIButton.Configuration = model.lockedModifiers.contains(modifier) ? .filled()
                : model.armedModifiers.contains(modifier) ? .tinted() : .gray()
            style.title = button.configuration?.title
            style.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 12, bottom: 0, trailing: 12)
            style.cornerStyle = .medium
            button.configuration = style
        }
    }
}

extension KeyBar: UIInputViewAudioFeedback {
    var enableInputClicksWhenVisible: Bool { true }
}
