//! Hosting: another device views and controls this phone. Kotlin supplies the
//! screen (MediaProjection frames) and performs the input (an accessibility
//! service); the UltraViewer side is linuxviewer's host.

use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

use jni::objects::{JByteBuffer, JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use linuxviewer::host::backend::{Backend, Capturer, Injector};
use linuxviewer::host::layout::Rect;
use linuxviewer::host::runner::{self, Frontend, HostHandle};
use linuxviewer::host::Options;
use linuxviewer::input::InputEvent;
use linuxviewer::profile::Profile;
use linuxviewer::wire::Result;

use crate::{string, SEP};

/// Input events wait here for Kotlin; older ones are dropped past this many.
const MAX_INPUTS: usize = 4096;

struct Screen {
    width: usize,
    height: usize,
    rgb555_bottom_up: Vec<u8>,
}

#[derive(Default)]
struct Shared {
    events: Mutex<VecDeque<String>>,
    screen: Mutex<Option<Screen>>,
    inputs: Mutex<VecDeque<String>>,
    input_ready: Condvar,
}

fn shared() -> &'static Arc<Shared> {
    static SHARED: OnceLock<Arc<Shared>> = OnceLock::new();
    SHARED.get_or_init(Arc::default)
}

static HANDLE: Mutex<Option<HostHandle>> = Mutex::new(None);

fn push_event(line: String) {
    shared().events.lock().unwrap().push_back(line);
}

fn push_input(line: String) {
    let mut queue = shared().inputs.lock().unwrap();
    if queue.len() >= MAX_INPUTS {
        queue.pop_front();
    }
    queue.push_back(line);
    shared().input_ready.notify_one();
}

/// The newest frame Kotlin delivered, as the phone's one display.
struct ScreenCapturer;

impl Capturer for ScreenCapturer {
    fn displays(&mut self) -> Result<Vec<Rect>> {
        let screen = shared().screen.lock().unwrap();
        let s = screen.as_ref().ok_or("This phone's screen is not being captured yet.")?;
        Ok(vec![Rect { x: 0, y: 0, width: s.width as i32, height: s.height as i32 }])
    }

    fn capture(&mut self, rect: Rect) -> Result<Vec<u8>> {
        let screen = shared().screen.lock().unwrap();
        let s = screen.as_ref().ok_or("This phone's screen is not being captured yet.")?;
        let (w, h) = (rect.width.max(0) as usize, rect.height.max(0) as usize);
        if rect.x == 0 && rect.y == 0 && w == s.width && h == s.height {
            return Ok(s.rgb555_bottom_up.clone());
        }
        // The screen was rotated or folded between `displays` and here: fill
        // what overlaps and leave the rest black; the next frame is right again.
        let mut out = vec![0u8; w * h * 2];
        let (cw, ch) = (w.min(s.width), h.min(s.height));
        for row in 0..ch {
            // Both images are bottom-up: keep the top rows aligned.
            let src = (s.height - ch + row) * s.width * 2;
            let dst = (h - ch + row) * w * 2;
            out[dst..dst + cw * 2].copy_from_slice(&s.rgb555_bottom_up[src..src + cw * 2]);
        }
        Ok(out)
    }
}

/// Hands the viewer's mouse and keyboard to Kotlin, which turns them into
/// touches and text through the accessibility service.
struct TouchInjector;

impl Injector for TouchInjector {
    fn inject(&mut self, event: &InputEvent) -> Result<()> {
        push_input(match *event {
            InputEvent::Mouse { msg, x, y, wheel } => format!("m{SEP}{msg}{SEP}{x}{SEP}{y}{SEP}{wheel}"),
            InputEvent::Key { kind, vk, scan: _, ch } => format!("k{SEP}{kind}{SEP}{vk}{SEP}{ch}"),
        });
        Ok(())
    }

    fn release_all(&mut self) {
        push_input("r".into());
    }
}

struct Front;

impl Frontend for Front {
    fn registered(&self, id: &str, password: &str) {
        push_event(format!("I{id}{SEP}{password}"));
    }
    fn status(&self, text: &str) {
        push_event(format!("S{text}"));
    }
    fn request(&self, viewer_id: &str, name: &str, _auto: Option<bool>) {
        push_event(format!("R{viewer_id}{SEP}{name}"));
    }
    fn connected(&self, viewer_id: &str) {
        push_event(format!("C{viewer_id}"));
    }
    fn ended(&self, reason: &str) {
        push_event(format!("E{reason}"));
    }
}

