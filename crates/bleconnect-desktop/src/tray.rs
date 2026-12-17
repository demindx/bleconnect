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
    use ksni::{Icon, MenuItem, ToolTip, Tray};
    use tokio::runtime::Handle;
    use tokio::sync::{mpsc, watch};

    use super::TrayCommand;

    pub struct BleConnectTray {
        controller: Arc<AppController>,
        runtime: Handle,
        ui_tx: mpsc::UnboundedSender<TrayCommand>,
        focus_tx: watch::Sender<u64>,
        stop_tx: watch::Sender<bool>,
    }

    impl BleConnectTray {
        pub fn new(
            controller: Arc<AppController>,
            runtime: Handle,
            ui_tx: mpsc::UnboundedSender<TrayCommand>,
            focus_tx: watch::Sender<u64>,
            stop_tx: watch::Sender<bool>,
        ) -> Self {
            Self {
                controller,
                runtime,
                ui_tx,
                focus_tx,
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
            vec![render_tray_icon(32, connected, snap.peer_battery)]
        }

        fn category(&self) -> ksni::Category {
            ksni::Category::Communications
        }

        fn title(&self) -> String {
            let snap = self.controller.snapshot();
            format!("BLEConnect ({})", self.status_line(&snap))
        }

        fn tool_tip(&self) -> ToolTip {
            let snap = self.controller.snapshot();
            ToolTip {
                title: "BLEConnect".to_string(),
                description: self.status_line(&snap),
                ..Default::default()
            }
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
                            if let Err(err) = ctrl.stop_find_phone().await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }),
                    ..Default::default()
                }
                .into(),
                MenuItem::Separator,
                StandardItem {
                    label: "Open BLEConnect".to_string(),
                    activate: Box::new(|this: &mut Self| {
                        this.focus_tx.send_modify(|n| *n = n.wrapping_add(1));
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

    /// 3x5 bitmap font for digits 0..=9 (each row is 3 bits, MSB left).
    const DIGIT_3X5: [[u8; 5]; 10] = [
        [0b111, 0b101, 0b101, 0b101, 0b111], // 0
        [0b010, 0b110, 0b010, 0b010, 0b111], // 1
        [0b111, 0b001, 0b111, 0b100, 0b111], // 2
        [0b111, 0b001, 0b111, 0b001, 0b111], // 3
        [0b101, 0b101, 0b111, 0b001, 0b001], // 4
        [0b111, 0b100, 0b111, 0b001, 0b111], // 5
        [0b111, 0b100, 0b111, 0b101, 0b111], // 6
        [0b111, 0b001, 0b010, 0b010, 0b010], // 7
        [0b111, 0b101, 0b111, 0b101, 0b111], // 8
        [0b111, 0b101, 0b111, 0b001, 0b111], // 9
    ];

    fn set_pixel(data: &mut [u8], size: i32, x: i32, y: i32, a: u8, r: u8, g: u8, b: u8) {
        if x < 0 || y < 0 || x >= size || y >= size {
            return;
        }
        let idx = ((y * size + x) * 4) as usize;
        data[idx] = a;
        data[idx + 1] = r;
        data[idx + 2] = g;
        data[idx + 3] = b;
    }

    fn draw_digit(
        data: &mut [u8],
        size: i32,
        digit: usize,
        ox: i32,
        oy: i32,
        scale: i32,
        r: u8,
        g: u8,
        b: u8,
    ) {
        let glyph = DIGIT_3X5[digit.min(9)];
        for (row_idx, row_bits) in glyph.iter().enumerate() {
            for col_idx in 0..3 {
                if (row_bits & (1 << (2 - col_idx))) != 0 {
                    for dy in 0..scale {
                        for dx in 0..scale {
                            set_pixel(
                                data,
                                size,
                                ox + (col_idx as i32) * scale + dx,
                                oy + (row_idx as i32) * scale + dy,
                                255,
                                r,
                                g,
                                b,
                            );
                        }
                    }
                }
            }
        }
    }

    /// Render a 32x32 ARGB32 Material-3-styled badge icon for StatusNotifierItem.
    /// When connected with a known battery level, renders the numeric percentage
    /// right on the tray icon (plus a bottom charging bar when plugged in).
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

        let show_digits = connected && battery.is_some();

        // Rounded-square badge when showing digits (more legible), circle otherwise.
        let margin = 2;
        let corner_r = 7.0f32;
        let cx = (size as f32 - 1.0) / 2.0;
        let cy = (size as f32 - 1.0) / 2.0;
        let circle_r = (size as f32) * 0.46;

        for y in 0..size {
            for x in 0..size {
                let inside = if show_digits {
                    let min_c = (margin as f32) + corner_r;
                    let max_c = (size - 1 - margin) as f32 - corner_r;
                    let dx = ((x as f32) - (x as f32).clamp(min_c, max_c)).abs();
                    let dy = ((y as f32) - (y as f32).clamp(min_c, max_c)).abs();
                    x >= margin
                        && x < size - margin
                        && y >= margin
                        && y < size - margin
                        && (dx * dx + dy * dy).sqrt() <= corner_r
                } else {
                    let dx = x as f32 - cx;
                    let dy = y as f32 - cy;
                    (dx * dx + dy * dy).sqrt() <= circle_r
                };
                if inside {
                    set_pixel(&mut data, size, x, y, 255, bg_r, bg_g, bg_b);
                }
            }
        }

        if let (true, Some(b)) = (connected, battery) {
            let text = b.level.min(100).to_string();
            let digits: Vec<usize> = text
                .bytes()
                .filter_map(|c| (c as char).to_digit(10).map(|d| d as usize))
                .collect();
            let (scale, gap) = if digits.len() >= 3 { (2, 1) } else { (3, 2) };
            let digit_w = 3 * scale;
            let digit_h = 5 * scale;
            let total_w = (digits.len() as i32) * digit_w + ((digits.len() as i32 - 1).max(0)) * gap;
            let start_x = (size - total_w) / 2;
            let start_y = (size - digit_h) / 2 - if b.charging { 2 } else { 0 };
            for (i, d) in digits.iter().enumerate() {
                draw_digit(
                    &mut data,
                    size,
                    *d,
                    start_x + (i as i32) * (digit_w + gap),
                    start_y,
                    scale,
                    255,
                    255,
                    255,
                );
            }
            if b.charging {
                // Bright accent bar along the bottom to indicate charging.
                let bar_y = size - margin - 4;
                for y in bar_y..(bar_y + 2) {
                    for x in (margin + 5)..(size - margin - 5) {
                        set_pixel(&mut data, size, x, y, 255, 255, 235, 130);
                    }
                }
            }
        } else {
            // Classic Bluetooth rune in the center.
            for y in 0..size {
                for x in 0..size {
                    let ix = x - size / 2;
                    let iy = y - size / 2;
                    let is_glyph = (ix == 0 && (-8..=8).contains(&iy))
                        || (ix == 1 && (-8..=8).contains(&iy))
                        || (ix > 0 && ix <= 6 && ((iy.abs() - (8 - ix)).abs() <= 0 || (iy.abs() - ix).abs() <= 0))
                        || (ix < 0 && ix >= -4 && (iy.abs() - (-ix)).abs() <= 0);
                    if is_glyph {
                        set_pixel(&mut data, size, x, y, 255, 255, 255, 255);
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
