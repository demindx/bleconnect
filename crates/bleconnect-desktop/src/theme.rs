//! Unified Liquid Glass + Material Design 3 theme tokens, vector icons, and
//! reusable widgets for pure-Rust `egui` (matching `BleConnectTheme.kt` on Android).

use eframe::egui::{
    self, pos2, vec2, Color32, Frame, Margin, Mesh, Pos2, Rect, Rounding, Sense, Shape, Stroke, Vec2,
};

#[derive(Debug, Clone, Copy)]
pub struct M3Palette {
    pub dark: bool,
    pub canvas_top: Color32,
    pub canvas_bottom: Color32,
    pub glow_primary: Color32,
    pub glow_accent: Color32,
    pub surface: Color32,
    pub surface_container_low: Color32,
    pub surface_container_highest: Color32,
    pub glass_fill: Color32,
    pub glass_fill_strong: Color32,
    pub glass_fill_hover: Color32,
    pub glass_border: Color32,
    pub glass_border_strong: Color32,
    pub glass_tint_blue: Color32,
    pub glass_tint_blue_border: Color32,
    pub glass_tint_green: Color32,
    pub glass_tint_green_border: Color32,
    pub primary: Color32,
    pub on_primary: Color32,
    pub primary_container: Color32,
    pub on_primary_container: Color32,
    pub secondary_container: Color32,
    pub on_secondary_container: Color32,
    pub on_surface: Color32,
    pub on_surface_variant: Color32,
    pub outline: Color32,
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
            dark: true,
            canvas_top: Color32::from_rgb(20, 27, 42),
            canvas_bottom: Color32::from_rgb(8, 10, 16),
            glow_primary: Color32::from_rgba_unmultiplied(56, 114, 214, 128),
            glow_accent: Color32::from_rgba_unmultiplied(110, 164, 255, 76),
            surface: Color32::from_rgb(12, 15, 22),
            surface_container_low: Color32::from_rgb(19, 23, 33),
            surface_container_highest: Color32::from_rgb(36, 43, 58),
            glass_fill: Color32::from_rgba_unmultiplied(24, 32, 48, 145),
            glass_fill_strong: Color32::from_rgba_unmultiplied(44, 58, 86, 185),
            glass_fill_hover: Color32::from_rgba_unmultiplied(58, 76, 112, 205),
            glass_border: Color32::from_rgba_unmultiplied(255, 255, 255, 34),
            glass_border_strong: Color32::from_rgba_unmultiplied(255, 255, 255, 74),
            glass_tint_blue: Color32::from_rgba_unmultiplied(32, 60, 108, 155),
            glass_tint_blue_border: Color32::from_rgba_unmultiplied(150, 192, 255, 92),
            glass_tint_green: Color32::from_rgba_unmultiplied(20, 74, 44, 155),
            glass_tint_green_border: Color32::from_rgba_unmultiplied(125, 238, 164, 92),
            primary: Color32::from_rgb(170, 199, 255),
            on_primary: Color32::from_rgb(11, 26, 51),
            primary_container: Color32::from_rgb(38, 66, 112),
            on_primary_container: Color32::from_rgb(218, 230, 255),
            secondary_container: Color32::from_rgb(44, 54, 74),
            on_secondary_container: Color32::from_rgb(226, 233, 250),
            on_surface: Color32::from_rgb(240, 243, 250),
            on_surface_variant: Color32::from_rgb(164, 174, 194),
            outline: Color32::from_rgb(112, 122, 142),
            error: Color32::from_rgb(255, 180, 171),
            error_container: Color32::from_rgb(104, 24, 28),
            on_error_container: Color32::from_rgb(255, 218, 214),
            success: Color32::from_rgb(111, 227, 150),
            success_container: Color32::from_rgba_unmultiplied(22, 74, 44, 215),
            on_success_container: Color32::from_rgb(183, 243, 199),
        }
    }

    pub fn light() -> Self {
        Self {
            dark: false,
            canvas_top: Color32::from_rgb(236, 242, 255),
            canvas_bottom: Color32::from_rgb(246, 248, 253),
            glow_primary: Color32::from_rgba_unmultiplied(120, 162, 235, 36),
            glow_accent: Color32::from_rgba_unmultiplied(170, 199, 255, 42),
            surface: Color32::from_rgb(244, 246, 252),
            surface_container_low: Color32::from_rgb(250, 251, 255),
            surface_container_highest: Color32::from_rgb(223, 229, 242),
            glass_fill: Color32::from_rgba_unmultiplied(255, 255, 255, 196),
            glass_fill_strong: Color32::from_rgba_unmultiplied(255, 255, 255, 235),
            glass_fill_hover: Color32::from_rgba_unmultiplied(235, 242, 255, 230),
            glass_border: Color32::from_rgba_unmultiplied(65, 95, 145, 36),
            glass_border_strong: Color32::from_rgba_unmultiplied(65, 95, 145, 68),
            glass_tint_blue: Color32::from_rgba_unmultiplied(214, 227, 255, 175),
            glass_tint_blue_border: Color32::from_rgba_unmultiplied(65, 95, 145, 64),
            glass_tint_green: Color32::from_rgba_unmultiplied(200, 247, 212, 180),
            glass_tint_green_border: Color32::from_rgba_unmultiplied(27, 109, 61, 64),
            primary: Color32::from_rgb(55, 90, 152),
            on_primary: Color32::WHITE,
            primary_container: Color32::from_rgb(214, 227, 255),
            on_primary_container: Color32::from_rgb(12, 34, 72),
            secondary_container: Color32::from_rgb(222, 231, 248),
            on_secondary_container: Color32::from_rgb(20, 31, 52),
            on_surface: Color32::from_rgb(22, 27, 38),
            on_surface_variant: Color32::from_rgb(84, 92, 110),
            outline: Color32::from_rgb(120, 128, 146),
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
    visuals.extreme_bg_color = if dark {
        Color32::from_rgba_unmultiplied(11, 14, 21, 190)
    } else {
        Color32::from_rgba_unmultiplied(255, 255, 255, 225)
    };
    visuals.faint_bg_color = p.glass_fill;
    visuals.override_text_color = Some(p.on_surface);
    visuals.selection.bg_fill = p.primary_container;
    visuals.selection.stroke = Stroke::new(1.5_f32, p.primary);

    visuals.widgets.noninteractive.bg_fill = p.glass_fill;
    visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0_f32, p.glass_border);
    visuals.widgets.noninteractive.rounding = Rounding::same(14.0);

    visuals.widgets.inactive.bg_fill = p.glass_fill_strong;
    visuals.widgets.inactive.bg_stroke = Stroke::new(1.0_f32, p.glass_border);
    visuals.widgets.inactive.rounding = Rounding::same(14.0);

    visuals.widgets.hovered.bg_fill = p.glass_fill_hover;
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.0_f32, p.primary);
    visuals.widgets.hovered.rounding = Rounding::same(14.0);

    visuals.widgets.active.bg_fill = p.primary_container;
    visuals.widgets.active.bg_stroke = Stroke::new(1.5_f32, p.primary);
    visuals.widgets.active.rounding = Rounding::same(14.0);

    visuals.widgets.open.bg_fill = p.surface_container_highest;
    visuals.widgets.open.bg_stroke = Stroke::new(1.5_f32, p.primary);
    visuals.widgets.open.rounding = Rounding::same(14.0);

    ctx.set_visuals(visuals);

    let mut style = (*ctx.style()).clone();
    style.spacing.item_spacing = Vec2::new(10.0, 10.0);
    style.spacing.button_padding = Vec2::new(16.0, 9.0);
    style.spacing.interact_size = Vec2::new(40.0, 34.0);
    ctx.set_style(style);
    p
}

