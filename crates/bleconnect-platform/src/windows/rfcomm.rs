//! Windows Bluetooth Classic RFCOMM v2 server over Win32 Winsock2 (`AF_BTH`).
//!
//! Pattern: Adapter (Win32 Winsock2 Bluetooth + SDP `WSASetServiceW`)
//! Where: crates/bleconnect-platform/src/windows/rfcomm.rs
//! Why: Unpackaged Win32 `.exe` apps can register an RFCOMM SDP service record
//!      and accept Android client connections directly through Winsock2 without
//!      requiring MSIX/UWP package identity or WinRT apartment boilerplate.
//! Rejected alternative: WinRT `RfcommServiceProvider` (requires COM/WinRT glue
//!      and can fail with `E_ACCESSDENIED` in unpackaged desktop binaries).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};

use async_trait::async_trait;
use bleconnect_core::ports::{PacketLink, PeerInfo, PortError, RfcommAcceptor};
use bleconnect_core::protocol::{
    decode_packet, encode_packet, Packet, MAX_HEADER_SIZE, MAX_PAYLOAD_SIZE,
};
use tokio::sync::Mutex;
use tracing::{debug, info};
use windows_sys::core::GUID;
use windows_sys::Win32::Devices::Bluetooth::{AF_BTH, BTHPROTO_RFCOMM, SOCKADDR_BTH};
use windows_sys::Win32::Networking::WinSock::{
    accept, bind, closesocket, getsockname, listen, recv, send, shutdown, socket, WSAGetLastError,
    WSASetServiceW, WSAStartup, CSADDR_INFO, INVALID_SOCKET, RNRSERVICE_REGISTER, SD_BOTH,
    SOCKADDR, SOCKET, SOCKET_ADDRESS, SOCKET_ERROR, SOCK_STREAM, WSADATA, WSAQUERYSETW,
};

const BT_PORT_ANY: u32 = u32::MAX;
const NS_BTH: u32 = 16;

use crate::util::{
    format_bt_addr, SERVICE_UUID_DATA1, SERVICE_UUID_DATA2, SERVICE_UUID_DATA3, SERVICE_UUID_DATA4,
};

const SERVICE_GUID: GUID = GUID {
    data1: SERVICE_UUID_DATA1,
    data2: SERVICE_UUID_DATA2,
    data3: SERVICE_UUID_DATA3,
    data4: SERVICE_UUID_DATA4,
};

struct ListeningSocket {
    sock: SOCKET,
}

impl Drop for ListeningSocket {
    fn drop(&mut self) {
        if self.sock != INVALID_SOCKET {
            unsafe {
                closesocket(self.sock);
            }
        }
    }
}

static WSA_INIT: OnceLock<Result<(), i32>> = OnceLock::new();

fn ensure_wsa_started() -> Result<(), PortError> {
    let res = WSA_INIT.get_or_init(|| unsafe {
        let mut wsa: WSADATA = std::mem::zeroed();
        let rc = WSAStartup(0x0202, &mut wsa);
        if rc == 0 {
            Ok(())
        } else {
            Err(rc)
        }
    });
    res.map_err(|rc| PortError::Unavailable(format!("WSAStartup failed with code {rc}")))
}

