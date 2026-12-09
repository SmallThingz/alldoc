//! Step through decoded text blocks in document order, not original pages.
use crate::document::{self, Document, ExternalTextKind};
use std::{cell::{Cell, RefCell}, fmt, ops::{Deref, Range}};
#[path = "reading_windows.rs"]
mod reading_windows;
use reading_windows::WindowIndex;
#[path = "worksheet_grid.rs"]
mod worksheet_grid;
use worksheet_grid::Grid;
#[cfg(all(feature = "terminal", target_os = "linux"))]
#[path = "terminal_reader.rs"]
mod terminal_reader;
#[cfg(all(feature = "desktop-qt", target_os = "linux"))]
#[path = "qt_reader.rs"]
mod qt_reader;
use std::sync::atomic::{AtomicU32, Ordering};
use unicode_segmentation::UnicodeSegmentation;
use native_ui::{app::WindowConfiguration, dsl::{ActionId, Node}};
use smallthingz_native_ui::alldoc::{
    ReaderAction, ReaderActions, ReaderPaging, ReaderPalette, ReaderSectionLayout, ReaderText,
};

const OFFICE_GUIDE: &[u8] =
    include_bytes!("../../../app/src/main/assets/examples/office/office-guide.rtf");
const FILE_NAME: &str = "office-guide.rtf";
// After prose text-field owners, before Home actions. Never recycle an ID to
// refer to a different reader, sheet, cell, or selected value.
static ACTIONS: AtomicU32 = AtomicU32::new(0x3000_0000);
pub(super) fn reader_actions<const N: usize>() -> Option<[ActionId; N]> {
    let count = u32::try_from(N).ok()?;
    let start = ACTIONS.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
        // Home reserves 0x3fff_ffff for its initial editor.
        |n| n.checked_add(count).filter(|&end| end <= 0x3fff_ffff)).ok()?;
    Some(std::array::from_fn(|i| ActionId(start + i as u32)))
}

#[derive(Clone, Copy)]
struct Pager {
    text: [ActionId; 2],
    sheets: [ActionId; 2],
}

impl Pager {
    fn new() -> Option<Self> {
        let [previous, next, previous_sheet, next_sheet] = reader_actions()?;
        Some(Self { text: [previous, next], sheets: [previous_sheet, next_sheet] })
    }
}

const SCOPE: &str = "Office guide (bundled RTF)\nText only; not original layout.";
const EMPTY: &str = "This example has no readable text.";
const EXTERNAL_EMPTY: &str = "No readable text blocks in this preview.";
const FAILED: &str = "Could not read this bundled example.";

/// App-issued controls for one mounted local desktop Reader, not file authority.
#[cfg(all(feature = "desktop-qt", target_os = "linux"))]
#[derive(Clone, Copy)]
pub(crate) struct LocalReaderActions {
    pub back: ActionId,
    pub previous: ActionId,
    pub next: ActionId,
}

#[derive(Clone, Copy)]
enum Label {
    Paragraph(u32), Heading(u32), TableCell(u32), SheetCell { row: u32, column: u16 },
    UnlocatedCell, Sheet, Slide, Page,
}

impl fmt::Display for Label {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match *self {
            Self::Paragraph(_) => f.write_str("Paragraph"),
            Self::Heading(_) => f.write_str("Heading"),
            Self::TableCell(_) => f.write_str("Table cell"),
            Self::UnlocatedCell => f.write_str("Cell (address unavailable)"),
            Self::Sheet => f.write_str("Sheet"),
            Self::Slide => f.write_str("Slide"),
            Self::Page => f.write_str("Page"),
            Self::SheetCell { row, column } => {
                // Admitted coordinates are zero-based, A1 through XFD1048576.
                let mut n = u32::from(column) + 1;
                let mut letters = [0; 3];
                let mut i = letters.len();
                while n != 0 {
                    i -= 1;
                    n -= 1;
                    letters[i] = b'A' + (n % 26) as u8;
                    n /= 26;
                }
                write!(f, "Cell {}{}", std::str::from_utf8(&letters[i..]).unwrap(), row + 1)
            }
        }
    }
}

struct TextBlock {
    section: usize,
    kind: Label,
    text: BlockText,
}

// The owned string is immutable once the reader has admitted the block.
#[derive(Default)]
struct BlockText {
    value: Box<str>,
    index: TextIndex,
    #[cfg(all(feature = "terminal", target_os = "linux"))]
    terminal: std::cell::OnceCell<Option<Box<str>>>,
}

enum TextIndex {
    Windows(WindowIndex),
    Paragraphs(Box<[u16]>), // interior starts, immediately after each inserted LF
}

impl Default for TextIndex {
    fn default() -> Self { Self::Windows(WindowIndex::default()) }
}

impl Deref for BlockText {
    type Target = str;
    fn deref(&self) -> &str { &self.value }
}

impl BlockText {
    fn new(value: String) -> Self { Self { value: value.into_boxed_str(), ..Self::default() } }

    // Semantic tab/cell separators need a blank, not the shared host's control
    // replacement glyph. This is text preview, not authored tab stops or table
    // layout. Keep the decoded source intact for every nonterminal consumer.
    // A one-byte substitution preserves source offsets and UTF-8 boundaries.
    // Scan once; allocate only for blocks containing tabs, bounded by TEXT.
    #[cfg(all(feature = "terminal", target_os = "linux"))]
    fn terminal_text(&self) -> &str {
        self.terminal.get_or_init(|| self.value.as_bytes().contains(&b'\t')
            .then(|| self.value.replace('\t', " ").into_boxed_str()))
            .as_deref().unwrap_or(&self.value)
    }

    fn paragraphs(&self) -> &[u16] {
        match &self.index {
            TextIndex::Paragraphs(starts) => starts,
            TextIndex::Windows(_) => &[],
        }
    }

    // Both the display and the navigation cursor use authored bytes. A cut
    // between paragraphs skips the inserted LF in either direction.
    fn separator(&self, at: usize) -> bool {
        u16::try_from(at + 1).is_ok_and(|next| self.paragraphs().binary_search(&next).is_ok())
    }

    #[cfg(test)]
    fn index_progress(&self) -> Option<(usize, usize)> {
        match &self.index {
            TextIndex::Windows(index) => index.progress(),
            TextIndex::Paragraphs(_) => None,
        }
    }

    fn window(&self, anchor: usize) -> Range<usize> {
        match &self.index {
            TextIndex::Windows(index) => index.window(self, anchor),
            TextIndex::Paragraphs(_) => 0..self.len(), // passages fit one window
        }
    }
}

struct TextPreview {
    sections: Vec<String>,
    // One entry per retained sheet, including its textless placeholder.
    sheet_starts: Vec<usize>,
    blocks: Vec<TextBlock>,
    source_blocks: usize,
    partial: bool,
    family: ExternalTextKind,
}

// Section titles appear in a one-line navigation label. Preserve ordinary
// name spacing, but don't let line breaks or direction overrides hide the
// address. This projection never touches the decoded cell/slide body.
fn section_label(prefix: &str, ordinal: usize, title: String) -> String {
    let mut label = format!("{prefix} {ordinal}");
    if !title.trim().is_empty() && title != label {
        label.push_str(": ");
        label.extend(title.chars().map(|c| match c {
            '\u{2028}'..='\u{202e}' | '\u{2066}'..='\u{2069}' => '\u{fffd}',
            _ if c.is_control() => '\u{fffd}',
            _ => c,
        }));
    }
    label
}

impl TextPreview {
    fn new(doc: Document, family: ExternalTextKind) -> Self {
        use ExternalTextKind::{Document as Prose, DrawingPages, Sheet, Slides};
        let mut preview = Self {
            sections: Vec::with_capacity(doc.sections.len()),
            sheet_starts: Vec::with_capacity(if family == Sheet { doc.sections.len() } else { 0 }),
            blocks: Vec::new(),
            source_blocks: 0,
            partial: doc.truncated,
            family,
        };
        // A partial decoder result can omit intervening material without a
        // placement. Keep its individual block boundaries in that case.
        let group_prose = family == Prose && !doc.truncated;
        let epub = doc.format == "EPUB";
        let pictures: Vec<_> = doc.reflow_pictures()
            .map(|picture| (picture.section, picture.before_block)).collect();
        let plain = |block: &alldoc_documents::Block| {
            block.kind == "paragraph" && block.row < 0 && block.column < 0 && block.level == 0
                && block.styles.is_empty()
                && block.direction.is_none() && block.text_rgb().is_none() && !block.breaks_before_page()
        };
        let readable = |text: &str| if epub { !text.is_empty() } else { !text.trim().is_empty() };
        // File order is meaningful. Never sort sheet names/cell addresses or
        // infer visual order from slide text. Do not expand a sparse grid.
        for (ordinal, section) in doc.sections.into_iter().enumerate() {
            // Display the source position, but index the retained sections densely.
            let number = section.source_ordinal().unwrap_or(ordinal + 1);
            let index = preview.sections.len();
            preview.sections.push(match (family, section.kind) {
                (Sheet, "sheet") => section_label("Sheet", number, section.title),
                (Slides, "slide") => section_label("Slide", number, section.title),
                (DrawingPages, "page") => section_label("Page", number, section.title),
                (Prose, _) => section.title,
                _ => { preview.partial = true; continue; }
            });
            let first = preview.blocks.len();
            if family == Sheet {
                preview.sheet_starts.push(first);
            }
            let preceding = preview.source_blocks;
            preview.source_blocks += section.blocks.len();
            let mut blocks = section.blocks.into_iter().enumerate().peekable();
            while let Some((source, block)) = blocks.next() {
                if family == Prose && !readable(&block.text) { continue; }
                // The decoder retains at most 4096 blocks. Keep the ordinal
                // in the label union alongside the cell-coordinate variants.
                let number = (preceding + source + 1) as u32;
                let kind = match (family, block.kind) {
                    (Sheet, "cell") => {
                        if (0..1_048_576).contains(&block.row) && (0..16_384).contains(&block.column) {
                            Label::SheetCell { row: block.row as u32, column: block.column as u16 }
                        } else {
                            preview.partial = true;
                            Label::UnlocatedCell
                        }
                    }
                    (Prose | Slides | DrawingPages, "paragraph") => Label::Paragraph(number),
                    (Prose | Slides | DrawingPages, "heading") => Label::Heading(number),
                    (Prose, "cell") => Label::TableCell(number),
                    _ => { preview.partial = true; continue; }
                };
                let join = group_prose && section.kind == "document" && plain(&block);
                let mut value = block.text;
                let mut starts = Vec::new();
                if join {
                    while let Some((at, next)) = blocks.peek() {
                        // A final authored CR would combine with an inserted LF
                        // in the stock field. Present the two paragraphs apart.
                        if value.len() + 1 + next.text.len() > PageSize::WINDOW
                            || value.ends_with('\r') || !plain(next) || !readable(&next.text)
                            || pictures.binary_search(&(ordinal, *at)).is_ok() { break; }
                        value.push('\n');
                        starts.push(value.len() as u16);
                        value.push_str(&blocks.next().unwrap().1.text);
                    }
                }
                let mut text = BlockText::new(value);
                if !starts.is_empty() { text.index = TextIndex::Paragraphs(starts.into_boxed_slice()); }
                preview.blocks.push(TextBlock { section: index, kind, text });
            }
            // Images or omitted material can leave a decoded section without
            // text. Keep its place, without inventing a cell or paragraph.
            if first == preview.blocks.len() {
                let kind = match family {
                    Prose => continue,
                    Sheet => Label::Sheet,
                    Slides => Label::Slide,
                    DrawingPages => Label::Page,
                };
                preview.blocks.push(TextBlock { section: index, kind, text: BlockText::default() });
            }
        }
        preview
    }
}

// The stock TextView exposes bounds, not shaped line metrics. Leave room for
// padding and word wrapping; these are text slices, not measured print pages.
#[derive(Clone, Copy, PartialEq, Eq)]
struct PageSize { columns: usize, rows: usize }

impl PageSize {
    const WINDOW: usize = reading_windows::WINDOW;

    fn new((width, height): (i32, i32), density: f32, font_scale: f32) -> Self {
        // Fixed dp padding; font preference only changes the estimated number
        // of text columns/rows. Android may scale sp nonlinearly. This is a
        // bounded slicing budget, not measured glyph widths or a fit guarantee.
        let units = |px: i32, step: f64| {
            let available_dp = f64::from(px) / f64::from(density) - 16.0;
            ((available_dp / (step * f64::from(font_scale))) as usize).clamp(1, Self::WINDOW)
        };
        Self { columns: units(width, 24.0), rows: units(height, 36.0) }
    }