/// Paints a smooth radial gradient circle using a vertex-colored triangle fan
/// (no hard ring edges).
fn paint_radial_glow(painter: &egui::Painter, center: Pos2, radius: f32, center_color: Color32) {
    const SEGMENTS: usize = 40;
    let mut mesh = Mesh::default();
    mesh.colored_vertex(center, center_color);
    for i in 0..=SEGMENTS {
        let angle = (i as f32) * std::f32::consts::TAU / (SEGMENTS as f32);
        let p = pos2(center.x + angle.cos() * radius, center.y + angle.sin() * radius);
        mesh.colored_vertex(p, Color32::TRANSPARENT);
    }
    for i in 1..=SEGMENTS {
        mesh.add_triangle(0, i as u32, (i + 1) as u32);
    }
    painter.add(Shape::mesh(mesh));
}

/// Paints the Liquid Glass vertical gradient canvas and smooth ambient glows.
pub fn paint_glass_backdrop(painter: &egui::Painter, rect: Rect, p: &M3Palette) {
    let mut mesh = Mesh::default();
    mesh.colored_vertex(rect.left_top(), p.canvas_top);
    mesh.colored_vertex(rect.right_top(), p.canvas_top);
    mesh.colored_vertex(rect.right_bottom(), p.canvas_bottom);
    mesh.colored_vertex(rect.left_bottom(), p.canvas_bottom);
    mesh.add_triangle(0, 1, 2);
    mesh.add_triangle(0, 2, 3);
    painter.add(Shape::mesh(mesh));

    paint_radial_glow(
        painter,
        pos2(rect.left() + rect.width() * 0.16, rect.top() + 80.0),
        380.0,
        p.glow_primary,
    );
    paint_radial_glow(
        painter,
        pos2(rect.left() + rect.width() * 0.52, rect.top() + rect.height() * 0.34),
        290.0,
        p.glow_accent,
    );
    paint_radial_glow(
        painter,
        pos2(
            rect.right() - rect.width() * 0.14,
            rect.bottom() - rect.height() * 0.16,
        ),
        360.0,
        p.glow_primary.linear_multiply(0.85),
    );
}