fn open_rfcomm_listener() -> Result<ListeningSocket, PortError> {
    ensure_wsa_started()?;
    unsafe {

        let sock = socket(AF_BTH as i32, SOCK_STREAM as i32, BTHPROTO_RFCOMM as i32);
        if sock == INVALID_SOCKET {
            return Err(PortError::Unavailable(format!(
                "Bluetooth RFCOMM socket creation failed (WSA error {})",
                WSAGetLastError()
            )));
        }
        let listener = ListeningSocket { sock };

        let mut local: SOCKADDR_BTH = std::mem::zeroed();
        local.addressFamily = AF_BTH;
        local.port = BT_PORT_ANY;

        if bind(
            listener.sock,
            (&local as *const SOCKADDR_BTH).cast::<SOCKADDR>(),
            std::mem::size_of::<SOCKADDR_BTH>() as i32,
        ) == SOCKET_ERROR
        {
            return Err(PortError::Unavailable(format!(
                "RFCOMM bind failed (WSA error {})",
                WSAGetLastError()
            )));
        }

        let mut addr_len = std::mem::size_of::<SOCKADDR_BTH>() as i32;
        if getsockname(
            listener.sock,
            (&mut local as *mut SOCKADDR_BTH).cast::<SOCKADDR>(),
            &mut addr_len,
        ) == SOCKET_ERROR
        {
            return Err(PortError::Unavailable(format!(
                "RFCOMM getsockname failed (WSA error {})",
                WSAGetLastError()
            )));
        }

        if listen(listener.sock, 4) == SOCKET_ERROR {
            return Err(PortError::Unavailable(format!(
                "RFCOMM listen failed (WSA error {})",
                WSAGetLastError()
            )));
        }

        // Publish our BLEConnect RFCOMM v2 UUID in the local SDP database.
        let mut service_name: Vec<u16> = "BLEConnect RFCOMM v2\0".encode_utf16().collect();
        let mut service_guid = SERVICE_GUID;
        let mut csaddr = CSADDR_INFO {
            LocalAddr: SOCKET_ADDRESS {
                lpSockaddr: (&mut local as *mut SOCKADDR_BTH).cast::<SOCKADDR>(),
                iSockaddrLength: std::mem::size_of::<SOCKADDR_BTH>() as i32,
            },
            RemoteAddr: SOCKET_ADDRESS {
                lpSockaddr: std::ptr::null_mut(),
                iSockaddrLength: 0,
            },
            iSocketType: SOCK_STREAM as i32,
            iProtocol: BTHPROTO_RFCOMM as i32,
        };
        let mut qs: WSAQUERYSETW = std::mem::zeroed();
        qs.dwSize = std::mem::size_of::<WSAQUERYSETW>() as u32;
        qs.lpszServiceInstanceName = service_name.as_mut_ptr();
        qs.lpServiceClassId = &mut service_guid;
        qs.dwNameSpace = NS_BTH;
        qs.dwNumberOfCsAddrs = 1;
        qs.lpcsaBuffer = &mut csaddr;

        if WSASetServiceW(&qs, RNRSERVICE_REGISTER, 0) == SOCKET_ERROR {
            return Err(PortError::Unavailable(format!(
                "WSASetServiceW SDP registration failed (WSA error {})",
                WSAGetLastError()
            )));
        }

        let port = local.port;
        info!("Windows RFCOMM SDP server listening on channel {port}");
        Ok(listener)
    }
}

pub struct WindowsRfcommServer {
    listener: Mutex<Option<Arc<ListeningSocket>>>,
}

impl Default for WindowsRfcommServer {
    fn default() -> Self {
        Self::new()
    }
}

impl WindowsRfcommServer {
    pub fn new() -> Self {
        Self {
            listener: Mutex::new(None),
        }
    }

    async fn ensure_listener(&self) -> Result<Arc<ListeningSocket>, PortError> {
        let mut guard = self.listener.lock().await;
        if let Some(existing) = guard.as_ref() {
            return Ok(Arc::clone(existing));
        }
        let created = tokio::task::spawn_blocking(open_rfcomm_listener)
            .await
            .map_err(|e| PortError::Connection(e.to_string()))??;
        let arc = Arc::new(created);
        *guard = Some(Arc::clone(&arc));
        Ok(arc)
    }
}

#[async_trait]
impl RfcommAcceptor for WindowsRfcommServer {
    async fn accept(&self) -> Result<(PeerInfo, Box<dyn PacketLink>), PortError> {
        let listener = self.ensure_listener().await?;
        let sock_raw = listener.sock;

        let accept_res = tokio::task::spawn_blocking(move || unsafe {
            let mut remote: SOCKADDR_BTH = std::mem::zeroed();
            let mut remote_len = std::mem::size_of::<SOCKADDR_BTH>() as i32;
            let client = accept(
                sock_raw,
                (&mut remote as *mut SOCKADDR_BTH).cast::<SOCKADDR>(),
                &mut remote_len,
            );
            if client == INVALID_SOCKET {
                return Err(PortError::Connection(format!(
                    "RFCOMM accept failed (WSA error {})",
                    WSAGetLastError()
                )));
            }
            let bt_addr = remote.btAddr;
            Ok((client, format_bt_addr(bt_addr)))
        })
        .await
        .map_err(|e| PortError::Connection(e.to_string()))?;

        let (client_sock, peer_addr) = match accept_res {
            Ok(pair) => pair,
            Err(err) => {
                // Reset the listener so the next retry re-binds after a Bluetooth reset.
                *self.listener.lock().await = None;
                return Err(err);
            }
        };

        debug!("accepted Windows RFCOMM peer {peer_addr}");
        Ok((
            PeerInfo {
                address: peer_addr.clone(),
                name: peer_addr,
            },
            Box::new(WindowsRfcommLink::new(client_sock)),
        ))
    }
}

struct OwnedSocket {
    sock: SOCKET,
    closed: AtomicBool,
}

impl OwnedSocket {
    fn close(&self) {
        // Shut down I/O without closing the handle yet so in-flight `recv`/`send`
        // threads unblock cleanly without risking Win32 handle-reuse races; the
        // final `closesocket` happens exclusively in `Drop`.
        if !self.closed.swap(true, Ordering::SeqCst) && self.sock != INVALID_SOCKET {
            unsafe {
                shutdown(self.sock, SD_BOTH);
            }
        }
    }
}

