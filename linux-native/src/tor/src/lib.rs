//! The Tor client shares Echo's process. The app keeps TLS, WebSocket and HTTP
//! and gets plain streams from here. On the desktop Qt reaches them through a
//! local SOCKS tunnel. Android calls the library directly and nothing listens:
//! the tunnel is not even compiled there.
#[cfg(any(test, not(target_os = "android")))]
mod socks;
mod streams;

use arti_client::{
    BootstrapBehavior, ErrorKind, HasKind, TorClient, config::TorClientConfigBuilder,
    status::BlockageKind,
};
use std::{
    ffi::{CStr, OsStr, c_char},
    future::Future,
    net::IpAddr,
    os::unix::ffi::OsStrExt,
    path::Path,
    ptr, slice, str,
    sync::Arc,
    thread,
    time::Duration,
};
use streams::Opener;
use tokio::{
    io::{AsyncRead, AsyncWrite},
    runtime::Builder,
    sync::{oneshot, watch},
    task::JoinSet,
    time,
};

// Keep in sync with ConnectionIssue. Never forward Arti error strings, paths
// or directory and circuit details across the FFI boundary.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u16)]
enum Issue {
    None = 0,
    Runtime = 1,
    Storage = 2,
    Network = 3,
    Filtered = 4,
    Clock = 5,
    Directory = 6,
    Unreachable = 7,
    #[cfg(any(test, not(target_os = "android")))]
    Listener = 8,
}

impl From<BlockageKind> for Issue {
    fn from(kind: BlockageKind) -> Self {
        match kind {
            BlockageKind::Disabled => Self::None,
            BlockageKind::Offline => Self::Network,
            BlockageKind::Filtering => Self::Filtered,
            BlockageKind::ClockSkewed => Self::Clock,
            BlockageKind::CantBootstrap => Self::Directory,
            _ => Self::Unreachable,
        }
    }
}

impl From<arti_client::Error> for Issue {
    fn from(error: arti_client::Error) -> Self {
        use ErrorKind::*;
        match error.kind() {
            PersistentStateAccessFailed
            | PersistentStateCorrupted
            | CacheAccessFailed
            | CacheCorrupted
            | FsPermissions
            | LocalResourceAlreadyInUse
            | KeystoreAccessFailed
            | KeystoreCorrupted => Self::Storage,
            ClockSkew => Self::Clock,
            DirectoryExpired | TorDirectoryError | TorDirectoryUnusable | TorDocumentRejected => {
                Self::Directory
            }
            LocalNetworkError => Self::Network,
            TorAccessFailed | TorNetworkTimeout | NoPath => Self::Unreachable,
            _ => Self::Runtime,
        }
    }
}

type Status = (i32, u16, Issue); // Publish progress, port and diagnosis together.

const MAX_STREAMS: usize = 64;

/// The destinations on the public Internet that may go to Tor. The app must not
/// have resolved the name itself, so a numeric address is refused. Onion
/// services are refused too, see streams.rs for the exceptions on Android.
fn allowed(host: &str, port: u16) -> bool {
    let onion = host.trim_end_matches('.').to_ascii_lowercase();
    port == 443
        && host.contains('.')
        && host.is_ascii()
        && host.parse::<IpAddr>().is_err()
        && !onion.ends_with(".onion")
}

/// How the app asks for streams.
trait Access: Send + 'static {
    type Request: Send + 'static;
    /// Called once Tor is ready. Returns the port to publish, or 0 without one.
    async fn open(&mut self) -> Result<u16, Issue>;
    /// Must be cancel safe.
    async fn next(&mut self) -> Result<Self::Request, Issue>;
    fn serve<F, T>(
        request: Self::Request,
        connect: impl FnOnce(String, u16) -> F + Send,
    ) -> impl Future<Output = ()> + Send
    where
        F: Future<Output = Result<T, ErrorKind>> + Send,
        T: AsyncRead + AsyncWrite + Send + Unpin;
}

pub struct EchoTor {
    opener: Option<Opener>,
    status: watch::Receiver<Status>,
    stop: oneshot::Sender<()>,
    worker: thread::JoinHandle<()>,
}

fn config(root: &Path) -> TorClientConfigBuilder {
    TorClientConfigBuilder::from_directories(root.join("state"), root.join("cache"))
}

const BLOCKED_GRACE: Duration = Duration::from_secs(30);

