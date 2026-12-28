//! The folder with the state and the cache of Arti. The state has the guards, the
//! first relays of Tor. They must stay the same for months and must stay private.
use std::{
    collections::BTreeSet,
    fs::{self, DirBuilder, Permissions},
    io,
    os::unix::fs::{DirBuilderExt, MetadataExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::LazyLock,
};
use tokio::sync::watch;

const PRIVATE: u32 = 0o700;

/// Creates the folder if necessary. Only this user may own and read it.
pub fn prepare(path: &Path) -> io::Result<PathBuf> {
    let refused = || io::Error::from(io::ErrorKind::PermissionDenied);
    // A slash at the end would hide a symbolic link.
    let path: PathBuf = path.components().collect();
    if !path.is_absolute() || path.file_name().is_none() || path.is_symlink() {
        return Err(refused());
    }
    DirBuilder::new()
        .recursive(true)
        .mode(PRIVATE)
        .create(&path)?;
    let folder = fs::symlink_metadata(&path)?;
    // SAFETY: geteuid has no preconditions and always succeeds.
    if !folder.is_dir() || folder.uid() != unsafe { libc::geteuid() } {
        return Err(refused());
    }
    fs::set_permissions(&path, Permissions::from_mode(PRIVATE))?;
    Ok(path)
}

static BUSY: LazyLock<watch::Sender<BTreeSet<PathBuf>>> = LazyLock::new(Default::default);

/// The right to use a folder. Arti does not fail when another client in this
/// process still has the state, it only stops saving it.
pub struct Claim(PathBuf);

impl Claim {
    /// Waits until the previous client has let the folder go. Cancel safe.
    pub async fn new(path: &Path) -> Self {
        let mut busy = BUSY.subscribe();
        while !BUSY.send_if_modified(|folders| folders.insert(path.into())) {
            // The sender is static, so this cannot fail.
            let _ = busy.wait_for(|folders| !folders.contains(path)).await;
        }
        Self(path.into())
    }
}

impl Drop for Claim {
    fn drop(&mut self) {
        BUSY.send_modify(|folders| {
            folders.remove(&self.0);
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{os::unix::fs::symlink, time::Duration};
    use tokio::time::timeout;

    fn mode(path: &Path) -> u32 {
        fs::metadata(path).unwrap().permissions().mode() & 0o777
    }

    #[test]
    fn folder_is_private() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().join("new/Tor state");
        assert_eq!(prepare(&path).unwrap(), path);
        assert_eq!(mode(&path), PRIVATE);
        assert_eq!(mode(path.parent().unwrap()), PRIVATE);

        // An existing folder keeps its content and loses the rights of others.
        fs::write(path.join("guards"), "saved").unwrap();
        fs::set_permissions(&path, Permissions::from_mode(0o755)).unwrap();
        prepare(&path).unwrap();
        assert_eq!(mode(&path), PRIVATE);
        assert_eq!(fs::read(path.join("guards")).unwrap(), b"saved");
    }

    #[test]
    fn unsafe_folders_are_refused() {
        let root = tempfile::tempdir().unwrap();
        let link = root.path().join("link");
        symlink(root.path(), &link).unwrap();
        let file = root.path().join("file");
        fs::write(&file, "").unwrap();
        for path in [
            Path::new(""),
            Path::new("/"),
            Path::new("relative"),
            &root.path().join(".."),
            &link,
            &link.join(""),
            &file,
        ] {
            assert!(prepare(path).is_err(), "{path:?}");
        }
    }

    #[tokio::test]
    async fn folder_has_one_client_at_a_time() {
        let path = Path::new("/one");
        let first = Claim::new(path).await;
        let _other = Claim::new(Path::new("/other")).await;
        let soon = Duration::from_millis(50);
        assert!(timeout(soon, Claim::new(path)).await.is_err());
        let waiting = [0; 3].map(|_| tokio::spawn(async { drop(Claim::new(path).await) }));
        tokio::time::sleep(soon).await;
        assert!(waiting.iter().all(|task| !task.is_finished()));
        drop(first);
        for task in waiting {
            timeout(Duration::from_secs(3), task)
                .await
                .unwrap()
                .unwrap();
        }
    }
}
