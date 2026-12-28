//! The Tor client for Qt, which reaches it through a local SOCKS tunnel. This is
//! just the SOCKS5 subset used by Qt: authenticated CONNECT to a DNS name on
//! port 443. No system resolver, numeric addresses, UDP or direct connections. It
//! also refuses all .onion names.
use echo_tor_core::{Access, Client, ErrorKind, Issue, Target};
use std::{
    ffi::{CStr, OsStr, c_char},
    future::Future,
    io,
    net::Ipv4Addr,
    os::unix::ffi::OsStrExt,
    path::Path,
    ptr,
    sync::{
        Arc,
        atomic::{AtomicU16, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, copy_bidirectional},
    net::{TcpListener, TcpStream},
    time::timeout,
};

struct Proxy {
    password: Arc<[u8]>,
    listener: Option<TcpListener>,
    port: Arc<AtomicU16>,
}

impl Proxy {
    fn new(password: &[u8]) -> Self {
        Self {
            password: Arc::from(password),
            listener: None,
            port: Arc::default(),
        }
    }
}

impl Access for Proxy {
    type Request = (TcpStream, Arc<[u8]>);

    async fn open(&mut self) -> Result<(), Issue> {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
            .await
            .map_err(|_| Issue::Listener)?;
        let port = listener.local_addr().map_err(|_| Issue::Listener)?.port();
        self.listener = Some(listener);
        self.port.store(port, Ordering::Release);
        Ok(())
    }

    async fn next(&mut self) -> Result<Self::Request, Issue> {
        let listener = self.listener.as_ref().ok_or(Issue::Listener)?;
        let (socket, _) = listener.accept().await.map_err(|_| Issue::Listener)?;
        Ok((socket, Arc::clone(&self.password)))
    }

    async fn serve<F, T>(
        (socket, password): Self::Request,
        connect: impl FnOnce(Target) -> F + Send,
    ) where
        F: Future<Output = Result<T, ErrorKind>> + Send,
        T: AsyncRead + AsyncWrite + Send + Unpin + 'static,
    {
        let _ = tunnel(socket, &password, connect).await;
    }
}

async fn field(input: &mut (impl AsyncRead + Unpin)) -> io::Result<Vec<u8>> {
    let mut bytes = vec![0; input.read_u8().await? as usize];
    input.read_exact(&mut bytes).await?;
    Ok(bytes)
}

async fn handshake(
    socket: &mut (impl AsyncRead + AsyncWrite + Unpin),
    password: &[u8],
) -> io::Result<Target> {
    let denied = io::ErrorKind::PermissionDenied;
    if socket.read_u8().await? != 5 || !field(socket).await?.contains(&2) {
        socket.write_all(&[5, 255]).await?;
        return Err(denied.into());
    }
    socket.write_all(&[5, 2]).await?;
    if socket.read_u8().await? != 1
        || field(socket).await? != b"echo"
        || field(socket).await? != password
    {
        socket.write_all(&[1, 1]).await?;
        return Err(denied.into());
    }
    socket.write_all(&[1, 0]).await?;
    let mut header = [0; 4];
    socket.read_exact(&mut header).await?;
    if header != [5, 1, 0, 3] {
        return Err(denied.into());
    }
    let host = String::from_utf8(field(socket).await?).map_err(|_| io::ErrorKind::InvalidData)?;
    Target::public(&host, socket.read_u16().await?).ok_or(denied.into())
}

// Standard SOCKS5 replies keep a failure associated with the right Qt
// request even when several relays and file servers connect concurrently.
fn failure_reply(kind: ErrorKind) -> u8 {
    use ErrorKind::*;
    match kind {
        ExitPolicyRejected | ForbiddenStreamTarget => 2,
        TorAccessFailed | NoPath | NoExit | CircuitCollapse | CircuitRefused
        | LocalNetworkError | TorNetworkTimeout | RemoteNetworkFailed => 3,
        RemoteHostNotFound | RemoteHostResolutionFailed => 4,
        RemoteConnectionRefused => 5,
        _ => 1,
    }
}

async fn tunnel<S, F, T>(
    mut socket: S,
    password: &[u8],
    connect: impl FnOnce(Target) -> F,
) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin,
    F: Future<Output = Result<T, ErrorKind>>,
    T: AsyncRead + AsyncWrite + Unpin,
{
    let target = timeout(Duration::from_secs(5), handshake(&mut socket, password)).await??;
    let mut stream = match connect(target).await {
        Ok(stream) => stream,
        Err(kind) => {
            socket
                .write_all(&[5, failure_reply(kind), 0, 1, 0, 0, 0, 0, 0, 0])
                .await?;
            return Err(io::ErrorKind::NotConnected.into());
        }
    };
    socket.write_all(&[5, 0, 0, 1, 0, 0, 0, 0, 0, 0]).await?;
    copy_bidirectional(&mut socket, &mut stream).await?;
    Ok(())
}

/// The client with the port of its proxy.
pub struct EchoTor {
    client: Client,
    port: Arc<AtomicU16>,
}

/// Starts the client. Its proxy opens a port on this computer once Tor is ready,
/// see echo_tor_status. The password has 32 characters.
///
/// # Safety
/// Both pointers must be valid NUL-terminated strings for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_start(
    folder: *const c_char,
    password: *const c_char,
) -> *mut EchoTor {
    let folder = Path::new(OsStr::from_bytes(
        unsafe { CStr::from_ptr(folder) }.to_bytes(),
    ));
    let password = unsafe { CStr::from_ptr(password) }.to_bytes();
    if password.len() != 32 {
        return ptr::null_mut();
    }
    let proxy = Proxy::new(password);
    let port = Arc::clone(&proxy.port);
    match Client::start(folder, proxy) {
        Ok(client) => Box::into_raw(Box::new(EchoTor { client, port })),
        Err(_) => ptr::null_mut(),
    }
}

