//! Clipboard bridge between Android and Wayland selections: text, HTML
//! (alongside its text) and PNG images.
//!
//! Smithay owns the Wayland data-device protocol mechanics. This module
//! owns TAWC's platform bridge policy: text MIME selection, eager
//! mirroring of client-owned selections into Android, and paste-time
//! fetches for compositor-owned Android selections (announces are
//! content-free so Android's paste toast only fires on actual pastes).
//!
//! Mirroring is "latest selection wins". At most one pull is in flight,
//! owned by the event loop as `TawcState::clipboard_pull`; a newer
//! selection (or fresh Android text) cancels and replaces it. Clients
//! routinely set the clipboard more than once per copy — GTK3 apps
//! (Firefox, VTE terminals) immediately re-announce the selection with
//! `SAVE_TARGETS` appended — so the bridge must survive bursts and
//! mirror the final state.

use std::fs::File;
use std::io::{Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::{
    atomic::{AtomicU64, Ordering},
    Mutex,
};
use std::time::Duration;

use log::{debug, error, info, warn};
use smithay::reexports::calloop::generic::Generic;
use smithay::reexports::calloop::timer::{TimeoutAction, Timer};
use smithay::reexports::calloop::{
    channel, Interest, LoopHandle, Mode, PostAction, RegistrationToken,
};
use smithay::reexports::wayland_server::Client;
use smithay::wayland::selection::SelectionTarget;

use crate::compositor::TawcState;

/// Hard cap for eager clipboard pulls into Android. A broken or malicious
/// Wayland/X11 client can keep writing forever; we stop once the transfer
/// crosses this boundary and leave Android's clipboard unchanged.
pub const MAX_TEXT_BYTES: usize = 1024 * 1024;

/// Cap for a PNG pulled into Android or pasted from it.
pub const MAX_IMAGE_BYTES: usize = 32 * 1024 * 1024;

pub const HTML_MIME: &str = "text/html";
pub const PNG_MIME: &str = "image/png";

/// What an Android clip holds, as announced by Kotlin (bits).
pub const KIND_TEXT: u8 = 1;
pub const KIND_HTML: u8 = 2;
pub const KIND_PNG: u8 = 4;

const PULL_TIMEOUT: Duration = Duration::from_secs(5);

/// Deadline for draining a paste into a client-supplied pipe. A client
/// that requests a paste and never reads must not pin a writer thread
/// (and the fd) for the life of the process.
const WRITE_TIMEOUT: Duration = Duration::from_secs(5);

const TEXT_MIMES: &[&str] = &[
    "text/plain;charset=utf-8",
    "text/plain",
    "UTF8_STRING",
    "STRING",
];

#[derive(Clone)]
pub enum SelectionUserData {
    /// Android's clipboard owns the selection. Payloadless: the content
    /// is fetched from Android at paste time (see
    /// [`write_android_clipboard_to_fd`]) so the OS paste toast fires
    /// only when a client actually pastes. Carries the serial of the
    /// announce it came from — see [`refresh_android_selection`].
    /// The second field is the clip's `KIND_*` bits.
    Android(u64, u8),
    X11(SelectionTarget),
}

/// Which side owns the selection a pull reads from.
#[derive(Clone, Copy)]
pub enum PullSource {
    Wayland,
    X11,
}

impl PullSource {
    fn label(self) -> &'static str {
        match self {
            PullSource::Wayland => "wayland",
            PullSource::X11 => "x11",
        }
    }
}

pub enum ClipboardEvent {
    /// Android's clipboard holds a text clip; only its description was
    /// read. `ts` is the clip's `ClipDescription.getTimestamp()` (0 on
    /// OEM builds that don't stamp clips); `own_write` means the clip
    /// was written by TAWC's own Wayland→Android mirror.
    AndroidClipAvailable { ts: i64, own_write: bool, kinds: u8 },
    /// Pull `mimes` one after another, then publish them together.
    PullSelection {
        source: PullSource,
        mimes: Vec<String>,
    },
}

