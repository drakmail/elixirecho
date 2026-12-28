use arti_client::{ErrorKind, HasKind, status::BlockageKind};

/// Why there is no connection. The apps know these numbers: ConnectionIssue on
/// Linux, the status in Routes.kt on Android, TorIssue on macOS. Error strings of
/// Arti, paths, directory and circuit details never leave this library.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u16)]
pub enum Issue {
    None = 0,
    Runtime = 1,
    Storage = 2,
    Network = 3,
    Filtered = 4,
    Clock = 5,
    Directory = 6,
    Unreachable = 7,
    /// The local proxy cannot listen.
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
