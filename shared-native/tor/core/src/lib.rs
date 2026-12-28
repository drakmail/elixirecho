//! The Tor client of all Echo clients. Arti runs in the process of the app. This
//! crate starts and stops it, reports the progress and the reasons of failures and
//! connects to the few destinations that Echo needs. The app keeps its own TLS,
//! WebSocket and HTTP and only gets plain streams.
//!
//! How the app asks for a stream is up to its front, see [`Access`]: a local SOCKS
//! proxy for Qt, numbered streams for Android, UniFFI for Swift. A front never sees
//! Arti itself. It can only name a [`Target`], so all of them follow the same rules.
#[cfg(not(any(feature = "native-tls", feature = "rustls")))]
compile_error!("A front chooses the TLS library of Arti. Build the whole workspace or a front.");

mod folder;
mod issue;
mod target;

use arti_client::{BootstrapBehavior, HasKind, TorClient, config::TorClientConfigBuilder};
use folder::Claim;
use std::{future::Future, io, path::Path, sync::Arc, thread, time::Duration};
use tokio::{
    io::{AsyncRead, AsyncWrite},
    runtime::{Builder, Handle},
    sync::{oneshot, watch},
    task::JoinSet,
    time,
};

pub use arti_client::ErrorKind;
pub use issue::Issue;
pub use target::Target;
#[cfg(feature = "onion")]
pub use target::onion_relays;

/// How many streams can be open or connecting at the same time.
pub const MAX_STREAMS: usize = 64;

/// How long a working client may stay without a connection before it fails.
const BLOCKED_GRACE: Duration = Duration::from_secs(30);

const TICK: Duration = Duration::from_millis(500);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Status {
    /// 100 once Tor is ready, -1 after the client has failed for good.
    pub percent: i32,
    /// What is wrong now. Arti may still recover unless the client has failed.
    pub issue: Issue,
}

impl Status {
    const fn new(percent: i32, issue: Issue) -> Self {
        Self { percent, issue }
    }

    pub fn ready(self) -> bool {
        self.percent == 100
    }
}

/// How the app asks for streams.
pub trait Access: Send + 'static {
    type Request: Send + 'static;
    /// Called once Tor is ready, before the status says so.
    fn open(&mut self) -> impl Future<Output = Result<(), Issue>>;
    /// Must be cancel safe.
    fn next(&mut self) -> impl Future<Output = Result<Self::Request, Issue>>;
    /// Ends together with the stream. No other connection exists for the front.
    fn serve<F, T>(
        request: Self::Request,
        connect: impl FnOnce(Target) -> F + Send,
    ) -> impl Future<Output = ()> + Send
    where
        F: Future<Output = Result<T, ErrorKind>> + Send,
        T: AsyncRead + AsyncWrite + Send + Unpin + 'static;
}

/// A running Tor client with its own thread and runtime. Dropping it cancels
/// everything as [`Client::stop`] does, but does not wait.
pub struct Client {
    status: watch::Receiver<Status>,
    runtime: Handle,
    stop: oneshot::Sender<()>,
    worker: thread::JoinHandle<()>,
}

impl Client {
    /// Never blocks and does not fail because of the folder: the status has the
    /// reason then. The state of Tor stays in the folder, so that the next start is
    /// faster and uses the same guards.
    pub fn start(folder: &Path, access: impl Access) -> io::Result<Self> {
        let Ok(folder) = folder::prepare(folder) else {
            let failed = Status::new(-1, Issue::Storage);
            return Self::spawn(failed, async |_, _| Err(Issue::Storage));
        };
        Self::launch(config(&folder), folder, access)
    }

    fn launch(
        config: TorClientConfigBuilder,
        folder: std::path::PathBuf,
        access: impl Access,
    ) -> io::Result<Self> {
        Self::spawn(Status::new(0, Issue::None), async move |status, claim| {
            *claim = Some(Claim::new(&folder).await);
            run(config, access, status).await
        })
    }

    /// Runs until the work ends or the client stops. The claim is released after
    /// the runtime with all its tasks and files is gone.
    fn spawn(
        first: Status,
        work: impl AsyncFnOnce(&watch::Sender<Status>, &mut Option<Claim>) -> Result<(), Issue>
        + Send
        + 'static,
    ) -> io::Result<Self> {
        let (publish, status) = watch::channel(first);
        let (stop, stopped) = oneshot::channel();
        let runtime = Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("echo-arti")
            .enable_all()
            .build()?;
        let handle = runtime.handle().clone();
        let worker = thread::Builder::new()
            .name("echo-tor".into())
            .spawn(move || {
                let mut claim = None;
                runtime.block_on(async {
                    // Cancellation also drops bootstrap, the front and every stream.
                    tokio::select! {
                        biased;
                        _ = stopped => {}
                        result = work(&publish, &mut claim) => {
                            let issue = result.err().unwrap_or(Issue::Runtime);
                            update(&publish, Status::new(-1, issue));
                        }
                    }
                });
                drop(runtime);
                drop(claim);
            })?;
        Ok(Self {
            status,
            runtime: handle,
            stop,
            worker,
        })
    }

