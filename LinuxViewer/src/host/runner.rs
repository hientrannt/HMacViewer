//! UltraViewerHostSession.swift I/O: command channel, data relay, terminal,
//! and the capture/input workers around the `Core` state machine.

use super::backend::{self, Backend, CaptureJob, InputJob};
use super::encode::Frame;
use super::layout::{Layout, Selection};
use super::login::{self, RelayAddress, RelayRequest};
use super::session::{Action, Core, Route};
use super::tools::Tools;
use super::Options;
use crate::command::CommandConnection;
use crate::messages::Registration;
use crate::tls::{self, FrameWriter};
use crate::wire::{self, Envelope, Result};
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const RELAY_PORT: u16 = 443;

pub(crate) enum Event {
    Command(Vec<u8>),
    CommandClosed(String),
    Relay(u64, Vec<u8>),
    RelayClosed(u64, String),
    Line(String),
    #[cfg_attr(not(feature = "desktop"), allow(dead_code))]
    StdinClosed,
    Captured(u64, Result<Frame>),
    Interrupt,
    /// The clipboard watcher has new local text for the viewer.
    #[cfg_attr(not(all(target_os = "linux", feature = "desktop")), allow(dead_code))]
    ToolsWake,
}

fn system_tag(p: &[u8]) -> &[u8] {
    let tag = p.split(|&b| b == b':').next().unwrap_or(&[]);
    if !tag.is_empty() && tag.len() <= 3 && tag.iter().all(u8::is_ascii_digit) { tag } else { b"other" }
}

fn spawn_reader(mut reader: tls::FrameReader, tx: mpsc::Sender<Event>, wrap: impl Fn(Vec<u8>) -> Event + Send + 'static,
                closed: impl FnOnce(String) -> Event + Send + 'static) {
    thread::spawn(move || loop {
        match reader.recv() {
            Ok(frame) => {
                if tx.send(wrap(frame)).is_err() {
                    return;
                }
            }
            Err(e) => {
                let _ = tx.send(closed(e.to_string()));
                return;
            }
        }
    });
}

struct Relay {
    generation: u64,
    request: RelayRequest,
    writer: Option<FrameWriter>,
    address: Option<RelayAddress>,
    address_deadline: Option<Instant>,
}

#[derive(Clone, Copy, PartialEq)]
enum Purpose {
    Approve { control: bool },
    Stream,
}

const HELP: &str = "Commands: c = toggle control, m N / m all = share display N or all, x = end the session, \
                    t TEXT = chat, f PATH = send a file, a / r ID = accept / refuse a file.";

/// Where a host reports to: the terminal host prints, an app shows it.
pub trait Frontend {
    /// This computer's ID and password, once registered.
    fn registered(&self, id: &str, password: &str);
    fn status(&self, text: &str);
    /// A verified login waits for an answer; `auto` is set when it is given without asking.
    fn request(&self, viewer_id: &str, name: &str, auto: Option<bool>);
    fn connected(&self, viewer_id: &str);
    fn ended(&self, reason: &str);
}

/// Commands for a running host, from any thread.
#[derive(Clone)]
pub struct HostHandle {
    tx: mpsc::Sender<Event>,
}

impl HostHandle {
    /// A command as typed in the terminal host: `y` / `v` / `n` answer a
    /// request (control, view only, refuse), `c` toggles control, `x` ends
    /// the viewer's session.
    pub fn line(&self, text: &str) {
        let _ = self.tx.send(Event::Line(text.to_string()));
    }

    /// Ends the session and stops hosting; `serve` then returns.
    pub fn stop(&self) {
        let _ = self.tx.send(Event::Interrupt);
    }
}

/// The event queue of one host; `channel` makes it with its handle.
pub struct Channel {
    tx: mpsc::Sender<Event>,
    rx: mpsc::Receiver<Event>,
}

pub fn channel() -> (HostHandle, Channel) {
    let (tx, rx) = mpsc::channel::<Event>();
    (HostHandle { tx: tx.clone() }, Channel { tx, rx })
}

#[cfg(feature = "desktop")]
struct Terminal;

