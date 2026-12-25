import RemoteCoreKit
import UIKit

/// A physical key as Windows sees it: virtual key, set-1 scan code (E0 keys
/// keep the prefix in the high byte), and the RemoteCore key for VNC/RDP.
struct WindowsKey: Equatable {
    enum Modifier { case shift, control, alt, windows }

    let virtualKey: UInt8
    let scanCode: UInt16
    /// Types a character when no shortcut modifier is held.
    var text = false
    /// Character Windows reports with the key (Enter 13, Tab 9…).
    var control: UInt16?
    /// VNC/RDP key; nil keys go out as their text.
    var direct: DirectKey?
    var modifier: Modifier?

    static let ctrlKey = WindowsKey(virtualKey: 0xa2, scanCode: 0x1d, direct: .control, modifier: .control)
    static let altKey = WindowsKey(virtualKey: 0xa4, scanCode: 0x38, direct: .alt, modifier: .alt)
    static let shiftKey = WindowsKey(virtualKey: 0xa0, scanCode: 0x2a, direct: .shift, modifier: .shift)
    static let windowsKey = WindowsKey(virtualKey: 0x5b, scanCode: 0xe05b, direct: .windows, modifier: .windows)
    static let vKey = WindowsKey(virtualKey: 0x56, scanCode: 0x2f, text: true)
}

/// HID usages of hardware keyboards (iPad Magic Keyboard, Bluetooth and USB
/// keyboards on iPhone) mapped to Windows keys, US positions.
enum HardwareKeyboard {
    static func key(_ usage: UIKeyboardHIDUsage) -> WindowsKey? {
        let code = usage.rawValue
        switch code {
        case 4...29: // a-z
            let scans: [UInt16] = [0x1e, 0x30, 0x2e, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32,
                                   0x31, 0x18, 0x19, 0x10, 0x13, 0x1f, 0x14, 0x16, 0x2f, 0x11, 0x2d, 0x15, 0x2c]
            return WindowsKey(virtualKey: UInt8(0x41 + code - 4), scanCode: scans[code - 4], text: true)
        case 30...38: // 1-9
            return WindowsKey(virtualKey: UInt8(0x31 + code - 30), scanCode: UInt16(0x02 + code - 30), text: true)
        case 39: return WindowsKey(virtualKey: 0x30, scanCode: 0x0b, text: true)
        case 58...67: // F1-F10
            return WindowsKey(virtualKey: UInt8(0x70 + code - 58), scanCode: UInt16(0x3b + code - 58),
                              direct: DirectKey.function(code - 57))
        case 89...97: // keypad 1-9
            let scans: [UInt16] = [0x4f, 0x50, 0x51, 0x4b, 0x4c, 0x4d, 0x47, 0x48, 0x49]
            return WindowsKey(virtualKey: UInt8(0x61 + code - 89), scanCode: scans[code - 89], text: true)
        default:
            return table[code]
        }
    }

    /// The key that types `character` on a US keyboard, whatever Shift does to it.
    static func key(typing character: Character) -> WindowsKey? {
        guard let scalar = character.lowercased().unicodeScalars.first, scalar.isASCII else { return nil }
        let value = Int(scalar.value)
        let usage: Int
        switch value {
        case 0x61...0x7a: usage = 4 + value - 0x61
        case 0x31...0x39: usage = 30 + value - 0x31
        case 0x30: usage = 39
        default:
            guard let found = [" ": 44, "-": 45, "=": 46, "[": 47, "]": 48, "\\": 49, ";": 51, "'": 52,
                               "`": 53, ",": 54, ".": 55, "/": 56][String(scalar)] else { return nil }
            usage = found
        }
        return UIKeyboardHIDUsage(rawValue: usage).flatMap(key)
    }

