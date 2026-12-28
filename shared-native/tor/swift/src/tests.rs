use super::*;
use echo_tor_core::{MAX_STREAMS, onion_relays};
use tokio::io::{AsyncReadExt, AsyncWriteExt, DuplexStream, duplex};

const SOON: Duration = Duration::from_secs(5);

/// A session without Tor. The test plays the servers and gets the far end of each
/// stream with its destination.
fn session() -> (
    Arc<TorSession>,
    mpsc::UnboundedReceiver<(String, u16, DuplexStream)>,
) {
    let (sender, peers) = mpsc::unbounded_channel();
    let session = TorSession::start(|opener| {
        Some(Client::without_tor(opener, move |target| {
            let sender = sender.clone();
            async move {
                if target.host() == "slow.invalid" {
                    return std::future::pending().await;
                }
                if target.host() == "down.invalid" {
                    return Err(ErrorKind::RemoteConnectionRefused);
                }
                let (near, far) = duplex(64);
                let peer = (target.host().into(), target.port(), far);
                sender.send(peer).unwrap();
                Ok(near)
            }
        }))
    });
    (session.unwrap(), peers)
}

async fn get(session: &TorSession, host: &str, operation: Arc<TorOperation>) -> Result<Vec<u8>> {
    let (path, authorization) = ("/".into(), String::new());
    session
        .request(host.into(), path, None, authorization, 16, operation)
        .await
}

#[tokio::test]
async fn session_cannot_dial_before_tor_is_ready_or_after_shutdown() {
    let session = TorSession::start(|_| Some(Client::unready())).unwrap();
    let starting = TorProgress {
        percent: 0,
        failed: false,
        issue: None,
    };
    assert_eq!(session.next_status().await, Some(starting));
    for _ in 0..2 {
        for host in ["example.invalid", onion_relays().next().unwrap()] {
            let socket = session.open_socket(host.into(), TorOperation::new());
            assert!(matches!(socket.await, Err(TorError::Unavailable)));
            let file = get(&session, host, TorOperation::new());
            assert!(matches!(file.await, Err(TorError::Unavailable)));
        }
        session.shutdown();
    }
    assert_eq!(session.next_status().await, None);
}

#[tokio::test]
async fn failure_has_a_reason() {
    let session = TorSession::new("relative".into()).unwrap();
    let failed = TorProgress {
        percent: 0,
        failed: true,
        issue: Some(TorIssue::Storage),
    };
    assert_eq!(session.next_status().await, Some(failed));
    assert_eq!(session.next_status().await, None);
}

#[tokio::test]
async fn only_known_destinations() {
    let (session, mut peers) = session();
    let onion = onion_relays().next().unwrap();
    for host in [
        "",
        "localhost",
        "127.0.0.1",
        "::1",
        "example.onion",
        "example.invalid:80",
        "user@example.invalid",
        "a\r\nb.invalid",
        &format!("www.{onion}"),
        &format!("{onion}."),
        &onion.to_uppercase(),
    ] {
        let socket = session.open_socket(host.into(), TorOperation::new());
        assert!(
            matches!(socket.await, Err(TorError::Connection)),
            "{host:?}"
        );
        let file = get(&session, host, TorOperation::new()).await;
        assert!(matches!(file, Err(TorError::Connection)), "{host:?}");
    }
    // Files never come from an .onion relay.
    let file = get(&session, onion, TorOperation::new()).await;
    assert!(matches!(file, Err(TorError::Connection)));
    let refused = session.open_socket("down.invalid".into(), TorOperation::new());
    assert!(matches!(refused.await, Err(TorError::Connection)));
    assert!(peers.try_recv().is_err());

    // Everything else starts with TLS and the name of the server.
    let socket = session.open_socket("relay.invalid".into(), TorOperation::new());
    let server = async {
        let (host, port, mut peer) = peers.recv().await.unwrap();
        assert_eq!((host.as_str(), port), ("relay.invalid", 443));
        assert_eq!(peer.read_u8().await.unwrap(), 22); // TLS Handshake
        peer.read_u16().await.unwrap();
        let mut hello = vec![0; peer.read_u16().await.unwrap().into()];
        peer.read_exact(&mut hello).await.unwrap();
        assert!(hello.windows(13).any(|part| part == b"relay.invalid"));
    };
    assert!(tokio::join!(socket, server).0.is_err());
}

