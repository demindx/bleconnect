//! Hardware-free tests for Linux filesystem, XDG settings, trusted devices, and autostart adapters.

use std::path::PathBuf;

#[cfg(target_os = "linux")]
use bleconnect_core::ports::AutostartPort;
use bleconnect_core::ports::{
    AppSettings, FileSinkFactory, FileSource, PeerInfo, SettingsStore, TrustedDeviceStore,
};
#[cfg(target_os = "linux")]
use bleconnect_platform::linux::autostart::XdgAutostart;
use bleconnect_platform::filesystem::{LocalFileSinkFactory, LocalFileSource};
use bleconnect_platform::settings::JsonSettingsStore;
use bleconnect_platform::trusted_devices::JsonTrustedDeviceStore;
use uuid::Uuid;

fn temp_dir(prefix: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("bleconnect-{prefix}-{}", Uuid::new_v4()));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[tokio::test]
async fn local_file_sink_publishes_atomically_avoids_overwrite_and_cleans_abort() {
    let dir = temp_dir("sink");
    let factory = LocalFileSinkFactory::new(dir.clone());

    // First file publishes atomically (no leftover .part).
    let sink1 = factory.open("report.txt", 5).await.unwrap();
    sink1.write(b"hello").await.unwrap();
    let path1 = sink1.finish("ignored").await.unwrap();
    assert!(PathBuf::from(&path1).ends_with("report.txt"));
    assert_eq!(std::fs::read(&path1).unwrap(), b"hello");
    assert!(!dir.join("report.txt.part").exists());

    // Second file with same name gets collision-safe suffix "report (1).txt".
    let sink2 = factory.open("report.txt", 5).await.unwrap();
    sink2.write(b"world").await.unwrap();
    let path2 = sink2.finish("ignored").await.unwrap();
    assert!(PathBuf::from(&path2).ends_with("report (1).txt"));
    assert_eq!(std::fs::read(&path2).unwrap(), b"world");
    assert_eq!(std::fs::read(&path1).unwrap(), b"hello");

    // Aborted transfer leaves no final file and no .part file.
    let sink3 = factory.open("aborted.bin", 100).await.unwrap();
    sink3.write(b"partial").await.unwrap();
    sink3.abort().await.unwrap();
    assert!(!dir.join("aborted.bin").exists());
    assert!(!dir.join("aborted.bin.part").exists());

    // LocalFileSource reads chunks and SHA-256 cleanly.
    let source = LocalFileSource::open(PathBuf::from(&path1)).await.unwrap();
    assert_eq!(source.name(), "report.txt");
    assert_eq!(source.size(), 5);
    assert_eq!(source.read_chunk(0, 2).await.unwrap(), b"he");
    assert_eq!(source.read_chunk(2, 10).await.unwrap(), b"llo");
    assert_eq!(
        source.sha256().await.unwrap(),
        "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn xdg_settings_trusted_devices_and_autostart_roundtrip() {
    let dir = temp_dir("xdg");

    let settings_store = JsonSettingsStore::new(dir.join("settings.json"));
    assert_eq!(settings_store.load().await.unwrap(), AppSettings::default());
    let custom = AppSettings {
        clipboard_enabled: false,
        download_dir: "/tmp/downloads".into(),
        autostart: true,
        ..AppSettings::default()
    };
    settings_store.save(&custom).await.unwrap();
    assert_eq!(settings_store.load().await.unwrap(), custom);

    let trusted = JsonTrustedDeviceStore::new(dir.join("trusted.json"));
    assert!(trusted.list().await.unwrap().is_empty());
    trusted
        .save(PeerInfo {
            address: "aa:bb:cc:dd:ee:ff".into(),
            name: "Pixel".into(),
        })
        .await
        .unwrap();
    assert!(trusted.is_trusted("AA:BB:CC:DD:EE:FF").await.unwrap());
    trusted.remove("AA:BB:CC:DD:EE:FF").await.unwrap();
    assert!(!trusted.is_trusted("AA:BB:CC:DD:EE:FF").await.unwrap());

    #[cfg(target_os = "linux")]
    {
        let autostart =
            XdgAutostart::new(dir.join("autostart/bleconnect.desktop"), "bleconnect tray");
        assert!(!autostart.is_enabled().await.unwrap());
        autostart.set_enabled(true).await.unwrap();
        assert!(autostart.is_enabled().await.unwrap());
        autostart.set_enabled(false).await.unwrap();
        assert!(!autostart.is_enabled().await.unwrap());
    }

    let _ = std::fs::remove_dir_all(&dir);
}
