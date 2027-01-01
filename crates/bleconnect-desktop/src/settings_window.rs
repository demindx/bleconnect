//! Liquid Glass + Bento Hub desktop window (`egui` / `eframe`).
//!
//! Uses a floating top glass navigation bar (`Home`, `Files`, `Commands`,
//! `Settings`), a right-aligned live device status pill with a floating
//! Device Popover (trusted devices + nearby Bluetooth scan/pair), and a
//! 2-column Bento Hub overview matching the native Kotlin Android app.
//! Renders `AppSnapshot` from `AppController` and dispatches user actions back
//! to `AppController` on the Tokio runtime; never imports platform crates directly.

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Instant;

use bleconnect_core::ports::{
    ConnectionState, FileSource, PortError, TransferDirection, TransferPhase, TransferProgress,
};
use bleconnect_core::presentation::{AppController, AppSnapshot};
use eframe::egui::{
    self, pos2, vec2, Align2, Color32, Frame, Margin, Mesh, Order, Rect, RichText, Rounding, Sense,
    Shape, Stroke,
};
use tokio::runtime::Handle;
use tokio::sync::{mpsc, watch};

use crate::theme::{
    apply_m3_theme, bento_tile, format_bytes, glass_device_pill, glass_tab_pill, m3_card,
    m3_divider, m3_filled_button, m3_icon, m3_icon_badge, m3_outlined_button, m3_progress_bar,
    m3_status_pill, m3_switch, m3_tinted_card, m3_tonal_button, paint_glass_backdrop, M3Icon,
    M3Palette,
};

/// Platform-provided file helper injected by the composition root (`main.rs`)
/// so the UI layer stays free of direct `bleconnect_platform` imports.
#[async_trait::async_trait]
pub trait DesktopFileHelper: Send + Sync {
    async fn open_file_source(&self, path: PathBuf) -> Result<Box<dyn FileSource>, PortError>;
    fn expand_download_dir(&self, raw: &str) -> PathBuf;
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum NavTab {
    Home,
    Files,
    Commands,
    Settings,
}

impl NavTab {
    fn index(self) -> usize {
        match self {
            NavTab::Home => 0,
            NavTab::Files => 1,
            NavTab::Commands => 2,
            NavTab::Settings => 3,
        }
    }

    fn title(self) -> &'static str {
        match self {
            NavTab::Home => "Home",
            NavTab::Files => "Files",
            NavTab::Commands => "Commands",
            NavTab::Settings => "Settings",
        }
    }
}

pub struct BleConnectWindow {
    controller: Arc<AppController>,
    runtime: Handle,
    stop_rx: watch::Receiver<bool>,
    focus_rx: watch::Receiver<u64>,
    fs_helper: Arc<dyn DesktopFileHelper>,
    tab: NavTab,
    tab_anim_start: Option<Instant>,
    tab_anim_dir: f32,
    device_popover_open: bool,
    download_dir_draft: String,
    clipboard_draft: String,
    file_path_draft: String,
    adb_tcp_draft: String,
    cmd_name_draft: String,
    cmd_shell_draft: String,
    picking_file: bool,
    file_pick_tx: mpsc::UnboundedSender<Option<String>>,
    file_pick_rx: mpsc::UnboundedReceiver<Option<String>>,
    applied_dark_theme: Option<bool>,
    cached_palette: Option<M3Palette>,
    #[cfg(target_os = "linux")]
    wl_display: Arc<std::sync::atomic::AtomicPtr<std::ffi::c_void>>,
    #[cfg(target_os = "linux")]
    wl_surface: Arc<std::sync::atomic::AtomicPtr<std::ffi::c_void>>,
}

impl BleConnectWindow {
    pub fn new(
        controller: Arc<AppController>,
        runtime: Handle,
        stop_rx: watch::Receiver<bool>,
        mut focus_rx: watch::Receiver<u64>,
        fs_helper: Arc<dyn DesktopFileHelper>,
        #[cfg(target_os = "linux")] wl_display: Arc<std::sync::atomic::AtomicPtr<std::ffi::c_void>>,
        #[cfg(target_os = "linux")] wl_surface: Arc<std::sync::atomic::AtomicPtr<std::ffi::c_void>>,
    ) -> Self {
        let _ = focus_rx.borrow_and_update();
        let download_dir_draft = controller.snapshot().settings.download_dir;
        let (file_pick_tx, file_pick_rx) = mpsc::unbounded_channel();
        Self {
            controller,
            runtime,
            stop_rx,
            focus_rx,
            fs_helper,
            tab: NavTab::Home,
            tab_anim_start: None,
            tab_anim_dir: 1.0,
            device_popover_open: false,
            download_dir_draft,
            clipboard_draft: String::new(),
            file_path_draft: String::new(),
            adb_tcp_draft: String::new(),
            cmd_name_draft: String::new(),
            cmd_shell_draft: String::new(),
            picking_file: false,
            file_pick_tx,
            file_pick_rx,
            applied_dark_theme: None,
            cached_palette: None,
            #[cfg(target_os = "linux")]
            wl_display,
            #[cfg(target_os = "linux")]
            wl_surface,
        }
    }

    fn switch_tab(&mut self, next: NavTab) {
        if self.tab != next {
            self.tab_anim_dir = if next.index() > self.tab.index() {
                1.0
            } else {
                -1.0
            };
            self.tab_anim_start = Some(Instant::now());
            self.tab = next;
        }
        self.device_popover_open = false;
    }

    fn trigger_send_clipboard(&mut self) {
        let text = std::mem::take(&mut self.clipboard_draft);
        if text.trim().is_empty() {
            return;
        }
        let ctrl = Arc::clone(&self.controller);
        self.runtime.spawn(async move {
            if let Err(err) = ctrl.send_clipboard_text(&text).await {
                ctrl.set_error(Some(err.to_string()));
            } else {
                ctrl.set_status(Some("Clipboard sent to phone".into()));
            }
        });
    }

    fn trigger_send_file(&self, path: PathBuf) {
        let ctrl = Arc::clone(&self.controller);
        let fs = Arc::clone(&self.fs_helper);
        self.runtime.spawn(async move {
            match fs.open_file_source(path).await {
                Ok(source) => {
                    if let Err(err) = ctrl.send_file(source.as_ref()).await {
                        ctrl.set_error(Some(err.to_string()));
                    } else {
                        ctrl.set_status(Some("File sent successfully".into()));
                    }
                }
                Err(err) => ctrl.set_error(Some(err.to_string())),
            }
        });
    }

