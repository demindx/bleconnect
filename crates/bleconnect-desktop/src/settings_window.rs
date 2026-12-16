//! Material Design 3 desktop window (`egui` / `eframe`).
//!
//! Shares the exact same Material 3 color system, 5-tab information
//! architecture (`Overview`, `Commands`, `Files`, `Devices`, `Settings`), and
//! geometric iconography as the native Kotlin Android app (`BleConnectUi.kt`).
//! Renders `AppSnapshot` from `AppController` and dispatches user actions back
//! to `AppController` on the Tokio runtime; never imports platform crates directly.

use std::path::PathBuf;
use std::sync::Arc;

use bleconnect_core::ports::{
    ConnectionState, FileSource, PortError, TransferDirection, TransferPhase, TransferProgress,
};
use bleconnect_core::presentation::{AppController, AppSnapshot};
use eframe::egui::{self, Frame, Margin, RichText, Rounding, Sense, Stroke};
use tokio::runtime::Handle;
use tokio::sync::{mpsc, watch};

/// Platform-provided file helper injected by the composition root (`main.rs`)
/// so the UI layer stays free of direct `bleconnect_platform` imports.
#[async_trait::async_trait]
pub trait DesktopFileHelper: Send + Sync {
    async fn open_file_source(&self, path: PathBuf) -> Result<Box<dyn FileSource>, PortError>;
    fn expand_download_dir(&self, raw: &str) -> PathBuf;
}

