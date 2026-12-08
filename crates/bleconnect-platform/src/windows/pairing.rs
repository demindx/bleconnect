//! Windows Bluetooth paired-device discovery adapter via Win32 Bluetooth APIs.

use async_trait::async_trait;
use bleconnect_core::ports::{BluetoothDevice, PairingPort, PortError};
use windows_sys::Win32::Devices::Bluetooth::{
    BluetoothFindDeviceClose, BluetoothFindFirstDevice, BluetoothFindNextDevice,
    BLUETOOTH_DEVICE_INFO, BLUETOOTH_DEVICE_SEARCH_PARAMS,
};

use crate::util::format_bt_addr;

pub struct WindowsPairingAdapter;

fn enumerate_bluetooth_devices(issue_inquiry: bool, timeout_secs: f64) -> Vec<BluetoothDevice> {
    let mut results = Vec::new();
    let timeout_mult = ((timeout_secs / 1.28).round() as u8).clamp(1, 48);

    let params = BLUETOOTH_DEVICE_SEARCH_PARAMS {
        dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_SEARCH_PARAMS>() as u32,
        fReturnAuthenticated: 1,
        fReturnRemembered: 1,
        fReturnUnknown: if issue_inquiry { 1 } else { 0 },
        fReturnConnected: 1,
        fIssueInquiry: if issue_inquiry { 1 } else { 0 },
        cTimeoutMultiplier: timeout_mult,
        hRadio: std::ptr::null_mut(),
    };

    unsafe {
        let mut info: BLUETOOTH_DEVICE_INFO = std::mem::zeroed();
        info.dwSize = std::mem::size_of::<BLUETOOTH_DEVICE_INFO>() as u32;

        let handle = BluetoothFindFirstDevice(&params, &mut info);
        if handle.is_null() {
            return results;
        }

        loop {
            let addr = format_bt_addr(info.Address.Anonymous.ullLong);
            let name_len = info
                .szName
                .iter()
                .position(|&c| c == 0)
                .unwrap_or(info.szName.len());
            let name = String::from_utf16_lossy(&info.szName[..name_len])
                .trim()
                .to_string();
            let display = if name.is_empty() { addr.clone() } else { name };
            results.push(BluetoothDevice {
                address: addr,
                name: display,
                paired: info.fAuthenticated != 0,
            });

            if BluetoothFindNextDevice(handle, &mut info) == 0 {
                break;
            }
        }

        BluetoothFindDeviceClose(handle);
    }

    results
}

#[async_trait]
impl PairingPort for WindowsPairingAdapter {
    async fn discover(&self, timeout_secs: f64) -> Result<Vec<BluetoothDevice>, PortError> {
        tokio::task::spawn_blocking(move || enumerate_bluetooth_devices(true, timeout_secs))
            .await
            .map_err(|e| PortError::Unavailable(e.to_string()))
    }

    async fn pair(&self, address: &str) -> Result<BluetoothDevice, PortError> {
        let target = address.trim().to_uppercase();
        let devices = tokio::task::spawn_blocking(|| enumerate_bluetooth_devices(false, 2.0))
            .await
            .map_err(|e| PortError::Unavailable(e.to_string()))?;

        if let Some(dev) = devices
            .into_iter()
            .find(|d| d.address.eq_ignore_ascii_case(&target) && d.paired)
        {
            return Ok(dev);
        }

        Err(PortError::Connection(format!(
            "Device {target} is not paired in Windows yet. Pair it in Windows Settings -> Bluetooth & devices first, then click Pair & Trust."
        )))
    }
}