    fn status_colors(state: ConnectionState, p: &M3Palette) -> (Color32, Color32, Color32) {
        match state {
            ConnectionState::Connected => (p.success_container, p.success, p.on_success_container),
            ConnectionState::Backoff => (p.error_container, p.error, p.on_error_container),
            _ => (p.glass_fill_strong, p.primary, p.on_surface),
        }
    }

    fn render_top_glass_bar(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        let bg_slot = ui.painter().add(Shape::Noop);
        let inner = Frame::none()
            .inner_margin(Margin::symmetric(14.0, 9.0))
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal(|ui| {
                    // Left: Brand
                    m3_icon_badge(
                        ui,
                        M3Icon::Bluetooth,
                        p.primary_container,
                        p.on_primary_container,
                        34.0,
                    );
                    ui.label(
                        RichText::new("BLEConnect")
                            .strong()
                            .size(16.0)
                            .color(p.on_surface),
                    );

                    ui.add_space(16.0);

                    // Center-left: 4-tab segmented pill bar
                    let seg_bg = if p.dark {
                        Color32::from_rgba_unmultiplied(10, 14, 22, 165)
                    } else {
                        Color32::from_rgba_unmultiplied(226, 233, 248, 175)
                    };
                    Frame::none()
                        .fill(seg_bg)
                        .stroke(Stroke::new(1.0_f32, p.glass_border))
                        .rounding(Rounding::same(20.0))
                        .inner_margin(Margin::same(3.0))
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.spacing_mut().item_spacing.x = 4.0;
                                for tab in [
                                    NavTab::Home,
                                    NavTab::Files,
                                    NavTab::Commands,
                                    NavTab::Settings,
                                ] {
                                    if glass_tab_pill(ui, p, tab.title(), self.tab == tab).clicked()
                                    {
                                        self.switch_tab(tab);
                                    }
                                }
                            });
                        });

                    // Right: Live Device Pill (opens Device Popover)
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        let (bg, dot, fg) = Self::status_colors(snap.connection_state, p);
                        let border = if snap.connection_state == ConnectionState::Connected {
                            p.glass_tint_green_border
                        } else {
                            p.glass_border_strong
                        };
                        let label = match (&snap.peer, snap.peer_battery) {
                            (Some(peer), Some(b)) if b.charging => {
                                format!("{} · {}%+", peer.name, b.level)
                            }
                            (Some(peer), Some(b)) => format!("{} · {}%", peer.name, b.level),
                            (Some(peer), None) => peer.name.clone(),
                            (None, _) => snap.connection_state.label().to_string(),
                        };
                        if glass_device_pill(ui, bg, border, dot, fg, &label).clicked() {
                            self.device_popover_open = !self.device_popover_open;
                        }
                    });
                });
            });
        let rect = inner.response.rect;
        let mut shapes = Vec::with_capacity(5);
        let shadow_color = if p.dark {
            Color32::from_rgba_unmultiplied(0, 0, 0, 82)
        } else {
            Color32::from_rgba_unmultiplied(22, 38, 72, 26)
        };
        shapes.push(Shape::rect_filled(
            rect.translate(vec2(0.0, 5.0)).expand(1.5),
            Rounding::same(29.5),
            shadow_color,
        ));
        shapes.push(Shape::rect_filled(rect, Rounding::same(28.0), p.glass_fill));
        let sheen_top = if p.dark {
            Color32::from_rgba_unmultiplied(255, 255, 255, 26)
        } else {
            Color32::from_rgba_unmultiplied(255, 255, 255, 130)
        };
        let sheen_rect = Rect::from_min_size(
            pos2(rect.left() + 14.0, rect.top() + 1.0),
            vec2((rect.width() - 28.0).max(0.0), rect.height() * 0.45),
        );
        let mut mesh = Mesh::default();
        mesh.colored_vertex(sheen_rect.left_top(), sheen_top);
        mesh.colored_vertex(sheen_rect.right_top(), sheen_top.linear_multiply(0.6));
        mesh.colored_vertex(sheen_rect.right_bottom(), Color32::TRANSPARENT);
        mesh.colored_vertex(sheen_rect.left_bottom(), Color32::TRANSPARENT);
        mesh.add_triangle(0, 1, 2);
        mesh.add_triangle(0, 2, 3);
        shapes.push(Shape::mesh(mesh));
        shapes.push(Shape::rect_stroke(
            rect,
            Rounding::same(28.0),
            Stroke::new(1.0_f32, p.glass_border),
        ));
        let highlight = if p.dark {
            Color32::from_rgba_unmultiplied(255, 255, 255, 86)
        } else {
            Color32::from_rgba_unmultiplied(255, 255, 255, 220)
        };
        shapes.push(Shape::line_segment(
            [
                pos2(rect.left() + 26.0, rect.top() + 1.0),
                pos2(rect.right() - 26.0, rect.top() + 1.0),
            ],
            Stroke::new(1.0_f32, highlight),
        ));
        ui.painter().set(bg_slot, Shape::Vec(shapes));
    }

    fn render_device_popover(&mut self, ctx: &egui::Context, p: &M3Palette, snap: &AppSnapshot) {
        if !self.device_popover_open {
            return;
        }
        let active_addr = snap.peer.as_ref().map(|peer| peer.address.as_str());

        egui::Area::new(egui::Id::new("bento_device_popover"))
            .order(Order::Foreground)
            .anchor(Align2::RIGHT_TOP, egui::vec2(-22.0, 82.0))
            .show(ctx, |ui| {
                Frame::none()
                    .fill(if p.dark {
                        Color32::from_rgba_unmultiplied(20, 25, 36, 246)
                    } else {
                        Color32::from_rgba_unmultiplied(252, 253, 255, 248)
                    })
                    .stroke(Stroke::new(1.0_f32, p.glass_border_strong))
                    .rounding(Rounding::same(22.0))
                    .inner_margin(Margin::same(18.0))
                    .show(ui, |ui| {
                        ui.set_width(360.0);

                        ui.horizontal(|ui| {
                            m3_icon_badge(
                                ui,
                                M3Icon::Devices,
                                p.primary_container,
                                p.on_primary_container,
                                34.0,
                            );
                            ui.vertical(|ui| {
                                ui.spacing_mut().item_spacing.y = 1.0;
                                ui.label(
                                    RichText::new("Bluetooth Devices")
                                        .strong()
                                        .size(15.0)
                                        .color(p.on_surface),
                                );
                                ui.label(
                                    RichText::new("Trusted RFCOMM phones & pairing")
                                        .size(11.5)
                                        .color(p.on_surface_variant),
                                );
                            });
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    let (rect, resp) = ui.allocate_exact_size(
                                        egui::vec2(26.0, 26.0),
                                        Sense::click(),
                                    );
                                    if resp.hovered() {
                                        ui.painter().circle_filled(
                                            rect.center(),
                                            13.0,
                                            p.glass_fill_strong,
                                        );
                                    }
                                    crate::theme::paint_icon(
                                        ui.painter(),
                                        egui::Rect::from_center_size(
                                            rect.center(),
                                            egui::vec2(14.0, 14.0),
                                        ),
                                        M3Icon::Close,
                                        p.on_surface_variant,
                                    );
                                    if resp.clicked() {
                                        self.device_popover_open = false;
                                    }
                                },
                            );
                        });

                        ui.add_space(12.0);
                        m3_divider(ui, p);
                        ui.add_space(10.0);

                        ui.label(
                            RichText::new("Trusted devices")
                                .strong()
                                .size(13.0)
                                .color(p.on_surface_variant),
                        );
                        ui.add_space(6.0);

                        if snap.trusted_devices.is_empty() {
                            ui.label(
                                RichText::new("No trusted phones yet. Scan below to pair.")
                                    .size(12.5)
                                    .color(p.on_surface_variant),
                            );
                        } else {
                            for (idx, peer) in snap.trusted_devices.iter().enumerate() {
                                if idx > 0 {
                                    ui.add_space(6.0);
                                    m3_divider(ui, p);
                                    ui.add_space(6.0);
                                }
                                let is_active = active_addr
                                    .map(|a| a.eq_ignore_ascii_case(&peer.address))
                                    .unwrap_or(false)
                                    && snap.connection_state == ConnectionState::Connected;
                                ui.horizontal(|ui| {
                                    ui.vertical(|ui| {
                                        ui.spacing_mut().item_spacing.y = 1.0;
                                        ui.label(RichText::new(&peer.name).strong().size(13.5));
                                        ui.label(
                                            RichText::new(&peer.address)
                                                .size(11.5)
                                                .color(p.on_surface_variant),
                                        );
                                    });
                                    ui.with_layout(
                                        egui::Layout::right_to_left(egui::Align::Center),
                                        |ui| {
                                            if m3_outlined_button(ui, p, "Forget", true).clicked() {
                                                let addr = peer.address.clone();
                                                let ctrl = Arc::clone(&self.controller);
                                                self.runtime.spawn(async move {
                                                    if let Err(err) = ctrl.forget_device(&addr).await
                                                    {
                                                        ctrl.set_error(Some(err.to_string()));
                                                    }
                                                });
                                            }
                                            if is_active {
                                                m3_status_pill(
                                                    ui,
                                                    p.success_container,
                                                    p.success,
                                                    p.on_success_container,
                                                    "Connected",
                                                );
                                            }
                                        },
                                    );
                                });
                            }
                        }

                        ui.add_space(12.0);
                        m3_divider(ui, p);
                        ui.add_space(10.0);

                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new("Nearby devices")
                                    .strong()
                                    .size(13.0)
                                    .color(p.on_surface_variant),
                            );
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    let label =
                                        if snap.discovering { "Scanning..." } else { "Scan" };
                                    if m3_tonal_button(ui, p, label, !snap.discovering).clicked() {
                                        let ctrl = Arc::clone(&self.controller);
                                        self.runtime.spawn(async move {
                                            let _ = ctrl.discover_devices(6.0).await;
                                        });
                                    }
                                },
                            );
                        });

                        if !snap.discovered_devices.is_empty() {
                            ui.add_space(8.0);
                            egui::ScrollArea::vertical()
                                .max_height(180.0)
                                .show(ui, |ui| {
                                    for (idx, dev) in snap.discovered_devices.iter().enumerate() {
                                        if idx > 0 {
                                            ui.add_space(6.0);
                                            m3_divider(ui, p);
                                            ui.add_space(6.0);
                                        }
                                        ui.horizontal(|ui| {
                                            ui.vertical(|ui| {
                                                ui.spacing_mut().item_spacing.y = 1.0;
                                                ui.label(
                                                    RichText::new(&dev.name).strong().size(13.0),
                                                );
                                                ui.label(
                                                    RichText::new(&dev.address)
                                                        .size(11.0)
                                                        .color(p.on_surface_variant),
                                                );
                                            });
                                            ui.with_layout(
                                                egui::Layout::right_to_left(egui::Align::Center),
                                                |ui| {
                                                    if m3_filled_button(ui, p, "Pair", true)
                                                        .clicked()
                                                    {
                                                        let addr = dev.address.clone();
                                                        let ctrl = Arc::clone(&self.controller);
                                                        self.runtime.spawn(async move {
                                                            if let Err(err) =
                                                                ctrl.pair_device(&addr).await
                                                            {
                                                                ctrl.set_error(Some(
                                                                    err.to_string(),
                                                                ));
                                                            }
                                                        });
                                                    }
                                                },
                                            );
                                        });
                                    }
                                });
                        }
                    });
            });
    }

    fn render_active_transfer_card(&self, ui: &mut egui::Ui, p: &M3Palette, tx: &TransferProgress) {
        m3_tinted_card(ui, p.glass_tint_blue, p.glass_tint_blue_border, p.dark, |ui| {
            let (dir_label, icon) = match tx.direction {
                TransferDirection::Send => ("Sending file", M3Icon::Upload),
                TransferDirection::Receive => ("Receiving file", M3Icon::Download),
            };
            let pct = if tx.total_bytes > 0 {
                (tx.bytes_transferred as f32) / (tx.total_bytes as f32)
            } else {
                0.0
            };

            ui.horizontal(|ui| {
                m3_icon_badge(ui, icon, p.primary_container, p.on_primary_container, 38.0);
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new(&tx.name).strong().size(15.0));
                    ui.label(
                        RichText::new(format!(
                            "{dir_label} · {} / {} ({:.0}%)",
                            format_bytes(tx.bytes_transferred),
                            format_bytes(tx.total_bytes),
                            pct * 100.0
                        ))
                        .size(12.5)
                        .color(p.on_surface_variant),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_outlined_button(ui, p, "Cancel", true).clicked() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            ctrl.cancel_transfer().await;
                        });
                    }
                });
            });
            ui.add_space(10.0);
            m3_progress_bar(ui, p, pct);
        });
    }

    fn render_home_bento(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        let connected = snap.connection_state == ConnectionState::Connected;

        // Top Bento Row: Clipboard Sync (left) + 2x2 Quick Action Tiles (right)
        ui.columns(2, |cols| {
            // Left Column: Clipboard Sync Card
            cols[0].vertical(|ui| {
                m3_card(ui, p, |ui| {
                    let mut clip_enabled = snap.settings.clipboard_enabled;
                    ui.horizontal(|ui| {
                        m3_icon_badge(
                            ui,
                            M3Icon::Clipboard,
                            p.primary_container,
                            p.on_primary_container,
                            38.0,
                        );
                        ui.vertical(|ui| {
                            ui.spacing_mut().item_spacing.y = 1.0;
                            ui.label(RichText::new("Clipboard sync").strong().size(16.0));
                            ui.label(
                                RichText::new(if clip_enabled {
                                    "Seamless bidirectional sync active"
                                } else {
                                    "Automatic sync is paused"
                                })
                                .size(12.0)
                                .color(p.on_surface_variant),
                            );
                        });
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if m3_switch(ui, p, &mut clip_enabled).changed() {
                                let ctrl = Arc::clone(&self.controller);
                                self.runtime.spawn(async move {
                                    if let Err(err) = ctrl.toggle_clipboard(clip_enabled).await {
                                        ctrl.set_error(Some(err.to_string()));
                                    }
                                });
                            }
                        });
                    });

                    ui.add_space(14.0);
                    let edit = ui.add(
                        egui::TextEdit::multiline(&mut self.clipboard_draft)
                            .hint_text("Type or paste text to push to your phone...")
                            .desired_rows(3)
                            .margin(Margin::symmetric(12.0, 10.0))
                            .desired_width(ui.available_width()),
                    );
                    let has_text = !self.clipboard_draft.trim().is_empty();
                    let ctrl_enter = edit.has_focus()
                        && ui.input(|i| i.modifiers.command && i.key_pressed(egui::Key::Enter))
                        && connected
                        && has_text;

                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        if m3_filled_button(ui, p, "Send to phone", connected && has_text).clicked()
                            || ctrl_enter
                        {
                            self.trigger_send_clipboard();
                        }
                        if !connected {
                            ui.label(
                                RichText::new("Connect phone to send")
                                    .size(12.0)
                                    .color(p.on_surface_variant),
                            );
                        }
                    });
                });
            });

            // Right Column: 2x2 Bento Quick Tiles
            cols[1].vertical(|ui| {
                ui.columns(2, |tile_cols| {
                    // Tile 1: Find phone
                    if bento_tile(
                        &mut tile_cols[0],
                        p,
                        p.glass_tint_blue,
                        p.glass_tint_blue_border,
                        M3Icon::Bell,
                        p.primary,
                        "Find phone",
                        if connected {
                            "Ring built-in speaker"
                        } else {
                            "Phone offline"
                        },
                        connected,
                    )
                    .clicked()
                    {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl.find_phone().await {
                                ctrl.set_error(Some(err.to_string()));
                            } else {
                                ctrl.set_status(Some("Find phone ring sent".into()));
                            }
                        });
                    }

                    // Tile 2: Stop ring
                    if bento_tile(
                        &mut tile_cols[1],
                        p,
                        p.glass_fill,
                        p.glass_border,
                        M3Icon::Close,
                        p.on_surface_variant,
                        "Stop ring",
                        "Silence phone alert",
                        connected,
                    )
                    .clicked()
                    {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl.stop_find_phone().await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }
                });

                ui.add_space(10.0);

                ui.columns(2, |tile_cols| {
                    // Tile 3: Send file
                    if bento_tile(
                        &mut tile_cols[0],
                        p,
                        p.glass_fill,
                        p.glass_border,
                        M3Icon::Upload,
                        p.primary,
                        "Send file",
                        "Drop or pick a file",
                        true,
                    )
                    .clicked()
                    {
                        self.switch_tab(NavTab::Files);
                    }

                    // Tile 4: Notifications toggle
                    let notif_on = snap.settings.notifications_enabled;
                    let (n_fill, n_border, n_fg) = if notif_on {
                        (p.glass_tint_green, p.glass_tint_green_border, p.success)
                    } else {
                        (p.glass_fill, p.glass_border, p.on_surface_variant)
                    };
                    if bento_tile(
                        &mut tile_cols[1],
                        p,
                        n_fill,
                        n_border,
                        M3Icon::Bell,
                        n_fg,
                        "Notifications",
                        if notif_on {
                            "Mirroring On · tap to pause"
                        } else {
                            "Paused · tap to enable"
                        },
                        true,
                    )
                    .clicked()
                    {
                        let ctrl = Arc::clone(&self.controller);
                        let next = !notif_on;
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl.toggle_notifications(next).await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }
                });
            });
        });

        if let Some(ref tx) = snap.active_transfer {
            ui.add_space(12.0);
            self.render_active_transfer_card(ui, p, tx);
        }

        // Bottom Bento Card: Recent Activity / Transfers
        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                ui.label(RichText::new("Recent transfers").strong().size(15.5));
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_outlined_button(ui, p, "Open Files", true).clicked() {
                        self.switch_tab(NavTab::Files);
                    }
                });
            });
            ui.add_space(8.0);
            if snap.recent_transfers.is_empty() {
                ui.horizontal(|ui| {
                    m3_icon(ui, M3Icon::FolderOpen, 18.0, p.on_surface_variant);
                    ui.label(
                        RichText::new(
                            "No transfers yet. Drop a file anywhere onto this window to send it.",
                        )
                        .size(13.0)
                        .color(p.on_surface_variant),
                    );
                });
            } else {
                for (idx, item) in snap.recent_transfers.iter().take(4).enumerate() {
                    if idx > 0 {
                        ui.add_space(6.0);
                        m3_divider(ui, p);
                        ui.add_space(6.0);
                    }
                    self.render_transfer_row(ui, p, item);
                }
            }
        });
    }

    fn render_transfer_row(&self, ui: &mut egui::Ui, p: &M3Palette, item: &TransferProgress) {
        ui.horizontal(|ui| {
            let (icon, dir_text) = match item.direction {
                TransferDirection::Send => (M3Icon::Upload, "Sent"),
                TransferDirection::Receive => (M3Icon::Download, "Received"),
            };
            m3_icon_badge(ui, icon, p.glass_fill_strong, p.primary, 32.0);
            ui.vertical(|ui| {
                ui.spacing_mut().item_spacing.y = 1.0;
                ui.label(RichText::new(&item.name).strong().size(13.5));
                ui.label(
                    RichText::new(format!("{dir_text} · {}", format_bytes(item.total_bytes)))
                        .size(12.0)
                        .color(p.on_surface_variant),
                );
            });
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let (bg, dot, fg, label) = match item.phase {
                    TransferPhase::Completed => (
                        p.success_container,
                        p.success,
                        p.on_success_container,
                        "Done",
                    ),
                    TransferPhase::Failed => {
                        (p.error_container, p.error, p.on_error_container, "Failed")
                    }
                    TransferPhase::Cancelled => (
                        p.secondary_container,
                        p.outline,
                        p.on_secondary_container,
                        "Canceled",
                    ),
                    _ => (
                        p.primary_container,
                        p.primary,
                        p.on_primary_container,
                        "Active",
                    ),
                };
                m3_status_pill(ui, bg, dot, fg, label);
            });
        });
    }

    fn render_commands(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                m3_icon_badge(
                    ui,
                    M3Icon::Commands,
                    p.primary_container,
                    p.on_primary_container,
                    38.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new("Add custom PC command").strong().size(16.0));
                    ui.label(
                        RichText::new(
                            "Commands stay strictly on this PC; only names & IDs sync to your phone & Quick Settings tiles",
                        )
                        .size(12.0)
                        .color(p.on_surface_variant),
                    );
                });
            });

            ui.add_space(12.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.cmd_name_draft)
                        .hint_text("Name (e.g. Lock screen)")
                        .margin(Margin::symmetric(12.0, 9.0))
                        .desired_width(190.0),
                );
                ui.add(
                    egui::TextEdit::singleline(&mut self.cmd_shell_draft)
                        .hint_text("Shell command (e.g. systemctl poweroff)")
                        .margin(Margin::symmetric(12.0, 9.0))
                        .desired_width((ui.available_width() - 96.0).max(160.0)),
                );
                let can_add = !self.cmd_name_draft.trim().is_empty()
                    && !self.cmd_shell_draft.trim().is_empty();
                if m3_filled_button(ui, p, "Add", can_add).clicked() {
                    let name = std::mem::take(&mut self.cmd_name_draft);
                    let shell = std::mem::take(&mut self.cmd_shell_draft);
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        if let Err(err) = ctrl.add_command(name, shell).await {
                            ctrl.set_error(Some(err.to_string()));
                        }
                    });
                }
            });
        });

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                ui.label(RichText::new("Configured commands").strong().size(16.0));
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_outlined_button(ui, p, "Reset defaults", true).clicked() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl.reset_default_commands().await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }
                });
            });

            ui.add_space(10.0);
            if snap.settings.commands.is_empty() {
                ui.label(
                    RichText::new("No commands configured. Add one above or click Reset defaults.")
                        .size(13.0)
                        .color(p.on_surface_variant),
                );
            } else {
                for (idx, cmd) in snap.settings.commands.iter().enumerate() {
                    if idx > 0 {
                        ui.add_space(6.0);
                        m3_divider(ui, p);
                        ui.add_space(6.0);
                    }
                    ui.horizontal(|ui| {
                        ui.vertical(|ui| {
                            ui.spacing_mut().item_spacing.y = 1.0;
                            ui.label(RichText::new(&cmd.name).strong().size(14.5));
                            ui.label(
                                RichText::new(&cmd.command)
                                    .monospace()
                                    .size(12.0)
                                    .color(p.on_surface_variant),
                            );
                        });
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if m3_outlined_button(ui, p, "Delete", true).clicked() {
                                let id = cmd.id.clone();
                                let ctrl = Arc::clone(&self.controller);
                                self.runtime.spawn(async move {
                                    if let Err(err) = ctrl.remove_command(&id).await {
                                        ctrl.set_error(Some(err.to_string()));
                                    }
                                });
                            }
                            if m3_tonal_button(ui, p, "Test", true).clicked() {
                                let id = cmd.id.clone();
                                let ctrl = Arc::clone(&self.controller);
                                self.runtime.spawn(async move {
                                    let _ = ctrl.run_command_by_id(&id, false).await;
                                });
                            }
                        });
                    });
                }
            }
        });
    }

    fn render_files(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        let connected = snap.connection_state == ConnectionState::Connected;

        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                m3_icon_badge(
                    ui,
                    M3Icon::Upload,
                    p.primary_container,
                    p.on_primary_container,
                    38.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new("Send file to phone").strong().size(16.0));
                    ui.label(
                        RichText::new("Choose a file or drag and drop one anywhere onto this window")
                            .size(12.0)
                            .color(p.on_surface_variant),
                    );
                });
            });

            ui.add_space(12.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.file_path_draft)
                        .hint_text("/path/to/file")
                        .margin(Margin::symmetric(12.0, 9.0))
                        .desired_width((ui.available_width() - 196.0).max(160.0)),
                );
                let browse_label = if self.picking_file { "Opening..." } else { "Browse" };
                if m3_outlined_button(ui, p, browse_label, !self.picking_file).clicked() {
                    self.picking_file = true;
                    let tx = self.file_pick_tx.clone();
                    let egui_ctx = ui.ctx().clone();
                    self.runtime.spawn_blocking(move || {
                        let picked = pick_file_dialog();
                        let _ = tx.send(picked);
                        egui_ctx.request_repaint();
                    });
                }
                if m3_filled_button(
                    ui,
                    p,
                    "Send",
                    connected && !self.file_path_draft.trim().is_empty(),
                )
                .clicked()
                {
                    let path = PathBuf::from(self.file_path_draft.trim());
                    self.trigger_send_file(path);
                }
            });

            ui.add_space(10.0);
            ui.horizontal(|ui| {
                if m3_tonal_button(ui, p, "Open Downloads folder", true).clicked() {
                    let dir = self.fs_helper.expand_download_dir(&snap.settings.download_dir);
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn_blocking(move || {
                        if let Err(err) = std::fs::create_dir_all(&dir) {
                            ctrl.set_error(Some(format!("Could not create download folder: {err}")));
                            return;
                        }
                        if let Err(err) = open_folder_in_file_manager(&dir) {
                            ctrl.set_error(Some(format!("Could not open folder: {err}")));
                        }
                    });
                }
                ui.label(
                    RichText::new(&snap.settings.download_dir)
                        .size(12.0)
                        .color(p.on_surface_variant),
                );
            });
        });

        if let Some(ref tx) = snap.active_transfer {
            ui.add_space(12.0);
            self.render_active_transfer_card(ui, p, tx);
        }

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.label(RichText::new("Recent transfers").strong().size(16.0));
            ui.add_space(8.0);
            if snap.recent_transfers.is_empty() {
                ui.horizontal(|ui| {
                    m3_icon(ui, M3Icon::FolderOpen, 18.0, p.on_surface_variant);
                    ui.label(
                        RichText::new("No transfers yet in this session.")
                            .size(13.0)
                            .color(p.on_surface_variant),
                    );
                });
            } else {
                for (idx, item) in snap.recent_transfers.iter().enumerate() {
                    if idx > 0 {
                        ui.add_space(6.0);
                        m3_divider(ui, p);
                        ui.add_space(6.0);
                    }
                    self.render_transfer_row(ui, p, item);
                }
            }
        });
    }

    fn render_settings(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        m3_card(ui, p, |ui| {
            ui.label(RichText::new("General").strong().size(16.0));
            ui.add_space(10.0);

            let mut clip_enabled = snap.settings.clipboard_enabled;
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 1.0;
                    ui.label(RichText::new("Clipboard synchronization").strong().size(14.0));
                    ui.label(
                        RichText::new("Sync copied text bidirectionally over RFCOMM")
                            .size(12.0)
                            .color(p.on_surface_variant),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut clip_enabled).changed() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl.toggle_clipboard(clip_enabled).await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }
                });
            });

            ui.add_space(8.0);
            m3_divider(ui, p);
            ui.add_space(8.0);

            let mut notif_enabled = snap.settings.notifications_enabled;
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 1.0;
                    ui.label(RichText::new("Phone notifications").strong().size(14.0));
                    ui.label(
                        RichText::new("Show forwarded Android notifications on this PC")
                            .size(12.0)
                            .color(p.on_surface_variant),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut notif_enabled).changed() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl.toggle_notifications(notif_enabled).await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }
                });
            });

            ui.add_space(8.0);
            m3_divider(ui, p);
            ui.add_space(8.0);

            let mut skip_running = snap.settings.skip_running_app_notifications;
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 1.0;
                    ui.label(
                        RichText::new("Skip apps already running on PC")
                            .strong()
                            .size(14.0),
                    );
                    ui.label(
                        RichText::new(
                            "Avoid duplicate alerts for Telegram, Discord, Slack, etc. when open on PC",
                        )
                        .size(12.0)
                        .color(p.on_surface_variant),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut skip_running).changed() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl
                                .toggle_skip_running_app_notifications(skip_running)
                                .await
                            {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }
                });
            });

            ui.add_space(8.0);
            m3_divider(ui, p);
            ui.add_space(8.0);

            let mut autostart = snap.settings.autostart;
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 1.0;
                    ui.label(RichText::new("Start automatically on login").strong().size(14.0));
                    ui.label(
                        RichText::new("Launch BLEConnect tray service with your desktop session")
                            .size(12.0)
                            .color(p.on_surface_variant),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut autostart).changed() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            if let Err(err) = ctrl.set_autostart(autostart).await {
                                ctrl.set_error(Some(err.to_string()));
                            }
                        });
                    }
                });
            });

            ui.add_space(8.0);
            m3_divider(ui, p);
            ui.add_space(8.0);

            let mut dark = snap.dark_theme;
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 1.0;
                    ui.label(RichText::new("Dark theme").strong().size(14.0));
                    ui.label(
                        RichText::new("Liquid Glass dark palette matching Android")
                            .size(12.0)
                            .color(p.on_surface_variant),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut dark).changed() {
                        self.controller.toggle_theme();
                    }
                });
            });
        });

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.label(RichText::new("Storage").strong().size(16.0));
            ui.label(
                RichText::new("Files received from your phone are saved here")
                    .size(12.0)
                    .color(p.on_surface_variant),
            );
            ui.add_space(10.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.download_dir_draft)
                        .margin(Margin::symmetric(12.0, 9.0))
                        .desired_width((ui.available_width() - 96.0).max(160.0)),
                );
                let trimmed_dir = self.download_dir_draft.trim();
                let can_save_dir =
                    !trimmed_dir.is_empty() && trimmed_dir != snap.settings.download_dir;
                if m3_filled_button(ui, p, "Save", can_save_dir).clicked() {
                    let dir = trimmed_dir.to_string();
                    self.download_dir_draft = dir.clone();
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        if let Err(err) = ctrl.set_download_dir(dir).await {
                            ctrl.set_error(Some(err.to_string()));
                        } else {
                            ctrl.set_status(Some("Download folder saved".into()));
                        }
                    });
                }
            });
        });

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                m3_icon_badge(
                    ui,
                    M3Icon::Clipboard,
                    p.primary_container,
                    p.on_primary_container,
                    38.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(
                        RichText::new("Seamless Android clipboard setup")
                            .strong()
                            .size(16.0),
                    );
                    ui.label(
                        RichText::new(
                            "Grant READ_LOGS & Overlay once via built-in Rust ADB (no external adb needed)",
                        )
                        .size(12.0)
                        .color(p.on_surface_variant),
                    );
                });
            });

            ui.add_space(12.0);
            ui.horizontal(|ui| {
                let usb_label = if snap.adb_setup_busy {
                    "Granting..."
                } else {
                    "Grant via USB (1-click)"
                };
                if m3_filled_button(ui, p, usb_label, !snap.adb_setup_busy).clicked() {
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        let _ = ctrl.grant_seamless_clipboard_usb().await;
                    });
                }
                ui.label(
                    RichText::new("Plug in phone with USB debugging enabled")
                        .size(12.0)
                        .color(p.on_surface_variant),
                );
            });

            ui.add_space(10.0);
            m3_divider(ui, p);
            ui.add_space(10.0);

            ui.label(
                RichText::new("Or grant over Wi-Fi / ADB TCP (IP:PORT):")
                    .size(12.0)
                    .color(p.on_surface_variant),
            );
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.adb_tcp_draft)
                        .hint_text("192.168.1.50:5555")
                        .margin(Margin::symmetric(12.0, 9.0))
                        .desired_width((ui.available_width() - 148.0).max(160.0)),
                );
                if m3_tonal_button(
                    ui,
                    p,
                    "Grant via Wi-Fi",
                    !snap.adb_setup_busy && !self.adb_tcp_draft.trim().is_empty(),
                )
                .clicked()
                {
                    let addr = self.adb_tcp_draft.trim().to_string();
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        let _ = ctrl.grant_seamless_clipboard_tcp(&addr).await;
                    });
                }
            });
        });
    }

    fn render_banner(
        &self,
        ui: &mut egui::Ui,
        bg: Color32,
        fg: Color32,
        text: &str,
        is_error: bool,
    ) {
        Frame::none()
            .fill(bg)
            .rounding(Rounding::same(16.0))
            .inner_margin(Margin::symmetric(14.0, 10.0))
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let (rect, resp) =
                        ui.allocate_exact_size(egui::vec2(24.0, 24.0), Sense::click());
                    if resp.hovered() {
                        ui.painter().circle_filled(
                            rect.center(),
                            12.0,
                            fg.linear_multiply(0.14),
                        );
                    }
                    crate::theme::paint_icon(
                        ui.painter(),
                        egui::Rect::from_center_size(rect.center(), egui::vec2(14.0, 14.0)),
                        M3Icon::Close,
                        fg,
                    );
                    if resp.clicked() {
                        if is_error {
                            self.controller.set_error(None);
                        } else {
                            self.controller.set_status(None);
                        }
                    }
                    ui.with_layout(egui::Layout::left_to_right(egui::Align::Center), |ui| {
                        ui.add(
                            egui::Label::new(RichText::new(text).color(fg).strong().size(13.0))
                                .wrap(),
                        );
                    });
                });
            });
    }
}