    fn line(self, s: &str) -> usize {
        let mut columns = 0;
        let mut word_break = 0;
        let bytes = s.as_bytes();
        let mut start = 0;
        while let Some(&byte) = bytes.get(start) {
            let end = start + 1;
            match byte {
                b'\r' => return end + usize::from(bytes.get(end) == Some(&b'\n')),
                b'\n' | 0x0b | 0x0c => return end,
                0x80..=0xff => break,
                _ => {}
            }
            let advance = if byte == b'\t' { 8.min(self.columns) } else { 1 };
            if columns + advance > self.columns {
                return if word_break > 0 { word_break } else { start };
            }
            // An ASCII base or space can own a following non-ASCII mark.
            // Leave that base to UAX 29; the preceding ASCII boundary is known.
            if bytes.get(end).is_some_and(|next| !next.is_ascii()) { break; }
            columns += advance;
            if matches!(byte, b' ' | b'\t') { word_break = end; }
            start = end;
        }
        if start == bytes.len() { return start; }
        for (offset, cluster) in s[start..].grapheme_indices(true) {
            let at = start + offset;
            let end = at + cluster.len();
            match cluster {
                "\r\n" | "\r" | "\n" | "\x0b" | "\x0c" | "\u{85}" | "\u{2028}" | "\u{2029}" => return end,
                _ => {}
            }
            let advance = if cluster == "\t" { 8.min(self.columns) } else { 1 };
            if columns + advance > self.columns {
                return if word_break > 0 { word_break } else { at };
            }
            columns += advance;
            if cluster.starts_with(' ') || cluster == "\t" { word_break = end; }
        }
        s.len()
    }

    // Layout restarts at each source paragraph. A synthetic LF ends the
    // paragraph's last row, or costs an extra row after an authored hard break.
    // Publish it only when both neighbors actually appear on this page.
    fn passage(self, text: &str, starts: &[u16], anchor: usize, mut start: usize) -> Range<usize> {
        let mut at = start;
        let starts = if start == 0 { starts } else {
            &starts[starts.partition_point(|&n| usize::from(n) <= start)..]
        };
        let mut rows = self.rows;
        for next in starts.iter().map(|&n| usize::from(n)).chain([text.len() + 1]) {
            let end = next - 1;
            while at < end {
                at += self.line(&text[at..end]);
                rows -= 1;
                if at == end && text[..end].ends_with(['\r', '\n', '\x0b', '\x0c', '\u{85}', '\u{2028}', '\u{2029}']) {
                    rows = rows.saturating_sub(1);
                }
                if rows == 0 || at == text.len() {
                    if anchor < at { return start..at; }
                    start = if at == end { next } else { at };
                    rows = self.rows;
                }
            }
            at = next;
        }
        unreachable!("anchor must belong to this passage")
    }

    // The anchor may be any byte, including inside a scalar on Back. Only
    // short windows need line layout. An oversized window is exactly one EGC.
    fn page(self, text: &BlockText, anchor: usize) -> Range<usize> {
        self.resolve(text, anchor, false)
    }

    fn resolve(self, text: &BlockText, anchor: usize, next_start: bool) -> Range<usize> {
        if let TextIndex::Paragraphs(starts) = &text.index {
            return self.passage(text, starts, anchor, if next_start { anchor } else { 0 });
        }
        let window = text.window(anchor);
        if window.len() > Self::WINDOW { return window; }
        let mut start = if next_start { anchor } else { window.start };
        let limit = window.end;
        loop {
            let mut end = start;
            for _ in 0..self.rows {
                end += self.line(&text[end..limit]);
                if end == limit { break; }
            }
            if anchor < end { return start..end; }
            start = end;
        }
    }
}

// Only next() can establish that byte is already the start of a page in this
// immutable block. A resize can invalidate that fact without moving the byte.
#[derive(Clone, Copy, Default)]
enum PageLayout { #[default] Unmeasured, Seek(PageSize), NextStart(PageSize) }

#[derive(Default)]
struct PageCursor {
    byte: usize,
    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    qt: RefCell<Option<qt_reader::Fit>>,
    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    qt_visit: Cell<Option<std::num::NonZeroU64>>,
    layout: Cell<PageLayout>,
    #[cfg(all(feature = "terminal", target_os = "linux"))]
    terminal: RefCell<Option<terminal_reader::Fit>>,
}

impl PageCursor {
    fn resize(&self, size: PageSize) {
        if !matches!(self.layout.get(), PageLayout::NextStart(old) if old == size) {
            self.layout.set(PageLayout::Seek(size));
        }
    }

    fn seek(&mut self, byte: usize) {
        self.byte = byte;
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        if let Some(fit) = self.qt.get_mut() { fit.reset_anchor(); }
        #[cfg(all(feature = "terminal", target_os = "linux"))]
        if let Some(fit) = self.terminal.get_mut() { fit.reset_anchor(); }
        if let PageLayout::NextStart(size) = self.layout.get() { self.layout.set(PageLayout::Seek(size)); }
    }

    fn page(&self, text: &BlockText) -> Range<usize> {
        if text.is_empty() { return 0..0; }
        match self.layout.get() {
            PageLayout::Unmeasured => 0..text.len(),
            PageLayout::Seek(size) => size.page(text, self.byte),
            PageLayout::NextStart(size) => size.resolve(text, self.byte, true),
        }
    }

    fn next(&mut self, text: &BlockText) -> bool {
        let size = match self.layout.get() {
            PageLayout::Unmeasured => return false,
            PageLayout::Seek(size) | PageLayout::NextStart(size) => size,
        };
        let end = self.page(text).end;
        if end >= text.len() { return false; }
        self.byte = end + usize::from(text.separator(end));
        self.layout.set(PageLayout::NextStart(size));
        true
    }

    fn step(&mut self, text: &BlockText, _block: usize, forward: bool) -> bool {
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        if let Some(fit) = self.qt.get_mut() {
            let Some(byte) = fit.step(_block, self.byte, forward) else { return false; };
            self.byte = byte;
            return true;
        }
        #[cfg(all(feature = "terminal", target_os = "linux"))]
        if let Some(fit) = self.terminal.get_mut() {
            let Some(byte) = fit.step(_block, text.terminal_text(), self.byte, forward) else { return false; };
            // Preserve the fit's exact row anchor even when EOF is repeated.
            self.byte = byte;
            return true;
        }
        if forward { self.next(text) } else { self.previous(text) }
    }

    fn last_anchor(&self, length: usize) -> usize {
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        if self.qt.borrow().is_some() { return length; }
        #[cfg(all(feature = "terminal", target_os = "linux"))]
        if self.terminal.borrow().is_some() { return length; }
        length.saturating_sub(1)
    }

    fn previous(&mut self, text: &BlockText) -> bool {
        let Some(last) = self.page(text).start.checked_sub(1) else { return false; };
        self.seek(last - usize::from(text.separator(last)));
        true
    }
}

pub struct Reader {
    pager: Option<Pager>,
    #[cfg(target_os = "android")]
    pub(super) home_back: Option<native_ui::app::SystemBackScope>,
    content: Result<TextPreview, &'static str>,
    external_scope: Option<String>,
    grid: Option<RefCell<Grid>>,
    at: usize,
    cursor: PageCursor,
    #[cfg(target_os = "android")]
    displayed: Cell<Option<(usize, usize, usize, ActionId)>>,
}

impl Reader {
    /// Bind once when navigation inside AllDoc installs a new Reader visit.
    /// A redraw keeps this token so it cannot reorder the platform selection callback.
    #[cfg(target_os = "android")]
    pub(super) fn returning_home(mut self) -> Self {
        self.home_back = crate::platform_contract::new_back_owner().map(native_ui::app::SystemBackScope);
        self
    }

    /// Restoring a parked terminal reader keeps its source and cursor, not its old buttons.
    #[cfg(feature = "terminal")]
    pub(super) fn renew_pager(&mut self) { self.pager = Pager::new(); }

    pub fn open_example() -> Self {
        Self::decode(OFFICE_GUIDE)
    }

    fn decode(bytes: &[u8]) -> Self {
        let content = document::load(bytes, FILE_NAME, &mut || false)
            .map(|doc| TextPreview::new(doc, ExternalTextKind::Document)).map_err(|error| error.message);
        Self {
            pager: Pager::new(), content, external_scope: None, grid: None, at: 0, cursor: PageCursor::default(),
            #[cfg(target_os = "android")]
            displayed: Cell::new(None),
            #[cfg(target_os = "android")]
            home_back: None,
        }
    }

    /// The worker has already admitted and decoded the selected stream.
    pub(crate) fn from_external(doc: Document) -> Self {
        let family = document::external_text_kind(&doc);
        // Only the picker visibility path supplies source ordinals. A format
        // name, a flat ODF parse, or an empty section list is not a receipt.
        let picker_sections = |kind: &str| !doc.sections.is_empty() && doc.sections.iter()
            .all(|section| section.kind == kind && section.source_ordinal().is_some());
        let scope = match family {
            Some(ExternalTextKind::Sheet) if doc.format == "XLSX" => "XLSX · Picker omits sheets marked hidden\nCell text; formulas are not recalculated.".to_owned(),
            Some(ExternalTextKind::Slides) if doc.format == "PPTX" => "PPTX · Picker omits slides marked hidden\nText alternative; not original slide layout.".to_owned(),
            Some(ExternalTextKind::Sheet) if matches!(doc.format.as_str(), "ODS" | "FODS") && picker_sections("sheet") =>
                format!("{} · Picker omits sheets marked hidden\nCell text; formulas are not recalculated.", doc.format),
            Some(ExternalTextKind::Slides) if matches!(doc.format.as_str(), "ODP" | "FODP") && picker_sections("slide") =>
                format!("{} · Picker omits slides marked hidden\nText alternative; not original slide layout.", doc.format),
            Some(ExternalTextKind::Sheet) if doc.format == "XLS" => {
                let tabs = if picker_sections("sheet") { "Picker omits tabs marked hidden" } else { "May include hidden tabs" };
                format!("XLS · {tabs}\nStored values; hidden rows and columns may appear.")
            }
            Some(ExternalTextKind::Slides) if doc.format == "PPT" && picker_sections("slide") =>
                "PPT · Picker omits slides marked hidden\nHidden slides without visibility flags may appear; text only.".to_owned(),
            Some(ExternalTextKind::Sheet) => format!("{} · May include hidden sheets\nCell text; formulas are not recalculated.", doc.format),
            Some(ExternalTextKind::Slides) => format!("{} · May include hidden slides\nText alternative; not original slide layout.", doc.format),
            Some(ExternalTextKind::DrawingPages) =>
                format!("{} · Drawing page text\nText alternative; not original page layout.", doc.format),
            _ => format!("Selected document ({})\nText preview; not original layout.", doc.format),
        };
        let content = family.map(|kind| TextPreview::new(doc, kind)).ok_or("No supported text alternative.");
        Self {
            pager: Pager::new(), content, external_scope: Some(scope), grid: None, at: 0, cursor: PageCursor::default(),
            #[cfg(target_os = "android")]
            displayed: Cell::new(None),
            #[cfg(target_os = "android")]
            home_back: None,
        }
    }

    /// A remount is a fresh selection visit even for the same parked document.
    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    pub(crate) fn begin_qt_visit(&self) {
        use std::sync::atomic::{AtomicU64, Ordering};
        static NEXT: AtomicU64 = AtomicU64::new(1);
        self.cursor.qt_visit.set(NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
            |n| n.checked_add(1)).ok().and_then(std::num::NonZeroU64::new));
    }

    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    pub(crate) fn identify_local(&mut self, name: &str) {
        if let Some(scope) = &mut self.external_scope {
            // Keep the existing two-line scope allocation; do not invent an
            // extra header row or silently change the shared body geometry.
            let mut named = String::with_capacity(name.len() + 4 + scope.len());
            named.push_str(name); named.push_str(" · "); named.push_str(scope);
            *scope = named;
        }
    }

    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    pub(crate) fn activate_local(&mut self, action: ActionId, controls: LocalReaderActions) -> bool {
        if action == controls.previous { self.turn_text(false) }
        else if action == controls.next { self.turn_text(true) }
        else { false }
    }

    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    pub(crate) fn with_local_node<R>(
        &self, width: i32, height: i32, configuration: Option<WindowConfiguration>,
        controls: LocalReaderActions, palette: ReaderPalette<'_>, submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        // The local prose admission cannot create a sheet/grid. Reuse the
        // original layout, text slicing and cursor; only the caller IDs differ.
        self.with_text_node(width, height, configuration, controls.back,
            Some([controls.previous, controls.next]), palette, submit)
    }

    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    pub(crate) fn present_qt(
        &self, width: i32, height: i32, configuration: Option<WindowConfiguration>,
        back: ActionId, paging: Option<[ActionId; 2]>, palette: ReaderPalette<'_>,
        mut frame: native_ui::app::Frame<'_, native_ui::qt::QtHost<'_>>,
        focus: Option<ActionId>,
    ) -> Result<(), native_ui::qt::Error> {
        let density = crate::density(configuration);
        let font = crate::font_scale(configuration);
        let pixels = (16.0 * density * font).round().clamp(1.0, 4096.0) as i32;
        let layout = ReaderSectionLayout::new(width, height, density, font, self.sheet_paging());
        let bounds = layout.body_bounds();
        let key = (bounds.right - bounds.left, bounds.bottom - bounds.top, pixels);
        if let Some(block) = self.content.as_ref().ok().and_then(|p| p.blocks.get(self.at)) {
            let paragraph = qt_reader::declaration(&block.text, pixels);
            let measured = if key.0 > 0 && key.1 > 0 { frame.measure_paragraph_lines(&paragraph, key.0) }
                else { Err(native_ui::qt::Error::InvalidSize) };
            qt_reader::Fit::prepare(&mut self.cursor.qt.borrow_mut(), key, self.at,
                self.cursor.byte, &block.text, measured);
        }
        #[cfg(feature = "terminal")]
        let _ = self.cursor.terminal.borrow_mut().take();
        self.with_text_body(&layout, back, paging.or_else(|| self.pager.map(|p| p.text)), palette, |root| crate::desktop_app::present_frame(frame, root, focus))
    }

