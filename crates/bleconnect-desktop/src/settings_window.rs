//! Material Design 3 desktop window (`egui` / `eframe`).
//!
//! Renders `AppSnapshot` from `AppController` and dispatches user actions back
//! to `AppController` on the Tokio runtime; never imports BlueZ directly.

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use bleconnect_core::ports::{ConnectionState, TransferDirection};
use bleconnect_core::presentation::{AppController, AppSnapshot};
use bleconnect_linux::filesystem::{LocalFileSinkFactory, LocalFileSource};
use eframe::egui::{self, Frame, Margin, RichText, Rounding, Stroke};
use tokio::runtime::Handle;

use crate::theme::{
    apply_m3_theme, m3_card, m3_filled_button, m3_outlined_button, m3_status_chip, m3_switch,
    m3_tonal_button, M3Palette,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum NavTab {
    Overview,
    Files,
    Devices,
    Settings,
}

pub struct BleConnectWindow {
    controller: Arc<AppController>,
    runtime: Handle,
    tab: NavTab,
    download_dir_draft: String,
    clipboard_draft: String,
    file_path_draft: String,
}

impl BleConnectWindow {
    pub fn new(controller: Arc<AppController>, runtime: Handle) -> Self {
        let download_dir_draft = controller.snapshot().settings.download_dir;
        Self {
            controller,
            runtime,
            tab: NavTab::Overview,
            download_dir_draft,
            clipboard_draft: String::new(),
            file_path_draft: String::new(),
        }
    }

    fn render_nav_rail(&mut self, ui: &mut egui::Ui, p: &M3Palette) {
        ui.add_space(8.0);
        ui.label(RichText::new("BLEConnect").strong().size(16.0).color(p.primary));
        ui.label(RichText::new("RFCOMM").size(11.0).color(p.on_surface_variant));
        ui.add_space(16.0);

        for (tab, label) in [
            (NavTab::Overview, "Overview"),
            (NavTab::Files, "Files"),
            (NavTab::Devices, "Devices"),
            (NavTab::Settings, "Settings"),
        ] {
            let selected = self.tab == tab;
            let fill = if selected {
                p.secondary_container
            } else {
                egui::Color32::TRANSPARENT
            };
            let fg = if selected {
                p.on_secondary_container
            } else {
                p.on_surface_variant
            };
            let btn = egui::Button::new(RichText::new(label).color(fg).strong())
                .fill(fill)
                .stroke(Stroke::NONE)
                .rounding(Rounding::same(20.0))
                .min_size(egui::vec2(132.0, 36.0));
            if ui.add(btn).clicked() {
                self.tab = tab;
            }
        }
    }

    fn render_overview(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        let connected = snap.connection_state == ConnectionState::Connected;

        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                ui.label(RichText::new("Connection").strong().size(18.0));
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let (bg, fg) = match snap.connection_state {
                        ConnectionState::Connected => {
                            (p.success_container, p.on_success_container)
                        }
                        ConnectionState::Backoff => (p.error_container, p.on_error_container),
                        _ => (p.secondary_container, p.on_secondary_container),
                    };
                    m3_status_chip(ui, bg, fg, snap.connection_state.label());
                });
            });
            ui.add_space(6.0);
            if let Some(ref peer) = snap.peer {
                ui.label(
                    RichText::new(format!("{} ({})", peer.name, peer.address))
                        .color(p.on_surface_variant),
                );
            } else {
                ui.label(
                    RichText::new("Waiting for your paired Android phone to connect over RFCOMM.")
                        .color(p.on_surface_variant),
                );
            }
            ui.add_space(10.0);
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
                        let _ = ctrl.stop_find_phone().await;
                    });
                }
            });
        });

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.label(RichText::new("Quick clipboard").strong().size(16.0));
            ui.label(
                RichText::new("Local clipboard syncs automatically when enabled. You can also push text manually:")
                    .size(12.5)
                    .color(p.on_surface_variant),
            );
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.clipboard_draft)
                        .hint_text("Type or paste text to send to phone...")
                        .desired_width(ui.available_width() - 96.0),
                );
                if m3_filled_button(
                    ui,
                    p,
                    "Send",
                    connected && !self.clipboard_draft.is_empty(),
                )
                .clicked()
                {
                    let text = std::mem::take(&mut self.clipboard_draft);
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        if let Err(err) = ctrl.send_clipboard_text(&text).await {
                            ctrl.set_error(Some(err.to_string()));
                        } else {
                            ctrl.set_status(Some("Clipboard sent to phone".into()));
                        }
                    });
                }
            });
        });
    }

    fn render_files(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        let connected = snap.connection_state == ConnectionState::Connected;

        m3_card(ui, p, |ui| {
            ui.label(RichText::new("Send file to phone").strong().size(18.0));
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.file_path_draft)
                        .hint_text("/path/to/file")
                        .desired_width(ui.available_width() - 190.0),
                );
                if m3_outlined_button(ui, p, "Browse", true).clicked() {
                    if let Some(picked) = pick_file_dialog() {
                        self.file_path_draft = picked;
                    }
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
                    let ctrl = Arc::clone(&self.controller);
                    self.runtime.spawn(async move {
                        match LocalFileSource::open(path).await {
                            Ok(source) => {
                                if let Err(err) = ctrl.send_file(&source).await {
                                    ctrl.set_error(Some(err.to_string()));
                                } else {
                                    ctrl.set_status(Some("File sent successfully".into()));
                                }
                            }
                            Err(err) => ctrl.set_error(Some(err.to_string())),
                        }
                    });
                }
            });
            ui.add_space(6.0);
            if m3_tonal_button(ui, p, "Open Downloads folder", true).clicked() {
                let dir = LocalFileSinkFactory::expand_tilde(&snap.settings.download_dir);
                let _ = std::fs::create_dir_all(&dir);
                let _ = std::process::Command::new("xdg-open").arg(dir).spawn();
            }
        });

        if let Some(ref tx) = snap.active_transfer {
            ui.add_space(12.0);
            m3_card(ui, p, |ui| {
                let dir_label = match tx.direction {
                    TransferDirection::Send => "Sending",
                    TransferDirection::Receive => "Receiving",
                };
                ui.horizontal(|ui| {
                    ui.label(RichText::new(format!("{dir_label}: {}", tx.name)).strong());
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if m3_outlined_button(ui, p, "Cancel", true).clicked() {
                            let ctrl = Arc::clone(&self.controller);
                            self.runtime.spawn(async move {
                                ctrl.cancel_transfer().await;
                            });
                        }
                    });
                });
                let pct = if tx.total_bytes > 0 {
                    (tx.bytes_transferred as f32) / (tx.total_bytes as f32)
                } else {
                    0.0
                };
                ui.add(egui::ProgressBar::new(pct).show_percentage());
                ui.label(
                    RichText::new(format!(
                        "{} / {} bytes",
                        tx.bytes_transferred, tx.total_bytes
                    ))
                    .size(12.0)
                    .color(p.on_surface_variant),
                );
            });
        }

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.label(RichText::new("Recent transfers").strong().size(16.0));
            if snap.recent_transfers.is_empty() {
                ui.label(
                    RichText::new("No transfers yet in this session.").color(p.on_surface_variant),
                );
            } else {
                for item in &snap.recent_transfers {
                    ui.horizontal(|ui| {
                        let arrow = match item.direction {
                            TransferDirection::Send => "↑",
                            TransferDirection::Receive => "↓",
                        };
                        ui.label(format!("{arrow} {}", item.name));
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            ui.label(
                                RichText::new(format!("{:?}", item.phase))
                                    .color(p.on_surface_variant)
                                    .size(12.0),
                            );
                        });
                    });
                }
            }
        });
    }

    fn render_devices(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        m3_card(ui, p, |ui| {
            ui.label(RichText::new("Trusted devices").strong().size(18.0));
            ui.add_space(6.0);
            if snap.trusted_devices.is_empty() {
                ui.label(
                    RichText::new("No trusted devices yet. Scan below or use `bleconnect pair`.")
                        .color(p.on_surface_variant),
                );
            } else {
                for peer in &snap.trusted_devices {
                    ui.horizontal(|ui| {
                        ui.label(format!("{} ({})", peer.name, peer.address));
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if m3_outlined_button(ui, p, "Forget", true).clicked() {
                                let addr = peer.address.clone();
                                let ctrl = Arc::clone(&self.controller);
                                self.runtime.spawn(async move {
                                    let _ = ctrl.forget_device(&addr).await;
                                });
                            }
                        });
                    });
                }
            }
        });

        ui.add_space(12.0);
        m3_card(ui, p, |ui| {
            ui.horizontal(|ui| {
                ui.label(RichText::new("Discover nearby Bluetooth devices").strong().size(16.0));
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
            ui.add_space(6.0);
            for dev in &snap.discovered_devices {
                ui.horizontal(|ui| {
                    ui.label(format!("{} ({})", dev.name, dev.address));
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
        });
    }

    fn render_settings(&mut self, ui: &mut egui::Ui, p: &M3Palette, snap: &AppSnapshot) {
        m3_card(ui, p, |ui| {
            ui.label(RichText::new("Preferences").strong().size(18.0));
            ui.add_space(8.0);

            let mut clip_enabled = snap.settings.clipboard_enabled;
            ui.horizontal(|ui| {
                ui.label("Clipboard synchronization");
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut clip_enabled).changed() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            let _ = ctrl.toggle_clipboard(clip_enabled).await;
                        });
                    }
                });
            });

            let mut autostart = snap.settings.autostart;
            ui.horizontal(|ui| {
                ui.label("Start automatically on login");
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut autostart).changed() {
                        let ctrl = Arc::clone(&self.controller);
                        self.runtime.spawn(async move {
                            let _ = ctrl.set_autostart(autostart).await;
                        });
                    }
                });
            });

            let mut dark = snap.dark_theme;
            ui.horizontal(|ui| {
                ui.label("Dark theme (Material 3)");
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if m3_switch(ui, p, &mut dark).changed() {
                        self.controller.toggle_theme();
                    }
                });
            });

            ui.add_space(10.0);
            ui.label(RichText::new("Download folder").strong());
            ui.horizontal(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.download_dir_draft)
                        .desired_width(ui.available_width() - 96.0),
                );
                if m3_filled_button(ui, p, "Save", true).clicked() {
                    let dir = self.download_dir_draft.clone();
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
    }
}

