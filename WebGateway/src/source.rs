//! The computer a browser controls: an UltraViewer session, or a built-in
//! test screen (`--demo`) that needs no other computer.

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use linuxviewer::chat::ChatEvent;
use linuxviewer::client::{self, ClientEvent, ClientSession, ConnectOptions};
use linuxviewer::input::{self, KEY_DOWN, KEY_UP, SYS_KEY_DOWN, SYS_KEY_UP};
use linuxviewer::profile::Profile;

/// What the computer reports back to the browser.
#[derive(Clone, Debug, PartialEq)]
pub enum Event {
    Status(String),
    /// The screen exists, with this size in pixels.
    Screen(u32, u32),
    ViewOnly(bool),
    Chat(String),
    Clipboard(String),
    Closed(String),
}

pub trait Source: Send {
    fn poll(&mut self) -> Option<Event>;
    /// Copies the screen into `into` if it changed since the last call;
    /// returns its size then.
    fn frame(&mut self, into: &mut Vec<u32>) -> Option<(u32, u32)>;
    fn pointer(&mut self, x: i32, y: i32);
    /// button: 0 left, 1 right, 2 middle.
    fn button(&mut self, button: u8, pressed: bool, x: i32, y: i32);
    /// Wheel steps at the pointer; positive scrolls up.
    fn scroll(&mut self, steps: f32);
    /// A Windows virtual key with its scan code and the character it types (0 if none).
    fn key(&mut self, vk: u8, scan: u16, ch: u16, pressed: bool, system: bool);
    fn text(&mut self, text: &str);
    fn clipboard(&mut self, text: &str);
    /// Display quality asked of the other computer, 1-100.
    fn quality(&mut self, quality: i32);
    fn close(&mut self);
}

/// Pointer state for the mouse messages' flags.
#[derive(Default)]
struct Mouse {
    buttons: u8,
    shift: bool,
    control: bool,
    position: (i32, i32),
    origin: (i32, i32),
    wheel_remainder: f32,
}

impl Mouse {
    fn flags(&self) -> i32 {
        let mut f = 0;
        if self.buttons & 1 != 0 { f |= 0x01; }
        if self.buttons & 2 != 0 { f |= 0x02; }
        if self.shift { f |= 0x04; }
        if self.control { f |= 0x08; }
        if self.buttons & 4 != 0 { f |= 0x10; }
        f
    }

    fn packed(&self) -> i32 {
        input::packed_position(self.position.0 as i16, self.position.1 as i16)
    }

    fn place(&mut self, x: i32, y: i32) {
        self.position = (x + self.origin.0, y + self.origin.1);
    }
}

/// A session with a computer running UltraViewer or HRemote.
pub struct Ultra {
    session: ClientSession,
    events: Arc<Mutex<VecDeque<Event>>>,
    dirty: Arc<AtomicBool>,
    mouse: Mouse,
    /// Whether the partner takes keyboard packets (UltraViewer 6.2.13 or later).
    keyboard: bool,
    quality: i32,
}

impl Ultra {
    /// Starts connecting; progress and failures arrive as events.
    pub fn connect(id: &str, password: &str, screen: (u32, u32), quality: i32) -> Result<Self, String> {
        let profile = Profile::load_or_create().map_err(|e| e.to_string())?;
        let events: Arc<Mutex<VecDeque<Event>>> = Arc::default();
        let dirty = Arc::new(AtomicBool::new(false));
        let (queue, flag) = (events.clone(), dirty.clone());
        // The gateway usually runs in a container, where the partner cannot
        // reach it directly: use the relay only.
        let options = ConnectOptions { local_screen: Some(screen), no_lan_direct: true, ..Default::default() };
        let session = client::connect_with(&profile, id, password, options, Box::new(move |event| {
            let event = match event {
                ClientEvent::Status(s) => Event::Status(s),
                ClientEvent::Connected { width, height } => Event::Screen(width, height),
                ClientEvent::FrameReady => {
                    flag.store(true, Ordering::SeqCst);
                    return;
                }
                ClientEvent::ViewOnly(v) => Event::ViewOnly(v),
                ClientEvent::Chat(ChatEvent::Message(text)) => Event::Chat(text),
                ClientEvent::Clipboard(text) => Event::Clipboard(text),
                ClientEvent::Closed(reason) => Event::Closed(reason),
                _ => return,
            };
            queue.lock().unwrap().push_back(event);
        })).map_err(|e| e.to_string())?;
        session.set_clipboard_sharing(true);
        Ok(Ultra { session, events, dirty, mouse: Mouse::default(), keyboard: false, quality })
    }

