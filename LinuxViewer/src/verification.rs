//! UltraViewerVerification (Swift): UltraViewer's security check, the Windows
//! client's frmCaptcha.
//!
//! The ID server can answer registration with command `60:<esc>:<extra>`. The
//! Windows client then opens `…/api/enter_captcha.aspx?lang=…&version=…
//! &extra=<extra>&esc=<esc>` in a web view. The page answers through
//! `window.external.FromJS_CaptchaCorrect(a, b)` or by including
//! `//captcha_correct::a::b||` in the page. The client keeps `b`, and every
//! later registration sends it as field 27 until another check replaces it.

use crate::messages::CLIENT_VERSION;
use std::sync::Mutex;

pub const MESSAGE: &str = "UltraViewer is asking for a security check. Complete it to continue.";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Challenge {
    pub esc: String,
    pub extra: String,
}

impl Challenge {
    /// Fields of the plain `60:` system command; missing fields stay empty.
    pub fn parse(payload: &[u8]) -> Option<Self> {
        if !payload.starts_with(b"60") || !(payload.len() == 2 || payload[2] == b':') {
            return None;
        }
        let text = String::from_utf8_lossy(payload);
        let mut fields = text.split(':').skip(1);
        Some(Challenge { esc: fields.next().unwrap_or("").into(), extra: fields.next().unwrap_or("").into() })
    }

    /// The page the Windows client opens. HTTPS reaches the same page.
    pub fn page_url(&self, language: &str) -> String {
        format!("https://www.ultraviewer.net/api/enter_captcha.aspx?lang={}&version={}&extra={}&esc={}",
                query_value(language), query_value(CLIENT_VERSION), query_value(&self.extra), query_value(&self.esc))
    }
}

/// esc is Base64: a raw "+" reaches ASP.NET as a space and "=" or "&" split the
/// query, so the page would answer for a different esc and the ID server would
/// ask again. Everything but unreserved characters is percent-encoded.
fn query_value(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for b in text.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

const PAGE_MARKER: &str = "//captcha_correct::";

/// The answer the page left in its HTML. The page's own script can hold the
/// marker as a template (`"//captcha_correct::" + a + "::" + b + "||"`) before
/// anything is answered; such code is skipped so it is never sent as the answer.
pub fn answer_in_page(html: &str) -> Option<String> {
    let mut rest = html;
    while let Some(at) = rest.find(PAGE_MARKER) {
        rest = &rest[at + PAGE_MARKER.len()..];
        let Some(end) = rest.find("||") else { continue };
        let parts: Vec<&str> = rest[..end].split("::").collect();
        if parts.len() != 2 {
            continue;
        }
        let (first, second) = (parts[0].trim(), parts[1].trim());
        if is_plain_value(first) && is_plain_value(second) {
            if let Some(answer) = valid_answer(second) {
                return Some(answer);
            }
        }
    }
    None
}

/// A value the page wrote, not script source around one.
fn is_plain_value(text: &str) -> bool {
    !text.chars().any(|c| c.is_whitespace() || "\"'`()[]{};<>\\".contains(c))
}

/// The second callback argument, if registration can carry it as field 27.
pub fn valid_answer(text: &str) -> Option<String> {
    let ok = !text.is_empty() && text.len() <= 4096 && text.bytes().all(|b| (32..=126).contains(&b) && b != b':');
    ok.then(|| text.to_string())
}

static ANSWER: Mutex<String> = Mutex::new(String::new());
static PENDING: Mutex<Option<Challenge>> = Mutex::new(None);

/// The last answer, sent with every registration. Kept for this launch only.
pub fn answer() -> String {
    ANSWER.lock().unwrap().clone()
}

/// Stores the answer of a completed check; false if it cannot be sent.
pub fn set_answer(text: &str) -> bool {
    let Some(answer) = valid_answer(text.trim()) else { return false };
    *ANSWER.lock().unwrap() = answer;
    *PENDING.lock().unwrap() = None;
    true
}

/// The check the ID server asked for at the last registration, if it is still open.
pub fn pending() -> Option<Challenge> {
    PENDING.lock().unwrap().clone()
}

pub(crate) fn set_pending(challenge: Option<Challenge>) {
    *PENDING.lock().unwrap() = challenge;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn command_fields_become_the_page_query() {
        let c = Challenge::parse(b"60:Ab12:x9 z").unwrap();
        assert_eq!(c, Challenge { esc: "Ab12".into(), extra: "x9 z".into() });
        assert_eq!(c.page_url("vi"), format!(
            "https://www.ultraviewer.net/api/enter_captcha.aspx?lang=vi&version={CLIENT_VERSION}&extra=x9%20z&esc=Ab12"));
        assert_eq!(Challenge::parse(b"60"), Some(Challenge { esc: "".into(), extra: "".into() }));
        assert_eq!(Challenge::parse(b"60:"), Some(Challenge { esc: "".into(), extra: "".into() }));
        assert_eq!(Challenge::parse(b"600:1"), None);
        assert_eq!(Challenge::parse(b"3:60"), None);
        // The reply UltraViewer sends: Base64 esc, empty extra.
        let live = Challenge::parse(b"60:a+b/c==:").unwrap();
        assert_eq!(live, Challenge { esc: "a+b/c==".into(), extra: "".into() });
        assert!(live.page_url("en").ends_with("&extra=&esc=a%2Bb%2Fc%3D%3D"));
    }

    #[test]
    fn answer_is_read_from_the_page() {
        assert_eq!(answer_in_page("<script>\n//captcha_correct:: first :: tok-123_ABC ||more\n</script>").as_deref(), Some("tok-123_ABC"));
        assert_eq!(answer_in_page("//captcha_correct::only"), None);
        assert_eq!(answer_in_page("<html>no answer</html>"), None);
        let template = "<script>function done(a, b) { document.body.innerHTML += \"//captcha_correct::\" + a + \"::\" + b + \"||\"; }</script>";
        assert_eq!(answer_in_page(template), None);
        assert_eq!(answer_in_page(&format!("{template}<script>\n//captcha_correct::1::Zx9-tok||\n</script>")).as_deref(), Some("Zx9-tok"));
        assert_eq!(answer_in_page("//captcha_correct::' + a + '::' + b + '||"), None);
    }

    #[test]
    fn answer_must_fit_the_registration_field() {
        assert_eq!(valid_answer("abc").as_deref(), Some("abc"));
        assert_eq!(valid_answer(""), None);
        assert_eq!(valid_answer("a:b"), None);
        assert_eq!(valid_answer("é"), None);
    }
}
