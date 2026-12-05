//! Step through decoded text blocks in document order, not original pages.
use crate::document::{self, Document, ExternalTextKind};
use std::{cell::{Cell, OnceCell, RefCell}, fmt, ops::{Deref, Range}};
#[path = "worksheet_grid.rs"]
mod worksheet_grid;
use worksheet_grid::Grid;
use unicode_segmentation::UnicodeSegmentation;
use native_ui::{app::WindowConfiguration, dsl::{ActionId, Node}};
use smallthingz_native_ui::alldoc::{
    ReaderAction, ReaderActions, ReaderPaging, ReaderPalette, ReaderSectionLayout, ReaderText,
};

const OFFICE_GUIDE: &[u8] =
    include_bytes!("../../../app/src/main/assets/examples/office/office-guide.rtf");
const FILE_NAME: &str = "office-guide.rtf";
const PREVIOUS: ActionId = ActionId(0x2500);
const NEXT: ActionId = ActionId(0x2501);
// 0x2502–0x2503 are the review PDF pager.
const PREVIOUS_SHEET: ActionId = ActionId(0x2504);
const NEXT_SHEET: ActionId = ActionId(0x2505);
const SCOPE: &str = "Office guide (bundled RTF)\nText only; not original layout.";
const EMPTY: &str = "This example has no readable text.";
const EXTERNAL_EMPTY: &str = "No readable text blocks in this preview.";
const FAILED: &str = "Could not read this bundled example.";

#[derive(Clone, Copy)]
enum Label {
    Paragraph, Heading, TableCell, SheetCell { row: u32, column: u16 },
    UnlocatedCell, Sheet, Slide, Page,
}

impl fmt::Display for Label {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match *self {
            Self::Paragraph => f.write_str("Paragraph"),
            Self::Heading => f.write_str("Heading"),
            Self::TableCell => f.write_str("Table cell"),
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
    window_starts: OnceCell<Box<[usize]>>,
}

impl Deref for BlockText {
    type Target = str;
    fn deref(&self) -> &str { &self.value }
}

impl BlockText {
    fn new(value: String) -> Self { Self { value: value.into_boxed_str(), window_starts: OnceCell::new() } }

