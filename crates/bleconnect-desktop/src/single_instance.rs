//! Single-instance guard and activation IPC for the desktop companion.
//!
//! Pattern: Single-Instance Lock + Local IPC
//! Where: crates/bleconnect-desktop/src/single_instance.rs
//! Why: Launching BLEConnect again (for example via a `.desktop` file or
//!      Windows shortcut) while a tray instance is already running would start
//!      a duplicate tray icon and compete for the RFCOMM SDP server. Binding a
//!      per-user local endpoint (Unix domain socket on Unix, loopback TCP +
//!      token file on Windows) atomically detects a live instance and forwards
//!      an activation command (`SHOW` or `PING`) to it.
//! Rejected alternative: PID lock file alone (cannot wake/open the existing
//!      window and is prone to stale-PID races after crashes).

use std::io::{self, BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::JoinHandle;
use std::time::Duration;

const IO_TIMEOUT: Duration = Duration::from_secs(2);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ActivationCommand {
    /// Open or focus the main window of the existing instance.
    Show,
    /// Confirm the existing instance is alive without forcing the window open.
    Ping,
}

impl ActivationCommand {
    fn as_wire(self) -> &'static str {
        match self {
            Self::Show => "SHOW",
            Self::Ping => "PING",
        }
    }

    fn from_wire(line: &str) -> Option<Self> {
        match line.trim() {
            "SHOW" => Some(Self::Show),
            "PING" => Some(Self::Ping),
            _ => None,
        }
    }
}

pub enum AcquireOutcome {
    /// No other instance is running; this process is the primary instance.
    Primary(SingleInstance),
    /// An existing instance is running and acknowledged our activation command.
    ForwardedToExisting,
}

pub struct SingleInstance {
    #[cfg(unix)]
    listener: std::os::unix::net::UnixListener,
    #[cfg(not(unix))]
    listener: std::net::TcpListener,
    #[cfg(not(unix))]
    token: String,
    path: PathBuf,
}

pub struct SingleInstanceHandle {
    stop: Arc<AtomicBool>,
    path: PathBuf,
    #[cfg(not(unix))]
    port: u16,
    #[cfg(not(unix))]
    token: String,
    thread: Option<JoinHandle<()>>,
}

impl SingleInstance {
    /// Try to acquire the default per-user single-instance endpoint, or forward
    /// `cmd` to the already-running instance.
    pub fn acquire(cmd: ActivationCommand) -> io::Result<AcquireOutcome> {
        Self::acquire_at(default_endpoint_path(), cmd)
    }

    /// Acquire or notify at an explicit endpoint path (used by unit tests).
    pub fn acquire_at(path: PathBuf, cmd: ActivationCommand) -> io::Result<AcquireOutcome> {
        #[cfg(unix)]
        {
            acquire_unix(path, cmd)
        }
        #[cfg(not(unix))]
        {
            acquire_tcp(path, cmd)
        }
    }

    /// Spawn a background thread that listens for activation commands from
    /// subsequent launches until the returned handle is dropped.
    pub fn spawn_listener<F>(self, on_activate: F) -> SingleInstanceHandle
    where
        F: Fn(ActivationCommand) + Send + 'static,
    {
        let stop = Arc::new(AtomicBool::new(false));
        let stop_thread = Arc::clone(&stop);

        #[cfg(unix)]
        {
            let listener = self.listener;
            let path = self.path;
            let thread = std::thread::Builder::new()
                .name("bleconnect-single-instance".into())
                .spawn(move || {
                    for stream in listener.incoming() {
                        if stop_thread.load(Ordering::SeqCst) {
                            break;
                        }
                        let Ok(stream) = stream else { continue };
                        if handle_unix_client(stream, &stop_thread, &on_activate) {
                            break;
                        }
                    }
                })
                .ok();
            SingleInstanceHandle { stop, path, thread }
        }

        #[cfg(not(unix))]
        {
            let listener = self.listener;
            let port = listener.local_addr().map(|a| a.port()).unwrap_or(0);
            let token = self.token;
            let token_thread = token.clone();
            let path = self.path;
            let thread = std::thread::Builder::new()
                .name("bleconnect-single-instance".into())
                .spawn(move || {
                    for stream in listener.incoming() {
                        if stop_thread.load(Ordering::SeqCst) {
                            break;
                        }
                        let Ok(stream) = stream else { continue };
                        if handle_tcp_client(stream, &token_thread, &on_activate) {
                            break;
                        }
                    }
                })
                .ok();
            SingleInstanceHandle {
                stop,
                path,
                port,
                token,
                thread,
            }
        }
    }
}

