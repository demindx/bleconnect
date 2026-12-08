//! Pairing and trusted device management use cases.

use std::sync::Arc;

use crate::ports::{BluetoothDevice, PairingPort, PeerInfo, PortError, TrustedDeviceStore};

pub struct PairingService {
    pairing: Arc<dyn PairingPort>,
    trusted: Arc<dyn TrustedDeviceStore>,
}

impl PairingService {
    pub fn new(pairing: Arc<dyn PairingPort>, trusted: Arc<dyn TrustedDeviceStore>) -> Self {
        Self { pairing, trusted }
    }

    pub async fn discover(&self, timeout_secs: f64) -> Result<Vec<BluetoothDevice>, PortError> {
        self.pairing.discover(timeout_secs).await
    }

    pub async fn pair_and_trust(&self, address: &str) -> Result<PeerInfo, PortError> {
        let device = self.pairing.pair(address).await?;
        let peer = PeerInfo {
            address: device.address,
            name: device.name,
        };
        self.trusted.save(peer.clone()).await?;
        Ok(peer)
    }

    pub async fn forget(&self, address: &str) -> Result<(), PortError> {
        self.trusted.remove(address).await
    }

    pub async fn trusted_devices(&self) -> Result<Vec<PeerInfo>, PortError> {
        self.trusted.list().await
    }
}
