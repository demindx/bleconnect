//! Unified Material Design 3 theme tokens, vector icons, and reusable widgets
//! for pure-Rust `egui` (matching `BleConnectTheme.kt` on Android).

use eframe::egui::{self, pos2, vec2, Color32, Frame, Margin, Pos2, Rect, Rounding, Sense, Stroke, Vec2};

#[derive(Debug, Clone, Copy)]
pub struct M3Palette {
    pub surface: Color32,
    pub surface_container_low: Color32,
    pub surface_container: Color32,
    pub surface_container_high: Color32,
    pub surface_container_highest: Color32,
    pub primary: Color32,
    pub on_primary: Color32,
    pub primary_container: Color32,
    pub on_primary_container: Color32,
    pub secondary_container: Color32,
    pub on_secondary_container: Color32,
    pub on_surface: Color32,
    pub on_surface_variant: Color32,
    pub outline: Color32,
    pub outline_variant: Color32,
    pub error: Color32,
    pub error_container: Color32,
    pub on_error_container: Color32,
    pub success: Color32,
    pub success_container: Color32,
    pub on_success_container: Color32,
}

impl M3Palette {
    pub fn dark() -> Self {
        Self {
            surface: Color32::from_rgb(17, 19, 24),
            surface_container_low: Color32::from_rgb(25, 28, 32),
            surface_container: Color32::from_rgb(29, 32, 36),
            surface_container_high: Color32::from_rgb(40, 42, 47),
            surface_container_highest: Color32::from_rgb(51, 53, 58),
            primary: Color32::from_rgb(170, 199, 255),
            on_primary: Color32::from_rgb(10, 48, 95),
            primary_container: Color32::from_rgb(40, 71, 119),
            on_primary_container: Color32::from_rgb(214, 227, 255),
            secondary_container: Color32::from_rgb(62, 71, 89),
            on_secondary_container: Color32::from_rgb(218, 226, 249),
            on_surface: Color32::from_rgb(226, 226, 233),
            on_surface_variant: Color32::from_rgb(196, 198, 208),
            outline: Color32::from_rgb(142, 144, 153),
            outline_variant: Color32::from_rgb(68, 71, 78),
            error: Color32::from_rgb(255, 180, 171),
            error_container: Color32::from_rgb(147, 0, 10),
            on_error_container: Color32::from_rgb(255, 218, 214),
            success: Color32::from_rgb(134, 218, 155),
            success_container: Color32::from_rgb(24, 82, 48),
            on_success_container: Color32::from_rgb(183, 243, 199),
        }
    }

    pub fn light() -> Self {
        Self {
            surface: Color32::from_rgb(249, 249, 255),
            surface_container_low: Color32::from_rgb(243, 243, 250),
            surface_container: Color32::from_rgb(237, 237, 244),
            surface_container_high: Color32::from_rgb(231, 232, 238),
            surface_container_highest: Color32::from_rgb(226, 226, 233),
            primary: Color32::from_rgb(65, 95, 145),
            on_primary: Color32::WHITE,
            primary_container: Color32::from_rgb(214, 227, 255),
            on_primary_container: Color32::from_rgb(0, 27, 62),
            secondary_container: Color32::from_rgb(218, 226, 249),
            on_secondary_container: Color32::from_rgb(19, 28, 43),
            on_surface: Color32::from_rgb(25, 28, 32),
            on_surface_variant: Color32::from_rgb(68, 71, 78),
            outline: Color32::from_rgb(116, 119, 127),
            outline_variant: Color32::from_rgb(196, 198, 208),
            error: Color32::from_rgb(186, 26, 26),
            error_container: Color32::from_rgb(255, 218, 214),
            on_error_container: Color32::from_rgb(65, 0, 2),
            success: Color32::from_rgb(27, 109, 61),
            success_container: Color32::from_rgb(200, 247, 212),
            on_success_container: Color32::from_rgb(11, 61, 31),
        }
    }
}