#[tokio::test]
async fn onion_relay_until_shutdown() {
    let (session, mut peers) = session();
    let ready = session.next_status().await.unwrap();
    assert_eq!(
        (ready.percent, ready.failed, ready.issue),
        (100, false, None)
    );
    let onion = onion_relays().next().unwrap();
    let opening = session.open_socket(onion.into(), TorOperation::new());
    let server = async {
        let (host, port, peer) = peers.recv().await.unwrap();
        assert_eq!((host.as_str(), port), (onion, 80));
        tokio_tungstenite::accept_async(peer).await.unwrap()
    };
    let (socket, mut server) = tokio::join!(opening, server);
    let socket = socket.unwrap();
    socket.clone().send("[]".into()).await.unwrap();
    let text = server.next().await.unwrap().unwrap();
    assert_eq!(text.into_text().unwrap(), "[]");
    let reading = tokio::spawn(socket.clone().receive());
    tokio::task::yield_now().await;
    session.shutdown();
    let end = timeout(SOON, reading).await.unwrap().unwrap();
    assert!(end.is_err());
    assert!(socket.send("[]".into()).await.is_err());
    assert_eq!(session.next_status().await, None);
}

#[tokio::test]
async fn cancelled_and_closed_streams_make_room() {
    let (session, mut peers) = session();
    let onion = onion_relays().next().unwrap();
    // More than the core allows at the same time.
    for _ in 0..2 {
        let waiting: Vec<_> = (0..MAX_STREAMS)
            .map(|_| {
                let (session, operation) = (session.clone(), TorOperation::new());
                let task = operation.clone();
                let open = async move { session.open_socket("slow.invalid".into(), task).await };
                (tokio::spawn(open), operation)
            })
            .collect();
        tokio::task::yield_now().await;
        for (task, operation) in waiting {
            operation.cancel();
            let result = timeout(SOON, task).await.unwrap().unwrap();
            assert!(matches!(result, Err(TorError::Cancelled)));
        }
    }
    for _ in 0..MAX_STREAMS + 1 {
        let opening = session.open_socket(onion.into(), TorOperation::new());
        let server = async {
            let peer = peers.recv().await.unwrap().2;
            tokio_tungstenite::accept_async(peer).await.unwrap()
        };
        let (socket, _server) = timeout(SOON, async { tokio::join!(opening, server) })
            .await
            .unwrap();
        drop(socket.unwrap());
    }
}

#[tokio::test]
async fn websocket_framing_and_cancel_pending_read() {
    let (io, peer) = duplex(1024);
    let server = tokio::spawn(async {
        let mut socket = tokio_tungstenite::accept_async(peer).await.unwrap();
        let packet = socket.next().await.unwrap().unwrap();
        socket.send(Message::Ping(vec![1].into())).await.unwrap();
        socket.send(packet).await.unwrap();
        socket
    });
    let (writer, reader) = upgrade(Box::new(io), "wss://example.invalid/".into())
        .await
        .unwrap()
        .split();
    let operation = TorOperation::new();
    let socket = Arc::new(TorSocket {
        writer: AsyncMutex::new(writer),
        reader: AsyncMutex::new(reader),
        operation: operation.clone(),
        handle: Handle::current(),
    });
    socket.clone().send("Привет".into()).await.unwrap();
    assert_eq!(socket.clone().receive().await.unwrap(), "Привет");
    let _peer = server.await.unwrap();
    let reading = tokio::spawn(socket.receive());
    tokio::task::yield_now().await;
    operation.cancel();
    assert!(matches!(reading.await.unwrap(), Err(TorError::Cancelled)));
}

async fn exchange(upload: Option<Vec<u8>>, reply: &'static [u8]) -> Result<Vec<u8>> {
    let (io, mut peer) = duplex(1024);
    let progress = TorOperation::new();
    let put = upload.is_some();
    let server = tokio::spawn(async move {
        let mut headers = Vec::new();
        while !headers.ends_with(b"\r\n\r\n") {
            headers.push(peer.read_u8().await.unwrap());
        }
        let headers = String::from_utf8(headers).unwrap().to_lowercase();
        assert!(headers.contains("host: example.invalid\r\n"));
        if put {
            assert!(headers.starts_with("put /upload "));
            assert!(headers.contains("authorization: nostr test\r\n"));
            let mut data = [0; 3];
            peer.read_exact(&mut data).await.unwrap();
            assert_eq!(data, *b"abc");
        } else {
            assert!(headers.starts_with("get /upload "));
            assert!(!headers.contains("authorization"));
        }
        peer.write_all(reply).await.unwrap();
    });
    let result = http(
        Box::new(io),
        "example.invalid",
        "/upload",
        upload,
        "Nostr test",
        3,
        progress.clone(),
    )
    .await;
    if result.is_ok() {
        assert_eq!(progress.progress(), 100);
    }
    server.await.unwrap();
    result
}

#[tokio::test]
async fn bounded_http_rejects_redirects_and_oversize_responses() {
    let success = b"HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc";
    assert_eq!(exchange(None, success).await.unwrap(), b"abc");
    assert_eq!(
        exchange(Some(b"abc".to_vec()), success).await.unwrap(),
        b"abc"
    );
    assert!(
        exchange(
            None,
            b"HTTP/1.1 302 Found\r\nLocation: https://example.invalid\r\n\r\n"
        )
        .await
        .is_err()
    );
    assert!(
        exchange(None, b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nabcd")
            .await
            .is_err()
    );
}