static CLIPBOARD_SENDER: Mutex<Option<channel::Sender<ClipboardEvent>>> = Mutex::new(None);
static NEXT_PULL_ID: AtomicU64 = AtomicU64::new(0);
static PULL_TIMEOUTS_TOTAL: AtomicU64 = AtomicU64::new(0);
static ANDROID_FETCHES_TOTAL: AtomicU64 = AtomicU64::new(0);
static WRITE_TIMEOUTS_TOTAL: AtomicU64 = AtomicU64::new(0);

pub fn debug_state() -> String {
    format!(
        "clipboard_pull_timeouts_total={} clipboard_android_fetches_total={} clipboard_write_timeouts_total={}",
        PULL_TIMEOUTS_TOTAL.load(Ordering::Relaxed),
        ANDROID_FETCHES_TOTAL.load(Ordering::Relaxed),
        WRITE_TIMEOUTS_TOTAL.load(Ordering::Relaxed)
    )
}

pub fn create_clipboard_channel() -> channel::Channel<ClipboardEvent> {
    let (sender, ch) = channel::channel();
    *CLIPBOARD_SENDER.lock().unwrap() = Some(sender);
    ch
}

pub fn clear_clipboard_sender() {
    *CLIPBOARD_SENDER.lock().unwrap() = None;
}

pub fn send_android_clip_available(ts: i64, own_write: bool, kinds: u8) {
    if let Some(sender) = CLIPBOARD_SENDER.lock().unwrap().as_ref() {
        let _ = sender.send(ClipboardEvent::AndroidClipAvailable { ts, own_write, kinds });
    }
}

/// MIME no client ever offers, used by [`selection_exists`] to probe
/// selection state without requesting data.
const PROBE_MIME: &str = "x-tawc/selection-probe";

/// True when any clipboard selection is installed, client- or
/// compositor-owned. Smithay has no direct query, and it clears a dead
/// client source's selection internally without telling the handler, so
/// asking is the only way that survives client death. A request for a
/// MIME nobody offers fails with `NoSelection` (none) or
/// `InvalidMimetype` (some; Smithay checks the MIME before the
/// compositor-vs-client split) without transferring anything. If a
/// client ever did offer the probe MIME the request degrades to one
/// spurious `send` into /dev/null — still "a selection exists".
pub fn selection_exists(state: &TawcState) -> bool {
    use smithay::wayland::selection::data_device::{
        request_data_device_client_selection, SelectionRequestError,
    };
    let Ok(devnull) = File::options().write(true).open("/dev/null") else {
        return false;
    };
    !matches!(
        request_data_device_client_selection(&state.seat, PROBE_MIME.to_string(), devnull.into()),
        Err(SelectionRequestError::NoSelection)
    )
}

/// Gate for data-control reads (`wl-paste`), whoever owns the selection.
/// Data-control needs no focus, so the offer-serial gate can't apply;
/// instead only processes on the pty of the terminal tab the user is
/// looking at may read. Core-protocol reads keep the serial gate.
pub fn allow_data_control_read(state: &TawcState, client: &Client) -> bool {
    let tty = client
        .get_credentials(&state.display_handle)
        .ok()
        .and_then(|creds| process_tty(creds.pid))
        .unwrap_or(0);
    let allowed = tty != 0 && tty == crate::focused_terminal_tty();
    if !allowed {
        info!("clipboard: denied data-control read (tty {})", tty);
    }
    allowed
}

/// Controlling tty (`tty_nr`) of `pid`, 0 for none.
fn process_tty(pid: i32) -> Option<i32> {
    let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    // comm may hold spaces and parens; tty_nr is the 5th field after it.
    let rest = &stat[stat.rfind(')')? + 1..];
    rest.split_whitespace().nth(4)?.parse().ok()
}