impl eframe::App for BleConnectWindow {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        if *self.stop_rx.borrow() {
            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            return;
        }
        if self.focus_rx.has_changed().unwrap_or(false) {
            let _ = self.focus_rx.borrow_and_update();
            ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(false));
            ctx.send_viewport_cmd(egui::ViewportCommand::Visible(true));
            ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
        }
        while let Ok(picked) = self.file_pick_rx.try_recv() {
            self.picking_file = false;
            if let Some(path) = picked {
                self.file_path_draft = path;
            }
        }

        // Handle drag-and-drop files onto the window.
        let dropped: Vec<PathBuf> = ctx.input(|i| {
            i.raw
                .dropped_files
                .iter()
                .filter_map(|f| f.path.clone())
                .collect()
        });
        if let Some(first) = dropped.into_iter().next() {
            self.file_path_draft = first.display().to_string();
            self.switch_tab(NavTab::Files);
            self.controller
                .set_status(Some(format!("Selected file: {}", first.display())));
        }

        let snap = self.controller.snapshot();
        if self.applied_dark_theme != Some(snap.dark_theme) {
            self.cached_palette = Some(apply_m3_theme(ctx, snap.dark_theme));
            self.applied_dark_theme = Some(snap.dark_theme);
        }
        let palette = self.cached_palette.unwrap();

        egui::CentralPanel::default()
            .frame(Frame::none().inner_margin(Margin::symmetric(22.0, 18.0)))
            .show(ctx, |ui| {
                // Paint full-window Liquid Glass gradient + ambient glow backdrop
                let full_rect = ctx.screen_rect();
                paint_glass_backdrop(ui.painter(), full_rect, &palette);

                self.render_top_glass_bar(ui, &palette, &snap);
                ui.add_space(16.0);

                if let Some(ref err) = snap.last_error {
                    self.render_banner(
                        ui,
                        palette.error_container,
                        palette.on_error_container,
                        err,
                        true,
                    );
                    ui.add_space(12.0);
                } else if let Some(ref status) = snap.last_status {
                    self.render_banner(
                        ui,
                        palette.primary_container,
                        palette.on_primary_container,
                        status,
                        false,
                    );
                    ui.add_space(12.0);
                }

                // Carousel slide + fade transition between tabs (240ms cubic ease-out)
                let (slide_x, opacity) = if let Some(start) = self.tab_anim_start {
                    let t = (start.elapsed().as_secs_f32() / 0.24).clamp(0.0, 1.0);
                    if t < 1.0 {
                        ctx.request_repaint();
                        let ease = 1.0 - (1.0 - t).powi(3);
                        (self.tab_anim_dir * (1.0 - ease) * 96.0, 0.2 + 0.8 * ease)
                    } else {
                        self.tab_anim_start = None;
                        (0.0, 1.0)
                    }
                } else {
                    (0.0, 1.0)
                };

                let clip_rect = ui.available_rect_before_wrap();
                let shifted_rect = clip_rect.translate(vec2(slide_x, 0.0));
                let mut child_ui = ui.child_ui(shifted_rect, *ui.layout(), None);
                child_ui.set_clip_rect(clip_rect);
                child_ui.set_opacity(opacity);
                egui::ScrollArea::vertical().show(&mut child_ui, |ui| match self.tab {
                    NavTab::Home => self.render_home_bento(ui, &palette, &snap),
                    NavTab::Files => self.render_files(ui, &palette, &snap),
                    NavTab::Commands => self.render_commands(ui, &palette, &snap),
                    NavTab::Settings => self.render_settings(ui, &palette, &snap),
                });
            });

        self.render_device_popover(ctx, &palette, &snap);
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        #[cfg(target_os = "linux")]
        {
            let display_ptr = self.wl_display.load(std::sync::atomic::Ordering::SeqCst);
            let surface_ptr = self
                .wl_surface
                .swap(std::ptr::null_mut(), std::sync::atomic::Ordering::SeqCst);
            if !display_ptr.is_null() && !surface_ptr.is_null() {
                unmap_wayland_surface(display_ptr, surface_ptr);
            }
        }
    }
}