impl Drop for SingleInstanceHandle {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        #[cfg(unix)]
        {
            if let Ok(mut stream) = std::os::unix::net::UnixStream::connect(&self.path) {
                let _ = stream.set_write_timeout(Some(Duration::from_millis(200)));
                let _ = stream.write_all(b"SHUTDOWN\n");
                let _ = stream.flush();
            }
            if let Some(handle) = self.thread.take() {
                let _ = handle.join();
            }
            let _ = std::fs::remove_file(&self.path);
        }
        #[cfg(not(unix))]
        {
            if self.port != 0 {
                let addr = std::net::SocketAddr::from(([127, 0, 0, 1], self.port));
                if let Ok(mut stream) =
                    std::net::TcpStream::connect_timeout(&addr, Duration::from_millis(200))
                {
                    let _ = stream.set_write_timeout(Some(Duration::from_millis(200)));
                    let _ = writeln!(stream, "{} SHUTDOWN", self.token);
                    let _ = stream.flush();
                }
            }
            if let Some(handle) = self.thread.take() {
                let _ = handle.join();
            }
            if let Ok(contents) = std::fs::read_to_string(&self.path) {
                if contents.lines().nth(1) == Some(self.token.as_str()) {
                    let _ = std::fs::remove_file(&self.path);
                }
            }
        }
    }
}

fn default_endpoint_path() -> PathBuf {
    #[cfg(unix)]
    {
        if let Some(runtime_dir) = std::env::var_os("XDG_RUNTIME_DIR").filter(|v| !v.is_empty()) {
            return PathBuf::from(runtime_dir).join("bleconnect.sock");
        }
        let user = std::env::var("USER").unwrap_or_else(|_| "user".into());
        std::env::temp_dir().join(format!("bleconnect-{user}.sock"))
    }
    #[cfg(not(unix))]
    {
        if let Some(local_app_data) = std::env::var_os("LOCALAPPDATA").filter(|v| !v.is_empty()) {
            return PathBuf::from(local_app_data)
                .join("bleconnect")
                .join("instance.lock");
        }
        std::env::temp_dir().join("bleconnect-instance.lock")
    }
}

#[cfg(unix)]
fn acquire_unix(path: PathBuf, cmd: ActivationCommand) -> io::Result<AcquireOutcome> {
    if try_notify_unix(&path, cmd) {
        return Ok(AcquireOutcome::ForwardedToExisting);
    }

    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }

    // Remove a stale socket left behind after a crash, if any.
    if path.exists() {
        let _ = std::fs::remove_file(&path);
    }

    match std::os::unix::net::UnixListener::bind(&path) {
        Ok(listener) => {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
            Ok(AcquireOutcome::Primary(SingleInstance { listener, path }))
        }
        Err(err) if err.kind() == io::ErrorKind::AddrInUse => {
            // Another instance won the bind race; forward activation to it.
            if try_notify_unix(&path, cmd) {
                Ok(AcquireOutcome::ForwardedToExisting)
            } else {
                Err(err)
            }
        }
        Err(err) => Err(err),
    }
}

#[cfg(unix)]
fn try_notify_unix(path: &Path, cmd: ActivationCommand) -> bool {
    let Ok(mut stream) = std::os::unix::net::UnixStream::connect(path) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    if writeln!(stream, "{}", cmd.as_wire()).is_err() || stream.flush().is_err() {
        return false;
    }
    let mut reader = BufReader::new(stream);
    let mut reply = String::new();
    reader.read_line(&mut reply).is_ok() && reply.trim() == "OK"
}

#[cfg(unix)]
fn handle_unix_client<F>(
    mut stream: std::os::unix::net::UnixStream,
    stop: &AtomicBool,
    on_activate: &F,
) -> bool
where
    F: Fn(ActivationCommand),
{
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let mut line = String::new();
    {
        let mut reader = BufReader::new(&stream);
        if reader.read_line(&mut line).is_err() {
            return false;
        }
    }
    let trimmed = line.trim();
    if trimmed == "SHUTDOWN" && stop.load(Ordering::SeqCst) {
        return true;
    }
    if let Some(cmd) = ActivationCommand::from_wire(trimmed) {
        on_activate(cmd);
        let _ = stream.write_all(b"OK\n");
        let _ = stream.flush();
    }
    false
}

