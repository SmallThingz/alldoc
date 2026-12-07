//! Paint ownership is semantic: window chrome, generated document paper/ink,
//! and authored pixels never share a post-processing filter.
use core::num::NonZeroU32;
use native_ui::{Color, Theme};
use smallthingz_native_ui::{surface, window_palette};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum AppTheme {
    #[default]
    System,
    Light,
    Dark,
}

impl AppTheme {
    pub fn from_stored(name: &str) -> Self {
        match name {
            "DARK" | "AMOLED" => Self::Dark,
            "LIGHT" => Self::Light,
            _ => Self::System,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AppAppearance {
    pub theme: AppTheme,
    pub paper: bool,
    pub tint: bool,
}

impl Default for AppAppearance {
    fn default() -> Self {
        Self { theme: AppTheme::System, paper: true, tint: true }
    }
}

impl AppAppearance {
    /// Bind once per change of settings/window resources. A missing dynamic
    /// role falls back as a complete set, not as a mix of two palettes.
    pub fn resolve<E>(
        self, system_dark: bool, sdk: u32, read: impl FnMut(u32) -> Result<u32, E>,
    ) -> WindowAppearance {
        let dark = match self.theme {
            AppTheme::System => system_dark,
            AppTheme::Light => false,
            AppTheme::Dark => true,
        };
        let theme: Theme = window_palette::resolve(if self.tint { sdk } else { 30 }, dark, read)
            .unwrap_or_else(|_| window_palette::resolve(30, dark, |_| -> Result<u32, ()> {
                unreachable!("static Material palette needs no platform resource")
            }).unwrap());
        WindowAppearance { theme, dark, paper: self.paper }
    }
}

#[derive(Debug, PartialEq, Eq)]
pub struct WindowAppearance {
    pub theme: Theme,
    dark: bool,
    paper: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MaterialPaint {
    pub fill: Color,
    /// Opacity applied to the repeating shared grain, not the base fill.
    pub grain_alpha: u8,
}

impl WindowAppearance {
    pub fn dark(&self) -> bool { self.dark }

    pub fn backdrop(&self) -> MaterialPaint {
        MaterialPaint {
            fill: self.theme.background,
            grain_alpha: if !self.paper { 0 } else if self.dark { 255 } else { 56 },
        }
    }

    /// Use also for ink masks, scroll thumbs, and explicit control fills.
    /// Keep the grain clipped to the owning shape, not the whole component.
    pub fn foreground(&self, fill: Color) -> MaterialPaint {
        let base = if self.dark { 128 } else { 51 };
        let grain_alpha = (base * (fill.0 >> 24) + 127) / 255;
        MaterialPaint { fill, grain_alpha: grain_alpha as u8 }
    }

    pub fn raised(&self) -> MaterialPaint {
        self.foreground(self.theme.surface_container_high)
    }

    pub fn field(&self) -> MaterialPaint { self.raised() }

    pub fn anchored_popup(&self) -> MaterialPaint {
        // Day has a distinct popup token. AMOLED lifts the raised surface
        // with Reverb's four-percent white, without changing its grain.
        let fill = if self.dark {
            let base = self.theme.surface_container_high.0;
            let lift = |shift: u32| {
                let c = (base >> shift) & 255;
                ((c * 245 + 255 * 10 + 127) / 255) << shift
            };
            Color(0xff00_0000 | lift(16) | lift(8) | lift(0))
        } else { self.theme.surface_bright };
        self.foreground(fill)
    }
}

impl MaterialPaint {
    /// Contrast is resolved over the full grain envelope once, never against
    /// a single visible texel. Only applies to generated UI content.
    pub fn readable_ink(self, preferred: Color) -> Color {
        Color(surface::stui_v1_reader_page_ink(self.fill.0, self.grain_alpha, preferred.0) as u32)
    }
}

/// Prepare once off the drawing thread and share across visible surfaces.
/// A signed byte encodes black/white and alpha, without duplicate RGBA tiles.
pub struct GrainTile(Box<[i8]>);

impl GrainTile {
    pub fn prepare() -> Self {
        let side = surface::TILE_SIDE;
        let mut mask = Vec::with_capacity(side * side);
        let mut strip = vec![0; side * surface::STRIP_ROWS];
        let mut state = surface::GRAIN_SEED;
        while mask.len() < side * side {
            let len = strip.len().min(side * side - mask.len());
            state = surface::fill_grain(&mut strip[..len], state);
            mask.extend(strip[..len].iter().map(|&argb| {
                let a = (argb >> 24) as i8;
                if argb & 255 == 0 { -a } else { a }
            }));
        }
        Self(mask.into_boxed_slice())
    }

    fn sample(&self, x: i32, y: i32) -> i8 {
        let side = surface::TILE_SIDE;
        let at = (y as usize % side) * side + x as usize % side;
        self.0[at]
    }

    /// Aligned surface-local texel, with opacity already applied.
    pub fn overlay(&self, x: i32, y: i32, paint: MaterialPaint) -> Color {
        let sample = self.sample(x, y);
        let alpha = (u32::from(sample.unsigned_abs()) * u32::from(paint.grain_alpha) + 127) / 255;
        Color((alpha << 24) | if sample > 0 { 0x00ff_ffff } else { 0 })
    }

    /// For fractional surface transforms the Reverb painter filters black
    /// and white masks separately. Draw black then white, clipped to the
    /// owning material. Coordinates are relative to texel centers, in 8.8
    /// fractional precision (128 means halfway to the next texel).
    pub fn filtered_masks(
        &self, x: i32, y: i32, fx: u8, fy: u8, paint: MaterialPaint,
    ) -> GrainMasks {
        let (wx, wy) = (u32::from(fx), u32::from(fy));
        let mut black = 0;
        let mut white = 0;
        for (row, row_weight) in [(y, 256 - wy), (y.wrapping_add(1), wy)] {
            for (col, col_weight) in [(x, 256 - wx), (x.wrapping_add(1), wx)] {
                let s = self.sample(col, row);
                let contribution = u32::from(s.unsigned_abs()) * row_weight * col_weight;
                if s < 0 { black += contribution; } else { white += contribution; }
            }
        }
        let alpha = |weighted: u32| {
            let texel = (weighted + 32768) >> 16;
            ((texel * u32::from(paint.grain_alpha) + 127) / 255) as u8
        };
        GrainMasks { black: alpha(black), white: alpha(white) }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct GrainMasks { pub black: u8, pub white: u8 }

impl GrainMasks {
    /// Shade only the RGB of generated glyph/icon ink. Retain rasterized
    /// coverage exactly, including antialiased edges and empty pixels.
    pub fn shade_ink(self, ink: Color) -> Color {
        if ink.0 >> 24 == 0 { return ink; }
        let black = u32::from(self.black);
        let white = u32::from(self.white);
        let channel = |shift: u32| {
            let c = (ink.0 >> shift) & 255;
            let darkened = (c * (255 - black) + 127) / 255;
            ((darkened * (255 - white) + 255 * white + 127) / 255) << shift
        };
        Color((ink.0 & 0xff00_0000) | channel(16) | channel(8) | channel(0))
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ReadingMode { Original, Dark, Light, Contrast, Invert, System }

impl ReadingMode {
    /// These are AllDoc's persisted ordinals, not the menu display order.
    pub fn from_code(code: i32) -> Self {
        match code {
            0 => Self::Original,
            1 => Self::Dark,
            2 | 5 => Self::Light, // Legacy Sepia is Light with stored paper/tint.
            3 => Self::Contrast,
            4 => Self::Invert,
            6 => Self::System,
            _ => Self::Original,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DocumentAppearance {
    pub mode: ReadingMode,
    pub paper: bool,
    pub tint: bool,
    pub roughness: u8,
}

impl Default for DocumentAppearance {
    fn default() -> Self {
        Self { mode: ReadingMode::System, paper: false, tint: false, roughness: 20 }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DocumentPaint {
    pub paper: Color,
    pub ink: Color,
    pub secondary: Color,
    pub link: Color,
    roughness: u8,
}

impl DocumentAppearance {
    /// Restore an existing saved record. Before modifiers were persisted
    /// Sepia implied paper and tint; a stored false overrides that default.
    pub fn from_saved(code: i32, paper: Option<bool>, tint: Option<bool>, roughness: Option<i32>) -> Self {
        Self {
            mode: ReadingMode::from_code(code),
            paper: paper.unwrap_or(code == 2),
            tint: tint.unwrap_or(code == 2),
            roughness: roughness.unwrap_or(0).clamp(0, 100) as u8,
        }
    }

    /// Read-only application-default snapshot from ManagedPdfInput, not a stored
    /// document's settings or write authority. Unsupported image transforms keep
    /// the original authored page rather than silently ignoring that preference.
    pub(crate) fn from_managed_reader_snapshot(value: &[i32]) -> Option<Self> {
        let &[1, mode @ 0..=6, roughness @ 0..=100, paper @ 0..=1, tint @ 0..=1, image] = value
            else { return None; };
        if !matches!(image, 1 | 2) { return None; } // KEEP/AUTO; DIM/RECOLOR not implemented here.
        Some(Self::from_saved(mode, Some(paper != 0), Some(tint != 0), Some(roughness)))
    }

    /// Requested semantic paper/ink for the existing PDF producer. Unknown
    /// system mode and Original keep authored pages; chrome is not authority.
    /// This says nothing about whether a particular PDF can be transformed.
    pub fn pdf_roles(self, system_dark: Option<bool>) -> Option<([u8; 3], [u8; 3], u8)> {
        if self.mode == ReadingMode::Original { return None; }
        let dark = if self.mode == ReadingMode::System { system_dark? } else { false };
        let paint = self.resolve(dark);
        let rgb = |color: Color| {
            let [_, r, g, b] = color.0.to_be_bytes();
            [r, g, b]
        };
        Some((rgb(paint.paper), rgb(paint.ink), if paint.roughness < 10 { 0 } else { paint.roughness }))
    }

    /// Resolve against device night mode, not the app's forced chrome mode.
    pub fn resolve(self, system_dark: bool) -> DocumentPaint {
        use ReadingMode::*;
        let dark = self.mode == Dark || (self.mode == System && system_dark);
        let warm = self.paper && self.tint;
        let roles: [u32; 4] = match self.mode {
            Original => [0xffffff, 0x202124, 0x5f6368, 0x005ac1],
            Invert => [0x000000, 0xdfdedb, 0xa09c97, 0xffa53e],
            Contrast => [0x000000, 0xffffff, 0xc7c7c7, 0x8fceff],
            _ if dark => [
                if !self.paper { 0 } else if warm { 0x211e18 } else { 0x181818 },
                if self.tint { 0xe8eaf0 } else { 0xeeeeee },
                if self.tint { 0xacb5c4 } else { 0xbdbdbd }, 0x92c5ff,
            ],
            _ => [
                if warm { 0xf4ecd8 } else if self.paper { 0xf0f0f0 }
                else if self.tint { 0xf7f8fa } else { 0xffffff },
                if warm { 0x332719 } else { 0x202020 },
                if warm { 0x67583f } else { 0x5f5f5f },
                if warm { 0x174e82 } else { 0x005ac1 },
            ],
        };
        let [paper, ink, secondary, link] = roles.map(|rgb| Color(0xff00_0000 | rgb));
        let textured = self.paper && matches!(self.mode, Light | Dark | System);
        DocumentPaint { paper, ink, secondary, link,
            roughness: if textured { self.roughness.min(100) } else { 0 } }
    }
}

/// Mapping of an integral canonical page crop onto a raster. Pixel centers
/// select texels; adjacent detail regions never get a new grain seed.
#[derive(Clone, Copy, Debug)]
pub struct PaperAxis {
    pub origin: u32,
    pub extent: NonZeroU32,
    pub output: NonZeroU32,
}

impl PaperAxis {
    fn texel(self, pixel: u32) -> i32 {
        // floor((pixel + 0.5) * extent / output) without fractional drift.
        // Only the low six bits survive the 64-texel repeat.
        let extent = u64::from(self.extent.get());
        let offset = (u64::from(pixel) * extent + extent / 2) / u64::from(self.output.get());
        self.origin.wrapping_add(offset as u32) as i32
    }
}

impl DocumentPaint {
    /// Coordinates are canonical page texels (inverse-map and floor before
    /// calling), not device pixels, viewport origin, or detail-tile offsets.
    pub fn paper_at(self, page_x: i32, page_y: i32) -> Color {
        if self.roughness < 10 { return self.paper; }
        let h = (page_x as u32 & 63).wrapping_mul(73_856_093)
            ^ (page_y as u32 & 63).wrapping_mul(19_349_663);
        let h = (h ^ (h >> 13)).wrapping_mul(1_274_126_177);
        let delta = ((h >> 24) as i32 - 128) * i32::from(self.roughness) / 1280;
        let channel = |shift: u32| {
            ((((self.paper.0 >> shift) & 255) as i32 + delta).clamp(0, 255) as u32) << shift
        };
        Color(0xff00_0000 | channel(16) | channel(8) | channel(0))
    }

    /// Sample a display-only paper underlay. Caller clips to the page region;
    /// this function never inspects or overwrites an existing image plane.
    pub fn region_paper_at(self, axes: &[PaperAxis; 2], x: u32, y: u32) -> Color {
        if self.roughness < 10 { return self.paper; }
        self.paper_at(axes[0].texel(x), axes[1].texel(y))
    }

    /// Resolve the paint operation *before* rasterizing. An authored image or
    /// flattened page goes straight to the painter, including its alpha. For
    /// transparent art, draw the paper underlay clipped to the page first.
    pub fn layer<'a>(self, layer: DocumentLayer<'a>) -> DocumentBrush<'a> {
        match layer {
            DocumentLayer::Paper => DocumentBrush::Paper(self),
            DocumentLayer::Body => DocumentBrush::Solid(self.ink),
            DocumentLayer::Secondary => DocumentBrush::Solid(self.secondary),
            DocumentLayer::Link => DocumentBrush::Solid(self.link),
            DocumentLayer::Authored(pixels) => DocumentBrush::Pixels(pixels),
        }
    }
}

pub enum DocumentLayer<'a> { Paper, Body, Secondary, Link, Authored(&'a [u32]) }
pub enum DocumentBrush<'a> { Paper(DocumentPaint), Solid(Color), Pixels(&'a [u32]) }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn managed_reader_snapshot_preserves_saved_roles_and_declines_unknown_policy() {
        let dark = DocumentAppearance::from_managed_reader_snapshot(&[1, 1, 40, 1, 0, 2]).unwrap();
        assert_eq!(dark, DocumentAppearance::from_saved(1, Some(true), Some(false), Some(40)));
        assert_eq!(dark.pdf_roles(Some(false)), dark.pdf_roles(Some(true)));
        let original = DocumentAppearance::from_managed_reader_snapshot(&[1, 0, 20, 0, 0, 1]).unwrap();
        assert_eq!(original.pdf_roles(Some(true)), None);
        let system = DocumentAppearance::from_managed_reader_snapshot(&[1, 6, 20, 0, 0, 2]).unwrap();
        assert_eq!(system.pdf_roles(None), None);
        assert_ne!(system.pdf_roles(Some(false)), system.pdf_roles(Some(true)));
        for invalid in [vec![], vec![1, 1, 40, 1, 0], vec![1, 1, 40, 1, 0, 2, 7],
            vec![0, 1, 40, 1, 0, 2], vec![1, 7, 40, 1, 0, 2], vec![1, 1, 101, 1, 0, 2],
            vec![1, 1, -1, 1, 0, 2], vec![1, 1, 40, 2, 0, 2], vec![1, 1, 40, 1, -1, 2],
            vec![1, 1, 40, 1, 0, 3], vec![1, 1, 40, 1, 0, 0], vec![1, 1, 40, 1, 0, 99]] {
            assert_eq!(DocumentAppearance::from_managed_reader_snapshot(&invalid), None);
        }
    }

    #[test]
    fn pdf_roles_require_actual_system_sample_and_preserve_original() {
        let default = DocumentAppearance::default();
        assert_eq!(default.pdf_roles(None), None);
        assert_eq!(default.pdf_roles(Some(false)), Some(([255; 3], [32; 3], 0)));
        assert_eq!(default.pdf_roles(Some(true)), Some(([0; 3], [238; 3], 0)));
        let original = DocumentAppearance { mode: ReadingMode::Original, ..default };
        for sample in [None, Some(false), Some(true)] { assert_eq!(original.pdf_roles(sample), None); }
        let dark = DocumentAppearance { mode: ReadingMode::Dark, ..default };
        assert_eq!(dark.pdf_roles(None), default.pdf_roles(Some(true)));
    }

    #[test]
    fn pdf_roles_share_document_policy_and_effective_roughness() {
        for code in 1..=6 {
            for roughness in [0, 1, 9, 10, 20, 100, 255] {
                let settings = DocumentAppearance { mode: ReadingMode::from_code(code),
                    paper: true, tint: true, roughness };
                let paint = settings.resolve(true);
                let rgb = |c: Color| [(c.0 >> 16) as u8, (c.0 >> 8) as u8, c.0 as u8];
                let expected = if paint.roughness < 10 { 0 } else { paint.roughness };
                assert_eq!(settings.pdf_roles(Some(true)), Some((rgb(paint.paper), rgb(paint.ink), expected)));
                assert!(expected == 0 || (10..=100).contains(&expected));
            }
        }
    }

    #[test]
    fn pdf_role_selection_never_filters_authored_pixels() {
        let pixels = [0x00123456, 0x88fedcba, 0xff19b457];
        for code in 0..=6 {
            let appearance = DocumentAppearance::from_saved(code, Some(true), Some(true), Some(100));
            let _requested = appearance.pdf_roles(Some(true));
            let DocumentBrush::Pixels(same) = appearance.resolve(true).layer(DocumentLayer::Authored(&pixels))
                else { panic!("authored image filtered") };
            assert!(std::ptr::eq(same, &pixels[..]));
        }
    }

    #[test]
    fn turning_off_backdrop_paper_never_flattens_controls() {
        for (dark, page, raised, backdrop, foreground) in [
            (false, 0xfff6f6f6, 0xfffcfcfc, 56, 51),
            (true, 0xff000000, 0xff0e0e0e, 255, 128),
        ] {
            let app = AppAppearance { tint: false, ..Default::default() };
            let bind = |app: AppAppearance| app.resolve(dark, 34, |_| -> Result<u32, ()> {
                panic!("unexpected resource read with tint off")
            });
            let textured = bind(app);
            let flat = bind(AppAppearance { paper: false, ..app });
            assert_eq!(textured.backdrop(), MaterialPaint { fill: Color(page), grain_alpha: backdrop });
            assert_eq!(flat.backdrop().grain_alpha, 0);
            for surface in [textured.backdrop(), textured.raised()] {
                assert_eq!(surface.readable_ink(textured.theme.on_surface_variant),
                    textured.theme.on_surface_variant);
                assert_ne!(surface.readable_ink(surface.fill), surface.fill);
            }
            assert_eq!(textured.raised(), MaterialPaint { fill: Color(raised), grain_alpha: foreground });
            assert_eq!(flat.raised(), textured.raised());
            assert_eq!(flat.field(), flat.raised());
            assert_eq!(flat.anchored_popup().fill,
                if dark { Color(0xff171717) } else { flat.theme.surface_bright });
            assert_eq!(flat.foreground(Color(0x00123456)).grain_alpha, 0);
        }
    }

    #[test]
    fn shared_grain_continues_across_strips_and_repeats_at_the_tile_edge() {
        let tile = GrainTile::prepare();
        let paint = MaterialPaint { fill: Color(0xff000000), grain_alpha: 255 };
        assert_eq!(tile.overlay(0, 0, paint), Color(0x0f000000));
        let masks = tile.filtered_masks(0, 0, 128, 0, paint);
        assert_eq!(masks, GrainMasks { black: 8, white: 5 });
        assert_eq!(masks.shade_ink(Color(0x88ffffff)), Color(0x88f7f7f7));
        assert_eq!(masks.shade_ink(Color(0x00123456)), Color(0x00123456));
        assert_eq!(tile.overlay(0, 16, paint), Color(0x07ffffff));
        assert_eq!(tile.overlay(1024, 1040, paint), tile.overlay(0, 16, paint));
    }

    #[test]
    fn one_missing_dynamic_role_discards_earlier_reads() {
        let app = AppAppearance { theme: AppTheme::from_stored("AMOLED"), ..Default::default() };
        let mut n = 0;
        let actual = app.resolve(false, 34, |_| {
            n += 1;
            if n == 2 { Err(()) } else { Ok(0xff123456) }
        });
        assert_eq!(n, 2);
        assert_eq!(actual, app.resolve(false, 30, |_| Err(())));
        assert!(actual.dark());
    }

    #[test]
    fn saved_sepia_defaults_are_not_plain_light_or_forced_overrides() {
        let saved = |code, paper| DocumentAppearance::from_saved(code, paper, None, None).resolve(true);
        assert_eq!(saved(2, None).paper, Color(0xfff4ecd8));
        assert_eq!(saved(2, Some(false)).paper, Color(0xfff7f8fa));
        assert_eq!(saved(5, None).paper, Color(0xffffffff));
    }

    #[test]
    fn detail_paper_uses_the_same_page_texel_as_the_base() {
        let p = DocumentAppearance { mode: ReadingMode::Light, paper: true,
            tint: true, roughness: 100 }.resolve(true);
        assert_eq!(p.ink, Color(0xff332719));
        assert_eq!(p.paper_at(0, 0), Color(0xffeae2ce)); // -10 on every channel
        let axis = |origin| PaperAxis {
            origin, extent: NonZeroU32::new(8).unwrap(), output: NonZeroU32::new(32).unwrap(),
        };
        let crop = [axis(60), axis(123)];
        for y in 0..32 {
            for x in 0..32 {
                assert_eq!(p.region_paper_at(&crop, x, y),
                    p.paper_at(60 + (x / 4) as i32, 123 + (y / 4) as i32));
            }
        }
    }

    #[test]
    fn authored_planes_are_borrowed_unchanged_even_in_invert() {
        let art = [0x00123456, 0x88fedcba, 0xffffffff, 0xff000000];
        for code in 0..=6 {
            let p = DocumentAppearance { mode: ReadingMode::from_code(code), paper: true,
                tint: true, roughness: 100 }.resolve(true);
            let DocumentBrush::Pixels(pixels) = p.layer(DocumentLayer::Authored(&art)) else {
                panic!("unexpected color operation on a flattened image")
            };
            assert!(std::ptr::eq(pixels, &art[..]));
        }
    }
}