pub fn apply_m3_theme(ctx: &egui::Context, dark: bool) -> M3Palette {
    let p = if dark {
        M3Palette::dark()
    } else {
        M3Palette::light()
    };
    let mut visuals = if dark {
        egui::Visuals::dark()
    } else {
        egui::Visuals::light()
    };
    visuals.panel_fill = p.surface;
    visuals.window_fill = p.surface_container_low;
    visuals.extreme_bg_color = p.surface_container_highest;
    visuals.faint_bg_color = p.surface_container;
    visuals.override_text_color = Some(p.on_surface);
    visuals.selection.bg_fill = p.primary_container;
    visuals.selection.stroke = Stroke::new(1.5_f32, p.primary);

    visuals.widgets.noninteractive.bg_fill = p.surface_container;
    visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0_f32, p.outline_variant);
    visuals.widgets.noninteractive.rounding = Rounding::same(12.0);

    visuals.widgets.inactive.bg_fill = p.surface_container_high;
    visuals.widgets.inactive.bg_stroke = Stroke::new(1.0_f32, p.outline_variant);
    visuals.widgets.inactive.rounding = Rounding::same(12.0);

    visuals.widgets.hovered.bg_fill = p.secondary_container;
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.0_f32, p.primary);
    visuals.widgets.hovered.rounding = Rounding::same(12.0);

    visuals.widgets.active.bg_fill = p.primary_container;
    visuals.widgets.active.bg_stroke = Stroke::new(1.5_f32, p.primary);
    visuals.widgets.active.rounding = Rounding::same(12.0);

    visuals.widgets.open.bg_fill = p.surface_container_highest;
    visuals.widgets.open.bg_stroke = Stroke::new(1.5_f32, p.primary);
    visuals.widgets.open.rounding = Rounding::same(12.0);

    ctx.set_visuals(visuals);

    let mut style = (*ctx.style()).clone();
    style.spacing.item_spacing = Vec2::new(10.0, 10.0);
    style.spacing.button_padding = Vec2::new(18.0, 10.0);
    style.spacing.interact_size = Vec2::new(40.0, 36.0);
    ctx.set_style(style);
    p
}

/// Shared Material Symbols-inspired geometric icon set painted on a 24x24 grid.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum M3Icon {
    Overview,
    Commands,
    Files,
    Devices,
    Settings,
    Bluetooth,
    Clipboard,
    Upload,
    Download,
    Refresh,
    Close,
    FolderOpen,
}

