//! The Tor client shares Echo's process. Only its control handle crosses the C ABI.
//! Qt retains ownership of TLS, WebSocket and HTTP above the local SOCKS tunnel.
mod socks;

use arti_client::{
    BootstrapBehavior, ErrorKind, HasKind, TorClient, config::TorClientConfigBuilder,
    status::BlockageKind,
};
use std::{
    ffi::{CStr, OsStr, c_char},
    net::Ipv4Addr,
    os::unix::ffi::OsStrExt,
    path::{Path, PathBuf},
    ptr,
    sync::Arc,
    thread,
    time::Duration,
};
use tokio::{
    net::TcpListener,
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

pub struct EchoTor {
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
    password: Arc<[u8]>,
    status: &watch::Sender<Status>,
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

    // Never publish a listener during bootstrap. A cached consensus can make
    // bootstrap succeed before the first circuit opens. Arti alone dials peers.
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
        .await
        .map_err(|_| Issue::Listener)?;
    let port = listener.local_addr().map_err(|_| Issue::Listener)?.port();
    status.send_replace((100, port, Issue::None));
    let mut blocked_since = None;
    let mut reported_issue = Issue::None;
    let mut streams = JoinSet::new();
    loop {
        tokio::select! {
            incoming = listener.accept(), if streams.len() < 64 => {
                let (socket, _) = incoming.map_err(|_| Issue::Listener)?;
                let client = Arc::clone(&client);
                let password = Arc::clone(&password);
                streams.spawn(async move {
                    let _ = socks::tunnel(socket, &password, |host| async move {
                        client.connect((host.as_str(), 443)).await.map_err(|e| e.kind())
                    }).await;
                });
            }
            _ = streams.join_next(), if !streams.is_empty() => {}
            _ = tick.tick() => {
                let health = client.bootstrap_status();
                let (issue, should_fail) = check_blocked(
                    &mut blocked_since,
                    time::Instant::now(),
                    health.ready_for_traffic(),
                    health.blocked().map(|b| b.kind().into()),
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

fn start(config: TorClientConfigBuilder, password: Arc<[u8]>) -> std::io::Result<EchoTor> {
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
                    result = run(config, password, &tx) => {
                        tx.send_replace((-1, 0, result.err().unwrap_or(Issue::Runtime)));
                    }
                }
            });
        })?;
    Ok(EchoTor {
        status,
        stop,
        worker,
    })
}

/// # Safety
/// Both pointers must be valid NUL-terminated strings for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_start(
    root: *const c_char,
    password: *const c_char,
) -> *mut EchoTor {
    let root = PathBuf::from(OsStr::from_bytes(
        unsafe { CStr::from_ptr(root) }.to_bytes(),
    ));
    let password = unsafe { CStr::from_ptr(password) }.to_bytes();
    if !root.is_absolute() || password.len() != 32 {
        return ptr::null_mut();
    }
    match start(config(&root), Arc::from(password)) {
        Ok(client) => Box::into_raw(Box::new(client)),
        Err(_) => ptr::null_mut(),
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
/// Consume the unique handle returned by echo_tor_start exactly once.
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
    use tokio::io::AsyncReadExt;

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
        for _ in 0..2 {
            let client = start(config.clone(), Arc::from([0u8; 32])).unwrap();
            let handle = Box::into_raw(Box::new(client));
            let hello = time::timeout(Duration::from_secs(5), async {
                let (mut socket, _) = listener.accept().await.unwrap();
                socket.read_u8().await.unwrap()
            })
            .await;
            let mut port = 1;
            let mut issue = u16::MAX;
            let percent = unsafe { echo_tor_status(handle, &mut port, &mut issue) };
            unsafe { echo_tor_stop(handle) };
            assert_eq!(hello.unwrap(), 22); // TLS Handshake
            assert!((0..100).contains(&percent));
            assert_eq!(port, 0);
            assert_eq!(issue, Issue::None as u16);
            assert!(root.path().join("state").is_dir());
            assert!(root.path().join("cache").is_dir());
        }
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