/// Paints a Liquid Glass specular sheen + top-edge light refraction + soft drop
/// shadow onto any rounded glass container rect.
pub fn paint_glass_surface(
    painter: &egui::Painter,
    rect: Rect,
    radius: f32,
    fill: Color32,
    border: Color32,
    dark: bool,
) {
    // 1. Soft floating elevation shadow
    let shadow_color = if dark {
        Color32::from_rgba_unmultiplied(0, 0, 0, 72)
    } else {
        Color32::from_rgba_unmultiplied(22, 38, 72, 24)
    };
    let shadow_rect = rect.translate(vec2(0.0, 6.0)).expand(2.0);
    painter.rect_filled(shadow_rect, Rounding::same(radius + 2.0), shadow_color);

    // 2. Translucent tinted glass body
    painter.rect_filled(rect, Rounding::same(radius), fill);

    // 3. Top-to-bottom specular frosted sheen (simulates angled light refraction)
    let sheen_top = if dark {
        Color32::from_rgba_unmultiplied(255, 255, 255, 24)
    } else {
        Color32::from_rgba_unmultiplied(255, 255, 255, 110)
    };
    let sheen_height = (rect.height() * 0.42).min(56.0);
    let sheen_rect = Rect::from_min_size(rect.min, vec2(rect.width(), sheen_height));
    let clipped = painter.with_clip_rect(rect);
    let mut mesh = Mesh::default();
    mesh.colored_vertex(sheen_rect.left_top(), sheen_top);
    mesh.colored_vertex(sheen_rect.right_top(), sheen_top.linear_multiply(0.6));
    mesh.colored_vertex(sheen_rect.right_bottom(), Color32::TRANSPARENT);
    mesh.colored_vertex(sheen_rect.left_bottom(), Color32::TRANSPARENT);
    mesh.add_triangle(0, 1, 2);
    mesh.add_triangle(0, 2, 3);
    clipped.add(Shape::mesh(mesh));

    // 4. Outer 1px glass rim stroke
    painter.rect_stroke(rect, Rounding::same(radius), Stroke::new(1.0_f32, border));

    // 5. Crisp top specular highlight line (refraction catch-light)
    let highlight = if dark {
        Color32::from_rgba_unmultiplied(255, 255, 255, 76)
    } else {
        Color32::from_rgba_unmultiplied(255, 255, 255, 210)
    };
    let inset = radius.min(rect.width() * 0.25);
    painter.line_segment(
        [
            pos2(rect.left() + inset, rect.top() + 1.0),
            pos2(rect.right() - inset, rect.top() + 1.0),
        ],
        Stroke::new(1.0_f32, highlight),
    );
}