    /// A client that is ready at once and reaches the test instead of Tor.
    #[cfg(any(test, feature = "testing"))]
    pub fn without_tor<F, T>(
        access: impl Access,
        connect: impl Fn(Target) -> F + Clone + Send + 'static,
    ) -> Self
    where
        F: Future<Output = Result<T, ErrorKind>> + Send + 'static,
        T: AsyncRead + AsyncWrite + Send + Unpin + 'static,
    {
        let mut client = Self::spawn(Status::new(0, Issue::None), async move |status, _| {
            serve(access, status, || (true, None), connect).await
        })
        .unwrap();
        while !client.status.borrow_and_update().ready() {
            thread::sleep(Duration::from_millis(1));
        }
        client
    }

    /// A client that never gets ready.
    #[cfg(any(test, feature = "testing"))]
    pub fn unready() -> Self {
        let first = Status::new(0, Issue::None);
        Self::spawn(first, async |_, _| std::future::pending().await).unwrap()
    }

    pub fn status(&self) -> Status {
        let status = *self.status.borrow();
        if status.percent >= 0 && self.status.has_changed().is_err() {
            // The worker has exited unexpectedly. Never say that it still works.
            return Status::new(-1, Issue::Runtime);
        }
        status
    }

    /// Every change of the status. It ends when the client stops.
    pub fn watch(&self) -> watch::Receiver<Status> {
        self.status.clone()
    }

    /// Runs tasks that end together with the client.
    pub fn runtime(&self) -> &Handle {
        &self.runtime
    }

    /// Cancels everything and waits until nothing is left.
    pub fn stop(self) {
        let _ = self.stop.send(());
        let _ = self.worker.join();
    }
}

/// Wakes nobody if there is no news.
fn update(status: &watch::Sender<Status>, new: Status) {
    status.send_if_modified(|status| std::mem::replace(status, new) != new);
}