fn check_blocked(
    blocked_since: &mut Option<time::Instant>,
    now: time::Instant,
    ready: bool,
    blockage: Option<Issue>,
    grace: Duration,
) -> (Issue, bool) {
    if !ready && let Some(issue) = blockage {
        if issue == Issue::None {
            *blocked_since = None;
            return (Issue::None, false);
        }
        let since = *blocked_since.get_or_insert(now);
        return (issue, now.saturating_duration_since(since) >= grace);
    }
    *blocked_since = None;
    (Issue::None, false)
}

async fn run(
    config: TorClientConfigBuilder,
    access: impl Access,
    status: watch::Sender<Status>,
) -> Result<(), Issue> {
    let client = TorClient::builder()
        .config(config.build().map_err(|_| Issue::Runtime)?)
        .bootstrap_behavior(BootstrapBehavior::Manual)
        .create_unbootstrapped_async()
        .await?;

    let mut tick = time::interval(Duration::from_millis(500));
    let bootstrap = client.bootstrap();
    tokio::pin!(bootstrap);
    loop {
        tokio::select! {
            result = &mut bootstrap => {
                result?;
                break;
            }
            _ = tick.tick() => {
                let health = client.bootstrap_status();
                let percent = (health.as_frac() * 100.0) as i32;
                let issue = health.blocked().map_or(Issue::None, |b| b.kind().into());
                status.send_replace((percent.clamp(0, 99), 0, issue));
            }
        }
    }

    // A cached consensus can make bootstrap succeed before the first circuit
    // opens. Arti alone dials peers.
    let dialer = Arc::clone(&client);
    serve(
        access,
        &status,
        || {
            let health = client.bootstrap_status();
            let blockage = health.blocked().map(|b| b.kind().into());
            (health.ready_for_traffic(), blockage)
        },
        move |host, port| {
            let client = Arc::clone(&dialer);
            async move {
                client
                    .connect((host.as_str(), port))
                    .await
                    .map_err(|e| e.kind())
            }
        },
    )
    .await
}

async fn serve<A, F, T>(
    mut access: A,
    status: &watch::Sender<Status>,
    health: impl Fn() -> (bool, Option<Issue>),
    connect: impl Fn(String, u16) -> F + Clone + Send + 'static,
) -> Result<(), Issue>
where
    A: Access,
    F: Future<Output = Result<T, ErrorKind>> + Send + 'static,
    T: AsyncRead + AsyncWrite + Send + Unpin + 'static,
{
    let port = access.open().await?;
    status.send_replace((100, port, Issue::None));
    let mut tick = time::interval(Duration::from_millis(500));
    let mut blocked_since = None;
    let mut reported_issue = Issue::None;
    let mut streams = JoinSet::new();
    loop {
        tokio::select! {
            request = access.next(), if streams.len() < MAX_STREAMS => {
                streams.spawn(A::serve(request?, connect.clone()));
            }
            _ = streams.join_next(), if !streams.is_empty() => {}
            _ = tick.tick() => {
                let (ready, blockage) = health();
                let (issue, should_fail) = check_blocked(
                    &mut blocked_since,
                    time::Instant::now(),
                    ready,
                    blockage,
                    BLOCKED_GRACE,
                );
                if issue != reported_issue {
                    reported_issue = issue;
                    status.send_replace((100, port, issue));
                }
                if should_fail {
                    return Err(issue);
                }
            }
        }
    }
}

fn start<F>(
    opener: Option<Opener>,
    run: impl FnOnce(watch::Sender<Status>) -> F + Send + 'static,
) -> std::io::Result<EchoTor>
where
    F: Future<Output = Result<(), Issue>>,
{
    let (tx, status) = watch::channel((0, 0, Issue::None));
    let (stop, shutdown) = oneshot::channel();
    let worker = thread::Builder::new()
        .name("echo-tor".into())
        .spawn(move || {
            let Ok(runtime) = Builder::new_multi_thread()
                .worker_threads(2)
                .thread_name("echo-arti")
                .enable_all()
                .build()
            else {
                return;
            };
            runtime.block_on(async move {
                // Cancellation also drops bootstrap, the listener and every stream.
                tokio::select! {
                    biased;
                    _ = shutdown => {}
                    result = run(tx.clone()) => {
                        tx.send_replace((-1, 0, result.err().unwrap_or(Issue::Runtime)));
                    }
                }
            });
        })?;
    Ok(EchoTor {
        opener,
        status,
        stop,
        worker,
    })
}

/// # Safety
/// The pointer must be a valid NUL-terminated string for the duration of this call.
unsafe fn directory(root: *const c_char) -> Option<TorClientConfigBuilder> {
    let root = Path::new(OsStr::from_bytes(
        unsafe { CStr::from_ptr(root) }.to_bytes(),
    ));
    root.is_absolute().then(|| config(root))
}