    fn send(&self, payloads: Vec<Vec<u8>>) {
        if self.session.is_view_only() {
            return;
        }
        for p in payloads {
            self.session.send_input(p);
        }
    }

    fn apply_quality(&self) {
        self.session.send_command(b"32|||2".to_vec(), false);
        self.session.send_command(format!("31|||{}", self.quality).into_bytes(), false);
    }
}

/// UTF-16LE text, sent with the format flag.
fn unicode(text: &str) -> Vec<u8> {
    text.encode_utf16().flat_map(u16::to_le_bytes).collect()
}

impl Source for Ultra {
    fn poll(&mut self) -> Option<Event> {
        let event = self.events.lock().unwrap().pop_front()?;
        if matches!(event, Event::Screen(..)) {
            self.mouse.origin = self.session.screen.lock().ok()
                .and_then(|r| r.as_ref().map(|r| r.init().origin()))
                .unwrap_or((0, 0));
            self.keyboard = input::supports_binary_keyboard(&self.session.partner_version());
            // As the other viewers do after every screen init: ask for cursor
            // positions, set the quality, and hide the wallpaper to save bandwidth.
            self.session.send_command(b"28|||1".to_vec(), false);
            self.apply_quality();
            self.session.send_command(unicode("23|||0"), true);
            self.dirty.store(true, Ordering::SeqCst);
        }
        Some(event)
    }

    fn frame(&mut self, into: &mut Vec<u32>) -> Option<(u32, u32)> {
        if !self.dirty.swap(false, Ordering::SeqCst) {
            return None;
        }
        let guard = self.session.screen.lock().ok()?;
        let renderer = guard.as_ref()?;
        into.clear();
        into.extend_from_slice(renderer.pixels());
        Some((renderer.width(), renderer.height()))
    }

    fn pointer(&mut self, x: i32, y: i32) {
        self.mouse.place(x, y);
        self.send(vec![input::mouse_move(self.mouse.flags(), self.mouse.position.0, self.mouse.position.1)]);
    }

    fn button(&mut self, button: u8, pressed: bool, x: i32, y: i32) {
        let (msg, bit) = match (button, pressed) {
            (0, true) => (input::WM_LBUTTONDOWN, 1), (0, false) => (input::WM_LBUTTONUP, 1),
            (1, true) => (input::WM_RBUTTONDOWN, 2), (1, false) => (input::WM_RBUTTONUP, 2),
            (2, true) => (input::WM_MBUTTONDOWN, 4), (2, false) => (input::WM_MBUTTONUP, 4),
            _ => return,
        };
        self.mouse.place(x, y);
        let mut out = vec![input::mouse_move(self.mouse.flags(), self.mouse.position.0, self.mouse.position.1)];
        if pressed { self.mouse.buttons |= bit } else { self.mouse.buttons &= !bit }
        out.push(input::mouse_button(msg, self.mouse.flags(), self.mouse.packed()));
        self.send(out);
    }

    fn scroll(&mut self, steps: f32) {
        if !steps.is_finite() {
            return;
        }
        let total = self.mouse.wheel_remainder + steps.clamp(-64.0, 64.0);
        let whole = total.trunc();
        self.mouse.wheel_remainder = total - whole;
        if whole != 0.0 {
            self.send(vec![input::mouse_wheel(input::wheel_wparam((whole * 120.0) as i16, self.mouse.flags() as u16), self.mouse.packed())]);
        }
    }