#[cfg(feature = "desktop")]
impl Frontend for Terminal {
    fn registered(&self, id: &str, password: &str) {
        // One stable, parseable line for scripts; the rest is for people.
        println!("ID {id} PASSWORD {password}");
    }
    fn status(&self, text: &str) {
        eprintln!("{text}");
    }
    fn request(&self, viewer_id: &str, name: &str, auto: Option<bool>) {
        println!("REQUEST {viewer_id} {name}");
        match auto {
            Some(control) => eprintln!("Auto-approving {name} ({}).", if control { "view and control" } else { "view only" }),
            None => eprintln!("Incoming connection from {name} (claims ID {viewer_id}).\n\
                               Allow? [y] view and control / [v] view only / [n] refuse (45 s):"),
        }
    }
    fn connected(&self, viewer_id: &str) {
        println!("CONNECTED {viewer_id}");
        eprintln!("{HELP}");
    }
    fn ended(&self, reason: &str) {
        println!("ENDED {reason}");
    }
}

/// Register, print the ID and password, and serve viewers until Ctrl-C.
#[cfg(feature = "desktop")]
pub fn run(registration: &Registration, master_proof: Option<String>, backend: Backend, opts: &Options) -> Result<()> {
    use std::io::BufRead;
    let (_, channel) = channel();
    {
        let tx = channel.tx.clone();
        if let Err(e) = ctrlc::set_handler(move || { let _ = tx.send(Event::Interrupt); }) {
            eprintln!("Ctrl-C handler unavailable: {e}");
        }
    }
    {
        let tx = channel.tx.clone();
        thread::spawn(move || {
            for line in std::io::stdin().lock().lines() {
                match line {
                    Ok(l) => if tx.send(Event::Line(l)).is_err() { return },
                    Err(_) => break,
                }
            }
            let _ = tx.send(Event::StdinClosed);
        });
    }
    serve(registration, master_proof, backend, opts, &Terminal, channel, true)
}