fn handle(client: std::io::Result<EchoTor>) -> *mut EchoTor {
    client.map_or(ptr::null_mut(), |client| Box::into_raw(Box::new(client)))
}

/// Serves streams through SOCKS5 on a local port, see echo_tor_status.
///
/// # Safety
/// Both pointers must be valid NUL-terminated strings for the duration of this call.
#[cfg(any(test, not(target_os = "android")))]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_start(
    root: *const c_char,
    password: *const c_char,
) -> *mut EchoTor {
    let config = unsafe { directory(root) };
    let password = unsafe { CStr::from_ptr(password) }.to_bytes();
    let Some(config) = config.filter(|_| password.len() == 32) else {
        return ptr::null_mut();
    };
    let access = socks::Proxy::new(password);
    handle(start(None, |status| run(config, access, status)))
}

/// Serves streams only through echo_tor_open. Nothing listens and the port in
/// the status stays 0.
///
/// # Safety
/// The pointer must be a valid NUL-terminated string for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_start_direct(root: *const c_char) -> *mut EchoTor {
    let Some(config) = (unsafe { directory(root) }) else {
        return ptr::null_mut();
    };
    let (opener, requests) = streams::session();
    handle(start(Some(opener), |status| run(config, requests, status)))
}

/// Asks for a stream and returns its number at once, see echo_tor_connect.
/// Returns 0 if Tor is not ready or the destination is not allowed.
///
/// # Safety
/// The handle must be live and the host readable for the given length.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_open(
    handle: *const EchoTor,
    host: *const u8,
    length: usize,
    port: u16,
) -> u64 {
    let client = unsafe { &*handle };
    let host = str::from_utf8(unsafe { slice::from_raw_parts(host, length) });
    match (&client.opener, host) {
        (Some(opener), Ok(host)) if client.status.borrow().0 == 100 => opener.open(host, port),
        _ => 0,
    }
}

/// Closes all streams of this client without blocking, unlike echo_tor_stop.
///
/// # Safety
/// The handle must be live.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_close_all(handle: *const EchoTor) {
    if let Some(opener) = unsafe { &(*handle).opener } {
        opener.close();
    }
}

/// # Safety
/// The session thread owns a live handle and supplies writable port and issue outputs.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_status(
    handle: *const EchoTor,
    port: *mut u16,
    issue: *mut u16,
) -> i32 {
    let client = unsafe { &*handle };
    let (percent, current, problem) = *client.status.borrow();
    if percent >= 0 && client.status.has_changed().is_err() {
        // Never keep publishing a port from a worker that exited unexpectedly.
        unsafe {
            *port = 0;
            *issue = Issue::Runtime as u16
        };
        return -1;
    }
    unsafe {
        *port = current;
        *issue = problem as u16
    };
    percent
}

/// # Safety
/// Consume the unique handle returned by a start function exactly once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_stop(handle: *mut EchoTor) {
    let client = unsafe { Box::from_raw(handle) };
    let _ = client.stop.send(());
    let _ = client.worker.join();
}

#[cfg(test)]
mod tests {
    use super::*;
    use arti_client::config::dir::FallbackDir;
    use std::{
        io::{Read, Write},
        net::Ipv4Addr,
    };
    use tokio::{io::AsyncReadExt, net::TcpListener};

    #[tokio::test]
    async fn cancel_and_restart_during_bootstrap() {
        let root = tempfile::tempdir().unwrap();
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let mut local = FallbackDir::builder();
        local
            .rsa_identity([23; 20].into())
            .ed_identity([99; 32].into())
            .orports()
            .push(listener.local_addr().unwrap());
        let mut config = config(root.path());
        // Use only our loopback listener, including on an Internet-connected host.
        config.tor_network().set_fallback_caches(vec![local]);
        for direct in [false, false, true, true] {
            let config = config.clone();
            let client = if direct {
                let (opener, requests) = streams::session();
                start(Some(opener), |status| run(config, requests, status))
            } else {
                let access = socks::Proxy::new(&[0; 32]);
                start(None, |status| run(config, access, status))
            };
            let handle = Box::into_raw(Box::new(client.unwrap()));
            let hello = time::timeout(Duration::from_secs(5), async {
                let (mut socket, _) = listener.accept().await.unwrap();
                socket.read_u8().await.unwrap()
            })
            .await;
            let mut port = 1;
            let mut issue = u16::MAX;
            let percent = unsafe { echo_tor_status(handle, &mut port, &mut issue) };
            let host = "relay.invalid";
            let stream = unsafe { echo_tor_open(handle, host.as_ptr(), host.len(), 443) };
            unsafe { echo_tor_stop(handle) };
            assert_eq!(hello.unwrap(), 22); // TLS Handshake
            assert!((0..100).contains(&percent));
            assert_eq!(port, 0);
            assert_eq!(issue, Issue::None as u16);
            assert_eq!(stream, 0);
            assert!(root.path().join("state").is_dir());
            assert!(root.path().join("cache").is_dir());
        }
    }