    fn window(&self, anchor: usize) -> Range<usize> {
        debug_assert!(anchor < self.len());
        if self.len() <= PageSize::WINDOW { return 0..self.len(); }
        let starts = self.window_starts.get_or_init(|| {
            // Keep only interior window starts. A single forward iterator
            // carries segmentation context across the tentative byte cuts.
            let mut starts = Vec::new();
            let mut start = 0;
            for (at, cluster) in self.grapheme_indices(true) {
                if at != start && at + cluster.len() - start > PageSize::WINDOW {
                    starts.push(at);
                    start = at;
                }
            }
            starts.into_boxed_slice()
        });
        let i = starts.partition_point(|&start| start <= anchor);
        let start = if i == 0 { 0 } else { starts[i - 1] };
        start..starts.get(i).copied().unwrap_or(self.len())
    }
}

struct TextPreview {
    sections: Vec<String>,
    // One entry per retained sheet, including its textless placeholder.
    sheet_starts: Vec<usize>,
    blocks: Vec<TextBlock>,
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
            partial: doc.truncated,
            family,
        };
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
            for block in section.blocks {
                if family == Prose && block.text.trim().is_empty() { continue; }
                let kind = match (family, block.kind) {
                    (Sheet, "cell") => {
                        if (0..1_048_576).contains(&block.row) && (0..16_384).contains(&block.column) {
                            Label::SheetCell { row: block.row as u32, column: block.column as u16 }
                        } else {
                            preview.partial = true;
                            Label::UnlocatedCell
                        }
                    }
                    (Prose | Slides | DrawingPages, "paragraph") => Label::Paragraph,
                    (Prose | Slides | DrawingPages, "heading") => Label::Heading,
                    (Prose, "cell") => Label::TableCell,
                    _ => { preview.partial = true; continue; }
                };
                preview.blocks.push(TextBlock { section: index, kind, text: BlockText::new(block.text) });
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
#[derive(Clone, Copy)]
struct PageSize { columns: usize, rows: usize }

impl PageSize {
    const WINDOW: usize = 1024;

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
        for (at, cluster) in s.grapheme_indices(true) {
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

    // The anchor may be any byte, including inside a scalar on Back. Only
    // short windows need line layout. An oversized window is exactly one EGC.
    fn page(self, text: &BlockText, anchor: usize) -> Range<usize> {
        let window = text.window(anchor);
        if window.len() > Self::WINDOW { return window; }
        let mut start = window.start;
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

pub struct Reader {
    content: Result<TextPreview, &'static str>,
    external_scope: Option<String>,
    grid: Option<RefCell<Grid>>,
    at: usize,
    anchor: usize,
    // activate() uses the geometry of the last presented scene, not a guessed
    // screen size. Before first presentation, only block navigation is known.
    page_size: Cell<Option<PageSize>>,
    #[cfg(target_os = "android")]
    displayed: Cell<Option<(usize, usize, usize, ActionId)>>,
}

impl Reader {
    pub fn open_example() -> Self {
        Self::decode(OFFICE_GUIDE)
    }

    fn decode(bytes: &[u8]) -> Self {
        let content = document::load(bytes, FILE_NAME, &mut || false)
            .map(|doc| TextPreview::new(doc, ExternalTextKind::Document)).map_err(|error| error.message);
        Self {
            content, external_scope: None, grid: None, at: 0, anchor: 0, page_size: Cell::new(None),
            #[cfg(target_os = "android")]
            displayed: Cell::new(None),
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
            Some(ExternalTextKind::Sheet) if doc.format == "XLSX" => "XLSX · Picker omits sheets marked hidden\nCell text alternative; no grid or recalculation.".to_owned(),
            Some(ExternalTextKind::Slides) if doc.format == "PPTX" => "PPTX · Picker omits slides marked hidden\nText alternative; not original slide layout.".to_owned(),
            Some(ExternalTextKind::Sheet) if matches!(doc.format.as_str(), "ODS" | "FODS") && picker_sections("sheet") =>
                format!("{} · Picker omits sheets marked hidden\nCell text alternative; no grid or recalculation.", doc.format),
            Some(ExternalTextKind::Slides) if matches!(doc.format.as_str(), "ODP" | "FODP") && picker_sections("slide") =>
                format!("{} · Picker omits slides marked hidden\nText alternative; not original slide layout.", doc.format),
            Some(ExternalTextKind::Sheet) if doc.format == "XLS" => {
                let tabs = if picker_sections("sheet") { "Picker omits tabs marked hidden" } else { "May include hidden tabs" };
                format!("XLS · {tabs}\nStored values; hidden rows and columns may appear.")
            }
            Some(ExternalTextKind::Slides) if doc.format == "PPT" && picker_sections("slide") =>
                "PPT · Picker omits slides marked hidden\nHidden slides without visibility flags may appear; text only.".to_owned(),
            Some(ExternalTextKind::Sheet) => format!("{} · May include hidden sheets\nCell text alternative; no grid or recalculation.", doc.format),
            Some(ExternalTextKind::Slides) => format!("{} · May include hidden slides\nText alternative; not original slide layout.", doc.format),
            Some(ExternalTextKind::DrawingPages) =>
                format!("{} · Drawing page text\nText alternative; not original page layout.", doc.format),
            _ => format!("Selected document ({})\nText preview; not original layout.", doc.format),
        };
        let content = family.map(|kind| TextPreview::new(doc, kind)).ok_or("No supported text alternative.");
        Self {
            content, external_scope: Some(scope), grid: None, at: 0, anchor: 0, page_size: Cell::new(None),
            #[cfg(target_os = "android")]
            displayed: Cell::new(None),
        }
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

    pub(crate) fn uses_text_slices(&self) -> bool { self.external_scope.is_some() }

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

    fn page(&self, text: &BlockText) -> Range<usize> {
        if text.is_empty() { return 0..0; }
        self.page_size.get().map_or(0..text.len(), |size| size.page(text, self.anchor))
    }

    fn sheet_destination(&self, action: ActionId) -> Option<usize> {
        let preview = self.content.as_ref().ok()?;
        let section = preview.blocks.get(self.at)?.section;
        let neighbor = match action {
            PREVIOUS_SHEET => section.checked_sub(1)?,
            NEXT_SHEET => section.checked_add(1)?,
            _ => return None,
        };
        preview.sheet_starts.get(neighbor).copied()
    }

    fn sheet_paging(&self) -> Option<ReaderPaging<'static>> {
        if self.content.as_ref().ok()?.sheet_starts.len() < 2 { return None; }
        Some(ReaderPaging {
            previous: ReaderAction {
                label: "Previous sheet", action: PREVIOUS_SHEET.0,
                enabled: self.sheet_destination(PREVIOUS_SHEET).is_some(),
            },
            next: ReaderAction {
                label: "Next sheet", action: NEXT_SHEET.0,
                enabled: self.sheet_destination(NEXT_SHEET).is_some(),
            },
        })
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
                let text_at = grid.showing().then(||
                    grid.text_block().unwrap_or(preview.sheet_starts[grid.sheet()]));
                if !grid.toggle(text_sheet, text_cell) { return false; }
                if let Some(target) = text_at {
                    self.at = target;
                    self.anchor = 0;
                    #[cfg(target_os = "android")]
                    self.displayed.set(None);
                }
                return true;
            }
            if grid.showing() { return grid.activate(action); }
        }
        if matches!(action, PREVIOUS_SHEET | NEXT_SHEET) {
            let Some(target) = self.sheet_destination(action) else { return false; };
            self.at = target;
            self.anchor = 0;
            // A round trip before the destination is painted must not restore
            // selection owned by the previous visit to the same cell.
            #[cfg(target_os = "android")]
            self.displayed.set(None);
            return true;
        }
        if !matches!(action, PREVIOUS | NEXT) { return false; }
        let Ok(preview) = &self.content else { return false };
        let Some(block) = preview.blocks.get(self.at) else { return false };
        let page = self.page(&block.text);
        match action {
            NEXT if page.end < block.text.len() => self.anchor = page.end,
            PREVIOUS if page.start > 0 => self.anchor = page.start - 1,
            NEXT if self.at + 1 < preview.blocks.len() => {
                self.at += 1;
                self.anchor = 0;
            }
            PREVIOUS if self.at > 0 => {
                self.at -= 1;
                self.anchor = preview.blocks[self.at].text.len().saturating_sub(1);
            }
            _ => return false,
        }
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
            return self.with_text_node(width_px, height_px, configuration, back, palette, submit);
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
            self.with_text_node(w, h - top, configuration, back, palette, present)
        }
    }

    fn with_text_node<R>(
        &self,
        width_px: i32,
        height_px: i32,
        configuration: Option<WindowConfiguration>,
        back: ActionId,
        palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let density = crate::density(configuration);
        let font_scale = crate::font_scale(configuration);
        let layout = ReaderSectionLayout::new(width_px, height_px, density, font_scale, self.sheet_paging());
        let count = self.count();
        let external = self.uses_text_slices();
        if external {
            self.page_size.set(Some(PageSize::new(layout.body_size(), density, font_scale)));
        }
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
                    let page = self.page(&block.text);
                    has_prev |= page.start > 0;
                    has_next |= page.end < block.text.len();
                    position = if external {
                        let part = if page.start > 0 { " · continued" }
                            else if page.end < block.text.len() { " · more" } else { "" };
                        let noun = if preview.family == ExternalTextKind::Document { "Block" } else { "Item" };
                        let empty = if block.text.is_empty() && !matches!(block.kind, Label::Sheet | Label::Slide | Label::Page) {
                            " (empty)"
                        } else { "" };
                        format!("{section} · {noun} {n} of {count}: {}{empty}{partial}{part}", block.kind)
                    } else {
                        format!("{section} · Paragraph {n} of {count}{partial}")
                    };
                    let body = match block.kind {
                        Label::Sheet => "No decoded cell text on this sheet.",
                        Label::Slide => "No decoded text on this slide.",
                        Label::Page => "",
                        _ => {
                            let slice = &block.text[page.start..page.end];
                            #[cfg(target_os = "android")]
                            if !slice.is_empty() { owner = self.slice_owner(&page); }
                            slice
                        }
                    };
                    (position.as_str(), body)
                }
            },
        };
        let scope = self.external_scope.as_deref().unwrap_or(SCOPE);
        let (prev, next) = if external { ("Previous text", "Next text") }
            else { ("Previous paragraph", "Next paragraph") };