pub fn paint_icon(painter: &egui::Painter, rect: Rect, icon: M3Icon, color: Color32) {
    let s = rect.width().min(rect.height()) / 24.0;
    let origin = rect.center() - vec2(12.0 * s, 12.0 * s);
    let pt = |x: f32, y: f32| -> Pos2 { pos2(origin.x + x * s, origin.y + y * s) };
    let stroke = Stroke::new((1.9 * s).max(1.3), color);

    match icon {
        M3Icon::Overview => {
            // Rounded Material Home icon
            let roof = vec![pt(4.0, 11.0), pt(12.0, 4.0), pt(20.0, 11.0)];
            painter.add(egui::Shape::line(roof, stroke));
            let walls = vec![
                pt(6.0, 10.0),
                pt(6.0, 19.5),
                pt(18.0, 19.5),
                pt(18.0, 10.0),
            ];
            painter.add(egui::Shape::line(walls, stroke));
            painter.rect_stroke(
                Rect::from_min_max(pt(10.0, 14.0), pt(14.0, 19.5)),
                Rounding::same(1.5 * s),
                stroke,
            );
        }
        M3Icon::Commands => {
            // Rounded Material Terminal icon
            painter.rect_stroke(
                Rect::from_min_max(pt(3.5, 5.0), pt(20.5, 19.0)),
                Rounding::same(2.5 * s),
                stroke,
            );
            painter.add(egui::Shape::line(
                vec![pt(7.5, 9.5), pt(10.5, 12.0), pt(7.5, 14.5)],
                stroke,
            ));
            painter.line_segment([pt(12.5, 14.5), pt(16.5, 14.5)], stroke);
        }
        M3Icon::Files => {
            // Rounded Material Folder icon
            let pts = vec![
                pt(3.5, 7.0),
                pt(3.5, 18.5),
                pt(20.5, 18.5),
                pt(20.5, 9.0),
                pt(11.5, 9.0),
                pt(9.5, 6.5),
                pt(3.5, 6.5),
            ];
            painter.add(egui::Shape::closed_line(pts, stroke));
        }
        M3Icon::Devices => {
            // Phone & Laptop silhouette
            painter.rect_stroke(
                Rect::from_min_max(pt(3.0, 6.0), pt(14.5, 15.0)),
                Rounding::same(1.8 * s),
                stroke,
            );
            painter.line_segment([pt(2.0, 17.5), pt(13.0, 17.5)], stroke);
            painter.rect_stroke(
                Rect::from_min_max(pt(15.5, 9.0), pt(21.0, 19.0)),
                Rounding::same(1.8 * s),
                stroke,
            );
            painter.circle_filled(pt(18.25, 17.0), 0.9 * s, color);
        }
        M3Icon::Settings => {
            // Material Gear / Tuners
            painter.circle_stroke(pt(12.0, 12.0), 3.3 * s, stroke);
            painter.circle_stroke(pt(12.0, 12.0), 7.2 * s, stroke);
            for i in 0..8 {
                let a = (i as f32) * std::f32::consts::FRAC_PI_4;
                let (sin, cos) = a.sin_cos();
                painter.line_segment(
                    [
                        pt(12.0 + cos * 7.2, 12.0 + sin * 7.2),
                        pt(12.0 + cos * 9.5, 12.0 + sin * 9.5),
                    ],
                    stroke,
                );
            }
        }
        M3Icon::Bluetooth => {
            // Classic Bluetooth rune
            let path = vec![
                pt(7.5, 7.5),
                pt(16.5, 16.0),
                pt(12.0, 20.0),
                pt(12.0, 4.0),
                pt(16.5, 8.0),
                pt(7.5, 16.5),
            ];
            painter.add(egui::Shape::line(path, stroke));
        }
        M3Icon::Clipboard => {
            painter.rect_stroke(
                Rect::from_min_max(pt(5.5, 5.5), pt(18.5, 20.0)),
                Rounding::same(2.2 * s),
                stroke,
            );
            painter.rect_stroke(
                Rect::from_min_max(pt(9.0, 3.5), pt(15.0, 7.0)),
                Rounding::same(1.5 * s),
                stroke,
            );
            painter.line_segment([pt(8.5, 11.5), pt(15.5, 11.5)], stroke);
            painter.line_segment([pt(8.5, 15.0), pt(13.5, 15.0)], stroke);
        }
        M3Icon::Upload => {
            painter.line_segment([pt(12.0, 15.5), pt(12.0, 5.5)], stroke);
            painter.add(egui::Shape::line(
                vec![pt(8.0, 9.5), pt(12.0, 5.5), pt(16.0, 9.5)],
                stroke,
            ));
            painter.add(egui::Shape::line(
                vec![pt(5.0, 16.0), pt(5.0, 19.0), pt(19.0, 19.0), pt(19.0, 16.0)],
                stroke,
            ));
        }
        M3Icon::Download => {
            painter.line_segment([pt(12.0, 5.5), pt(12.0, 15.5)], stroke);
            painter.add(egui::Shape::line(
                vec![pt(8.0, 11.5), pt(12.0, 15.5), pt(16.0, 11.5)],
                stroke,
            ));
            painter.add(egui::Shape::line(
                vec![pt(5.0, 16.0), pt(5.0, 19.0), pt(19.0, 19.0), pt(19.0, 16.0)],
                stroke,
            ));
        }
        M3Icon::Refresh => {
            let mut pts = Vec::with_capacity(14);
            for i in 0..=12 {
                let a = -0.5 + (i as f32) * (std::f32::consts::TAU * 0.78 / 12.0);
                pts.push(pt(12.0 + a.cos() * 6.8, 12.0 + a.sin() * 6.8));
            }
            painter.add(egui::Shape::line(pts, stroke));
            painter.add(egui::Shape::line(
                vec![pt(16.0, 4.8), pt(18.4, 8.6), pt(14.0, 9.4)],
                stroke,
            ));
        }
        M3Icon::Close => {
            painter.line_segment([pt(6.5, 6.5), pt(17.5, 17.5)], stroke);
            painter.line_segment([pt(17.5, 6.5), pt(6.5, 17.5)], stroke);
        }
        M3Icon::FolderOpen => {
            let pts = vec![
                pt(3.5, 7.0),
                pt(3.5, 18.0),
                pt(18.5, 18.0),
                pt(21.0, 11.0),
                pt(7.0, 11.0),
                pt(4.5, 18.0),
            ];
            painter.add(egui::Shape::line(pts, stroke));
            painter.add(egui::Shape::line(
                vec![pt(3.5, 7.0), pt(9.5, 7.0), pt(11.5, 9.0), pt(18.5, 9.0), pt(18.5, 11.0)],
                stroke,
            ));
        }
    }
}

