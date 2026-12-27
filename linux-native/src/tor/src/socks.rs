//! Just the SOCKS5 subset used by Qt: authenticated CONNECT to a DNS name on
//! port 443. No system resolver, numeric addresses, UDP or direct connections.
use crate::{Access, Issue, allowed};
use arti_client::ErrorKind;
use std::{future::Future, io, net::Ipv4Addr, sync::Arc, time::Duration};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, copy_bidirectional},
    net::{TcpListener, TcpStream},
    time::timeout,
};

pub struct Proxy {
    password: Arc<[u8]>,
    listener: Option<TcpListener>,
}

impl Proxy {
    pub fn new(password: &[u8]) -> Self {
        Self {
            password: Arc::from(password),
            listener: None,
        }
    }
}

impl Access for Proxy {
    type Request = (TcpStream, Arc<[u8]>);

    async fn open(&mut self) -> Result<u16, Issue> {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
            .await
            .map_err(|_| Issue::Listener)?;
        let port = listener.local_addr().map_err(|_| Issue::Listener)?.port();
        self.listener = Some(listener);
        Ok(port)
    }

    async fn next(&mut self) -> Result<Self::Request, Issue> {
        let listener = self.listener.as_ref().ok_or(Issue::Listener)?;
        let (socket, _) = listener.accept().await.map_err(|_| Issue::Listener)?;
        Ok((socket, Arc::clone(&self.password)))
    }

    async fn serve<F, T>(
        (socket, password): Self::Request,
        connect: impl FnOnce(String, u16) -> F + Send,
    ) where
        F: Future<Output = Result<T, ErrorKind>> + Send,
        T: AsyncRead + AsyncWrite + Send + Unpin,
    {
        let _ = tunnel(socket, &password, |host| connect(host, 443)).await;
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
) -> io::Result<String> {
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
    if !allowed(&host, socket.read_u16().await?) {
        return Err(denied.into());
    }
    Ok(host)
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
    connect: impl FnOnce(String) -> F,
) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin,
    F: Future<Output = Result<T, ErrorKind>>,
    T: AsyncRead + AsyncWrite + Unpin,
{
    let host = timeout(Duration::from_secs(5), handshake(&mut socket, password)).await??;
    let mut stream = match connect(host).await {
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

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{DuplexStream, duplex};

    const AUTH: &[u8] = b"\x05\x02\x00\x02\x01\x04echo\x05token";
    const REQUEST: &[u8] = b"\x05\x01\x00\x03\x0drelay.invalid\x01\xbb";

    #[tokio::test]
    async fn authenticated_hostname_and_duplex_traffic() {
        let (mut qt, local) = duplex(8);
        let (mut relay, stream) = duplex(8);
        let task = tokio::spawn(tunnel(local, b"token", |host| async move {
            assert_eq!(host, "relay.invalid");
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
}