/// Registers and serves viewers until the handle's `stop` (or, with
/// `terminal`, Ctrl-C; a second one exits the process).
pub fn serve(registration: &Registration, master_proof: Option<String>, backend: Backend, opts: &Options,
             front: &dyn Frontend, channel: Channel, terminal: bool) -> Result<()> {
    let Channel { tx, rx } = channel;
    front.status("Getting this computer's UltraViewer ID…");
    let mut connection = CommandConnection::register(registration)?;
    let reply = connection.registration().clone();
    let command = connection.sender();
    {
        let tx = tx.clone();
        thread::spawn(move || loop {
            match connection.recv() {
                Ok(p) => if tx.send(Event::Command(p)).is_err() { return },
                Err(e) => { let _ = tx.send(Event::CommandClosed(e.to_string())); return }
            }
        });
    }

    let layout = Arc::new(Mutex::new(None::<Layout>));
    let capture = backend::spawn_capture(backend.capturer, layout.clone(), tx.clone(), Event::Captured);
    let input = backend::spawn_input(backend.injector, layout);
    let mut tools = Tools::new(opts, tx.clone());

    let send_command = |text: &str| command.send(text.as_bytes());
    let lists = (reply.ping_list().to_string(), reply.ping_host_name_list().to_string());
    front.registered(&reply.id, &registration.password);
    front.status(&format!("Waiting for a Windows UltraViewer to connect (backend: {}).{}", backend.name,
                          if terminal { " Ctrl-C to stop." } else { "" }));

    let mut core = Core::new(&registration.password, master_proof);
    let mut relay: Option<Relay> = None;
    let mut relay_generation = 0u64;
    let mut next_keepalive = Instant::now() + Duration::from_secs(60);
    let mut selection = opts.selection;
    let mut ticket = 0u64;
    let mut in_flight: Option<(u64, Purpose)> = None;
    let mut stopping = false;

    loop {
        let now = Instant::now();
        let mut wake = next_keepalive;
        for t in [core.next_wake(), relay.as_ref().and_then(|r| r.address_deadline)].into_iter().flatten() {
            wake = wake.min(t);
        }
        let event = match rx.recv_timeout(wake.saturating_duration_since(now)) {
            Ok(ev) => Some(ev),
            Err(mpsc::RecvTimeoutError::Timeout) => None,
            Err(mpsc::RecvTimeoutError::Disconnected) => return Err("host event channel closed".into()),
        };
        let now = Instant::now();
        let mut request_capture = |purpose: Purpose, in_flight: &mut Option<(u64, Purpose)>, selection: Selection| {
            ticket += 1;
            *in_flight = Some((ticket, purpose));
            let _ = capture.send(CaptureJob { ticket, selection });
        };
        match event {
            Some(Event::Command(payload)) => {
                let payload = payload.as_slice();
                let tag = system_tag(payload);
                if tag == b"11" || tag == b"17" {
                    let Some(request) = login::relay_request(payload, &lists.0, &lists.1) else {
                        front.status("Ignored a malformed relay request.");
                        continue;
                    };
                    if let Some(r) = relay.as_ref().filter(|r| r.request == request && r.address.is_some()) {
                        send_command(&login::availability(&r.request, r.address.unwrap()))?;
                    } else if !core.has_viewer() {
                        if let Some(old) = relay.take() {
                            if let Some(w) = old.writer { w.shutdown(); }
                        }
                        relay_generation += 1;
                        front.status("Preparing the incoming Windows connection…");
                        relay = Some(open_relay(&request, relay_generation, &tx));
                    }
                }
            }
            Some(Event::CommandClosed(e)) => {
                core.end_viewer("The host stopped.");
                flush(&mut core, &relay, &input, &mut tools, opts, front);
                return Err(format!("The UltraViewer command channel closed: {e}").into());
            }
            Some(Event::Relay(generation, bytes)) => {
                let Some(r) = relay.as_mut().filter(|r| r.generation == generation) else { continue };
                match wire::decode_envelope(&bytes) {
                    Ok(Envelope::System(p)) if p.starts_with(b"0:") => {
                        if let Some(address) = login::relay_address(p) {
                            r.address = Some(address);
                            r.address_deadline = None;
                            send_command(&login::availability(&r.request, address))?;
                            front.status("Waiting for the Windows computer's login…");
                        }
                    }
                    Ok(Envelope::Forward { ip, port, payload }) => {
                        let unicode = bytes[1] != 0;
                        if let Some(decoded) = login::peer_payload(payload, unicode) {
                            core.on_peer(&decoded, Route { address: ip, port }, now)?;
                        }
                    }
                    _ => {}
                }
            }
            Some(Event::RelayClosed(generation, e)) => {
                if relay.as_ref().is_some_and(|r| r.generation == generation) {
                    relay = None;
                    // Without a viewer yet nothing else would say why the connection never came.
                    if !core.has_viewer() {
                        front.status(&format!("The incoming relay disconnected: {e}"));
                    }
                    core.end_viewer(&format!("The incoming relay disconnected: {e}"));
                }
            }
            Some(Event::Captured(t, result)) => {
                if let Some((_, purpose)) = in_flight.filter(|(id, _)| *id == t) {
                    in_flight = None;
                    match (purpose, result) {
                        (Purpose::Approve { control }, Ok(frame)) if core.awaiting_approval() => core.approve(frame, control, now)?,
                        (Purpose::Stream, Ok(frame)) => core.submit_frame(frame, now)?,
                        (_, Err(e)) if core.has_viewer() => {
                            core.end_viewer(&format!("Screen capture failed: {e}"));
                            if selection != Selection::All {
                                front.status("Tip: the selected display may be gone; type m all to share every display.");
                            }
                        }
                        _ => {}
                    }
                }
            }
            Some(Event::Line(line)) => {
                let answer = line.trim();
                let lower = answer.to_ascii_lowercase();
                if core.awaiting_approval() {
                    match lower.as_str() {
                        "y" | "yes" | "v" => request_capture(Purpose::Approve { control: lower != "v" }, &mut in_flight, selection),
                        "n" | "no" => core.decline(),
                        _ => front.status("Answer y (allow control), v (view only) or n (refuse)."),
                    }
                } else if let Some(rest) = lower.strip_prefix("m ") {
                    match Selection::parse(rest.trim()) {
                        Ok(s) => {
                            selection = s;
                            front.status(&format!("Sharing {}.", match s { Selection::All => "all displays".into(), Selection::Display(n) => format!("display {n}") }));
                        }
                        Err(e) => front.status(&e.to_string()),
                    }
                } else if core.has_viewer() {
                    match lower.as_str() {
                        "c" => {
                            core.set_control_allowed(!core.control_allowed());
                            front.status(&format!("Control is {}.", if core.control_allowed() { "allowed" } else { "off (view only)" }));
                        }
                        "x" | "q" => core.end_viewer("You ended the incoming session."),
                        "" => {}
                        _ => if !tools.command(answer, core.tools_route()) { front.status(HELP) },
                    }
                } else if !answer.is_empty() {
                    front.status("No viewer is connected. m N / m all chooses the shared display.");
                }
            }
            Some(Event::StdinClosed) => {}
            Some(Event::Interrupt) => {
                if stopping && terminal {
                    std::process::exit(130);
                }
                stopping = true;
                front.status("Stopping…");
                core.end_viewer("The host stopped sharing.");
            }
            Some(Event::ToolsWake) | None => {}
        }

        if relay.as_ref().is_some_and(|r| r.address_deadline.is_some_and(|t| t <= now)) {
            if let Some(w) = relay.take().and_then(|r| r.writer) { w.shutdown(); }
            if !core.has_viewer() {
                front.status("The incoming relay did not provide an address. Ask the other device to connect again.");
            }
            core.end_viewer("The incoming relay did not provide an address. Ask Windows to connect again.");
        }
        if now >= next_keepalive {
            next_keepalive = now + Duration::from_secs(60);
            command.keepalive()?;
            if let Some(w) = relay.as_ref().and_then(|r| r.writer.as_ref()) {
                let _ = w.send(&wire::relay_keepalive_envelope());
            }
        }
        core.tick(now);
        if in_flight.is_none() && core.take_capture_due(now) {
            request_capture(Purpose::Stream, &mut in_flight, selection);
        }
        if core.awaiting_approval() && in_flight.is_none() {
            if let (Some(control), true) = (opts.auto_approve, core.out.iter().any(|a| matches!(a, Action::Prompt(_)))) {
                request_capture(Purpose::Approve { control }, &mut in_flight, selection);
            }
        }
        flush(&mut core, &relay, &input, &mut tools, opts, front);
        if let (Some(route), Some(w)) = (core.tools_route(), relay.as_ref().and_then(|r| r.writer.as_ref())) {
            for payload in tools.outgoing(route) {
                send_peer(w, route, &payload);
            }
        }

        if stopping {
            if let Some(w) = relay.take().and_then(|r| r.writer) { w.shutdown(); }
            command.shutdown();
            // Let the input worker release held keys before exiting.
            drop(input);
            thread::sleep(Duration::from_millis(100));
            return Ok(());
        }
    }
}

