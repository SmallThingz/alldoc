//! Step through decoded text blocks in document order, not original pages.
use crate::document::{self, Document};
use std::{cell::Cell, ops::Range};
use native_ui::{
    IRect,
    dsl::{ActionId, Node},
    ui,
};

const OFFICE_GUIDE: &[u8] =
    include_bytes!("../../../app/src/main/assets/examples/office/office-guide.rtf");
const FILE_NAME: &str = "office-guide.rtf";
const PREVIOUS: ActionId = ActionId(0x2500);
const NEXT: ActionId = ActionId(0x2501);
const SCOPE: &str = "Office guide (bundled RTF)\nText only; not original layout.";
const EMPTY: &str = "This example has no readable text.";
const EXTERNAL_EMPTY: &str = "No readable text blocks in this preview.";
const FAILED: &str = "Could not read this bundled example.";

struct TextBlock {
    section: usize,
    kind: &'static str,
    text: String,
}

struct TextPreview {
    sections: Vec<String>,
    blocks: Vec<TextBlock>,
    partial: bool,
}

impl From<Document> for TextPreview {
    fn from(doc: Document) -> Self {
        let mut preview = Self {
            sections: Vec::with_capacity(doc.sections.len()),
            blocks: Vec::new(),
            partial: doc.truncated,
        };
        // Move authored strings once. Frames index the current block directly;
        // pictures, styles and other unused parser data need not live in the UI.
        for section in doc.sections {
            let index = preview.sections.len();
            preview.sections.push(section.title);
            for block in section.blocks {
                if block.text.trim().is_empty() { continue; }
                let kind = match block.kind {
                    "paragraph" => "Paragraph",
                    "heading" => "Heading",
                    "cell" => "Table cell",
                    _ => { preview.partial = true; continue; }
                };
                preview.blocks.push(TextBlock { section: index, kind, text: block.text });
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
    fn new(body: IRect, density: f32) -> Self {
        let scale = if density.is_finite() && density > 0.0 { density } else { 1.0 };
        let units = |px: i32, step: f32| (((px as f32 / scale - 16.0) / step) as usize).max(1);
        Self { columns: units(body.right - body.left, 24.0), rows: units(body.bottom - body.top, 36.0) }
    }

    fn line(self, s: &str) -> usize {
        let mut columns = 0;
        let mut word_break = 0;
        for (at, c) in s.char_indices() {
            let end = at + c.len_utf8();
            match c {
                '\r' => return end + usize::from(s.as_bytes().get(end) == Some(&b'\n')),
                '\n' | '\x0b' | '\x0c' | '\u{85}' | '\u{2028}' | '\u{2029}' => return end,
                _ => {}
            }
            let advance = if c == '\t' { 8.min(self.columns) } else { 1 };
            if columns + advance > self.columns {
                return if word_break > 0 { word_break } else { at };
            }
            columns += advance;
            if c == ' ' || c == '\t' { word_break = end; }
        }
        s.len()
    }

    // A byte anchor survives resize. Rescan at most one small, scalar-aligned
    // window to find its canonical page in either direction, even when entering
    // a previous block at its end. No page directory or copied substrings.
    fn page(self, s: &str, anchor: usize) -> Range<usize> {
        const WINDOW: usize = 1024;
        debug_assert!(!s.is_empty() && anchor < s.len());
        let base = s.floor_char_boundary(anchor) / WINDOW * WINDOW;
        let mut start = s.ceil_char_boundary(base);
        let limit = s.ceil_char_boundary((base + WINDOW).min(s.len()));
        loop {
            let mut end = start;
            for _ in 0..self.rows {
                end += self.line(&s[end..limit]);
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
    at: usize,
    anchor: usize,
    // activate() uses the geometry of the last presented scene, not a guessed
    // screen size. Before first presentation, only block navigation is known.
    page_size: Cell<Option<PageSize>>,
}

impl Reader {
    pub fn open_example() -> Self {
        Self::decode(OFFICE_GUIDE)
    }

    fn decode(bytes: &[u8]) -> Self {
        let content = document::load(bytes, FILE_NAME, &mut || false)
            .map(TextPreview::from).map_err(|error| error.message);
        Self { content, external_scope: None, at: 0, anchor: 0, page_size: Cell::new(None) }
    }

    /// The worker has already admitted and decoded the selected stream.
    pub(crate) fn from_external(doc: Document) -> Self {
        let scope = format!("Selected document ({})\nText preview; not original layout.", doc.format);
        Self { content: Ok(doc.into()), external_scope: Some(scope), at: 0, anchor: 0, page_size: Cell::new(None) }
    }

    fn count(&self) -> usize {
        self.content.as_ref().map_or(0, |text| text.blocks.len())
    }

    fn page(&self, text: &str) -> Range<usize> {
        self.page_size.get().map_or(0..text.len(), |size| size.page(text, self.anchor))
    }

    /// Navigate only within the reader. The app shell owns Back to Home.
    pub fn activate(&mut self, action: ActionId) -> bool {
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
                self.anchor = preview.blocks[self.at].text.len() - 1;
            }
            _ => return false,
        }
        true
    }

    pub fn with_node<R>(
        &self,
        width_px: i32,
        height_px: i32,
        density: f32,
        back: ActionId,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let width = width_px.max(0);
        let height = height_px.max(0);
        let layout = Layout::new(width, height, density);
        let count = self.count();
        let external = self.external_scope.is_some();
        if external { self.page_size.set(Some(PageSize::new(layout.text, density))); }
        let mut has_prev = self.at > 0;
        let mut has_next = self.at + 1 < count;
        let position;
        let (status, text) = match &self.content {
            Err(message) => (FAILED, *message),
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
                        format!("{section} · Block {n} of {count}: {}{partial}{part}", block.kind)
                    } else {
                        format!("{section} · Paragraph {n} of {count}{partial}")
                    };
                    (position.as_str(), &block.text[page])
                }
            },
        };
        let scope = self.external_scope.as_deref().unwrap_or(SCOPE);
        let (prev, next) = if external { ("Previous text", "Next text") }
            else { ("Previous paragraph", "Next paragraph") };

        // Stock TextViews wrap the borrowed text slice. The
        // Android Views backend at a828 does not accept ParagraphDeclaration
        // or ButtonLabelLayout::Wrap. Keep the actual text unmodified.
        let children = [
            ui!(button(layout.back, None, "Back to Home", back, true)),
            ui!(text(layout.scope, None, scope)),
            ui!(text(layout.status, None, status)),
            ui!(text(layout.text, None, text)),
            ui!(button(layout.previous, None, prev, PREVIOUS, has_prev)),
            ui!(button(layout.next, None, next, NEXT, has_next)),
        ];
        let visible = if has_prev || has_next { &children[..] } else { &children[..4] };
        submit(&ui!(frame(IRect::new(0, 0, width, height), None, visible)))
    }
}

struct Layout {
    back: IRect,
    scope: IRect,
    status: IRect,
    text: IRect,
    previous: IRect,
    next: IRect,
}

impl Layout {
    fn new(width: i32, height: i32, density: f32) -> Self {
        let density = if density.is_finite() && density > 0.0 { density } else { 1.0 };
        let dp = |value: f32| ((value * density).round() as i32).max(1);
        let gutter = dp(16.0).min(width / 12);
        let content = (width - 2 * gutter).min(dp(640.0));
        let left = (width - content) / 2;
        let right = left + content;
        let top = dp(12.0).min(height / 24);
        let button = dp(56.0).min(height / 4);
        let footer = height - top - button;
        let scope = dp(54.0).min(height / 6);
        let status = dp(40.0).min(height / 8);
        let back_end = top + button;
        let scope_end = back_end + scope;
        let status_end = scope_end + status;
        let body_start = (status_end + dp(8.0).min(height / 24)).min(footer);
        let body_end = (footer - dp(8.0).min(height / 24)).max(body_start);
        let gap = dp(8.0).min(content / 8);
        let split = left + (content - gap) / 2;

        Self {
            back: IRect::new(left, top, left + dp(176.0).min(content), back_end),
            scope: IRect::new(left, back_end, right, scope_end),
            status: IRect::new(left, scope_end, right, status_end),
            text: IRect::new(left, body_start, right, body_end),
            previous: IRect::new(left, footer, split, height - top),
            next: IRect::new(split + gap, footer, right, height - top),
        }
    }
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