/// Install the Android selection under a fresh serial, which invalidates
/// every `wl_data_offer` handed out before now.
///
/// A client keeps its `wl_data_offer` object until it destroys it, and
/// smithay checks neither focus nor staleness on `wl_data_offer.receive`
/// — it just hands us the offer's cloned user data. Losing focus doesn't
/// take the offer away (the previously focused client isn't even sent a
/// null selection), so without this an unfocused client could paste
/// through an offer it held on to. Only the focused client is ever sent
/// an offer, so "your offer carries the current serial" means "you are
/// the client focus went to". Enforced in `SelectionHandler::send_selection`.
///
/// No-op unless Android currently owns the selection, and deliberately
/// silent towards the xwm: X11 conversions are gated live by
/// `allow_selection_access`, so re-announcing there would only churn
/// CLIPBOARD ownership under X clients for nothing.
pub fn refresh_android_selection(state: &TawcState) {
    let Some(kinds) = current_android_selection_kinds(state) else {
        return;
    };
    smithay::wayland::selection::data_device::set_data_device_selection(
        &state.display_handle,
        &state.seat,
        android_mime_types(kinds),
        SelectionUserData::Android(next_android_selection_serial(), kinds),
    );
}

/// Serial of the live Android selection, or `None` when Android doesn't
/// own the selection.
pub fn current_android_selection_serial(state: &TawcState) -> Option<u64> {
    match smithay::wayland::selection::data_device::current_data_device_selection_userdata(
        &state.seat,
    )
    .as_deref()
    {
        Some(SelectionUserData::Android(serial, _)) => Some(*serial),
        _ => None,
    }
}

fn current_android_selection_kinds(state: &TawcState) -> Option<u8> {
    match smithay::wayland::selection::data_device::current_data_device_selection_userdata(
        &state.seat,
    )
    .as_deref()
    {
        Some(SelectionUserData::Android(_, kinds)) => Some(*kinds),
        _ => None,
    }
}

pub fn next_android_selection_serial() -> u64 {
    static NEXT_SERIAL: AtomicU64 = AtomicU64::new(1);
    NEXT_SERIAL.fetch_add(1, Ordering::Relaxed)
}

/// Queue a pull of a freshly set client selection into Android. Deferred
/// through the clipboard channel because Smithay invokes the selection
/// handlers before installing the new selection in seat state.
pub fn queue_selection_pull(source: PullSource, mime_types: &[String]) {
    info!("clipboard: {} selection offers {:?}", source.label(), mime_types);
    let Some(mimes) = pull_plan(mime_types) else {
        return;
    };
    if let Some(sender) = CLIPBOARD_SENDER.lock().unwrap().as_ref() {
        let _ = sender.send(ClipboardEvent::PullSelection { source, mimes });
    }
}

/// What to pull from an offer: text, plus its HTML when offered; a PNG
/// only when there is no text (Chrome's "Copy image").
pub fn pull_plan(mime_types: &[String]) -> Option<Vec<String>> {
    let offers = |m: &str| mime_types.iter().any(|c| c == m);
    if let Some(text) = preferred_text_mime(mime_types) {
        let mut plan = vec![text];
        if offers(HTML_MIME) {
            plan.push(HTML_MIME.to_string());
        }
        return Some(plan);
    }
    offers(PNG_MIME).then(|| vec![PNG_MIME.to_string()])
}

pub fn text_mime_types() -> Vec<String> {
    TEXT_MIMES.iter().map(|m| (*m).to_string()).collect()
}

/// MIME types offered for an Android clip with `KIND_*` bits `kinds`.
/// HTML clips carry their text too, so text is offered for them.
pub fn android_mime_types(kinds: u8) -> Vec<String> {
    let mut mimes = if kinds & (KIND_TEXT | KIND_HTML) != 0 { text_mime_types() } else { Vec::new() };
    if kinds & KIND_HTML != 0 {
        mimes.push(HTML_MIME.to_string());
    }
    if kinds & KIND_PNG != 0 {
        mimes.push(PNG_MIME.to_string());
    }
    mimes
}