    /// Keep the picker on text preview by default. Only XLSX and packaged ODS
    /// with retained source coordinates offer the alternate worksheet grid.
    pub(crate) fn from_picked(doc: Document) -> Self {
        let qualified = matches!(doc.format.as_str(), "XLSX" | "ODS")
            && doc.sections.iter().all(|section| section.kind == "sheet" && section.source_ordinal().is_some());
        let mut reader = Self::from_external(doc);
        if qualified {
            reader.grid = reader.content.as_ref().ok().and_then(Grid::new).map(RefCell::new);
        }
        reader
    }

    pub(crate) fn invalidate_grid_layout(&mut self) {
        if let Some(grid) = &mut self.grid { grid.get_mut().invalidate_layout(); }
    }

    pub(crate) fn uses_text_slices(&self) -> bool { self.external_scope.is_some() || self.count() != 0 }

    #[cfg(target_os = "android")]
    fn slice_owner(&self, page: &Range<usize>) -> Option<ActionId> {
        use std::sync::atomic::{AtomicU32, Ordering};
        // Above the pager IDs and below the Home editor and action range.
        static NEXT_OWNER: AtomicU32 = AtomicU32::new(0x1000_0000);
        if let Some((block, start, end, owner)) = self.displayed.get() {
            if (block, start, end) == (self.at, page.start, page.end) { return Some(owner); }
        }
        let owner = NEXT_OWNER.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id|
            (id < 0x3000_0000).then(|| id + 1)).ok().map(ActionId);
        self.displayed.set(owner.map(|id| (self.at, page.start, page.end, id)));
        owner
    }

    fn count(&self) -> usize {
        self.content.as_ref().map_or(0, |text| text.blocks.len())
    }

    #[cfg(test)]
    fn page(&self, text: &BlockText) -> Range<usize> { self.page_info(text).0 }

    fn page_info(&self, text: &BlockText) -> (Range<usize>, bool, bool) {
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        if let Some(fit) = self.cursor.qt.borrow().as_ref() {
            return fit.page_info(self.at, self.cursor.byte);
        }
        #[cfg(all(feature = "terminal", target_os = "linux"))]
        if let Some(fit) = self.cursor.terminal.borrow_mut().as_mut() {
            return fit.page_info(self.at, text.terminal_text(), self.cursor.byte);
        }
        let page = self.cursor.page(text);
        let (previous, next) = (page.start > 0, page.end < text.len());
        (page, previous, next)
    }

    fn sheet_destination(&self, forward: bool) -> Option<usize> {
        let preview = self.content.as_ref().ok()?;
        let section = preview.blocks.get(self.at)?.section;
        let neighbor = if forward { section.checked_add(1)? } else { section.checked_sub(1)? };
        preview.sheet_starts.get(neighbor).copied()
    }

    fn sheet_paging(&self) -> Option<ReaderPaging<'static>> {
        if self.content.as_ref().ok()?.sheet_starts.len() < 2 { return None; }
        let [previous, next] = self.pager?.sheets;
        Some(ReaderPaging {
            previous: ReaderAction {
                label: "Previous sheet", action: previous.0,
                enabled: self.sheet_destination(false).is_some(),
            },
            next: ReaderAction {
                label: "Next sheet", action: next.0,
                enabled: self.sheet_destination(true).is_some(),
            },
        })
    }

    fn begin_text_sheet(&mut self) -> bool {
        let Some(pager) = Pager::new() else { return false; };
        if let Some(grid) = &mut self.grid && !grid.get_mut().renew_text_mode() { return false; }
        self.pager = Some(pager);
        true
    }

    /// Navigate only within the reader. The app shell owns Back to Home.
    pub fn activate(&mut self, action: ActionId) -> bool {
        if let Some(grid) = &mut self.grid {
            let grid = grid.get_mut();
            if action == grid.mode_action() {
                let Ok(preview) = &self.content else { return false; };
                let block = preview.blocks.get(self.at);
                let text_sheet = block.map_or(0, |block| block.section);
                let text_cell = block.and_then(|block| match block.kind {
                    Label::SheetCell { row, column } => Some((row, u32::from(column))),
                    _ => None,
                });
                let returning = grid.showing().then(|| grid.text_block());
                // Hidden text controls must not become usable again when the grid closes.
                let next_pager = if returning.is_some() {
                    let Some(pager) = Pager::new() else { return false; };
                    Some(pager)
                } else { None };
                if !grid.toggle(text_sheet, text_cell) { return false; }
                if let Some(pager) = next_pager { self.pager = Some(pager); }
                if let Some(cell) = returning {
                    // Only the same authored cell keeps its place, not a gap
                    // which happens to fall back to that sheet's first block.
                    let byte = if cell == Some(self.at) { self.cursor.byte } else {
                        self.at = cell.unwrap_or(preview.sheet_starts[grid.sheet()]);
                        0
                    };
                    self.cursor.seek(byte);
                    #[cfg(target_os = "android")]
                    self.displayed.set(None);
                }
                return true;
            }
            if grid.showing() { return grid.activate(action); }
        }
        let Some(pager) = self.pager else { return false; };
        if pager.sheets.contains(&action) {
            let Some(target) = self.sheet_destination(action == pager.sheets[1]) else { return false; };
            if !self.begin_text_sheet() { return false; }
            self.at = target;
            self.cursor.seek(0);
            // A round trip before the destination is painted must not restore
            // selection owned by the previous visit to the same cell.
            #[cfg(target_os = "android")]
            self.displayed.set(None);
            return true;
        }
        pager.text.contains(&action) && self.turn_text(action == pager.text[1])
    }

    fn turn_text(&mut self, forward: bool) -> bool {
        let Ok(preview) = &self.content else { return false };
        let Some(block) = preview.blocks.get(self.at) else { return false };
        if !self.cursor.step(&block.text, self.at, forward) {
            let (target, byte) = if forward && self.at + 1 < preview.blocks.len() {
                (self.at + 1, 0)
            } else if !forward && self.at > 0 {
                (self.at - 1, self.cursor.last_anchor(preview.blocks[self.at - 1].text.len()))
            } else { return false; };
            if preview.sheet_starts.len() > 1 && preview.blocks[target].section != block.section
                && !self.begin_text_sheet() { return false; }
            self.at = target;
            self.cursor.seek(byte);
        }
        // A return before the next declaration is still a new visit to the same slice.
        #[cfg(target_os = "android")]
        self.displayed.set(None);
        true
    }

    pub fn with_node<R>(
        &self,
        width_px: i32,
        height_px: i32,
        configuration: Option<WindowConfiguration>,
        back: ActionId,
        palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        use native_ui::{IRect, dsl::Content, ui};
        let (Some(grid), Ok(preview)) = (&self.grid, &self.content) else {
            return self.with_text_node(width_px, height_px, configuration, back, self.pager.map(|p| p.text), palette, submit);
        };
        let (w, h) = (width_px.max(0), height_px.max(0));
        let density = crate::density(configuration);
        let font = crate::font_scale(configuration);
        let top = ((48.0 * density * font.max(1.0)).round() as i32).clamp(0, h / 3);
        let mut grid = grid.borrow_mut();
        let label = if grid.showing() { "Text preview" } else { "Worksheet grid" };
        let mode = grid.mode_action();
        let present = |root: &Node<'_>| {
            // Both shared layouts have a frame root. Nest their original
            // children relative to the translated frame; never resubmit a tree
            // containing coordinates calculated for another viewport.
            let Content::Frame { children } = root.content else { return submit(root); };
            let controls = [
                ui!(button(IRect::new(0, 0, w, top), None, label, mode, true)),
                ui!(frame(IRect::new(0, top, w, h), root.background, children)),
            ];
            submit(&ui!(frame(IRect::new(0, 0, w, h), root.background, &controls)))
        };
        if grid.showing() {
            grid.with_node(w, h - top, density, font, preview, back, palette, present)
        } else {
            self.with_text_node(w, h - top, configuration, back, self.pager.map(|p| p.text), palette, present)
        }
    }

    #[cfg(all(feature = "terminal", target_os = "linux"))]
    pub(crate) fn with_terminal_node<R>(
        &self,
        width_px: i32,
        height_px: i32,
        configuration: Option<WindowConfiguration>,
        back: ActionId,
        palette: ReaderPalette<'_>,
        metrics: native_ui::terminal::TerminalMetrics,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        let _ = self.cursor.qt.borrow_mut().take();
        // The bundled terminal path has no provider or alternate grid.
        if self.grid.is_some() {
            return self.with_node(width_px, height_px, configuration, back, palette, submit);
        }
        let density = crate::density(configuration);
        let font = crate::font_scale(configuration);
        let layout = ReaderSectionLayout::new(width_px, height_px, density, font, self.sheet_paging());
        let key = (width_px, height_px, density.to_bits(), font.to_bits(), metrics);
        {
            let mut opt = self.cursor.terminal.borrow_mut();
            match opt.as_mut() {
                Some(fit) if fit.key() == key => {}
                Some(fit) => fit.resize(key, layout.body_bounds()),
                None => {
                    *opt = Some(terminal_reader::Fit::new(key, layout.body_bounds()));
                }
            }
        }
        // Never carry stock NextStart proof across a different row engine.
        if let PageLayout::NextStart(size) = self.cursor.layout.get() {
            self.cursor.layout.set(PageLayout::Seek(size));
        }
        self.with_text_body(&layout, back, self.pager.map(|p| p.text), palette, submit)
    }

    fn with_text_node<R>(
        &self,
        width_px: i32,
        height_px: i32,
        configuration: Option<WindowConfiguration>,
        back: ActionId,
        paging: Option<[ActionId; 2]>,
        palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let density = crate::density(configuration);
        let font_scale = crate::font_scale(configuration);
        let layout = ReaderSectionLayout::new(width_px, height_px, density, font_scale, self.sheet_paging());
        #[cfg(all(feature = "terminal", target_os = "linux"))]
        let _ = self.cursor.terminal.borrow_mut().take();
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        let _ = self.cursor.qt.borrow_mut().take();
        self.cursor.resize(PageSize::new(layout.body_size(), density, font_scale));
        self.with_text_body(&layout, back, paging, palette, submit)
    }

    fn with_text_body<R>(
        &self,
        layout: &ReaderSectionLayout<'_>,
        back: ActionId,
        paging: Option<[ActionId; 2]>,
        palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let count = self.count();
        let external = self.external_scope.is_some();
        #[cfg(target_os = "android")]
        let body_size = layout.body_size();
        let mut has_prev = self.at > 0;
        let mut has_next = self.at + 1 < count;
        #[cfg(target_os = "android")]
        let mut owner = None;
        let position;
        let (status, text) = match &self.content {
            Err(message) => (if external { "Preview unavailable" } else { FAILED }, *message),
            Ok(preview) => match preview.blocks.get(self.at) {
                None => (if preview.partial { "Partial text" } else { "" },
                    if external { EXTERNAL_EMPTY } else { EMPTY }),
                Some(block) => {
                    let section = preview.sections[block.section].as_str();
                    let section = if section.is_empty() { "Text" } else { section };
                    let partial = if preview.partial { " (partial text)" } else { "" };
                    let n = self.at + 1;
                    let (page, previous, next) = self.page_info(&block.text);
                    has_prev |= previous;
                    has_next |= next;
                    position = if let (ExternalTextKind::Document,
                        Label::Paragraph(ordinal) | Label::Heading(ordinal) | Label::TableCell(ordinal)
                    ) = (preview.family, block.kind) {
                        let starts = block.text.paragraphs();
                        let first = ordinal as usize + starts.partition_point(|&n| usize::from(n) <= page.start);
                        let last = ordinal as usize + starts.partition_point(|&n| usize::from(n) < page.end);
                        let total = preview.source_blocks;
                        let part = if page.start > 0 && !block.text.separator(page.start - 1) { " · continued" }
                            else if page.end < block.text.len() && !block.text.separator(page.end) { " · more" }
                            else { "" };
                        if first != last {
                            format!("{section} · Blocks {first}–{last} of {total}: Paragraphs{partial}{part}")
                        } else {
                            format!("{section} · Block {first} of {total}: {}{partial}{part}", block.kind)
                        }
                    } else {
                        let part = if page.start > 0 { " · continued" }
                            else if page.end < block.text.len() { " · more" } else { "" };
                        let empty = if block.text.is_empty() && !matches!(block.kind, Label::Sheet | Label::Slide | Label::Page) {
                            " (empty)"
                        } else { "" };
                        format!("{section} · Item {n} of {count}: {}{empty}{partial}{part}", block.kind)
                    };
                    let body = match block.kind {
                        Label::Sheet => "No decoded cell text on this sheet.",
                        Label::Slide => "No decoded text on this slide.",
                        Label::Page => "",
                        _ => {
                            let slice = &block.text[page.start..page.end];
                            #[cfg(target_os = "android")]
                            if !slice.is_empty() && body_size.0 > 0 && body_size.1 > 0 { owner = self.slice_owner(&page); }
                            slice
                        }
                    };
                    (position.as_str(), body)
                }
            },
        };
        let scope = self.external_scope.as_deref().unwrap_or(SCOPE);

        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        if self.cursor.qt.borrow().as_ref().is_some_and(|f| f.blocked(self.at, self.cursor.byte)) {
            has_next = false;
            // A measured blocked line must not hide its preceding valid page.
            if self.cursor.qt.borrow().as_ref().is_some_and(|f| f.unavailable()) { has_prev = false; }
        }
        let paging = paging.filter(|_| has_prev || has_next).map(|[previous, next]| ReaderPaging {
            previous: ReaderAction { label: "Previous text", action: previous.0, enabled: has_prev },
            next: ReaderAction { label: "Next text", action: next.0, enabled: has_next },
        });
        let text = ReaderText { scope, status, body: text };
        let actions = ReaderActions {
            back: ReaderAction { label: "Back to Home", action: back.0, enabled: true },
            paging,
        };
        #[cfg(target_os = "android")]
        {
            if let Some(action) = owner {
                use native_ui::dsl::{TextField, TextFieldDeclaration};
                let field = TextFieldDeclaration {
                    action,
                    field: TextField { read_only: true, ..TextField::new(text.body, "Document text") },
                };
                return layout.with_body_node(text, actions, palette,
                    |bounds, _| Node::selectable_text(bounds, None, &field), submit);
            }
            self.displayed.set(None);
        }
        #[cfg(all(feature = "terminal", target_os = "linux"))]
        {
            let nodes = self.content.as_ref().ok().and_then(|preview| preview.blocks.get(self.at))
                .filter(|block| !matches!(block.kind, Label::Sheet | Label::Slide | Label::Page))
                .and_then(|block| self.cursor.terminal.borrow_mut().as_mut()
                    .and_then(|fit| fit.nodes(self.at, block.text.terminal_text(), self.cursor.byte)));
            if let Some(rows) = nodes {
                return layout.with_body_node(text, actions, palette,
                    |bounds, _| native_ui::ui!(frame(bounds, None, &rows)), submit);
            }
        }
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        if let Some(fit) = self.cursor.qt.borrow().as_ref() {
            if let Some(block) = self.content.as_ref().ok().and_then(|p| p.blocks.get(self.at))
                && let Some((top, clip_height, full_height)) = fit.crop(self.at, self.cursor.byte)
            {
                let mut paragraph = qt_reader::declaration(&block.text, fit.pixels());
                if let Some(visit) = self.cursor.qt_visit.get() {
                    let (page, _, _) = fit.page_info(self.at, self.cursor.byte);
                    paragraph = paragraph.with_qt_selection(native_ui::qt::QtParagraphSelection::new(
                        visit, self.at as u64, page.start, page.end));
                }
                let (w, h) = layout.body_size();
                let child = Node { bounds: native_ui::IRect::new(0, -top, w, full_height - top),
                    background: None, content: native_ui::dsl::Content::Paragraph { paragraph: &paragraph } };
                let paragraph_nodes = [child];
                // The SDK owns the outer body bounds. Preserve the complete-line
                // crop in a local inner frame which it does not resize.
                let clip = native_ui::ui!(frame(native_ui::IRect::new(0, 0, w, clip_height.min(h)), None, &paragraph_nodes));
                let children = [clip];
                return layout.with_body_node(text, actions, palette,
                    |bounds, _| native_ui::ui!(frame(bounds, None, &children)), submit);
            }
            return layout.with_node(ReaderText { scope, status: fit.failure_message(), body: "" }, actions, palette, submit);
        }
        layout.with_node(text, actions, palette, submit)
    }
}

