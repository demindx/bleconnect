//! Native Windows system tray adapter using `tray-icon` + Win32 message loop.

use std::sync::Arc;

use bleconnect_core::ports::ConnectionState;
use bleconnect_core::presentation::AppController;
use tokio::runtime::Handle;
use tokio::sync::{mpsc, watch};
use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, TrayIconBuilder};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    DispatchMessageW, PeekMessageW, TranslateMessage, MSG, PM_REMOVE,
};

use crate::tray::TrayCommand;

fn render_rgba_icon(size: u32) -> Icon {
    let mut data = vec![0u8; (size * size * 4) as usize];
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
                let ix = x as i32 - (size as i32) / 2;
                let iy = y as i32 - (size as i32) / 2;
                let is_glyph = (ix == 0 && (-6..=6).contains(&iy))
                    || (ix > 0 && ix <= 4 && (iy.abs() == (6 - ix) || iy.abs() == ix))
                    || (ix < 0 && ix >= -3 && iy.abs() == (-ix));
                if is_glyph {
                    data[idx] = 255;
                    data[idx + 1] = 255;
                    data[idx + 2] = 255;
                    data[idx + 3] = 255;
                } else {
                    data[idx] = 65;
                    data[idx + 1] = 95;
                    data[idx + 2] = 145;
                    data[idx + 3] = 255;
                }
            }
        }
    }
    Icon::from_rgba(data, size, size).expect("valid RGBA tray icon")
}

/// Runs the Windows tray icon and pumps Win32 messages on a dedicated thread.
pub fn spawn_windows_tray(
    controller: Arc<AppController>,
    runtime: Handle,
    ui_tx: mpsc::UnboundedSender<TrayCommand>,
    focus_tx: watch::Sender<u64>,
    stop_tx: watch::Sender<bool>,
    stop_rx: watch::Receiver<bool>,
) -> Option<std::thread::JoinHandle<()>> {
    std::thread::Builder::new()
        .name("bleconnect-win-tray".into())
        .spawn(move || {
            let menu = Menu::new();
            let item_open = MenuItem::new("Open BLEConnect", true, None);
            let item_find = MenuItem::new("Find phone", false, None);
            let item_stop_ring = MenuItem::new("Stop ring", false, None);
            let item_quit = MenuItem::new("Quit", true, None);
            let _ = menu.append(&item_open);
            let _ = menu.append(&PredefinedMenuItem::separator());
            let _ = menu.append(&item_find);
            let _ = menu.append(&item_stop_ring);
            let _ = menu.append(&PredefinedMenuItem::separator());
            let _ = menu.append(&item_quit);

            let tray = match TrayIconBuilder::new()
                .with_menu(Box::new(menu))
                .with_tooltip("BLEConnect (RFCOMM v2)")
                .with_icon(render_rgba_icon(24))
                .build()
            {
                Ok(t) => t,
                Err(err) => {
                    tracing::error!("failed to create Windows tray icon: {err}");
                    return;
                }
            };

            let menu_rx = MenuEvent::receiver();
            let mut sub = controller.subscribe();
            let mut first_sync = true;
            let mut last_tooltip = String::new();
            let mut last_connected = false;
            while !*stop_rx.borrow() {
                if first_sync || sub.has_changed().unwrap_or(false) {
                    first_sync = false;
                    let snap = sub.borrow_and_update().clone();
                    let connected = snap.connection_state == ConnectionState::Connected;
                    if connected != last_connected {
                        item_find.set_enabled(connected);
                        item_stop_ring.set_enabled(connected);
                        last_connected = connected;
                    }
                    let tip = match (&snap.peer, snap.peer_battery) {
                        (Some(peer), Some(b)) if b.charging => {
                            format!("BLEConnect ({} · {}% ⚡)", peer.name, b.level)
                        }
                        (Some(peer), Some(b)) => {
                            format!("BLEConnect ({} · {}%)", peer.name, b.level)
                        }
                        (Some(peer), None) => format!("BLEConnect ({})", peer.name),
                        (None, _) => format!("BLEConnect ({})", snap.connection_state.label()),
                    };
                    if tip != last_tooltip {
                        let _ = tray.set_tooltip(Some(&tip));
                        last_tooltip = tip;
                    }
                }
                unsafe {
                    let mut msg: MSG = std::mem::zeroed();
                    while PeekMessageW(&mut msg, std::ptr::null_mut(), 0, 0, PM_REMOVE) != 0 {
                        TranslateMessage(&msg);
                        DispatchMessageW(&msg);
                    }
                }
                while let Ok(ev) = menu_rx.try_recv() {
                    if ev.id == item_open.id() {
                        focus_tx.send_modify(|n| *n = n.wrapping_add(1));
                        let _ = ui_tx.send(TrayCommand::OpenWindow);
                    } else if ev.id == item_find.id() {
                        let ctrl = Arc::clone(&controller);
                        runtime.spawn(async move {
                            if let Err(err) = ctrl.find_phone().await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    } else if ev.id == item_stop_ring.id() {
                        let ctrl = Arc::clone(&controller);
                        runtime.spawn(async move {
                            if let Err(err) = ctrl.stop_find_phone().await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    } else if ev.id == item_quit.id() {
                        let _ = stop_tx.send(true);
                        let _ = ui_tx.send(TrayCommand::Quit);
                        return;
                    }
                }
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
        })
        .ok()
}
