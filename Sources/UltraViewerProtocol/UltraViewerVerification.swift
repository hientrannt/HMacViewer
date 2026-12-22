import Foundation

/// UltraViewer's security check (the Windows client's frmCaptcha), shared by
/// the viewer and host sessions.
///
/// The ID server can answer registration with command `60:<esc>:<extra>`.
/// The Windows client (frmMain, around 0x6769b7) then opens
/// `…/api/enter_captcha.aspx?lang=<CurrentLanguageBrief>&version=<App version>
/// &extra=<extra>&esc=<esc>` in a web view. The page answers through
/// `window.external.FromJS_CaptchaCorrect(a, b)` or by including
/// `//captcha_correct::a::b||` in the page (VChatBrowser.ManualGetCaptchaCorrectResponse).
/// The callback at 0x7d4880 keeps `b`, and every later registration sends it as
/// field 27 until another check replaces it.
public enum UltraViewerVerification {
    public static let message = "UltraViewer is asking for a security check. Complete it to continue."

    public struct Challenge: Sendable, Equatable {
        public var esc: String
        public var extra: String
        public init(esc: String, extra: String) { self.esc = esc; self.extra = extra }

        /// Fields of the decrypted `60:` system command; missing fields stay empty.
        public init?(command payload: Data) {
            guard payload.starts(with: Data("60".utf8)), payload.count == 2 || payload[payload.startIndex + 2] == 58 else {
                return nil
            }
            let fields = String(decoding: payload, as: UTF8.self).split(separator: ":", omittingEmptySubsequences: false)
            esc = fields.count > 1 ? String(fields[1]) : ""
            extra = fields.count > 2 ? String(fields[2]) : ""
        }

        /// The page the Windows client opens. HTTPS reaches the same page.
        public func pageURL(language: String, clientVersion: String) -> URL? {
            func value(_ text: String) -> String {
                // esc is Base64: a raw "+" reaches ASP.NET as a space and "=" or "&"
                // split the query, so the page answers for a different esc and the ID
                // server asks again (#31). Encode everything but unreserved characters.
                let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
                return text.addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
            }
            return URL(string: "https://www.ultraviewer.net/api/enter_captcha.aspx?lang=\(value(language))"
                + "&version=\(value(clientVersion))&extra=\(value(extra))&esc=\(value(esc))")
        }
    }

    static let pageMarker = "//captcha_correct::"

    /// The answer the page left in its HTML, read like ManualGetCaptchaCorrectResponse.
    /// The page's own script can hold the marker as a template
    /// (`"//captcha_correct::" + a + "::" + b + "||"`) before anything is
    /// answered; such code is skipped so it is never sent as the answer, which
    /// made the ID server ask again in a loop.
    public static func answer(inPage html: String) -> String? {
        var searchStart = html.startIndex
        while let marker = html.range(of: pageMarker, range: searchStart..<html.endIndex) {
            searchStart = marker.upperBound
            var rest = String(html[marker.upperBound...])
            guard let end = rest.range(of: "||") else { continue }
            rest = String(rest[..<end.lowerBound])
            let parts = rest.components(separatedBy: "::")
            guard parts.count == 2 else { continue }
            let first = parts[0].trimmingCharacters(in: .whitespacesAndNewlines)
            let second = parts[1].trimmingCharacters(in: .whitespacesAndNewlines)
            guard isPlainValue(first), isPlainValue(second), let answer = validAnswer(second) else { continue }
            return answer
        }
        return nil
    }

    /// A value the page wrote, not script source around one.
    private static func isPlainValue(_ text: String) -> Bool {
        !text.contains { $0.isWhitespace || "\"'`()[]{};<>\\".contains($0) }
    }

    /// The second callback argument, if registration can carry it as field 27.
    public static func validAnswer(_ text: String) -> String? {
        guard !text.isEmpty, text.utf8.count <= 4096,
              text.utf8.allSatisfy({ (32...126).contains($0) && $0 != 58 }) else { return nil }
        return text
    }
}
