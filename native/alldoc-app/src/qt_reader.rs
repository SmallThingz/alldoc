//! Page the original immutable block using Qt's full-document line boxes.
//! Painting keeps the identical full text, including bidi and isolate context.
use std::ops::Range;
use native_ui::{IRect, dsl::{ActionId, ParagraphAlignment, ParagraphBaseDirection, ParagraphDeclaration, ParagraphStyleKey}, qt::{Error, ParagraphLineMap}};
use smallthingz_native_ui::alldoc::{ReaderAction, ReaderActions, ReaderPalette, ReaderSectionLayout, ReaderText};

pub(super) type Key = (i32, i32, i32);
pub(super) fn declaration(text: &str, pixels: i32) -> ParagraphDeclaration<'_> {
    ParagraphDeclaration::new(text, ParagraphStyleKey { family: "Sans Serif", size_px: pixels as f32, language: "und" },
        ParagraphAlignment::Start, native_ui::layout::LayoutDirection::LeftToRight, ParagraphBaseDirection::Auto)
}
pub(super) fn body_bounds(layout: &ReaderSectionLayout<'_>, back: ActionId, palette: ReaderPalette<'_>) -> IRect {
    let result = std::cell::Cell::new(IRect::new(0, 0, 0, 0));
    layout.with_body_node(ReaderText { scope: "", status: "", body: "" },
        ReaderActions { back: ReaderAction { label: "Back to Home", action: back.0, enabled: true }, paging: None },
        palette, |bounds, _| { result.set(bounds); native_ui::ui!(text(bounds, None, "")) }, |_| ());
    result.get()
}
#[derive(PartialEq, Eq)]
struct Page { bytes: Range<usize>, top: i32, height: i32 }
pub(super) struct Fit {
    key: Key, block: usize, height: i32, pages: Vec<Page>, anchor: Option<usize>,
    unavailable: bool,
}
impl Fit {
    pub(super) fn prepare(prior: &mut Option<Self>, key: Key, block: usize, byte: usize,
        text: &str, measured: Result<ParagraphLineMap, Error>) {
        let mut pages = Vec::new();
        let mut full_height = 0;
        let mut unavailable = key.0 <= 0 || key.1 <= 0;
        if let Ok(map) = measured {
            full_height = map.height;
            let mut lines = map.lines.iter().peekable();
            while let Some(first) = lines.peek().copied() {
                let start = first.start_bytes;
                let top = first.top;
                let mut end = start;
                let mut bottom = top;
                while let Some(line) = lines.peek().copied() {
                    if !line.fits_width || line.bottom.saturating_sub(top) > key.1 { break; }
                    end = line.consumed_bytes;
                    bottom = line.bottom;
                    lines.next();
                }
                if bottom <= top {
                    pages.push(Page { bytes: start..start, top, height: 0 });
                    break; // Do not consume a clipped line or skip its source.
                }
                pages.push(Page { bytes: start..end, top, height: bottom - top });
            }
        } else { unavailable = true; }
        if pages.is_empty() { unavailable = true; pages.push(Page { bytes: byte..byte, top: 0, height: 0 }); }
        // Keep an exact empty-line page only while the native geometry agrees.
        // Re-measure on presentation, so font/device changes cannot reuse cuts.
        let anchor = prior.as_ref().filter(|old| old.key == key && old.block == block && old.pages == pages)
            .and_then(|old| old.anchor);
        // Native offsets are checked by the shared adapter. This additionally
        // protects the app's original UTF-8 and EGC contract at page boundaries.
        let mut boundaries = unicode_segmentation::UnicodeSegmentation::grapheme_indices(text, true)
            .map(|(i, _)| i).chain([text.len()]).peekable();
        for target in pages.iter().flat_map(|page| [page.bytes.start, page.bytes.end]) {
            while boundaries.peek().is_some_and(|&at| at < target) { boundaries.next(); }
            if boundaries.peek() != Some(&target) { unavailable = true; break; }
        }
        *prior = Some(Self { key, block, height: full_height, pages, anchor, unavailable });
    }
    pub(super) fn unavailable(&self) -> bool { self.unavailable }
    pub(super) fn failure_message(&self) -> &'static str {
        if self.unavailable && self.key.0 > 0 && self.key.1 > 0 {
            "Text measurement unavailable; go Back."
        } else { "Text does not fit this viewport; resize or go Back." }
    }
    pub(super) fn pixels(&self) -> i32 { self.key.2 }
    pub(super) fn reset_anchor(&mut self) { self.anchor = None; }
    fn index(&self, block: usize, byte: usize) -> Option<usize> {
        if block != self.block { return None; }
        Some(self.anchor.unwrap_or_else(|| if byte == 0 { 0 } else {
            self.pages.partition_point(|p| p.bytes.end <= byte).min(self.pages.len() - 1)
        }))
    }
    pub(super) fn page_info(&self, block: usize, byte: usize) -> (Range<usize>, bool, bool) {
        let Some(i) = self.index(block, byte) else { return (byte..byte, false, false); };
        if self.unavailable { return (byte..byte, false, false); }
        (self.pages[i].bytes.clone(), i > 0, i + 1 < self.pages.len())
    }
    pub(super) fn blocked(&self, block: usize, byte: usize) -> bool {
        self.unavailable || self.index(block, byte).is_none_or(|i| self.pages[i].height == 0)
    }
    pub(super) fn step(&mut self, block: usize, byte: usize, forward: bool) -> Option<usize> {
        let Some(i) = self.index(block, byte) else { return Some(byte); };
        if self.unavailable || (forward && self.blocked(block, byte)) { return Some(byte); }
        let next = if forward { (i + 1 < self.pages.len()).then_some(i + 1)? } else { i.checked_sub(1)? };
        self.anchor = Some(next);
        Some(self.pages[next].bytes.start)
    }
    pub(super) fn crop(&self, block: usize, byte: usize) -> Option<(i32, i32, i32)> {
        if self.blocked(block, byte) { return None; }
        let page = &self.pages[self.index(block, byte)?];
        Some((page.top, page.height.min(self.key.1), self.height))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use native_ui::qt::ParagraphLine;
    fn line(start: usize, end: usize, consumed: usize, top: i32, fits: bool) -> ParagraphLine {
        ParagraphLine { start_bytes: start, end_bytes: end, consumed_bytes: consumed,
            top, bottom: top + 20, fits_width: fits }
    }
    #[test]
    fn page_crop_excludes_the_partial_next_line_and_roundtrips() {
        let mut f = None;
        Fit::prepare(&mut f, (100, 45, 16), 0, 0, "abcdef", Ok(ParagraphLineMap {
            height: 60, lines: vec![line(0,2,2,0,true),line(2,4,4,20,true),line(4,6,6,40,true)] }));
        let f=f.as_mut().unwrap();
        assert_eq!(f.crop(0,0),Some((0,40,60)));
        assert_eq!(f.page_info(0,0),(0..4,false,true));
        assert_eq!(f.step(0,0,true),Some(4));
        assert_eq!(f.crop(0,4),Some((40,20,60)));
        assert_eq!(f.step(0,4,false),Some(0));
        assert_eq!(f.crop(0,0),Some((0,40,60)));
    }
    #[test]
    fn oversized_line_never_advances_but_keeps_previous_page() {
        let mut f=None;
        Fit::prepare(&mut f,(100,45,16),0,0,"abc",Ok(ParagraphLineMap {
            height:40,lines:vec![line(0,2,2,0,true),line(2,3,3,20,false)] }));
        let f=f.as_mut().unwrap();
        assert_eq!(f.step(0,0,true),Some(2));
        assert!(f.blocked(0,2)); assert!(!f.unavailable());
        assert_eq!(f.page_info(0,2),(2..2,true,false));
        assert_eq!(f.step(0,2,true),Some(2));
        assert_eq!(f.step(0,2,false),Some(0));
        assert_eq!(f.crop(0,0),Some((0,20,40)));
    }
    #[test]
    fn final_blank_keeps_its_ordinal_and_unavailable_is_not_resize_advice() {
        fn map()->ParagraphLineMap { ParagraphLineMap { height:40,
            lines:vec![line(0,1,2,0,true),line(2,2,2,20,true)] } }
        let mut f=None;
        Fit::prepare(&mut f,(100,20,16),0,0,"a\n",Ok(map()));
        assert_eq!(f.as_mut().unwrap().step(0,0,true),Some(2));
        Fit::prepare(&mut f,(100,20,16),0,2,"a\n",Ok(map()));
        assert_eq!(f.as_ref().unwrap().crop(0,2),Some((20,20,40)));
        assert_eq!(f.as_mut().unwrap().step(0,2,false),Some(0));
        Fit::prepare(&mut f,(100,20,16),0,0,"a\n",Err(Error::InvalidSize));
        assert_eq!(f.as_ref().unwrap().failure_message(),"Text measurement unavailable; go Back.");
    }
}
