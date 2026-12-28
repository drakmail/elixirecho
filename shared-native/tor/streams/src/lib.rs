//! The Tor client for Android. It has no proxy, and nothing listens. The
//! app names a host and gets a number. Behind the number is one end of an
//! unnamed socket pair, so that the kernel supplies buffers and timeouts.
//! Descriptors never leave this module: an operation in progress holds the
//! socket until it returns, and numbers are not reused. A late call can't reach
//! another stream.
use echo_tor_core::{Access, Client, ErrorKind, Issue, MAX_STREAMS, Target};
use std::{
    collections::BTreeMap,
    ffi::{CStr, OsStr, c_char},
    future::Future,
    io::{self, Read, Write},
    mem,
    net::Shutdown,
    os::unix::{ffi::OsStrExt, net::UnixStream},
    path::Path,
    ptr, slice, str,
    sync::{
        Arc, Condvar, Mutex,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, copy, split},
    sync::{mpsc, watch},
    time::sleep,
};

// Results of the C functions, next to 0 for success and the number of bytes.
// Keep in sync with TorClient in ArtiSockets.kt.
const TIMED_OUT: i32 = -1;
const FAILED: i32 = -2;

/// How long data written before close may still take to leave, as with TCP.
const LINGER: Duration = Duration::from_secs(5);

static STREAMS: Mutex<BTreeMap<u64, Arc<Stream>>> = Mutex::new(BTreeMap::new());
static NUMBER: AtomicU64 = AtomicU64::new(1);

fn number() -> u64 {
    NUMBER.fetch_add(1, Ordering::Relaxed)
}

fn find(id: u64) -> Option<Arc<Stream>> {
    STREAMS.lock().unwrap().get(&id).cloned()
}

fn close_session(session: u64) {
    let mut streams = STREAMS.lock().unwrap();
    streams.retain(|_, stream| {
        let keep = stream.session != session;
        if !keep {
            stream.close();
        }
        keep
    });
}

enum State {
    Connecting,
    Open(Arc<UnixStream>),
    Closed,
}

struct Stream {
    session: u64,
    target: Target,
    state: Mutex<State>,
    connected: Condvar,
    closed: watch::Sender<bool>,
    // The other side has finished. Without this mark the end of the socket
    // pair means a broken stream and must not look like the end of the data.
    ended: AtomicBool,
}

impl Stream {
    /// Never blocks, and wakes every thread that waits for this stream.
    fn close(&self) {
        let state = mem::replace(&mut *self.state.lock().unwrap(), State::Closed);
        if let State::Open(socket) = state {
            let _ = socket.shutdown(Shutdown::Both);
        }
        self.connected.notify_all();
        self.closed.send_replace(true);
    }

    async fn wait_closed(&self) {
        let _ = self.closed.subscribe().wait_for(|closed| *closed).await;
    }

    /// Returns Arti's end, unless the app has closed the stream in the meantime.
    fn open(&self) -> io::Result<tokio::net::UnixStream> {
        let (app, tor) = UnixStream::pair()?;
        tor.set_nonblocking(true)?;
        let tor = tokio::net::UnixStream::from_std(tor)?;
        let mut state = self.state.lock().unwrap();
        if !matches!(*state, State::Connecting) {
            return Err(io::ErrorKind::NotConnected.into());
        }
        *state = State::Open(Arc::new(app));
        self.connected.notify_all();
        Ok(tor)
    }

    fn socket(&self) -> Option<Arc<UnixStream>> {
        match &*self.state.lock().unwrap() {
            State::Open(socket) => Some(Arc::clone(socket)),
            _ => None,
        }
    }

    fn connect(&self, timeout: Option<Duration>) -> i32 {
        let connecting = |state: &mut State| matches!(state, State::Connecting);
        let state = self.state.lock().unwrap();
        let state = match timeout {
            None => self.connected.wait_while(state, connecting).unwrap(),
            Some(limit) => {
                let waited = self.connected.wait_timeout_while(state, limit, connecting);
                waited.unwrap().0
            }
        };
        match *state {
            State::Connecting => TIMED_OUT,
            State::Open(_) => 0,
            State::Closed => FAILED,
        }
    }