    fn scene_at(reader: &Reader, index: usize) {
        let expected_position = format!("Document · Paragraph {} of {}", index + 1, AUTHORED.len());
        reader.with_node(360, 640, 1.0, BACK, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert!(matches!(children[0].content,
                Content::Button { label: "Back to Home", action: BACK, enabled: true, .. }));
            assert!(matches!(children[1].content, Content::Text { text } if text == SCOPE));
            assert!(matches!(children[2].content,
                Content::Text { text } if text == expected_position.as_str()));
            assert!(matches!(children[3].content, Content::Text { text } if text == AUTHORED[index]));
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
        reader.with_node(360, 640, 1.0, BACK, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame") };
            for (child, expected) in children[1..4].iter().zip([scope, position, body]) {
                assert!(matches!(child.content, Content::Text { text } if text == expected));
            }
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
            r.with_node(w, h, 1.0, BACK, |node| {
                let Content::Frame { children } = node.content else { panic!("reader frame") };
                let Content::Text { text } = children[3].content else { panic!("reader body") };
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

    #[test]
    fn truncated_existing_asset_keeps_back_but_does_not_offer_paging() {
        let bytes = OFFICE_GUIDE.trim_ascii_end();
        let mut reader = Reader::decode(&bytes[..bytes.len() - 1]);
        assert!(!reader.activate(NEXT));
        assert!(!reader.activate(PREVIOUS));
        reader.with_node(360, 640, 1.0, BACK, |node| {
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
        reader.with_node(360, 640, 1.0, BACK, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert_eq!(children.len(), 4);
            assert!(matches!(children[3].content, Content::Text { text: "This example has no readable text." }));
        });
    }
}