pub fn preferred_text_mime(mime_types: &[String]) -> Option<String> {
    TEXT_MIMES
        .iter()
        .find(|mime| mime_types.iter().any(|candidate| candidate == **mime))
        .map(|m| (*m).to_string())
}

pub fn is_supported_android_mime(mime_type: &str) -> bool {
    TEXT_MIMES.contains(&mime_type) || mime_type == HTML_MIME || mime_type == PNG_MIME
}

pub fn pipe() -> std::io::Result<(OwnedFd, OwnedFd)> {
    let mut fds = [0; 2];
    let rc = unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) };
    if rc < 0 {
        return Err(std::io::Error::last_os_error());
    }
    let read = unsafe { OwnedFd::from_raw_fd(fds[0]) };
    let write = unsafe { OwnedFd::from_raw_fd(fds[1]) };
    Ok((read, write))
}

/// The in-flight selection read, owned by the event loop. Both event
/// sources (pipe + timeout timer) are deregistered together on every
/// completion, cancellation, or failure path.
pub struct ActivePull {
    /// Defensive only: callbacks act only when their captured id matches
    /// the current pull's. Cancellation already removes both sources, and
    /// calloop's token versioning prevents stale dispatch, so a mismatch
    /// should be unreachable.
    id: u64,
    fd_token: RegistrationToken,
    timer_token: RegistrationToken,
    buf: Vec<u8>,
    label: &'static str,
    source: PullSource,
    /// MIME being read now, the ones still to read, and those read.
    mime: String,
    rest: Vec<String>,
    got: Vec<(String, Vec<u8>)>,
}

/// Ask the selection owner for `mimes[0]` and start reading it; the rest
/// follow when it is done. Returns false if the request failed.
pub fn request_pull(
    handle: &LoopHandle<'static, TawcState>,
    state: &mut TawcState,
    source: PullSource,
    mut mimes: Vec<String>,
    got: Vec<(String, Vec<u8>)>,
) -> bool {
    if mimes.is_empty() {
        return false;
    }
    let mime = mimes.remove(0);
    let (read_fd, write_fd) = match pipe() {
        Ok(fds) => fds,
        Err(e) => {
            warn!("clipboard: pipe failed for selection pull: {}", e);
            return false;
        }
    };
    let requested = match source {
        PullSource::Wayland => {
            match smithay::wayland::selection::data_device::request_data_device_client_selection(
                &state.seat,
                mime.clone(),
                write_fd,
            ) {
                Ok(()) => {
                    // Flush so the owner sees the send request
                    // without waiting for a frame tick.
                    if let Err(e) = state.display_handle.flush_clients() {
                        error!("flush_clients error after clipboard request: {}", e);
                    }
                    true
                }
                Err(e) => {
                    warn!("clipboard: wayland selection request failed: {:?}", e);
                    false
                }
            }
        }
        PullSource::X11 => match state.xwm.as_mut() {
            Some(xwm) => xwm
                .send_selection(SelectionTarget::Clipboard, mime.clone(), write_fd)
                .map_err(|e| warn!("clipboard: x11 selection request failed: {:?}", e))
                .is_ok(),
            None => false,
        },
    };
    if requested {
        start_pull(handle, state, read_fd, source, mime, mimes, got);
    } else {
        publish_gathered(state, source, got);
    }
    requested
}

/// Put what was read into Android's clipboard. Also called when a later
/// MIME fails, so the text read before it still goes in.
fn publish_gathered(state: &mut TawcState, source: PullSource, got: Vec<(String, Vec<u8>)>) {
    if got.is_empty() {
        return;
    }
    let kinds = publish_to_android(source.label(), got);
    state.selection_mirrored = if matches!(source, PullSource::Wayland) { kinds } else { 0 };
}

