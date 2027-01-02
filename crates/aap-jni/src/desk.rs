//! The socket desk mode waits on for Google's Desktop Head Unit.
//!
//! It's an abstract Unix socket rather than a TCP port, because any app on the
//! phone can connect to a port on `127.0.0.1` and nothing says which one did.
//! Whoever connects gets the car screen, with its messages, contacts and
//! calls. A Unix socket says which user is at the other end, and
//! `adb forward tcp:5277 localabstract:rustauto` reaches it from a computer.
//! Chrome guards its remote debugging the same way.

use std::io;
#[cfg(target_os = "android")]
use std::os::android::net::SocketAddrExt;
#[cfg(target_os = "linux")]
use std::os::linux::net::SocketAddrExt;
use std::os::unix::net::{SocketAddr, UnixListener, UnixStream};

/// The abstract name desk mode listens on, for `adb forward`.
pub const DESK_SOCKET_NAME: &str = "rustauto";

/// The users `adb` runs as on a phone: `root` on development builds of
/// Android, else `shell`.
pub const ADB_UIDS: [u32; 2] = [0, 2000];

/// Listens for head units, and turns away everyone but the given users.
#[derive(Debug)]
pub struct DeskListener {
    listener: UnixListener,
    allowed_uids: Vec<u32>,
}

impl DeskListener {
    /// Starts listening on the abstract socket `name`. [`Self::accept`] only
    /// returns connections from `allowed_uids`.
    pub fn bind(name: &str, allowed_uids: &[u32]) -> io::Result<Self> {
        let listener = UnixListener::bind_addr(&SocketAddr::from_abstract_name(name)?)?;
        listener.set_nonblocking(true)?;
        Ok(Self {
            listener,
            allowed_uids: allowed_uids.to_vec(),
        })
    }

    /// The next connection from an allowed user, in blocking mode. Fails with
    /// [`io::ErrorKind::WouldBlock`] if nobody is waiting, or if whoever was
    /// got turned away.
    pub fn accept(&self) -> io::Result<UnixStream> {
        let (stream, _) = self.listener.accept()?;
        let uid = rustix::net::sockopt::socket_peercred(&stream)?.uid.as_raw();
        if !self.allowed_uids.contains(&uid) {
            tracing::warn!(
                uid,
                "desk mode turned away a connection that isn't from adb"
            );
            return Err(io::ErrorKind::WouldBlock.into());
        }
        stream.set_nonblocking(false)?;
        Ok(stream)
    }
}