impl Drop for OwnedSocket {
    fn drop(&mut self) {
        self.close();
        if self.sock != INVALID_SOCKET {
            unsafe {
                closesocket(self.sock);
            }
        }
    }
}

pub struct WindowsRfcommLink {
    socket: Arc<OwnedSocket>,
    read_lock: Mutex<()>,
    write_lock: Mutex<()>,
}

impl WindowsRfcommLink {
    fn new(sock: SOCKET) -> Self {
        Self {
            socket: Arc::new(OwnedSocket {
                sock,
                closed: AtomicBool::new(false),
            }),
            read_lock: Mutex::new(()),
            write_lock: Mutex::new(()),
        }
    }
}

fn recv_exact(sock: SOCKET, buf: &mut [u8]) -> Result<(), PortError> {
    let mut offset = 0;
    while offset < buf.len() {
        let n = unsafe {
            recv(
                sock,
                buf[offset..].as_mut_ptr(),
                (buf.len() - offset) as i32,
                0,
            )
        };
        if n == 0 {
            return Err(PortError::Connection("RFCOMM peer disconnected".into()));
        }
        if n == SOCKET_ERROR {
            return Err(PortError::Connection(format!(
                "RFCOMM recv failed (WSA error {})",
                unsafe { WSAGetLastError() }
            )));
        }
        offset += n as usize;
    }
    Ok(())
}

fn send_all(sock: SOCKET, buf: &[u8]) -> Result<(), PortError> {
    let mut offset = 0;
    while offset < buf.len() {
        let n = unsafe {
            send(
                sock,
                buf[offset..].as_ptr(),
                (buf.len() - offset) as i32,
                0,
            )
        };
        if n == SOCKET_ERROR || n == 0 {
            return Err(PortError::Connection(format!(
                "RFCOMM send failed (WSA error {})",
                unsafe { WSAGetLastError() }
            )));
        }
        offset += n as usize;
    }
    Ok(())
}

#[async_trait]
impl PacketLink for WindowsRfcommLink {
    async fn send(&self, packet: Packet) -> Result<(), PortError> {
        let bytes = encode_packet(&packet)?;
        let _guard = self.write_lock.lock().await;
        if self.socket.closed.load(Ordering::SeqCst) {
            return Err(PortError::Connection("RFCOMM link closed".into()));
        }
        let sock_arc = Arc::clone(&self.socket);
        tokio::task::spawn_blocking(move || send_all(sock_arc.sock, &bytes))
            .await
            .map_err(|e| PortError::Connection(e.to_string()))?
    }

    async fn receive(&self) -> Result<Packet, PortError> {
        let _guard = self.read_lock.lock().await;
        if self.socket.closed.load(Ordering::SeqCst) {
            return Err(PortError::Connection("RFCOMM link closed".into()));
        }
        let sock_arc = Arc::clone(&self.socket);
        let raw = tokio::task::spawn_blocking(move || {
            let mut len_buf = [0u8; 4];
            recv_exact(sock_arc.sock, &mut len_buf)?;
            let header_size = u32::from_be_bytes(len_buf) as usize;
            if header_size == 0 || header_size > MAX_HEADER_SIZE {
                return Err(PortError::Connection(format!(
                    "invalid RFCOMM header size: {header_size}"
                )));
            }
            let mut header_bytes = vec![0u8; header_size];
            recv_exact(sock_arc.sock, &mut header_bytes)?;

            let mut plen_buf = [0u8; 4];
            recv_exact(sock_arc.sock, &mut plen_buf)?;
            let payload_size = u32::from_be_bytes(plen_buf) as usize;
            if payload_size > MAX_PAYLOAD_SIZE {
                return Err(PortError::Connection(format!(
                    "invalid RFCOMM payload size: {payload_size}"
                )));
            }
            let mut payload_bytes = vec![0u8; payload_size];
            if payload_size > 0 {
                recv_exact(sock_arc.sock, &mut payload_bytes)?;
            }

            let mut full = Vec::with_capacity(8 + header_size + payload_size);
            full.extend_from_slice(&len_buf);
            full.extend_from_slice(&header_bytes);
            full.extend_from_slice(&plen_buf);
            full.extend_from_slice(&payload_bytes);
            Ok(full)
        })
        .await
        .map_err(|e| PortError::Connection(e.to_string()))??;

        let pkt = decode_packet(&raw)?;
        Ok(pkt)
    }

    async fn close(&self) -> Result<(), PortError> {
        self.socket.close();
        Ok(())
    }
}