/// Begin mirroring the selection readable on `fd` into Android,
/// canceling any pull already in flight.
pub fn start_pull(
    handle: &LoopHandle<'static, TawcState>,
    state: &mut TawcState,
    fd: OwnedFd,
    source: PullSource,
    mime: String,
    rest: Vec<String>,
    got: Vec<(String, Vec<u8>)>,
) {
    let label = source.label();
    cancel_pull(handle, state);

    if let Err(e) = set_nonblocking(fd.as_raw_fd()) {
        warn!("clipboard: failed to set {} pull nonblocking: {}", label, e);
        return;
    }
    let id = NEXT_PULL_ID.fetch_add(1, Ordering::Relaxed);

    let fd_source = Generic::new(File::from(fd), Interest::READ, Mode::Level);
    let fd_token = match handle.insert_source(fd_source, move |_, file, data: &mut TawcState| {
        Ok(pull_readable(&data.loop_handle(), data, id, file.as_ref()))
    }) {
        Ok(token) => token,
        Err(e) => {
            warn!("clipboard: failed to register {} pull source: {}", label, e);
            return;
        }
    };

    let timer = Timer::from_duration(PULL_TIMEOUT);
    // If the deadline and the pipe's final readable event land in the same
    // poll batch with the timer ordered first, a completed transfer is
    // miscounted as a timeout. Accepted: it needs the source to finish in
    // the same wakeup as the 5s deadline, and costs one copy.
    let timer_token = match handle.insert_source(timer, move |_, _, data: &mut TawcState| {
        if let Some(pull) = take_pull_if_current(data, id) {
            data.loop_handle().remove(pull.fd_token);
            warn!("clipboard: timed out waiting for {} selection source", pull.label);
            PULL_TIMEOUTS_TOTAL.fetch_add(1, Ordering::Relaxed);
            publish_gathered(data, pull.source, pull.got);
        }
        TimeoutAction::Drop
    }) {
        Ok(token) => token,
        Err(e) => {
            warn!("clipboard: failed to register {} pull timer: {}", label, e);
            handle.remove(fd_token);
            return;
        }
    };

    state.clipboard_pull = Some(ActivePull {
        id,
        fd_token,
        timer_token,
        buf: Vec::new(),
        label,
        source,
        mime,
        rest,
        got,
    });
}

/// Drop any in-flight pull. Closing the pipe is the cancellation: the
/// selection owner sees EPIPE and stops writing.
pub fn cancel_pull(handle: &LoopHandle<'static, TawcState>, state: &mut TawcState) {
    if let Some(pull) = state.clipboard_pull.take() {
        handle.remove(pull.fd_token);
        handle.remove(pull.timer_token);
    }
}

fn take_pull_if_current(state: &mut TawcState, id: u64) -> Option<ActivePull> {
    if state.clipboard_pull.as_ref().is_some_and(|p| p.id == id) {
        state.clipboard_pull.take()
    } else {
        None
    }
}

/// Terminal-path helper for the fd-source callback: detach the pull from
/// state and deregister its timer. The caller publishes or drops it, and
/// removes the fd source itself by returning `PostAction::Remove`.
fn finish_pull(
    handle: &LoopHandle<'static, TawcState>,
    state: &mut TawcState,
    id: u64,
) -> ActivePull {
    let pull = take_pull_if_current(state, id).unwrap();
    handle.remove(pull.timer_token);
    pull
}

