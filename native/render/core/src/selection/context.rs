//! Point-addressed fine geometry without enlarging the ordinary page receipt.
use super::*;
const RADIUS: u32 = 128;
pub const MASK_BYTES: usize = 512;
pub const CONTEXT_HEADER: usize = 36 + MASK_BYTES;
const LIMIT: &str = "Selection range exceeds limit";

pub struct SelectionContext {
    pub origin: u32,
    pub total: u32,
    pub windows: [(u32, u32); 2],
    pub width: f32,
    pub height: f32,
    pub outside: [u8; MASK_BYTES],
    pub page: PageText,
}
#[derive(Clone, Copy)]
struct Hit { segment: u32, from: u32, until: u32, distance: f64, center: f64 }
struct Cluster {
    from: u32,
    until: u32,
    text: String,
    overflow: bool,
    bounds: Option<Rect>,
    coarse: Option<Rect>,
    rtl: Option<bool>,
    mixed: bool,
    whitespace: bool,
}
struct ContextSink {
    width: f64,
    height: f64,
    points: [[f64; 2]; 2],
    hits: [Option<Hit>; 2],
    range: Option<(u32, u32)>,
    windows: [(u32, u32); 2],
    covered: [(u32, u32); 2],
    segment: u32,
    selected_segment: u32,
    offset: u32,
    pending: u32,
    cluster: Option<Cluster>,
    scratch: String,
    group: Option<TextBox>,
    group_fine: bool,
    origin: Option<u32>,
    captured_until: u32,
    page: PageText,
    outside: [u8; MASK_BYTES],
    error: Option<String>,
}
impl ContextSink {
    fn new(width: f64, height: f64, points: [[f64; 2]; 2]) -> Result<Self, String> {
        super::super::fit(width, height, 128)?;
        if width > f64::from(f32::MAX) || height > f64::from(f32::MAX) {
            return Err("Invalid selection page dimensions".into());
        }
        if points.into_iter().flatten().any(|n| !n.is_finite() || !(0.0..=1.0).contains(&n)) {
            return Err("Invalid selection coordinates".into());
        }
        Ok(Self { width, height, points, hits: [None, None], range: None,
            windows: [(0, 0); 2], covered: [(u32::MAX, 0); 2], segment: 0, selected_segment: 0, offset: 0, pending: 0,
            cluster: None, scratch: String::new(), group: None, group_fine: false, origin: None, captured_until: 0,
            page: PageText::default(), outside: [0; MASK_BYTES], error: None })
    }
    fn collecting(&self, hits: [Hit; 2]) -> Result<Self, String> {
        let mut out = Self::new(self.width, self.height, self.points)?;
        if hits[0].segment != hits[1].segment { return Err("Selection crosses omitted chart text".into()); }
        out.selected_segment = hits[0].segment;
        out.windows = hits.map(|h| (h.from.saturating_sub(RADIUS), h.until.saturating_add(RADIUS)));
        out.range = Some((out.windows[0].0.min(out.windows[1].0),
            out.windows[0].1.max(out.windows[1].1)));
        Ok(out)
    }
    fn normalized(&self, rect: Rect) -> Option<Rect> {
        if ![rect.x0, rect.y0, rect.x1, rect.y1].into_iter().all(f64::is_finite) { return None; }
        let r = Rect::new(rect.x0.max(0.0), rect.y0.max(0.0), rect.x1.min(self.width), rect.y1.min(self.height));
        (r.width() > 0.0 && r.height() > 0.0).then_some(Rect::new(
            r.x0 / self.width, r.y0 / self.height, r.x1 / self.width, r.y1 / self.height))
    }
    fn bounds(rect: Rect) -> [f32; 4] { [rect.x0 as f32, rect.y0 as f32, rect.x1 as f32, rect.y1 as f32] }
    fn budget(&mut self) {
        let count = self.page.boxes.len() + self.page.glyphs.len() + usize::from(self.group.is_some());
        if self.page.text.len() > TEXT_LIMIT || count > BOX_LIMIT
            || CONTEXT_HEADER + HEADER_BYTES + self.page.text.len() + count * BOX_BYTES > WIRE_LIMIT {
            self.error = Some(LIMIT.into());
        }
    }
    fn mark_outside(&mut self, r: Rect) {
        // Inclusive cells are deliberately conservative at shared glyph/window edges.
        let cell = |n: f64| ((n * 64.0).floor() as usize).min(63);
        for y in cell(r.y0)..=cell(r.y1) {
            for x in cell(r.x0)..=cell(r.x1) {
                let bit = y * 64 + x;
                self.outside[bit / 8] |= 1 << (bit % 8);
            }
        }
    }
    fn finish_group(&mut self) {
        if let Some(group) = self.group.take() {
            self.page.boxes.push(group);
            self.budget();
        }
    }
    fn commit(&mut self) {
        let Some(mut cluster) = self.cluster.take() else { return };
        self.commit_cluster(&cluster);
        cluster.text.clear();
        self.scratch = cluster.text;
    }
    fn commit_cluster(&mut self, c: &Cluster) {
        if self.error.is_some() { return; }
        let rtl = if c.mixed { None } else { c.rtl };
        let Some((from, until)) = self.range else {
            if let Some(r) = c.bounds {
                for (index, p) in self.points.iter().enumerate() {
                    let dx = (r.x0 - p[0]).max(0.0).max(p[0] - r.x1) * self.width;
                    let dy = (r.y0 - p[1]).max(0.0).max(p[1] - r.y1) * self.height;
                    let distance = dx * dx + dy * dy;
                    let cx = ((r.x0 + r.x1) / 2.0 - p[0]) * self.width;
                    let cy = ((r.y0 + r.y1) / 2.0 - p[1]) * self.height;
                    let hit = Hit { segment: self.segment, from: c.from, until: c.until, distance, center: cx * cx + cy * cy };
                    if self.hits[index].is_none_or(|old| distance < old.distance
                        || distance == old.distance && hit.center < old.center) { self.hits[index] = Some(hit); }
                }
            }
            return;
        };
        if self.segment != self.selected_segment {
            if let Some(rect) = c.bounds { self.mark_outside(rect); }
            return;
        }
        let in_windows = self.windows.map(|(a, b)| c.from < b && c.until > a);
        let fine = in_windows.into_iter().any(|v| v);
        if !fine && let Some(bounds) = c.bounds { self.mark_outside(bounds); }
        if c.from >= until || c.until <= from { return; }
        if c.overflow { self.error = Some(LIMIT.into()); return; }
        if self.origin.is_none() { self.captured_until = c.from; }
        let origin = *self.origin.get_or_insert(c.from);
        let start = c.from - origin;
        let end = c.until - origin;
        if self.captured_until != c.from {
            self.error = Some("Selection context is not contiguous".into()); return;
        }
        if self.page.text.len() + c.text.len() > TEXT_LIMIT { self.error = Some(LIMIT.into()); return; }
        self.page.text.push_str(&c.text);
        self.captured_until = c.until;
        for (index, included) in in_windows.into_iter().enumerate() {
            if included {
                self.covered[index].0 = self.covered[index].0.min(start);
                self.covered[index].1 = self.covered[index].1.max(end);
            }
        }
        if c.whitespace || fine != self.group_fine { self.finish_group(); }
        self.group_fine = fine;
        if let Some(rect) = c.coarse {
            if let Some(group) = self.group.as_mut() {
                group.end = end;
                group.bounds[0] = group.bounds[0].min(rect.x0 as f32);
                group.bounds[1] = group.bounds[1].min(rect.y0 as f32);
                group.bounds[2] = group.bounds[2].max(rect.x1 as f32);
                group.bounds[3] = group.bounds[3].max(rect.y1 as f32);
                if group.resolved_rtl != rtl { group.resolved_rtl = None; }
            } else {
                self.group = Some(TextBox { start, end, bounds: Self::bounds(rect), resolved_rtl: rtl });
            }
        }
        if fine && let Some(rect) = c.bounds {
            self.page.glyphs.push(TextBox { start, end, bounds: Self::bounds(rect), resolved_rtl: rtl });
        }
        self.budget();
    }
    fn raw(&mut self, text: &str, rect: Option<Rect>, glyph: Option<Rect>, rtl: Option<bool>) {
        if self.error.is_some() || text.is_empty() { return; }
        let length = text.encode_utf16().count() as u32;
        let Some(until) = self.offset.checked_add(length) else { self.error = Some(LIMIT.into()); return };
        let collecting = self.range.is_some();
        if self.cluster.is_none() {
            self.cluster = Some(Cluster { from: self.offset, until: self.offset,
                text: std::mem::take(&mut self.scratch), overflow: false,
                bounds: None, coarse: None, rtl, mixed: false, whitespace: true });
        }
        let c = self.cluster.as_mut().unwrap();
        c.until = until;
        c.whitespace &= text.chars().all(|ch| ch.is_whitespace() || bidi_control(ch));
        if collecting {
            if c.text.len() + text.len() <= TEXT_LIMIT { c.text.push_str(text); } else { c.overflow = true; }
        }
        if let Some(r) = glyph { c.bounds = Some(c.bounds.map_or(r, |old| old.union(r))); }
        if let Some(r) = rect { c.coarse = Some(c.coarse.map_or(r, |old| old.union(r))); }
        if c.rtl != rtl { c.mixed = true; }
        self.offset = until;
    }
    fn separators(&mut self) {
        if self.pending == 0 { return; }
        self.commit(); self.finish_group();
        for _ in 0..std::mem::take(&mut self.pending) {
            self.raw("\n", None, None, None); self.commit();
        }
    }
    fn finish_stream(&mut self) {
        self.commit(); self.finish_group();
        // Same authored trailing-empty-paragraph rule as the ordinary collector.
        self.pending = self.pending.saturating_sub(1);
        self.separators();
    }
    fn finish(mut self) -> Result<SelectionContext, String> {
        self.finish_stream();
        if let Some(error) = self.error { return Err(error); }
        let origin = self.origin.ok_or("No selectable text at this position")?;
        if self.page.glyphs.is_empty() || self.covered.iter().any(|(a, b)| a >= b) {
            return Err("No selectable text at this position".into());
        }
        self.page.complete &= origin == 0 && self.captured_until == self.offset;
        Ok(SelectionContext { origin, total: self.offset, windows: self.covered,
            width: self.width as f32, height: self.height as f32, outside: self.outside, page: self.page })
    }
}
impl Sink for ContextSink {
    fn needs_clusters(&self) -> bool { true }
    fn full(&self) -> bool { self.error.is_some() }
    fn partial(&mut self) { self.page.complete = false; }
    fn omitted_text(&mut self) {
        self.flush();
        self.partial();
        self.segment = self.segment.saturating_add(1);
    }
    fn append(&mut self, text: &str, _: usize) -> Option<u32> {
        self.separators(); self.commit(); self.finish_group();
        let from = self.offset;
        // Source-only controls/generated separators cannot claim measured geometry.
        for ch in text.chars() {
            let mut bytes = [0u8; 4];
            self.raw(ch.encode_utf8(&mut bytes), None, None, None); self.commit();
        }
        Some(from)
    }
    fn cluster_boundary(&mut self) { self.commit(); }
    fn flush(&mut self) { self.commit(); self.finish_group(); }
    fn paragraph_end(&mut self) { self.flush(); self.pending = self.pending.saturating_add(1); }
    fn part_with_glyph(&mut self, text: &str, rect: Rect, rtl: Option<bool>, glyph: Option<Rect>) {
        self.separators();
        let whitespace = text.chars().all(|ch| ch.is_whitespace() || bidi_control(ch));
        let coarse = self.normalized(rect);
        let glyph = glyph.and_then(|r| self.normalized(r));
        if !whitespace && coarse.is_none() { self.partial(); return; }
        if rect.x0 < 0.0 || rect.y0 < 0.0 || rect.x1 > self.width || rect.y1 > self.height { self.partial(); }
        self.raw(text, if whitespace { None } else { coarse }, glyph, rtl);
    }
}
fn collect(mut seek: ContextSink, mut visit: impl FnMut(&mut ContextSink) -> Result<(), String>)
    -> Result<SelectionContext, String> {
    visit(&mut seek)?;
    seek.finish_stream();
    if let Some(error) = seek.error.as_ref() { return Err(error.clone()); }
    let hits = [seek.hits[0].ok_or("No selectable text at this position")?,
        seek.hits[1].ok_or("No selectable text at this position")?];
    let mut selected = seek.collecting(hits)?;
    visit(&mut selected)?;
    selected.finish()
}
pub fn word_context(doc: &wordcraft_doc::Document, page: &wordcraft_layout::Page,
    points: [[f64; 2]; 2], check: &mut impl FnMut() -> Result<(), String>) -> Result<SelectionContext, String> {
    collect(ContextSink::new(page.w as f64, page.h as f64, points)?,
        |sink| visit_word(doc, page, sink, check))
}
pub fn slide_context(pres: &Presentation, index: usize, points: [[f64; 2]; 2],
    check: &mut impl FnMut() -> Result<(), String>) -> Result<SelectionContext, String> {
    let placed = deckcraft_render::place_slide_text(pres, index, check)?;
    collect(ContextSink::new(pres.slide_size.width, pres.slide_size.height, points)?,
        |sink| visit_slide(pres, index, &placed, sink, check))
}
pub fn context_wire(result: Result<SelectionContext, String>, page: u32, pages: u32) -> Vec<u8> {
    let mut out = b"ZFS1".to_vec();
    let (origin, total, windows, width, height, outside, text) = match result {
        Ok(data) => (data.origin, data.total, data.windows, data.width, data.height, data.outside, Ok(data.page)),
        Err(error) => (0, 0, [(0, 0); 2], 0.0, 0.0, [0; MASK_BYTES], Err(error)),
    };
    for n in [origin, total, windows[0].0, windows[0].1, windows[1].0, windows[1].1] {
        out.extend_from_slice(&n.to_le_bytes());
    }
    out.extend_from_slice(&width.to_le_bytes()); out.extend_from_slice(&height.to_le_bytes());
    out.extend_from_slice(&outside); out.extend(wire(text, page, pages));
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn character(sink: &mut ContextSink, text: &str, rect: Rect, rtl: bool) {
        sink.cluster_boundary();
        sink.part_with_glyph(text, rect, Some(rtl), Some(rect));
    }
    #[test]
    fn context_reaches_past_text_and_fine_prefix_without_raising_receipt_limits() {
        let points = [[0.5, 39_999.5 / 40_001.0]; 2];
        // Keep the 40,000-character workload inside the reader's page-size contract.
        assert!(ContextSink::new(10.0, 40_001.0, points).is_err());
        let context = collect(ContextSink::new(10.0, 10_000.25, points).unwrap(), |sink| {
            for n in 0..40_000 {
                character(sink, "a", Rect::new(1.0, n as f64 * 0.25, 9.0, (n as f64 + 0.8) * 0.25), false);
                sink.flush();
            }
            Ok(())
        }).unwrap();
        assert!(context.origin > TEXT_LIMIT as u32);
        assert_eq!(context.total, 40_000);
        assert!(!context.page.complete);
        assert_eq!(context.origin + context.page.text.encode_utf16().count() as u32, context.total);
        assert!(context.page.glyphs.len() > 100);
        assert!(context.page.boxes.len() + context.page.glyphs.len() <= BOX_LIMIT);
        assert!(context_wire(Ok(context), 0, 1).len() <= WIRE_LIMIT);
    }
    #[test]
    fn long_word_fine_window_keeps_measured_clusters_and_unseen_ink_cache_mask() {
        let points = [[4500.5 / 5001.0, 0.5]; 2];
        let context = collect(ContextSink::new(5001.0, 10.0, points).unwrap(), |sink| {
            for n in 0..5000 {
                character(sink, "x", Rect::new(n as f64, 2.0, n as f64 + 1.0, 8.0), false);
            }
            sink.flush();
            // A later, outside-window character overlaps the selected region.
            character(sink, "z", Rect::new(4500.0, 2.0, 4501.0, 8.0), false);
            Ok(())
        }).unwrap();
        assert_eq!(context.total, 5001);
        assert!(context.origin > 4000);
        let chosen = context.page.glyphs.iter().find(|b| b.start + context.origin == 4500).unwrap();
        assert_eq!(chosen.end - chosen.start, 1);
        assert_eq!(chosen.bounds, [4500.0 / 5001.0, 0.2, 4501.0 / 5001.0, 0.8]);
        let bit = 32 * 64 + (points[0][0] * 64.0) as usize;
        assert_ne!(context.outside[bit / 8] & (1 << (bit % 8)), 0);
        assert!(context_wire(Ok(context), 0, 1).len() <= WIRE_LIMIT);
    }
    #[test]
    fn context_boundaries_keep_whole_combining_clusters_and_reject_oversize_copy() {
        let cluster = format!("a{}", "\u{301}".repeat(300));
        let points = [[0.5, 0.5]; 2];
        let context = collect(ContextSink::new(1000.0, 10.0, points).unwrap(), |sink| {
            for n in 0..200 { character(sink, "p", Rect::new(n as f64, 2.0, n as f64 + 1.0, 8.0), false); }
            sink.flush();
            character(sink, &cluster, Rect::new(450.0, 2.0, 550.0, 8.0), false);
            for n in 600..800 { character(sink, "q", Rect::new(n as f64, 2.0, n as f64 + 1.0, 8.0), false); }
            Ok(())
        }).unwrap();
        let from = 200 - context.origin as usize;
        let units: Vec<_> = context.page.text.encode_utf16().collect();
        assert_eq!(String::from_utf16(&units[from..from + 301]).unwrap(), cluster);
        let glyph = context.page.glyphs.iter().find(|b| b.start + context.origin == 200).unwrap();
        assert_eq!(glyph.end - glyph.start, 301);
        let spaced = collect(ContextSink::new(10.0, 10.0, points).unwrap(), |sink| {
            sink.cluster_boundary();
            sink.part_with_glyph(" ", Rect::new(1.0, 1.0, 9.0, 9.0), Some(false), Some(Rect::new(1.0, 1.0, 9.0, 9.0)));
            sink.part_with_glyph("\u{301}", Rect::new(1.0, 1.0, 9.0, 9.0), Some(false), Some(Rect::new(1.0, 1.0, 9.0, 9.0)));
            Ok(())
        }).unwrap();
        assert_eq!(spaced.page.text, " \u{301}");
        assert_eq!(spaced.page.glyphs.len(), 1);
        assert_eq!((spaced.page.glyphs[0].start, spaced.page.glyphs[0].end), (0, 2));
        let huge = format!("a{}", "\u{301}".repeat(TEXT_LIMIT / 2 + 1));
        let result = collect(ContextSink::new(10.0, 10.0, points).unwrap(), |sink| {
            character(sink, &huge, Rect::new(1.0, 1.0, 9.0, 9.0), false); Ok(())
        });
        assert_eq!(result.err().unwrap(), LIMIT);
        assert!(context_wire(Err(LIMIT.into()), 0, 0).len() <= WIRE_LIMIT);
    }
    #[test]
    fn context_preserves_authored_separators_direction_and_cancellation() {
        let points = [[0.2, 0.5], [0.8, 0.5]];
        let context = collect(ContextSink::new(10.0, 10.0, points).unwrap(), |sink| {
            character(sink, "א", Rect::new(1.0, 1.0, 3.0, 9.0), true);
            sink.paragraph_end(); sink.paragraph_end();
            character(sink, "B", Rect::new(7.0, 1.0, 9.0, 9.0), false);
            sink.paragraph_end(); sink.paragraph_end();
            Ok(())
        }).unwrap();
        assert_eq!(context.page.text, "א\n\nB\n");
        assert!(context.page.complete);
        assert_eq!(context.page.glyphs[0].resolved_rtl, Some(true));
        assert_eq!(context.page.glyphs[1].resolved_rtl, Some(false));
        let result = collect(ContextSink::new(10.0, 10.0, points).unwrap(), |_| Err("CANCELLED".into()));
        assert_eq!(result.err().unwrap(), "CANCELLED");
    }
}