#[cfg(not(unix))]
fn acquire_tcp(path: PathBuf, cmd: ActivationCommand) -> io::Result<AcquireOutcome> {
    if try_notify_tcp(&path, cmd) {
        return Ok(AcquireOutcome::ForwardedToExisting);
    }

    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }

    let listener = std::net::TcpListener::bind(("127.0.0.1", 0))?;
    let port = listener.local_addr()?.port();
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let token = format!("{}-{nanos}", std::process::id());
    std::fs::write(&path, format!("{port}\n{token}\n"))?;

    Ok(AcquireOutcome::Primary(SingleInstance {
        listener,
        token,
        path,
    }))
}

#[cfg(not(unix))]
fn try_notify_tcp(path: &Path, cmd: ActivationCommand) -> bool {
    let Ok(contents) = std::fs::read_to_string(path) else {
        return false;
    };
    let mut lines = contents.lines();
    let Some(port) = lines.next().and_then(|s| s.trim().parse::<u16>().ok()) else {
        return false;
    };
    let Some(token) = lines.next().map(str::trim).filter(|s| !s.is_empty()) else {
        return false;
    };

    let addr = std::net::SocketAddr::from(([127, 0, 0, 1], port));
    let Ok(mut stream) = std::net::TcpStream::connect_timeout(&addr, Duration::from_millis(500))
    else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    if writeln!(stream, "{token} {}", cmd.as_wire()).is_err() || stream.flush().is_err() {
        return false;
    }
    let mut reader = BufReader::new(stream);
    let mut reply = String::new();
    reader.read_line(&mut reply).is_ok() && reply.trim() == "OK"
}

#[cfg(not(unix))]
fn handle_tcp_client<F>(
    mut stream: std::net::TcpStream,
    expected_token: &str,
    on_activate: &F,
) -> bool
where
    F: Fn(ActivationCommand),
{
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let mut line = String::new();
    {
        let mut reader = BufReader::new(&stream);
        if reader.read_line(&mut line).is_err() {
            return false;
        }
    }
    let mut parts = line.split_whitespace();
    let Some(tok) = parts.next() else {
        return false;
    };
    if tok != expected_token {
        return false;
    }
    let Some(verb) = parts.next() else {
        return false;
    };
    if verb == "SHUTDOWN" {
        return true;
    }
    if let Some(cmd) = ActivationCommand::from_wire(verb) {
        on_activate(cmd);
        let _ = stream.write_all(b"OK\n");
        let _ = stream.flush();
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc;

    fn unique_test_path(name: &str) -> PathBuf {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        std::env::temp_dir().join(format!(
            "bleconnect-test-{name}-{}-{nanos}.sock",
            std::process::id()
        ))
    }

    #[test]
    fn second_instance_forwards_show_and_ping_to_primary() {
        let path = unique_test_path("forward");
        let primary = match SingleInstance::acquire_at(path.clone(), ActivationCommand::Show)
            .expect("first acquire")
        {
            AcquireOutcome::Primary(guard) => guard,
            AcquireOutcome::ForwardedToExisting => panic!("expected primary"),
        };

        let (tx, rx) = mpsc::channel();
        let _handle = primary.spawn_listener(move |cmd| {
            let _ = tx.send(cmd);
        });

        let second = SingleInstance::acquire_at(path.clone(), ActivationCommand::Show)
            .expect("second acquire");
        assert!(matches!(second, AcquireOutcome::ForwardedToExisting));
        assert_eq!(
            rx.recv_timeout(Duration::from_secs(2)).unwrap(),
            ActivationCommand::Show
        );

        let third = SingleInstance::acquire_at(path, ActivationCommand::Ping)
            .expect("third acquire");
        assert!(matches!(third, AcquireOutcome::ForwardedToExisting));
        assert_eq!(
            rx.recv_timeout(Duration::from_secs(2)).unwrap(),
            ActivationCommand::Ping
        );
    }

    #[test]
    fn recovers_from_stale_endpoint_and_releases_on_drop() {
        let path = unique_test_path("stale");

        // Simulate a stale socket/lock file left behind by a crashed process.
        std::fs::write(&path, "stale").expect("write stale file");

        let primary = match SingleInstance::acquire_at(path.clone(), ActivationCommand::Show)
            .expect("acquire over stale")
        {
            AcquireOutcome::Primary(guard) => guard,
            AcquireOutcome::ForwardedToExisting => panic!("expected primary over stale file"),
        };
        let handle = primary.spawn_listener(|_| {});
        drop(handle);

        // After primary exits, a new instance can become primary again.
        let next = SingleInstance::acquire_at(path.clone(), ActivationCommand::Show)
            .expect("acquire after drop");
        assert!(matches!(next, AcquireOutcome::Primary(_)));
        let _ = std::fs::remove_file(&path);
    }
}