    #[test]
    fn socks_port_opens_after_bootstrap_and_closes_on_stop() {
        let access = socks::Proxy::new(b"token");
        let mut client = start(None, |status| async move {
            serve(
                access,
                &status,
                || (true, None),
                |host, port| async move {
                    assert_eq!((host.as_str(), port), ("relay.invalid", 443));
                    let (near, far) = tokio::io::duplex(64);
                    tokio::spawn(async move {
                        let (mut input, mut output) = tokio::io::split(far);
                        tokio::io::copy(&mut input, &mut output).await
                    });
                    Ok(near)
                },
            )
            .await
        })
        .unwrap();
        while client.status.borrow_and_update().0 != 100 {
            thread::sleep(Duration::from_millis(1));
        }
        let handle = Box::into_raw(Box::new(client));
        let (mut port, mut issue) = (0, 0);
        assert_eq!(
            unsafe { echo_tor_status(handle, &mut port, &mut issue) },
            100
        );
        let mut qt = std::net::TcpStream::connect((Ipv4Addr::LOCALHOST, port)).unwrap();
        qt.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        qt.write_all(b"\x05\x01\x02\x01\x04echo\x05token\x05\x01\x00\x03\x0drelay.invalid\x01\xbb")
            .unwrap();
        qt.write_all(b"echo").unwrap();
        let mut reply = [0; 18];
        qt.read_exact(&mut reply).unwrap();
        assert_eq!(
            &reply,
            b"\x05\x02\x01\x00\x05\x00\x00\x01\x00\x00\x00\x00\x00\x00echo"
        );
        unsafe { echo_tor_stop(handle) };
        assert_eq!(qt.read(&mut reply).unwrap_or(0), 0);
        assert!(std::net::TcpStream::connect((Ipv4Addr::LOCALHOST, port)).is_err());
    }

    #[test]
    fn transient_blockage_clears_without_error() {
        let start = time::Instant::now();
        let mut since = None;
        assert_eq!(
            check_blocked(&mut since, start, false, Some(Issue::Network), BLOCKED_GRACE),
            (Issue::Network, false)
        );
        assert_eq!(
            check_blocked(
                &mut since,
                start + Duration::from_secs(29),
                false,
                Some(Issue::Network),
                BLOCKED_GRACE,
            ),
            (Issue::Network, false)
        );
        assert_eq!(
            check_blocked(
                &mut since,
                start + Duration::from_secs(29),
                true,
                None,
                BLOCKED_GRACE,
            ),
            (Issue::None, false)
        );
        assert_eq!(since, None);
        // A new blockage after recovery gets a fresh grace window.
        assert_eq!(
            check_blocked(
                &mut since,
                start + Duration::from_secs(40),
                false,
                Some(Issue::Filtered),
                BLOCKED_GRACE,
            ),
            (Issue::Filtered, false)
        );
        assert_eq!(
            check_blocked(
                &mut since,
                start + Duration::from_secs(69),
                false,
                Some(Issue::Filtered),
                BLOCKED_GRACE,
            ),
            (Issue::Filtered, false)
        );
    }

    #[test]
    fn sustained_blockage_fails_after_grace() {
        let start = time::Instant::now();
        let mut since = None;
        assert_eq!(
            check_blocked(&mut since, start, false, Some(Issue::Directory), BLOCKED_GRACE),
            (Issue::Directory, false)
        );
        assert_eq!(
            check_blocked(
                &mut since,
                start + BLOCKED_GRACE,
                false,
                Some(Issue::Directory),
                BLOCKED_GRACE,
            ),
            (Issue::Directory, true)
        );
        // Issue::None (BlockageKind::Disabled) clears the timer.
        assert_eq!(
            check_blocked(
                &mut since,
                start + BLOCKED_GRACE + Duration::from_secs(1),
                false,
                Some(Issue::None),
                BLOCKED_GRACE,
            ),
            (Issue::None, false)
        );
        assert_eq!(since, None);
    }
}
