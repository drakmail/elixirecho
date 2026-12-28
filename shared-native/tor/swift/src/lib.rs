//! The Tor client for macOS. TLS, WebSocket and HTTP run here on top of the streams
//! of the core, and Swift only gets messages and files. It owns the session and the
//! sockets, see Network.swift and TorRelay.swift.
use echo_tor_core::{Access, Client, ErrorKind, Issue, Status, Target};
use futures_util::{
    SinkExt, StreamExt, TryStreamExt,
    stream::{SplitSink, SplitStream},
};
use http_body_util::{BodyExt, Limited, StreamBody};
use hyper::{Request, body::Frame, client::conn::http1};
use hyper_util::rt::TokioIo;
use std::{
    convert::Infallible,
    future::Future,
    io,
    path::Path,
    pin::Pin,
    sync::{Arc, Mutex},
    task::{Context, Poll},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncWrite, ReadBuf},
    runtime::Handle,
    sync::{Mutex as AsyncMutex, mpsc, oneshot, watch},
    time::timeout,
};
use tokio_rustls::{
    TlsConnector,
    rustls::{ClientConfig, RootCertStore, crypto::aws_lc_rs, pki_types::ServerName},
};
use tokio_tungstenite::{
    WebSocketStream, client_async_with_config,
    tungstenite::{Message, protocol::WebSocketConfig},
};
use tokio_util::{io::ReaderStream, sync::CancellationToken};

uniffi::setup_scaffolding!();

type Result<T> = std::result::Result<T, TorError>;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum TorError {
    #[error("Tor unavailable")]
    Unavailable,
    #[error("Tor connection failed")]
    Connection,
    #[error("Transfer failed")]
    Transfer,
    #[error("Cancelled")]
    Cancelled,
}

/// Why there is no connection. It has the words of the other clients in Settings.swift.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum TorIssue {
    Runtime,
    Storage,
    Network,
    Filtered,
    Clock,
    Directory,
    Unreachable,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TorProgress {
    /// 100 once Tor is ready.
    pub percent: u8,
    /// This session is over. Otherwise it may still recover from the issue.
    pub failed: bool,
    pub issue: Option<TorIssue>,
}

impl From<Status> for TorProgress {
    fn from(status: Status) -> Self {
        Self {
            percent: status.percent.clamp(0, 100) as u8,
            failed: status.percent < 0,
            issue: match status.issue {
                Issue::None => None,
                Issue::Runtime | Issue::Listener => Some(TorIssue::Runtime),
                Issue::Storage => Some(TorIssue::Storage),
                Issue::Network => Some(TorIssue::Network),
                Issue::Filtered => Some(TorIssue::Filtered),
                Issue::Clock => Some(TorIssue::Clock),
                Issue::Directory => Some(TorIssue::Directory),
                Issue::Unreachable => Some(TorIssue::Unreachable),
            },
        }
    }
}

#[derive(uniffi::Object)]
pub struct TorSession {
    client: Mutex<Option<Client>>,
    handle: Handle,
    status: AsyncMutex<watch::Receiver<Status>>,
    dialer: Dialer,
}

#[uniffi::export]
impl TorSession {
    /// Starts to connect at once, see next_status. The state of Tor stays in the folder.
    /// A session waits for the end of the previous one with the same folder.
    #[uniffi::constructor]
    pub fn new(folder: String) -> Result<Arc<Self>> {
        Self::start(|opener| Client::start(Path::new(&folder), opener).ok())
    }

    /// Returns the current status at the first call and then waits for changes.
    /// Returns nothing after the end of the session.
    pub async fn next_status(&self) -> Option<TorProgress> {
        let mut status = self.status.lock().await;
        status.changed().await.ok()?;
        Some((*status.borrow_and_update()).into())
    }

    /// Ends all connections. It does not wait for them.
    pub fn shutdown(&self) {
        drop(self.client.lock().unwrap().take());
    }

    pub async fn open_socket(
        &self,
        host: String,
        operation: Arc<TorOperation>,
    ) -> Result<Arc<TorSocket>> {
        let dialer = self.ready()?;
        let handle = self.handle.clone();
        let op = operation.clone();
        run(&self.handle, operation, async move {
            let open = async {
                let target = Target::public(&host, 443)
                    .or_else(|| Target::onion_relay(&host, 80))
                    .ok_or(TorError::Connection)?;
                let scheme = if target.port() == 80 { "ws" } else { "wss" };
                let stream = dialer.connect(target).await?;
                let (writer, reader) = upgrade(stream, format!("{scheme}://{host}/"))
                    .await?
                    .split();
                Ok(Arc::new(TorSocket {
                    handle,
                    operation: op,
                    writer: AsyncMutex::new(writer),
                    reader: AsyncMutex::new(reader),
                }))
            };
            timeout(Duration::from_secs(60), open)
                .await
                .map_err(|_| TorError::Connection)?
        })
        .await
    }