/// Allocates a square icon widget and paints `icon`.
pub fn m3_icon(ui: &mut egui::Ui, icon: M3Icon, size: f32, color: Color32) {
    let (rect, _) = ui.allocate_exact_size(vec2(size, size), Sense::hover());
    if ui.is_rect_visible(rect) {
        paint_icon(ui.painter(), rect, icon, color);
    }
}

/// Material 3 tonal surface card (`20dp` radius, soft elevation).
pub fn m3_card(ui: &mut egui::Ui, p: &M3Palette, add_contents: impl FnOnce(&mut egui::Ui)) {
    Frame::none()
        .fill(p.surface_container)
        .stroke(Stroke::new(1.0_f32, p.outline_variant.linear_multiply(0.55)))
        .rounding(Rounding::same(20.0))
        .inner_margin(Margin::same(18.0))
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            add_contents(ui);
        });
}

/// Material 3 tinted hero card (used for primary connection status or active alert).
pub fn m3_tinted_card(
    ui: &mut egui::Ui,
    fill: Color32,
    border: Color32,
    add_contents: impl FnOnce(&mut egui::Ui),
) {
    Frame::none()
        .fill(fill)
        .stroke(Stroke::new(1.0_f32, border))
        .rounding(Rounding::same(24.0))
        .inner_margin(Margin::same(20.0))
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            add_contents(ui);
        });
}

/// Circular/squircle icon container badge (40x40dp).
pub fn m3_icon_badge(ui: &mut egui::Ui, icon: M3Icon, bg: Color32, fg: Color32, size: f32) {
    let (rect, _) = ui.allocate_exact_size(vec2(size, size), Sense::hover());
    if ui.is_rect_visible(rect) {
        ui.painter()
            .rect_filled(rect, Rounding::same(size * 0.34), bg);
        let icon_rect = Rect::from_center_size(rect.center(), vec2(size * 0.54, size * 0.54));
        paint_icon(ui.painter(), icon_rect, icon, fg);
    }
}

/// Material 3 pill status badge with live colored indicator dot.
pub fn m3_status_pill(ui: &mut egui::Ui, bg: Color32, dot: Color32, fg: Color32, text: &str) {
    Frame::none()
        .fill(bg)
        .rounding(Rounding::same(14.0))
        .inner_margin(Margin::symmetric(12.0, 5.0))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = 6.0;
                let (dot_rect, _) = ui.allocate_exact_size(vec2(8.0, 8.0), Sense::hover());
                ui.painter()
                    .circle_filled(dot_rect.center(), 4.0, dot);
                ui.label(egui::RichText::new(text).color(fg).strong().size(12.5));
            });
        });
}

/// Navigation rail pill destination with vector icon and label.
pub fn m3_nav_item(
    ui: &mut egui::Ui,
    p: &M3Palette,
    icon: M3Icon,
    label: &str,
    selected: bool,
) -> egui::Response {
    let desired = vec2(ui.available_width(), 44.0);
    let (rect, response) = ui.allocate_exact_size(desired, Sense::click());
    if ui.is_rect_visible(rect) {
        let bg = if selected {
            p.secondary_container
        } else if response.hovered() {
            p.surface_container_high
        } else {
            Color32::TRANSPARENT
        };
        let fg = if selected {
            p.on_secondary_container
        } else {
            p.on_surface_variant
        };
        ui.painter().rect_filled(rect, Rounding::same(22.0), bg);
        let icon_rect = Rect::from_center_size(
            pos2(rect.left() + 24.0, rect.center().y),
            vec2(20.0, 20.0),
        );
        paint_icon(ui.painter(), icon_rect, icon, fg);
        let galley = ui.painter().layout_no_wrap(
            label.to_string(),
            egui::FontId::proportional(14.0),
            fg,
        );
        let text_pos = pos2(rect.left() + 44.0, rect.center().y - galley.size().y * 0.5);
        ui.painter().galley(text_pos, galley, fg);
    }
    response
}