#[cfg(test)]
pub(crate) fn test_body_value<'a>(node: &Node<'a>, _authored: bool) -> &'a str {
    use native_ui::dsl::Content;
    #[cfg(target_os = "android")]
    if _authored {
        let Content::SelectableText { field, .. } = node.content else { panic!("missing selectable body") };
        assert!(field.field.enabled && field.field.read_only);
        assert_eq!(field.field.accessible_name, "Document text");
        return field.field.value;
    }
    let Content::Text { text } = node.content else { panic!("missing stock label") };
    text
}

#[cfg(test)]
mod line_tests {
    use super::*;

    fn reference(size: PageSize, s: &str) -> usize {
        let mut columns = 0;
        let mut word_break = 0;
        for (at, cluster) in s.grapheme_indices(true) {
            let end = at + cluster.len();
            match cluster {
                "\r\n" | "\r" | "\n" | "\x0b" | "\x0c" | "\u{85}" | "\u{2028}" | "\u{2029}" => return end,
                _ => {}
            }
            let advance = if cluster == "\t" { 8.min(size.columns) } else { 1 };
            if columns + advance > size.columns {
                return if word_break > 0 { word_break } else { at };
            }
            columns += advance;
            if cluster.starts_with(' ') || cluster == "\t" { word_break = end; }
        }
        s.len()
    }

    fn compare(s: &str) {
        for columns in [1, 2, 3, 7, 8, 9, 13, 80, PageSize::WINDOW] {
            let size = PageSize { columns, rows: 1 };
            assert_eq!(size.line(s), reference(size, s), "columns={columns}, text={s:?}");
        }
    }

    #[test]
    fn every_short_ascii_control_and_wrap_matches_graphemes() {
        fn visit(word: &mut String, remaining: u8) {
            compare(word);
            if remaining == 0 { return; }
            for ch in ['a', ' ', '\t', '\r', '\n', '\x0b', '\x0c', '\0'] {
                word.push(ch);
                visit(word, remaining - 1);
                word.pop();
            }
        }
        visit(&mut String::with_capacity(4), 4);
        for byte in 0..=0x7fu8 {
            for at in [0, 1, 7, 8, 9] {
                let mut text = "a".repeat(at);
                text.push(char::from(byte));
                text.push_str("\na");
                compare(&text);
            }
        }
        assert_eq!(PageSize { columns: 1, rows: 1 }.line("a\r\nb"), 3);
    }

    #[test]
    fn mixed_wrap_boundaries_match_graphemes() {
        for s in [
            "a \u{301}bc e\u{301}d", "a\u{93e}\u{200d}b", "a\t\u{301}b", "a\r\u{301}\n",
            "\u{600}a b", "a\u{85}b\u{2028}c\u{2029}d", "abc👩🏽‍💻क्षि🇦🇺🇸x",
            "👩\u{200d}a🇺🇸🇦🇺🇳", "abc\u{fe0f}\u{20e3} z", "12345678 \u{301}x",
        ] {
            for (start, _) in s.char_indices() { compare(&s[start..]); }
        }
        for width in [8, 13, PageSize::WINDOW] {
            for count in [width - 1, width, width + 1] {
                let s = format!("{} \u{301}z\r\n", "a".repeat(count));
                compare(&s);
            }
        }
    }
}

#[cfg(test)]
impl Reader {
    fn press_previous_text(&mut self) -> bool { self.activate(self.pager.unwrap().text[0]) }
    fn press_next_text(&mut self) -> bool { self.activate(self.pager.unwrap().text[1]) }
    fn press_previous_sheet(&mut self) -> bool { self.activate(self.pager.unwrap().sheets[0]) }
    fn press_next_sheet(&mut self) -> bool { self.activate(self.pager.unwrap().sheets[1]) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use native_ui::dsl::Content;

    const BACK: ActionId = ActionId(9);
    const GUIDE_TITLE: &str = "AllDoc field guide";

    #[test]
    fn slice_budget_stays_bounded_under_extreme_resource_scales() {
        let huge = PageSize::new((i32::MAX, i32::MAX), f32::MIN_POSITIVE, 0.5);
        assert_eq!((huge.columns, huge.rows), (PageSize::WINDOW, PageSize::WINDOW));
        let tiny = PageSize::new((1, 1), 4.0, f32::MAX);
        assert_eq!((tiny.columns, tiny.rows), (1, 1));
        assert_eq!(tiny.page(&BlockText::new("日文".into()), 0), 0..3);
    }

    #[test]
    fn page_edges_follow_whole_block_graphemes_and_back_retraces_reflow() {
        // Byte 1024 falls between the two regional indicators of one flag.
        let text = BlockText::new(format!("abcd{}{}", "🇦".repeat(701),
            " e\u{301}\t👩🏽‍💻क्\u{200d}ष\r\n".repeat(90)));
        let mut edges: Vec<_> = text.grapheme_indices(true).map(|(at, _)| at).collect();
        edges.push(text.len());
        assert!(edges.binary_search(&1024).is_err());
        let inside = 1025;
        assert!(!text.is_char_boundary(inside));
        let tiny = PageSize { columns: 1, rows: 1 };
        assert_eq!(tiny.page(&text, inside), 1020..1028);
        for size in [tiny, PageSize { columns: 13, rows: 3 }] {
            let mut pages = Vec::new();
            let mut start = 0;
            while start < text.len() {
                let page = size.page(&text, start);
                assert_eq!(page.start, start);
                assert!(page.end > start && edges.binary_search(&page.end).is_ok());
                start = page.end;
                pages.push(page);
            }
            let expected = pages.iter().find(|p| p.contains(&inside)).unwrap();
            assert_eq!(&size.page(&text, inside), expected);
            for page in pages.into_iter().rev() {
                assert_eq!(size.page(&text, start - 1), page);
                start = page.start;
            }
            assert_eq!(start, 0);
        }
        assert_eq!(tiny.page(&text, inside), 1020..1028);
    }

    #[test]
    fn oversized_cluster_stands_alone_between_short_windows() {
        let prefix = "a".repeat(511);
        let giant = format!("👩{}‍💻", "\u{301}".repeat(8192));
        let end = prefix.len() + giant.len();
        let text = BlockText::new(format!("{prefix}{giant}z"));
        let tiny = PageSize { columns: 1, rows: 1 };
        assert!(text.index_progress().is_none());
        for i in (0..prefix.len()).rev() {
            assert_eq!(tiny.page(&text, i), i..i + 1);
        }
        assert_eq!(text.index_progress(), Some((1, prefix.len())));
        assert_eq!(tiny.page(&text, end - 1), prefix.len()..end);
        assert_eq!(text.index_progress(), Some((2, end)));
        for size in [tiny, PageSize { columns: 160, rows: 50 }] {
            for anchor in [prefix.len(), prefix.len() + 1, end - 1] {
                assert_eq!(size.page(&text, anchor), prefix.len()..end);
            }
            assert_eq!(size.page(&text, end), end..text.len());
        }
    }

    #[test]
    fn returning_to_a_block_reuses_its_index_and_last_page() {
        let unit = "a".repeat(PageSize::WINDOW + 1);
        let input = format!(r"{{\rtf1 {unit}\par {unit}}}");
        let mut reader = external(input.as_bytes());
        let size = PageSize { columns: 1024, rows: 1 };
        reader.cursor.resize(size);
        let starts = |r: &Reader, index: usize| {
            r.content.as_ref().unwrap().blocks[index].text.index_progress()
        };
        assert_eq!(starts(&reader, 1), None);
        assert!(reader.press_next_text()); // last page of first block
        let first_index = starts(&reader, 0).unwrap();
        assert_eq!(first_index, (1, PageSize::WINDOW));
        assert!(reader.press_next_text()); // enter second block
        assert_eq!(reader.at, 1);
        assert!(reader.press_previous_text());
        assert_eq!(reader.at, 0);
        let first = &reader.content.as_ref().unwrap().blocks[0].text;
        assert_eq!(reader.page(first), PageSize::WINDOW..unit.len());
        assert_eq!(starts(&reader, 0), Some(first_index));
        assert!(starts(&reader, 1).is_some());
    }

    #[test]
    fn wrapping_keeps_crlf_tabs_and_decorated_spaces_whole() {
        let line = PageSize { columns: 3, rows: 1 };
        for (text, expected) in [
            ("abc\r\nz", "abc\r\n"), ("a\tb", "a"), ("\tb", "\t"),
            ("a \u{301}bc", "a \u{301}"), ("👩🏽‍💻क्षe\u{301}z", "👩🏽‍💻क्षe\u{301}"),
        ] {
            let block = BlockText::new(text.into());
            assert_eq!(&block[line.page(&block, 0)], expected);
        }
    }

    fn scene_at(reader: &Reader, expected_position: &str, body: &str, prev: bool, next: bool) {
        reader.with_node(360, 640, None, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert!(matches!(children[0].content,
                Content::Button { label: "Back to Home", action: BACK, enabled: true, .. }));
            assert!(matches!(children[1].content, Content::Text { text } if text == SCOPE));
            assert!(matches!(children[2].content,
                Content::Text { text } if text == expected_position));
            assert_eq!(test_body_value(&children[3], true), body);
            assert!(matches!(children[4].content,
                Content::Button { label: "Previous text", action, enabled, .. }
                    if enabled == prev && action == reader.pager.unwrap().text[0]));
            assert!(matches!(children[5].content,
                Content::Button { label: "Next text", action, enabled, .. }
                    if enabled == next && action == reader.pager.unwrap().text[1]));
            let body = children[3].bounds;
            assert!(body.top < body.bottom && body.bottom <= children[4].bounds.top);
            assert!(children[4].bounds.right <= children[5].bounds.left);
        });
    }

