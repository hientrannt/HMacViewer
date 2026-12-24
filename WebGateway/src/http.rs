//! The HTTP side: the page's files, and the upgrade of /ws to a WebSocket.

use std::io::{Read, Write};
use std::net::{IpAddr, TcpStream};
use std::time::{Duration, Instant};

use tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tungstenite::protocol::WebSocketConfig;

use crate::bridge::{self, Context};

const INDEX: &str = include_str!("../web/index.html");
const SCRIPT: &str = include_str!("../web/app.js");
const STYLE: &str = include_str!("../web/style.css");
const ICON: &str = include_str!("../web/icon.svg");

const MAX_HEAD: usize = 8192;
const HEAD_TIMEOUT: Duration = Duration::from_secs(10);
/// Largest message a browser may send (a clipboard text).
const MAX_MESSAGE: usize = 512 * 1024;

/// Request line and headers, with header names in lower case.
struct Head {
    method: String,
    path: String,
    headers: Vec<(String, String)>,
    /// Bytes of the head including the blank line.
    length: usize,
}

impl Head {
    fn parse(bytes: &[u8]) -> Option<Head> {
        let end = bytes.windows(4).position(|w| w == b"\r\n\r\n")?;
        let text = std::str::from_utf8(&bytes[..end]).ok()?;
        let mut lines = text.split("\r\n");
        let mut request = lines.next()?.split(' ');
        let (method, target) = (request.next()?.to_string(), request.next()?);
        let path = target.split(['?', '#']).next()?.to_string();
        let headers = lines.filter_map(|l| l.split_once(':'))
            .map(|(k, v)| (k.trim().to_ascii_lowercase(), v.trim().to_string())).collect();
        Some(Head { method, path, headers, length: end + 4 })
    }

    fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str())
    }
}

/// The browser's address: the reverse proxy's X-Forwarded-For when the
/// connection comes from a private address (the proxy), else the peer.
fn client_address(peer: IpAddr, forwarded: Option<&str>) -> IpAddr {
    let private = match peer {
        IpAddr::V4(a) => a.is_loopback() || a.is_private() || a.is_link_local(),
        IpAddr::V6(a) => a.is_loopback() || (a.segments()[0] & 0xfe00) == 0xfc00 || a.to_ipv4_mapped().is_some_and(|m| m.is_loopback() || m.is_private()),
    };
    forwarded.filter(|_| private)
        .and_then(|list| list.split(',').next())
        .and_then(|first| first.trim().parse().ok())
        .unwrap_or(peer)
}

fn respond(stream: &mut TcpStream, status: &str, content_type: &str, body: &[u8], head_only: bool) {
    let head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nCache-Control: no-cache\r\n\
         X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n\
         Content-Security-Policy: default-src 'self'; img-src 'self' blob: data:; connect-src 'self' ws: wss:; frame-ancestors 'none'\r\n\
         Connection: close\r\n\r\n", body.len());
    let _ = stream.write_all(head.as_bytes());
    if !head_only {
        let _ = stream.write_all(body);
    }
    let _ = stream.flush();
}

/// Handles one connection: a file request, or a session if it upgrades.
pub fn serve(mut stream: TcpStream, ctx: &Context) {
    let Ok(peer) = stream.peer_addr() else { return };
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(HEAD_TIMEOUT));
    let _ = stream.set_write_timeout(Some(HEAD_TIMEOUT));
    // Look at the head without taking it: the WebSocket handshake reads it again.
    let started = Instant::now();
    let mut buffer = vec![0u8; MAX_HEAD];
    let head = loop {
        let Ok(n) = stream.peek(&mut buffer) else { return };
        if let Some(head) = Head::parse(&buffer[..n]) {
            break head;
        }
        if n == 0 || n == MAX_HEAD || started.elapsed() > HEAD_TIMEOUT {
            return;
        }
        std::thread::sleep(Duration::from_millis(5));
    };
    let upgrade = head.header("upgrade").is_some_and(|v| v.eq_ignore_ascii_case("websocket"));
    if upgrade && head.path == "/ws" {
        let client = client_address(peer.ip(), head.header("x-forwarded-for"));
        let config = WebSocketConfig::default().max_message_size(Some(MAX_MESSAGE)).max_frame_size(Some(MAX_MESSAGE));
        let accept = |_: &Request, response: Response| -> Result<Response, ErrorResponse> { Ok(response) };
        if let Ok(ws) = tungstenite::accept_hdr_with_config(stream, accept, Some(config)) {
            bridge::serve(ws, ctx, client);
        }
        return;
    }
    let mut taken = vec![0u8; head.length];
    if stream.read_exact(&mut taken).is_err() {
        return;
    }
    let head_only = head.method == "HEAD";
    if head.method != "GET" && !head_only {
        return respond(&mut stream, "405 Method Not Allowed", "text/plain; charset=utf-8", b"Method not allowed", false);
    }
    let (content_type, body) = match head.path.as_str() {
        "/" | "/index.html" => ("text/html; charset=utf-8", INDEX),
        "/app.js" => ("text/javascript; charset=utf-8", SCRIPT),
        "/style.css" => ("text/css; charset=utf-8", STYLE),
        "/icon.svg" => ("image/svg+xml", ICON),
        "/healthz" => ("text/plain; charset=utf-8", "ok"),
        _ => return respond(&mut stream, "404 Not Found", "text/plain; charset=utf-8", b"Not found", head_only),
    };
    respond(&mut stream, "200 OK", content_type, body.as_bytes(), head_only);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn head_is_parsed_once_complete() {
        assert!(Head::parse(b"GET / HTTP/1.1\r\nHost: x\r\n").is_none(), "no blank line yet");
        let bytes = b"GET /ws?x=1 HTTP/1.1\r\nHost: hviewer.example\r\nUpgrade: WebSocket\r\nX-Forwarded-For: 203.0.113.9, 10.0.0.1\r\n\r\nrest";
        let head = Head::parse(bytes).unwrap();
        assert_eq!((head.method.as_str(), head.path.as_str()), ("GET", "/ws"));
        assert_eq!(head.header("upgrade"), Some("WebSocket"));
        assert_eq!(head.header("x-forwarded-for"), Some("203.0.113.9, 10.0.0.1"));
        assert_eq!(head.header("origin"), None);
        assert_eq!(head.length, bytes.len() - 4);
    }

    #[test]
    fn forwarded_address_is_used_only_behind_a_proxy() {
        let ip = |s: &str| s.parse::<IpAddr>().unwrap();
        assert_eq!(client_address(ip("172.17.0.1"), Some("203.0.113.9, 10.0.0.1")), ip("203.0.113.9"));
        assert_eq!(client_address(ip("127.0.0.1"), Some("203.0.113.9")), ip("203.0.113.9"));
        assert_eq!(client_address(ip("198.51.100.7"), Some("203.0.113.9")), ip("198.51.100.7"), "a public peer cannot claim an address");
        assert_eq!(client_address(ip("172.17.0.1"), Some("not an address")), ip("172.17.0.1"));
        assert_eq!(client_address(ip("172.17.0.1"), None), ip("172.17.0.1"));
    }
}
