//! Fixed-page reader policy. The root feeds measured physical pixels and monotonic
//! time; rendering, I/O and OS chrome remain outside the reader.

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Point {
    pub x: f32,
    pub y: f32,
}

impl Point {
    pub const fn new(x: f32, y: f32) -> Self { Self { x, y } }

    fn finite(self) -> bool { self.x.is_finite() && self.y.is_finite() }

    fn axis(self, mode: PageMode) -> f32 {
        if mode == PageMode::Present { self.x } else { self.y }
    }

    fn cross(self, mode: PageMode) -> f32 {
        if mode == PageMode::Present { self.y } else { self.x }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Bounds {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}

impl Bounds {
    pub const UNIT: Self = Self::new(0.0, 0.0, 1.0, 1.0);

    pub const fn new(left: f32, top: f32, right: f32, bottom: f32) -> Self {
        Self { left, top, right, bottom }
    }

    pub fn width(self) -> f32 { self.right - self.left }
    pub fn height(self) -> f32 { self.bottom - self.top }
    pub fn center(self) -> Point {
        Point::new(self.left + self.width() * 0.5, self.top + self.height() * 0.5)
    }

    /// Half-open screen-pixel containment.
    pub fn contains(self, p: Point) -> bool {
        p.x >= self.left && p.x < self.right && p.y >= self.top && p.y < self.bottom
    }

    pub fn intersect(self, other: Self) -> Option<Self> {
        if !self.valid() || !other.valid() { return None; }
        let area = Self::new(self.left.max(other.left), self.top.max(other.top),
            self.right.min(other.right), self.bottom.min(other.bottom));
        area.valid().then_some(area)
    }

    fn valid(self) -> bool {
        self.left.is_finite() && self.top.is_finite() && self.right.is_finite()
            && self.bottom.is_finite() && positive(self.width()) && positive(self.height())
    }

    fn within_unit(self) -> bool {
        self.valid() && self.left >= 0.0 && self.top >= 0.0 && self.right <= 1.0 && self.bottom <= 1.0
    }

    fn inset(self, left: f32, top: f32, right: f32, bottom: f32) -> Self {
        // An overconstrained pane retains one pixel for fitting, not for hit-testing.
        let w = (self.width() - 1.0).max(0.0);
        let h = (self.height() - 1.0).max(0.0);
        let left = left.clamp(0.0, w);
        let top = top.clamp(0.0, h);
        Self::new(self.left + left, self.top + top,
            self.right - right.clamp(0.0, w - left), self.bottom - bottom.clamp(0.0, h - top))
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Insets {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}

impl Insets {
    fn max(self, other: Self) -> Self {
        Self {
            left: nonnegative(self.left).max(nonnegative(other.left)),
            top: nonnegative(self.top).max(nonnegative(other.top)),
            right: nonnegative(self.right).max(nonnegative(other.right)),
            bottom: nonnegative(self.bottom).max(nonnegative(other.bottom)),
        }
    }
}

fn finite_or(value: f32, fallback: f32) -> f32 {
    if value.is_finite() { value } else { fallback }
}

fn positive(value: f32) -> bool { value.is_finite() && value > 0.0 }
fn nonnegative(value: f32) -> f32 { finite_or(value, 0.0).max(0.0) }
fn device_scale(value: f32) -> f32 { if positive(value) { value } else { 1.0 } }

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum PageMode {
    #[default]
    Normal,
    Present,
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct WindowInsets {
    /// System bars ignoring transient visibility (including a desktop caption).
    pub stable_bars: Insets,
    pub visible_bars: Insets,
    pub cutout: Insets,
    pub caption_top: f32,
    pub ime_bottom: f32,
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct ChromeMetrics {
    pub density: f32,
    /// Retained measurements even while hidden; supply Find height while searching.
    pub header_height: f32,
    pub dock_height: f32,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum FindState { Closed, Pages, Text }

/// Logical occupancy changes on the command, not at the end of its paint animation.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ChromeFrame {
    pub shown: bool,
    pub alpha: f32,
    pub running: bool,
}

/// Sample with one monotonic timestamp per paint; reversals start at that sample.
#[derive(Clone, Copy, Debug)]
pub struct Fullscreen {
    frame: ChromeFrame,
    start: f32,
    elapsed_ms: f64,
    last_ms: u64,
    pending_tap: Option<(u64, bool)>,
}

impl Fullscreen {
    pub const FADE_MS: f64 = 160.0;

    pub const fn new(chrome_shown: bool) -> Self {
        let alpha = if chrome_shown { 1.0 } else { 0.0 };
        Self {
            frame: ChromeFrame { shown: chrome_shown, alpha, running: false },
            start: alpha, elapsed_ms: 0.0, last_ms: 0, pending_tap: None,
        }
    }

    pub fn frame(&mut self, now_ms: u64, duration_scale: f32) -> ChromeFrame {
        let scale = finite_or(duration_scale, 1.0);
        if self.frame.running {
            if scale <= 0.0 {
                self.elapsed_ms = Self::FADE_MS;
            } else if now_ms > self.last_ms {
                self.elapsed_ms += (now_ms - self.last_ms) as f64 / f64::from(scale);
                self.last_ms = now_ms;
            }
            let t = (self.elapsed_ms / Self::FADE_MS).min(1.0) as f32;
            let end = if self.frame.shown { 1.0 } else { 0.0 };
            self.frame.running = t < 1.0;
            self.frame.alpha = if self.frame.running {
                let eased = native_ui::color_transition::fast_out_slow_in(t);
                self.start + (end - self.start) * eased
            } else { end };
        }
        self.frame
    }

    pub fn set_chrome(&mut self, shown: bool, now_ms: u64, duration_scale: f32) -> ChromeFrame {
        self.pending_tap = None;
        self.frame(now_ms, duration_scale);
        if self.frame.shown != shown {
            self.frame.shown = shown;
            self.start = self.frame.alpha;
            self.elapsed_ms = 0.0;
            self.last_ms = self.last_ms.max(now_ms);
            let end = if shown { 1.0 } else { 0.0 };
            self.frame.running = finite_or(duration_scale, 1.0) > 0.0 && self.start != end;
            if !self.frame.running { self.frame.alpha = end; }
        }
        self.frame
    }

    pub fn toggle(
        &mut self, allowed: bool, modal: bool, find: FindState, now_ms: u64, duration_scale: f32,
    ) -> Option<ChromeFrame> {
        if !allowed || modal || find != FindState::Closed { return None; }
        Some(self.set_chrome(!self.frame.shown, now_ms, duration_scale))
    }

    /// Reveal on the first UP, without waiting on the double-tap timeout. The root
    /// only calls for a live, admitted tap, never for retry, a modal or selection.
    pub fn tap_up(&mut self, sequence: u64, now_ms: u64, scale: f32) -> Option<ChromeFrame> {
        let reveal = !self.frame.shown;
        let frame = reveal.then(|| self.set_chrome(true, now_ms, scale));
        self.pending_tap = Some((sequence, reveal));
        frame
    }

    pub fn cancel_tap(&mut self) { self.pending_tap = None; }

    /// Confirmation hides chrome that was already shown; it does not undo the
    /// matching tentative reveal.
    pub fn confirm_tap(&mut self, sequence: u64, now_ms: u64, scale: f32) -> ChromeFrame {
        match self.pending_tap {
            Some((id, false)) if id == sequence => self.set_chrome(false, now_ms, scale),
            Some((id, true)) if id == sequence => {
                self.cancel_tap();
                self.frame(now_ms, scale)
            }
            _ => self.frame(now_ms, scale),
        }
    }

    /// A double tap keeps the initial chrome state while the viewport zooms.
    pub fn double_tap(&mut self, sequence: u64, now_ms: u64, scale: f32) -> ChromeFrame {
        match self.pending_tap {
            Some((id, true)) if id == sequence => self.set_chrome(false, now_ms, scale),
            Some((id, false)) if id == sequence => {
                self.cancel_tap();
                self.frame(now_ms, scale)
            }
            _ => self.frame(now_ms, scale),
        }
    }

}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct LayoutInput {
    pub window: Bounds,
    /// Root-space document pane after Notes/split resizing, before viewport insets.
    pub pane: Bounds,
    pub insets: WindowInsets,
    pub metrics: ChromeMetrics,
    pub chrome: ChromeFrame,
    /// Last measured root-space rectangles, retained while outgoing chrome still paints.
    pub painted_header: Option<Bounds>,
    pub painted_dock: Option<Bounds>,
    pub mode: PageMode,
    pub find: FindState,
    pub notes_open: bool,
    pub portrait_notes: bool,
    /// Only the live destination may paint into a reclaimed physical cutout.
    pub live_pages: bool,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ReaderLayout {
    /// Display extent; Present includes its fit's outer tap bands.
    pub display: Bounds,
    /// Actual paint clip (shown Present hides the top band but paints behind the dock).
    pub paint: Bounds,
    /// Camera fit independent of chrome opacity and transient status-bar visibility.
    pub fit: Bounds,
    /// Scroll runway inside display. Normal sizing still uses its full display width.
    pub reading: Bounds,
    /// Clear pixels for controls, separate from the display and camera fit.
    pub controls: Bounds,
    /// Root-space strips not currently occluded by painted chrome.
    pub exposed_top: Option<Bounds>,
    pub exposed_bottom: [Option<Bounds>; 4],
    pub normal_cutout_reclaimed: bool,
    /// Logical input retirement is immediate even when outgoing pixels remain in paint.
    pub presentation_band_input: bool,
}

impl LayoutInput {
    pub fn resolve(self) -> Option<ReaderLayout> {
        if !self.window.valid() || !self.pane.valid() { return None; }
        let pane = self.pane.intersect(self.window)?;
        let stable = self.insets.stable_bars.max(self.insets.cutout);
        let caption = nonnegative(self.insets.caption_top);
        let cutout_top = nonnegative(self.insets.cutout.top);
        let shown_top = cutout_top.max(nonnegative(self.insets.visible_bars.top)).max(caption);
        let hidden_top = cutout_top.max(caption);
        let ime = nonnegative(self.insets.ime_bottom);
        let physical_bottom = nonnegative(self.insets.cutout.bottom).max(ime);
        let safe_bottom = stable.bottom.max(ime);
        let density = device_scale(self.metrics.density);
        let dp = |value: f32| (value * density).round();
        let header = nonnegative(self.metrics.header_height);
        let dock = nonnegative(self.metrics.dock_height);
        let leading = dp(64.0).max(header + dp(8.0));
        let dock_floor = dp(72.0).max(dock + dp(8.0));
        let searching = self.find != FindState::Closed;
        let trailing = if searching && !self.notes_open { 0.0 } else { dock_floor };
        let hidden = !self.chrome.shown && !searching;
        let shown_dock = self.chrome.shown && (!searching || self.notes_open);
        let portrait_notes = self.portrait_notes && self.notes_open;
        let present = self.mode == PageMode::Present;
        let window = self.window;
        let projected = |left: f32, top: f32, right: f32, bottom: f32| {
            pane.inset(window.left + left - pane.left, window.top + top - pane.top,
                pane.right - (window.right - right), pane.bottom - (window.bottom - bottom))
        };
        let stable_top = stable.top.max(caption);
        let display = if present { projected(stable.left, 0.0, stable.right, ime) } else { pane };
        // A pane already ending above the IME does not pay that obstruction twice.
        let fit = if present {
            display.inset(0.0, window.top + stable_top + leading - display.top, 0.0,
                display.bottom - (window.bottom - (safe_bottom + trailing)))
        } else { display };
        let reclaim = !present && hidden && self.live_pages && !self.notes_open && cutout_top > caption;
        let top = if portrait_notes && self.live_pages && !searching { stable_top + leading }
            else if reclaim { caption } else if hidden { hidden_top } else { shown_top + leading };
        let bottom = if portrait_notes { 0.0 }
            else if !present && self.find == FindState::Pages && self.live_pages && !self.notes_open {
                safe_bottom.max(stable.bottom + dock_floor)
            } else if hidden { physical_bottom } else { safe_bottom + trailing };
        let reading = if present { display } else { projected(0.0, top, 0.0, bottom) };
        let paint = if present && !hidden {
            Bounds::new(display.left, fit.top, display.right, if shown_dock { display.bottom } else { fit.bottom })
        } else { reading };
        let overlay = projected(stable.left, shown_top + if !hidden { leading } else { 0.0 },
            stable.right, if portrait_notes { 0.0 } else { safe_bottom + if shown_dock { dock_floor } else { 0.0 } });
        let controls = display.inset(overlay.left - display.left, overlay.top - display.top,
            display.right - overlay.right, display.bottom - overlay.bottom);

        let header_painted = searching || self.chrome.alpha > 0.0;
        let dock_painted = (self.chrome.alpha > 0.0 && !searching) || shown_dock;
        let actual_top = if header_painted {
            self.painted_header.filter(|r| r.valid()).map_or(shown_top + header, |r| r.bottom - window.top)
        } else {
            // Transient bars may overlay reclaimed Normal paint, but are not exposed pixels.
            (if reclaim { caption } else { hidden_top }).max(nonnegative(self.insets.visible_bars.top))
        };
        let visible = self.insets.visible_bars.max(self.insets.cutout);
        let actual_bottom = physical_bottom.max(visible.bottom);
        // Unlike fitting, exposure must really be empty if obstructions overlap.
        let exposed = Bounds::new(window.left + stable.left, window.top + actual_top,
            window.right - stable.right, window.bottom - if portrait_notes { 0.0 } else { actual_bottom });
        let upper_edge = if present { fit.top } else { window.top + stable_top + leading };
        let lower_edge = if present { fit.bottom } else { window.bottom - safe_bottom - dock_floor };
        let exposed = exposed.intersect(paint);
        let exposed_top = exposed.and_then(|r| r.intersect(Bounds::new(
            display.left, display.top, display.right, upper_edge)));
        let lower = exposed.and_then(|r| r.intersect(Bounds::new(
            display.left, lower_edge, display.right, display.bottom)));
        let mut exposed_bottom = [None; 4];
        if let Some(lower) = lower {
            exposed_bottom = if dock_painted {
                let dock = self.painted_dock.filter(|r| r.valid()).unwrap_or(Bounds::new(
                    window.left, window.bottom - safe_bottom - dock, window.right, window.bottom - safe_bottom));
                outside_overlay(lower, dock)
            } else { [Some(lower), None, None, None] };
        }
        Some(ReaderLayout {
            display, paint, fit, reading, controls, exposed_top, exposed_bottom,
            normal_cutout_reclaimed: reclaim,
            presentation_band_input: present && hidden && self.live_pages,
        })
    }
}

/// Paint a backing outside the overlapping bar, or derive tappable strips around a dock.
/// Disjoint clips prevent applying the same alpha twice to any backing/bar pixel.
pub fn outside_overlay(area: Bounds, cover: Bounds) -> [Option<Bounds>; 4] {
    if !area.valid() { return [None; 4]; }
    let Some(c) = area.intersect(cover) else { return [Some(area), None, None, None]; };
    [
        Bounds::new(area.left, area.top, area.right, c.top),
        Bounds::new(area.left, c.top, c.left, c.bottom),
        Bounds::new(c.right, c.top, area.right, c.bottom),
        Bounds::new(area.left, c.bottom, area.right, area.bottom),
    ].map(|r| r.valid().then_some(r))
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Viewport {
    pub zoom: f32,
    /// Fractions of the original, unrotated page.
    pub center: Point,
    pub rotation: i32,
}

impl Default for Viewport {
    fn default() -> Self {
        Self { zoom: 1.0, center: Point::new(0.5, 0.5), rotation: 0 }
    }
}

impl Viewport {
    pub const MIN_ZOOM: f32 = 0.75;
    pub const MAX_ZOOM: f32 = 32.0;

    pub fn normalized(self) -> Self {
        Self {
            zoom: finite_or(self.zoom, 1.0).clamp(Self::MIN_ZOOM, Self::MAX_ZOOM),
            center: Point::new(finite_or(self.center.x, 0.5).clamp(0.0, 1.0),
                finite_or(self.center.y, 0.5).clamp(0.0, 1.0)),
            rotation: self.rotation.rem_euclid(4),
        }
    }

    pub fn double_tap_zoom(self) -> f32 {
        if self.normalized().zoom > 1.5 { 1.0 } else { 2.0 }
    }

    pub fn step_zoom(self, inward: bool) -> Option<f32> {
        let zoom = self.normalized().zoom;
        let target = (zoom * if inward { 1.5 } else { 1.0 / 1.5 }).clamp(Self::MIN_ZOOM, Self::MAX_ZOOM);
        (target != zoom).then_some(target)
    }

    fn cross_rotation(self, mode: PageMode) -> i32 {
        (self.rotation + if mode == PageMode::Present { 3 } else { 0 }) % 4
    }

    fn rotated_center(self, rot: i32) -> f32 {
        match rot { 1 => 1.0 - self.center.y, 2 => 1.0 - self.center.x, 3 => self.center.y, _ => self.center.x }
    }

    fn with_rotated_center(mut self, rot: i32, center: f32) -> Self {
        match rot {
            1 => self.center.y = 1.0 - center,
            2 => self.center.x = 1.0 - center,
            3 => self.center.y = center,
            _ => self.center.x = center,
        }
        self
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct PageMetrics {
    pub page: u32,
    /// Full-page normalized coordinates of the retained image crop.
    pub crop: Bounds,
    /// Authored height/width of the crop, independent of raster dimensions.
    pub aspect: f32,
}

impl PageMetrics {
    pub const DEFAULT_ASPECT: f32 = 1.414_213_5;

    fn ratio(self) -> f32 {
        if positive(self.aspect) { self.aspect } else { Self::DEFAULT_ASPECT }
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct PageGeometry {
    /// x is in fractions of full page width; y is in the same unit, not its own fraction.
    pub source: Bounds,
    pub full_height: f32,
    pub center: Point,
    pub scale: f32,
    pub slot_extent: f32,
    pub rotation: i32,
}

impl PageGeometry {
    /// Origin is the physical top of a Normal row or left of a Present slot in root pixels.
    pub fn project(
        layout: ReaderLayout, mode: PageMode, page: PageMetrics, pose: Viewport, origin: f32, density: f32,
    ) -> Option<Self> {
        if !origin.is_finite() || !page.crop.within_unit() || !layout.fit.valid() || !layout.display.valid() {
            return None;
        }
        let pose = pose.normalized();
        let present = mode == PageMode::Present;
        let crop = page.crop;
        let aspect = page.ratio();
        let full_height = aspect * crop.width() / crop.height();
        if !positive(full_height) { return None; }
        let source = Bounds::new(crop.left, crop.top * full_height, crop.right, crop.bottom * full_height);
        if !source.valid() { return None; }
        let (rw, rh, rotated) = if pose.rotation % 2 == 0 {
            (source.width(), source.height(), aspect)
        } else { (source.height(), source.width(), 1.0 / aspect) };
        let w = layout.display.width();
        let fit_h = layout.fit.height();
        let usable = (fit_h - 32.0 * device_scale(density)).max(1.0);
        let (slot_extent, scale, axis, extent_side) = if present {
            let image_extent = (w.min(usable / rotated) * pose.zoom).clamp(1.0, 131_000.0);
            let slot = w.max(image_extent.round());
            (slot, (slot / rw * pose.zoom.min(1.0)).min(usable / rh * pose.zoom), fit_h, rh)
        } else {
            let slot = ((w * rotated * pose.zoom).clamp(1.0, 131_000.0)).round();
            (slot, (w / rw * pose.zoom).min(slot / rh), w, rw)
        };
        let extent = scale * extent_side;
        if !positive(scale) || !positive(extent) { return None; }
        let half = (axis / (2.0 * extent)).min(0.5);
        let cross = pose.rotated_center(pose.cross_rotation(mode)).clamp(half, 1.0 - half);
        let shift = (0.5 - cross) * extent;
        let center = if present {
            Point::new(origin + slot_extent * 0.5, layout.fit.center().y + shift)
        } else { Point::new(layout.display.center().x + shift, origin + slot_extent * 0.5) };
        center.finite().then_some(Self { source, full_height, center, scale, slot_extent, rotation: pose.rotation })
    }

    pub fn screen_at(self, fraction: Point) -> Point {
        let center = self.source.center();
        let delta = quarter_turn(Point::new((fraction.x - center.x) * self.scale,
            (fraction.y * self.full_height - center.y) * self.scale), self.rotation);
        Point::new(self.center.x + delta.x, self.center.y + delta.y)
    }

    pub fn source_at(self, screen: Point) -> Point {
        let delta = quarter_turn(Point::new((screen.x - self.center.x) / self.scale,
            (screen.y - self.center.y) / self.scale), -self.rotation);
        let center = self.source.center();
        Point::new(center.x + delta.x, (center.y + delta.y) / self.full_height)
    }

    fn shift_cross(self, pose: Viewport, mode: PageMode, axis: f32, delta: f32) -> Viewport {
        let rotated = pose.rotation % 2 != 0;
        let cross_extent = self.scale * if rotated == (mode == PageMode::Present) {
            self.source.width()
        } else { self.source.height() };
        let half = (axis / (2.0 * cross_extent)).min(0.5);
        let rotation = pose.cross_rotation(mode);
        let cross = pose.rotated_center(rotation).clamp(half, 1.0 - half);
        pose.with_rotated_center(rotation, (cross + delta / cross_extent).clamp(half, 1.0 - half))
    }

    pub fn paper(self) -> Bounds {
        let a = self.screen_at(Point::new(self.source.left, self.source.top / self.full_height));
        let b = self.screen_at(Point::new(self.source.right, self.source.bottom / self.full_height));
        Bounds::new(a.x.min(b.x), a.y.min(b.y), a.x.max(b.x), a.y.max(b.y))
    }
}

fn quarter_turn(p: Point, turns: i32) -> Point {
    match turns.rem_euclid(4) {
        1 => Point::new(-p.y, p.x), 2 => Point::new(-p.x, -p.y), 3 => Point::new(p.y, -p.x), _ => p,
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct MotionOwner {
    pub document: u64,
    pub position_revision: u64,
    /// Zoom validity only: advance on conflicting mode, crop, frame or rotation
    /// changes, not on a detail paint or a layout caused by the same zoom.
    pub geometry_revision: u64,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct PageFrame {
    pub layout: ReaderLayout,
    pub mode: PageMode,
    pub page: PageMetrics,
    pub density: f32,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Placement {
    pub viewport: Viewport,
    /// Retain subpixel origin across motion. Quantize at renderer handoff only.
    pub origin: f64,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct SourceAnchor {
    pub page: u32,
    pub source: Point,
}

impl PageFrame {
    pub fn geometry(self, placed: Placement) -> Option<PageGeometry> {
        PageGeometry::project(self.layout, self.mode, self.page, placed.viewport, placed.origin as f32, self.density)
    }

    pub fn capture(self, placed: Placement, focus: Point) -> Option<SourceAnchor> {
        if !focus.finite() { return None; }
        let source = self.geometry(placed)?.source_at(focus);
        source.finite().then_some(SourceAnchor { page: self.page.page, source })
    }

    /// Preserve an interior Normal page pixel across a chrome-only change. At the
    /// document head/tail the host instead preserves its boundary alignment. If the
    /// revealed header covers the probe, move it to the nearest shared paper pixel.
    pub fn shared_chrome_anchor(
        self, placed: Placement, next: ReaderLayout, probe: Point,
    ) -> Option<(SourceAnchor, Point)> {
        if self.mode != PageMode::Normal || !self.layout.reading.contains(probe) { return None; }
        let shared = self.layout.reading.intersect(next.reading)?.intersect(self.geometry(placed)?.paper())?;
        if probe.x < shared.left || probe.x >= shared.right { return None; }
        let margin = (shared.height() * 0.5).min(0.5);
        let focus = if shared.contains(probe) { probe }
            else { Point::new(probe.x, probe.y.clamp(shared.top + margin, shared.bottom - margin)) };
        Some((self.capture(placed, focus)?, focus))
    }

    /// Restore a source point into this frame after zoom, rotation, a crop update,
    /// or resize. Normal tail input is lazy: yield subsequent row extents including
    /// their gaps, and stop as soon as the remaining runway can fill the viewport.
    pub fn restore(
        self, mut viewport: Viewport, anchor: SourceAnchor, focus: Point,
        gap_after: f32, tail: impl IntoIterator<Item = f32>,
    ) -> Option<Placement> {
        if anchor.page != self.page.page || !focus.finite() || !anchor.source.finite() { return None; }
        viewport = viewport.normalized();
        let at_zero = Placement { viewport, origin: 0.0 };
        let geometry = self.geometry(at_zero)?;
        let projected = geometry.screen_at(anchor.source);
        if !projected.finite() { return None; }
        let along = focus.axis(self.mode) - projected.axis(self.mode);
        let cross_axis = if self.mode == PageMode::Present { self.layout.fit.height() }
            else { self.layout.display.width() };
        let delta = projected.cross(self.mode) - focus.cross(self.mode);
        viewport = geometry.shift_cross(viewport, self.mode, cross_axis, delta);
        let origin = self.clamp_origin(f64::from(along), geometry.slot_extent, gap_after, tail);
        Some(Placement { viewport, origin })
    }

    /// Pan and scale using the previously drawn source point and the new gesture focus.
    /// For fit Present, a plain drag navigates adjacent slots: apply its reading-axis
    /// delta to the list in the root, then use this only for in-slot motion.
    pub fn transform(
        self, old: Placement, focus: Point, movement: Point, absolute_zoom: f32,
        gap_after: f32, tail: impl IntoIterator<Item = f32>,
    ) -> Option<Placement> {
        if !positive(absolute_zoom) || !movement.finite() || !focus.finite() { return None; }
        let mut viewport = old.viewport.normalized();
        let zoom = absolute_zoom.clamp(Viewport::MIN_ZOOM, Viewport::MAX_ZOOM);
        if viewport.zoom == zoom {
            let geometry = self.geometry(old)?;
            let cross = movement.cross(self.mode);
            if cross != 0.0 {
                let axis = if self.mode == PageMode::Present { self.layout.fit.height() }
                    else { self.layout.display.width() };
                viewport = geometry.shift_cross(viewport, self.mode, axis, -cross);
            }
            let along = movement.axis(self.mode);
            let origin = if along == 0.0 { old.origin } else {
                self.clamp_origin(old.origin + f64::from(along), geometry.slot_extent, gap_after, tail)
            };
            Some(Placement { viewport, origin })
        } else {
            let anchor = self.capture(old, focus)?;
            viewport.zoom = zoom;
            let target = Point::new(focus.x + movement.x, focus.y + movement.y);
            self.restore(viewport, anchor, target, gap_after, tail)
        }
    }

    fn clamp_origin(
        self, mut origin: f64, extent: f32, gap_after: f32, tail: impl IntoIterator<Item = f32>,
    ) -> f64 {
        if self.mode == PageMode::Present {
            let start = f64::from(self.layout.display.left);
            return origin.clamp(start - f64::from((extent - self.layout.display.width()).max(0.0)), start);
        }
        let top = f64::from(self.layout.reading.top);
        let bottom = f64::from(self.layout.reading.bottom);
        if self.page.page == 0 { origin = origin.min(top); }
        let mut remaining = f64::from(extent) + f64::from(nonnegative(gap_after));
        if origin + remaining >= bottom { return origin; }
        for row in tail {
            remaining += f64::from(nonnegative(row));
            if origin + remaining >= bottom { return origin; }
        }
        let clamped = origin.max(bottom - remaining);
        if self.page.page == 0 { clamped.min(top) } else { clamped }
    }
}

/// Durable first-row position, separate from the page under the one-third
/// reading probe. A saved position may wait for its real aspect before applying.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct SavedPage {
    pub page: u32,
    /// -1 is the pre-fraction format, reconstructed from the persisted center.
    pub fraction: f32,
    pub viewport: Viewport,
}

impl SavedPage {
    pub fn capture(frame: PageFrame, placed: Placement, gap_after: f32) -> Option<Self> {
        let extent = f64::from(frame.geometry(placed)?.slot_extent + nonnegative(gap_after));
        let start = if frame.mode == PageMode::Present { frame.layout.display.left }
            else { frame.layout.reading.top };
        Some(Self {
            page: frame.page.page, fraction: ((f64::from(start) - placed.origin) / extent).clamp(0.0, 1.0) as f32,
            viewport: placed.viewport.normalized(),
        })
    }

    /// The host must still own this restore request; a newer navigation retires it.
    /// Missing aspect delays positive fractions, not the zero-fraction fit.
    pub fn place(
        self, frame: PageFrame, pixels_ready: bool, gap_after: f32, tail: impl IntoIterator<Item = f32>,
    ) -> Option<Placement> {
        if frame.page.page != self.page { return None; }
        let fraction = if self.fraction == -1.0 { -1.0 } else {
            finite_or(self.fraction, 0.0).clamp(0.0, 1.0)
        };
        if (fraction > 0.0 && !positive(frame.page.aspect)) || (fraction < 0.0 && !pixels_ready) {
            return None;
        }
        let viewport = self.viewport.normalized();
        let extent = frame.geometry(Placement { viewport, origin: 0.0 })?.slot_extent;
        let present = frame.mode == PageMode::Present;
        let (start, runway) = if present { (frame.layout.display.left, frame.layout.display.width()) }
            else { (frame.layout.reading.top, frame.layout.reading.height()) };
        let gap = nonnegative(gap_after);
        let offset = if fraction < 0.0 {
            let r = (viewport.rotation + if present { 0 } else { 3 }) % 4;
            (viewport.rotated_center(r) * extent - runway * 0.5).max(0.0)
        } else { fraction * (extent + gap) };
        let origin = f64::from(start) - f64::from(offset.round());
        Some(Placement { viewport, origin: frame.clamp_origin(origin, extent, gap, tail) })
    }
}

#[derive(Clone, Copy, Debug)]
pub struct ZoomMotion {
    owner: MotionOwner,
    pub pivot: Point,
    from: f32,
    to: f32,
    started_ms: u64,
}

impl ZoomMotion {
    pub const DURATION_MS: f32 = 220.0;

    pub fn start(owner: MotionOwner, pivot: Point, current: Viewport, to: f32, started_ms: u64) -> Option<Self> {
        if !pivot.finite() || !positive(to) { return None; }
        let from = current.normalized().zoom;
        let to = to.clamp(Viewport::MIN_ZOOM, Viewport::MAX_ZOOM);
        (from != to).then_some(Self { owner, pivot, from, to, started_ms })
    }

    /// Exact target on the final frame; stale location or layout owners emit nothing.
    pub fn sample(self, owner: MotionOwner, time_ms: u64, duration_scale: f32) -> Option<(f32, bool)> {
        if self.owner != owner { return None; }
        let scale = finite_or(duration_scale, 1.0);
        let t = if scale <= 0.0 { 1.0 }
            else { (time_ms.saturating_sub(self.started_ms) as f32 / scale / Self::DURATION_MS).min(1.0) };
        if t >= 1.0 { return Some((self.to, false)); }
        let easing = (1.0 - (std::f32::consts::PI * t).cos()) * 0.5;
        Some((self.from + (self.to - self.from) * easing, true))
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct CoastOwner {
    pub motion: MotionOwner,
    pub mode: PageMode,
    pub zoom: f32,
    pub rotation: i32,
    pub device: i32,
}

impl CoastOwner {
    fn same_motion(self, other: Self) -> bool {
        // An aspect rebind can change geometry and defer the frame without
        // changing the owner of its pending coast delta.
        self.motion.document == other.motion.document
            && self.motion.position_revision == other.motion.position_revision
            && self.mode == other.mode && self.zoom == other.zoom
            && self.rotation == other.rotation && self.device == other.device
    }
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct AxisRunway {
    pub x: bool,
    pub y: bool,
}

#[derive(Clone, Copy, Debug)]
pub struct FlingConfig {
    pub density: f32,
    pub minimum_velocity: f32,
    pub maximum_velocity: f32,
    pub carry_timeout_ms: u64,
}

#[derive(Clone, Copy, Debug)]
pub struct FlingRelease {
    pub velocity: Point,
    pub velocity_samples: u32,
    pub moved: bool,
    pub cancelled: bool,
    pub selection_active: bool,
    /// Per-axis runway in the direction of the release velocity.
    pub runway: AxisRunway,
    pub down_ms: u64,
    pub up_ms: u64,
}

#[derive(Debug)]
pub struct FlingCarry {
    owner: CoastOwner,
    down_ms: u64,
    residual: Point,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct CoastFrame {
    pub delta: Point,
    pub running: bool,
}

#[derive(Clone, Copy, Debug)]
struct SplineAxis {
    distance: f64,
    duration_ms: f64,
    applied: f64,
    done: bool,
}

impl SplineAxis {
    fn start(velocity: f32, density: f32) -> Self {
        if velocity == 0.0 {
            return Self { distance: 0.0, duration_ms: 0.0, applied: 0.0, done: true };
        }
        // Android's fling-only spline. Each axis has its own distance/time;
        // there is no overscroll spring in a document viewport.
        let rate = 0.78_f64.ln() / 0.9_f64.ln();
        let friction = 0.015 * (9.80665 * 39.37 * 160.0 * 0.84) * f64::from(device_scale(density));
        let l = (0.35 * f64::from(velocity.abs()) / friction).ln();
        let distance = (friction * (rate / (rate - 1.0) * l).exp()).trunc().copysign(f64::from(velocity));
        let duration_ms = (1000.0 * (l / (rate - 1.0)).exp()).trunc().max(1.0);
        Self { distance, duration_ms, applied: 0.0, done: false }
    }

    fn sample(self, elapsed_ms: u64) -> (f64, f32, bool) {
        if self.done { return (self.applied, 0.0, true); }
        let t = (elapsed_ms as f64 / self.duration_ms).min(1.0);
        if t == 1.0 {
            return (self.distance.clamp(-1_000_000.0, 1_000_000.0), 0.0, true);
        }
        let index = (t * 100.0) as usize;
        let table = spline_table();
        let segment = table[index + 1] - table[index];
        let p = table[index] + (t * 100.0 - index as f64) * segment;
        let raw = (p * self.distance + 0.5).floor();
        let bound = raw.abs() >= 1_000_000.0;
        (raw.clamp(-1_000_000.0, 1_000_000.0),
            if bound { 0.0 } else { (segment * 100_000.0 * self.distance / self.duration_ms) as f32 }, bound)
    }

    fn catch_velocity(self, elapsed_ms: u64, has_runway: bool) -> f32 {
        if !has_runway { return 0.0; }
        let (position, velocity, done) = self.sample(elapsed_ms);
        if done || position == self.distance.clamp(-1_000_000.0, 1_000_000.0) { 0.0 }
        else { velocity }
    }

    fn advance(&mut self, elapsed_ms: u64) -> f32 {
        let (next, _, done) = self.sample(elapsed_ms);
        let delta = (next - self.applied) as f32;
        self.applied = next;
        self.done = done;
        delta
    }
}

fn spline_table() -> &'static [f64; 101] {
    static TABLE: std::sync::OnceLock<[f64; 101]> = std::sync::OnceLock::new();
    TABLE.get_or_init(|| {
        let mut table = [0.0; 101];
        let mut low = 0.0;
        for (i, value) in table[..100].iter_mut().enumerate() {
            let t = i as f64 / 100.0;
            let mut high = 1.0;
            *value = loop {
                let x = (low + high) * 0.5;
                let c = 3.0 * x * (1.0 - x);
                let time = c * ((1.0 - x) * 0.175 + x * 0.35) + x * x * x;
                if (time - t).abs() < 1e-5 { break c * ((1.0 - x) * 0.5 + x) + x * x * x; }
                if time > t { high = x; } else { low = x; }
            };
        }
        table[0] = 0.0;
        table[100] = 1.0;
        table
    })
}

#[derive(Debug)]
pub struct Coast {
    owner: CoastOwner,
    x: SplineAxis,
    y: SplineAxis,
    start_ms: u64,
    sampled_ms: u64,
}

impl Coast {
    pub fn launch(
        owner: CoastOwner, config: FlingConfig, release: FlingRelease, carry: Option<FlingCarry>,
    ) -> Option<Self> {
        if release.velocity_samples < 3 || !release.moved || release.cancelled || release.selection_active
            || !release.velocity.finite() || !positive(config.maximum_velocity)
            || !owner.zoom.is_finite() || release.up_ms < release.down_ms
        { return None; }
        let carry = carry.filter(|c| c.owner.same_motion(owner) && c.down_ms == release.down_ms
            && release.up_ms - release.down_ms <= config.carry_timeout_ms);
        let residual = carry.map_or(Point::default(), |c| c.residual);
        let max = config.maximum_velocity;
        let min = nonnegative(config.minimum_velocity);
        let velocity = |base: f32, residual: f32, admitted: bool| {
            if !admitted || base.abs() < min { return 0.0; }
            let merged = if base * residual > 0.0 { base + residual } else { base };
            (merged.clamp(-max, max) + 0.5).floor()
        };
        let x = velocity(release.velocity.x, residual.x,
            release.runway.x && (owner.mode == PageMode::Present || owner.zoom > 1.0));
        let y = velocity(release.velocity.y, residual.y,
            release.runway.y && (owner.mode == PageMode::Normal || owner.zoom > 1.0));
        (x != 0.0 || y != 0.0).then(|| Self {
            owner, x: SplineAxis::start(x, config.density), y: SplineAxis::start(y, config.density),
            start_ms: release.up_ms, sampled_ms: release.up_ms,
        })
    }

    /// Taking the coast represents a new DOWN and retires the old trajectory.
    pub fn catch(
        self, owner: CoastOwner, down_ms: u64, single_pointer: bool, selection_active: bool, runway: AxisRunway,
    ) -> Option<FlingCarry> {
        if !self.owner.same_motion(owner) || !single_pointer || selection_active || down_ms < self.sampled_ms { return None; }
        let elapsed = down_ms - self.start_ms;
        let vx = self.x.catch_velocity(elapsed, runway.x);
        let vy = self.y.catch_velocity(elapsed, runway.y);
        (vx != 0.0 || vy != 0.0).then_some(FlingCarry { owner, down_ms, residual: Point::new(vx, vy) })
    }

    /// Set frame_ready false when a zoomed/Present row is awaiting new geometry;
    /// even its terminal sample stays unapplied. Fit Normal can scroll through layout.
    /// Use retire_axes only after the root has measured a genuine edge.
    pub fn advance(&mut self, owner: CoastOwner, now_ms: u64, frame_ready: bool) -> CoastFrame {
        let idle = CoastFrame { delta: Point::default(), running: false };
        if !self.owner.same_motion(owner) {
            self.retire_axes(AxisRunway { x: true, y: true });
            return idle;
        }
        let running = !self.x.done || !self.y.done;
        if !running || !frame_ready || now_ms < self.sampled_ms {
            return CoastFrame { running, ..idle };
        }
        self.sampled_ms = now_ms;
        let elapsed = now_ms - self.start_ms;
        let delta = Point::new(self.x.advance(elapsed), self.y.advance(elapsed));
        CoastFrame { delta, running: !self.x.done || !self.y.done }
    }

    pub fn retire_axes(&mut self, at_edge: AxisRunway) {
        self.x.done |= at_edge.x;
        self.y.done |= at_edge.y;
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct RenderScope {
    /// Open-instance identity, not a URI or file hash.
    pub document: u64,
    /// Changes on source replacement even if the open instance survives.
    pub lease: u64,
    pub generation: u64,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct BaseTicket {
    scope: RenderScope,
    page: u32,
    stamp: u64,
}

impl BaseTicket {
    pub fn page(self) -> u32 { self.page }
    pub fn scope(self) -> RenderScope { self.scope }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DrawTicket {
    binding: u64,
    base: BaseTicket,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct TileRegion {
    /// Unrotated coordinates normalized to the full source, not the crop or screen.
    pub source: Bounds,
    pub width: u32,
    pub height: u32,
}

impl TileRegion {
    pub const MAX_EDGE: u32 = 4_096;
    pub const MAX_PIXELS: u64 = 8_000_000;

    fn pixels(self) -> u64 { u64::from(self.width) * u64::from(self.height) }

    pub fn valid(self) -> bool {
        self.source.within_unit() && (1..=Self::MAX_EDGE).contains(&self.width)
            && (1..=Self::MAX_EDGE).contains(&self.height) && self.pixels() <= Self::MAX_PIXELS
    }

    fn capacity(count: usize) -> u64 { 4 * 1024 * 1024 / count.clamp(1, 2) as u64 }

    fn budgeted(self, count: usize) -> Self {
        let cap = Self::capacity(count);
        if self.pixels() <= cap { return self; }
        let scale = (cap as f64 / self.pixels() as f64).sqrt();
        let mut width = (f64::from(self.width) * scale) as u32;
        width = width.max(1);
        let mut height = ((f64::from(self.height) * f64::from(width) / f64::from(self.width)).round() as u32).max(1);
        while u64::from(width) * u64::from(height) > cap && width > 1 {
            width -= 1;
            height = ((f64::from(self.height) * f64::from(width) / f64::from(self.width)).round() as u32).max(1);
        }
        Self { width, height, ..self }
    }

    pub fn covers(self, wanted: Self, count: usize) -> bool {
        if !self.valid() || !wanted.valid() || self.pixels() > Self::capacity(count)
            || self.source.left > wanted.source.left || self.source.top > wanted.source.top
            || self.source.right < wanted.source.right || self.source.bottom < wanted.source.bottom
        { return false; }
        let required = wanted.budgeted(count);
        f64::from(self.width) * f64::from(wanted.source.width()) / f64::from(self.source.width())
            >= f64::from(required.width.saturating_sub(1).max(1))
            && f64::from(self.height) * f64::from(wanted.source.height()) / f64::from(self.source.height())
                >= f64::from(required.height.saturating_sub(1).max(1))
    }

    /// Stable, budgeted halo. Nearby pan demand can use an in-flight tile instead of
    /// forcing a new generation for every pixel.
    pub fn halo(self, count: usize) -> Option<Self> {
        if !self.valid() { return None; }
        let visible = self.budgeted(count);
        let cap = Self::capacity(count);
        let (w, h) = (f64::from(visible.width), f64::from(visible.height));
        let spare = (((w - h) * (w - h) + 4.0 * cap as f64).sqrt() - w - h) * 0.5;
        let steps = (192.0_f64.min(f64::from(Self::MAX_EDGE) - w)
            .min(f64::from(Self::MAX_EDGE) - h).min(spare) * 0.5).floor() as u32;
        let sx = w / f64::from(visible.source.width());
        let sy = h / f64::from(visible.source.height());
        for step in (1..=steps).rev().map(f64::from) {
            let x = (f64::from(visible.source.left) * sx / step).floor() * step - step;
            let y = (f64::from(visible.source.top) * sy / step).floor() * step - step;
            let source = Bounds::new(
                visible.source.left.min((x / sx).max(0.0) as f32),
                visible.source.top.min((y / sy).max(0.0) as f32),
                visible.source.right.max(((x + w + 2.0 * step) / sx).min(1.0) as f32),
                visible.source.bottom.max(((y + h + 2.0 * step) / sy).min(1.0) as f32),
            );
            if source == visible.source { return Some(visible); }
            let raw_w = (f64::from(source.right) - f64::from(source.left)) * sx;
            let raw_h = (f64::from(source.bottom) - f64::from(source.top)) * sy;
            let width = raw_w.ceil().max(1.0) as u32;
            let height = (f64::from(width) * raw_h / raw_w).round().max(1.0) as u32;
            let tile = Self { source, width, height };
            if tile.covers(self, count) { return Some(tile); }
        }
        Some(visible)
    }
}

impl PageGeometry {
    /// A detail request is useful only when the visible base is measurably upscaled.
    pub fn visible_detail(self, base_width: u32, base_height: u32, visible: Bounds) -> Option<TileRegion> {
        if base_width == 0 || base_height == 0 || !positive(self.scale) || !positive(self.full_height)
            || (self.scale / base_width as f32).max(self.scale * self.full_height / base_height as f32) <= 1.01
        { return None; }
        let area = visible.intersect(self.paper())?;
        let a = self.source_at(Point::new(area.left, area.top));
        let b = self.source_at(Point::new(area.right, area.bottom));
        let source = Bounds::new(a.x.min(b.x), a.y.min(b.y), a.x.max(b.x), a.y.max(b.y))
            .intersect(Bounds::new(self.source.left, self.source.top / self.full_height,
                self.source.right, self.source.bottom / self.full_height))?;
        let w = f64::from(source.width());
        let h = f64::from(source.height()) * f64::from(self.full_height);
        let aspect = h / w;
        let max = f64::from(TileRegion::MAX_EDGE);
        if !(1.0 / max..=max).contains(&aspect) { return None; }
        let cap = TileRegion::MAX_PIXELS as f64;
        let limit = max.min(max / aspect).min((cap / aspect).sqrt());
        let mut width = (w * f64::from(self.scale)).ceil().min(limit.floor()).max(1.0) as u32;
        loop {
            let height = (f64::from(width) * aspect).round().max(1.0) as u32;
            let region = TileRegion { source, width, height };
            if region.valid() { return Some(region); }
            if width == 1 { return None; }
            width -= 1;
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct TileTicket {
    scope: RenderScope,
    base: BaseTicket,
    stamp: u64,
    region: TileRegion,
}

impl TileTicket {
    pub fn scope(self) -> RenderScope { self.scope }
    pub fn base(self) -> BaseTicket { self.base }
    pub fn region(self) -> TileRegion { self.region }
}

#[derive(Clone, Copy, Debug, Default)]
struct RasterPage {
    pending: Option<BaseTicket>,
    base: Option<BaseTicket>,
    drawn: bool,
    failed: bool,
}

#[derive(Clone, Copy, Debug)]
struct DetailDemand {
    page: u32,
    wanted: TileRegion,
    pending: Option<TileTicket>,
    ready: Option<TileTicket>,
}

/// Admission and paint provenance only. The root owns bounded pixel leases and
/// should drop rejected pixels immediately. Inactive retained surfaces may paint
/// their already-admitted pixels; they cannot publish new work through this gate.
pub struct ReaderRasters {
    scope: RenderScope,
    active: bool,
    first_target: Option<u32>,
    first_painted: bool,
    binding: u64,
    pages: std::collections::HashMap<u32, RasterPage>,
    details: [Option<DetailDemand>; 2],
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum FirstPaint {
    Waiting,
    Failed,
    Drawn,
}

fn raster_stamp() -> u64 {
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);
    NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
        .expect("reader raster ticket space exhausted")
}

impl ReaderRasters {
    pub fn open(scope: RenderScope, first_target: u32) -> Self {
        Self {
            scope, active: true, first_target: Some(first_target), first_painted: false, binding: raster_stamp(),
            pages: std::collections::HashMap::new(), details: [None; 2],
        }
    }

    /// Width/zoom refinements keep drawable bases; appearance/margin changes pass
    /// retain_pixels=false. A new source lease never inherits pixels or draw proof.
    pub fn bind(&mut self, scope: RenderScope, active: bool, retain_pixels: bool, first_target: u32) {
        let new_source = self.scope.document != scope.document || self.scope.lease != scope.lease;
        if self.active != active || self.scope != scope || !retain_pixels
            || (!self.first_painted && self.first_target != Some(first_target))
        {
            self.binding = raster_stamp();
        }
        if new_source || !retain_pixels {
            self.pages.clear();
            self.first_target = Some(first_target);
            self.first_painted = false;
        } else if scope != self.scope || !active {
            self.pages.retain(|_, p| {
                p.pending = None;
                p.failed = false;
                p.base.is_some()
            });
        }
        if new_source || !retain_pixels || scope != self.scope || !active {
            self.details = [None; 2];
        }
        if !self.first_painted { self.first_target = Some(first_target); }
        self.scope = scope;
        self.active = active;
    }

    pub fn first_paint(&self) -> FirstPaint {
        if self.first_painted { FirstPaint::Drawn }
        else if self.first_target.and_then(|i| self.pages.get(&i)).is_some_and(|p| p.failed && p.base.is_none()) {
            FirstPaint::Failed
        } else { FirstPaint::Waiting }
    }

    pub fn base(&self, page: u32) -> Option<BaseTicket> { self.pages.get(&page)?.base }

    pub fn has_drawn(&self, page: u32) -> bool { self.pages.get(&page).is_some_and(|p| p.drawn) }

    /// Capture the actual visible draw submission; a retained pixel can be redrawn
    /// under a new binding without an earlier queued draw proving that binding.
    pub fn begin_draw(&self, base: BaseTicket) -> Option<DrawTicket> {
        (self.active && self.base(base.page) == Some(base)).then_some(DrawTicket { binding: self.binding, base })
    }

    /// The renderer, not the worker, acknowledges a completed draw of the exact base.
    /// Offscreen paint and retired draw callbacks cannot open the first-paint gate.
    pub fn mark_drawn(&mut self, draw: DrawTicket, on_screen: bool) -> bool {
        if !self.active || !on_screen || draw.binding != self.binding { return false; }
        let base = draw.base;
        let Some(page) = self.pages.get_mut(&base.page).filter(|p| p.base == Some(base)) else { return false; };
        page.drawn = true;
        if self.first_target == Some(base.page) {
            self.first_painted = true;
            self.first_target = None;
        }
        true
    }

    pub fn preferred_base(&self, reading: u32, visible: &[u32], upgrade: Option<u32>) -> Option<u32> {
        if !self.active { return None; }
        let blank = |page| self.pages.get(&page).is_none_or(|p| p.base.is_none() && !p.failed);
        let available = |page| self.pages.get(&page).is_none_or(|p| p.pending.is_none());
        if blank(reading) {
            return available(reading).then_some(reading);
        }
        if visible.iter().copied().any(blank) {
            return visible.iter().copied().find(|&page| blank(page) && available(page));
        }
        upgrade.filter(|&page| available(page))
    }

    pub fn begin_base(&mut self, page: u32) -> Option<BaseTicket> {
        if !self.active { return None; }
        let slot = self.pages.entry(page).or_default();
        if slot.pending.is_some() { return None; }
        let ticket = BaseTicket { scope: self.scope, page, stamp: raster_stamp() };
        slot.pending = Some(ticket);
        slot.failed = false;
        Some(ticket)
    }

    /// Drop a superseded width/zoom request without discarding the retained base.
    pub fn cancel_base(&mut self, ticket: BaseTicket) {
        if let Some(slot) = self.pages.get_mut(&ticket.page).filter(|p| p.pending == Some(ticket)) {
            slot.pending = None;
        }
    }

    /// Check a pending base before converting its worker-owned pixels for presentation.
    pub(crate) fn base_completion_current(&self, ticket: BaseTicket) -> bool {
        self.active && ticket.scope == self.scope
            && self.pages.get(&ticket.page).is_some_and(|slot| slot.pending == Some(ticket))
    }

    /// Only call with success after validating that the renderer returned usable pixels.
    pub fn finish_base(&mut self, ticket: BaseTicket, success: bool) -> bool {
        if !self.active || ticket.scope != self.scope { return false; }
        let Some(slot) = self.pages.get_mut(&ticket.page).filter(|p| p.pending == Some(ticket)) else {
            return false;
        };
        slot.pending = None;
        slot.failed = !success;
        if success {
            slot.base = Some(ticket);
            slot.drawn = false;
            for d in self.details.iter_mut().flatten().filter(|d| d.page == ticket.page) {
                d.pending = None;
                d.ready = None;
            }
        }
        true
    }

    /// Retire metadata together with the root's pixel lease; a late worker cannot reinsert it.
    pub fn evict(&mut self, page: u32) {
        self.pages.remove(&page);
        for d in self.details.iter_mut().flatten().filter(|d| d.page == page) {
            d.pending = None;
            d.ready = None;
        }
    }

    /// Requests ordered by visible priority; accepts at most two distinct valid pages.
    pub fn demand_tiles(&mut self, demands: &[(u32, TileRegion)]) {
        let mut next: [Option<DetailDemand>; 2] = [None; 2];
        if self.active {
            let mut count = 0;
            for &(page, wanted) in demands {
                if !wanted.valid() || next[..count].iter().flatten().any(|d| d.page == page) { continue; }
                next[count] = Some(DetailDemand { page, wanted, pending: None, ready: None });
                count += 1;
                if count == next.len() { break; }
            }
            for demand in next.iter_mut().flatten() {
                if let Some(old) = self.details.iter().flatten().find(|d| d.page == demand.page) {
                    demand.pending = old.pending.filter(|w| w.region.covers(demand.wanted, count));
                    demand.ready = old.ready.filter(|w| w.region.covers(demand.wanted, count));
                }
            }
        }
        self.details = next;
    }

    fn missing_visible_base(&self, visible: &[u32]) -> bool {
        visible.iter().any(|i| self.pages.get(i).is_none_or(|p| p.base.is_none() && !p.failed))
    }

    /// Blank visible bases take priority, including previously scheduled optional upgrades.
    pub fn begin_tile(&mut self, page: u32, visible: &[u32]) -> Option<TileTicket> {
        if !self.active || self.missing_visible_base(visible) {
            return None;
        }
        let slot = self.pages.get(&page)?;
        if slot.pending.is_some() { return None; }
        let base = slot.base?;
        let count = self.details.iter().flatten().count();
        let demand = self.details.iter_mut().flatten().find(|d| d.page == page)?;
        if demand.pending.is_some() || demand.ready.is_some() { return None; }
        let ticket = TileTicket { scope: self.scope, base, stamp: raster_stamp(), region: demand.wanted.halo(count)? };
        demand.pending = Some(ticket);
        Some(ticket)
    }

    /// Gate dispatch against current visible bases and the latest demand, not exact
    /// equality to the request's old viewport. If deferred, retain the ticket or
    /// call finish_tile with no pixels to release its pending slot.
    pub fn tile_allowed(&self, ticket: TileTicket, visible: &[u32]) -> bool {
        !self.missing_visible_base(visible) && self.tile_current(ticket)
    }

    fn tile_current(&self, ticket: TileTicket) -> bool {
        self.active && ticket.scope == self.scope
            && self.pages.get(&ticket.base.page).is_some_and(|p| p.base == Some(ticket.base) && p.pending.is_none())
            && self.details.iter().flatten().any(|d| d.pending == Some(ticket)
                && ticket.region.covers(d.wanted, self.details.iter().flatten().count()))
    }

    pub fn finish_tile(&mut self, ticket: TileTicket, actual: Option<TileRegion>) -> bool {
        let accept = actual == Some(ticket.region) && self.tile_current(ticket);
        if let Some(demand) = self.details.iter_mut().flatten().find(|d| d.pending == Some(ticket)) {
            demand.pending = None;
            if accept { demand.ready = Some(ticket); }
        }
        accept
    }

    pub fn tile(&self, page: u32) -> Option<TileTicket> {
        self.details.iter().flatten().find(|d| d.page == page)?.ready
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn input(mode: PageMode) -> LayoutInput {
        let window = Bounds::new(0.0, 0.0, 800.0, 600.0);
        LayoutInput {
            window, pane: window, mode, find: FindState::Closed,
            notes_open: false, portrait_notes: false, live_pages: true,
            chrome: ChromeFrame { shown: true, alpha: 1.0, running: false },
            painted_header: Some(Bounds::new(38.0, 40.0, 784.0, 96.0)),
            painted_dock: Some(Bounds::new(130.0, 512.0, 690.0, 576.0)),
            insets: WindowInsets {
                stable_bars: Insets { top: 40.0, bottom: 24.0, ..Insets::default() },
                visible_bars: Insets { top: 40.0, ..Insets::default() },
                cutout: Insets { left: 30.0, top: 36.0, right: 8.0, bottom: 10.0 },
                caption_top: 12.0, ime_bottom: 0.0,
            },
            metrics: ChromeMetrics { density: 1.0, header_height: 56.0, dock_height: 64.0 },
        }
    }

    fn page(page: u32, aspect: f32) -> PageMetrics { PageMetrics { page, crop: Bounds::UNIT, aspect } }

    fn near(a: f32, b: f32) { assert!((a - b).abs() < 0.002, "{a} != {b}"); }

    fn near_point(a: Point, b: Point) {
        near(a.x, b.x);
        near(a.y, b.y);
    }

    // NativeViewportPresentationTest: chrome animates over a stable Present fit.
    #[test]
    fn present_fit_does_not_breathe_and_dock_gutters_remain_exposed() {
        let mut i = input(PageMode::Present);
        let old = i.resolve().unwrap();
        assert_eq!(old.fit, Bounds::new(30.0, 104.0, 792.0, 504.0));
        assert_eq!(old.paint.bottom, old.display.bottom);
        let dock = Point::new(400.0, 550.0);
        let gutter = Point::new(90.0, 550.0);
        let contains = |layout: ReaderLayout, p| layout.exposed_bottom.into_iter().flatten().any(|r| r.contains(p));
        assert!(contains(old, gutter));
        assert!(!contains(old, dock));
        i.chrome = ChromeFrame { shown: false, alpha: 0.5, running: true };
        i.insets.visible_bars.top = 0.0;
        let outgoing = i.resolve().unwrap();
        assert!(outgoing.presentation_band_input);
        assert_eq!(outgoing.fit, old.fit);
        assert!(!contains(outgoing, dock));
        i.chrome.alpha = 0.0;
        let hidden = i.resolve().unwrap();
        assert_eq!(hidden.fit, old.fit);
        assert_eq!(hidden.paint, old.display);
        assert!(contains(hidden, dock));
    }

    // ReaderRasterChromeRunwayTest: physical cutout is reclaimable only by live
    // Normal pages, but captions, selection controls, and bottom cutout still clear.
    #[test]
    fn normal_hidden_cutout_does_not_change_the_raster_frame() {
        let mut i = input(PageMode::Normal);
        let shown = i.resolve().unwrap();
        i.chrome = Fullscreen::new(false).frame(0, 1.0);
        let hidden = i.resolve().unwrap();
        assert!(hidden.normal_cutout_reclaimed);
        assert_eq!(hidden.reading.top, 12.0);
        assert_eq!(hidden.reading.bottom, 590.0);
        assert_eq!(hidden.controls.top, 40.0);
        assert_eq!(hidden.fit, shown.fit);
        i.live_pages = false;
        assert_eq!(i.resolve().unwrap().reading.top, 36.0);
        i.live_pages = true;
        i.notes_open = true;
        i.portrait_notes = true;
        i.pane.bottom = 440.0;
        let notes = i.resolve().unwrap();
        assert_eq!(notes.reading.top, 104.0);
        assert_eq!(notes.reading.bottom, 440.0);
        assert!(!notes.normal_cutout_reclaimed);
    }

    #[test]
    fn find_floor_and_pane_local_ime_are_applied_once() {
        let mut i = input(PageMode::Normal);
        i.find = FindState::Pages;
        assert_eq!(i.resolve().unwrap().reading.bottom, 504.0);
        i.insets.ime_bottom = 250.0;
        assert_eq!(i.resolve().unwrap().reading.bottom, 350.0);
        i.mode = PageMode::Present;
        i.notes_open = true;
        i.portrait_notes = true;
        i.pane.bottom = 280.0;
        let layout = i.resolve().unwrap();
        assert_eq!(layout.display.bottom, 280.0);
        assert_eq!(layout.fit.bottom, 278.0);
    }

    // NativeDocumentChromeTest: logical retire, continuous reversal and single paint.
    #[test]
    fn interrupted_fade_retains_alpha_and_backing_excludes_bar() {
        let mut chrome = Fullscreen::new(true);
        let hidden = chrome.set_chrome(false, 10, 1.0);
        assert!(!hidden.shown && hidden.running && hidden.alpha == 1.0);
        let half = chrome.frame(90, 1.0);
        assert!(half.alpha > 0.0 && half.alpha < 0.5);
        assert_eq!(chrome.set_chrome(true, 90, 1.0).alpha, half.alpha);
        assert!(chrome.toggle(true, true, FindState::Closed, 100, 1.0).is_none());
        assert!(chrome.toggle(true, false, FindState::Pages, 100, 1.0).is_none());
        assert_eq!(chrome.frame(250, 1.0), Fullscreen::new(true).frame(250, 1.0));
        assert_eq!(chrome.set_chrome(false, 250, 0.0).alpha, 0.0);
        let backing = Bounds::new(0.0, 0.0, 800.0, 100.0);
        let bar = Bounds::new(40.0, 32.0, 760.0, 100.0);
        let clips = outside_overlay(backing, bar);
        assert!(clips.into_iter().flatten().all(|clip| clip.intersect(bar).is_none()));
        let area: f32 = clips.into_iter().flatten().map(|r| r.width() * r.height()).sum();
        assert_eq!(area + bar.width() * bar.height(), backing.width() * backing.height());
    }

    #[test]
    fn a_double_tap_undoes_only_its_own_tentative_reveal() {
        let mut chrome = Fullscreen::new(false);
        assert!(chrome.tap_up(7, 0, 1.0).unwrap().shown);
        assert!(chrome.double_tap(6, 60, 1.0).shown);
        let alpha = chrome.frame(60, 1.0).alpha;
        let frame = chrome.double_tap(7, 60, 1.0);
        assert!(!frame.shown && frame.alpha == alpha);
        assert!(chrome.tap_up(8, 80, 1.0).unwrap().shown);
        assert!(chrome.confirm_tap(8, 380, 1.0).shown);
        assert!(chrome.confirm_tap(8, 381, 1.0).shown);
        assert!(chrome.tap_up(9, 390, 1.0).is_none());
        assert!(!chrome.confirm_tap(9, 400, 1.0).shown);
    }

    // NativePageGeometryLegacyParityTest and NativeViewportDoubleTapTest.
    #[test]
    fn cropped_anchor_stays_under_zoom_and_pan_in_all_quarter_turns() {
        let mut page = page(1, 1.25);
        page.crop = Bounds::new(0.1, 0.2, 0.9, 0.8);
        let layout = input(PageMode::Normal).resolve().unwrap();
        let frame = PageFrame { layout, page, mode: PageMode::Normal, density: 1.0 };
        for rotation in 0..4 {
            let start = Placement { viewport: Viewport { zoom: 2.0, rotation, ..Viewport::default() }, origin: -340.0 };
            let focus = Point::new(450.0, 320.0);
            let source = frame.capture(start, focus).unwrap().source;
            let next = frame.transform(start, focus, Point::new(13.0, -7.0), 3.0, 8.0, [1_000.0]).unwrap();
            near_point(frame.geometry(next).unwrap().screen_at(source), Point::new(463.0, 313.0));
        }
    }

    #[test]
    fn normal_chrome_checkpoint_reprojects_a_pixel_inside_the_intersection() {
        let mut i = input(PageMode::Normal);
        i.chrome = Fullscreen::new(false).frame(0, 1.0);
        let layout = i.resolve().unwrap();
        let frame = PageFrame { layout, page: page(2, 1.25), mode: PageMode::Normal, density: 1.0 };
        let old = Placement { viewport: Viewport::default(), origin: -30.0 };
        i.chrome = Fullscreen::new(true).frame(0, 1.0);
        let next = i.resolve().unwrap();
        let (anchor, focus) = frame.shared_chrome_anchor(old, next, Point::new(400.0, 50.0)).unwrap();
        near(focus.y, 104.5);
        let new = PageFrame { layout: next, ..frame };
        let placed = new.restore(old.viewport, anchor, focus, 8.0, [1000.0]).unwrap();
        near_point(new.geometry(placed).unwrap().screen_at(anchor.source), focus);
    }

    #[test]
    fn present_slot_cannot_pan_into_the_next_page_at_zoom() {
        let frame = PageFrame { layout: input(PageMode::Present).resolve().unwrap(),
            page: page(3, 1.0), mode: PageMode::Present, density: 1.0 };
        let fit = Placement { viewport: Viewport::default(), origin: 30.0 };
        let paper = frame.geometry(fit).unwrap();
        assert_eq!(paper.slot_extent, 762.0);
        near(paper.paper().width(), 368.0);
        let zoom = Placement { viewport: Viewport { zoom: 4.0, ..Viewport::default() }, origin: 30.0 };
        let extent = frame.geometry(zoom).unwrap().slot_extent;
        let at_edge = frame.transform(zoom, Point::new(410.0, 300.0), Point::new(-30_000.0, 0.0), 4.0, 0.0, []).unwrap();
        assert_eq!(at_edge.origin, f64::from(30.0 - (extent - 762.0)));
        let reverse = frame.transform(at_edge, Point::new(410.0, 300.0), Point::new(0.25, 0.0), 4.0, 0.0, []).unwrap();
        assert_eq!(reverse.origin, at_edge.origin + 0.25);
    }

    #[test]
    fn normal_tail_clamps_and_reverses_from_placed_subpixel_position() {
        let frame = PageFrame { layout: input(PageMode::Normal).resolve().unwrap(),
            page: page(8, 0.5), mode: PageMode::Normal, density: 1.0 };
        let old = Placement { viewport: Viewport::default(), origin: 120.0 };
        let focus = Point::new(300.0, 250.0);
        let tail = frame.transform(old, focus, Point::new(0.0, -700.0), 1.0, 0.0, []).unwrap();
        assert_eq!(tail.origin, 104.0);
        let reverse = frame.transform(tail, focus, Point::new(0.0, 0.375), 1.0, 0.0, []).unwrap();
        assert_eq!(reverse.origin, 104.375);
    }

    // NativeViewportRestoreTest: the saved fraction waits for intrinsic geometry,
    // not for the raster; legacy center-based positions still wait for pixels.
    #[test]
    fn saved_fraction_uses_late_aspect_before_pixels() {
        let frame = PageFrame { layout: input(PageMode::Normal).resolve().unwrap(),
            page: page(8, f32::NAN), mode: PageMode::Normal, density: 1.0 };
        let saved = SavedPage { page: 8, fraction: 0.25, viewport: Viewport::default() };
        assert!(saved.place(frame, false, 8.0, [1000.0]).is_none());
        let frame = PageFrame { page: page(8, 1.25), ..frame };
        let placed = saved.place(frame, false, 8.0, [1000.0]).unwrap();
        assert_eq!(placed.origin, -148.0);
        assert_eq!(SavedPage::capture(frame, placed, 8.0), Some(saved));
        assert!(SavedPage { fraction: -1.0, ..saved }.place(frame, false, 8.0, [1000.0]).is_none());
    }

    fn owner(mode: PageMode, zoom: f32) -> CoastOwner {
        CoastOwner {
            motion: MotionOwner { document: 4, position_revision: 2, geometry_revision: 7 },
            mode, zoom, rotation: 0, device: 9,
        }
    }

    #[test]
    fn double_tap_and_zoom_tween_land_on_exact_owner_endpoint() {
        let viewport = Viewport { zoom: 1.5, ..Viewport::default() };
        assert_eq!(viewport.double_tap_zoom(), 2.0);
        assert_eq!(Viewport { zoom: 32.0, ..viewport }.step_zoom(true), None);
        let o = owner(PageMode::Present, 1.5).motion;
        let zoom = ZoomMotion::start(o, Point::new(800.0, 600.0), viewport, 2.0, 10).unwrap();
        assert_eq!(zoom.sample(o, 120, 1.0), Some((1.75, true)));
        assert_eq!(zoom.sample(o, 230, 1.0), Some((2.0, false)));
        assert!(zoom.sample(MotionOwner { position_revision: 3, ..o }, 230, 1.0).is_none());
    }

    fn release() -> FlingRelease {
        FlingRelease { velocity: Point::new(-1800.0, -900.0), velocity_samples: 3, moved: true,
            cancelled: false, selection_active: false, runway: AxisRunway { x: true, y: true },
            down_ms: 0, up_ms: 30 }
    }

    fn fling() -> FlingConfig {
        FlingConfig { density: 1.0, minimum_velocity: 50.0,
            maximum_velocity: 8_000.0, carry_timeout_ms: 300 }
    }

    // NativePageAnchorGestureTest: independent axes and deferred terminal sample.
    #[test]
    fn coast_defers_final_delta_and_retires_axes_independently() {
        let o = owner(PageMode::Present, 2.0);
        let mut coast = Coast::launch(o, fling(), release(), None).unwrap();
        let initial = coast.advance(o, 90, true);
        assert!(initial.delta.x < initial.delta.y && initial.delta.y < 0.0);
        let rebound = CoastOwner { motion: MotionOwner { geometry_revision: 8, ..o.motion }, ..o };
        let deferred = coast.advance(rebound, 10_000, false);
        assert!(deferred.running && deferred.delta == Point::default());
        coast.retire_axes(AxisRunway { x: false, y: true });
        let last = coast.advance(rebound, 10_000, true);
        assert!(!last.running && last.delta.x < 0.0 && last.delta.y == 0.0);
        assert_eq!(coast.advance(o, 10_001, true).delta, Point::default());
    }

    // NativePageAxisFlingTest: carry only same direction/same gesture and owner.
    #[test]
    fn same_direction_catch_carries_only_matching_axis_and_device() {
        let o = owner(PageMode::Normal, 2.0);
        let coast = Coast::launch(o, fling(), release(), None).unwrap();
        let c = coast.catch(o, 95, true, false, AxisRunway { x: true, y: false }).unwrap();
        let next = FlingRelease { down_ms: 95, up_ms: 135, ..release() };
        let mut caught = Coast::launch(o, fling(), next, Some(c)).unwrap();
        let mut bare = Coast::launch(o, fling(), next, None).unwrap();
        let a = caught.advance(o, 205, true).delta;
        let b = bare.advance(o, 205, true).delta;
        assert!(a.x < b.x);
        assert_eq!(a.y, b.y);
        let other = Coast::launch(o, fling(), release(), None).unwrap();
        assert!(other.catch(CoastOwner { device: 8, ..o }, 95, true, false, next.runway).is_none());
        assert!(Coast::launch(o, fling(), FlingRelease { velocity_samples: 2, ..next }, None).is_none());
    }

    fn raster_scope() -> RenderScope { RenderScope { document: 1, lease: 2, generation: 3 } }

    fn raster() -> (ReaderRasters, BaseTicket) {
        let mut gate = ReaderRasters::open(raster_scope(), 6);
        let base = gate.begin_base(6).unwrap();
        assert!(gate.finish_base(base, true));
        (gate, base)
    }

    fn region(left: f32, top: f32) -> TileRegion {
        TileRegion { source: Bounds::new(left, top, left + 0.25, top + 0.25), width: 640, height: 640 }
    }

    // ReaderOpenAdmissionOrderTest and ReaderVisiblePageEvidenceTest.
    #[test]
    fn first_paint_requires_the_active_draw_of_the_current_base_not_publication() {
        let (mut gate, base) = raster();
        assert_eq!(gate.first_paint(), FirstPaint::Waiting);
        let draw = gate.begin_draw(base).unwrap();
        assert!(!gate.mark_drawn(draw, false));
        let next = gate.begin_base(6).unwrap();
        assert!(!gate.base_completion_current(base));
        assert!(gate.base_completion_current(next));
        assert_eq!(gate.base(6), Some(base));
        assert!(gate.finish_base(next, true));
        assert!(!gate.base_completion_current(next));
        assert!(!gate.mark_drawn(draw, true));
        let draw = gate.begin_draw(next).unwrap();
        gate.bind(raster_scope(), false, true, 6);
        gate.bind(raster_scope(), true, true, 6);
        assert!(!gate.mark_drawn(draw, true));
        assert!(gate.mark_drawn(gate.begin_draw(next).unwrap(), true));
        assert_eq!(gate.first_paint(), FirstPaint::Drawn);
    }

    #[test]
    fn terminal_first_base_failure_is_reported_without_certifying_a_neighbor() {
        let mut gate = ReaderRasters::open(raster_scope(), 6);
        let failed = gate.begin_base(6).unwrap();
        assert!(gate.finish_base(failed, false));
        assert_eq!(gate.first_paint(), FirstPaint::Failed);
        let neighbor = gate.begin_base(7).unwrap();
        assert!(gate.finish_base(neighbor, true));
        let draw = gate.begin_draw(neighbor).unwrap();
        assert!(gate.mark_drawn(draw, true));
        assert_eq!(gate.first_paint(), FirstPaint::Failed);
        gate.bind(raster_scope(), true, true, 7);
        assert_eq!(gate.first_paint(), FirstPaint::Waiting);
        let draw = gate.begin_draw(neighbor).unwrap();
        assert!(gate.mark_drawn(draw, true));
        assert_eq!(gate.first_paint(), FirstPaint::Drawn);
    }

    #[test]
    fn missing_visible_base_has_priority_over_refinement_and_detail() {
        let (mut gate, _) = raster();
        gate.demand_tiles(&[(6, region(0.25, 0.25))]);
        assert_eq!(gate.preferred_base(6, &[6, 7], Some(6)), Some(7));
        assert!(gate.begin_tile(6, &[6, 7]).is_none());
        let next = gate.begin_base(7).unwrap();
        assert_eq!(gate.preferred_base(6, &[6, 7], Some(6)), None);
        assert!(gate.finish_base(next, false));
        assert!(gate.begin_tile(6, &[6, 7]).is_some());
    }

    // ReaderPdfSourceStateTest: A->B reuses a halo; A->B->C rejects already entered work.
    #[test]
    fn late_tile_reuses_only_covering_latest_demand_and_only_for_the_exact_base() {
        let (mut gate, old_base) = raster();
        let a = region(0.25, 0.25);
        let b = region(0.259, 0.253);
        let c = region(0.675, 0.64);
        gate.demand_tiles(&[(6, a)]);
        let work = gate.begin_tile(6, &[6]).unwrap();
        gate.demand_tiles(&[(6, b)]);
        assert!(!gate.tile_allowed(work, &[6, 7]));
        assert!(gate.tile_allowed(work, &[6]));
        assert!(gate.finish_tile(work, Some(work.region())));
        gate.demand_tiles(&[(6, a)]);
        assert_eq!(gate.tile(6), Some(work));
        gate.demand_tiles(&[(6, c)]);
        let old = gate.begin_tile(6, &[6]).unwrap();
        gate.demand_tiles(&[(6, a)]);
        assert!(!gate.finish_tile(old, Some(old.region())));
        let old = gate.begin_tile(6, &[6]).unwrap();
        let next_base = gate.begin_base(6).unwrap();
        assert!(!gate.tile_allowed(old, &[6]));
        assert!(gate.finish_base(next_base, true));
        assert_ne!(gate.base(6), Some(old_base));
        assert!(!gate.finish_tile(old, Some(old.region())));
    }

    #[test]
    fn lease_and_budget_changes_retire_incompatible_results() {
        let (mut gate, base) = raster();
        let large = TileRegion { source: Bounds::UNIT, width: 2048, height: 2048 };
        gate.demand_tiles(&[(6, large)]);
        let tile = gate.begin_tile(6, &[6]).unwrap();
        assert!(gate.finish_tile(tile, Some(tile.region())));
        gate.demand_tiles(&[(6, large), (7, large)]);
        assert!(gate.tile(6).is_none());
        let later = gate.begin_tile(6, &[6]).unwrap();
        let replacement = gate.begin_base(7).unwrap();
        gate.bind(RenderScope { lease: 10, ..raster_scope() }, true, true, 6);
        assert_eq!(gate.base(6), None);
        assert!(gate.begin_draw(base).is_none());
        assert!(!gate.finish_tile(later, Some(later.region())));
        assert!(!gate.finish_base(replacement, true));
    }

    #[test]
    fn detail_is_normalized_after_crop_and_rotation_and_keeps_raster_budget() {
        let mut p = page(1, 1.33);
        p.crop = Bounds::new(0.1, 0.2, 0.82, 0.9);
        let frame = PageFrame { layout: input(PageMode::Normal).resolve().unwrap(),
            page: p, mode: PageMode::Normal, density: 1.0 };
        let pose = Viewport { zoom: 5.0, rotation: 1, ..Viewport::default() };
        let geo = frame.geometry(Placement { viewport: pose, origin: -1100.0 }).unwrap();
        let tile = geo.visible_detail(800, 1000, frame.layout.reading).unwrap();
        assert!(tile.valid());
        assert_eq!(tile.source.intersect(p.crop).unwrap(), tile.source);
        assert!(tile.halo(2).unwrap().covers(tile, 2));
        assert!(geo.visible_detail(40000, 40000, frame.layout.reading).is_none());
    }
}