fn pull_readable(
    handle: &LoopHandle<'static, TawcState>,
    state: &mut TawcState,
    id: u64,
    mut file: &File,
) -> PostAction {
    if !state.clipboard_pull.as_ref().is_some_and(|p| p.id == id) {
        return PostAction::Remove;
    }

    let mut chunk = [0u8; 8192];
    loop {
        match file.read(&mut chunk) {
            Ok(0) => {
                let mut pull = finish_pull(handle, state, id);
                pull.got.push((pull.mime, pull.buf));
                if pull.rest.is_empty() {
                    publish_gathered(state, pull.source, pull.got);
                } else {
                    // Smithay has installed this selection already, so the
                    // next MIME is asked of the same owner.
                    request_pull(handle, state, pull.source, pull.rest, pull.got);
                }
                return PostAction::Remove;
            }
            Ok(n) => {
                let pull = state.clipboard_pull.as_mut().unwrap();
                pull.buf.extend_from_slice(&chunk[..n]);
                let cap = if pull.mime == PNG_MIME { MAX_IMAGE_BYTES } else { MAX_TEXT_BYTES };
                if pull.buf.len() > cap {
                    let pull = finish_pull(handle, state, id);
                    warn!(
                        "clipboard: {} {} selection exceeded {} byte cap; dropping",
                        pull.label, pull.mime, cap
                    );
                    publish_gathered(state, pull.source, pull.got);
                    return PostAction::Remove;
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                return PostAction::Continue;
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
            Err(e) => {
                let pull = finish_pull(handle, state, id);
                warn!("clipboard: failed reading {} selection: {}", pull.label, e);
                publish_gathered(state, pull.source, pull.got);
                return PostAction::Remove;
            }
        }
    }
}

/// Returns the `KIND_*` bits now in Android's clipboard, 0 for none.
fn publish_to_android(label: &str, got: Vec<(String, Vec<u8>)>) -> u8 {
    let mut parts = got.into_iter();
    let (first_mime, first) = parts.next().unwrap();
    if first_mime == PNG_MIME {
        info!("clipboard: mirrored {} PNG to Android ({} bytes)", label, first.len());
        crate::set_android_clipboard_png(&first);
        return KIND_PNG;
    }
    // A broken HTML part just leaves the text alone.
    let html = parts
        .find(|(m, _)| m == HTML_MIME)
        .and_then(|(_, b)| String::from_utf8(b).ok());
    match String::from_utf8(first) {
        Ok(text) => {
            info!(
                "clipboard: mirrored {} text to Android ({} bytes, html {:?})",
                label,
                text.len(),
                html.as_ref().map(|h| h.len())
            );
            crate::set_android_clipboard_text(&text, html.as_deref());
            if html.is_some() { KIND_TEXT | KIND_HTML } else { KIND_TEXT }
        }
        Err(e) => {
            warn!("clipboard: {} selection was not valid UTF-8: {}", label, e);
            0
        }
    }
}

/// Make Android's clipboard the selection owner: payloadless, fetched at
/// paste time. Any client owner gets `cancelled`.
pub fn install_android_selection(state: &mut TawcState, kinds: u8) {
    state.selection_mirrored = 0;
    smithay::wayland::selection::data_device::set_data_device_selection(
        &state.display_handle,
        &state.seat,
        android_mime_types(kinds),
        SelectionUserData::Android(next_android_selection_serial(), kinds),
    );
    if let Some(xwm) = state.xwm.as_mut() {
        if let Err(e) = xwm.new_selection(
            smithay::wayland::selection::SelectionTarget::Clipboard,
            Some(android_mime_types(kinds)),
        ) {
            warn!("clipboard: failed to notify XWayland of Android selection: {:?}", e);
        }
    }
}

/// Serve a paste of the compositor-owned Android selection: fetch the
/// clipboard content from Android (the real `getPrimaryClip()` read — the
/// OS paste toast moment) off the event loop, then write it to `fd`. A
/// failed fetch (no focus, non-text clip, over the size cap) drops the fd
/// so the pasting client sees EOF and an empty paste.
///
/// The counter counts paste requests routed through the Android fetch
/// path — including Kotlin-side cache hits and failed fetches — not raw
/// `getPrimaryClip()` reads.
pub fn write_android_clipboard_to_fd(fd: OwnedFd, mime_type: &str) {
    ANDROID_FETCHES_TOTAL.fetch_add(1, Ordering::Relaxed);
    // Kotlin knows three kinds; every text alias reads the plain text.
    let kind = match mime_type {
        HTML_MIME | PNG_MIME => mime_type,
        _ => "text/plain",
    }
    .to_string();
    if let Err(e) = std::thread::Builder::new()
        .name("clipboard-fetch-android".into())
        .spawn(move || {
            let Some(bytes) = crate::fetch_android_clipboard(&kind) else {
                warn!("clipboard: Android clipboard fetch ({}) failed; sending empty paste", kind);
                return;
            };
            write_to_fd_with_deadline(fd, &bytes);
        }) {
        error!("clipboard: failed to spawn android fetcher: {}", e);
    }
}

/// Drain `buf` into a client-supplied pipe, giving up at [`WRITE_TIMEOUT`].
/// The deadline is absolute: a reader that drains slower than the clip
/// size over 5s gets truncated too, like the pull side's `PULL_TIMEOUT`.
/// Write errors (e.g. EPIPE from a client that closed early) just drop the
/// fd: the client sees a truncated/empty paste.
fn write_to_fd_with_deadline(fd: OwnedFd, mut buf: &[u8]) {
    if let Err(e) = set_nonblocking(fd.as_raw_fd()) {
        warn!("clipboard: failed to set paste fd nonblocking: {}", e);
        return;
    }
    let timed_out = || {
        WRITE_TIMEOUTS_TOTAL.fetch_add(1, Ordering::Relaxed);
        warn!(
            "clipboard: paste client did not drain pipe within {:?}; dropping",
            WRITE_TIMEOUT
        );
    };
    let deadline = std::time::Instant::now() + WRITE_TIMEOUT;
    let mut file = File::from(fd);
    while !buf.is_empty() {
        match file.write(buf) {
            Ok(0) => return,
            Ok(n) => buf = &buf[n..],
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                let Some(remaining) = deadline.checked_duration_since(std::time::Instant::now())
                else {
                    timed_out();
                    return;
                };
                let mut pfd = libc::pollfd {
                    fd: file.as_raw_fd(),
                    events: libc::POLLOUT,
                    revents: 0,
                };
                let timeout_ms = remaining.as_millis().clamp(1, i32::MAX as u128) as i32;
                let rc = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
                if rc < 0 {
                    let e = std::io::Error::last_os_error();
                    if e.kind() != std::io::ErrorKind::Interrupted {
                        warn!("clipboard: poll on paste fd failed: {}", e);
                        return;
                    }
                } else if rc == 0 {
                    timed_out();
                    return;
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
            Err(e) => {
                debug!("clipboard: paste fd write failed: {}", e);
                return;
            }
        }
    }
}

fn set_nonblocking(fd: i32) -> std::io::Result<()> {
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 {
        return Err(std::io::Error::last_os_error());
    }
    let rc = unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) };
    if rc < 0 {
        return Err(std::io::Error::last_os_error());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(m: &[&str]) -> Vec<String> {
        m.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn plan_takes_text_then_html_else_png() {
        assert_eq!(pull_plan(&v(&["text/html", "text/plain;charset=utf-8", "image/png"])),
            Some(v(&["text/plain;charset=utf-8", "text/html"])));
        assert_eq!(pull_plan(&v(&["STRING"])), Some(v(&["STRING"])));
        assert_eq!(pull_plan(&v(&["text/html", "image/png"])), Some(v(&["image/png"])));
        assert_eq!(pull_plan(&v(&["text/html"])), None);
    }

    #[test]
    fn android_offers_follow_kinds() {
        assert_eq!(android_mime_types(KIND_TEXT), text_mime_types());
        assert_eq!(android_mime_types(KIND_HTML).last().unwrap(), HTML_MIME);
        assert_eq!(android_mime_types(KIND_PNG), v(&["image/png"]));
        assert!(android_mime_types(0).is_empty());
    }
}