/// Returns the progress in percent, or -1 after a failure. The port is 0 unless the
/// proxy accepts connections.
///
/// # Safety
/// The handle must be live and both outputs writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_status(
    handle: *const EchoTor,
    port: *mut u16,
    issue: *mut u16,
) -> i32 {
    let tor = unsafe { &*handle };
    let status = tor.client.status();
    let open = if status.ready() {
        tor.port.load(Ordering::Acquire)
    } else {
        0
    };
    unsafe {
        *port = open;
        *issue = status.issue as u16;
    }
    status.percent
}

/// Closes the proxy and all streams and waits for the end of the client.
///
/// # Safety
/// The handle must come from echo_tor_start and must not be used again.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn echo_tor_stop(handle: *mut EchoTor) {
    unsafe { Box::from_raw(handle) }.client.stop();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use tokio::io::{DuplexStream, duplex};

    const AUTH: &[u8] = b"\x05\x02\x00\x02\x01\x04echo\x05token";
    const REQUEST: &[u8] = b"\x05\x01\x00\x03\x0drelay.invalid\x01\xbb";

    #[tokio::test]
    async fn authenticated_hostname_and_duplex_traffic() {
        let (mut qt, local) = duplex(8);
        let (mut relay, stream) = duplex(8);
        let task = tokio::spawn(tunnel(local, b"token", |target| async move {
            assert_eq!((target.host(), target.port()), ("relay.invalid", 443));
            Ok(stream)
        }));
        qt.write_all(AUTH).await.unwrap();
        let mut auth = [0; 4];
        qt.read_exact(&mut auth).await.unwrap();
        assert_eq!(auth, [5, 2, 1, 0]);
        qt.write_all(REQUEST).await.unwrap();
        let mut reply = [0; 10];
        qt.read_exact(&mut reply).await.unwrap();
        assert_eq!(reply, [5, 0, 0, 1, 0, 0, 0, 0, 0, 0]);
        qt.write_all(b"request").await.unwrap();
        let mut data = [0; 7];
        relay.read_exact(&mut data).await.unwrap();
        assert_eq!(&data, b"request");
        relay.write_all(b"message").await.unwrap();
        qt.read_exact(&mut data).await.unwrap();
        assert_eq!(&data, b"message");
        qt.shutdown().await.unwrap();
        relay.shutdown().await.unwrap();
        task.await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn reject_invalid_or_unauthenticated_routes() {
        let onion = |host: &str, port: u16| {
            let length = [host.len() as u8];
            let port = port.to_be_bytes();
            [AUTH, b"\x05\x01\x00\x03", &length, host.as_bytes(), &port].concat()
        };
        let relay = "gnostr2jnapk72mnagq3cuykfon73temzp77hcbncn4silgt77boruid.onion";
        for request in [
            b"\x05\x01\x00".to_vec(),
            [b"\x05\x01\x02\x01\x04echo\x05wrong".as_slice(), REQUEST].concat(),
            [AUTH, b"\x05\x03\x00\x03"].concat(), // UDP
            [AUTH, b"\x05\x01\x00\x01\x7f\x00\x00\x01\x01\xbb"].concat(),
            [AUTH, b"\x05\x01\x00\x03\x09127.0.0.1\x01\xbb"].concat(),
            [AUTH, b"\x05\x01\x00\x03\x0drelay.invalid\x00\x50"].concat(),
            onion(relay, 80),
            onion(relay, 443),
            onion("Example.ONION.", 443),
        ] {
            let (mut qt, local) = duplex(128);
            qt.write_all(&request).await.unwrap();
            qt.shutdown().await.unwrap();
            let error = tunnel(local, b"token", |_| async {
                Err::<DuplexStream, _>(ErrorKind::Other)
            })
            .await
            .unwrap_err();
            assert_eq!(error.kind(), io::ErrorKind::PermissionDenied);
        }
    }

    #[tokio::test]
    async fn failed_tor_stream_reports_failure_to_qt() {
        for (kind, code) in [
            (ErrorKind::Other, 1),
            (ErrorKind::ExitPolicyRejected, 2),
            (ErrorKind::NoPath, 3),
            (ErrorKind::RemoteHostResolutionFailed, 4),
            (ErrorKind::RemoteConnectionRefused, 5),
        ] {
            let (mut qt, local) = duplex(128);
            qt.write_all(AUTH).await.unwrap();
            qt.write_all(REQUEST).await.unwrap();
            let result = tunnel(local, b"token", |_| async { Err::<DuplexStream, _>(kind) }).await;
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::NotConnected);
            let mut response = Vec::new();
            qt.read_to_end(&mut response).await.unwrap();
            assert_eq!(&response, &[5, 2, 1, 0, 5, code, 0, 1, 0, 0, 0, 0, 0, 0]);
        }
    }

    #[test]
    fn port_opens_when_ready_and_closes_on_stop() {
        let proxy = Proxy::new(b"token");
        let port = Arc::clone(&proxy.port);
        let client = Client::without_tor(proxy, |target| async move {
            assert_eq!((target.host(), target.port()), ("relay.invalid", 443));
            let (near, far) = duplex(64);
            tokio::spawn(async move {
                let (mut input, mut output) = tokio::io::split(far);
                tokio::io::copy(&mut input, &mut output).await
            });
            Ok(near)
        });
        let handle = Box::into_raw(Box::new(EchoTor { client, port }));
        let (mut port, mut issue) = (0, 1);
        assert_eq!(
            unsafe { echo_tor_status(handle, &mut port, &mut issue) },
            100
        );
        assert_eq!(issue, Issue::None as u16);
        let mut qt = std::net::TcpStream::connect((Ipv4Addr::LOCALHOST, port)).unwrap();
        qt.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        qt.write_all(&[AUTH, REQUEST, b"echo"].concat()).unwrap();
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
    fn no_port_before_tor_is_ready_or_after_a_failure() {
        let status = |handle| {
            let (mut port, mut issue) = (1, 9);
            let percent = unsafe { echo_tor_status(handle, &mut port, &mut issue) };
            (percent, port, issue)
        };
        let handle = Box::into_raw(Box::new(EchoTor {
            client: Client::unready(),
            port: Arc::new(AtomicU16::new(9)),
        }));
        assert_eq!(status(handle), (0, 0, 0));
        unsafe { echo_tor_stop(handle) };

        let password = c"0123456789abcdef0123456789abcdef".as_ptr();
        let handle = unsafe { echo_tor_start(c"relative".as_ptr(), password) };
        assert_eq!(status(handle), (-1, 0, Issue::Storage as u16));
        unsafe { echo_tor_stop(handle) };
        assert!(unsafe { echo_tor_start(c"/".as_ptr(), c"short".as_ptr()) }.is_null());
    }
}