/// Shared Material Symbols-inspired geometric icon set painted on a 24x24 grid.
#[allow(dead_code)]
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
    Bell,
}

pub fn paint_icon(painter: &egui::Painter, rect: Rect, icon: M3Icon, color: Color32) {
    let s = rect.width().min(rect.height()) / 24.0;
    let origin = rect.center() - vec2(12.0 * s, 12.0 * s);
    let pt = |x: f32, y: f32| -> Pos2 { pos2(origin.x + x * s, origin.y + y * s) };
    let stroke = Stroke::new((1.9 * s).max(1.3), color);

    match icon {
        M3Icon::Overview => {
            let roof = vec![pt(4.0, 11.0), pt(12.0, 4.0), pt(20.0, 11.0)];
            painter.add(Shape::line(roof, stroke));
            let walls = vec![
                pt(6.0, 10.0),
                pt(6.0, 19.5),
                pt(18.0, 19.5),
                pt(18.0, 10.0),
            ];
            painter.add(Shape::line(walls, stroke));
            painter.rect_stroke(
                Rect::from_min_max(pt(10.0, 14.0), pt(14.0, 19.5)),
                Rounding::same(1.5 * s),
                stroke,
            );
        }
        M3Icon::Commands => {
            painter.rect_stroke(
                Rect::from_min_max(pt(3.5, 5.0), pt(20.5, 19.0)),
                Rounding::same(2.5 * s),
                stroke,
            );
            painter.add(Shape::line(
                vec![pt(7.5, 9.5), pt(10.5, 12.0), pt(7.5, 14.5)],
                stroke,
            ));
            painter.line_segment([pt(12.5, 14.5), pt(16.5, 14.5)], stroke);
        }
        M3Icon::Files => {
            let pts = vec![
                pt(3.5, 7.0),
                pt(3.5, 18.5),
                pt(20.5, 18.5),
                pt(20.5, 9.0),
                pt(11.5, 9.0),
                pt(9.5, 6.5),
                pt(3.5, 6.5),
            ];
            painter.add(Shape::closed_line(pts, stroke));
        }
        M3Icon::Devices => {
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
            let path = vec![
                pt(7.5, 7.5),
                pt(16.5, 16.0),
                pt(12.0, 20.0),
                pt(12.0, 4.0),
                pt(16.5, 8.0),
                pt(7.5, 16.5),
            ];
            painter.add(Shape::line(path, stroke));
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
            painter.add(Shape::line(
                vec![pt(8.0, 9.5), pt(12.0, 5.5), pt(16.0, 9.5)],
                stroke,
            ));
            painter.add(Shape::line(
                vec![pt(5.0, 16.0), pt(5.0, 19.0), pt(19.0, 19.0), pt(19.0, 16.0)],
                stroke,
            ));
        }
        M3Icon::Download => {
            painter.line_segment([pt(12.0, 5.5), pt(12.0, 15.5)], stroke);
            painter.add(Shape::line(
                vec![pt(8.0, 11.5), pt(12.0, 15.5), pt(16.0, 11.5)],
                stroke,
            ));
            painter.add(Shape::line(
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
            painter.add(Shape::line(pts, stroke));
            painter.add(Shape::line(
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
            painter.add(Shape::line(pts, stroke));
            painter.add(Shape::line(
                vec![
                    pt(3.5, 7.0),
                    pt(9.5, 7.0),
                    pt(11.5, 9.0),
                    pt(18.5, 9.0),
                    pt(18.5, 11.0),
                ],
                stroke,
            ));
        }
        M3Icon::Bell => {
            let body = vec![
                pt(6.5, 15.5),
                pt(7.5, 10.0),
                pt(9.0, 6.5),
                pt(12.0, 5.5),
                pt(15.0, 6.5),
                pt(16.5, 10.0),
                pt(17.5, 15.5),
            ];
            painter.add(Shape::line(body, stroke));
            painter.line_segment([pt(5.0, 16.0), pt(19.0, 16.0)], stroke);
            painter.circle_filled(pt(12.0, 18.8), 1.4 * s, color);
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

/// Liquid Glass card (`22px` radius, specular sheen + top refraction edge + shadow).
pub fn m3_card(ui: &mut egui::Ui, p: &M3Palette, add_contents: impl FnOnce(&mut egui::Ui)) {
    m3_tinted_card(ui, p.glass_fill, p.glass_border, p.dark, add_contents);
}

/// Tinted Liquid Glass card (used for active transfers, Bento cards, or alerts).
pub fn m3_tinted_card(
    ui: &mut egui::Ui,
    fill: Color32,
    border: Color32,
    dark: bool,
    add_contents: impl FnOnce(&mut egui::Ui),
) {
    let where_to_put_background = ui.painter().add(Shape::Noop);
    let inner = Frame::none()
        .inner_margin(Margin::same(18.0))
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            add_contents(ui);
        });
    let rect = inner.response.rect;
    // Replace placeholder with the Liquid Glass layered surface behind the card contents.
    let mut shapes = Vec::with_capacity(6);
    let shadow_color = if dark {
        Color32::from_rgba_unmultiplied(0, 0, 0, 72)
    } else {
        Color32::from_rgba_unmultiplied(22, 38, 72, 24)
    };
    shapes.push(Shape::rect_filled(
        rect.translate(vec2(0.0, 6.0)).expand(1.5),
        Rounding::same(23.5),
        shadow_color,
    ));
    shapes.push(Shape::rect_filled(rect, Rounding::same(22.0), fill));
    let sheen_top = if dark {
        Color32::from_rgba_unmultiplied(255, 255, 255, 22)
    } else {
        Color32::from_rgba_unmultiplied(255, 255, 255, 110)
    };
    let sheen_rect = Rect::from_min_size(
        pos2(rect.left() + 6.0, rect.top() + 1.0),
        vec2((rect.width() - 12.0).max(0.0), (rect.height() * 0.36).min(48.0)),
    );
    let mut mesh = Mesh::default();
    mesh.colored_vertex(sheen_rect.left_top(), sheen_top);
    mesh.colored_vertex(sheen_rect.right_top(), sheen_top.linear_multiply(0.55));
    mesh.colored_vertex(sheen_rect.right_bottom(), Color32::TRANSPARENT);
    mesh.colored_vertex(sheen_rect.left_bottom(), Color32::TRANSPARENT);
    mesh.add_triangle(0, 1, 2);
    mesh.add_triangle(0, 2, 3);
    shapes.push(Shape::mesh(mesh));
    shapes.push(Shape::rect_stroke(
        rect,
        Rounding::same(22.0),
        Stroke::new(1.0_f32, border),
    ));
    let highlight = if dark {
        Color32::from_rgba_unmultiplied(255, 255, 255, 76)
    } else {
        Color32::from_rgba_unmultiplied(255, 255, 255, 210)
    };
    shapes.push(Shape::line_segment(
        [
            pos2(rect.left() + 20.0, rect.top() + 1.0),
            pos2(rect.right() - 20.0, rect.top() + 1.0),
        ],
        Stroke::new(1.0_f32, highlight),
    ));
    ui.painter()
        .set(where_to_put_background, Shape::Vec(shapes));
}

/// Clickable Bento quick-action glass tile.
pub fn bento_tile(
    ui: &mut egui::Ui,
    p: &M3Palette,
    fill: Color32,
    border: Color32,
    icon: M3Icon,
    icon_fg: Color32,
    title: &str,
    subtitle: &str,
    enabled: bool,
) -> egui::Response {
    let desired = vec2(ui.available_width(), 96.0);
    let sense = if enabled { Sense::click() } else { Sense::hover() };
    let (rect, response) = ui.allocate_exact_size(desired, sense);
    if ui.is_rect_visible(rect) {
        let active_fill = if !enabled {
            p.glass_fill.linear_multiply(0.6)
        } else if response.hovered() {
            fill.linear_multiply(1.25)
        } else {
            fill
        };
        let active_border = if enabled && response.hovered() {
            p.primary.linear_multiply(0.75)
        } else {
            border
        };
        paint_glass_surface(ui.painter(), rect, 20.0, active_fill, active_border, p.dark);

        let icon_rect = Rect::from_min_size(rect.min + vec2(16.0, 16.0), vec2(20.0, 20.0));
        let fg_alpha = if enabled { 1.0 } else { 0.45 };
        paint_icon(
            ui.painter(),
            icon_rect,
            icon,
            icon_fg.linear_multiply(fg_alpha),
        );

        let title_galley = ui.painter().layout_no_wrap(
            title.to_string(),
            egui::FontId::proportional(14.5),
            p.on_surface.linear_multiply(fg_alpha),
        );
        ui.painter().galley(
            pos2(rect.left() + 44.0, rect.top() + 17.0),
            title_galley,
            p.on_surface,
        );

        let sub_galley = ui.painter().layout(
            subtitle.to_string(),
            egui::FontId::proportional(12.0),
            p.on_surface_variant.linear_multiply(fg_alpha),
            (rect.width() - 32.0).max(40.0),
        );
        ui.painter().galley(
            pos2(rect.left() + 16.0, rect.top() + 52.0),
            sub_galley,
            p.on_surface_variant,
        );
    }
    response
}

/// Top glass navigation pill tab.
pub fn glass_tab_pill(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    selected: bool,
) -> egui::Response {
    let galley = ui.painter().layout_no_wrap(
        label.to_string(),
        egui::FontId::proportional(13.5),
        if selected {
            p.on_surface
        } else {
            p.on_surface_variant
        },
    );
    let desired = vec2((galley.size().x + 28.0).max(74.0), 34.0);
    let (rect, response) = ui.allocate_exact_size(desired, Sense::click());
    if ui.is_rect_visible(rect) {
        let (bg, stroke) = if selected {
            (p.glass_fill_strong, Stroke::new(1.0_f32, p.glass_border_strong))
        } else if response.hovered() {
            (p.glass_fill, Stroke::new(1.0_f32, p.glass_border))
        } else {
            (Color32::TRANSPARENT, Stroke::NONE)
        };
        ui.painter().rect(rect, Rounding::same(17.0), bg, stroke);
        let text_pos = rect.center() - galley.size() * 0.5;
        ui.painter().galley(text_pos, galley, p.on_surface);
    }
    response
}

/// Clickable device status pill in the top glass bar with a vector chevron.
pub fn glass_device_pill(
    ui: &mut egui::Ui,
    bg: Color32,
    border: Color32,
    dot: Color32,
    fg: Color32,
    text: &str,
) -> egui::Response {
    let galley = ui
        .painter()
        .layout_no_wrap(text.to_string(), egui::FontId::proportional(12.5), fg);
    let desired = vec2(galley.size().x + 46.0, 34.0);
    let (rect, response) = ui.allocate_exact_size(desired, Sense::click());
    if ui.is_rect_visible(rect) {
        let fill = if response.hovered() {
            bg.linear_multiply(1.15)
        } else {
            bg
        };
        ui.painter()
            .rect(rect, Rounding::same(17.0), fill, Stroke::new(1.0_f32, border));
        ui.painter()
            .circle_filled(pos2(rect.left() + 14.0, rect.center().y), 4.0, dot);
        ui.painter().galley(
            pos2(rect.left() + 25.0, rect.center().y - galley.size().y * 0.5),
            galley,
            fg,
        );
        // Vector down-chevron (avoids missing Unicode glyph in built-in egui font)
        let cx = rect.right() - 14.0;
        let cy = rect.center().y;
        let chevron = Stroke::new(1.5_f32, fg.linear_multiply(0.85));
        ui.painter().add(Shape::line(
            vec![
                pos2(cx - 3.5, cy - 1.5),
                pos2(cx, cy + 2.0),
                pos2(cx + 3.5, cy - 1.5),
            ],
            chevron,
        ));
    }
    response
}

/// Circular/squircle icon container badge.
pub fn m3_icon_badge(ui: &mut egui::Ui, icon: M3Icon, bg: Color32, fg: Color32, size: f32) {
    let (rect, _) = ui.allocate_exact_size(vec2(size, size), Sense::hover());
    if ui.is_rect_visible(rect) {
        ui.painter()
            .rect_filled(rect, Rounding::same(size * 0.34), bg);
        let icon_rect = Rect::from_center_size(rect.center(), vec2(size * 0.54, size * 0.54));
        paint_icon(ui.painter(), icon_rect, icon, fg);
    }
}

/// Pill status badge with live colored indicator dot.
pub fn m3_status_pill(ui: &mut egui::Ui, bg: Color32, dot: Color32, fg: Color32, text: &str) {
    Frame::none()
        .fill(bg)
        .stroke(Stroke::new(1.0_f32, dot.linear_multiply(0.35)))
        .rounding(Rounding::same(14.0))
        .inner_margin(Margin::symmetric(11.0, 5.0))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = 6.0;
                let (dot_rect, _) = ui.allocate_exact_size(vec2(8.0, 8.0), Sense::hover());
                ui.painter().circle_filled(dot_rect.center(), 4.0, dot);
                ui.label(egui::RichText::new(text).color(fg).strong().size(12.0));
            });
        });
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
    let btn = egui::Button::new(egui::RichText::new(label).color(fg).strong().size(13.0))
        .fill(bg)
        .stroke(Stroke::NONE)
        .rounding(Rounding::same(18.0))
        .min_size(vec2(0.0, 36.0));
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
        p.glass_fill_strong
    } else {
        p.glass_fill
    };
    let btn = egui::Button::new(egui::RichText::new(label).color(fg).strong().size(13.0))
        .fill(bg)
        .stroke(Stroke::new(1.0_f32, p.glass_border))
        .rounding(Rounding::same(18.0))
        .min_size(vec2(0.0, 36.0));
    ui.add_enabled(enabled, btn)
}