    pub async fn request(
        &self,
        host: String,
        path: String,
        upload: Option<Vec<u8>>,
        authorization: String,
        limit: u32,
        operation: Arc<TorOperation>,
    ) -> Result<Vec<u8>> {
        let dialer = self.ready()?;
        let progress = operation.clone();
        run(&self.handle, operation, async move {
            let transfer = async {
                let target = Target::public(&host, 443).ok_or(TorError::Connection)?;
                let stream = dialer.connect(target).await?;
                http(
                    stream,
                    &host,
                    &path,
                    upload,
                    &authorization,
                    limit,
                    progress,
                )
                .await
            };
            timeout(Duration::from_secs(300), transfer)
                .await
                .map_err(|_| TorError::Transfer)?
        })
        .await
    }
}

impl TorSession {
    fn start(client: impl FnOnce(Opener) -> Option<Client>) -> Result<Arc<Self>> {
        let provider = Arc::new(aws_lc_rs::default_provider());
        let config = ClientConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .map_err(|_| TorError::Unavailable)?
            .with_root_certificates(RootCertStore::from_iter(
                webpki_roots::TLS_SERVER_ROOTS.iter().cloned(),
            ))
            .with_no_client_auth();
        let (requests, waiting) = mpsc::channel(8);
        let client = client(Opener(waiting)).ok_or(TorError::Unavailable)?;
        let mut status = client.watch();
        status.mark_changed();
        Ok(Arc::new(Self {
            handle: client.runtime().clone(),
            status: AsyncMutex::new(status),
            client: Mutex::new(Some(client)),
            dialer: Dialer {
                requests,
                tls: TlsConnector::from(Arc::new(config)),
            },
        }))
    }

    fn ready(&self) -> Result<Dialer> {
        let client = self.client.lock().unwrap();
        let ready = client.as_ref().is_some_and(|c| c.status().ready());
        ready
            .then(|| self.dialer.clone())
            .ok_or(TorError::Unavailable)
    }
}

// Cancellation in Swift does not automatically drop UniFFI futures.
#[derive(uniffi::Object, Default)]
pub struct TorOperation {
    cancelled: CancellationToken,
    percent: std::sync::atomic::AtomicU32,
}

#[uniffi::export]
impl TorOperation {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }
    pub fn cancel(&self) {
        self.cancelled.cancel();
    }
    pub fn progress(&self) -> u32 {
        self.percent.load(std::sync::atomic::Ordering::Relaxed)
    }
}

impl TorOperation {
    fn update(&self, count: usize, size: usize) {
        self.percent.store(
            (count * 100 / size.max(1)).min(100) as u32,
            std::sync::atomic::Ordering::Relaxed,
        );
    }
}

async fn run<T: Send + 'static>(
    handle: &Handle,
    operation: Arc<TorOperation>,
    task: impl Future<Output = Result<T>> + Send + 'static,
) -> Result<T> {
    handle
        .spawn(async move {
            tokio::select! {
                biased;
                _ = operation.cancelled.cancelled() => Err(TorError::Cancelled),
                result = task => result,
            }
        })
        .await
        .map_err(|_| TorError::Cancelled)?
}

trait Stream: AsyncRead + AsyncWrite + Send + Unpin {}
impl<T: AsyncRead + AsyncWrite + Send + Unpin> Stream for T {}
type TransportStream = Box<dyn Stream>;

/// A stream of Tor. The core counts it as open until this is dropped.
struct TorStream {
    stream: TransportStream,
    _open: oneshot::Sender<Infallible>,
}

impl AsyncRead for TorStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_read(cx, buf)
    }
}

impl AsyncWrite for TorStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.stream).poll_write(cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_shutdown(cx)
    }
}

struct Opening {
    target: Target,
    reply: oneshot::Sender<TorStream>,
}

/// Passes the requests of a session to the core.
struct Opener(mpsc::Receiver<Opening>);

impl Access for Opener {
    type Request = Opening;

    async fn open(&mut self) -> std::result::Result<(), Issue> {
        Ok(())
    }

    async fn next(&mut self) -> std::result::Result<Opening, Issue> {
        self.0.recv().await.ok_or(Issue::Runtime)
    }

    async fn serve<F, T>(request: Opening, connect: impl FnOnce(Target) -> F + Send)
    where
        F: Future<Output = std::result::Result<T, ErrorKind>> + Send,
        T: AsyncRead + AsyncWrite + Send + Unpin + 'static,
    {
        let Opening { target, mut reply } = request;
        let stream = tokio::select! {
            biased;
            // Nobody waits for it any more.
            _ = reply.closed() => return,
            stream = connect(target) => stream,
        };
        let Ok(stream) = stream else { return };
        let (_open, closed) = oneshot::channel();
        let stream = Box::new(stream);
        if reply.send(TorStream { stream, _open }).is_ok() {
            let _ = closed.await;
        }
    }
}