    private static let table: [Int: WindowsKey] = [
        40: WindowsKey(virtualKey: 0x0d, scanCode: 0x1c, control: 13, direct: .enter),
        41: WindowsKey(virtualKey: 0x1b, scanCode: 0x01, control: 27, direct: .escape),
        42: WindowsKey(virtualKey: 0x08, scanCode: 0x0e, control: 8, direct: .backspace),
        43: WindowsKey(virtualKey: 0x09, scanCode: 0x0f, control: 9, direct: .tab),
        44: WindowsKey(virtualKey: 0x20, scanCode: 0x39, text: true),
        45: WindowsKey(virtualKey: 0xbd, scanCode: 0x0c, text: true),
        46: WindowsKey(virtualKey: 0xbb, scanCode: 0x0d, text: true),
        47: WindowsKey(virtualKey: 0xdb, scanCode: 0x1a, text: true),
        48: WindowsKey(virtualKey: 0xdd, scanCode: 0x1b, text: true),
        49: WindowsKey(virtualKey: 0xdc, scanCode: 0x2b, text: true),
        50: WindowsKey(virtualKey: 0xdc, scanCode: 0x2b, text: true),
        51: WindowsKey(virtualKey: 0xba, scanCode: 0x27, text: true),
        52: WindowsKey(virtualKey: 0xde, scanCode: 0x28, text: true),
        53: WindowsKey(virtualKey: 0xc0, scanCode: 0x29, text: true),
        54: WindowsKey(virtualKey: 0xbc, scanCode: 0x33, text: true),
        55: WindowsKey(virtualKey: 0xbe, scanCode: 0x34, text: true),
        56: WindowsKey(virtualKey: 0xbf, scanCode: 0x35, text: true),
        57: WindowsKey(virtualKey: 0x14, scanCode: 0x3a),
        68: WindowsKey(virtualKey: 0x7a, scanCode: 0x57, direct: .f11),
        69: WindowsKey(virtualKey: 0x7b, scanCode: 0x58, direct: .f12),
        70: WindowsKey(virtualKey: 0x2c, scanCode: 0xe037),
        71: WindowsKey(virtualKey: 0x91, scanCode: 0x46),
        72: WindowsKey(virtualKey: 0x13, scanCode: 0x45),
        73: WindowsKey(virtualKey: 0x2d, scanCode: 0xe052, direct: .insert),
        74: WindowsKey(virtualKey: 0x24, scanCode: 0xe047, direct: .home),
        75: WindowsKey(virtualKey: 0x21, scanCode: 0xe049, direct: .pageUp),
        76: WindowsKey(virtualKey: 0x2e, scanCode: 0xe053, direct: .delete),
        77: WindowsKey(virtualKey: 0x23, scanCode: 0xe04f, direct: .end),
        78: WindowsKey(virtualKey: 0x22, scanCode: 0xe051, direct: .pageDown),
        79: WindowsKey(virtualKey: 0x27, scanCode: 0xe04d, direct: .right),
        80: WindowsKey(virtualKey: 0x25, scanCode: 0xe04b, direct: .left),
        81: WindowsKey(virtualKey: 0x28, scanCode: 0xe050, direct: .down),
        82: WindowsKey(virtualKey: 0x26, scanCode: 0xe048, direct: .up),
        83: WindowsKey(virtualKey: 0x90, scanCode: 0x45),
        84: WindowsKey(virtualKey: 0x6f, scanCode: 0xe035, text: true),
        85: WindowsKey(virtualKey: 0x6a, scanCode: 0x37, text: true),
        86: WindowsKey(virtualKey: 0x6d, scanCode: 0x4a, text: true),
        87: WindowsKey(virtualKey: 0x6b, scanCode: 0x4e, text: true),
        88: WindowsKey(virtualKey: 0x0d, scanCode: 0xe01c, control: 13, direct: .enter),
        98: WindowsKey(virtualKey: 0x60, scanCode: 0x52, text: true),
        99: WindowsKey(virtualKey: 0x6e, scanCode: 0x53, text: true),
        100: WindowsKey(virtualKey: 0xe2, scanCode: 0x56, text: true),
        // Command works as Control, so ⌘C/⌘V/⌘Z do what an iPad user expects.
        224: .ctrlKey,
        225: WindowsKey(virtualKey: 0xa0, scanCode: 0x2a, direct: .shift, modifier: .shift),
        226: WindowsKey(virtualKey: 0xa4, scanCode: 0x38, direct: .alt, modifier: .alt),
        227: .ctrlKey,
        228: WindowsKey(virtualKey: 0xa3, scanCode: 0xe01d, direct: .control, modifier: .control),
        229: WindowsKey(virtualKey: 0xa1, scanCode: 0x36, direct: .shift, modifier: .shift),
        230: WindowsKey(virtualKey: 0xa5, scanCode: 0xe038, direct: .alt, modifier: .alt),
        231: WindowsKey(virtualKey: 0xa3, scanCode: 0xe01d, direct: .control, modifier: .control),
    ]
}