    #[test]
    fn absent_pager_preserves_body_and_back_without_reusing_retired_controls() {
        let mut reader = Reader::open_example();
        let retired = reader.pager.take().unwrap().text;
        reader.with_node(360, 640, None, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame") };
            assert_eq!(children.len(), 4);
            assert_eq!(test_body_value(&children[3], true), GUIDE_TITLE);
            assert!(matches!(children[0].content, Content::Button { action: BACK, enabled: true, .. }));
        });
        assert!(!reader.activate(retired[1]));
    }

    #[test]
    fn real_example_navigates_every_exact_decoded_paragraph_in_both_directions() {
        let mut reader = Reader::open_example();
        assert!(!reader.press_previous_text());
        assert!(!reader.activate(BACK));
        let pages = [
            ("Document · Block 1 of 5: Paragraph", GUIDE_TITLE),
            ("Document · Blocks 2–5 of 5: Paragraphs · more",
                "Normal view scrolls vertically.\nPresent view shows one page at a time.\nSecond page\nKeep a notebook "),
            ("Document · Block 5 of 5: Paragraph · continued", "close and a reading list short."),
        ];
        for (i, &(position, body)) in pages.iter().enumerate() {
            scene_at(&reader, position, body, i > 0, i + 1 < pages.len());
            assert_eq!(reader.press_next_text(), i + 1 < pages.len());
        }
        for i in (0..pages.len() - 1).rev() {
            assert!(reader.press_previous_text());
            scene_at(&reader, pages[i].0, pages[i].1, i > 0, true);
        }
        assert!(!reader.press_previous_text());
    }

    fn external(bytes: &[u8]) -> Reader {
        Reader::from_external(document::read_external(bytes, &mut || false).unwrap())
    }

    fn expect_external(reader: &Reader, scope: &str, position: &str, body: &str) {
        reader.with_node(360, 640, None, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame") };
            for (child, expected) in children[1..3].iter().zip([scope, position]) {
                assert!(matches!(child.content, Content::Text { text } if text == expected));
            }
            assert_eq!(test_body_value(&children[3], reader.count() != 0), body);
        });
    }

    #[test]
    fn selected_epub_shows_its_own_headings_and_prose_in_order() {
        let mut reader = external(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.epub"));
        let scope = "Selected document (EPUB)\nText preview; not original layout.";
        assert!(!reader.press_previous_text());
        expect_external(&reader, scope, "Chapter 1 · Block 1 of 6: Heading", "AllDoc field guide");
        assert!(reader.press_next_text());
        expect_external(&reader, scope, "Chapter 1 · Block 2 of 6: Paragraph", "A short book for a quiet afternoon.");
        assert!(reader.press_next_text());
        expect_external(&reader, scope, "Chapter 1 · Block 3 of 6: Heading", "Find a page");
    }

    #[test]
    fn selected_fb2_navigates_visible_table_cells_then_returns_to_prose() {
        let mut reader = external(include_bytes!("../../documents/fixtures/fb2-visible-source.fb2"));
        let scope = "Selected document (FB2)\nText preview; not original layout.";
        let pages = [
            ("Block 1 of 13: Heading", "Harbour log"),
            ("Blocks 2–8 of 13: Paragraphs",
                "Read the tide.\nMind the shoals.\nThe sea remembers.\nA sailor\nFirst light\nLast buoy\nEarly April"),
            ("Block 9 of 13: Table cell", "Mark"),
            ("Block 10 of 13: Table cell", "Depth"),
            ("Block 11 of 13: Table cell", "Amber"),
            ("Block 12 of 13: Table cell", "Nine feet"),
            ("Block 13 of 13: Paragraph", "Back ashore."),
        ];
        assert!(!reader.press_previous_text());
        let check = |r: &Reader, (status, body)| {
            expect_external(r, scope, &format!("Harbour log · {status}"), body);
        };
        for (i, &page) in pages.iter().enumerate() {
            check(&reader, page);
            assert_eq!(reader.press_next_text(), i + 1 < pages.len());
        }
        for &page in pages[..pages.len() - 1].iter().rev() {
            assert!(reader.press_previous_text());
            check(&reader, page);
        }
        assert!(!reader.press_previous_text());
    }

    #[test]
    fn epub_preserves_nonempty_whitespace_and_skips_the_empty_chapter() {
        let mut doc = Document::new("EPUB");
        let first = doc.section("Chapter 1", "document");
        for text in ["Harbour", " \t ", "\n\u{a0}\r\n"] { doc.paragraph(first, text); }
        doc.section("Chapter 2", "document");
        let last = doc.section("Chapter 3", "document");
        doc.push(last, "heading", "Landfall", -1, -1, 1);
        doc.paragraph(last, "  Far shore.\u{a0}");
        let mut reader = Reader::from_external(doc);
        let scope = "Selected document (EPUB)\nText preview; not original layout.";
        let first = |r: &Reader| expect_external(r, scope, "Chapter 1 · Blocks 1–3 of 5: Paragraphs",
            "Harbour\n \t \n\n\u{a0}\r\n");
        let heading = |r: &Reader| expect_external(r, scope, "Chapter 3 · Block 4 of 5: Heading", "Landfall");
        first(&reader);
        assert!(!reader.press_previous_text());
        assert!(reader.press_next_text());
        heading(&reader);
        assert!(reader.press_next_text());
        expect_external(&reader, scope, "Chapter 3 · Block 5 of 5: Paragraph", "  Far shore.\u{a0}");
        assert!(!reader.press_next_text());
        assert!(reader.press_previous_text());
        heading(&reader);
        assert!(reader.press_previous_text());
        first(&reader);
        assert!(!reader.press_previous_text());
    }

    #[test]
    fn duplicate_titles_skipped_blocks_and_direction_records_end_a_passage() {
        let mut doc = Document::new("RTF");
        let section = doc.section("Tide", "document");
        for value in ["A", " \t ", "B"] { doc.paragraph(section, value); }
        doc.push(section, "unknown", "excluded", -1, -1, 0);
        doc.paragraph(section, "C");
        doc.section("Tide", "document");
        let tail = doc.section("Tide", "document");
        for value in ["D", "אב", "E", "F"] { doc.paragraph(tail, value); }
        doc.sections[2].blocks[1].direction = Some(alldoc_documents::ParagraphDirection {
            base: 2, runs: Vec::new(),
        });
        let mut reader = Reader::from_external(doc);
        let scope = "Selected document (RTF)\nText preview; not original layout.";
        for (status, body, next) in [
            ("Block 1 of 9: Paragraph", "A", true),
            ("Block 3 of 9: Paragraph", "B", true),
            ("Block 5 of 9: Paragraph", "C", true),
            ("Block 6 of 9: Paragraph", "D", true),
            ("Block 7 of 9: Paragraph", "אב", true),
            ("Blocks 8–9 of 9: Paragraphs", "E\nF", false),
        ] {
            expect_external(&reader, scope, &format!("Tide · {status} (partial text)"), body);
            assert_eq!(reader.press_next_text(), next);
        }
    }

    #[test]
    fn grouped_pages_retrace_authored_clusters_and_charge_structural_line_breaks() {
        let mut doc = Document::new("EPUB");
        let chapter = doc.section("Chapter", "document");
        for p in ["e\u{301}\r\n", "\u{301}🇺🇸", "x\r", "y"] { doc.paragraph(chapter, p); }
        let mut reader = Reader::from_external(doc);
        let scope = "Selected document (EPUB)\nText preview; not original layout.";
        expect_external(&reader, scope, "Chapter · Blocks 1–3 of 4: Paragraphs", "e\u{301}\r\n\n\u{301}🇺🇸\nx\r");
        assert!(reader.press_next_text()); // avoid joining the final authored CR to a synthetic LF
        expect_external(&reader, scope, "Chapter · Block 4 of 4: Paragraph", "y");
        assert!(reader.press_previous_text());
        let slice = |r: &Reader, columns, rows| {
            r.cursor.resize(PageSize { columns, rows });
            let text = &r.content.as_ref().unwrap().blocks[r.at].text;
            text[r.page(text)].to_owned()
        };
        assert_eq!(slice(&reader, 8, 2), "\u{301}🇺🇸\nx\r");
        assert!(reader.press_previous_text());
        assert_eq!(slice(&reader, 8, 2), "e\u{301}\r\n");
        assert!(!reader.press_previous_text());
        assert!(reader.press_next_text());
        assert_eq!(slice(&reader, 1, 1), "\u{301}");
        assert!(reader.press_next_text());
        assert_eq!(slice(&reader, 1, 1), "🇺🇸");
        assert!(reader.press_previous_text());
        assert_eq!(slice(&reader, 1, 1), "\u{301}");
        assert!(reader.press_previous_text());
        assert_eq!(slice(&reader, 1, 1), "e\u{301}\r\n");
        assert!(!reader.press_previous_text());
    }

    #[test]
    fn retained_odt_page_break_remains_a_separate_body() {
        let doc = document::read_external(
            &include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fodt")[..],
            &mut || false).unwrap();
        assert!(doc.sections[0].blocks[3].breaks_before_page());
        let reader = Reader::from_external(doc);
        let blocks = &reader.content.as_ref().unwrap().blocks;
        assert_eq!(blocks.len(), 4);
        assert_eq!(&*blocks[0].text, "AllDoc field guide");
        assert_eq!(&*blocks[2].text, "Second page");
        assert_eq!(&*blocks[3].text, "Keep a short reading list. Mark the ideas worth revisiting.\nUnicode: café, Ω, 日本, क्षि, 😀.");
    }

    #[test]
    fn passage_budget_splits_complete_paragraphs_and_keeps_long_neighbors_reachable() {
        let first = "x".repeat(PageSize::WINDOW - 2);
        let long = "y".repeat(PageSize::WINDOW + 19);
        let input = format!(r"{{\rtf1 {first}\par z\par b\par {long}\par c\par d}}");
        let mut reader = external(input.as_bytes());
        let blocks = &reader.content.as_ref().unwrap().blocks;
        assert_eq!(blocks.len(), 4);
        assert_eq!(blocks[0].text.len(), PageSize::WINDOW);
        assert_eq!(&*blocks[0].text, format!("{first}\nz"));
        assert_eq!(&*blocks[1].text, "b");
        assert_eq!(&*blocks[2].text, long);
        assert_eq!(&*blocks[3].text, "c\nd");
        reader.cursor.resize(PageSize { columns: PageSize::WINDOW, rows: 8 });
        let shown = |r: &Reader| {
            let text = &r.content.as_ref().unwrap().blocks[r.at].text;
            (r.at, r.page(text))
        };
        let pages = [(0, 0..PageSize::WINDOW), (1, 0..1),
            (2, 0..PageSize::WINDOW), (2, PageSize::WINDOW..long.len()), (3, 0..3)];
        for (i, page) in pages.iter().enumerate() {
            assert_eq!(&shown(&reader), page);
            assert_eq!(reader.press_next_text(), i + 1 < pages.len());
        }
        for page in pages[..pages.len() - 1].iter().rev() {
            assert!(reader.press_previous_text());
            assert_eq!(&shown(&reader), page);
        }
        assert!(!reader.press_previous_text());
    }

    #[cfg(target_os = "android")]
    #[test]
    fn passage_owner_and_hit_area_follow_the_visible_authored_range() {
        let mut reader = external(br"{\rtf1 ink\par ink\par {\b Title}}");
        let frame = |r: &Reader, w, h, font| {
            r.with_node(w, h, WindowConfiguration::new(1.0, font, None), BACK, ReaderPalette::Inherit, |root| {
                let Content::Frame { children } = root.content else { panic!("frame") };
                let body = &children[3];
                let active = children.iter().filter(|n| matches!(n.content, Content::SelectableText { .. })).count();
                let rect = body.bounds;
                if rect.right == rect.left || rect.bottom == rect.top {
                    assert_eq!(active, 0);
                    return None;
                }
                assert_eq!(active, 1);
                assert!(rect.left >= 0 && rect.right <= w && rect.top >= children[2].bounds.bottom);
                assert!(rect.bottom <= children[4].bounds.top && rect.bottom <= children[5].bounds.top);
                let Content::SelectableText { field, .. } = body.content else { panic!("selectable body") };
                Some((field.action, test_body_value(body, true).to_owned(), rect))
            })
        };
        let initial = frame(&reader, 360, 640, 1.0).unwrap();
        assert_eq!(initial.1, "ink\nink");
        assert_eq!(initial.2, native_ui::IRect::new(16, 170, 344, 564));
        assert!(!reader.press_previous_text());
        assert_eq!(frame(&reader, 360, 640, 1.0).unwrap(), initial);
        let narrow = frame(&reader, 32, 160, 2.0).unwrap();
        assert_eq!(narrow.1, "i");
        assert_ne!(narrow.0, initial.0);
        let wide = frame(&reader, 720, 640, 1.25).unwrap();
        assert_eq!(wide.1, initial.1);
        assert_ne!(wide.0, narrow.0);
        assert_eq!(frame(&reader, 360, 640, 1.0).unwrap().0, wide.0);
        assert!(reader.press_next_text());
        assert!(reader.press_previous_text());
        let revisit = frame(&reader, 360, 640, 1.0).unwrap();
        assert_eq!(revisit.1, initial.1);
        assert_ne!(revisit.0, wide.0);
        for (w, h) in [(0, 640), (360, 0)] {
            assert!(frame(&reader, w, h, 1.0).is_none());
            assert!(reader.displayed.get().is_none());
        }
        assert_ne!(frame(&reader, 360, 640, 1.0).unwrap().0, revisit.0);
    }

    #[test]
    fn next_start_keeps_window_and_paragraph_fences_until_seek_or_reflow() {
        let mut c = PageCursor::default();
        let text = BlockText::new("a".repeat(1025));
        assert!(!c.next(&text)); // no geometry before the first presentation
        let wide = PageSize { columns: 500, rows: 1 };
        c.resize(wide);
        assert_eq!(c.page(&text), 0..500);
        assert!(c.next(&text));
        assert!(c.next(&text)); // a second action needs no intervening draw
        c.resize(wide);
        assert!(matches!(c.layout.get(), PageLayout::NextStart(_)));
        assert_eq!(c.page(&text), 1000..1024); // do not cross the original window
        assert!(c.next(&text));
        assert_eq!(c.page(&text), 1024..1025);
        assert!(!c.next(&text));

        let giant = format!("👩{}\u{200d}💻", "\u{301}".repeat(600));
        let end = giant.len();
        let text = BlockText::new(giant + "Z");
        c.seek(0);
        assert!(c.next(&text));
        assert_eq!(c.page(&text), end..end + 1);
        assert!(c.previous(&text));
        assert_eq!(c.byte, end - 1); // inside the last UTF-8 scalar
        assert_eq!(c.page(&text), 0..end);

        let mut text = BlockText::new("A\r\n\n\u{301}B".into());
        text.index = TextIndex::Paragraphs(vec![4].into_boxed_slice());
        c.seek(0);
        c.resize(PageSize { columns: 8, rows: 2 });
        assert_eq!(c.page(&text), 0..3);
        assert!(c.next(&text));
        assert_eq!(c.byte, 4);
        assert_eq!(c.page(&text), 4..7);
        c.resize(PageSize { columns: 8, rows: 3 });
        assert_eq!(c.page(&text), 0..7); // includes authored CRLF and synthetic LF
        assert!(!c.next(&text));
        assert!(matches!(c.layout.get(), PageLayout::Seek(_)));

        let text = BlockText::new("abcdef".into());
        c.seek(0);
        c.resize(PageSize { columns: 2, rows: 1 });
        assert!(c.next(&text));
        c.resize(PageSize { columns: 3, rows: 1 });
        assert_eq!(c.page(&text), 0..3);
        c.seek(0);
        assert!(!c.next(&BlockText::default()));
    }

    #[test]
    fn selected_word_guide_next_previous_and_resize_preserve_the_authored_pages() {
        let frame = |r: &Reader, h, range: Range<usize>| {
            let text = &r.content.as_ref().unwrap().blocks[r.at].text;
            r.with_node(360, h, None, BACK, ReaderPalette::Inherit, |node| {
                let Content::Frame { children } = node.content else { panic!("reader frame") };
                assert_eq!(test_body_value(&children[3], true), &text[range.clone()]);
            });
            assert_eq!(r.page(text), range);
        };
        for (height, pages) in [
            (380, &[0..36, 36..66, 67..99, 99..130, 130..146, 147..180, 180..207,
                207..247, 247..266][..]),
            (640, &[0..107, 107..201, 201..266][..]),
        ] {
            let mut r = external(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.docx"));
            frame(&r, height, 0..18); // separate heading
            assert!(!r.press_previous_text());
            for range in pages {
                assert!(r.press_next_text());
                frame(&r, height, range.clone());
                if height == 380 && range.start == 147 {
                    assert!(r.press_previous_text());
                    assert_eq!(r.cursor.byte, 145); // authored LF before inserted separator
                    frame(&r, 380, 130..146);
                    assert!(r.press_next_text());
                    assert_eq!(r.cursor.byte, 147);
                    frame(&r, 640, 107..201); // same anchor, no longer a page start
                    frame(&r, 380, 147..180);
                }
            }
            assert!(!r.press_next_text());
        }
    }

    #[test]
    fn selected_word_guide_outline_keeps_its_title_separate_from_prose() {
        let mut reader = external(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.docx"));
        let scope = "Selected document (DOCX)\nText preview; not original layout.";
        let title = "Document · Block 1 of 6: Heading";
        expect_external(&reader, scope, title, "AllDoc field guide");
        assert!(reader.press_next_text());
        let block = &reader.content.as_ref().unwrap().blocks[reader.at];
        assert!(matches!(block.kind, Label::Paragraph(2)));
        let passage = concat!("Five minutes outside. A notebook, a map, and a good place to read.\n",
            "Normal view scrolls from top to bottom. Present view shows one page at a time.\n\nSecond page\n",
            "Keep a short reading list. Mark the ideas worth revisiting.\nUnicode: café, Ω, 日本, क्षि, 😀.");
        assert_eq!(&*block.text, passage);
        reader.with_node(360, 640, None, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame") };
            let visible = test_body_value(&children[3], true);
            assert!(visible.starts_with("Five minutes outside.") && passage.starts_with(visible));
        });
        assert!(reader.press_previous_text());
        expect_external(&reader, scope, title, "AllDoc field guide");
    }

    #[test]
    fn selected_word_cell_is_text_not_a_paragraph_or_a_grid() {
        let mut reader = external(include_bytes!("../../../app/src/androidTest/assets/office/sample.docx"));
        let scope = "Selected document (DOCX)\nText preview; not original layout.";
        expect_external(&reader, scope, "Document · Blocks 1–2 of 8: Paragraphs",
            "AllDoc reader\nUnicode text: café — document preview.");
        assert!(reader.press_next_text());
        expect_external(&reader, scope, "Document · Block 3 of 8: Table cell", "Table cell");
        assert!(reader.press_next_text());
        expect_external(&reader, scope, "Document · Block 8 of 8: Heading", "Second page");
    }

    #[test]
    fn selected_rtf_reports_empty_and_bounded_partial_text() {
        let scope = "Selected document (RTF)\nText preview; not original layout.";
        let mut reader = external(br"{\rtf1}");
        expect_external(&reader, scope, "", EXTERNAL_EMPTY);
        assert!(!reader.press_next_text());

        // Actual RTF paragraphs crossing the semantic decoder's block limit.
        let mut bytes = br"{\rtf1 ".to_vec();
        for _ in 0..4097 {
            bytes.extend_from_slice(GUIDE_TITLE.as_bytes());
            bytes.extend_from_slice(br"\par ");
        }
        bytes.push(b'}');
        let reader = external(&bytes);
        expect_external(&reader, scope, "Document · Block 1 of 4096: Paragraph (partial text)", GUIDE_TITLE);
    }

    #[test]
    fn one_long_external_block_pages_losslessly_and_reflows_around_the_cursor() {
        // One actual RTF paragraph, with unbroken Unicode runs, tabs and hard
        // newlines (hex escapes decode into text, not separate RTF paragraphs).
        let run = r"\u26085?".repeat(49);
        let bytes = format!(r"{{\rtf1\ansi {}tail}}", format!(r"{run}\'09word\'0d\'0a\'0a").repeat(24));
        let expected = format!("{}tail", format!("{}\tword\r\n\n", "日".repeat(49)).repeat(24));
        let mut reader = external(bytes.as_bytes());
        assert_eq!(reader.count(), 1);

        // Inspect the actual slice sent to the scene and its enabled actions.
        let shown = |r: &Reader, w, h| {
            let block = &r.content.as_ref().unwrap().blocks[0].text;
            r.with_node(w, h, None, BACK, ReaderPalette::Inherit, |node| {
                let Content::Frame { children } = node.content else { panic!("reader frame") };
                let text = test_body_value(&children[3], true);
                let Content::Button { action: prev_id, enabled: prev, .. } = children[4].content
                    else { panic!("missing previous") };
                let Content::Button { action: next_id, enabled: next, .. } = children[5].content
                    else { panic!("missing next") };
                assert_eq!([prev_id, next_id], r.pager.unwrap().text);
                let start = text.as_ptr() as usize - block.as_ptr() as usize;
                assert!(!text.is_empty());
                let end = start + text.len();
                assert_eq!(text, &expected[start..end]);
                assert_eq!((prev, next), (start > 0, end < expected.len()));
                start..end
            })
        };
        let first = shown(&reader, 360, 640);
        assert_eq!(first.start, 0);
        assert!(!reader.press_previous_text());
        assert!(reader.press_next_text());
        let second = shown(&reader, 360, 640);
        assert_eq!(second.start, first.end);

        // Resize in place, without an intervening action. The smaller page
        // still contains the cursor; restoring the size restores the slice.
        let narrow = shown(&reader, 160, 320);
        assert!(narrow.contains(&second.start));
        assert!(narrow.len() < second.len());
        assert_eq!(shown(&reader, 360, 640), second);
        assert_eq!(shown(&reader, 160, 320), narrow);
        assert!(reader.press_next_text());
        assert_eq!(shown(&reader, 160, 320).start, narrow.end);
        assert!(reader.press_previous_text());
        assert_eq!(shown(&reader, 160, 320), narrow);

        // Start at the front in the resized viewport and cover every byte
        // exactly once, including the final tail; Back retraces the same cuts.
        let mut start = narrow.start;
        while reader.press_previous_text() {
            let earlier = shown(&reader, 160, 320);
            assert_eq!(earlier.end, start);
            start = earlier.start;
        }
        assert_eq!(start, 0);
        let mut pages = Vec::new();
        let mut end = 0;
        loop {
            let page = shown(&reader, 160, 320);
            assert_eq!(page.start, end);
            end = page.end;
            pages.push(page);
            if !reader.press_next_text() { break; }
        }
        assert_eq!(end, expected.len());
        for page in pages.into_iter().rev().skip(1) {
            assert!(reader.press_previous_text());
            assert_eq!(shown(&reader, 160, 320), page);
        }
        assert!(!reader.press_previous_text());
    }

    #[cfg(target_os = "android")]
    #[test]
    fn displayed_range_owns_selection_across_redraw_resize_and_font_changes() {
        let input = format!(r"{{\rtf1 {}}}", "x".repeat(1024));
        let mut reader = external(input.as_bytes());
        let owner = |r: &Reader, width, font| {
            r.with_node(width, 320, WindowConfiguration::new(1.0, font, None),
                BACK, ReaderPalette::Inherit, |root| {
                    let Content::Frame { children } = root.content else { panic!("reader frame") };
                    let Content::SelectableText { field, .. } = children[3].content else { panic!("body") };
                    (field.action, field.field.value.len())
                })
        };
        let first = owner(&reader, 160, 1.0);
        assert_eq!(owner(&reader, 160, 1.0), first);
        let wider = owner(&reader, 320, 1.0);
        assert!(wider.1 > first.1 && wider.0 != first.0);
        let larger_font = owner(&reader, 320, 2.0);
        assert!(larger_font.1 < wider.1 && larger_font.0 != wider.0);
        assert!(reader.press_next_text());
        let equal_text_page = owner(&reader, 320, 2.0);
        assert_eq!(equal_text_page.1, larger_font.1);
        assert_ne!(equal_text_page.0, larger_font.0);
        assert_ne!(owner(&external(input.as_bytes()), 160, 1.0).0, first.0);
    }

    #[test]
    fn truncated_existing_asset_keeps_back_but_does_not_offer_paging() {
        let bytes = OFFICE_GUIDE.trim_ascii_end();
        let mut reader = Reader::decode(&bytes[..bytes.len() - 1]);
        assert!(!reader.press_next_text());
        assert!(!reader.press_previous_text());
        reader.with_node(360, 640, None, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert_eq!(children.len(), 4);
            assert!(matches!(children[0].content,
                Content::Button { action: BACK, enabled: true, .. }));
            assert!(matches!(children[2].content, Content::Text { text: FAILED }));
            assert!(matches!(children[3].content, Content::Text { text } if !text.is_empty()));
        });
    }

    #[test]
    fn metadata_only_existing_asset_has_no_text_or_paging() {
        // Keep its actual RTF header through the end of its font table.
        let header_end = OFFICE_GUIDE.windows(2).position(|pair| pair == b"}}").unwrap() + 2;
        let mut header_only = OFFICE_GUIDE[..header_end].to_vec();
        header_only.push(b'}');
        let mut reader = Reader::decode(&header_only);
        assert!(!reader.press_next_text());
        assert!(!reader.press_previous_text());
        reader.with_node(360, 640, None, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert_eq!(children.len(), 4);
            assert!(matches!(children[3].content, Content::Text { text: "This example has no readable text." }));
        });
    }
}

