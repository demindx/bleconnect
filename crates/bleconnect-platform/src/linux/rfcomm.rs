//! Bluetooth Classic RFCOMM v2 adapter (`bluer::rfcomm`) implementing `PacketLink` and `RfcommAcceptor`.

use std::str::FromStr;

use async_trait::async_trait;
use bleconnect_core::ports::{PacketLink, PeerInfo, PortError, RfcommAcceptor};
use bleconnect_core::protocol::{read_packet, write_packet, Packet, RFCOMM_SERVICE_UUID};
use bluer::rfcomm::{Profile, ProfileHandle, Role, SocketAddr, Stream};
use bluer::{Address, Session};
use futures::StreamExt;
use tokio::io::{AsyncWriteExt, ReadHalf, WriteHalf};
use tokio::sync::Mutex;
use uuid::Uuid;

pub struct RfcommPacketLink {
    reader: Mutex<ReadHalf<Stream>>,
    writer: Mutex<WriteHalf<Stream>>,
}

impl RfcommPacketLink {
    pub fn new(stream: Stream) -> Self {
        let (r, w) = tokio::io::split(stream);
        Self {
            reader: Mutex::new(r),
            writer: Mutex::new(w),
        }
    }

    pub async fn connect(address: &str, channel: u8) -> Result<Self, PortError> {
        let addr = Address::from_str(address)
            .map_err(|e| PortError::Connection(format!("invalid address: {e}")))?;
        let target = SocketAddr::new(addr, channel);
        let stream = Stream::connect(target)
            .await
            .map_err(|e| PortError::Connection(format!("RFCOMM connect failed: {e}")))?;
        Ok(Self::new(stream))
    }
}

#[async_trait]
impl PacketLink for RfcommPacketLink {
    async fn send(&self, packet: Packet) -> Result<(), PortError> {
        let mut writer = self.writer.lock().await;
        write_packet(&mut *writer, &packet)
            .await
            .map_err(PortError::Io)
    }

    async fn receive(&self) -> Result<Packet, PortError> {
        let mut reader = self.reader.lock().await;
        read_packet(&mut *reader).await.map_err(PortError::Io)
    }

    async fn close(&self) -> Result<(), PortError> {
        let mut writer = self.writer.lock().await;
        let _ = writer.shutdown().await;
        Ok(())
    }
}

struct RegisteredProfile {
    session: Session,
    handle: ProfileHandle,
}

/// Persistent BlueZ RFCOMM SDP server implementing `RfcommAcceptor`.
pub struct BluezRfcommServer {
    profile: Mutex<Option<RegisteredProfile>>,
}

impl Default for BluezRfcommServer {
    fn default() -> Self {
        Self::new()
    }
}

impl BluezRfcommServer {
    pub fn new() -> Self {
        Self {
            profile: Mutex::new(None),
        }
    }

    async fn register() -> Result<RegisteredProfile, PortError> {
        let session = Session::new()
            .await
            .map_err(|e| PortError::Unavailable(format!("BlueZ session failed: {e}")))?;
        if let Ok(adapter) = session.default_adapter().await {
            let _ = adapter.set_powered(true).await;
        }
        let profile = Profile {
            uuid: Uuid::from_str(RFCOMM_SERVICE_UUID).unwrap(),
            name: Some("BLEConnect".to_string()),
            role: Some(Role::Server),
            channel: Some(24),
            require_authentication: Some(true),
            ..Default::default()
        };
        let handle = session
            .register_profile(profile)
            .await
            .map_err(|e| PortError::Unavailable(format!("RFCOMM profile registration failed: {e}")))?;
        Ok(RegisteredProfile { session, handle })
    }
}

#[async_trait]
impl RfcommAcceptor for BluezRfcommServer {
    async fn accept(&self) -> Result<(PeerInfo, Box<dyn PacketLink>), PortError> {
        let mut guard = self.profile.lock().await;
        if guard.is_none() {
            *guard = Some(Self::register().await?);
        }
        let reg = guard.as_mut().unwrap();
        let Some(req) = reg.handle.next().await else {
            *guard = None;
            return Err(PortError::Connection("RFCOMM profile handle closed".into()));
        };
        let req_addr = req.device();
        let stream = req
            .accept()
            .map_err(|e| PortError::Connection(format!("RFCOMM accept failed: {e}")))?;

        // Use the kernel RFCOMM socket peer address (`getpeername`) rather than
        // `req.device()` alone, because BlueZ can keep an old LE RPA in the
        // D-Bus object path even after resolving the real BR/EDR identity MAC.
        let addr = stream
            .peer_addr()
            .map(|sa| sa.addr)
            .unwrap_or(req_addr);
        let addr_str = addr.to_string().to_uppercase();
        let friendly_name = if let Ok(adapter) = reg.session.default_adapter().await {
            if let Ok(dev) = adapter.device(addr) {
                dev.alias().await.unwrap_or_else(|_| addr_str.clone())
            } else if let Ok(dev) = adapter.device(req_addr) {
                dev.alias().await.unwrap_or_else(|_| addr_str.clone())
            } else {
                addr_str.clone()
            }
        } else {
            addr_str.clone()
        };

        Ok((
            PeerInfo {
                address: addr_str,
                name: friendly_name,
            },
            Box::new(RfcommPacketLink::new(stream)),
        ))
    }
}
