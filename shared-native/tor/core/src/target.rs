use std::net::IpAddr;

/// A destination that may go to Tor. Nothing else can be opened.
///
/// It has no Debug on purpose: names of servers do not belong in logs.
#[derive(Clone)]
pub struct Target {
    host: String,
    port: u16,
}

impl Target {
    /// A server on the public Internet, only by name and only with TLS. The app
    /// must not have resolved the name itself, so an address is refused. Onion
    /// services are refused too, see [`Target::onion_relay`].
    pub fn public(host: &str, port: u16) -> Option<Self> {
        let onion = host.trim_end_matches('.').to_ascii_lowercase();
        let allowed = port == 443
            && host.contains('.')
            && host.len() <= 253
            && host
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || c == b'.' || c == b'-')
            && host.parse::<IpAddr>().is_err()
            && !numeric(host)
            && !onion.ends_with(".onion");
        allowed.then(|| Self::new(host, port))
    }

    /// One of the .onion relays of Echo, only by its exact name. They have no TLS
    /// and serve ws:// on port 80: Tor encrypts the stream up to the service, and
    /// the address contains its public key.
    #[cfg(feature = "onion")]
    pub fn onion_relay(host: &str, port: u16) -> Option<Self> {
        (port == 80 && onion_relays().any(|relay| relay == host)).then(|| Self::new(host, port))
    }

    fn new(host: &str, port: u16) -> Self {
        Self {
            host: host.into(),
            port,
        }
    }

    pub fn host(&self) -> &str {
        &self.host
    }

    pub fn port(&self) -> u16 {
        self.port
    }
}

/// No top-level domain consists of digits, but resolvers read "127.1" and
/// "0x7f.1" as addresses.
fn numeric(host: &str) -> bool {
    let host = host.trim_end_matches('.');
    let last = host.rsplit('.').next().unwrap_or_default();
    last.is_empty() || last.starts_with(|c: char| c.is_ascii_digit())
}

/// The list of all clients has the .onion relays too.
#[cfg(feature = "onion")]
pub fn onion_relays() -> impl Iterator<Item = &'static str> {
    include_str!("../../../relays.txt")
        .lines()
        .filter(|line| !line.starts_with('#') && line.ends_with(".onion"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_names_on_the_https_port() {
        for host in [
            "relay.invalid",
            "Relay.invalid",
            "a-1.b.xn--p1ai",
            "4.example.",
        ] {
            let target = Target::public(host, 443).unwrap();
            assert_eq!((target.host(), target.port()), (host, 443));
            for port in [0, 80, 444, 8080] {
                assert!(Target::public(host, port).is_none(), "{host}:{port}");
            }
        }
        for host in [
            "",
            ".",
            "localhost",
            "127.0.0.1",
            "127.1",
            "127.0.0.1.",
            "0x7f.0x1",
            "192.168.1.1",
            "::1",
            "::ffff:10.0.0.1",
            "[::1]",
            "имя.invalid",
            "a b.invalid",
            "a\0.invalid",
            "a\r\nHost: b.invalid",
            "user@relay.invalid",
            "relay.invalid:443",
            "relay.invalid/",
        ] {
            assert!(Target::public(host, 443).is_none(), "{host:?}");
        }
        let long = format!("{}.invalid", "a.".repeat(123));
        assert_eq!(long.len(), 254);
        assert!(Target::public(&long, 443).is_none());
        assert!(Target::public(&long[2..], 443).is_some());
    }

    #[test]
    fn onion_names_are_not_public() {
        for host in [
            "gnostr2jnapk72mnagq3cuykfon73temzp77hcbncn4silgt77boruid.onion",
            "example.onion",
            "www.example.onion",
            "Example.ONION.",
            "example.onion..",
        ] {
            for port in [80, 443] {
                assert!(Target::public(host, port).is_none(), "{host}:{port}");
            }
        }
    }

    #[cfg(feature = "onion")]
    #[test]
    fn onion_relays_only_by_exact_name_and_port() {
        assert_eq!(onion_relays().count(), 2);
        for host in onion_relays() {
            assert_eq!(host.len(), 62);
            let target = Target::onion_relay(host, 80).unwrap();
            assert_eq!((target.host(), target.port()), (host, 80));
            for port in [0, 81, 443, 8080] {
                assert!(Target::onion_relay(host, port).is_none(), "{host}:{port}");
            }
            for name in [
                format!("{host}."),
                format!("www.{host}"),
                host.to_uppercase(),
                host.replacen(['b', 'g'], "c", 1),
            ] {
                assert!(Target::onion_relay(&name, 80).is_none(), "{name}");
            }
        }
        for host in ["relay.invalid", "nostr.girino.org", "example.onion", ""] {
            assert!(Target::onion_relay(host, 80).is_none(), "{host}");
        }
    }
}