use crate::theme::{
    apply_m3_theme, format_bytes, m3_card, m3_divider, m3_filled_button, m3_icon, m3_icon_badge,
    m3_nav_item, m3_outlined_button, m3_progress_bar, m3_status_pill, m3_switch, m3_tinted_card,
    m3_tonal_button, M3Icon, M3Palette,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum NavTab {
    Overview,
    Commands,
    Files,
    Devices,
    Settings,
}

impl NavTab {
    fn title(self) -> &'static str {
        match self {
            NavTab::Overview => "Overview",
            NavTab::Commands => "Commands",
            NavTab::Files => "Files",
            NavTab::Devices => "Devices",
            NavTab::Settings => "Settings",
        }
    }

    fn subtitle(self) -> &'static str {
        match self {
            NavTab::Overview => "Connection status, quick clipboard, and phone finder",
            NavTab::Commands => "Custom PC shell commands synced to your phone & SmartHome tiles",
            NavTab::Files => "Send files to your phone or monitor active transfers",
            NavTab::Devices => "Manage trusted Bluetooth phones and pair new devices",
            NavTab::Settings => "Synchronization, appearance, and download preferences",
        }
    }

    fn icon(self) -> M3Icon {
        match self {
            NavTab::Overview => M3Icon::Overview,
            NavTab::Commands => M3Icon::Commands,
            NavTab::Files => M3Icon::Files,
            NavTab::Devices => M3Icon::Devices,
            NavTab::Settings => M3Icon::Settings,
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
            tab: NavTab::Overview,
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

    fn trigger_send_clipboard(&mut self) {
        let text = std::mem::take(&mut self.clipboard_draft);
        if text.is_empty() {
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

    fn status_colors(state: ConnectionState, p: &M3Palette) -> (egui::Color32, egui::Color32, egui::Color32) {
        match state {
            ConnectionState::Connected => (p.success_container, p.success, p.on_success_container),
            ConnectionState::Backoff => (p.error_container, p.error, p.on_error_container),
            _ => (p.secondary_container, p.primary, p.on_secondary_container),
        }
    }

    fn render_nav_rail(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            m3_icon_badge(ui, M3Icon::Bluetooth, p.primary_container, p.on_primary_container, 38.0);
            ui.vertical(|ui| {
                ui.spacing_mut().item_spacing.y = 1.0;
                ui.label(RichText::new("BLEConnect").strong().size(16.0).color(p.on_surface));
                ui.label(RichText::new("RFCOMM v2").size(11.5).color(p.on_surface_variant));
            });
        });

        ui.add_space(20.0);

        for tab in [
            NavTab::Overview,
            NavTab::Commands,
            NavTab::Files,
            NavTab::Devices,
            NavTab::Settings,
        ] {
            if m3_nav_item(ui, p, tab.icon(), tab.title(), self.tab == tab).clicked() {
                self.tab = tab;
            }
            ui.add_space(2.0);
        }

        // Pin live connection badge to the bottom of the navigation rail.
        ui.with_layout(egui::Layout::bottom_up(egui::Align::LEFT), |ui| {
            ui.add_space(4.0);
            let (bg, dot, fg) = Self::status_colors(snap.connection_state, p);
            Frame::none()
                .fill(p.surface_container)
                .rounding(Rounding::same(16.0))
                .inner_margin(Margin::same(12.0))
                .show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    m3_status_pill(ui, bg, dot, fg, snap.connection_state.label());
                    ui.add_space(6.0);
                    let peer_line = match (&snap.peer, snap.peer_battery) {
                        (Some(peer), Some(b)) if b.charging => {
                            format!("{} · {}% ⚡", peer.name, b.level)
                        }
                        (Some(peer), Some(b)) => format!("{} · {}%", peer.name, b.level),
                        (Some(peer), None) => peer.name.clone(),
                        (None, _) => "No phone connected".to_string(),
                    };
                    ui.label(
                        RichText::new(peer_line)
                            .size(12.0)
                            .color(p.on_surface_variant),
                    );
                });
        });
    }

    fn render_active_transfer_card(&self, ui: &mut egui::Ui, p: &M3Palette, tx: &TransferProgress) {
        m3_card(ui, p, |ui| {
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
                m3_icon_badge(ui, icon, p.primary_container, p.on_primary_container, 40.0);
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

    fn render_overview(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        let connected = snap.connection_state == ConnectionState::Connected;
        let (pill_bg, pill_dot, pill_fg) = Self::status_colors(snap.connection_state, p);

        // Hero Connection Card
        let (hero_fill, hero_border, badge_bg, badge_fg) = if connected {
            (
                p.surface_container_high,
                p.success.linear_multiply(0.35),
                p.success_container,
                p.on_success_container,
            )
        } else {
            (
                p.surface_container_high,
                p.outline_variant.linear_multiply(0.6),
                p.primary_container,
                p.on_primary_container,
            )
        };

        m3_tinted_card(ui, hero_fill, hero_border, |ui| {
            ui.horizontal(|ui| {
                m3_icon_badge(ui, M3Icon::Bluetooth, badge_bg, badge_fg, 44.0);
                ui.add_space(4.0);
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    let title = snap
                        .peer
                        .as_ref()
                        .map(|peer| peer.name.as_str())
                        .unwrap_or("Waiting for phone");
                    ui.label(RichText::new(title).strong().size(18.0).color(p.on_surface));
                    let subtitle = snap
                        .peer
                        .as_ref()
                        .map(|peer| format!("{} · Bluetooth RFCOMM v2", peer.address))
                        .unwrap_or_else(|| {
                            "Open BLEConnect on your paired Android phone to connect".to_string()
                        });
                    ui.label(RichText::new(subtitle).size(13.0).color(p.on_surface_variant));
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    m3_status_pill(ui, pill_bg, pill_dot, pill_fg, snap.connection_state.label());
                    if let Some(b) = snap.peer_battery {
                        let (b_bg, b_dot, b_fg) = if !b.charging && b.level <= 15 {
                            (p.error_container, p.error, p.on_error_container)
                        } else if b.charging {
                            (p.success_container, p.success, p.on_success_container)
                        } else {
                            (p.secondary_container, p.primary, p.on_secondary_container)
                        };
                        let label = if b.charging {
                            format!("{}% ⚡", b.level)
                        } else {
                            format!("{}%", b.level)
                        };
                        m3_status_pill(ui, b_bg, b_dot, b_fg, &label);
                    }
                });
            });

            ui.add_space(14.0);
            ui.horizontal(|ui| {
                if m3_filled_button(ui, p, "Find phone", connected).clicked() {
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        if let Err(err) = ctrl.find_phone().await {
                            ctrl.set_error(Some(err.to_string()));
                        } else {
                            ctrl.set_status(Some("Find phone ring sent".into()));
                        }
                    });
                }
                if m3_tonal_button(ui, p, "Stop ring", connected).clicked() {
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        if let Err(err) = ctrl.stop_find_phone().await {
                            ctrl.set_error(Some(err.to_string()));
                        }
                    });
                }
                if m3_outlined_button(ui, p, "Send file", connected).clicked() {
                    self.tab = NavTab::Files;
                }
            });
        });

        if let Some(ref tx) = snap.active_transfer {
            ui.add_space(12.0);
            self.render_active_transfer_card(ui, p, tx);
        }

        // Quick Clipboard Card
        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            let mut clip_enabled = snap.settings.clipboard_enabled;
            ui.horizontal(|ui| {
                m3_icon_badge(
                    ui,
                    M3Icon::Clipboard,
                    p.secondary_container,
                    p.on_secondary_container,
                    40.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new("Clipboard sync").strong().size(16.0));
                    ui.label(
                        RichText::new(if clip_enabled {
                            "Automatic sync is on · push text manually below"
                        } else {
                            "Automatic sync is paused"
                        })
                        .size(12.5)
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

            ui.add_space(12.0);
            ui.horizontal(|ui| {
                let edit = ui.add(
                    egui::TextEdit::singleline(&mut self.clipboard_draft)
                        .hint_text("Type or paste text to send to phone...")
                        .margin(Margin::symmetric(12.0, 10.0))
                        .desired_width((ui.available_width() - 96.0).max(120.0)),
                );
                let enter_pressed = edit.lost_focus()
                    && ui.input(|i| i.key_pressed(egui::Key::Enter))
                    && connected
                    && !self.clipboard_draft.is_empty();
                let clicked = m3_filled_button(
                    ui,
                    p,
                    "Send",
                    connected && !self.clipboard_draft.is_empty(),
                )
                .clicked();
                if enter_pressed || clicked {
                    self.trigger_send_clipboard();
                }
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
                    40.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new("Add custom command").strong().size(16.0));
                    ui.label(
                        RichText::new(
                            "Commands are stored strictly on this PC; only names & IDs sync to your phone",
                        )
                        .size(12.5)
                        .color(p.on_surface_variant),
                    );
                });
            });

            ui.add_space(12.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.cmd_name_draft)
                        .hint_text("Name (e.g. Lock screen)")
                        .margin(Margin::symmetric(12.0, 10.0))
                        .desired_width(180.0),
                );
                ui.add(
                    egui::TextEdit::singleline(&mut self.cmd_shell_draft)
                        .hint_text("Shell command (e.g. systemctl poweroff)")
                        .margin(Margin::symmetric(12.0, 10.0))
                        .desired_width((ui.available_width() - 96.0).max(140.0)),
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
                    40.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new("Send file to phone").strong().size(16.0));
                    ui.label(
                        RichText::new("Choose a file or drag and drop one onto this window")
                            .size(12.5)
                            .color(p.on_surface_variant),
                    );
                });
            });

            ui.add_space(12.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.file_path_draft)
                        .hint_text("/path/to/file")
                        .margin(Margin::symmetric(12.0, 10.0))
                        .desired_width((ui.available_width() - 196.0).max(120.0)),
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
                    m3_icon(ui, M3Icon::FolderOpen, 20.0, p.on_surface_variant);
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
                    ui.horizontal(|ui| {
                        let (icon, dir_text) = match item.direction {
                            TransferDirection::Send => (M3Icon::Upload, "Sent"),
                            TransferDirection::Receive => (M3Icon::Download, "Received"),
                        };
                        m3_icon_badge(
                            ui,
                            icon,
                            p.surface_container_high,
                            p.primary,
                            34.0,
                        );
                        ui.vertical(|ui| {
                            ui.spacing_mut().item_spacing.y = 1.0;
                            ui.label(RichText::new(&item.name).strong().size(13.5));
                            ui.label(
                                RichText::new(format!(
                                    "{dir_text} · {}",
                                    format_bytes(item.total_bytes)
                                ))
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
                                    "Completed",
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
            }
        });
    }

    fn render_devices(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        let active_addr = snap.peer.as_ref().map(|peer| peer.address.as_str());

        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                m3_icon_badge(
                    ui,
                    M3Icon::Devices,
                    p.primary_container,
                    p.on_primary_container,
                    40.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new("Trusted devices").strong().size(16.0));
                    ui.label(
                        RichText::new("Only trusted Bluetooth phones can connect over RFCOMM")
                            .size(12.5)
                            .color(p.on_surface_variant),
                    );
                });
            });

            ui.add_space(12.0);
            if snap.trusted_devices.is_empty() {
                ui.label(
                    RichText::new("No trusted devices yet. Scan below or run `bleconnect pair`.")
                        .size(13.0)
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
                            ui.label(RichText::new(&peer.name).strong().size(14.5));
                            ui.label(
                                RichText::new(&peer.address)
                                    .size(12.0)
                                    .color(p.on_surface_variant),
                            );
                        });
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if m3_outlined_button(ui, p, "Forget", true).clicked() {
                                let addr = peer.address.clone();
                                let ctrl = Arc::clone(&self.controller);
                                self.runtime.spawn(async move {
                                    if let Err(err) = ctrl.forget_device(&addr).await {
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
                        });
                    });
                }
            }
        });

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                m3_icon_badge(
                    ui,
                    M3Icon::Refresh,
                    p.secondary_container,
                    p.on_secondary_container,
                    40.0,
                );
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(RichText::new("Discover nearby devices").strong().size(16.0));
                    ui.label(
                        RichText::new("Scan for Bluetooth devices in pairing mode")
                            .size(12.5)
                            .color(p.on_surface_variant),
                    );
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let label = if snap.discovering { "Scanning..." } else { "Scan" };
                    if m3_tonal_button(ui, p, label, !snap.discovering).clicked() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            let _ = ctrl.discover_devices(6.0).await;
                        });
                    }
                });
            });

            if !snap.discovered_devices.is_empty() {
                ui.add_space(12.0);
                for (idx, dev) in snap.discovered_devices.iter().enumerate() {
                    if idx > 0 {
                        ui.add_space(6.0);
                        m3_divider(ui, p);
                        ui.add_space(6.0);
                    }
                    ui.horizontal(|ui| {
                        ui.vertical(|ui| {
                            ui.spacing_mut().item_spacing.y = 1.0;
                            ui.label(RichText::new(&dev.name).strong().size(14.0));
                            ui.label(
                                RichText::new(&dev.address)
                                    .size(12.0)
                                    .color(p.on_surface_variant),
                            );
                        });
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if m3_filled_button(ui, p, "Pair & Trust", true).clicked() {
                                let addr = dev.address.clone();
                                let ctrl = Arc::clone(&self.controller);
                                self.runtime.spawn(async move {
                                    if let Err(err) = ctrl.pair_device(&addr).await {
                                        ctrl.set_error(Some(err.to_string()));
                                    }
                                });
                            }
                        });
                    });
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
                        RichText::new("Material Design 3 tonal palette matching Android")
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
                    .size(12.5)
                    .color(p.on_surface_variant),
            );
            ui.add_space(10.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.download_dir_draft)
                        .margin(Margin::symmetric(12.0, 10.0))
                        .desired_width((ui.available_width() - 96.0).max(120.0)),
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
                    40.0,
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
                        .size(12.5)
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
                    .size(12.5)
                    .color(p.on_surface_variant),
            );
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.adb_tcp_draft)
                        .hint_text("192.168.1.50:5555")
                        .margin(Margin::symmetric(12.0, 10.0))
                        .desired_width((ui.available_width() - 148.0).max(120.0)),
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
        bg: egui::Color32,
        fg: egui::Color32,
        text: &str,
        is_error: bool,
    ) {
        Frame::none()
            .fill(bg)
            .rounding(Rounding::same(14.0))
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
            self.tab = NavTab::Files;
            self.controller
                .set_status(Some(format!("Selected file: {}", first.display())));
        }

        let snap = self.controller.snapshot();
        if self.applied_dark_theme != Some(snap.dark_theme) {
            self.cached_palette = Some(apply_m3_theme(ctx, snap.dark_theme));
            self.applied_dark_theme = Some(snap.dark_theme);
        }
        let palette = self.cached_palette.unwrap();

        egui::SidePanel::left("m3_nav_rail")
            .resizable(false)
            .exact_width(196.0)
            .frame(
                Frame::none()
                    .fill(palette.surface_container_low)
                    .stroke(Stroke::new(
                        1.0_f32,
                        palette.outline_variant.linear_multiply(0.5),
                    ))
                    .inner_margin(Margin::same(14.0)),
            )
            .show(ctx, |ui| {
                self.render_nav_rail(ui, &palette, &snap);
            });

        egui::CentralPanel::default()
            .frame(
                Frame::none()
                    .fill(palette.surface)
                    .inner_margin(Margin::symmetric(24.0, 20.0)),
            )
            .show(ctx, |ui| {
                // Consistent M3 Page Header
                ui.label(
                    RichText::new(self.tab.title())
                        .strong()
                        .size(24.0)
                        .color(palette.on_surface),
                );
                ui.label(
                    RichText::new(self.tab.subtitle())
                        .size(13.0)
                        .color(palette.on_surface_variant),
                );
                ui.add_space(14.0);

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

                egui::ScrollArea::vertical().show(ui, |ui| match self.tab {
                    NavTab::Overview => self.render_overview(ui, &palette, &snap),
                    NavTab::Commands => self.render_commands(ui, &palette, &snap),
                    NavTab::Files => self.render_files(ui, &palette, &snap),
                    NavTab::Devices => self.render_devices(ui, &palette, &snap),
                    NavTab::Settings => self.render_settings(ui, &palette, &snap),
                });
            });
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        // Unmap the Wayland surface while it is still guaranteed live (before
        // `winit` drops `Window` on `run_native` return).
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
                    // User cancelled an installed dialog; do not spawn the fallback dialog.
                    return None;
                }
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => continue,
                Err(_) => return None,
            }
        }
        None
    }
}

/// Open the Material 3 `egui` window on the caller thread, reusing `eframe`'s
/// thread-local `winit::EventLoop` across open/close cycles.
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
            .with_inner_size([760.0, 540.0])
            .with_min_inner_size([620.0, 440.0])
            .with_title("BLEConnect"),
        run_and_return: true,
        ..Default::default()
    };

    let result = eframe::run_native(
        "BLEConnect",
        options,
        Box::new(move |cc| {
            // Event-driven repaint watcher: wakes egui immediately on state,
            // focus, or shutdown changes without 250ms idle polling.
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
