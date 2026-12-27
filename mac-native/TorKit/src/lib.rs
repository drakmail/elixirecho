//! The only destination dialer is Arti. TLS, WebSocket and HTTP all use
//! existing asynchronous streams. Swift owns the session and relay lifetimes.
use arti_client::{config::TorClientConfigBuilder, TorClient};
use futures_util::{
    stream::{SplitSink, SplitStream},
    SinkExt, StreamExt, TryStreamExt,
};
use http_body_util::{BodyExt, Limited, StreamBody};
use hyper::{body::Frame, client::conn::http1, Request};
use hyper_util::rt::TokioIo;
use std::{
    future::Future,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncWrite},
    runtime::{Builder, Handle, Runtime},
    sync::{Mutex as AsyncMutex, OnceCell},
    time::timeout,
};
use tokio_rustls::{
    rustls::{self, pki_types::ServerName, ClientConfig, RootCertStore},
    TlsConnector,
};
use tokio_tungstenite::{
    client_async_with_config,
    tungstenite::{protocol::WebSocketConfig, Message},
    WebSocketStream,
};
use tokio_util::{io::ReaderStream, sync::CancellationToken};
use tor_rtcompat::PreferredRuntime;

uniffi::setup_scaffolding!();

type Client = Arc<TorClient<PreferredRuntime>>;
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

#[derive(uniffi::Object)]
pub struct TorSession {
    runtime: Mutex<Option<Runtime>>,
    handle: Handle,
    client: Arc<OnceCell<Client>>,
    tls: TlsConnector,
}

#[uniffi::export]
impl TorSession {
    #[uniffi::constructor]
    pub fn new() -> Result<Arc<Self>> {
        let provider = rustls::crypto::aws_lc_rs::default_provider();
        let _ = provider.clone().install_default();
        let config = ClientConfig::builder_with_provider(Arc::new(provider))
            .with_safe_default_protocol_versions()
            .map_err(|_| TorError::Unavailable)?
            .with_root_certificates(RootCertStore::from_iter(
                webpki_roots::TLS_SERVER_ROOTS.iter().cloned(),
            ))
            .with_no_client_auth();
        let runtime = Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|_| TorError::Unavailable)?;
        Ok(Arc::new(Self {
            handle: runtime.handle().clone(),
            runtime: Mutex::new(Some(runtime)),
            client: Arc::new(OnceCell::new()),
            tls: TlsConnector::from(Arc::new(config)),
        }))
    }

    pub async fn bootstrap(&self, directory: String) -> Result<()> {
        let cell = self.client.clone();
        self.handle
            .spawn(async move {
                let config = TorClientConfigBuilder::from_directories(
                    format!("{directory}/state"),
                    format!("{directory}/cache"),
                )
                .build()
                .map_err(|_| TorError::Unavailable)?;
                cell.get_or_try_init(|| async {
                    timeout(
                        Duration::from_secs(180),
                        TorClient::create_bootstrapped(config),
                    )
                    .await
                    .map_err(|_| TorError::Unavailable)?
                    .map_err(|_| TorError::Unavailable)
                })
                .await?;
                Ok(())
            })
            .await
            .map_err(|_| TorError::Cancelled)?
    }

    pub fn shutdown(&self) {
        if let Some(rt) = self.runtime.lock().unwrap().take() {
            rt.shutdown_background();
        }
    }

    pub async fn open_socket(
        &self,
        host: String,
        operation: Arc<TorOperation>,
    ) -> Result<Arc<TorSocket>> {
        let client = self.client.get().cloned().ok_or(TorError::Unavailable)?;
        let tls = self.tls.clone();
        let handle = self.handle.clone();
        let op = operation.clone();
        run(&self.handle, operation, async move {
            let open = async {
                let onion = host.ends_with(".onion");
                let scheme = if onion { "ws" } else { "wss" };
                let stream = connect(client, tls, host.clone(), onion).await?;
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
        let client = self.client.get().cloned().ok_or(TorError::Unavailable)?;
        let tls = self.tls.clone();
        let progress = operation.clone();
        run(&self.handle, operation, async move {
            let transfer = async {
                let stream = connect(client, tls, host.clone(), false).await?;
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

impl Drop for TorSession {
    fn drop(&mut self) {
        self.shutdown();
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

async fn connect(
    client: Client,
    tls: TlsConnector,
    host: String,
    onion: bool,
) -> Result<TransportStream> {
    // Pass the DNS name all the way to Arti. No getaddrinfo or proxy.
    let stream = client
        .connect((host.as_str(), if onion { 80 } else { 443 }))
        .await
        .map_err(|_| TorError::Connection)?;
    if onion {
        return Ok(Box::new(stream));
    }
    let server = ServerName::try_from(host).map_err(|_| TorError::Connection)?;
    let secured = tls
        .connect(server, stream)
        .await
        .map_err(|_| TorError::Connection)?;
    Ok(Box::new(secured))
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
