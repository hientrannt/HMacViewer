//! One browser's WebSocket: checks the access code, opens the session and
//! then passes input one way and the screen the other.
//!
//! Browser to gateway, JSON text:
//!   {"t":"connect","code":…,"id":…,"password":…,"w":…,"h":…,"lang":…}
//!   {"t":"m","x":…,"y":…}                     pointer moved
//!   {"t":"b","b":0|1|2,"d":bool,"x":…,"y":…}  button
//!   {"t":"w","s":steps}                       wheel, positive up
//!   {"t":"k","vk":…,"scan":…,"ch":…,"d":bool,"sys":bool}
//!   {"t":"text","s":…}   {"t":"clip","s":…}   {"t":"detail","v":"fast"|"sharp"}
//!
//! Gateway to browser, JSON text: hello, status, screen, viewonly, chat,
//! clipboard, check (a security check page to open), error (with a code the
//! page translates) and closed. Binary: one changed rectangle (frames::message).

use std::collections::HashMap;
use std::net::{IpAddr, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tungstenite::{Message, WebSocket};

use crate::frames::{self, Detail, Differ};
use crate::source::{Demo, Event, Source, Ultra};

/// Wrong access codes allowed per address before it has to wait.
const MAX_FAILURES: u32 = 5;
const FAILURE_WINDOW: Duration = Duration::from_secs(300);
/// The browser must send `connect` within this time.
const LOGIN_TIMEOUT: Duration = Duration::from_secs(120);
/// At most this often the screen is compared and sent.
const FRAME_INTERVAL: Duration = Duration::from_millis(40);
const PING_INTERVAL: Duration = Duration::from_secs(20);
/// A browser that is silent this long is gone.
const SILENCE_LIMIT: Duration = Duration::from_secs(60);
const MAX_TEXT: usize = 4096;
const MAX_CLIPBOARD: usize = 256 * 1024;

pub struct Context {
    pub code: String,
    pub demo: bool,
    failures: Mutex<HashMap<IpAddr, (u32, Instant)>>,
    /// The running session's stop flag: the gateway has one identity, so one
    /// session at a time, and a new one replaces the old.
    active: Mutex<Option<Arc<AtomicBool>>>,
}

impl Context {
    pub fn new(code: String, demo: bool) -> Self {
        Context { code, demo, failures: Mutex::default(), active: Mutex::default() }
    }

    fn blocked(&self, client: IpAddr) -> bool {
        let mut failures = self.failures.lock().unwrap();
        failures.retain(|_, (_, since)| since.elapsed() < FAILURE_WINDOW);
        failures.get(&client).is_some_and(|(count, _)| *count >= MAX_FAILURES)
    }

    fn failed(&self, client: IpAddr) {
        let mut failures = self.failures.lock().unwrap();
        let entry = failures.entry(client).or_insert((0, Instant::now()));
        entry.0 += 1;
    }

    /// Stops the session before this one and returns this one's stop flag.
    fn take_over(&self) -> Arc<AtomicBool> {
        let stop = Arc::new(AtomicBool::new(false));
        if let Some(previous) = self.active.lock().unwrap().replace(stop.clone()) {
            previous.store(true, Ordering::SeqCst);
        }
        stop
    }
}

/// Compares without stopping at the first difference.
fn same_code(given: &str, expected: &str) -> bool {
    let (a, b) = (given.as_bytes(), expected.as_bytes());
    let mut diff = a.len() ^ b.len();
    for i in 0..a.len().max(b.len()) {
        diff |= (*a.get(i).unwrap_or(&0) ^ *b.get(i).unwrap_or(&0)) as usize;
    }
    diff == 0 && !expected.is_empty()
}

fn is_timeout(error: &tungstenite::Error) -> bool {
    matches!(error, tungstenite::Error::Io(e)
        if matches!(e.kind(), std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut))
}

fn send(ws: &mut WebSocket<TcpStream>, value: Value) -> bool {
    ws.send(Message::text(value.to_string())).is_ok()
}

fn int(value: &Value, key: &str) -> Option<i64> {
    let v = value.get(key)?;
    v.as_i64().or_else(|| v.as_f64().filter(|f| f.is_finite()).map(|f| f.round() as i64))
}

fn coordinate(value: &Value, key: &str) -> i32 {
    int(value, key).unwrap_or(0).clamp(-32768, 32767) as i32
}

/// The browser's request to connect, once its access code is right.
struct Login {
    id: String,
    password: String,
    screen: (u32, u32),
    language: String,
}

/// Waits for `connect` with the right code. None when the browser left, took
/// too long or has to wait after too many wrong codes.
fn login(ws: &mut WebSocket<TcpStream>, ctx: &Context, client: IpAddr) -> Option<Login> {
    let started = Instant::now();
    loop {
        if started.elapsed() > LOGIN_TIMEOUT {
            return None;
        }
        let text = match ws.read() {
            Ok(Message::Text(t)) => t,
            Ok(Message::Close(_)) => return None,
            Ok(_) => continue,
            Err(e) if is_timeout(&e) => continue,
            Err(_) => return None,
        };
        let Ok(value) = serde_json::from_str::<Value>(&text) else { continue };
        if value["t"] != "connect" {
            continue;
        }
        if ctx.blocked(client) {
            send(ws, json!({"t": "error", "code": "blocked", "text": "Too many wrong access codes. Try again in a few minutes."}));
            return None;
        }
        if !same_code(value["code"].as_str().unwrap_or(""), &ctx.code) {
            ctx.failed(client);
            std::thread::sleep(Duration::from_secs(1));
            if !send(ws, json!({"t": "error", "code": "code", "text": "The access code is wrong."})) {
                return None;
            }
            continue;
        }
        let side = |key: &str, fallback: u32| int(&value, key).map_or(fallback, |v| v.clamp(320, 8192) as u32);
        return Some(Login {
            id: value["id"].as_str().unwrap_or("").chars().filter(|c| !c.is_whitespace()).collect(),
            password: value["password"].as_str().unwrap_or("").to_string(),
            screen: (side("w", 1920), side("h", 1080)),
            language: if value["lang"] == "vi" { "vi".into() } else { "en".into() },
        });
    }
}

/// Applies one message from the browser. False when it asks to end the session.
fn handle(source: &mut dyn Source, value: &Value, detail: &mut Detail, differ: &mut Differ) -> bool {
    match value["t"].as_str().unwrap_or("") {
        "m" => source.pointer(coordinate(value, "x"), coordinate(value, "y")),
        "b" => {
            if let Some(button) = int(value, "b").filter(|b| (0..=2).contains(b)) {
                source.button(button as u8, value["d"] == true, coordinate(value, "x"), coordinate(value, "y"));
            }
        }
        "w" => {
            if let Some(steps) = value["s"].as_f64() {
                source.scroll(steps as f32);
            }
        }
        "k" => {
            let field = |key: &str, max: i64| int(value, key).filter(|v| (0..=max).contains(v));
            if let (Some(vk), Some(scan), Some(ch)) = (field("vk", 0xff), field("scan", 0xffff), field("ch", 0xffff)) {
                source.key(vk as u8, scan as u16, ch as u16, value["d"] == true, value["sys"] == true);
            }
        }
        "text" => {
            if let Some(text) = value["s"].as_str().filter(|t| t.len() <= MAX_TEXT) {
                source.text(text);
            }
        }
        "clip" => {
            if let Some(text) = value["s"].as_str().filter(|t| !t.is_empty() && t.len() <= MAX_CLIPBOARD) {
                source.clipboard(text);
            }
        }
        "detail" => {
            let fast = value["v"] == "fast";
            *detail = if fast { Detail::Fast } else { Detail::Sharp };
            source.quality(if fast { 30 } else { 70 });
            // Everything on the screen is sent again at the new detail.
            differ.reset();
        }
        "bye" => return false,
        _ => {}
    }
    true
}

/// Runs one browser connection to its end.
pub fn serve(mut ws: WebSocket<TcpStream>, ctx: &Context, client: IpAddr) {
    let _ = ws.get_ref().set_read_timeout(Some(Duration::from_millis(250)));
    let _ = ws.get_ref().set_write_timeout(Some(Duration::from_secs(15)));
    if !send(&mut ws, json!({"t": "hello", "demo": ctx.demo, "version": env!("CARGO_PKG_VERSION")})) {
        return;
    }
    let Some(login) = login(&mut ws, ctx, client) else {
        let _ = ws.close(None);
        return;
    };
    let stop = ctx.take_over();
    let mut source: Box<dyn Source> = if ctx.demo {
        Box::new(Demo::new())
    } else {
        // Let a session this one replaces leave the ID server first.
        std::thread::sleep(Duration::from_millis(300));
        match Ultra::connect(&login.id, &login.password, login.screen, 70) {
            Ok(session) => Box::new(session),
            Err(reason) => {
                send(&mut ws, json!({"t": "closed", "text": reason}));
                let _ = ws.close(None);
                return;
            }
        }
    };
    eprintln!("session started for {client}");
    let _ = ws.get_ref().set_read_timeout(Some(Duration::from_millis(10)));

    let (mut pixels, mut differ, mut detail) = (Vec::new(), Differ::default(), Detail::Sharp);
    let mut size = (0usize, 0usize);
    let (mut last_frame, mut last_ping, mut last_heard) = (Instant::now(), Instant::now(), Instant::now());
    'session: loop {
        if stop.load(Ordering::SeqCst) {
            send(&mut ws, json!({"t": "error", "code": "replaced", "text": "The session was opened somewhere else."}));
            break;
        }
        // Everything the browser sent since the last round.
        for _ in 0..256 {
            match ws.read() {
                Ok(Message::Text(text)) => {
                    last_heard = Instant::now();
                    if let Ok(value) = serde_json::from_str::<Value>(&text) {
                        if !handle(source.as_mut(), &value, &mut detail, &mut differ) {
                            break 'session;
                        }
                    }
                }
                Ok(Message::Close(_)) => break 'session,
                Ok(_) => last_heard = Instant::now(),
                Err(e) if is_timeout(&e) => break,
                Err(_) => break 'session,
            }
        }
        while let Some(event) = source.poll() {
            let message = match event {
                Event::Status(text) => json!({"t": "status", "text": text}),
                Event::Screen(w, h) => {
                    differ.reset();
                    json!({"t": "screen", "w": w, "h": h})
                }
                Event::ViewOnly(on) => json!({"t": "viewonly", "on": on}),
                Event::Chat(text) => json!({"t": "chat", "text": text}),
                Event::Clipboard(text) => json!({"t": "clipboard", "text": text}),
                Event::Closed(reason) => {
                    // UltraViewer can answer the registration with a security check.
                    if let Some(check) = linuxviewer::verification::pending() {
                        send(&mut ws, json!({"t": "check", "url": check.page_url(&login.language)}));
                    }
                    send(&mut ws, json!({"t": "closed", "text": reason}));
                    break 'session;
                }
            };
            if !send(&mut ws, message) {
                break 'session;
            }
        }
        if last_frame.elapsed() >= FRAME_INTERVAL {
            let fresh = match source.frame(&mut pixels) {
                Some((w, h)) => {
                    size = (w as usize, h as usize);
                    true
                }
                None => false,
            };
            // A change of detail resends the screen without a new frame.
            if (fresh || differ.is_empty()) && !pixels.is_empty() && pixels.len() == size.0 * size.1 {
                for rect in differ.update(&pixels, size.0, size.1) {
                    let Some(image) = frames::jpeg(&pixels, size.0, rect, detail) else { continue };
                    if ws.send(Message::binary(frames::message(rect, &image))).is_err() {
                        break 'session;
                    }
                }
            }
            last_frame = Instant::now();
        }
        if last_ping.elapsed() >= PING_INTERVAL {
            last_ping = Instant::now();
            if ws.send(Message::Ping(Default::default())).is_err() {
                break;
            }
        }
        if last_heard.elapsed() >= SILENCE_LIMIT {
            break;
        }
    }
    source.close();
    let _ = ws.close(None);
    let _ = ws.flush();
    eprintln!("session ended for {client}");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn access_code_must_match_exactly() {
        assert!(same_code("abc123", "abc123"));
        for wrong in ["", "abc12", "abc1234", "ABC123", "abc124"] {
            assert!(!same_code(wrong, "abc123"), "{wrong}");
        }
        assert!(!same_code("", ""), "an empty code never matches");
    }

    #[test]
    fn wrong_codes_block_an_address_and_only_it() {
        let ctx = Context::new("code".into(), true);
        let (a, b): (IpAddr, IpAddr) = ("203.0.113.5".parse().unwrap(), "203.0.113.6".parse().unwrap());
        for _ in 0..MAX_FAILURES - 1 {
            ctx.failed(a);
        }
        assert!(!ctx.blocked(a));
        ctx.failed(a);
        assert!(ctx.blocked(a));
        assert!(!ctx.blocked(b));
    }

    #[test]
    fn a_new_session_stops_the_one_before() {
        let ctx = Context::new("code".into(), true);
        let first = ctx.take_over();
        assert!(!first.load(Ordering::SeqCst));
        let second = ctx.take_over();
        assert!(first.load(Ordering::SeqCst));
        assert!(!second.load(Ordering::SeqCst));
    }

    #[test]
    fn browser_messages_reach_the_screen() {
        let mut demo = Demo::new();
        let (mut detail, mut differ, mut frame) = (Detail::Sharp, Differ::default(), Vec::new());
        let mut apply = |demo: &mut Demo, text: &str| {
            handle(demo, &serde_json::from_str(text).unwrap(), &mut detail, &mut differ)
        };
        assert!(apply(&mut demo, r#"{"t":"m","x":300.4,"y":200}"#));
        demo.frame(&mut frame).unwrap();
        assert_eq!(frame[200 * 1280 + 300], Demo::POINTER);
        assert!(apply(&mut demo, r#"{"t":"b","b":0,"d":true,"x":300,"y":200}"#));
        assert!(apply(&mut demo, r#"{"t":"b","b":0,"d":false,"x":300,"y":200}"#));
        assert!(apply(&mut demo, r#"{"t":"m","x":900,"y":600}"#));
        assert!(apply(&mut demo, r#"{"t":"text","s":"xin chào"}"#));
        demo.frame(&mut frame).unwrap();
        assert_eq!(frame[200 * 1280 + 300], Demo::LEFT_CLICK);
        assert_eq!(frame[15 * 1280 + 15 + 7 * 20], Demo::TYPED, "eight characters typed");
        // Out of range or malformed input is dropped, not applied.
        for bad in [r#"{"t":"b","b":7,"d":true,"x":1,"y":1}"#, r#"{"t":"k","vk":999,"scan":0,"ch":0,"d":true}"#,
                    r#"{"t":"w","s":"up"}"#, r#"{"t":"nothing"}"#, r#"{}"#] {
            assert!(apply(&mut demo, bad), "{bad}");
        }
        assert_eq!(demo.frame(&mut frame), None, "nothing changed");
        assert!(!apply(&mut demo, r#"{"t":"bye"}"#));
        assert!(apply(&mut demo, r#"{"t":"detail","v":"fast"}"#));
        assert_eq!(detail, Detail::Fast);
    }
}