    fn key(&mut self, vk: u8, scan: u16, ch: u16, pressed: bool, system: bool) {
        match vk {
            0x10 | 0xa0 | 0xa1 => self.mouse.shift = pressed,
            0x11 | 0xa2 | 0xa3 => self.mouse.control = pressed,
            _ => {}
        }
        if !self.keyboard {
            return;
        }
        let kind = match (pressed, system) {
            (true, false) => KEY_DOWN,
            (false, false) => KEY_UP,
            (true, true) => SYS_KEY_DOWN,
            (false, true) => SYS_KEY_UP,
        };
        self.send(vec![input::keyboard(kind, vk, scan, ch, false)]);
    }

    fn text(&mut self, text: &str) {
        if !self.keyboard {
            return;
        }
        // The Windows host loses and repeats characters when a long run of key
        // packets arrives in one burst, so leave a few milliseconds between pairs.
        let packets = input::text_packets(text, false);
        let pairs = packets.len() / 2;
        for (i, pair) in packets.chunks(2).enumerate() {
            self.send(pair.to_vec());
            if i + 1 < pairs {
                std::thread::sleep(Duration::from_millis(5));
            }
        }
    }

    fn clipboard(&mut self, text: &str) {
        if !self.session.is_view_only() {
            let _ = self.session.send_clipboard(text);
        }
    }

    fn quality(&mut self, quality: i32) {
        self.quality = quality.clamp(1, 100);
        self.apply_quality();
    }

    fn close(&mut self) {
        self.session.close();
    }
}

/// A screen that only shows what the browser sends it: a marker under the
/// pointer (red while the left button is down), a dot for every click, one
/// block for every key and typed character. For trying the web page without
/// another computer.
pub struct Demo {
    events: VecDeque<Event>,
    pointer: (i32, i32),
    down: bool,
    clicks: Vec<(i32, i32, u32)>,
    typed: usize,
    scrolled: i32,
    dirty: bool,
}

impl Demo {
    pub const WIDTH: u32 = 1280;
    pub const HEIGHT: u32 = 720;
    pub const BACKGROUND: u32 = 0x20_24_28;
    pub const POINTER: u32 = 0x00_c0_40;
    pub const PRESSED: u32 = 0xe0_30_30;
    pub const LEFT_CLICK: u32 = 0x30_60_f0;
    pub const RIGHT_CLICK: u32 = 0xf0_c0_20;
    pub const TYPED: u32 = 0xf0_f0_f0;
    pub const SCROLLED: u32 = 0xc0_40_c0;

    pub fn new() -> Self {
        let events = [Event::Status("Demo screen".into()), Event::Screen(Self::WIDTH, Self::HEIGHT)].into();
        Demo { events, pointer: (-100, -100), down: false, clicks: Vec::new(), typed: 0, scrolled: 0, dirty: true }
    }

    fn fill(pixels: &mut [u32], x: i32, y: i32, w: i32, h: i32, colour: u32) {
        for py in y.max(0)..(y + h).min(Self::HEIGHT as i32) {
            for px in x.max(0)..(x + w).min(Self::WIDTH as i32) {
                pixels[(py * Self::WIDTH as i32 + px) as usize] = colour;
            }
        }
    }
}

impl Source for Demo {
    fn poll(&mut self) -> Option<Event> {
        self.events.pop_front()
    }

    fn frame(&mut self, into: &mut Vec<u32>) -> Option<(u32, u32)> {
        if !std::mem::take(&mut self.dirty) {
            return None;
        }
        into.clear();
        into.resize((Self::WIDTH * Self::HEIGHT) as usize, Self::BACKGROUND);
        // Typed characters fill the top row, scrolling the row below it.
        for i in 0..self.typed.min(60) as i32 {
            Self::fill(into, 10 + i * 20, 10, 16, 16, Self::TYPED);
        }
        let bar = self.scrolled.clamp(-30, 30);
        Self::fill(into, 640 + bar.min(0) * 20, 40, bar.abs() * 20, 16, Self::SCROLLED);
        for (x, y, colour) in &self.clicks {
            Self::fill(into, x - 6, y - 6, 12, 12, *colour);
        }
        let colour = if self.down { Self::PRESSED } else { Self::POINTER };
        Self::fill(into, self.pointer.0 - 12, self.pointer.1 - 12, 24, 24, colour);
        Some((Self::WIDTH, Self::HEIGHT))
    }