    /// Returns 0 only after the other side has properly finished.
    fn read(&self, buffer: &mut [u8], timeout: Option<Duration>) -> i32 {
        let Some(socket) = self.socket() else {
            return FAILED;
        };
        if socket.set_read_timeout(timeout).is_err() {
            return FAILED;
        }
        loop {
            return match (&*socket).read(buffer) {
                Ok(0) if !self.ended.load(Ordering::Acquire) => FAILED,
                Ok(count) => count as i32,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => TIMED_OUT,
                Err(_) => FAILED,
            };
        }
    }

    fn write(&self, data: &[u8]) -> i32 {
        // A closed stream doesn't raise SIGPIPE: Android blocks it in all threads of an app.
        match self.socket().map(|socket| (&*socket).write_all(data)) {
            Some(Ok(())) => 0,
            _ => FAILED,
        }
    }

    fn shutdown(&self, how: Shutdown) {
        if let Some(socket) = self.socket() {
            let _ = socket.shutdown(how);
        }
    }
}

/// The app's side of a session. Closing the session closes all of its streams.
struct Opener {
    session: u64,
    requests: mpsc::Sender<Arc<Stream>>,
}

/// The worker's side. Dropping it, for whatever reason, closes all streams too.
struct Requests {
    session: u64,
    queue: mpsc::Receiver<Arc<Stream>>,
}

fn session() -> (Opener, Requests) {
    let session = number();
    let (requests, queue) = mpsc::channel(MAX_STREAMS);
    (Opener { session, requests }, Requests { session, queue })
}

impl Opener {
    /// Never blocks. Returns 0 if the stream is refused.
    fn open(&self, host: &str, port: u16) -> u64 {
        let target = Target::public(host, port).or_else(|| Target::onion_relay(host, port));
        let Some(target) = target else {
            return 0;
        };
        let stream = Arc::new(Stream {
            session: self.session,
            target,
            state: Mutex::new(State::Connecting),
            connected: Condvar::new(),
            closed: watch::Sender::new(false),
            ended: AtomicBool::new(false),
        });
        // The worker first refuses requests and then closes the known streams.
        // Under this lock it can't miss one in between.
        let mut streams = STREAMS.lock().unwrap();
        if self.requests.try_send(Arc::clone(&stream)).is_err() {
            return 0;
        }
        let id = number();
        streams.insert(id, stream);
        id
    }

    fn close(&self) {
        close_session(self.session);
    }
}

impl Drop for Requests {
    fn drop(&mut self) {
        self.queue.close();
        close_session(self.session);
    }
}

impl Access for Requests {
    type Request = Arc<Stream>;

    async fn open(&mut self) -> Result<(), Issue> {
        Ok(())
    }

    async fn next(&mut self) -> Result<Arc<Stream>, Issue> {
        self.queue.recv().await.ok_or(Issue::Runtime)
    }

    async fn serve<F, T>(stream: Arc<Stream>, connect: impl FnOnce(Target) -> F + Send)
    where
        F: Future<Output = Result<T, ErrorKind>> + Send,
        T: AsyncRead + AsyncWrite + Send + Unpin + 'static,
    {
        let far = tokio::select! {
            biased;
            _ = stream.wait_closed() => return,
            far = connect(stream.target.clone()) => far,
        };
        let Ok(far) = far else {
            stream.close();
            return;
        };
        match stream.open() {
            Ok(near) => relay(&stream, near, far).await,
            Err(_) => stream.close(),
        }
    }
}

/// Leaving this function closes Arti's end. The app then sees a broken stream,
/// unless the other side has finished before.
async fn relay(
    stream: &Stream,
    mut near: tokio::net::UnixStream,
    far: impl AsyncRead + AsyncWrite + Unpin,
) {
    let (mut near_in, mut near_out) = near.split();
    let (mut far_in, mut far_out) = split(far);
    let upload = async {
        let sent = copy(&mut near_in, &mut far_out).await;
        // Tor has no half-open streams. If the app has only finished writing,
        // telling the other side now would cut off its reply. If the other
        // side is gone, its last data may still be on the way to the app.
        stream.wait_closed().await;
        if sent.is_ok() {
            let _ = far_out.shutdown().await;
        }
    };
    let download = async {
        let mut buffer = vec![0; 16384];
        loop {
            let count = far_in.read(&mut buffer).await?;
            if count == 0 {
                break;
            }
            // The app doesn't read any more, but it may still write.
            if near_out.write_all(&buffer[..count]).await.is_err() {
                return Ok(());
            }
        }
        stream.ended.store(true, Ordering::Release);
        let _ = near_out.shutdown().await;
        io::Result::Ok(())
    };
    let expired = async {
        stream.wait_closed().await;
        sleep(LINGER).await;
    };
    tokio::select! {
        _ = upload => {}
        Err(_) = download => {}
        _ = expired => {}
    }
}