impl eframe::App for BleConnectWindow {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        ctx.request_repaint_after(Duration::from_millis(250));
        let snap = self.controller.snapshot();
        let palette = apply_m3_theme(ctx, snap.dark_theme);

        egui::SidePanel::left("m3_nav_rail")
            .resizable(false)
            .exact_width(164.0)
            .frame(
                Frame::none()
                    .fill(palette.surface_container_low)
                    .stroke(Stroke::new(1.0_f32, palette.outline_variant))
                    .inner_margin(Margin::same(12.0)),
            )
            .show(ctx, |ui| {
                self.render_nav_rail(ui, &palette);
            });

        egui::CentralPanel::default()
            .frame(
                Frame::none()
                    .fill(palette.surface)
                    .inner_margin(Margin::same(20.0)),
            )
            .show(ctx, |ui| {
                if let Some(ref err) = snap.last_error {
                    Frame::none()
                        .fill(palette.error_container)
                        .rounding(Rounding::same(12.0))
                        .inner_margin(Margin::symmetric(12.0, 8.0))
                        .show(ui, |ui| {
                            ui.set_min_width(ui.available_width());
                            ui.label(RichText::new(err).color(palette.on_error_container));
                        });
                    ui.add_space(10.0);
                } else if let Some(ref status) = snap.last_status {
                    Frame::none()
                        .fill(palette.primary_container)
                        .rounding(Rounding::same(12.0))
                        .inner_margin(Margin::symmetric(12.0, 8.0))
                        .show(ui, |ui| {
                            ui.set_min_width(ui.available_width());
                            ui.label(RichText::new(status).color(palette.on_primary_container));
                        });
                    ui.add_space(10.0);
                }

                egui::ScrollArea::vertical().show(ui, |ui| match self.tab {
                    NavTab::Overview => self.render_overview(ui, &palette, &snap),
                    NavTab::Files => self.render_files(ui, &palette, &snap),
                    NavTab::Devices => self.render_devices(ui, &palette, &snap),
                    NavTab::Settings => self.render_settings(ui, &palette, &snap),
                });
            });
    }
}

fn pick_file_dialog() -> Option<String> {
    for (cmd, args) in [
        ("zenity", vec!["--file-selection"]),
        ("kdialog", vec!["--getopenfilename"]),
    ] {
        if let Ok(out) = std::process::Command::new(cmd).args(args).output() {
            if out.status.success() {
                let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
                if !s.is_empty() {
                    return Some(s);
                }
            }
        }
    }
    None
}

pub fn run_settings_window(controller: Arc<AppController>, runtime: Handle) -> eframe::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([680.0, 480.0])
            .with_min_inner_size([560.0, 400.0])
            .with_title("BLEConnect"),
        ..Default::default()
    };
    eframe::run_native(
        "BLEConnect",
        options,
        Box::new(move |_cc| Ok(Box::new(BleConnectWindow::new(controller, runtime)))),
    )
}
