use super::*;
use tokio::io::{duplex, AsyncReadExt, AsyncWriteExt};

#[tokio::test]
async fn unbootstrapped_session_cannot_dial() {
    let session = TorSession::new().unwrap();
    assert!(matches!(
        session
            .open_socket("example.invalid".into(), TorOperation::new())
            .await,
        Err(TorError::Unavailable)
    ));
    assert!(matches!(
        session
            .request(
                "example.invalid".into(),
                "/".into(),
                None,
                String::new(),
                16,
                TorOperation::new()
            )
            .await,
        Err(TorError::Unavailable)
    ));
    session.shutdown();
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
    assert!(exchange(
        None,
        b"HTTP/1.1 302 Found\r\nLocation: https://example.invalid\r\n\r\n"
    )
    .await
    .is_err());
    assert!(
        exchange(None, b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nabcd")
            .await
            .is_err()
    );
}