pub fn m3_filled_button(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    enabled: bool,
) -> egui::Response {
    let fg = if enabled {
        p.on_primary
    } else {
        p.on_surface.linear_multiply(0.38)
    };
    let bg = if enabled {
        p.primary
    } else {
        p.surface_container_highest
    };
    let btn = egui::Button::new(egui::RichText::new(label).color(fg).strong().size(13.5))
        .fill(bg)
        .stroke(Stroke::NONE)
        .rounding(Rounding::same(20.0))
        .min_size(vec2(0.0, 38.0));
    ui.add_enabled(enabled, btn)
}

pub fn m3_tonal_button(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    enabled: bool,
) -> egui::Response {
    let fg = if enabled {
        p.on_secondary_container
    } else {
        p.on_surface.linear_multiply(0.38)
    };
    let bg = if enabled {
        p.secondary_container
    } else {
        p.surface_container_high
    };
    let btn = egui::Button::new(egui::RichText::new(label).color(fg).strong().size(13.5))
        .fill(bg)
        .stroke(Stroke::NONE)
        .rounding(Rounding::same(20.0))
        .min_size(vec2(0.0, 38.0));
    ui.add_enabled(enabled, btn)
}

pub fn m3_outlined_button(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    enabled: bool,
) -> egui::Response {
    let fg = if enabled {
        p.primary
    } else {
        p.on_surface.linear_multiply(0.38)
    };
    let border = if enabled {
        p.outline
    } else {
        p.outline_variant
    };
    let btn = egui::Button::new(egui::RichText::new(label).color(fg).strong().size(13.5))
        .fill(Color32::TRANSPARENT)
        .stroke(Stroke::new(1.0_f32, border))
        .rounding(Rounding::same(20.0))
        .min_size(vec2(0.0, 38.0));
    ui.add_enabled(enabled, btn)
}

/// Material 3 linear progress bar (8px tall, rounded track + primary fill).
pub fn m3_progress_bar(ui: &mut egui::Ui, p: &M3Palette, progress: f32) {
    let clamped = progress.clamp(0.0, 1.0);
    let desired = vec2(ui.available_width(), 8.0);
    let (rect, _) = ui.allocate_exact_size(desired, Sense::hover());
    if ui.is_rect_visible(rect) {
        let r = Rounding::same(4.0);
        ui.painter()
            .rect_filled(rect, r, p.surface_container_highest);
        if clamped > 0.0 {
            let fill_rect = Rect::from_min_size(rect.min, vec2(rect.width() * clamped, rect.height()));
            ui.painter().rect_filled(fill_rect, r, p.primary);
        }
    }
}

/// Material 3 horizontal hairline divider.
pub fn m3_divider(ui: &mut egui::Ui, p: &M3Palette) {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), 1.0), Sense::hover());
    if ui.is_rect_visible(rect) {
        ui.painter().rect_filled(
            rect,
            Rounding::ZERO,
            p.outline_variant.linear_multiply(0.6),
        );
    }
}

/// Material Design 3 pill switch.
pub fn m3_switch(ui: &mut egui::Ui, p: &M3Palette, on: &mut bool) -> egui::Response {
    let desired_size = Vec2::new(50.0, 30.0);
    let (rect, mut response) = ui.allocate_exact_size(desired_size, Sense::click());
    if response.clicked() {
        *on = !*on;
        response.mark_changed();
    }
    if ui.is_rect_visible(rect) {
        let how_on = ui.ctx().animate_bool_responsive(response.id, *on);
        let radius = rect.height() * 0.5;
        let track_fill = if *on {
            p.primary
        } else {
            p.surface_container_highest
        };
        let track_stroke = if *on {
            Stroke::NONE
        } else {
            Stroke::new(1.5_f32, p.outline)
        };
        ui.painter()
            .rect(rect, Rounding::same(radius), track_fill, track_stroke);
        let knob_radius = egui::lerp(8.0..=11.0, how_on);
        let cx = egui::lerp((rect.left() + radius)..=(rect.right() - radius), how_on);
        let knob_color = if *on { p.on_primary } else { p.outline };
        ui.painter()
            .circle_filled(pos2(cx, rect.center().y), knob_radius, knob_color);
    }
    response
}

/// Human-readable byte formatter shared across Desktop views (matches Android `formatBytes`).
pub fn format_bytes(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.1} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{bytes} B")
    }
}
