//! BlueZ discovery and pairing adapter (`bluer`).

use std::str::FromStr;
use std::time::Duration;

use async_trait::async_trait;
use bleconnect_core::ports::{BluetoothDevice, PairingPort, PortError};
use bluer::{Address, Session};

pub struct BluezPairingAdapter;

#[async_trait]
impl PairingPort for BluezPairingAdapter {
    async fn discover(&self, timeout_secs: f64) -> Result<Vec<BluetoothDevice>, PortError> {
        let session = Session::new()
            .await
            .map_err(|e| PortError::Unavailable(format!("BlueZ session failed: {e}")))?;
        let adapter = session
            .default_adapter()
            .await
            .map_err(|e| PortError::Unavailable(format!("no Bluetooth adapter: {e}")))?;
        adapter
            .set_powered(true)
            .await
            .map_err(|e| PortError::Unavailable(format!("could not power adapter: {e}")))?;

        let _stream = adapter
            .discover_devices()
            .await
            .map_err(|e| PortError::Unavailable(format!("discovery failed: {e}")))?;
        tokio::time::sleep(Duration::from_secs_f64(timeout_secs)).await;
        drop(_stream);

        let mut devices = Vec::new();
        for addr in adapter
            .device_addresses()
            .await
            .map_err(|e| PortError::Unavailable(e.to_string()))?
        {
            if let Ok(dev) = adapter.device(addr) {
                let name = dev
                    .alias()
                    .await
                    .ok()
                    .unwrap_or_else(|| addr.to_string());
                let paired = dev.is_paired().await.unwrap_or(false);
                devices.push(BluetoothDevice {
                    address: addr.to_string().to_uppercase(),
                    name,
                    paired,
                });
            }
        }
        devices.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
        Ok(devices)
    }

    async fn pair(&self, address: &str) -> Result<BluetoothDevice, PortError> {
        let session = Session::new()
            .await
            .map_err(|e| PortError::Unavailable(format!("BlueZ session failed: {e}")))?;
        let adapter = session
            .default_adapter()
            .await
            .map_err(|e| PortError::Unavailable(format!("no Bluetooth adapter: {e}")))?;
        let addr = Address::from_str(address)
            .map_err(|e| PortError::Connection(format!("invalid Bluetooth address: {e}")))?;
        let dev = adapter
            .device(addr)
            .map_err(|e| PortError::Connection(format!("device {address} not found: {e}")))?;
        if !dev.is_paired().await.unwrap_or(false) {
            dev.pair()
                .await
                .map_err(|e| PortError::Connection(format!("pairing failed: {e}")))?;
        }
        dev.set_trusted(true)
            .await
            .map_err(|e| PortError::Connection(format!("trust failed: {e}")))?;
        let name = dev.alias().await.unwrap_or_else(|_| address.to_string());
        Ok(BluetoothDevice {
            address: address.to_uppercase(),
            name,
            paired: true,
        })
    }
}
