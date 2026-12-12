//! Pure-Rust StatusNotifierItem system tray (`ksni` on Linux).

#[derive(Debug, Clone, Copy)]
pub enum TrayCommand {
    OpenWindow,
    Quit,
}

#[cfg(target_os = "linux")]
mod linux_impl {
    use std::sync::Arc;

    use bleconnect_core::ports::ConnectionState;
    use bleconnect_core::presentation::{AppController, AppSnapshot};
    use ksni::menu::{CheckmarkItem, StandardItem};
    use ksni::{Icon, MenuItem, Tray};
    use tokio::runtime::Handle;
    use tokio::sync::{mpsc, watch};

    use super::TrayCommand;

    pub struct BleConnectTray {
        controller: Arc<AppController>,
        runtime: Handle,
        ui_tx: mpsc::UnboundedSender<TrayCommand>,
        stop_tx: watch::Sender<bool>,
    }

    impl BleConnectTray {
        pub fn new(
            controller: Arc<AppController>,
            runtime: Handle,
            ui_tx: mpsc::UnboundedSender<TrayCommand>,
            stop_tx: watch::Sender<bool>,
        ) -> Self {
            Self {
                controller,
                runtime,
                ui_tx,
                stop_tx,
            }
        }

        fn status_line(&self, snap: &AppSnapshot) -> String {
            let base = match &snap.peer {
                Some(peer) => format!("{} — {}", snap.connection_state.label(), peer.name),
                None => snap.connection_state.label().to_string(),
            };
            match snap.peer_battery {
                Some(b) if b.charging => format!("{base} · {}% ⚡", b.level),
                Some(b) => format!("{base} · {}%", b.level),
                None => base,
            }
        }
    }

    impl Tray for BleConnectTray {
        fn id(&self) -> String {
            "org.bleconnect.desktop".to_string()
        }

        fn icon_name(&self) -> String {
            String::new()
        }

        fn icon_pixmap(&self) -> Vec<Icon> {
            let snap = self.controller.snapshot();
            let connected = snap.connection_state == ConnectionState::Connected;
            vec![render_tray_icon(24, connected, snap.peer_battery)]
        }

        fn category(&self) -> ksni::Category {
            ksni::Category::Communications
        }

        fn title(&self) -> String {
            let snap = self.controller.snapshot();
            format!("BLEConnect ({})", self.status_line(&snap))
        }

        fn menu(&self) -> Vec<MenuItem<Self>> {
            let snap = self.controller.snapshot();
            let status_label = self.status_line(&snap);
            let clipboard_checked = snap.settings.clipboard_enabled;
            let is_connected = snap.connection_state == ConnectionState::Connected;

            vec![
                StandardItem {
                    label: status_label,
                    enabled: false,
                    ..Default::default()
                }
                .into(),
                MenuItem::Separator,
                CheckmarkItem {
                    label: "Clipboard sync".to_string(),
                    checked: clipboard_checked,
                    activate: Box::new(|this: &mut Self| {
                        let next = !this.controller.snapshot().settings.clipboard_enabled;
                        let ctrl = Arc::clone(&this.controller);
                        this.runtime.spawn(async move {
                            let _ = ctrl.toggle_clipboard(next).await;
                        });
                    }),
                    ..Default::default()
                }
                .into(),
                StandardItem {
                    label: "Find phone".to_string(),
                    enabled: is_connected,
                    activate: Box::new(|this: &mut Self| {
                        let ctrl = Arc::clone(&this.controller);
                        this.runtime.spawn(async move {
                            if let Err(err) = ctrl.find_phone().await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }),
                    ..Default::default()
                }
                .into(),
                StandardItem {
                    label: "Stop ring".to_string(),
                    enabled: is_connected,
                    activate: Box::new(|this: &mut Self| {
                        let ctrl = Arc::clone(&this.controller);
                        this.runtime.spawn(async move {
                            let _ = ctrl.stop_find_phone().await;
                        });
                    }),
                    ..Default::default()
                }
                .into(),
                MenuItem::Separator,
                StandardItem {
                    label: "Open BLEConnect".to_string(),
                    activate: Box::new(|this: &mut Self| {
                        let _ = this.ui_tx.send(TrayCommand::OpenWindow);
                    }),
                    ..Default::default()
                }
                .into(),
                StandardItem {
                    label: "Quit".to_string(),
                    activate: Box::new(|this: &mut Self| {
                        let _ = this.stop_tx.send(true);
                        let _ = this.ui_tx.send(TrayCommand::Quit);
                    }),
                    ..Default::default()
                }
                .into(),
            ]
        }
    }

    /// Render a 24x24 ARGB32 Material-3-styled circular badge icon for StatusNotifierItem.
    fn render_tray_icon(
        size: i32,
        connected: bool,
        battery: Option<bleconnect_core::ports::BatteryInfo>,
    ) -> Icon {
        let mut data = vec![0u8; (size * size * 4) as usize];
        let (bg_r, bg_g, bg_b) = if !connected {
            (100u8, 149u8, 237u8) // Material cobalt blue when waiting
        } else {
            match battery {
                Some(b) if !b.charging && b.level <= 10 => (217u8, 48u8, 37u8), // Red (critical)
                Some(b) if !b.charging && b.level < 20 => (242u8, 153u8, 0u8),  // Amber (low)
                _ => (52u8, 168u8, 83u8),                                       // Material green
            }
        };
        let cx = (size as f32 - 1.0) / 2.0;
        let cy = (size as f32 - 1.0) / 2.0;
        let r = (size as f32) * 0.45;

        for y in 0..size {
            for x in 0..size {
                let dx = x as f32 - cx;
                let dy = y as f32 - cy;
                let dist = (dx * dx + dy * dy).sqrt();
                let idx = ((y * size + x) * 4) as usize;
                if dist <= r {
                    let ix = x - size / 2;
                    let iy = y - size / 2;
                    let is_glyph = (ix == 0 && (-6..=6).contains(&iy))
                        || (ix > 0 && ix <= 4 && (iy.abs() == (6 - ix) || iy.abs() == ix))
                        || (ix < 0 && ix >= -3 && iy.abs() == (-ix));
                    if is_glyph {
                        data[idx] = 255;
                        data[idx + 1] = 255;
                        data[idx + 2] = 255;
                        data[idx + 3] = 255;
                    } else {
                        data[idx] = 255;
                        data[idx + 1] = bg_r;
                        data[idx + 2] = bg_g;
                        data[idx + 3] = bg_b;
                    }
                }
            }
        }
        Icon {
            width: size,
            height: size,
            data,
        }
    }
}

#[cfg(target_os = "linux")]
pub use linux_impl::BleConnectTray;
