//! Material Design 3 theme tokens and reusable widgets for pure-Rust `egui`.

use eframe::egui::{self, Color32, Frame, Margin, Rounding, Sense, Stroke, Vec2};

#[derive(Debug, Clone, Copy)]
pub struct M3Palette {
    pub surface: Color32,
    pub surface_container_low: Color32,
    pub surface_container: Color32,
    pub surface_container_high: Color32,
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
    pub error_container: Color32,
    pub on_error_container: Color32,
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
            error_container: Color32::from_rgb(147, 0, 10),
            on_error_container: Color32::from_rgb(255, 218, 214),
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
            error_container: Color32::from_rgb(255, 218, 214),
            on_error_container: Color32::from_rgb(65, 0, 2),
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
    visuals.extreme_bg_color = p.surface_container_high;
    visuals.faint_bg_color = p.surface_container;
    visuals.override_text_color = Some(p.on_surface);
    visuals.selection.bg_fill = p.primary_container;
    visuals.selection.stroke = Stroke::new(1.0_f32, p.primary);
    visuals.widgets.noninteractive.bg_fill = p.surface_container;
    visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0_f32, p.outline_variant);
    visuals.widgets.inactive.bg_fill = p.surface_container_high;
    visuals.widgets.inactive.bg_stroke = Stroke::new(1.0_f32, p.outline_variant);
    visuals.widgets.hovered.bg_fill = p.secondary_container;
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.0_f32, p.primary);
    visuals.widgets.active.bg_fill = p.primary_container;
    visuals.widgets.active.bg_stroke = Stroke::new(1.5_f32, p.primary);
    ctx.set_visuals(visuals);

    let mut style = (*ctx.style()).clone();
    style.spacing.item_spacing = Vec2::new(10.0, 10.0);
    style.spacing.button_padding = Vec2::new(16.0, 9.0);
    ctx.set_style(style);
    p
}

pub fn m3_card(ui: &mut egui::Ui, p: &M3Palette, add_contents: impl FnOnce(&mut egui::Ui)) {
    Frame::none()
        .fill(p.surface_container)
        .stroke(Stroke::new(1.0_f32, p.outline_variant))
        .rounding(Rounding::same(16.0))
        .inner_margin(Margin::same(16.0))
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            add_contents(ui);
        });
}

pub fn m3_status_chip(ui: &mut egui::Ui, bg: Color32, fg: Color32, text: &str) {
    Frame::none()
        .fill(bg)
        .rounding(Rounding::same(12.0))
        .inner_margin(Margin::symmetric(12.0, 4.0))
        .show(ui, |ui| {
            ui.label(egui::RichText::new(text).color(fg).strong().size(12.5));
        });
}

pub fn m3_filled_button(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    enabled: bool,
) -> egui::Response {
    let btn = egui::Button::new(egui::RichText::new(label).color(p.on_primary).strong())
        .fill(if enabled {
            p.primary
        } else {
            p.surface_container_high
        })
        .stroke(Stroke::NONE)
        .rounding(Rounding::same(20.0));
    ui.add_enabled(enabled, btn)
}

pub fn m3_tonal_button(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    enabled: bool,
) -> egui::Response {
    let btn = egui::Button::new(
        egui::RichText::new(label)
            .color(p.on_secondary_container)
            .strong(),
    )
    .fill(p.secondary_container)
    .stroke(Stroke::NONE)
    .rounding(Rounding::same(20.0));
    ui.add_enabled(enabled, btn)
}

pub fn m3_outlined_button(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    enabled: bool,
) -> egui::Response {
    let btn = egui::Button::new(egui::RichText::new(label).color(p.primary))
        .fill(Color32::TRANSPARENT)
        .stroke(Stroke::new(1.0_f32, p.outline))
        .rounding(Rounding::same(20.0));
    ui.add_enabled(enabled, btn)
}

/// Material Design 3 pill switch.
pub fn m3_switch(ui: &mut egui::Ui, p: &M3Palette, on: &mut bool) -> egui::Response {
    let desired_size = Vec2::new(48.0, 28.0);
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
            p.surface_container_high
        };
        let track_stroke = if *on {
            Stroke::NONE
        } else {
            Stroke::new(1.5_f32, p.outline)
        };
        ui.painter()
            .rect(rect, Rounding::same(radius), track_fill, track_stroke);
        let knob_radius = if *on { 10.0 } else { 8.0 };
        let cx = egui::lerp((rect.left() + radius)..=(rect.right() - radius), how_on);
        let knob_color = if *on { p.on_primary } else { p.outline };
        ui.painter()
            .circle_filled(egui::pos2(cx, rect.center().y), knob_radius, knob_color);
    }
    response
}