#[derive(Clone)]
struct Dialer {
    requests: mpsc::Sender<Opening>,
    tls: TlsConnector,
}

impl Dialer {
    /// The name goes to Arti as it is. There is no getaddrinfo and no proxy.
    async fn connect(&self, target: Target) -> Result<TransportStream> {
        let (reply, opened) = oneshot::channel();
        let request = Opening {
            target: target.clone(),
            reply,
        };
        self.requests
            .send(request)
            .await
            .map_err(|_| TorError::Unavailable)?;
        let stream = opened.await.map_err(|_| TorError::Connection)?;
        if target.port() == 80 {
            // An .onion relay, see Target.
            return Ok(Box::new(stream));
        }
        let server =
            ServerName::try_from(target.host().to_owned()).map_err(|_| TorError::Connection)?;
        let secured = self
            .tls
            .connect(server, stream)
            .await
            .map_err(|_| TorError::Connection)?;
        Ok(Box::new(secured))
    }
}

type Socket = WebSocketStream<TransportStream>;
async fn upgrade(stream: TransportStream, address: String) -> Result<Socket> {
    let config = WebSocketConfig::default()
        .max_message_size(Some(2 * 1024 * 1024))
        .max_frame_size(Some(2 * 1024 * 1024));
    let (socket, _) = client_async_with_config(address, stream, Some(config))
        .await
        .map_err(|_| TorError::Connection)?;
    Ok(socket)
}

#[derive(uniffi::Object)]
pub struct TorSocket {
    operation: Arc<TorOperation>,
    handle: Handle,
    writer: AsyncMutex<SplitSink<Socket, Message>>,
    reader: AsyncMutex<SplitStream<Socket>>,
}

#[uniffi::export]
impl TorSocket {
    pub async fn send(self: Arc<Self>, text: String) -> Result<()> {
        run(&self.handle.clone(), self.operation.clone(), async move {
            let mut writer = self.writer.lock().await;
            timeout(Duration::from_secs(60), writer.send(Message::text(text)))
                .await
                .map_err(|_| TorError::Connection)?
                .map_err(|_| TorError::Connection)
        })
        .await
    }

    pub async fn receive(self: Arc<Self>) -> Result<String> {
        run(&self.handle.clone(), self.operation.clone(), async move {
            let mut reader = self.reader.lock().await;
            loop {
                match reader.next().await {
                    Some(Ok(Message::Text(text))) => return Ok(text.to_string()),
                    Some(Ok(Message::Ping(_) | Message::Pong(_))) => continue,
                    _ => return Err(TorError::Connection),
                }
            }
        })
        .await
    }
}

async fn http(
    stream: TransportStream,
    host: &str,
    path: &str,
    upload: Option<Vec<u8>>,
    authorization: &str,
    limit: u32,
    progress: Arc<TorOperation>,
) -> Result<Vec<u8>> {
    let mut request = Request::builder()
        .uri(path)
        .header("Host", host)
        .header("Connection", "close");
    let put = upload.is_some();
    let data = upload.unwrap_or_default();
    if put {
        request = request
            .method("PUT")
            .header("Authorization", authorization)
            .header("Content-Type", "application/octet-stream")
            .header("Content-Length", data.len());
    }
    let size = data.len();
    let mut sent = 0;
    let tracker = progress.clone();
    let payload = ReaderStream::new(std::io::Cursor::new(data)).map_ok(move |chunk| {
        sent += chunk.len();
        tracker.update(sent, size);
        Frame::data(chunk)
    });
    let request = request
        .body(StreamBody::new(payload))
        .map_err(|_| TorError::Transfer)?;
    let (mut sender, connection) = http1::handshake(TokioIo::new(stream))
        .await
        .map_err(|_| TorError::Transfer)?;
    // Drive this connection only while the request is alive, including on cancellation.
    let exchange = async {
        let response = sender
            .send_request(request)
            .await
            .map_err(|_| TorError::Transfer)?;
        if !response.status().is_success() {
            return Err(TorError::Transfer);
        }
        let mut body = Limited::new(response.into_body(), limit as usize);
        let mut out = Vec::new();
        while let Some(frame) = body.frame().await {
            if let Ok(data) = frame.map_err(|_| TorError::Transfer)?.into_data() {
                out.extend_from_slice(&data);
                if !put {
                    progress.update(out.len(), limit as usize);
                }
            }
        }
        Ok(out)
    };
    tokio::pin!(exchange);
    tokio::select! {
        result = &mut exchange => result,
        _ = connection => exchange.await,
    }
}

#[cfg(test)]
mod tests;