    fn pointer(&mut self, x: i32, y: i32) {
        self.pointer = (x, y);
        self.dirty = true;
    }

    fn button(&mut self, button: u8, pressed: bool, x: i32, y: i32) {
        self.pointer = (x, y);
        if button == 0 {
            self.down = pressed;
        }
        if !pressed && self.clicks.len() < 500 {
            self.clicks.push((x, y, if button == 0 { Self::LEFT_CLICK } else { Self::RIGHT_CLICK }));
        }
        self.dirty = true;
    }

    fn scroll(&mut self, steps: f32) {
        if steps.is_finite() {
            self.scrolled += steps.clamp(-64.0, 64.0).round() as i32;
            self.dirty = true;
        }
    }

    fn key(&mut self, _vk: u8, _scan: u16, _ch: u16, pressed: bool, _system: bool) {
        if pressed {
            self.typed += 1;
            self.dirty = true;
        }
    }

    fn text(&mut self, text: &str) {
        self.typed += text.chars().count();
        self.dirty = true;
    }

    fn clipboard(&mut self, text: &str) {
        // Echoed back, as a computer would after a copy.
        self.events.push_back(Event::Clipboard(text.to_string()));
    }

    fn quality(&mut self, _quality: i32) {}

    fn close(&mut self) {}
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mouse_flags_follow_buttons_and_modifiers() {
        let mut m = Mouse::default();
        assert_eq!(m.flags(), 0);
        m.buttons = 1 | 4;
        m.shift = true;
        assert_eq!(m.flags(), 0x01 | 0x04 | 0x10);
        m.buttons = 2;
        m.shift = false;
        m.control = true;
        assert_eq!(m.flags(), 0x02 | 0x08);
        // Positions are relative to the remote screen's origin.
        m.origin = (-1920, 0);
        m.place(10, 20);
        assert_eq!(m.position, (-1910, 20));
        assert_eq!(m.packed(), input::packed_position(-1910, 20));
    }

    #[test]
    fn demo_draws_what_it_was_sent() {
        let mut d = Demo::new();
        assert_eq!(d.poll(), Some(Event::Status("Demo screen".into())));
        assert_eq!(d.poll(), Some(Event::Screen(1280, 720)));
        assert_eq!(d.poll(), None);
        let mut frame = Vec::new();
        assert_eq!(d.frame(&mut frame), Some((1280, 720)));
        assert_eq!(d.frame(&mut frame), None, "unchanged");
        assert!(frame.iter().all(|p| *p == Demo::BACKGROUND));

        d.pointer(300, 200);
        d.frame(&mut frame).unwrap();
        assert_eq!(frame[200 * 1280 + 300], Demo::POINTER);
        d.button(0, true, 300, 200);
        d.frame(&mut frame).unwrap();
        assert_eq!(frame[200 * 1280 + 300], Demo::PRESSED);
        d.button(0, false, 300, 200);
        d.pointer(600, 400);
        d.text("ab");
        d.key(0x41, 0x1e, 0x61, true, false);
        d.key(0x41, 0x1e, 0x61, false, false);
        d.frame(&mut frame).unwrap();
        assert_eq!(frame[200 * 1280 + 300], Demo::LEFT_CLICK);
        assert_eq!(frame[400 * 1280 + 600], Demo::POINTER);
        assert_eq!(frame[15 * 1280 + 15 + 40], Demo::TYPED, "the third typed block");
        assert_eq!(frame[15 * 1280 + 15 + 60], Demo::BACKGROUND);

        d.clipboard("copied");
        assert_eq!(d.poll(), Some(Event::Clipboard("copied".into())));
    }
}