fn open_folder_in_file_manager(dir: &std::path::Path) -> std::io::Result<()> {
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer").arg(dir).spawn()?;
        Ok(())
    }
    #[cfg(not(target_os = "windows"))]
    {
        std::process::Command::new("xdg-open").arg(dir).spawn()?;
        Ok(())
    }
}

fn pick_file_dialog() -> Option<String> {
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        let script = "Add-Type -AssemblyName System.Windows.Forms; $f = New-Object System.Windows.Forms.OpenFileDialog; if ($f.ShowDialog() -eq 'OK') { Write-Output $f.FileName }";
        if let Ok(out) = std::process::Command::new("powershell")
            .args(["-NoProfile", "-STA", "-Command", script])
            .creation_flags(CREATE_NO_WINDOW)
            .output()
        {
            if out.status.success() {
                let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
                if !s.is_empty() {
                    return Some(s);
                }
            }
        }
        None
    }
    #[cfg(not(target_os = "windows"))]
    {
        for (cmd, args) in [
            ("zenity", vec!["--file-selection"]),
            ("kdialog", vec!["--getopenfilename"]),
        ] {
            match std::process::Command::new(cmd).args(args).output() {
                Ok(out) => {
                    if out.status.success() {
                        let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
                        if !s.is_empty() {
                            return Some(s);
                        }
                    }
                    return None;
                }
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => continue,
                Err(_) => return None,
            }
        }
        None
    }
}

