//! HRemote web gateway: a small HTTP server that lets a browser control a
//! computer running UltraViewer or HRemote. The browser talks to this server
//! over a WebSocket; the server holds the UltraViewer session (LinuxViewer's
//! protocol core) and sends the screen as JPEG rectangles.
//!
//! It speaks plain HTTP and is meant to sit behind a reverse proxy that adds
//! HTTPS (for example the one built into Synology DSM).
//!
//! Settings, all optional, from the environment:
//!   HREMOTE_WEB_LISTEN  address to listen on (default 0.0.0.0:8787)
//!   HREMOTE_WEB_DATA    folder for the gateway's identity and access code (default ./data)
//!   HREMOTE_WEB_CODE    access code browsers must enter; when empty one is
//!                       generated and kept in <data>/access-code.txt
//! `--demo` serves a built-in test screen instead of real sessions.

mod bridge;
mod frames;
mod http;
mod source;

use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;

const CODE_FILE: &str = "access-code.txt";
/// Placeholder in the sample compose file; treated as "not set".
const PLACEHOLDER_CODE: &str = "change-me";
/// Connections served at once; more are dropped until some finish.
const MAX_CONNECTIONS: usize = 64;

/// The access code: the configured one, else the one saved in the data
/// folder, else a new random one saved there.
fn access_code(configured: &str, data: &Path) -> std::io::Result<String> {
    let configured = configured.trim();
    if !configured.is_empty() && configured != PLACEHOLDER_CODE {
        return Ok(configured.to_string());
    }
    let file = data.join(CODE_FILE);
    if let Ok(saved) = std::fs::read_to_string(&file) {
        let saved = saved.trim();
        if saved.len() >= 8 {
            return Ok(saved.to_string());
        }
    }
    // No look-alike characters: the code is read off a file and typed on a phone.
    const ALPHABET: &[u8] = b"abcdefghjkmnpqrstuvwxyz23456789";
    let mut random = [0u8; 12];
    getrandom::fill(&mut random).map_err(|e| std::io::Error::other(e.to_string()))?;
    let code: String = random.iter().map(|b| ALPHABET[*b as usize % ALPHABET.len()] as char).collect();
    std::fs::write(&file, format!("{code}\n"))?;
    Ok(code)
}

fn main() {
    let demo = std::env::args().skip(1).any(|a| a == "--demo");
    let setting = |name: &str, fallback: &str| std::env::var(name).ok().filter(|v| !v.trim().is_empty()).unwrap_or_else(|| fallback.into());
    let listen = setting("HREMOTE_WEB_LISTEN", "0.0.0.0:8787");
    let data = PathBuf::from(setting("HREMOTE_WEB_DATA", "data"));
    if let Err(e) = std::fs::create_dir_all(&data) {
        eprintln!("cannot create the data folder {}: {e}", data.display());
        std::process::exit(1);
    }
    let data = data.canonicalize().unwrap_or(data);
    let code = match access_code(&std::env::var("HREMOTE_WEB_CODE").unwrap_or_default(), &data) {
        Ok(code) => code,
        Err(e) => {
            eprintln!("cannot save the access code in {}: {e}", data.display());
            std::process::exit(1);
        }
    };
    // The protocol core keeps this gateway's UltraViewer identity under
    // $XDG_CONFIG_HOME/linuxviewer and shows $LINUXVIEWER_NAME to the partner.
    std::env::set_var("XDG_CONFIG_HOME", &data);
    std::env::set_var("HOME", &data);
    if std::env::var("LINUXVIEWER_NAME").map_or(true, |n| n.trim().is_empty()) {
        std::env::set_var("LINUXVIEWER_NAME", "HRemote Web");
    }
    let listener = match TcpListener::bind(&listen) {
        Ok(listener) => listener,
        Err(e) => {
            eprintln!("cannot listen on {listen}: {e}");
            std::process::exit(1);
        }
    };
    eprintln!("HRemote web gateway {} listening on http://{listen}{}", env!("CARGO_PKG_VERSION"), if demo { " (demo screen)" } else { "" });
    if data.join(CODE_FILE).exists() && std::fs::read_to_string(data.join(CODE_FILE)).is_ok_and(|saved| saved.trim() == code) {
        eprintln!("the access code is in {}", data.join(CODE_FILE).display());
    } else {
        eprintln!("the access code is the one set in HREMOTE_WEB_CODE");
    }
    let ctx = Arc::new(bridge::Context::new(code, demo));
    let open = Arc::new(AtomicUsize::new(0));
    for stream in listener.incoming() {
        let Ok(stream) = stream else { continue };
        if open.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
            open.fetch_sub(1, Ordering::SeqCst);
            continue;
        }
        let (ctx, open) = (ctx.clone(), open.clone());
        let started = std::thread::Builder::new().name("connection".into()).spawn({
            let open = open.clone();
            move || {
                http::serve(stream, &ctx);
                open.fetch_sub(1, Ordering::SeqCst);
            }
        });
        if started.is_err() {
            open.fetch_sub(1, Ordering::SeqCst);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn access_code_is_configured_or_generated_once() {
        let dir = std::env::temp_dir().join(format!("hremote-web-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        assert_eq!(access_code("  my-code ", &dir).unwrap(), "my-code");
        assert!(!dir.join(CODE_FILE).exists(), "a configured code is not written down");
        let generated = access_code("", &dir).unwrap();
        assert_eq!(generated.len(), 12);
        assert!(generated.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit()));
        assert_eq!(access_code(PLACEHOLDER_CODE, &dir).unwrap(), generated, "the saved code is kept");
        assert_eq!(access_code("", &dir).unwrap(), generated);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