pub fn m3_outlined_button(
    ui: &mut egui::Ui,
    p: &M3Palette,
    label: &str,
    enabled: bool,
) -> egui::Response {
    let fg = if enabled {
        p.on_surface
    } else {
        p.on_surface.linear_multiply(0.38)
    };
    let border = if enabled {
        p.glass_border_strong
    } else {
        p.glass_border
    };
    let btn = egui::Button::new(egui::RichText::new(label).color(fg).strong().size(13.0))
        .fill(p.glass_fill)
        .stroke(Stroke::new(1.0_f32, border))
        .rounding(Rounding::same(18.0))
        .min_size(vec2(0.0, 36.0));
    ui.add_enabled(enabled, btn)
}

/// Linear progress bar (8px tall, rounded track + primary fill).
pub fn m3_progress_bar(ui: &mut egui::Ui, p: &M3Palette, progress: f32) {
    let clamped = progress.clamp(0.0, 1.0);
    let desired = vec2(ui.available_width(), 8.0);
    let (rect, _) = ui.allocate_exact_size(desired, Sense::hover());
    if ui.is_rect_visible(rect) {
        let r = Rounding::same(4.0);
        ui.painter().rect_filled(rect, r, p.glass_fill_strong);
        if clamped > 0.0 {
            let fill_rect =
                Rect::from_min_size(rect.min, vec2(rect.width() * clamped, rect.height()));
            ui.painter().rect_filled(fill_rect, r, p.primary);
        }
    }
}

/// Horizontal hairline divider.
pub fn m3_divider(ui: &mut egui::Ui, p: &M3Palette) {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), 1.0), Sense::hover());
    if ui.is_rect_visible(rect) {
        ui.painter().rect_filled(rect, Rounding::ZERO, p.glass_border);
    }
}

/// Pill switch matching Liquid Glass toggle.
pub fn m3_switch(ui: &mut egui::Ui, p: &M3Palette, on: &mut bool) -> egui::Response {
    let desired_size = Vec2::new(46.0, 26.0);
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
            p.glass_fill_strong
        };
        let track_stroke = if *on {
            Stroke::NONE
        } else {
            Stroke::new(1.0_f32, p.glass_border_strong)
        };
        ui.painter()
            .rect(rect, Rounding::same(radius), track_fill, track_stroke);
        let knob_radius = 9.5;
        let cx = egui::lerp((rect.left() + radius)..=(rect.right() - radius), how_on);
        let knob_color = if *on { Color32::WHITE } else { p.on_surface_variant };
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