/// Open the Liquid Glass Bento `egui` window on the caller thread, reusing
/// `eframe`'s thread-local `winit::EventLoop` across open/close cycles.
///
/// Pattern: Single-Thread Reused EventLoop + Wayland `on_exit` Unmap
/// Where: crates/bleconnect-desktop/src/settings_window.rs
/// Why: `winit` 0.30 forbids creating more than one `EventLoop` per process
///      (`EventLoop can't be recreated`), so spawning a new thread per window
///      open fails on the second open. Reusing `eframe`'s thread-local
///      `EventLoop` on the main thread allows unlimited open/close cycles;
///      unmapping `wl_surface` inside `App::on_exit` (while guaranteed live)
///      and flushing `wl_display_roundtrip` after `run_native` ensures Wayland
///      compositors (e.g. Niri) remove the window immediately on `Win+Q`.
/// Rejected alternative: spawning a fresh OS thread per open (hits winit's
///      process-wide `EventLoop` single-creation guard on reopen).
pub fn run_settings_window(
    controller: Arc<AppController>,
    runtime: Handle,
    stop_rx: watch::Receiver<bool>,
    focus_rx: watch::Receiver<u64>,
    fs_helper: Arc<dyn DesktopFileHelper>,
) -> eframe::Result<()> {
    #[cfg(target_os = "linux")]
    let wl_display = Arc::new(std::sync::atomic::AtomicPtr::<std::ffi::c_void>::new(
        std::ptr::null_mut(),
    ));
    #[cfg(target_os = "linux")]
    let wl_surface = Arc::new(std::sync::atomic::AtomicPtr::<std::ffi::c_void>::new(
        std::ptr::null_mut(),
    ));
    #[cfg(target_os = "linux")]
    let wl_display_capture = Arc::clone(&wl_display);
    #[cfg(target_os = "linux")]
    let wl_surface_capture = Arc::clone(&wl_surface);

    let (repaint_stop_tx, mut repaint_stop_rx) = watch::channel(false);
    let ctrl_watch = Arc::clone(&controller);
    let rt_watch = runtime.clone();
    let mut stop_watch = stop_rx.clone();
    let mut focus_watch = focus_rx.clone();

    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([920.0, 640.0])
            .with_min_inner_size([720.0, 500.0])
            .with_title("BLEConnect"),
        run_and_return: true,
        ..Default::default()
    };

    let result = eframe::run_native(
        "BLEConnect",
        options,
        Box::new(move |cc| {
            let egui_ctx = cc.egui_ctx.clone();
            let mut snap_sub = ctrl_watch.subscribe();
            rt_watch.spawn(async move {
                loop {
                    tokio::select! {
                        res = snap_sub.changed() => {
                            if res.is_err() { break; }
                            egui_ctx.request_repaint();
                        }
                        res = focus_watch.changed() => {
                            if res.is_err() { break; }
                            egui_ctx.request_repaint();
                        }
                        res = stop_watch.changed() => {
                            if res.is_err() { break; }
                            egui_ctx.request_repaint();
                        }
                        res = repaint_stop_rx.changed() => {
                            if res.is_err() || *repaint_stop_rx.borrow() { break; }
                        }
                    }
                }
            });

            #[cfg(target_os = "linux")]
            {
                use raw_window_handle::{
                    HasDisplayHandle, HasWindowHandle, RawDisplayHandle, RawWindowHandle,
                };
                if let Ok(handle) = cc.display_handle() {
                    if let RawDisplayHandle::Wayland(wl) = handle.as_raw() {
                        wl_display_capture
                            .store(wl.display.as_ptr(), std::sync::atomic::Ordering::SeqCst);
                    }
                }
                if let Ok(handle) = cc.window_handle() {
                    if let RawWindowHandle::Wayland(wl) = handle.as_raw() {
                        wl_surface_capture
                            .store(wl.surface.as_ptr(), std::sync::atomic::Ordering::SeqCst);
                    }
                }
            }
            Ok(Box::new(BleConnectWindow::new(
                controller,
                runtime,
                stop_rx,
                focus_rx,
                fs_helper,
                #[cfg(target_os = "linux")]
                wl_display_capture,
                #[cfg(target_os = "linux")]
                wl_surface_capture,
            )))
        }),
    );

    let _ = repaint_stop_tx.send(true);

    #[cfg(target_os = "linux")]
    if result.is_ok() {
        let display_ptr = wl_display.load(std::sync::atomic::Ordering::SeqCst);
        if !display_ptr.is_null() {
            flush_wayland_display(display_ptr);
        }
    }

    result
}