fn send_peer(w: &FrameWriter, route: Route, bytes: &[u8]) {
    if let Err(e) = w.send(&wire::forward_envelope(route.address, route.port, false, bytes)) {
        eprintln!("Relay send failed: {e}");
    }
}

fn flush(core: &mut Core, relay: &Option<Relay>, input: &mpsc::Sender<InputJob>, tools: &mut Tools, opts: &Options,
         front: &dyn Frontend) {
    let writer = relay.as_ref().and_then(|r| r.writer.as_ref());
    for action in std::mem::take(&mut core.out) {
        match action {
            Action::Peer(route, bytes) => {
                if let Some(w) = writer {
                    send_peer(w, route, &bytes);
                }
            }
            Action::Status(s) => front.status(&s),
            Action::Prompt(r) => {
                let name = r.display_name.as_deref().unwrap_or("Unknown");
                front.request(&r.viewer_id.to_string(), name, opts.auto_approve);
            }
            Action::Connected(r) => {
                front.connected(&r.viewer_id.to_string());
                tools.connected();
            }
            Action::Input(ev) => {
                let _ = input.send(InputJob::Event(ev));
            }
            Action::Tool(payload) => {
                if let Some(route) = core.tools_route() {
                    tools.incoming(&payload, route);
                }
            }
            Action::ReleaseInput => {
                let _ = input.send(InputJob::Release);
            }
            Action::Ended(reason) => {
                front.ended(&reason);
                tools.reset();
            }
        }
    }
}

fn open_relay(request: &RelayRequest, generation: u64, tx: &mpsc::Sender<Event>) -> Relay {
    let mut relay = Relay { generation, request: request.clone(), writer: None, address: None,
                            address_deadline: Some(Instant::now() + Duration::from_secs(15)) };
    match tls::open(&request.address.to_string(), RELAY_PORT, &request.hostname) {
        Ok((reader, writer)) => {
            spawn_reader(reader, tx.clone(), move |f| Event::Relay(generation, f),
                         move |e| Event::RelayClosed(generation, e));
            if let Err(e) = writer.send(&wire::system_envelope(b"0", false)) {
                let _ = tx.send(Event::RelayClosed(generation, e.to_string()));
            }
            relay.writer = Some(writer);
        }
        Err(e) => {
            let _ = tx.send(Event::RelayClosed(generation, e.to_string()));
        }
    }
    relay
}
