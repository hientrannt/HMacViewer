//! A computer to control, for trying the gateway end to end without a second
//! machine: it registers with UltraViewer as a host, prints its ID and
//! password, accepts every connection and shows a test screen that draws what
//! the viewer does (a green marker under the pointer, red while the left
//! button is down, a blue dot for each click, a white block per key).
//!
//!   HREMOTE_WEB_DATA=/tmp/test-host cargo run --example test_host

use std::sync::{Arc, Mutex};

use linuxviewer::host::backend::{Backend, Capturer, Injector};
use linuxviewer::host::layout::Rect;
use linuxviewer::host::runner::{self, Frontend, HostHandle};
use linuxviewer::host::Options;
use linuxviewer::input::{InputEvent, KEY_DOWN, SYS_KEY_DOWN, WM_LBUTTONDOWN, WM_LBUTTONUP, WM_MOUSEMOVE};
use linuxviewer::profile::Profile;
use linuxviewer::wire::Result;

const WIDTH: i32 = 800;
const HEIGHT: i32 = 600;

#[derive(Default)]
struct State {
    pointer: (i32, i32),
    down: bool,
    clicks: Vec<(i32, i32)>,
    keys: i32,
}

struct Screen(Arc<Mutex<State>>);

impl Capturer for Screen {
    fn displays(&mut self) -> Result<Vec<Rect>> {
        Ok(vec![Rect { x: 0, y: 0, width: WIDTH, height: HEIGHT }])
    }

    /// RGB555 little-endian, bottom row first.
    fn capture(&mut self, rect: Rect) -> Result<Vec<u8>> {
        let state = self.0.lock().unwrap();
        let mut pixels = vec![(0x20u8, 0x24u8, 0x28u8); (WIDTH * HEIGHT) as usize];
        let mut fill = |x: i32, y: i32, w: i32, h: i32, colour: (u8, u8, u8)| {
            for py in y.max(0)..(y + h).min(HEIGHT) {
                for px in x.max(0)..(x + w).min(WIDTH) {
                    pixels[(py * WIDTH + px) as usize] = colour;
                }
            }
        };
        for i in 0..state.keys.min(36) {
            fill(10 + i * 20, 10, 16, 16, (0xf0, 0xf0, 0xf0));
        }
        for (x, y) in &state.clicks {
            fill(x - 6, y - 6, 12, 12, (0x30, 0x60, 0xf0));
        }
        let marker = if state.down { (0xe0, 0x30, 0x30) } else { (0x00, 0xc0, 0x40) };
        fill(state.pointer.0 - 12, state.pointer.1 - 12, 24, 24, marker);
        let mut out = Vec::with_capacity((rect.width * rect.height * 2) as usize);
        for y in (rect.y..rect.y + rect.height).rev() {
            for x in rect.x..rect.x + rect.width {
                let (r, g, b) = pixels[(y * WIDTH + x) as usize];
                let value = ((r as u16 >> 3) << 10) | ((g as u16 >> 3) << 5) | (b as u16 >> 3);
                out.extend_from_slice(&value.to_le_bytes());
            }
        }
        Ok(out)
    }
}

struct Input(Arc<Mutex<State>>);

impl Injector for Input {
    fn inject(&mut self, event: &InputEvent) -> Result<()> {
        eprintln!("input: {event:?}");
        let mut state = self.0.lock().unwrap();
        match *event {
            InputEvent::Mouse { msg: WM_MOUSEMOVE, x, y, .. } => state.pointer = (x, y),
            InputEvent::Mouse { msg: WM_LBUTTONDOWN, .. } => state.down = true,
            InputEvent::Mouse { msg: WM_LBUTTONUP, .. } => {
                state.down = false;
                let at = state.pointer;
                state.clicks.push(at);
            }
            InputEvent::Key { kind, .. } if kind == KEY_DOWN || kind == SYS_KEY_DOWN => state.keys += 1,
            _ => {}
        }
        Ok(())
    }

    fn release_all(&mut self) {
        self.0.lock().unwrap().down = false;
    }
}

struct Front(HostHandle);

impl Frontend for Front {
    fn registered(&self, id: &str, password: &str) {
        println!("ID {id} PASSWORD {password}");
    }
    fn status(&self, text: &str) {
        eprintln!("status: {text}");
    }
    fn request(&self, viewer_id: &str, name: &str, _auto: Option<bool>) {
        eprintln!("request from {name} ({viewer_id}): accepted");
        self.0.line("y");
    }
    fn connected(&self, viewer_id: &str) {
        eprintln!("connected: {viewer_id}");
    }
    fn ended(&self, reason: &str) {
        eprintln!("ended: {reason}");
    }
}

fn main() {
    let data = std::env::var("HREMOTE_WEB_DATA").unwrap_or_else(|_| "test-host-data".into());
    std::fs::create_dir_all(&data).expect("data folder");
    std::env::set_var("XDG_CONFIG_HOME", &data);
    std::env::set_var("HOME", &data);
    std::env::set_var("LINUXVIEWER_NAME", "HRemote test host");
    let state = Arc::new(Mutex::new(State { pointer: (-100, -100), ..Default::default() }));
    let (handle, channel) = runner::channel();
    let result = Profile::load_or_create_host().and_then(|profile| {
        let backend = Backend { name: "test", capturer: Box::new(Screen(state.clone())), injector: Box::new(Input(state)) };
        runner::serve(&profile.registration, None, backend, &Options::default(), &Front(handle), channel, false)
    });
    if let Err(e) = result {
        eprintln!("host stopped: {e}");
        if let Some(check) = linuxviewer::verification::pending() {
            eprintln!("security check: {}", check.page_url("en"));
        }
        std::process::exit(1);
    }
}