fn limit(timeout_ms: i32) -> Option<Duration> {
    (timeout_ms > 0).then(|| Duration::from_millis(timeout_ms as u64))
}

pub struct EchoTor {
    client: Client,
    opener: Opener,
}

/// Starts the client and returns at once, see echo_tor_status.
///
/// # Safety
/// The pointer must be a valid NUL-terminated string for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_start_direct(folder: *const c_char) -> *mut EchoTor {
    let folder = Path::new(OsStr::from_bytes(
        unsafe { CStr::from_ptr(folder) }.to_bytes(),
    ));
    let (opener, requests) = session();
    match Client::start(folder, requests) {
        Ok(client) => Box::into_raw(Box::new(EchoTor { client, opener })),
        Err(_) => ptr::null_mut(),
    }
}

/// Returns the progress in percent, or -1 after a failure.
///
/// # Safety
/// The handle must be live and the output writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_status(handle: *const EchoTor, issue: *mut u16) -> i32 {
    let status = unsafe { &*handle }.client.status();
    unsafe { *issue = status.issue as u16 };
    status.percent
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
    let tor = unsafe { &*handle };
    match str::from_utf8(unsafe { slice::from_raw_parts(host, length) }) {
        Ok(host) if tor.client.status().ready() => tor.opener.open(host, port),
        _ => 0,
    }
}

/// Closes all streams of this client without blocking, unlike echo_tor_stop.
///
/// # Safety
/// The handle must be live.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_close_all(handle: *const EchoTor) {
    unsafe { &*handle }.opener.close();
}

/// Closes all streams and waits for the end of the client.
///
/// # Safety
/// The handle must come from echo_tor_start_direct and must not be used again.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_stop(handle: *mut EchoTor) {
    unsafe { Box::from_raw(handle) }.client.stop();
}

/// Waits until the stream is open. Like all calls below it accepts any number,
/// and 0 as the timeout means no limit.
#[unsafe(no_mangle)]
pub extern "C" fn echo_tor_connect(stream: u64, timeout_ms: i32) -> i32 {
    find(stream).map_or(FAILED, |s| s.connect(limit(timeout_ms)))
}

/// # Safety
/// The buffer must be writable for the given length, which must not be 0.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_read(
    stream: u64,
    buffer: *mut u8,
    length: usize,
    timeout_ms: i32,
) -> i32 {
    let buffer = unsafe { slice::from_raw_parts_mut(buffer, length) };
    find(stream).map_or(FAILED, |s| s.read(buffer, limit(timeout_ms)))
}

/// Writes everything or fails.
///
/// # Safety
/// The data must be readable for the given length.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_write(stream: u64, data: *const u8, length: usize) -> i32 {
    let data = unsafe { slice::from_raw_parts(data, length) };
    find(stream).map_or(FAILED, |s| s.write(data))
}

/// Ends one direction: what the app writes, or else what it reads.
#[unsafe(no_mangle)]
pub extern "C" fn echo_tor_shutdown(stream: u64, output: bool) {
    if let Some(s) = find(stream) {
        s.shutdown(if output {
            Shutdown::Write
        } else {
            Shutdown::Read
        });
    }
}