#[cfg(test)]
mod sheet_slide_scene_tests {
    use super::*;
    use native_ui::dsl::Content;

    const HOME: ActionId = ActionId(9);
    const XLSX: &[u8] = include_bytes!("../../../app/src/androidTest/assets/office/sample.xlsx");
    const PPTX: &[u8] = include_bytes!("../../../app/src/androidTest/assets/office/sample.pptx");
    const PPTX_SCOPE: &str = "PPTX · Picker omits slides marked hidden\nText alternative; not original slide layout.";
    const PICKER_ODS_SCOPE: &str = "ODS · Picker omits sheets marked hidden\nCell text; formulas are not recalculated.";

    fn parsed_flat_odf(bytes: &[u8]) -> Reader {
        Reader::from_external(document::load(bytes, "", &mut || false).unwrap())
    }

    fn selected_package(bytes: &[u8]) -> Reader {
        Reader::from_external(document::read_external(bytes, &mut || false).unwrap())
    }

    fn control(node: &Node<'_>, expected: ActionId, name: &str) -> Option<bool> {
        match node.content {
            Content::Button { label, action, enabled, .. } if action == expected => {
                assert_eq!(label, name);
                Some(enabled)
            }
            Content::Frame { children } => children.iter().find_map(|child| control(child, expected, name)),
            _ => None,
        }
    }