#[cfg(target_os = "linux")]
fn unmap_wayland_surface(display: *mut std::ffi::c_void, surface: *mut std::ffi::c_void) {
    #[link(name = "wayland-client")]
    extern "C" {
        fn wl_proxy_marshal(p: *mut std::ffi::c_void, opcode: u32, ...);
        fn wl_display_roundtrip(display: *mut std::ffi::c_void) -> std::ffi::c_int;
    }
    const WL_SURFACE_ATTACH: u32 = 1;
    const WL_SURFACE_COMMIT: u32 = 6;
    // SAFETY: Called inside `eframe::App::on_exit` while `surface` and
    // `display` are still live. Attaching a NULL buffer + committing unmaps
    // the `xdg_toplevel` per xdg-shell §4.2 so compositors (e.g. Niri) remove
    // the window immediately.
    unsafe {
        wl_proxy_marshal(
            surface,
            WL_SURFACE_ATTACH,
            std::ptr::null_mut::<std::ffi::c_void>(),
            0i32,
            0i32,
        );
        wl_proxy_marshal(surface, WL_SURFACE_COMMIT);
        let _ = wl_display_roundtrip(display);
    }
}

#[cfg(target_os = "linux")]
fn flush_wayland_display(display: *mut std::ffi::c_void) {
    #[link(name = "wayland-client")]
    extern "C" {
        fn wl_display_roundtrip(display: *mut std::ffi::c_void) -> std::ffi::c_int;
    }
    // SAFETY: `display` belongs to the live thread-local winit Wayland EventLoop.
    unsafe {
        let _ = wl_display_roundtrip(display);
    }
}