/// Starts hosting in the background; events come through `nativePoll`. An
/// `X` event (with the reason, empty after `nativeStop`) says it has ended.
#[no_mangle]
pub extern "system" fn Java_io_github_hientrannt_hmacviewer_NativeHost_nativeStart(_: JNIEnv, _: JClass) -> jboolean {
    let mut slot = HANDLE.lock().unwrap();
    if slot.is_some() {
        return JNI_TRUE;
    }
    let (handle, channel) = runner::channel();
    *slot = Some(handle);
    drop(slot);
    shared().events.lock().unwrap().clear();
    shared().inputs.lock().unwrap().clear();
    std::thread::spawn(move || {
        let result = Profile::load_or_create_host().and_then(|profile| {
            let backend = Backend { name: "android", capturer: Box::new(ScreenCapturer), injector: Box::new(TouchInjector) };
            runner::serve(&profile.registration, None, backend, &Options::default(), &Front, channel, false)
        });
        *HANDLE.lock().unwrap() = None;
        push_input("r".into());
        push_event(format!("X{}", result.err().map(|e| e.to_string()).unwrap_or_default()));
    });
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_io_github_hientrannt_hmacviewer_NativeHost_nativeRunning(_: JNIEnv, _: JClass) -> jboolean {
    if HANDLE.lock().unwrap().is_some() { JNI_TRUE } else { JNI_FALSE }
}

/// The next event, or null: `I`id␟password, `S`status, `R`viewer id␟name (a
/// request to answer), `C`viewer id (connected), `E`reason (the viewer's
/// session ended), `X`reason (hosting stopped).
#[no_mangle]
pub extern "system" fn Java_io_github_hientrannt_hmacviewer_NativeHost_nativePoll(env: JNIEnv, _: JClass) -> jstring {
    match shared().events.lock().unwrap().pop_front() {
        Some(line) => env.new_string(line).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// `y` / `v` / `n` answer a request (control, view only, refuse); `c` toggles
/// control; `x` ends the viewer's session.
#[no_mangle]
pub extern "system" fn Java_io_github_hientrannt_hmacviewer_NativeHost_nativeCommand(
    mut env: JNIEnv, _: JClass, line: JString) {
    let line = string(&mut env, &line);
    if let Some(handle) = HANDLE.lock().unwrap().as_ref() {
        handle.line(&line);
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hientrannt_hmacviewer_NativeHost_nativeStop(_: JNIEnv, _: JClass) {
    if let Some(handle) = HANDLE.lock().unwrap().as_ref() {
        handle.stop();
    }
}

/// One captured frame: `buffer` is a direct buffer of RGBA_8888 rows,
/// `stride` bytes apart, top row first.
#[no_mangle]
pub extern "system" fn Java_io_github_hientrannt_hmacviewer_NativeHost_nativeFrame(
    env: JNIEnv, _: JClass, buffer: JByteBuffer, width: jint, height: jint, stride: jint) {
    if HANDLE.lock().unwrap().is_none() || width <= 0 || height <= 0 {
        return;
    }
    let (w, h, stride) = (width as usize, height as usize, stride.max(0) as usize);
    let (Ok(address), Ok(capacity)) = (env.get_direct_buffer_address(&buffer), env.get_direct_buffer_capacity(&buffer)) else {
        return;
    };
    if address.is_null() || stride < w * 4 || capacity < stride * (h - 1) + w * 4 {
        return;
    }
    // SAFETY: a direct buffer of `capacity` bytes that Kotlin keeps alive for this call.
    let pixels = unsafe { std::slice::from_raw_parts(address, capacity) };
    *shared().screen.lock().unwrap() = Some(Screen { width: w, height: h, rgb555_bottom_up: rgba_to_rgb555_bottom_up(pixels, w, h, stride) });
}

/// The viewer's next input, waiting up to `timeout_ms`; null if none came.
/// `m`␟message␟x␟y␟wheel is a Windows mouse message (the position is in the
/// captured frame's pixels and only meaningful for moves), `k`␟kind␟vk␟char
/// a key, `r` means release everything.
#[no_mangle]
pub extern "system" fn Java_io_github_hientrannt_hmacviewer_NativeHost_nativeNextInput(
    env: JNIEnv, _: JClass, timeout_ms: jint) -> jstring {
    let mut queue = shared().inputs.lock().unwrap();
    if queue.is_empty() {
        queue = shared().input_ready.wait_timeout(queue, Duration::from_millis(timeout_ms.max(0) as u64)).unwrap().0;
    }
    match queue.pop_front() {
        Some(line) => env.new_string(line).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// RGBA rows, top first, to the host's packed little-endian RGB555, bottom row first.
fn rgba_to_rgb555_bottom_up(pixels: &[u8], width: usize, height: usize, stride: usize) -> Vec<u8> {
    let mut out = vec![0u8; width * height * 2];
    for row in 0..height {
        let source = &pixels[row * stride..row * stride + width * 4];
        let target = &mut out[(height - 1 - row) * width * 2..(height - row) * width * 2];
        for (px, o) in source.chunks_exact(4).zip(target.chunks_exact_mut(2)) {
            let value = ((px[0] as u16 >> 3) << 10) | ((px[1] as u16 >> 3) << 5) | (px[2] as u16 >> 3);
            o.copy_from_slice(&value.to_le_bytes());
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames_become_bottom_up_rgb555() {
        // 2×2 with a padded stride: red, green / blue, white.
        let pixels = [255, 0, 0, 255, 0, 255, 0, 255, 9, 9,
                      0, 0, 255, 255, 255, 255, 255, 255, 9, 9];
        let out = rgba_to_rgb555_bottom_up(&pixels, 2, 2, 10);
        let words: Vec<u16> = out.chunks_exact(2).map(|c| u16::from_le_bytes([c[0], c[1]])).collect();
        assert_eq!(words, [0x001f, 0x7fff, 0x7c00, 0x03e0]);
    }

    #[test]
    fn a_resized_screen_still_fills_the_requested_rectangle() {
        *shared().screen.lock().unwrap() = Some(Screen { width: 2, height: 1, rgb555_bottom_up: vec![1, 0, 2, 0] });
        let mut capturer = ScreenCapturer;
        assert_eq!(capturer.displays().unwrap(), vec![Rect { x: 0, y: 0, width: 2, height: 1 }]);
        assert_eq!(capturer.capture(Rect { x: 0, y: 0, width: 2, height: 1 }).unwrap(), [1, 0, 2, 0]);
        // Asked for 1×2 after the screen changed: the top row keeps what overlaps.
        assert_eq!(capturer.capture(Rect { x: 0, y: 0, width: 1, height: 2 }).unwrap(), [0, 0, 1, 0]);
    }
}