    // Inspect the submitted controls, not the reader's cursor or parser structs.
    fn frame(r: &Reader, scope: &str, w: i32, h: i32, authored: bool) -> (String, String, bool, bool) {
        r.with_node(w, h, None, HOME, ReaderPalette::Inherit, |root| {
            let Content::Frame { children } = root.content else { panic!("missing reader frame") };
            let [back, heading, status, body, ..] = children else { panic!("missing reader controls") };
            assert!(matches!(back.content, Content::Button { label: "Back to Home", action: HOME, enabled: true, .. }));
            let Content::Text { text } = heading.content else { panic!("missing scope") };
            assert_eq!(text, scope);
            let Content::Text { text: status } = status.content else { panic!("missing status") };
            let body = test_body_value(body, authored);
            let prev = control(root, r.pager.unwrap().text[0], "Previous text").expect("missing previous text");
            let next = control(root, r.pager.unwrap().text[1], "Next text").expect("missing next text");
            (status.to_owned(), body.to_owned(), prev, next)
        })
    }

    fn round_trip(mut r: Reader, scope: &str, items: &[(&str, &str, &str)]) {
        let count = items.len();
        let check = |r: &Reader, i: usize| {
            let (section, kind, value) = items[i];
            let (status, body, prev, next) = frame(r, scope, 360, 640, !value.is_empty() && !matches!(kind, "Sheet" | "Slide" | "Page"));
            assert_eq!(status, format!("{section} · Item {} of {count}: {kind}", i + 1));
            assert_eq!(body, value, "{status}");
            assert_eq!((prev, next), (i > 0, i + 1 < count), "{status}");
        };
        assert!(!r.press_previous_text());
        for i in 0..count {
            assert!(!r.activate(HOME)); // Back belongs to the shell.
            check(&r, i);
            assert_eq!(r.press_next_text(), i + 1 < count);
        }
        for i in (0..count).rev() {
            check(&r, i);
            assert_eq!(r.press_previous_text(), i > 0);
        }
        check(&r, 0);
    }