fn config(folder: &Path) -> TorClientConfigBuilder {
    TorClientConfigBuilder::from_directories(folder.join("state"), folder.join("cache"))
}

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
    status: &watch::Sender<Status>,
) -> Result<(), Issue> {
    // rustls has no default. Someone else may have chosen the same one already.
    #[cfg(feature = "rustls")]
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();

    // Manual: a stream never waits for bootstrap or starts it.
    let client = TorClient::builder()
        .config(config.build().map_err(|_| Issue::Runtime)?)
        .bootstrap_behavior(BootstrapBehavior::Manual)
        .create_unbootstrapped_async()
        .await?;

    let mut tick = time::interval(TICK);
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
                update(status, Status::new(percent.clamp(0, 99), issue));
            }
        }
    }

    // A cached consensus can make bootstrap succeed before the first circuit
    // opens. Arti alone dials peers.
    let dialer = Arc::clone(&client);
    serve(
        access,
        status,
        || {
            let health = client.bootstrap_status();
            let blockage = health.blocked().map(|b| b.kind().into());
            (health.ready_for_traffic(), blockage)
        },
        move |target| {
            let client = Arc::clone(&dialer);
            async move {
                client
                    .connect((target.host(), target.port()))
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
    connect: impl Fn(Target) -> F + Clone + Send + 'static,
) -> Result<(), Issue>
where
    A: Access,
    F: Future<Output = Result<T, ErrorKind>> + Send + 'static,
    T: AsyncRead + AsyncWrite + Send + Unpin + 'static,
{
    access.open().await?;
    update(status, Status::new(100, Issue::None));
    let mut tick = time::interval(TICK);
    let mut blocked_since = None;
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
                update(status, Status::new(100, issue));
                if should_fail {
                    return Err(issue);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use arti_client::config::dir::FallbackDir;
    use std::{
        fs,
        net::Ipv4Addr,
        sync::atomic::{AtomicUsize, Ordering},
    };
    use tokio::{io::AsyncReadExt, net::TcpListener, sync::mpsc};

    const SOON: Duration = Duration::from_secs(5);

    /// Asks for the destinations that the test names.
    struct Names(mpsc::UnboundedReceiver<&'static str>);

    impl Access for Names {
        type Request = &'static str;

        async fn open(&mut self) -> Result<(), Issue> {
            Ok(())
        }

        async fn next(&mut self) -> Result<Self::Request, Issue> {
            self.0.recv().await.ok_or(Issue::Runtime)
        }

        async fn serve<F, T>(host: Self::Request, connect: impl FnOnce(Target) -> F + Send)
        where
            F: Future<Output = Result<T, ErrorKind>> + Send,
            T: AsyncRead + AsyncWrite + Send + Unpin + 'static,
        {
            if let Ok(mut stream) = connect(Target::public(host, 443).unwrap()).await {
                let _ = stream.read_u8().await;
            }
        }
    }

    fn names() -> (mpsc::UnboundedSender<&'static str>, Names) {
        let (sender, names) = mpsc::unbounded_channel();
        (sender, Names(names))
    }

    /// Uses only our loopback listener, even on a host with Internet.
    async fn offline(folder: &Path) -> (TcpListener, TorClientConfigBuilder) {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let mut local = FallbackDir::builder();
        local
            .rsa_identity([23; 20].into())
            .ed_identity([99; 32].into())
            .orports()
            .push(listener.local_addr().unwrap());
        let mut config = config(folder);
        config.tor_network().set_fallback_caches(vec![local]);
        (listener, config)
    }

    #[tokio::test]
    async fn cancel_and_restart_during_bootstrap() {
        let root = tempfile::tempdir().unwrap();
        let folder = folder::prepare(&root.path().join("tor")).unwrap();
        let (listener, config) = offline(&folder).await;
        for wait in [true, false, false, true, true] {
            let (_names, access) = names();
            let client = Client::launch(config.clone(), folder.clone(), access).unwrap();
            let hello = time::timeout(SOON, async {
                let (mut socket, _) = listener.accept().await.unwrap();
                (socket.read_u8().await.unwrap(), socket)
            })
            .await;
            let status = client.status();
            assert!((0..100).contains(&status.percent));
            assert_eq!(status.issue, Issue::None);
            let watch = client.watch();
            if wait {
                client.stop();
                assert!(watch.has_changed().is_err());
            } else {
                // The next client waits for this one, see Claim.
                drop(client);
            }
            assert_eq!(hello.unwrap().0, 22); // TLS Handshake
            assert!(folder.join("state").is_dir());
            assert!(folder.join("cache").is_dir());
        }
    }

    #[test]
    fn unusable_folder_is_a_storage_issue() {
        let root = tempfile::tempdir().unwrap();
        let folder = root.path().join("tor");
        let failed = Status::new(-1, Issue::Storage);
        let (_names, access) = names();
        let client = Client::start(Path::new("relative"), access).unwrap();
        assert_eq!(client.status(), failed);
        client.stop();

        // Arti itself refuses this one, before any connection.
        fs::create_dir(&folder).unwrap();
        fs::write(folder.join("state"), "").unwrap();
        let (_names, access) = names();
        let client = Client::start(&folder, access).unwrap();
        for _ in 0..5000 {
            if client.status() == failed {
                break;
            }
            thread::sleep(Duration::from_millis(1));
        }
        assert_eq!(client.status(), failed);
        client.stop();
    }

    #[test]
    fn unexpected_exit_is_a_failure() {
        let first = Status::new(0, Issue::None);
        let client = Client::spawn(first, async |_, _| panic!("Expected in this test")).unwrap();
        for _ in 0..5000 {
            if client.watch().has_changed().is_err() {
                break;
            }
            thread::sleep(Duration::from_millis(1));
        }
        assert_eq!(client.status(), Status::new(-1, Issue::Runtime));
        client.stop();
    }

    #[test]
    fn streams_are_bounded_and_end_with_the_client() {
        static OPEN: AtomicUsize = AtomicUsize::new(0);
        struct Held;
        impl Drop for Held {
            fn drop(&mut self) {
                OPEN.fetch_sub(1, Ordering::SeqCst);
            }
        }
        let (sender, access) = names();
        let client = Client::without_tor(access, |target| {
            assert_eq!((target.host(), target.port()), ("relay.invalid", 443));
            OPEN.fetch_add(1, Ordering::SeqCst);
            let held = Held;
            async move {
                let _held = held;
                std::future::pending::<Result<tokio::io::DuplexStream, _>>().await
            }
        });
        for _ in 0..MAX_STREAMS + 1 {
            sender.send("relay.invalid").unwrap();
        }
        for _ in 0..5000 {
            if OPEN.load(Ordering::SeqCst) == MAX_STREAMS {
                break;
            }
            thread::sleep(Duration::from_millis(1));
        }
        thread::sleep(Duration::from_millis(50));
        assert_eq!(OPEN.load(Ordering::SeqCst), MAX_STREAMS);
        assert!(client.status().ready());
        client.stop();
        assert_eq!(OPEN.load(Ordering::SeqCst), 0);
        assert!(sender.send("relay.invalid").is_err());
    }

    #[test]
    fn transient_blockage_clears_without_error() {
        let start = time::Instant::now();
        let mut since = None;
        assert_eq!(
            check_blocked(
                &mut since,
                start,
                false,
                Some(Issue::Network),
                BLOCKED_GRACE
            ),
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
            check_blocked(
                &mut since,
                start,
                false,
                Some(Issue::Directory),
                BLOCKED_GRACE
            ),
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