/// Wakes every call that waits for this stream. Closing twice has no effect.
#[unsafe(no_mangle)]
pub extern "C" fn echo_tor_close(stream: u64) {
    let closed = STREAMS.lock().unwrap().remove(&stream);
    if let Some(s) = closed {
        s.close();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use echo_tor_core::onion_relays;
    use std::{
        future::pending,
        pin::Pin,
        sync::mpsc as sync,
        task::{Context, Poll},
        thread::{self, JoinHandle},
    };
    use tokio::io::ReadBuf;

    const SOON: Duration = Duration::from_secs(3);

    /// The other side of a stream, with the destination that Arti was given.
    type Peer = (String, u16, UnixStream);

    /// A client that is ready at once and reaches the test instead of Tor.
    /// "hang.invalid" never answers and "refused.invalid" fails.
    struct App {
        handle: *mut EchoTor,
        peers: sync::Receiver<Peer>,
        attempts: Arc<AtomicU64>,
    }

    impl App {
        fn new() -> Self {
            let (sender, peers) = sync::channel();
            let attempts = Arc::new(AtomicU64::new(0));
            let started = Arc::clone(&attempts);
            let connect = move |target: Target| {
                started.fetch_add(1, Ordering::SeqCst);
                let sender = sender.clone();
                async move {
                    match target.host() {
                        "hang.invalid" => pending().await,
                        "refused.invalid" => Err(ErrorKind::RemoteConnectionRefused),
                        _ => {
                            let (near, far) = UnixStream::pair().unwrap();
                            near.set_nonblocking(true).unwrap();
                            far.set_read_timeout(Some(SOON)).unwrap();
                            let peer = (target.host().into(), target.port(), far);
                            sender.send(peer).unwrap();
                            Ok(tokio::net::UnixStream::from_std(near).unwrap())
                        }
                    }
                }
            };
            let (opener, requests) = session();
            let client = Client::without_tor(requests, connect);
            Self {
                handle: Box::into_raw(Box::new(EchoTor { client, opener })),
                peers,
                attempts,
            }
        }

        fn open(&self, host: &str) -> u64 {
            unsafe { echo_tor_open(self.handle, host.as_ptr(), host.len(), 443) }
        }

        fn connect(&self) -> (u64, UnixStream) {
            let id = self.open("relay.invalid");
            assert_eq!(echo_tor_connect(id, 3000), 0);
            (id, self.peers.recv_timeout(SOON).unwrap().2)
        }

        fn wait_for_attempts(&self, count: u64) {
            for _ in 0..3000 {
                if self.attempts.load(Ordering::SeqCst) == count {
                    return;
                }
                thread::sleep(Duration::from_millis(1));
            }
            panic!("{:?} attempts", self.attempts);
        }
    }

    impl Drop for App {
        fn drop(&mut self) {
            unsafe { echo_tor_stop(self.handle) };
        }
    }

    fn read(id: u64, timeout_ms: i32) -> Result<Vec<u8>, i32> {
        let mut buffer = [0; 100];
        let count = unsafe { echo_tor_read(id, buffer.as_mut_ptr(), buffer.len(), timeout_ms) };
        usize::try_from(count)
            .map(|count| buffer[..count].to_vec())
            .map_err(|_| count)
    }

    fn write(id: u64, data: &[u8]) -> i32 {
        unsafe { echo_tor_write(id, data.as_ptr(), data.len()) }
    }

    fn receive(peer: &mut UnixStream, count: usize) -> Vec<u8> {
        let mut data = vec![0; count];
        peer.read_exact(&mut data).unwrap();
        data
    }

    /// Runs a call that must block until the test does something.
    fn blocked<T: Send + 'static>(call: impl FnOnce() -> T + Send + 'static) -> JoinHandle<T> {
        let task = thread::spawn(call);
        thread::sleep(Duration::from_millis(100));
        assert!(!task.is_finished());
        task
    }

    fn finished<T>(task: JoinHandle<T>) -> T {
        for _ in 0..3000 {
            if task.is_finished() {
                return task.join().unwrap();
            }
            thread::sleep(Duration::from_millis(1));
        }
        panic!("Still blocked");
    }

    #[test]
    fn name_goes_to_arti_and_data_flows_both_ways() {
        let client = App::new();
        let id = client.open("Relay.invalid");
        assert_eq!(echo_tor_connect(id, 0), 0);
        let (host, port, mut peer) = client.peers.recv_timeout(SOON).unwrap();
        assert_eq!((host.as_str(), port), ("Relay.invalid", 443));
        assert_eq!(write(id, b"request"), 0);
        assert_eq!(receive(&mut peer, 7), b"request");
        // A timeout must leave the stream usable.
        assert_eq!(read(id, 1), Err(TIMED_OUT));
        peer.write_all(b"message").unwrap();
        assert_eq!(read(id, 3000).unwrap(), b"message");
        peer.write_all(b"end").unwrap();
        drop(peer);
        assert_eq!(read(id, 3000).unwrap(), b"end");
        assert_eq!(read(id, 3000).unwrap(), b"");
        echo_tor_close(id);
        echo_tor_close(id);
        assert_eq!(read(id, 3000), Err(FAILED));
        assert_eq!(write(id, b"late"), FAILED);
        assert_eq!(echo_tor_connect(id, 3000), FAILED);
    }

    #[test]
    fn only_names_on_the_https_port_after_bootstrap() {
        let client = App::new();
        for host in ["127.0.0.1", "::1", "localhost", "", "имя.invalid"] {
            assert_eq!(client.open(host), 0, "{host}");
        }
        let host = "relay.invalid";
        let open = |handle, port| unsafe { echo_tor_open(handle, host.as_ptr(), host.len(), port) };
        assert_eq!(open(client.handle, 80), 0);
        assert_eq!(client.attempts.load(Ordering::SeqCst), 0);

        let (opener, _requests) = session();
        let client = Client::unready();
        let handle = Box::into_raw(Box::new(EchoTor { client, opener }));
        assert_eq!(open(handle, 443), 0);
        unsafe { echo_tor_stop(handle) };
    }

    #[test]
    fn onion_relays_only_by_exact_name_and_port() {
        let client = App::new();
        let open = |host: &str, port| unsafe {
            echo_tor_open(client.handle, host.as_ptr(), host.len(), port)
        };
        for host in onion_relays() {
            let id = open(host, 80);
            assert_eq!(echo_tor_connect(id, 0), 0);
            let (name, port, _peer) = client.peers.recv_timeout(SOON).unwrap();
            assert_eq!((name.as_str(), port), (host, 80));
            echo_tor_close(id);
            for port in [0, 81, 443, 8080] {
                assert_eq!(open(host, port), 0, "{host}:{port}");
            }
            for name in [
                format!("{host}."),
                format!("www.{host}"),
                host.to_uppercase(),
                host.replacen(['b', 'g'], "c", 1),
            ] {
                assert_eq!(open(&name, 80), 0, "{name}");
                assert_eq!(open(&name, 443), 0, "{name}");
            }
        }
        for host in ["relay.invalid", "nostr.girino.org", "example.onion"] {
            assert_eq!(open(host, 80), 0, "{host}");
        }
        assert_eq!(open("example.onion", 443), 0);
        assert_eq!(client.attempts.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn failed_and_slow_connections() {
        let client = App::new();
        assert_eq!(
            echo_tor_connect(client.open("refused.invalid"), 3000),
            FAILED
        );
        let id = client.open("hang.invalid");
        assert_eq!(echo_tor_connect(id, 50), TIMED_OUT);
        assert_eq!(read(id, 50), Err(FAILED));
        echo_tor_close(id);
    }

    #[test]
    fn close_wakes_blocked_calls() {
        let client = App::new();
        let id = client.open("hang.invalid");
        let task = blocked(move || echo_tor_connect(id, 0));
        echo_tor_close(id);
        assert_eq!(finished(task), FAILED);

        let (id, _peer) = client.connect();
        let task = blocked(move || read(id, 0));
        echo_tor_close(id);
        assert_eq!(finished(task), Err(FAILED));

        let (id, _peer) = client.connect();
        let task = blocked(move || write(id, &vec![0; 16 << 20]));
        echo_tor_close(id);
        assert_eq!(finished(task), FAILED);
    }

    #[test]
    fn half_close_keeps_the_reply() {
        let client = App::new();
        let (id, mut peer) = client.connect();
        assert_eq!(write(id, b"request"), 0);
        echo_tor_shutdown(id, true);
        assert_eq!(write(id, b"more"), FAILED);
        assert_eq!(receive(&mut peer, 7), b"request");
        // Tor would close the whole stream here.
        peer.set_read_timeout(Some(Duration::from_millis(100)))
            .unwrap();
        assert_eq!(
            peer.read(&mut [0]).unwrap_err().kind(),
            io::ErrorKind::WouldBlock
        );
        peer.write_all(b"reply").unwrap();
        assert_eq!(read(id, 3000).unwrap(), b"reply");
        echo_tor_close(id);
        peer.set_read_timeout(Some(SOON)).unwrap();
        assert_eq!(peer.read(&mut [0]).unwrap(), 0);

        let (id, mut peer) = client.connect();
        echo_tor_shutdown(id, false);
        peer.write_all(b"unwanted").unwrap();
        assert_eq!(write(id, b"request"), 0);
        assert_eq!(receive(&mut peer, 7), b"request");
    }

    #[test]
    fn close_delivers_what_was_written() {
        let client = App::new();
        let (id, mut peer) = client.connect();
        let data = vec![7; 100_000];
        let copy = data.clone();
        let task = thread::spawn(move || (write(id, &copy), echo_tor_close(id)));
        let mut received = Vec::new();
        peer.read_to_end(&mut received).unwrap();
        assert_eq!(finished(task).0, 0);
        assert_eq!(received, data);
    }

    #[test]
    fn stop_ends_every_stream() {
        let client = App::new();
        let (reading, _peer) = client.connect();
        let connecting = client.open("hang.invalid");
        let reader = blocked(move || read(reading, 0));
        let connector = blocked(move || echo_tor_connect(connecting, 0));
        unsafe { echo_tor_close_all(client.handle) };
        // The app must not take this for the end of the data.
        assert_eq!(finished(reader), Err(FAILED));
        assert_eq!(finished(connector), FAILED);

        let (other, mut peer) = client.connect();
        let reader = blocked(move || read(other, 0));
        let session = find(other).unwrap().session;
        drop(client);
        assert_eq!(finished(reader), Err(FAILED));
        assert_eq!(peer.read(&mut [0]).unwrap(), 0);
        let streams = STREAMS.lock().unwrap();
        assert!(streams.values().all(|stream| stream.session != session));
        drop(streams);

        let next = App::new();
        let (id, _peer) = next.connect();
        assert!(id > other);
        assert_eq!(write(reading, b"late"), FAILED);
        assert_eq!(read(other, 10), Err(FAILED));
        assert_eq!(read(id, 10), Err(TIMED_OUT));
    }

    #[test]
    fn streams_and_waiting_requests_are_bounded() {
        let client = App::new();
        let limit = MAX_STREAMS as u64;
        let mut open: Vec<_> = (0..limit).map(|_| client.open("hang.invalid")).collect();
        client.wait_for_attempts(limit);
        let waiting: Vec<_> = (0..limit).map(|_| client.open("relay.invalid")).collect();
        assert!(waiting.iter().all(|id| *id != 0));
        assert_eq!(client.open("relay.invalid"), 0);
        assert_eq!(echo_tor_connect(waiting[0], 100), TIMED_OUT);
        client.wait_for_attempts(limit);
        echo_tor_close(open.pop().unwrap());
        assert_eq!(echo_tor_connect(waiting[0], 3000), 0);
        client.wait_for_attempts(limit + 1);
    }

    /// Fails like an Arti stream whose circuit has collapsed.
    struct Broken;

    impl AsyncRead for Broken {
        fn poll_read(
            self: Pin<&mut Self>,
            _: &mut Context<'_>,
            _: &mut ReadBuf<'_>,
        ) -> Poll<io::Result<()>> {
            Poll::Ready(Err(io::ErrorKind::ConnectionReset.into()))
        }
    }

    impl AsyncWrite for Broken {
        fn poll_write(
            self: Pin<&mut Self>,
            _: &mut Context<'_>,
            _: &[u8],
        ) -> Poll<io::Result<usize>> {
            Poll::Ready(Err(io::ErrorKind::ConnectionReset.into()))
        }
        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
        fn poll_shutdown(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
    }

    /// Runs the worker's side of one stream without a client.
    fn relayed(far: impl AsyncRead + AsyncWrite + Send + Unpin + 'static, test: impl FnOnce(u64)) {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .unwrap();
        let (opener, mut requests) = session();
        let id = opener.open("relay.invalid", 443);
        let stream = requests.queue.try_recv().unwrap();
        runtime.spawn(Requests::serve(stream, |_| async { Ok(far) }));
        assert_eq!(echo_tor_connect(id, 3000), 0);
        test(id);
    }

    #[test]
    fn broken_stream_is_not_the_end_of_the_data() {
        relayed(Broken, |id| assert_eq!(read(id, 3000), Err(FAILED)));
    }

    #[test]
    fn failed_write_does_not_lose_the_reply() {
        let (mut peer, far) = tokio::io::duplex(64);
        relayed(tokio::io::join(far, Broken), |id| {
            assert_eq!(write(id, b"late"), 0);
            thread::sleep(Duration::from_millis(50));
            let reply = async {
                peer.write_all(b"reply").await.unwrap();
                drop(peer);
            };
            let runtime = tokio::runtime::Builder::new_current_thread().build();
            runtime.unwrap().block_on(reply);
            assert_eq!(read(id, 3000).unwrap(), b"reply");
            assert_eq!(read(id, 3000).unwrap(), b"");
        });
    }
}