        let paging = (has_prev || has_next).then_some(ReaderPaging {
            previous: ReaderAction { label: prev, action: PREVIOUS.0, enabled: has_prev },
            next: ReaderAction { label: next, action: NEXT.0, enabled: has_next },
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
        layout.with_node(text, actions, palette, submit)
    }
}

#[cfg(test)]
pub(crate) fn test_body_value<'a>(node: &Node<'a>, _authored: bool) -> &'a str {
    use native_ui::dsl::Content;
    #[cfg(target_os = "android")]
    if _authored {
        let Content::SelectableText { field } = node.content else { panic!("missing selectable body") };
        assert!(field.field.enabled && field.field.read_only);
        assert_eq!(field.field.accessible_name, "Document text");
        return field.field.value;
    }
    let Content::Text { text } = node.content else { panic!("missing stock label") };
    text
}

#[cfg(test)]
mod tests {
    use super::*;
    use native_ui::dsl::Content;

    const BACK: ActionId = ActionId(9);
    const AUTHORED: [&str; 5] = [
        "AllDoc field guide",
        "Normal view scrolls vertically.",
        "Present view shows one page at a time.",
        "Second page",
        "Keep a notebook close and a reading list short.",
    ];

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
        assert!(text.window_starts.get().is_none());
        for i in (0..prefix.len()).rev() {
            assert_eq!(tiny.page(&text, i), i..i + 1);
        }
        assert_eq!(text.window_starts.get().unwrap().as_ref(), &[prefix.len(), end]);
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
        reader.page_size.set(Some(size));
        let starts = |r: &Reader, index: usize| {
            r.content.as_ref().unwrap().blocks[index].text.window_starts.get().map(|v| v.as_ptr())
        };
        assert_eq!(starts(&reader, 1), None);
        assert!(reader.activate(NEXT)); // last page of first block
        let first_index = starts(&reader, 0).unwrap();
        assert!(reader.activate(NEXT)); // enter second block
        assert_eq!(reader.at, 1);
        assert!(reader.activate(PREVIOUS));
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