    #[test]
    fn packaged_odf_scope_requires_picker_visibility_receipts() {
        let files: &[(&[u8], &str, &str, &str)] = &[
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.ods"),
             "ODS · May include hidden sheets\nCell text; formulas are not recalculated.",
             PICKER_ODS_SCOPE, "AllDoc reading plan"),
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.odp"),
             "ODP · May include hidden slides\nText alternative; not original slide layout.",
             "ODP · Picker omits slides marked hidden\nText alternative; not original slide layout.", "AllDoc field guide"),
        ];
        for &(bytes, standard_scope, picker_scope, first_text) in files {
            let standard = Reader::from_external(document::load(bytes, "", &mut || false).unwrap());
            assert_eq!(frame(&standard, standard_scope, 360, 640, true).1, first_text);
            let picker = selected_package(bytes);
            assert_eq!(frame(&picker, picker_scope, 360, 640, true).1, first_text);
        }
    }

    #[test]
    fn stored_worksheet_scope_is_truthful_with_or_without_the_grid_action() {
        let pick = |bytes: &[u8]| Reader::from_picked(document::read_external(bytes, &mut || false).unwrap());
        let packaged: &[(&[u8], &str)] = &[
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.xlsx"),
             "XLSX · Picker omits sheets marked hidden\nCell text; formulas are not recalculated."),
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.ods"), PICKER_ODS_SCOPE),
        ];
        for &(bytes, scope) in packaged {
            pick(bytes).with_node(360, 640, None, HOME, ReaderPalette::Inherit, |root| {
                let Content::Frame { children: [toggle, preview] } = root.content else { panic!("missing worksheet text controls") };
                assert!(matches!(toggle.content, Content::Button { label: "Worksheet grid", enabled: true, .. }));
                let Content::Frame { children: [_, heading, ..] } = preview.content else { panic!("missing worksheet text scope") };
                assert!(matches!(heading.content, Content::Text { text } if text == scope));
            });
        }
        let flat = pick(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fods"));
        // The ordinary text frame starts with Back, not a grid toggle or a nested preview.
        frame(&flat, "FODS · Picker omits sheets marked hidden\nCell text; formulas are not recalculated.",
            360, 640, true);
    }

    #[test]
    fn picked_flat_sheets_and_slides_use_visibility_receipts() {
        let sheet = selected_package(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fods"));
        let slides = selected_package(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fodp"));
        assert_eq!(frame(&sheet, "FODS · Picker omits sheets marked hidden\nCell text; formulas are not recalculated.",
            360, 640, true).1, "AllDoc reading plan");
        assert_eq!(frame(&slides, "FODP · Picker omits slides marked hidden\nText alternative; not original slide layout.",
            360, 640, true).1, "AllDoc field guide");
    }

    #[test]
    fn picked_drawing_guides_use_page_labels_and_text_actions() {
        let files: &[(&[u8], &str)] = &[
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.odg"), "ODG"),
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fodg"), "FODG"),
        ];
        for &(bytes, format) in files {
            let scope = format!("{format} · Drawing page text\nText alternative; not original page layout.");
            let reader = selected_package(bytes);
            reader.with_node(360, 640, None, HOME, ReaderPalette::Inherit, |root| {
                assert_eq!(control(root, reader.pager.unwrap().sheets[0], "Previous sheet"), None);
                assert_eq!(control(root, reader.pager.unwrap().sheets[1], "Next sheet"), None);
            });
            round_trip(reader, &scope, &[
                ("Page 1", "Paragraph", "AllDoc field guide"),
                ("Page 1", "Paragraph", "Five pages. Two ways to read."),
                ("Page 1", "Paragraph", "AllDoc / 1 of 5"),
                ("Page 2", "Paragraph", "Read without interruption"),
                ("Page 2", "Paragraph", "Normal view scrolls from top to bottom."),
                ("Page 2", "Paragraph", "AllDoc / 2 of 5"),
            ]);
        }
    }

    #[test]
    fn drawing_pages_keep_authored_names_empty_pages_and_source_gaps() {
        const DRAWING: &[u8] = br#"<office:document
            xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0"
            xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
            office:mimetype="application/vnd.oasis.opendocument.graphics">
          <office:body><office:drawing>
            <draw:page draw:name="Cover"><text:p>First</text:p></draw:page>
            <draw:page draw:name="Intentionally empty"/>
            <draw:page draw:name="End"><text:h text:outline-level="1">Third</text:h></draw:page>
          </office:drawing></office:body>
        </office:document>"#;
        let scope = "FODG · Drawing page text\nText alternative; not original page layout.";
        round_trip(selected_package(DRAWING), scope, &[
            ("Page 1: Cover", "Paragraph", "First"),
            ("Page 2: Intentionally empty", "Page", ""),
            ("Page 3: End", "Heading", "Third"),
        ]);

        // Model an omitted retained page, not a drawing visibility rule.
        let mut doc = document::read_external(DRAWING, &mut || false).unwrap();
        assert_eq!(doc.sections.remove(1).source_ordinal(), Some(2));
        round_trip(Reader::from_external(doc), scope, &[
            ("Page 1: Cover", "Paragraph", "First"),
            ("Page 3: End", "Heading", "Third"),
        ]);
    }

    #[test]
    fn binary_picker_scope_keeps_the_visibility_caveats() {
        let xls = selected_package(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.xls"));
        let ppt = selected_package(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.ppt"));
        frame(&xls, "XLS · Picker omits tabs marked hidden\nStored values; hidden rows and columns may appear.",
            360, 640, true);
        frame(&ppt, "PPT · Picker omits slides marked hidden\nHidden slides without visibility flags may appear; text only.",
            360, 640, true);
    }

    #[test]
    fn costs_sheet_shows_stored_values_at_their_authored_addresses() {
        let s = "Sheet 1: Costs";
        round_trip(selected_package(XLSX), "XLSX · Picker omits sheets marked hidden\nCell text; formulas are not recalculated.", &[
            (s, "Cell A1", "Item"), (s, "Cell B1", "Amount"),
            (s, "Cell A2", "Reader"), (s, "Cell B2", "42"),
            (s, "Cell A3", "Renderer"), (s, "Cell B3", "7"),
        ]);
    }

    #[test]
    fn slides_keep_their_paragraphs_in_presentation_order() {
        let subtitle = "Editable content, static reading preview";
        round_trip(selected_package(PPTX), PPTX_SCOPE, &[
            ("Slide 1", "Paragraph", "AllDoc slides"), ("Slide 1", "Paragraph", subtitle),
            ("Slide 2", "Paragraph", "Second slide"), ("Slide 2", "Paragraph", subtitle),
        ]);
    }

    #[test]
    fn retained_slide_uses_source_number_not_dense_item_index() {
        let mut doc = document::read_external(PPTX, &mut || false).unwrap();
        // Parser controls exercise show=0/false. Isolate the resulting gap
        // here, retaining the real picker ordinal and authored second slide.
        doc.sections.remove(0);
        round_trip(Reader::from_external(doc), PPTX_SCOPE, &[
            ("Slide 2", "Paragraph", "Second slide"),
            ("Slide 2", "Paragraph", "Editable content, static reading preview"),
        ]);
    }

    #[cfg(target_os = "android")]
    #[test]
    fn ordinary_text_pager_retires_the_field_visit_without_an_intervening_frame() {
        fn owner(node: &Node<'_>, value: &str) -> Option<ActionId> {
            match node.content {
                Content::SelectableText { field, .. } => {
                    assert_eq!(test_body_value(node, true), value);
                    Some(field.action)
                }
                Content::Frame { children } => children.iter().find_map(|n| owner(n, value)),
                _ => None,
            }
        }
        let show = |r: &Reader, value: &str, prev| {
            r.with_node(360, 640, None, HOME, ReaderPalette::Inherit, |root| {
                assert_eq!(control(root, r.pager.unwrap().text[0], "Previous text"), Some(prev));
                assert_eq!(control(root, r.pager.unwrap().text[1], "Next text"), Some(true));
                owner(root, value).expect("authored selectable body")
            })
        };

        let files: &[(&[u8], &str, &str)] = &[
            (XLSX, "Item", "Amount"),
            (PPTX, "AllDoc slides", "Editable content, static reading preview"),
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fodg"),
                "AllDoc field guide", "Five pages. Two ways to read."),
        ];
        for &(bytes, first, middle) in files {
            let mut r = Reader::from_picked(document::read_external(bytes, &mut || false).unwrap());
            let initial = show(&r, first, false);
            assert!(!r.press_previous_text());
            assert_eq!(show(&r, first, false), initial);

            assert!(r.press_next_text());
            let mut visit = show(&r, middle, true);
            let [previous, next] = r.pager.unwrap().text;
            for (away, back) in [(next, previous), (previous, next)] {
                assert!(r.activate(away));
                assert!(r.displayed.get().is_none());
                assert!(r.activate(back)); // no declaration of the intervening body
                let returned = show(&r, middle, true);
                assert_ne!(returned, visit);
                assert_eq!(show(&r, middle, true), returned);
                visit = returned;
            }
        }
    }

    #[cfg(target_os = "android")]
    #[test]
    fn sheet_notice_and_empty_cell_retire_selection_even_when_authored_bytes_match_notice() {
        const NOTICE: &str = "No decoded cell text on this sheet.";
        let mut doc = document::read_external(XLSX, &mut || false).unwrap();
        let mut blank = document::read_external(XLSX, &mut || false).unwrap().sections.remove(0);
        blank.blocks.clear();
        doc.sections[0].blocks.truncate(2);
        doc.sections[0].blocks[0].text.clear();
        doc.sections[0].blocks[1].text = NOTICE.into();
        doc.sections.insert(1, blank);
        let mut reader = Reader::from_external(doc);
        let check = |r: &Reader, expected: &str, authored| {
            r.with_node(360, 640, None, HOME, ReaderPalette::Inherit, |root| {
                let Content::Frame { children } = root.content else { panic!("reader frame") };
                assert_eq!(test_body_value(&children[3], authored), expected);
                match children[3].content {
                    Content::SelectableText { field, .. } => Some(field.action),
                    _ => None,
                }
            })
        };
        assert_eq!(check(&reader, "", false), None);
        assert!(reader.press_next_text());
        let first = check(&reader, NOTICE, true).unwrap();
        assert!(reader.press_next_text());
        assert_eq!(check(&reader, NOTICE, false), None);
        assert!(reader.press_previous_text());
        let second = check(&reader, NOTICE, true).unwrap();
        assert_ne!(first, second);
        assert!(reader.press_previous_text());
        assert_eq!(check(&reader, "", false), None);
        assert!(reader.press_next_text());
        assert_ne!(check(&reader, NOTICE, true).unwrap(), second);
    }

    // Flat ODF exercises real parser output here, not picker admission.
    #[test]
    fn sparse_cells_and_blank_sheet_keep_coordinates_whitespace_and_section_order() {
        let ods = br#"<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
            xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"><office:body><office:spreadsheet>
            <table:table table:name="Zulu"><table:table-row table:number-rows-repeated="6"/>
            <table:table-row><table:table-cell table:number-columns-repeated="26"/>
            <table:table-cell><text:p><text:s text:c="2"/>late<text:tab/>fee<text:s/></text:p></table:table-cell>
            <table:table-cell><text:p><text:s text:c="3"/></text:p></table:table-cell></table:table-row></table:table>
            <table:table table:name="Blank"/>
            <table:table table:name="Alpha"><table:table-row><table:table-cell><text:p>first</text:p></table:table-cell>
            </table:table-row></table:table></office:spreadsheet></office:body></office:document>"#;
        let scope = "ODS · May include hidden sheets\nCell text; formulas are not recalculated.";
        let mut r = parsed_flat_odf(ods);
        assert!(r.press_next_sheet());
        assert_eq!(frame(&r, scope, 360, 640, false).1, "No decoded cell text on this sheet.");
        assert!(r.press_next_sheet());
        let target = frame(&r, scope, 360, 640, true);
        assert_eq!((&*target.0, &*target.1), ("Sheet 3: Alpha · Item 4 of 4: Cell A1", "first"));
        assert!(r.press_previous_sheet());
        assert!(r.press_previous_sheet());
        round_trip(r, scope, &[
            ("Sheet 1: Zulu", "Cell AA7", "  late\tfee "), ("Sheet 1: Zulu", "Cell AB7", "   "),
            ("Sheet 2: Blank", "Sheet", "No decoded cell text on this sheet."),
            ("Sheet 3: Alpha", "Cell A1", "first"),
        ]);
    }

    #[test]
    fn last_sheet_address_and_status_controls_do_not_rewrite_the_value() {
        let ods = br#"<o:document xmlns:o="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:t="urn:oasis:names:tc:opendocument:xmlns:table:1.0"><o:body><o:spreadsheet>
            <t:table t:name="Last&#10;sheet&#x202E;"><t:table-row t:number-rows-repeated="1048575"/>
            <t:table-row><t:table-cell t:number-columns-repeated="16383"/>
            <t:table-cell o:value-type="string" o:string-value=" =A1+1 "/></t:table-row></t:table>
            <t:table t:name="Other"/></o:spreadsheet></o:body></o:document>"#;
        round_trip(parsed_flat_odf(ods), "ODS · May include hidden sheets\nCell text; formulas are not recalculated.", &[
            ("Sheet 1: Last�sheet�", "Cell XFD1048576", " =A1+1 "),
            ("Sheet 2: Other", "Sheet", "No decoded cell text on this sheet."),
        ]);
    }

    #[test]
    fn named_slides_distinguish_an_empty_paragraph_from_an_empty_slide() {
        let odp = br#"<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0"
            xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
            xmlns:p="urn:oasis:names:tc:opendocument:xmlns:presentation:1.0"><office:body><office:presentation>
            <draw:page draw:name="Zulu"><draw:frame><draw:text-box>
            <text:p><text:s/>Start<text:tab/>A<text:line-break/>next<text:s/></text:p><text:p/>
            </draw:text-box></draw:frame><p:notes><text:p>Speaker notes are not body text</text:p></p:notes>
            </draw:page><draw:page draw:name="Interlude"/>
            <draw:page draw:name="Alpha"><draw:frame><draw:text-box><text:p>End</text:p>
            </draw:text-box></draw:frame></draw:page></office:presentation></office:body></office:document>"#;
        round_trip(parsed_flat_odf(odp), "ODP · May include hidden slides\nText alternative; not original slide layout.", &[
            ("Slide 1: Zulu", "Paragraph", " Start\tA\nnext "), ("Slide 1: Zulu", "Paragraph (empty)", ""),
            ("Slide 2: Interlude", "Slide", "No decoded text on this slide."),
            ("Slide 3: Alpha", "Paragraph", "End"),
        ]);
    }

    #[test]
    fn truncated_sheet_does_not_claim_the_next_source_sheet_was_blank() {
        let mut r = selected_package(include_bytes!("../../documents/fixtures/repeated-cells.ods"));
        let scope = PICKER_ODS_SCOPE;
        for _ in 1..4096 { assert!(r.press_next_text()); }
        let last = frame(&r, scope, 360, 640, true);
        assert_eq!(last.0, "Sheet 1: Repeated values · Item 4096 of 4097: Cell FAN1 (partial text)");
        assert_eq!(last.1, "Value");
        assert!(r.press_next_text());
        let (status, body, prev, next) = frame(&r, scope, 360, 640, false);
        assert_eq!(status, "Sheet 2: After preview capacity · Item 4097 of 4097: Sheet (partial text)");
        assert_eq!(body, "No decoded cell text on this sheet.");
        assert!(prev && !next);
        assert!(r.press_previous_text());
        assert_eq!(frame(&r, scope, 360, 640, true), last);
    }

    #[test]
    fn real_repeated_sheet_jumps_once_to_the_partial_empty_section_and_back() {
        let mut r = selected_package(include_bytes!("../../documents/fixtures/repeated-cells.ods"));
        let scope = PICKER_ODS_SCOPE;
        let before = frame(&r, scope, 360, 640, true);
        assert_eq!((&*before.0, &*before.1),
            ("Sheet 1: Repeated values · Item 1 of 4097: Cell A1 (partial text)", "Value"));
        let section_controls = |r: &Reader, config| {
            r.with_node(240, 640, config, HOME, ReaderPalette::Inherit, |root| (
                control(root, r.pager.unwrap().sheets[0], "Previous sheet").expect("expected previous sheet button"),
                control(root, r.pager.unwrap().sheets[1], "Next sheet").expect("expected next sheet button"),
            ))
        };
        assert_eq!(section_controls(&r, WindowConfiguration::new(1.0, 2.0, None)), (false, true));
        #[cfg(target_os = "android")]
        let first_owner = r.displayed.get().unwrap().3;
        assert!(!r.press_previous_sheet());
        #[cfg(target_os = "android")]
        assert_eq!(r.displayed.get().unwrap().3, first_owner);
        assert!(r.press_next_sheet());
        #[cfg(target_os = "android")]
        assert!(r.displayed.get().is_none());
        let last = frame(&r, scope, 360, 640, false);
        assert_eq!((&*last.0, &*last.1),
            ("Sheet 2: After preview capacity · Item 4097 of 4097: Sheet (partial text)",
             "No decoded cell text on this sheet."));
        assert_eq!(section_controls(&r, None), (true, false));
        assert!(!r.press_next_sheet());
        assert!(r.press_previous_sheet());
        assert_eq!(frame(&r, scope, 360, 640, true), before);
        #[cfg(target_os = "android")]
        assert_ne!(r.displayed.get().unwrap().3, first_owner);
        assert!(r.press_next_text()); // still the next cell, not the next sheet
        let cell = frame(&r, scope, 360, 640, true);
        assert_eq!((&*cell.0, &*cell.1),
            ("Sheet 1: Repeated values · Item 2 of 4097: Cell B1 (partial text)", "Value"));
    }

    #[test]
    fn prose_slides_and_single_sheet_have_no_section_actions() {
        for mut r in [Reader::open_example(), selected_package(PPTX), selected_package(XLSX)] {
            r.with_node(360, 640, None, HOME, ReaderPalette::Inherit, |root| {
                assert_eq!(control(root, r.pager.unwrap().sheets[0], "Previous sheet"), None);
                assert_eq!(control(root, r.pager.unwrap().sheets[1], "Next sheet"), None);
                let Content::Frame { children } = root.content else { panic!("missing reader frame") };
                assert_eq!(children.len(), 6);
            });
            assert!(!r.press_previous_sheet());
            assert!(!r.press_next_sheet());
        }
    }

    #[test]
    fn next_finishes_the_current_slide_paragraph_before_advancing() {
        let mut r = selected_package(PPTX);
        let mut rest = "AllDoc slides";
        let mut pages = Vec::new();
        while !rest.is_empty() {
            let page = frame(&r, PPTX_SCOPE, 96, 160, true);
            let (status, body, prev, next) = &page;
            assert!(!body.is_empty());
            rest = rest.strip_prefix(body.as_str()).expect("lost or duplicated slide text");
            let suffix = if pages.is_empty() { " · more" } else { " · continued" };
            assert_eq!(status, &format!("Slide 1 · Item 1 of 4: Paragraph{suffix}"));
            assert_eq!((*prev, *next), (!pages.is_empty(), true));
            pages.push(page);
            assert!(r.press_next_text());
        }
        assert!(pages.len() > 1);
        let (status, body, _, _) = frame(&r, PPTX_SCOPE, 96, 160, true);
        assert_eq!(status, "Slide 1 · Item 2 of 4: Paragraph · more");
        assert!(!body.is_empty() && "Editable content, static reading preview".starts_with(body.as_str()));
        for page in pages.into_iter().rev() {
            assert!(r.press_previous_text());
            assert_eq!(frame(&r, PPTX_SCOPE, 96, 160, true), page);
        }
        assert!(!r.press_previous_text());
    }
}

#[cfg(all(test, feature = "terminal", not(target_os = "android")))]
mod terminal_office_guide {
    use crate::terminal_app::TerminalApp;
    use native_ui::{
        RenderTarget,
        app::{AppEvent, WindowMetrics},
        dsl::{ActionId, Content, Node},
        terminal::{TerminalMetrics, TerminalSurface, TerminalTheme},
    };

    fn button(node: &Node<'_>, wanted: &str) -> Option<ActionId> {
        match node.content {
            Content::Button { label, action, enabled: true, .. } if label == wanted => Some(action),
            Content::Frame { children } => children.iter().find_map(|child| button(child, wanted)),
            _ => None,
        }
    }

    #[test]
    fn office_guide_body_cells_survive_the_last_next_at_both_terminal_heights() {
        const OPEN: &str = "Open Office guide example";
        const AUTHORED: &str = concat!(
            "AllDoc field guide Normal view scrolls vertically. ",
            "Present view shows one page at a time. Second page ",
            "Keep a notebook close and a reading list short.",
        );
        for rows in [40, 50] {
            let metrics = TerminalMetrics::new(8, 16).unwrap();
            let mut surface = TerminalSurface::new(45, rows, metrics, TerminalTheme::default()).unwrap();
            let viewport = surface.viewport();
            let mut app = TerminalApp::default();
            app.update(AppEvent::Opened(WindowMetrics::new(viewport.right as u32, viewport.bottom as u32)));
            let recents_actions = |app: &TerminalApp, surface: &mut TerminalSurface| {
                app.with_node(|root| {
                    let actions = (button(root, "Recents (selected)")?, button(root, OPEN)?);
                    (&mut *surface).render(root).unwrap();
                    surface.present(&mut std::io::sink()).unwrap();
                    Some(actions)
                }).flatten()
            };
            let entry = recents_actions(&app, &mut surface).expect("initial selected Recents and bundled guide");
            assert!(!app.update(AppEvent::Action(entry.1)).is_empty());

            let mut visible = String::new();
            let mut line = String::new();
            let mut pages = 0;
            loop {
                pages += 1;
                assert!(pages <= 16, "45x{rows}: pager did not reach its last offer");
                let (cells, next, back) = app.with_node(|root| {
                    let Content::Frame { children } = root.content else { panic!("reader frame") };
                    // Stock ReaderSectionLayout puts the body after Back, scope and status.
                    let cells = metrics.cell_bounds(children[3].bounds);
                    assert!(!cells.is_empty());
                    (&mut surface).render(root).unwrap();
                    surface.present(&mut std::io::sink()).unwrap();
                    (cells, button(root, "Next text"), button(root, "Back to Home").unwrap())
                }).unwrap();
                for y in cells.top..cells.bottom {
                    assert!(surface.row_text(y as u16, &mut line));
                    // The bundled guide's body is ASCII; test the cells, not the Node value.
                    let body_line = line.get(cells.left as usize..cells.right as usize).unwrap();
                    assert!(body_line.is_ascii());
                    visible.push_str(body_line);
                    visible.push(' ');
                }
                if let Some(next) = next {
                    assert!(!app.update(AppEvent::Action(next)).is_empty(), "45x{rows}: rejected visible Next");
                } else {
                    assert!(!app.update(AppEvent::Action(back)).is_empty());
                    let restored = recents_actions(&app, &mut surface).expect("Back must restore selected Recents and guide");
                    assert_ne!(restored.0, entry.0);
                    assert_ne!(restored.1, entry.1);
                    assert!(app.update(AppEvent::Action(entry.1)).is_empty(), "retired Home action reopened Reader");
                    assert_eq!(recents_actions(&app, &mut surface), Some(restored));
                    break;
                }
            }
            // Soft wrapping and authored paragraph breaks are both valid. Losing or
            // repeating a word (especially the final "short.") is not.
            let actual = visible.split_ascii_whitespace().collect::<Vec<_>>().join(" ");
            assert_eq!(actual, AUTHORED, "45x{rows}: guide body cells across {pages} pages");
        }
    }
}