    fn scene_at(reader: &Reader, index: usize) {
        let expected_position = format!("Document · Paragraph {} of {}", index + 1, AUTHORED.len());
        reader.with_node(360, 640, None, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert!(matches!(children[0].content,
                Content::Button { label: "Back to Home", action: BACK, enabled: true, .. }));
            assert!(matches!(children[1].content, Content::Text { text } if text == SCOPE));
            assert!(matches!(children[2].content,
                Content::Text { text } if text == expected_position.as_str()));
            assert_eq!(test_body_value(&children[3], true), AUTHORED[index]);
            assert!(matches!(children[4].content,
                Content::Button { label: "Previous paragraph", action: PREVIOUS, enabled, .. }
                    if enabled == (index > 0)));
            assert!(matches!(children[5].content,
                Content::Button { label: "Next paragraph", action: NEXT, enabled, .. }
                    if enabled == (index + 1 < AUTHORED.len())));
            let body = children[3].bounds;
            assert!(body.top < body.bottom && body.bottom <= children[4].bounds.top);
            assert!(children[4].bounds.right <= children[5].bounds.left);
        });
    }

    #[test]
    fn real_example_navigates_every_exact_decoded_paragraph_in_both_directions() {
        let mut reader = Reader::open_example();
        assert!(!reader.activate(PREVIOUS));
        assert!(!reader.activate(BACK));
        for index in 0..AUTHORED.len() {
            scene_at(&reader, index);
            assert_eq!(reader.activate(NEXT), index + 1 < AUTHORED.len());
        }
        for index in (0..AUTHORED.len() - 1).rev() {
            assert!(reader.activate(PREVIOUS));
            scene_at(&reader, index);
        }
        assert!(!reader.activate(PREVIOUS));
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
        assert!(!reader.activate(PREVIOUS));
        expect_external(&reader, scope, "Chapter 1 · Block 1 of 6: Heading", "AllDoc field guide");
        assert!(reader.activate(NEXT));
        expect_external(&reader, scope, "Chapter 1 · Block 2 of 6: Paragraph", "A short book for a quiet afternoon.");
        assert!(reader.activate(NEXT));
        expect_external(&reader, scope, "Chapter 1 · Block 3 of 6: Heading", "Find a page");
    }

    #[test]
    fn selected_fb2_navigates_visible_table_cells_then_returns_to_prose() {
        let mut reader = external(include_bytes!("../../documents/fixtures/fb2-visible-source.fb2"));
        let scope = "Selected document (FB2)\nText preview; not original layout.";
        let blocks = [
            ("Heading", "Harbour log"),
            ("Paragraph", "Read the tide."),
            ("Paragraph", "Mind the shoals."),
            ("Paragraph", "The sea remembers."),
            ("Paragraph", "A sailor"),
            ("Paragraph", "First light"),
            ("Paragraph", "Last buoy"),
            ("Paragraph", "Early April"),
            ("Table cell", "Mark"),
            ("Table cell", "Depth"),
            ("Table cell", "Amber"),
            ("Table cell", "Nine feet"),
            ("Paragraph", "Back ashore."),
        ];
        assert!(!reader.activate(PREVIOUS));
        for (i, (kind, body)) in blocks.iter().enumerate() {
            let position = format!("Harbour log · Block {} of {}: {kind}", i + 1, blocks.len());
            expect_external(&reader, scope, &position, body);
            assert_eq!(reader.activate(NEXT), i + 1 < blocks.len());
        }
    }

    #[test]
    fn selected_word_cell_is_text_not_a_paragraph_or_a_grid() {
        let mut reader = external(include_bytes!("../../../app/src/androidTest/assets/office/sample.docx"));
        assert!(reader.activate(NEXT));
        assert!(reader.activate(NEXT));
        expect_external(&reader, "Selected document (DOCX)\nText preview; not original layout.",
            "Document · Block 3 of 4: Table cell", "Table cell");
    }

    #[test]
    fn selected_rtf_reports_empty_and_bounded_partial_text() {
        let scope = "Selected document (RTF)\nText preview; not original layout.";
        let mut reader = external(br"{\rtf1}");
        expect_external(&reader, scope, "", EXTERNAL_EMPTY);
        assert!(!reader.activate(NEXT));

        // Actual RTF paragraphs crossing the semantic decoder's block limit.
        let mut bytes = br"{\rtf1 ".to_vec();
        for _ in 0..4097 {
            bytes.extend_from_slice(AUTHORED[0].as_bytes());
            bytes.extend_from_slice(br"\par ");
        }
        bytes.push(b'}');
        let reader = external(&bytes);
        expect_external(&reader, scope, "Document · Block 1 of 4096: Paragraph (partial text)", AUTHORED[0]);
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
                let Content::Button { action: PREVIOUS, enabled: prev, .. } = children[4].content
                    else { panic!("missing previous") };
                let Content::Button { action: NEXT, enabled: next, .. } = children[5].content
                    else { panic!("missing next") };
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
        assert!(!reader.activate(PREVIOUS));
        assert!(reader.activate(NEXT));
        let second = shown(&reader, 360, 640);
        assert_eq!(second.start, first.end);

        // Resize in place, without an intervening action. The smaller page
        // still contains the cursor; restoring the size restores the slice.
        let narrow = shown(&reader, 160, 320);
        assert!(narrow.contains(&second.start));
        assert!(narrow.len() < second.len());
        assert_eq!(shown(&reader, 360, 640), second);
        assert_eq!(shown(&reader, 160, 320), narrow);
        assert!(reader.activate(NEXT));
        assert_eq!(shown(&reader, 160, 320).start, narrow.end);
        assert!(reader.activate(PREVIOUS));
        assert_eq!(shown(&reader, 160, 320), narrow);

        // Start at the front in the resized viewport and cover every byte
        // exactly once, including the final tail; Back retraces the same cuts.
        let mut start = narrow.start;
        while reader.activate(PREVIOUS) {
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
            if !reader.activate(NEXT) { break; }
        }
        assert_eq!(end, expected.len());
        for page in pages.into_iter().rev().skip(1) {
            assert!(reader.activate(PREVIOUS));
            assert_eq!(shown(&reader, 160, 320), page);
        }
        assert!(!reader.activate(PREVIOUS));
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
                    let Content::SelectableText { field } = children[3].content else { panic!("body") };
                    (field.action, field.field.value.len())
                })
        };
        let first = owner(&reader, 160, 1.0);
        assert_eq!(owner(&reader, 160, 1.0), first);
        let wider = owner(&reader, 320, 1.0);
        assert!(wider.1 > first.1 && wider.0 != first.0);
        let larger_font = owner(&reader, 320, 2.0);
        assert!(larger_font.1 < wider.1 && larger_font.0 != wider.0);
        assert!(reader.activate(NEXT));
        let equal_text_page = owner(&reader, 320, 2.0);
        assert_eq!(equal_text_page.1, larger_font.1);
        assert_ne!(equal_text_page.0, larger_font.0);
        assert_ne!(owner(&external(input.as_bytes()), 160, 1.0).0, first.0);
    }

    #[test]
    fn truncated_existing_asset_keeps_back_but_does_not_offer_paging() {
        let bytes = OFFICE_GUIDE.trim_ascii_end();
        let mut reader = Reader::decode(&bytes[..bytes.len() - 1]);
        assert!(!reader.activate(NEXT));
        assert!(!reader.activate(PREVIOUS));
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
        assert!(!reader.activate(NEXT));
        assert!(!reader.activate(PREVIOUS));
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
    const PICKER_ODS_SCOPE: &str = "ODS · Picker omits sheets marked hidden\nCell text alternative; no grid or recalculation.";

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
            let prev = control(root, PREVIOUS, "Previous text").expect("missing previous text");
            let next = control(root, NEXT, "Next text").expect("missing next text");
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
        assert!(!r.activate(PREVIOUS));
        for i in 0..count {
            assert!(!r.activate(HOME)); // Back belongs to the shell.
            check(&r, i);
            assert_eq!(r.activate(NEXT), i + 1 < count);
        }
        for i in (0..count).rev() {
            check(&r, i);
            assert_eq!(r.activate(PREVIOUS), i > 0);
        }
        check(&r, 0);
    }

    #[test]
    fn packaged_odf_scope_requires_picker_visibility_receipts() {
        let files: &[(&[u8], &str, &str, &str)] = &[
            (include_bytes!("../../../app/src/main/assets/examples/office/office-guide.ods"),
             "ODS · May include hidden sheets\nCell text alternative; no grid or recalculation.",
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
    fn picked_flat_sheets_and_slides_use_visibility_receipts() {
        let sheet = selected_package(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fods"));
        let slides = selected_package(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fodp"));
        assert_eq!(frame(&sheet, "FODS · Picker omits sheets marked hidden\nCell text alternative; no grid or recalculation.",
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
                assert_eq!(control(root, PREVIOUS_SHEET, "Previous sheet"), None);
                assert_eq!(control(root, NEXT_SHEET, "Next sheet"), None);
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
        round_trip(selected_package(XLSX), "XLSX · Picker omits sheets marked hidden\nCell text alternative; no grid or recalculation.", &[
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
                    Content::SelectableText { field } => Some(field.action),
                    _ => None,
                }
            })
        };
        assert_eq!(check(&reader, "", false), None);
        assert!(reader.activate(NEXT));
        let first = check(&reader, NOTICE, true).unwrap();
        assert!(reader.activate(NEXT));
        assert_eq!(check(&reader, NOTICE, false), None);
        assert!(reader.activate(PREVIOUS));
        let second = check(&reader, NOTICE, true).unwrap();
        assert_ne!(first, second);
        assert!(reader.activate(PREVIOUS));
        assert_eq!(check(&reader, "", false), None);
        assert!(reader.activate(NEXT));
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
        let scope = "ODS · May include hidden sheets\nCell text alternative; no grid or recalculation.";
        let mut r = parsed_flat_odf(ods);
        assert!(r.activate(NEXT_SHEET));
        assert_eq!(frame(&r, scope, 360, 640, false).1, "No decoded cell text on this sheet.");
        assert!(r.activate(NEXT_SHEET));
        let target = frame(&r, scope, 360, 640, true);
        assert_eq!((&*target.0, &*target.1), ("Sheet 3: Alpha · Item 4 of 4: Cell A1", "first"));
        assert!(r.activate(PREVIOUS_SHEET));
        assert!(r.activate(PREVIOUS_SHEET));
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
        round_trip(parsed_flat_odf(ods), "ODS · May include hidden sheets\nCell text alternative; no grid or recalculation.", &[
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
        for _ in 1..4096 { assert!(r.activate(NEXT)); }
        let last = frame(&r, scope, 360, 640, true);
        assert_eq!(last.0, "Sheet 1: Repeated values · Item 4096 of 4097: Cell FAN1 (partial text)");
        assert_eq!(last.1, "Value");
        assert!(r.activate(NEXT));
        let (status, body, prev, next) = frame(&r, scope, 360, 640, false);
        assert_eq!(status, "Sheet 2: After preview capacity · Item 4097 of 4097: Sheet (partial text)");
        assert_eq!(body, "No decoded cell text on this sheet.");
        assert!(prev && !next);
        assert!(r.activate(PREVIOUS));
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
                control(root, PREVIOUS_SHEET, "Previous sheet").expect("expected previous sheet button"),
                control(root, NEXT_SHEET, "Next sheet").expect("expected next sheet button"),
            ))
        };
        assert_eq!(section_controls(&r, WindowConfiguration::new(1.0, 2.0, None)), (false, true));
        #[cfg(target_os = "android")]
        let first_owner = r.displayed.get().unwrap().3;
        assert!(!r.activate(PREVIOUS_SHEET));
        #[cfg(target_os = "android")]
        assert_eq!(r.displayed.get().unwrap().3, first_owner);
        assert!(r.activate(NEXT_SHEET));
        #[cfg(target_os = "android")]
        assert!(r.displayed.get().is_none());
        let last = frame(&r, scope, 360, 640, false);
        assert_eq!((&*last.0, &*last.1),
            ("Sheet 2: After preview capacity · Item 4097 of 4097: Sheet (partial text)",
             "No decoded cell text on this sheet."));
        assert_eq!(section_controls(&r, None), (true, false));
        assert!(!r.activate(NEXT_SHEET));
        assert!(r.activate(PREVIOUS_SHEET));
        assert_eq!(frame(&r, scope, 360, 640, true), before);
        #[cfg(target_os = "android")]
        assert_ne!(r.displayed.get().unwrap().3, first_owner);
        assert!(r.activate(NEXT)); // still the next cell, not the next sheet
        let cell = frame(&r, scope, 360, 640, true);
        assert_eq!((&*cell.0, &*cell.1),
            ("Sheet 1: Repeated values · Item 2 of 4097: Cell B1 (partial text)", "Value"));
    }

    #[test]
    fn prose_slides_and_single_sheet_have_no_section_actions() {
        for mut r in [Reader::open_example(), selected_package(PPTX), selected_package(XLSX)] {
            r.with_node(360, 640, None, HOME, ReaderPalette::Inherit, |root| {
                assert_eq!(control(root, PREVIOUS_SHEET, "Previous sheet"), None);
                assert_eq!(control(root, NEXT_SHEET, "Next sheet"), None);
                let Content::Frame { children } = root.content else { panic!("missing reader frame") };
                assert_eq!(children.len(), 6);
            });
            assert!(!r.activate(PREVIOUS_SHEET));
            assert!(!r.activate(NEXT_SHEET));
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
            assert!(r.activate(NEXT));
        }
        assert!(pages.len() > 1);
        let (status, body, _, _) = frame(&r, PPTX_SCOPE, 96, 160, true);
        assert_eq!(status, "Slide 1 · Item 2 of 4: Paragraph · more");
        assert!(!body.is_empty() && "Editable content, static reading preview".starts_with(body.as_str()));
        for page in pages.into_iter().rev() {
            assert!(r.activate(PREVIOUS));
            assert_eq!(frame(&r, PPTX_SCOPE, 96, 160, true), page);
        }
        assert!(!r.activate(PREVIOUS));
    }
}
