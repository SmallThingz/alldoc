use crate::odf_visibility::{Family, Styles, OFFICE};
use crate::xml::{self, attr, Token, Xml};
use crate::{append, bad, limit, prefix, unsupported, Context, Document, Result, TextBuffer, TEXT};
fn number(a: &[(String, String)], key: &str, default: u32) -> Result<u32> {
    match attr(a, key) {
        Some(v) => v.parse::<u32>().map_err(|_| bad("Invalid ODF repetition")),
        None => Ok(default),
    }
}
// Rows are retained for repetition; bound their combined text before storing cells.
fn retain_text(text: &str, remaining: &mut usize, truncated: &mut bool) -> Option<Box<str>> {
    let part = prefix(text, *remaining);
    *truncated |= part.len() != text.len();
    *remaining -= part.len();
    (!part.is_empty()).then(|| part.into())
}
// ODF 1.3 6.1.2: collapse ordinary XML whitespace before expanding explicit
// text:s/tab/line-break elements. Each paragraph owns its pending separator.
#[derive(Default)]
struct Spaces {
    started: bool,
    pending: bool,
}
impl Spaces {
    fn literal(&mut self, value: &str, text: &mut TextBuffer, truncated: &mut bool) {
        if self.pending {
            append(text, " ", truncated);
        }
        append(text, value, truncated);
        self.started = true;
        self.pending = false;
    }
    fn prose(&mut self, value: &str, text: &mut TextBuffer, truncated: &mut bool, cx: &mut Context) -> Result<()> {
        for (i, part) in value.split_inclusive([' ', '\t', '\r', '\n']).enumerate() {
            if i % 1024 == 0 { cx.check()?; }
            let word = part.trim_end_matches([' ', '\t', '\r', '\n']);
            if !word.is_empty() {
                self.literal(word, text, truncated);
            }
            if word.len() != part.len() { self.pending = self.started; }
        }
        Ok(())
    }
}
const TEXT_NS: &str = "urn:oasis:names:tc:opendocument:xmlns:text:1.0";
const DRAW_NS: &str = "urn:oasis:names:tc:opendocument:xmlns:drawing:1.0";
const TABLE_NS: &str = "urn:oasis:names:tc:opendocument:xmlns:table:1.0";
const DRAW_MIME: &str = "application/vnd.oasis.opendocument.graphics";

#[derive(Clone, Copy)]
struct FlatFormat { body: &'static str, id: &'static str }

fn flat_format(xml: &Xml<'_>, attrs: &[(String, String)]) -> Result<FlatFormat> {
    let mime = xml.attr_in(attrs, OFFICE, "mimetype")
        .ok_or_else(|| bad("Flat OpenDocument is missing its office:mimetype"))?;
    if attrs.iter().filter(|(key, _)| !key.starts_with("xmlns:")
        && key.rsplit(':').next() == Some("mimetype")).take(2).count() > 1
    {
        return Err(bad("Ambiguous flat OpenDocument MIME declaration"));
    }
    let (body, id) = match mime {
        "application/vnd.oasis.opendocument.text" => ("text", "FODT"),
        "application/vnd.oasis.opendocument.spreadsheet" => ("spreadsheet", "FODS"),
        "application/vnd.oasis.opendocument.presentation" => ("presentation", "FODP"),
        DRAW_MIME => ("drawing", "FODG"),
        _ => return Err(unsupported("Flat OpenDocument media family is not supported")),
    };
    Ok(FlatFormat { body, id })
}

enum PickerSections {
    Styled(Styles),
    DrawingPages,
}

impl PickerSections {
    fn element(&self) -> (&'static str, &'static str) {
        match self { Self::Styled(styles) => styles.family.element(), Self::DrawingPages => ("page", DRAW_NS) }
    }
}

// Paragraph text is already buffered. Keep only a checkpoint, not another text copy,
// so a saved hidden-paragraph field near the end can discard the whole paragraph.
struct Visibility {
    checkpoint: (usize, bool),
    truncated: bool,
    hidden: bool,
    visible: bool,
}
impl Visibility {
    fn new(text: &TextBuffer, truncated: bool) -> Self {
        Self { checkpoint: text.checkpoint(), truncated, hidden: false, visible: false }
    }
    fn field(&mut self, value: Option<&str>) {
        // ODF 1.3 makes is-hidden optional with no schema default. Only a saved
        // true value suppresses content; absent/false values never evaluate a condition.
        if matches!(value, Some("true" | "1")) { self.hidden = true; }
        else { self.visible = true; }
    }
    fn discard(&self, text: &mut TextBuffer, truncated: &mut bool) -> bool {
        if self.hidden && !self.visible {
            text.restore(self.checkpoint);
            *truncated = self.truncated;
            true
        } else { false }
    }
}
pub fn parse(bytes: &[u8], cx: &mut Context) -> Result<Document> {
    parse_with_package(bytes, cx, None)
}
pub(super) fn parse_with_package(
    bytes: &[u8], cx: &mut Context, package: Option<&mut crate::package::Package>,
) -> Result<Document> {
    parse_impl(bytes, cx, package, false, false)
}

pub(super) fn parse_for_picker(
    bytes: &[u8], cx: &mut Context, package: Option<&mut crate::package::Package>,
) -> Result<Document> {
    parse_impl(bytes, cx, package, true, false)
}

pub(super) fn parse_flat_for_picker(bytes: &[u8], cx: &mut Context) -> Result<Document> {
    parse_impl(bytes, cx, None, true, true)
}

fn parse_impl(
    bytes: &[u8], cx: &mut Context, mut package: Option<&mut crate::package::Package>, picker: bool,
    flat_picker: bool,
) -> Result<Document> {
    let mut odt = crate::odt_styles::Bindings::default();
    let mut frames = Some(crate::odp_frames::Draft::default());
    let source = xml::source(bytes)?;
    let mut xml = if picker { Xml::picker_namespaced(&source) } else { Xml::namespaced(&source) };
    let mut doc = Document::new("ODF");
    let mut section = None;
    let (mut root, mut body, mut found, mut in_cell, mut in_para) =
        (false, false, false, false, false);
    let mut mode = String::new();
    let (mut paragraph, mut cell, mut scalar) =
        (TextBuffer::default(), TextBuffer::default(), String::new());
    let (mut row, mut column, mut repeat_row, mut repeat_cell) = (0u32, 0u32, 1u32, 1u32);
    let mut cells: Vec<(u32, u32, Box<str>)> = vec![];
    let mut row_remaining = TEXT;
    let mut total_records = 0usize;
    let mut heading = 0;
    let mut paragraph_spaces: Vec<Spaces> = vec![];
    // Text boxes own their inner paragraphs without replacing the surrounding paragraph.
    let mut text_boxes: Vec<usize> = vec![];
    let mut cell_has_paragraph = false;
    let mut cell_suppressed_text = false;
    let mut notes_depth = 0;
    let mut footnote_depth = 0;
    let mut footnote = TextBuffer::default();
    let mut note_paragraphs = 0;
    let mut note_text_depth = 0;
    let mut note_spaces = Spaces::default();
    let mut hidden_depth = 0usize;
    let mut visibility: Vec<Visibility> = vec![];
    let mut note_visibility: Vec<(usize, Visibility, usize)> = vec![];
    let (mut qualified_root, mut qualified_body, mut package_content_root) = (false, false, false);
    let (mut picker_body_seen, mut picker_kind_seen) = (false, false);
    let mut flat: Option<FlatFormat> = None;
    let mut picker_sections: Option<PickerSections> = None;
    let (mut picker_active, mut picker_complete) = (false, false);
    let (mut picker_skip, mut ordinal) = (None, 0u16);
    loop {
        let token = xml.next(cx)?;
        if picker {
            if let Some(depth) = picker_skip {
                if matches!(&token, Token::End(_)) && xml.depth() < depth { picker_skip = None; }
                continue;
            }
            match &token {
                // Embedded image/media data is not authored prose. Consume and
                // validate the entire subtree without feeding the text model.
                Token::Start(name, _) if qualified_body && picker_kind_seen
                    && xml.depth() > 3 && name == "binary-data" && xml.element_in(OFFICE) =>
                {
                    picker_skip = Some(xml.depth());
                    continue;
                }
                Token::Start(name, _) if xml.depth() == 2 && name == "body" && xml.element_in(OFFICE) => {
                    if !qualified_root || std::mem::replace(&mut picker_body_seen, true) {
                        return Err(bad("Invalid OpenDocument picker body"));
                    }
                }
                Token::Start(name, _) if xml.depth() == 3 && qualified_body => {
                    if std::mem::replace(&mut picker_kind_seen, true) {
                        return Err(bad("Multiple OpenDocument picker body types"));
                    }
                    if !xml.element_in(OFFICE) || !matches!(name.as_str(), "text" | "spreadsheet" | "presentation" | "drawing") {
                        return Err(unsupported("OpenDocument picker body type is unsupported"));
                    }
                    if flat.is_some_and(|declared| declared.body != name.as_str()) {
                        return Err(bad("Flat OpenDocument MIME declaration does not match its body"));
                    }
                }
                Token::End(name) if qualified_body && xml.depth() == 1 && name == "body" => {
                    qualified_body = false;
                }
                _ => {}
            }
        }
        if let Some(scope) = &picker_sections {
            if matches!(&token, Token::Done) { break; }
            if picker_complete {
                if let Token::Start(name, _) = &token {
                    if xml.depth() == 2 && xml.element_in(OFFICE)
                        && matches!(name.as_str(), "body" | "styles" | "automatic-styles" | "master-styles")
                    {
                        return Err(bad("Unexpected OpenDocument body or styles after sheet or slide content"));
                    }
                }
                continue;
            }
            let (section_element, ns) = scope.element();
            match &token {
                Token::Start(n, attrs) if xml.depth() == 4 => {
                    if n != section_element || !xml.element_in(ns) {
                        picker_skip = Some(4);
                        continue;
                    }
                    ordinal = ordinal.checked_add(1).ok_or_else(|| limit("Too many ODF sheets or slides"))?;
                    if let PickerSections::Styled(styles) = scope {
                        if !styles.shown(attrs, &xml, cx)? {
                            picker_skip = Some(4);
                            continue;
                        }
                    }
                    picker_active = true;
                }
                Token::Start(n, _) if n == section_element => {
                    // A nested table/page is not another authored sheet/slide.
                    doc.truncated |= xml.element_in(ns);
                    picker_skip = Some(xml.depth());
                    continue;
                }
                Token::End(_) if xml.depth() == 3 => {
                    picker_active = false;
                    section = None;
                    continue;
                }
                Token::End(_) if xml.depth() == 2 => {
                    picker_complete = true;
                    continue;
                }
                _ if !picker_active => continue,
                _ => {}
            }
        }
        if (flat_picker || matches!(&picker_sections, Some(PickerSections::DrawingPages))) && body && found {
            if let Token::Start(n, _) = &token {
                let expected = match n.as_str() {
                    "p" | "h" | "s" | "tab" | "line-break" | "note" | "note-citation" => Some(TEXT_NS),
                    "table" | "table-row" | "table-cell" | "covered-table-cell" => Some(TABLE_NS),
                    "page" | "text-box" => Some(DRAW_NS),
                    _ => None,
                };
                if xml.element_in("http://www.w3.org/1999/xhtml")
                    || expected.is_some_and(|ns| !xml.element_in(ns))
                {
                    return Err(unsupported("Foreign markup cannot supply OpenDocument picker text"));
                }
            }
        }
        if frames.as_mut().is_some_and(|f| f.observe(&token, &xml, &doc).is_none()) {
            frames = None;
        }
        match token {
            Token::Start(n, a) => {
                if hidden_depth > 0 { hidden_depth += 1; continue; }
                if body && matches!(n.as_str(), "hidden-text" | "hidden-paragraph") && xml.element_in(TEXT_NS) {
                    let saved = xml.attr_in(&a, TEXT_NS, "is-hidden");
                    if n == "hidden-text" {
                        let value = xml.attr_in(&a, TEXT_NS, "string-value");
                        if matches!(saved, Some("true" | "1")) || value.is_some() {
                            if in_cell && notes_depth == 0 { cell_suppressed_text = true; }
                            if !matches!(saved, Some("true" | "1")) && notes_depth == 0 {
                                if let Some(value) = value.filter(|value| !value.is_empty()) {
                                    if footnote_depth > 0 && note_text_depth > 0 {
                                        note_spaces.literal(value, &mut footnote, &mut doc.truncated);
                                    } else if footnote_depth == 0 && in_para &&
                                        text_boxes.last().map_or(true, |depth| paragraph_spaces.len() > *depth) {
                                        paragraph_spaces.last_mut().unwrap().literal(value, &mut paragraph, &mut doc.truncated);
                                    }
                                }
                            }
                            // Saved visible string-value wins over stale body text; absent value
                            // keeps the existing character-data fallback. No expression is evaluated.
                            hidden_depth = 1;
                            continue;
                        }
                    }
                    if n == "hidden-paragraph" {
                        if notes_depth == 0 {
                            if footnote_depth > 0 {
                                if let Some((_, state, _)) = note_visibility.last_mut() { state.field(saved); }
                            } else if let Some(state) = visibility.last_mut() { state.field(saved); }
                        }
                        // The field controls visibility; its own character data is not prose.
                        hidden_depth = 1;
                        continue;
                    }
                }
                if notes_depth > 0 {
                    notes_depth += 1;
                    continue;
                }
                if footnote_depth > 0 {
                    if n == "annotation" {
                        notes_depth = 1;
                        continue;
                    }
                    footnote_depth += 1;
                    if matches!(n.as_str(), "note-citation" | "p" | "h") {
                        note_text_depth = footnote_depth;
                        note_spaces = Spaces::default();
                    }
                    if n == "p" || n == "h" {
                        note_visibility.push((footnote_depth, Visibility::new(&footnote, doc.truncated), note_paragraphs));
                        if !footnote.is_empty() {
                            append(
                                &mut footnote,
                                if note_paragraphs == 0 { ": " } else { "\n" },
                                &mut doc.truncated,
                            );
                        }
                        note_paragraphs += 1;
                    } else if note_text_depth > 0 {
                        match n.as_str() {
                            "s" => {
                                let count = number(&a, "c", 1)?;
                                if count > 65536 {
                                    return Err(limit("ODF space repetition exceeds bounds"));
                                }
                                note_spaces.literal(&" ".repeat(count as usize), &mut footnote, &mut doc.truncated);
                            }
                            "tab" => note_spaces.literal("\t", &mut footnote, &mut doc.truncated),
                            "line-break" => note_spaces.literal("\n", &mut footnote, &mut doc.truncated),
                            _ => {}
                        }
                    }
                    continue;
                }
                // Change history stores deleted body and editor comments, not current prose.
                if body && matches!(n.as_str(), "annotation" | "notes" | "tracked-changes") {
                    notes_depth = 1;
                    continue;
                }
                odt.enter(&n, &a, &xml, in_para);
                if body && in_para && n == "note" {
                    footnote_depth = 1;
                    footnote.clear();
                    note_paragraphs = 0;
                    continue;
                }
                if !root {
                    if flat_picker {
                        if n != "document" || !xml.element_in(OFFICE) {
                            return Err(unsupported("Selected XML is not a flat OpenDocument file"));
                        }
                        flat = Some(flat_format(&xml, &a)?);
                    }
                    if n != "document-content" && n != "document" {
                        return Err(unsupported("XML is not an OpenDocument document"));
                    }
                    qualified_root = picker && xml.element_in(OFFICE);
                    package_content_root = qualified_root && n == "document-content";
                    root = true;
                }
                if n == "body" && (!picker || (qualified_root && xml.depth() == 2 && xml.element_in(OFFICE))) {
                    qualified_body = picker;
                    body = true;
                }
                if body
                    && !found
                    && (!picker || (qualified_body && xml.depth() == 3 && xml.element_in(OFFICE)))
                    && matches!(
                        n.as_str(),
                        "text" | "spreadsheet" | "presentation" | "drawing"
                    )
                {
                    if picker && matches!(n.as_str(), "spreadsheet" | "presentation") {
                        if !qualified_body || xml.depth() != 3 || !xml.element_in(OFFICE) {
                            return Err(bad("Invalid OpenDocument picker sheet or slide structure"));
                        }
                        let family = if n == "spreadsheet" { Family::Sheet } else { Family::Slide };
                        picker_sections = Some(PickerSections::Styled(Styles::load(&source, package.as_deref_mut(), family, cx)?));
                        // Legacy ODP placement indexes every source slide. The picker is text-only.
                        frames = None;
                    } else if picker && n == "drawing" {
                        if !flat_picker {
                            if !package_content_root {
                                return Err(bad("The drawing package lacks an OpenDocument content root"));
                            }
                            let part = package.as_ref().filter(|p| p.has("mimetype"))
                                .ok_or_else(|| unsupported("The drawing package has no OpenDocument graphics media declaration"))?;
                            if part.read_bounded("mimetype", 128, cx)?.as_slice() != DRAW_MIME.as_bytes() {
                                return Err(bad("OpenDocument drawing body does not match its package media declaration"));
                            }
                        }
                        picker_sections = Some(PickerSections::DrawingPages);
                        frames = None;
                    }
                    found = true;
                    mode = n.clone();
                    doc.format = match n.as_str() {
                        "text" => "ODT",
                        "spreadsheet" => "ODS",
                        "drawing" => "ODG",
                        _ => "ODP",
                    }
                    .into();
                    if n == "text" {
                        section = doc.section("Document", "document");
                    }
                    if n == "spreadsheet" {
                        doc.warn("Cells show stored values; formulas, formatting and charts are not recalculated or rendered.");
                    }
                }
                if !body || !found {
                    continue;
                }
                match n.as_str() {
                    "page" if mode == "presentation" || mode == "drawing" => {
                        let page = matches!(&picker_sections, Some(PickerSections::DrawingPages));
                        let title = if let Some(scope) = &picker_sections {
                            xml.attr_in(&a, scope.element().1, "name")
                        } else { attr(&a, "name") }
                            .filter(|name| !page || !name.trim().is_empty())
                            .map(str::to_owned)
                            .unwrap_or_else(|| format!("{} {}", if page { "Page" } else { "Slide" },
                                if ordinal == 0 { doc.sections.len() + 1 } else { usize::from(ordinal) }));
                        section = doc.section(&title, if page { "page" } else { "slide" });
                        if let Some(index) = section.filter(|_| ordinal != 0) {
                            doc.sections[index].source_ordinal = ordinal;
                        }
                    }
                    "table" if mode == "spreadsheet" => {
                        let title = if let Some(scope) = &picker_sections {
                            xml.attr_in(&a, scope.element().1, "name")
                        } else { attr(&a, "name") };
                        section = doc.section(title.unwrap_or("Sheet"), "sheet");
                        if let Some(index) = section.filter(|_| ordinal != 0) {
                            doc.sections[index].source_ordinal = ordinal;
                        }
                        row = 0;
                    }
                    "table-row" if mode == "spreadsheet" => {
                        repeat_row = number(&a, "number-rows-repeated", 1)?;
                        if repeat_row == 0
                            || row
                                .checked_add(repeat_row)
                                .filter(|v| *v <= 1048576)
                                .is_none()
                        {
                            return Err(limit("ODF row range exceeds preview limits"));
                        }
                        column = 0;
                        cells.clear();
                        row_remaining = TEXT;
                    }
                    "table-cell" | "covered-table-cell" if mode == "spreadsheet" => {
                        if in_cell {
                            return Err(unsupported(
                                "Nested ODF spreadsheet tables are unsupported",
                            ));
                        }
                        in_cell = true;
                        cell.clear();
                        cell_has_paragraph = false;
                        cell_suppressed_text = false;
                        repeat_cell = number(&a, "number-columns-repeated", 1)?;
                        if repeat_cell == 0
                            || column
                                .checked_add(repeat_cell)
                                .filter(|v| *v <= 16384)
                                .is_none()
                        {
                            return Err(limit("ODF column range exceeds preview limits"));
                        }
                        scalar = [
                            "string-value",
                            "date-value",
                            "time-value",
                            "boolean-value",
                            "value",
                        ]
                        .iter()
                        .find_map(|k| attr(&a, k))
                        .unwrap_or("")
                        .into();
                        if attr(&a, "formula").is_some() {
                            doc.warn(
                                "Formula cells show saved values; formulas are not recalculated.",
                            );
                        }
                        total_records += 1;
                        if total_records > 8192 {
                            return Err(limit("ODF cell record limit exceeded"));
                        }
                    }
                    "text-box" => text_boxes.push(paragraph_spaces.len()),
                    "p" | "h" => {
                        let mut state = Visibility::new(&paragraph, doc.truncated);
                        if in_para {
                            if text_boxes.last().copied() != Some(paragraph_spaces.len()) {
                                return Err(bad("Nested ODF paragraphs"));
                            }
                            if !paragraph.is_empty() && !paragraph.ends_with('\n') {
                                append(&mut paragraph, "\n", &mut doc.truncated);
                            }
                        } else {
                            paragraph.clear();
                            state = Visibility::new(&paragraph, doc.truncated);
                            heading = if n == "h" {
                                number(&a, "outline-level", 1)?.clamp(1, 6) as i32
                            } else {
                                0
                            };
                        }
                        in_para = true;
                        paragraph_spaces.push(Spaces::default());
                        visibility.push(state);
                    }
                    "s" if in_para => {
                        let count = number(&a, "c", 1)?;
                        if count > 65536 {
                            return Err(limit("ODF space repetition exceeds bounds"));
                        }
                        paragraph_spaces.last_mut().unwrap().literal(&" ".repeat(count as usize), &mut paragraph, &mut doc.truncated);
                    }
                    "tab" if in_para => paragraph_spaces.last_mut().unwrap().literal("\t", &mut paragraph, &mut doc.truncated),
                    "line-break" if in_para => paragraph_spaces.last_mut().unwrap().literal("\n", &mut paragraph, &mut doc.truncated),
                    _ => {}
                }
            }
            Token::Text(_) if hidden_depth > 0 => {}
            Token::End(_) if hidden_depth > 0 => hidden_depth -= 1,
            Token::Text(_) if notes_depth > 0 => {}
            Token::End(_) if notes_depth > 0 => notes_depth -= 1,
            Token::Text(t) if footnote_depth > 0 => {
                if note_text_depth > 0 {
                    note_spaces.prose(&t, &mut footnote, &mut doc.truncated, cx)?;
                }
            }
            Token::End(_) if footnote_depth > 0 => {
                if note_visibility.last().is_some_and(|(depth, _, _)| *depth == footnote_depth) {
                    let (_, state, paragraphs) = note_visibility.pop().unwrap();
                    if state.discard(&mut footnote, &mut doc.truncated) { note_paragraphs = paragraphs; }
                }
                if note_text_depth == footnote_depth {
                    note_text_depth = 0;
                }
                footnote_depth -= 1;
                if footnote_depth == 0 {
                    let spaces = paragraph_spaces.last_mut().unwrap();
                    spaces.pending = false; // The synthetic note separator supplies this space.
                    spaces.started = true;
                    append(&mut paragraph, " [", &mut doc.truncated);
                    paragraph.append_buffer(&footnote, &mut doc.truncated);
                    append(&mut paragraph, "]", &mut doc.truncated);
                }
            }
            Token::Text(t)
                if in_para && text_boxes.last().map_or(true, |depth| paragraph_spaces.len() > *depth) =>
            {
                paragraph_spaces.last_mut().unwrap().prose(&t, &mut paragraph, &mut doc.truncated, cx)?;
            }
            Token::End(n) => {
                match n.as_str() {
                    "text-box" => {
                        text_boxes.pop();
                    }
                    "p" | "h" if paragraph_spaces.len() > 1 => {
                        paragraph_spaces.pop();
                        let state = visibility.pop().unwrap();
                        if !state.discard(&mut paragraph, &mut doc.truncated) {
                            append(&mut paragraph, "\n", &mut doc.truncated);
                        }
                    }
                    "p" | "h" if in_para => {
                        paragraph_spaces.pop();
                        in_para = false;
                        if visibility.pop().unwrap().discard(&mut paragraph, &mut doc.truncated) {
                            if in_cell { cell_suppressed_text = true; }
                            continue;
                        }
                        if in_cell {
                            if cell_has_paragraph {
                                append(&mut cell, "\n", &mut doc.truncated);
                            }
                            cell.append_buffer(&paragraph, &mut doc.truncated);
                            cell_has_paragraph = true;
                        } else {
                            let before = doc.blocks;
                            doc.push(
                                section,
                                if heading > 0 { "heading" } else { "paragraph" },
                                &paragraph,
                                -1,
                                -1,
                                heading,
                            );
                            if doc.blocks > before {
                                if let Some(s) = section {
                                    odt.emitted(s, doc.sections[s].blocks.len() - 1);
                                }
                            }
                        }
                    }
                    "table-cell" | "covered-table-cell" if in_cell => {
                        in_cell = false;
                        if cell.is_empty() && !cell_suppressed_text {
                            append(&mut cell, &scalar, &mut doc.truncated);
                        }
                        if let Some(text) =
                            retain_text(&cell, &mut row_remaining, &mut doc.truncated)
                        {
                            cells.push((column, repeat_cell, text));
                        }
                        column += repeat_cell;
                    }
                    "table-row" if mode == "spreadsheet" => {
                        if !cells.is_empty() {
                            // Repetition counts advance coordinates; they never reserve a dense grid.
                            let mut emitted = 0usize;
                            'rows: for r in 0..repeat_row {
                                for (c, n, text) in &cells {
                                    for d in 0..*n {
                                        if emitted == 8192 || doc.full() || section.is_none() {
                                            doc.truncated = true;
                                            break 'rows;
                                        }
                                        cx.tick()?;
                                        doc.push(
                                            section,
                                            "cell",
                                            text,
                                            (row + r) as i32,
                                            (c + d) as i32,
                                            0,
                                        );
                                        emitted += 1;
                                    }
                                }
                            }
                        }
                        row += repeat_row;
                    }
                    "body" if !flat_picker || xml.depth() == 1 => body = false,
                    _ => {}
                }
            }
            Token::Done => break,
            _ => {}
        }
    }
    if !found {
        return Err(unsupported("OpenDocument body type is unsupported"));
    }
    if doc.format == "ODT" {
        odt.apply(&mut doc, &source, package, cx)?;
    } else if let Some(frames) = frames {
        match frames.finish(&doc, package, cx) {
            Ok(table) => doc.odp_placement = table,
            Err(e) if e.code == "CANCELLED" => return Err(e),
            Err(_) => {} // Optional styles cannot make the semantic document unreadable.
        }
        cx.check()?;
    }
    if let Some(flat) = flat {
        doc.format = flat.id.into();
    }
    Ok(doc)
}

#[cfg(test)]
mod tests {
    use super::*;

    const TEST_NAMESPACES: &str = r#"xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
        xmlns:style="urn:oasis:names:tc:opendocument:xmlns:style:1.0"
        xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
        xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0"
        xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
        xmlns:presentation="urn:oasis:names:tc:opendocument:xmlns:presentation:1.0""#;

    fn visibility_package(subtype: &str, version: &str, content: &str, styles: &str) -> Vec<u8> {
        let media = format!("application/vnd.oasis.opendocument.{subtype}");
        let content = format!(r#"<office:document-content {TEST_NAMESPACES} office:version="{version}">{content}</office:document-content>"#);
        let styles = format!(r#"<office:document-styles {TEST_NAMESPACES} office:version="{version}">{styles}</office:document-styles>"#);
        let manifest = format!(r#"<manifest:manifest xmlns:manifest="urn:oasis:names:tc:opendocument:xmlns:manifest:1.0"
            manifest:version="{version}"><manifest:file-entry manifest:full-path="/" manifest:media-type="{media}"/>
            <manifest:file-entry manifest:full-path="content.xml" manifest:media-type="text/xml"/>
            <manifest:file-entry manifest:full-path="styles.xml" manifest:media-type="text/xml"/></manifest:manifest>"#);
        crate::office::tests::stored_test_package(&[("mimetype", &media), ("content.xml", &content),
            ("styles.xml", &styles), ("META-INF/manifest.xml", &manifest)])
    }

    #[test]
    fn flat_picker_applies_sheet_and_slide_visibility_in_source_order() {
        let sheet = format!(r#"<office:document {TEST_NAMESPACES} office:mimetype="application/vnd.oasis.opendocument.spreadsheet">
            <office:automatic-styles><style:style style:name="hidden" style:family="table">
            <style:table-properties table:display="false"/></style:style></office:automatic-styles>
            <office:body><office:spreadsheet><table:table table:name="First"/>
            <table:table table:name="Hidden" table:style-name="hidden"/><table:table table:name="Last"/>
            </office:spreadsheet></office:body></office:document>"#);
        let slide = format!(r#"<office:document {TEST_NAMESPACES} office:mimetype="application/vnd.oasis.opendocument.presentation">
            <office:automatic-styles><style:style style:name="hidden" style:family="drawing-page">
            <style:drawing-page-properties presentation:visibility="hidden"/></style:style></office:automatic-styles>
            <office:body><office:presentation><draw:page draw:name="First"/>
            <draw:page draw:name="Hidden" draw:style-name="hidden"/><draw:page/>
            </office:presentation></office:body></office:document>"#);
        for (source, format, last) in [(sheet, "FODS", "Last"), (slide, "FODP", "Slide 3")] {
            let doc = crate::preview_for_picker(source.as_bytes(), &mut || false).unwrap();
            assert_eq!(doc.format, format);
            assert!(!doc.truncated);
            assert!(doc.sections.iter().map(|s| (s.title.as_str(), s.source_ordinal()))
                .eq([("First", Some(1)), (last, Some(3))]));
        }
    }

    #[test]
    fn flat_picker_requires_matching_qualified_media_and_body() {
        for (root, mime, body) in [
            ("office:document-content", "text", "office:text"),
            ("office:document", "text", "office:spreadsheet"),
            ("office:document", "graphics", "office:presentation"),
            ("office:document", "formula", "office:text"),
            ("office:document", "text", "text:text"),
            ("document", "text", "office:text"),
        ] {
            let xml = format!(r#"<{root} {TEST_NAMESPACES} office:mimetype="application/vnd.oasis.opendocument.{mime}">
                <office:body><{body}/></office:body></{root}>"#);
            assert!(crate::preview_for_picker(xml.as_bytes(), &mut || false).is_err(), "{root}, {mime}, {body}");
        }
        let html = format!(r#"<office:document {TEST_NAMESPACES} office:mimetype="application/vnd.oasis.opendocument.text">
            <office:body><office:text><p xmlns="http://www.w3.org/1999/xhtml">Not ODF</p>
            </office:text></office:body></office:document>"#);
        assert!(crate::preview_for_picker(html.as_bytes(), &mut || false).is_err());
    }

    #[test]
    fn picker_skips_the_whole_qualified_binary_media_subtree_before_text_budget() {
        let payload = "A".repeat(TEXT + 128);
        let xml = format!(r#"<office:document {TEST_NAMESPACES} xmlns:payload="{OFFICE}" xmlns:other="urn:example:foreign"
            office:mimetype="application/vnd.oasis.opendocument.text"><office:body><office:text>
            <text:p>Before <draw:frame><draw:image><payload:binary-data>{payload}<text:p>Not authored prose</text:p>
            </payload:binary-data></draw:image></draw:frame>After <other:binary-data>kept</other:binary-data></text:p>
            </office:text></office:body></office:document>"#);
        let doc = crate::preview_for_picker(xml.as_bytes(), &mut || false).unwrap();
        let texts = doc.sections[0].blocks.iter().map(|block| block.text.as_str());
        assert!(texts.eq(["Before After kept"]));
        assert!(!doc.truncated);
    }

    #[test]
    fn picker_requires_xml_whitespace_outside_root_but_keeps_unicode_text_inside() {
        let xml = format!(r#"<office:document {TEST_NAMESPACES} office:mimetype="application/vnd.oasis.opendocument.text">
            <office:body><office:text><text:p>A B</text:p></office:text></office:body></office:document>"#);
        let legal = format!(" \t\r\n{xml}\n\r\t ");
        let doc = crate::preview_for_picker(legal.as_bytes(), &mut || false).unwrap();
        assert_eq!(doc.sections[0].blocks[0].text, "A\u{a0}B");
        for whitespace in ['\u{a0}', '\u{2003}'] {
            let invalid = format!("{xml}{whitespace}");
            let error = crate::preview_for_picker(invalid.as_bytes(), &mut || false).unwrap_err();
            assert_eq!((error.code, error.message), ("MALFORMED", "Text outside XML root"));
            let ordinary = crate::preview(invalid.as_bytes(), "", &mut || false).unwrap();
            assert_eq!(ordinary.sections[0].blocks[0].text, "A\u{a0}B");
        }
    }

    #[test]
    fn flat_drawing_keeps_unnamed_pages_and_uses_page_fallback() {
        let xml = format!(r#"<office:document {TEST_NAMESPACES} office:mimetype="application/vnd.oasis.opendocument.graphics">
            <office:body><office:drawing><draw:page/><draw:page draw:name=" "/>
            </office:drawing></office:body></office:document>"#);
        let doc = crate::preview_for_picker(xml.as_bytes(), &mut || false).unwrap();
        assert!(doc.sections.iter().map(|s| (s.kind, s.title.as_str(), s.source_ordinal()))
            .eq([("page", "Page 1", Some(1)), ("page", "Page 2", Some(2))]));
        assert!(doc.sections.iter().all(|s| s.blocks.is_empty()));
    }

    #[test]
    fn packaged_drawing_requires_graphics_media_not_just_a_drawing_body() {
        let disguised = visibility_package("text", "1.3",
            "<office:body><office:drawing><draw:page/></office:drawing></office:body>", "");
        assert_eq!(crate::preview_for_picker(&disguised, &mut || false).unwrap_err().code, "MALFORMED");
        let standard = crate::preview(&disguised, "", &mut || false).unwrap();
        assert_eq!(standard.format, "ODG");
        assert_eq!(standard.sections[0].kind, "slide");
    }

    #[test]
    fn packaged_picker_odf_omits_hidden_sections_before_budget_and_keeps_ordinals() {
        let ods = visibility_package("spreadsheet", "1.3", r#"<office:automatic-styles>
            <style:style style:name="auto-hide" style:family="table" style:parent-style-name="hide"/>
            </office:automatic-styles><office:body><office:spreadsheet>
            <table:table table:name="First" table:style-name=""><table:table-row><table:table-cell><text:p>First visible</text:p></table:table-cell></table:table-row></table:table>
            <table:table table:name="Secret" table:style-name="auto-hide"><table:table-row table:number-rows-repeated="20000">
            <table:table-cell><text:p>Hidden budget sentinel</text:p></table:table-cell></table:table-row></table:table>
            <table:table table:name="Last"><table:table-row><table:table-cell><text:p>Last visible</text:p></table:table-cell></table:table-row></table:table>
            </office:spreadsheet></office:body>"#, r#"<office:styles><style:style style:name="hide" style:family="table">
            <style:table-properties table:display="false"/></style:style></office:styles>"#);
        let odp = visibility_package("presentation", "1.4", r#"<office:automatic-styles>
            <style:style style:name="local-hide" style:family="drawing-page"><style:drawing-page-properties presentation:visibility="hidden"/></style:style>
            <style:style style:name="local-show" style:family="drawing-page"><style:drawing-page-properties presentation:visibility="visible"/></style:style>
            </office:automatic-styles><office:body><office:presentation>
            <draw:page draw:name="First"><draw:frame><draw:text-box><text:p>First visible</text:p></draw:text-box></draw:frame></draw:page>
            <draw:page draw:name="Local" draw:style-name="local-hide"><draw:frame><draw:text-box><text:p>Local hidden</text:p></draw:text-box></draw:frame></draw:page>
            <draw:page draw:name="Master" draw:master-page-name="Main"><draw:frame><draw:text-box><text:p>Master hidden</text:p></draw:text-box></draw:frame></draw:page>
            <draw:page draw:style-name="local-show" draw:master-page-name="Main"><draw:frame><draw:text-box><text:p>Last visible</text:p></draw:text-box></draw:frame></draw:page>
            </office:presentation></office:body>"#, r#"<office:styles><style:style style:name="shared-hide" style:family="drawing-page">
            <style:drawing-page-properties presentation:visibility="hidden"/></style:style></office:styles>
            <office:automatic-styles><style:page-layout style:name="pm"/><style:style style:name="master-style" style:family="drawing-page"
            style:parent-style-name="shared-hide"/></office:automatic-styles>
            <office:master-styles><style:master-page style:name="Main" style:page-layout-name="pm" draw:style-name="master-style"/></office:master-styles>"#);
        for (bytes, format, last, last_name) in [(&ods[..], "ODS", 3, "Last"), (&odp[..], "ODP", 4, "Slide 4")] {
            let picked = crate::preview_for_picker(bytes, &mut || false).unwrap();
            assert_eq!(picked.format, format);
            assert!(!picked.truncated);
            assert!(picked.sections.iter().map(|s| (s.source_ordinal(), s.title.as_str()))
                .eq([(Some(1), "First"), (Some(last), last_name)]));
            assert!(picked.sections[1].blocks.iter().any(|b| b.text == "Last visible"));
            let normal = crate::preview(bytes, "", &mut || false).unwrap();
            assert_eq!(normal.sections.len(), last);
            assert!(normal.sections.iter().all(|s| s.source_ordinal().is_none()));
            assert!(normal.sections[1].blocks.iter().any(|b| b.text.to_ascii_lowercase().contains("hidden")));
            if format == "ODS" { assert!(normal.truncated); }
            if format == "ODP" {
                assert!(normal.sections[2].blocks.iter().any(|b| b.text == "Master hidden"));
            }
        }
    }

    #[test]
    fn picker_odf_distinguishes_unknown_styles_from_malformed_visibility() {
        let ns = "urn:oasis:names:tc:opendocument:xmlns:";
        for (styles, reference, code) in [
            ("", "missing", "UNSUPPORTED"),
            ("", "bad:name", "MALFORMED"),
            (r#"<style:style style:name="wrong" style:family="table"><style:table-properties table:display="0"/></style:style>"#, "wrong", "MALFORMED"),
            (r#"<style:style style:name="a" style:family="table" style:parent-style-name="a"/>"#, "a", "MALFORMED"),
            (r#"<style:style style:name="a" style:family="table" style:parent-style-name="absent"/>"#, "a", "UNSUPPORTED"),
        ] {
            let source = format!(r#"<office:document xmlns:office="{ns}office:1.0" xmlns:style="{ns}style:1.0"
                xmlns:table="{ns}table:1.0"><office:styles>{styles}</office:styles><office:body>
                <office:spreadsheet><table:table table:style-name="{reference}"/></office:spreadsheet></office:body></office:document>"#);
            let error = parse_for_picker(source.as_bytes(), &mut Context::new(&mut || false), None).unwrap_err();
            assert_eq!(error.code, code);
        }
    }

    #[test]
    fn picker_rejects_mixed_body_types_instead_of_bypassing_visibility() {
        let bytes = visibility_package("text", "1.3", r#"<office:body><office:text><text:p>First</text:p></office:text>
            <office:presentation><draw:page><text:p>Not ODT prose</text:p></draw:page></office:presentation>
            </office:body>"#, "");
        let error = crate::preview_for_picker(&bytes, &mut || false).unwrap_err();
        assert_eq!(error.code, "MALFORMED");
        assert_eq!(error.message, "Multiple OpenDocument picker body types");
        assert_eq!(crate::preview(&bytes, "", &mut || false).unwrap().format, "ODT");
    }

    #[test]
    fn paragraph_xml_whitespace_collapses_across_spans_without_losing_explicit_controls() {
        let source = br#"<document><body><text>
            <p>  Alpha
                <span> beta </span>   gamma  </p>
            <p><s c="2"/>A<s/> <span>B</span><tab/>C<line-break/>D<s c="2"/></p>
            <p> &#160; <span>X</span> &#160; </p>
            <p><line-break/>A<line-break/><line-break/></p>
            <p>   </p>
        </text></body></document>"#;
        let doc = parse(source, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["Alpha beta gamma", "  A  B\tC\nD  ", "\u{a0} X \u{a0}", "\nA\n\n", ""]);
        assert!(!doc.truncated);
    }

    #[test]
    fn normalized_cells_and_footnotes_keep_independent_paragraph_state() {
        let source = br#"<document><body><spreadsheet><table><table-row><table-cell>
            <p>  Cell <span> one </span> </p><p><s c="2"/>Next<s/></p>
            </table-cell><table-cell><p> Body <note><note-citation> 1 </note-citation><note-body>
                <p> Alpha <span> beta </span> </p><p>Next<s c="2"/>note</p>
            </note-body></note> after </p></table-cell></table-row></table></spreadsheet></body></document>"#;
        let doc = parse(source, &mut Context::new(&mut || false)).unwrap();
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks[0].text, "Cell one\n  Next ");
        assert_eq!(blocks[1].text, "Body [1: Alpha beta\nNext  note] after");
        assert_eq!((blocks[0].row, blocks[0].column, blocks[1].column), (0, 0, 1));
        assert!(!doc.truncated);
    }

    #[test]
    fn prose_normalization_preserves_prefix_limits_and_checks_cancellation() {
        let prefix = "x".repeat(TEXT - 1);
        let source = format!("<document><body><text><p> {prefix}<span>😀</span>Z </p><p>Next</p></text></body></document>");
        let doc = parse(source.as_bytes(), &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks[0].text, prefix);
        assert_eq!(doc.sections[0].blocks[1].text, "N");
        assert!(doc.truncated);
        let mut polls = 0;
        let source = format!("<document><body><text><p>{}</p></text></body></document>", " ".repeat(8192));
        let error = parse(source.as_bytes(), &mut Context::new(&mut || {
            polls += 1;
            polls >= 2
        })).unwrap_err();
        assert_eq!(error.code, "CANCELLED");
    }

    #[test]
    fn inline_text_boxes_preserve_outer_and_inner_paragraphs() {
        let source = br#"<document><body><text><h outline-level="2">Before<frame><text-box>
            <p>Box first</p><p/><p>Box second</p>
        </text-box></frame>After</h><p>Last</p></text></body></document>"#;
        let doc = parse(source, &mut Context::new(&mut || false)).unwrap();
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0].text, "Before\nBox first\n\nBox second\nAfter");
        assert_eq!((blocks[0].kind, blocks[0].level), ("heading", 2));
        assert_eq!(blocks[1].text, "Last");
        assert!(!doc.truncated);
    }

    #[test]
    fn text_box_paragraph_nesting_is_scoped_and_keeps_spreadsheet_cells() {
        let source = br#"<document><body><spreadsheet><table><table-row><table-cell><p>Outer<frame><text-box><p>Box<frame><text-box><p>Nested</p></text-box></frame> tail</p></text-box></frame> end</p><p>Next paragraph</p></table-cell><table-cell><p>Next cell</p></table-cell></table-row></table></spreadsheet></body></document>"#;
        let doc = parse(source, &mut Context::new(&mut || false)).unwrap();
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks.len(), 2);
        assert_eq!((blocks[0].row, blocks[0].column), (0, 0));
        assert_eq!(blocks[0].text, "Outer\nBox\nNested\n tail\n end\nNext paragraph");
        assert_eq!((blocks[1].row, blocks[1].column, blocks[1].text.as_str()), (0, 1, "Next cell"));
        for content in [
            "<p>Outer<p>Invalid</p></p>",
            "<p>Outer<frame><text-box><p>Box<p>Invalid</p></p></text-box></frame></p>",
        ] {
            let source = format!("<document><body><text>{content}</text></body></document>");
            assert_eq!(parse(source.as_bytes(), &mut Context::new(&mut || false)).unwrap_err().code, "MALFORMED");
        }
        let slide = br#"<document><body><presentation><page><frame><text-box><p>First</p><p/><p>Last</p></text-box></frame></page></presentation></body></document>"#;
        let doc = parse(slide, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["First", "", "Last"]);
    }

    #[test]
    fn spreadsheet_cells_preserve_empty_paragraph_boundaries() {
        let xml = br#"<document><body><spreadsheet><table><table-row><table-cell><p/><p>value</p><p/><p/></table-cell><table-cell><p/><p/></table-cell><table-cell number-columns-repeated="2"/><table-cell><p>next</p></table-cell></table-row></table></spreadsheet></body></document>"#;
        let doc = parse(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(
            doc.sections[0].blocks.iter()
                .map(|b| (b.row, b.column, b.text.as_str())).collect::<Vec<_>>(),
            vec![(0, 0, "\nvalue\n\n"), (0, 1, "\n"), (0, 4, "next")]
        );
        assert!(!doc.truncated);
    }

    #[test]
    fn inline_footnotes_keep_body_and_note_text_without_nested_paragraph_failure() {
        let xml = br#"<document><body><text><p>Before<note><note-citation>1</note-citation><note-body><p>Footnote <span>detail</span></p><p>Second paragraph</p></note-body></note> after</p><p>Last</p></text></body></document>"#;
        let doc = parse(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(
            doc.sections[0].blocks[0].text,
            "Before [1: Footnote detail\nSecond paragraph] after"
        );
        assert_eq!(doc.sections[0].blocks[1].text, "Last");
    }

    #[test]
    fn footnotes_ignore_xml_indentation_and_keep_explicit_spacing() {
        let xml = br#"<document><body><text><p>Body<note>
            <note-citation>2</note-citation>
            <note-body><p>A<s c="2"/><span>B</span><tab/>C<line-break/>D</p></note-body>
        </note>.</p></text></body></document>"#;
        let doc = parse(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks[0].text, "Body [2: A  B\tC\nD].");
    }

    #[test]
    fn annotations_and_speaker_notes_do_not_replace_body_paragraphs() {
        let xml = br#"<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:presentation="urn:oasis:names:tc:opendocument:xmlns:presentation:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0"><office:body><office:presentation><draw:page draw:name="Slide"><text:p>Before<office:annotation><text:p>Private comment</text:p></office:annotation> after</text:p><presentation:notes><text:p>Speaker note</text:p></presentation:notes><text:p>Visible</text:p></draw:page></office:presentation></office:body></office:document-content>"#;
        let mut cancel = || false;
        let doc = parse(xml, &mut Context::new(&mut cancel)).unwrap();
        assert_eq!(doc.sections[0].blocks.len(), 2);
        assert_eq!(doc.sections[0].blocks[0].text, "Before after");
        assert_eq!(doc.sections[0].blocks[1].text, "Visible");
    }

    #[test]
    fn retained_row_text_has_one_scalar_safe_budget() {
        for limit in [0, 1, 2, 3, 4, 8, 16] {
            let mut remaining = limit;
            let mut truncated = false;
            let mut stored = Vec::new();
            for value in ["é", "😀abc", "last", ""] {
                if let Some(text) = retain_text(value, &mut remaining, &mut truncated) {
                    stored.push(text);
                }
                let bytes: usize = stored.iter().map(|text| text.len()).sum();
                assert_eq!(limit - remaining, bytes);
                assert!(bytes <= limit);
                assert!(stored
                    .iter()
                    .all(|text| std::str::from_utf8(text.as_bytes()).is_ok()));
            }
            assert_eq!(limit < 13, truncated);
        }
        let mut remaining = 3;
        let mut truncated = false;
        assert!(retain_text("😀", &mut remaining, &mut truncated).is_none());
        assert!(truncated);
        assert_eq!(remaining, 3);
        assert_eq!(
            retain_text("abc", &mut remaining, &mut truncated).as_deref(),
            Some("abc")
        );
        assert_eq!(remaining, 0);
        truncated = false;
        assert!(retain_text("later", &mut remaining, &mut truncated).is_none());
        assert!(truncated);
    }

    #[test]
    fn contiguous_cell_truncation_preserves_the_next_sparse_cell() {
        let retained = "a".repeat(TEXT - 1);
        let source = format!(
            "<document><body><spreadsheet><table><table-row><table-cell>\
             <p>{retained}<span>😀</span><span>Z</span></p><p>Q</p></table-cell>\
             <table-cell><p>B</p></table-cell></table-row></table></spreadsheet></body></document>"
        );
        let document = parse(source.as_bytes(), &mut Context::new(&mut || false)).unwrap();
        let blocks = &document.sections[0].blocks;
        assert_eq!(blocks.len(), 2);
        assert_eq!((blocks[0].row, blocks[0].column), (0, 0));
        assert_eq!(blocks[0].text, retained);
        assert_eq!(
            (blocks[1].row, blocks[1].column, blocks[1].text.as_str()),
            (0, 1, "B")
        );
        assert!(document.truncated);
    }

    #[test]
    fn sparse_repeated_rows_keep_coordinates_and_separate_values() {
        let source = br#"<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
            xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"><office:body><office:spreadsheet>
            <table:table><table:table-row table:number-rows-repeated="2">
            <table:table-cell table:number-columns-repeated="3"/>
            <table:table-cell table:number-columns-repeated="2"><text:p>first</text:p></table:table-cell>
            </table:table-row><table:table-row><table:table-cell><text:p>next</text:p></table:table-cell>
            </table:table-row></table:table></office:spreadsheet></office:body></office:document>"#;
        let document = parse(source, &mut Context::new(&mut || false)).unwrap();
        let blocks = &document.sections[0].blocks;
        assert_eq!(
            blocks
                .iter()
                .map(|b| (b.row, b.column, b.text.as_str()))
                .collect::<Vec<_>>(),
            vec![
                (0, 3, "first"),
                (0, 4, "first"),
                (1, 3, "first"),
                (1, 4, "first"),
                (2, 0, "next")
            ]
        );
        assert!(!document.truncated);
    }

    #[test]
    fn compact_repeated_cells_stop_emitting_at_preview_capacity() {
        let source = include_bytes!("../fixtures/repeated-cells.ods");
        let document = crate::preview(source, "repeated-cells.ods", &mut || false).unwrap();
        assert_eq!(document.format, "ODS");
        assert!(document.truncated);
        let blocks = &document.sections[0].blocks;
        assert_eq!(blocks.len(), 4096);
        assert_eq!(
            (blocks[0].row, blocks[0].column, blocks[0].text.as_str()),
            (0, 0, "Value")
        );
        let last = blocks.last().unwrap();
        assert_eq!(
            (last.row, last.column, last.text.as_str()),
            (0, 4095, "Value")
        );
        // The remaining XML is still parsed after the synthetic repetitions stop.
        assert_eq!(document.sections.len(), 2);
        assert_eq!(document.sections[1].title, "After preview capacity");
        assert!(document.sections[1].blocks.is_empty());
    }

    #[test]
    fn tracked_change_history_does_not_enter_current_body() {
        let source = br#"<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
        xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
      <office:body><office:text>
        <text:tracked-changes>
          <text:changed-region text:id="del-1"><text:deletion>
            <office:change-info><text:p>Remove stale wording.</text:p></office:change-info>
            <text:p>Old wording.</text:p>
          </text:deletion></text:changed-region>
          <text:changed-region text:id="ins-1"><text:insertion>
            <office:change-info><text:p>Add new wording.</text:p></office:change-info>
          </text:insertion></text:changed-region>
        </text:tracked-changes>
        <text:p>Before.</text:p>
        <text:p>Current <text:change text:change-id="del-1"/>replacement.</text:p>
        <text:p><text:change-start text:change-id="ins-1"/>Added text.<text:change-end text:change-id="ins-1"/></text:p>
        <text:p>After.</text:p>
      </office:text></office:body></office:document>"#;
        let doc = parse(source, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["Before.", "Current replacement.", "Added text.", "After."]);
        assert!(!doc.truncated);
    }
    fn saved_visibility_document(body: &str, mode: &str) -> Document {
        let source = format!(r#"<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:t="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:foreign="urn:foreign"
            xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0"
            xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"><office:body>
            <office:{mode}>{body}</office:{mode}></office:body></office:document>"#);
        parse(source.as_bytes(), &mut Context::new(&mut || false)).unwrap()
    }

    #[test]
    fn saved_hidden_text_keeps_visible_values_and_namespace_ownership() {
        for hidden in ["true", "1"] {
            let doc = saved_visibility_document(&format!(r#"<t:p>A<t:hidden-text t:condition="never executed"
                t:is-hidden="{hidden}" t:string-value="secret">secret</t:hidden-text>B</t:p>"#), "text");
            assert_eq!(doc.sections[0].blocks[0].text, "AB");
            assert!(!doc.truncated);
        }
        for saved in [r#"t:is-hidden="false""#, r#"t:is-hidden="0""#, ""] {
            let doc = saved_visibility_document(&format!(r#"<t:p>A<t:hidden-text t:condition="never executed"
                {saved} t:string-value="  Visible  ">stale</t:hidden-text>B</t:p>
                <t:p><t:hidden-text {saved}>Fallback</t:hidden-text></t:p>"#), "text");
            assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
                ["A  Visible  B", "Fallback"]);
        }
        let doc = saved_visibility_document(r#"<t:p>A
            <foreign:hidden-text t:is-hidden="true">B</foreign:hidden-text>
            <t:hidden-text foreign:is-hidden="true">C</t:hidden-text>
            <t:hidden-text is-hidden="true">D</t:hidden-text>
            <t:span xmlns:t="urn:foreign"><t:hidden-text t:is-hidden="true">E</t:hidden-text></t:span>
            <t:span xmlns:t="urn:foreign"/>
            <t:hidden-text t:is-hidden="true">discard</t:hidden-text>F
            <x:hidden-text xmlns:x="urn:oasis:names:tc:opendocument:xmlns:text:1.0" x:is-hidden="true"/>
            <t:hidden-text t:is-hidden="true">discard</t:hidden-text>G</t:p>"#, "text");
        assert_eq!(doc.sections[0].blocks[0].text, "A B C D E F G");
        let doc = saved_visibility_document(r#"<t:p>A<x:hidden-text
            xmlns:x="urn:oasis:names:tc:opendocument:xmlns:text:1.&#48;" x:is-hidden="true">secret</x:hidden-text>B</t:p>"#, "text");
        assert_eq!(doc.sections[0].blocks[0].text, "AB");
    }

    #[test]
    fn saved_hidden_paragraphs_keep_cells_notes_and_neighbor_boundaries() {
        let doc = saved_visibility_document(r#"<t:p>Before</t:p>
            <t:p>Hidden<t:hidden-paragraph t:condition="never executed" t:is-hidden="true"/></t:p>
            <t:h t:outline-level="2">Heading<t:hidden-paragraph t:condition="x" t:is-hidden="true"/>
                <t:hidden-paragraph t:condition="y" t:is-hidden="false"/></t:h>
            <t:p>After<draw:frame><draw:text-box><t:p>Box hidden<t:hidden-paragraph t:condition="x" t:is-hidden="1"/></t:p>
                </draw:text-box></draw:frame>tail</t:p>
            <t:p>Body <t:note><t:note-citation>1</t:note-citation><t:note-body>
                <t:p>Hidden note<t:hidden-paragraph t:condition="x" t:is-hidden="true"/></t:p>
                <t:p>Visible <t:hidden-text t:is-hidden="false" t:string-value="note">stale</t:hidden-text></t:p>
            </t:note-body></t:note> after</t:p>"#, "text");
        assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["Before", "Heading", "Aftertail", "Body [1: Visible note] after"]);
        assert_eq!((doc.sections[0].blocks[1].kind, doc.sections[0].blocks[1].level), ("heading", 2));
        assert!(!doc.truncated);
        let doc = saved_visibility_document(r#"<table:table><table:table-row>
            <table:table-cell office:string-value="Hidden"><t:p>Hidden<t:hidden-paragraph t:condition="x" t:is-hidden="true"/></t:p></table:table-cell>
            <table:table-cell><t:p>A</t:p><t:p>hidden<t:hidden-paragraph t:condition="x" t:is-hidden="true"/></t:p><t:p>B</t:p></table:table-cell>
            <table:table-cell office:string-value="Hidden"><t:p><t:hidden-text t:is-hidden="true">Hidden</t:hidden-text></t:p></table:table-cell>
            <table:table-cell office:string-value="Scalar"/>
            </table:table-row></table:table>"#, "spreadsheet");
        assert_eq!(doc.sections[0].blocks.iter().map(|b| (b.column, b.text.as_str())).collect::<Vec<_>>(),
            [(1, "A\nB"), (3, "Scalar")]);
        assert!(!doc.truncated);
    }

    #[test]
    fn discarded_hidden_paragraph_restores_text_budget_and_keeps_cancellation() {
        let body = format!(r#"<t:p>{}<t:hidden-paragraph t:condition="x" t:is-hidden="true"/></t:p>
            <t:p>Visible</t:p>"#, "x".repeat(TEXT + 16));
        let doc = saved_visibility_document(&body, "text");
        assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(), ["Visible"]);
        assert!(!doc.truncated, "discarded paragraph must not exhaust the following visible buffer");
        let xml = format!(r#"<document xmlns:t="{TEXT_NS}"><body><text><t:p>
            <t:hidden-text t:is-hidden="true">{}</t:hidden-text></t:p></text></body></document>"#,
            "<t:span>hidden</t:span>".repeat(100));
        let mut polls = 0;
        let failure = parse(xml.as_bytes(), &mut Context::new(&mut || { polls += 1; polls > 3 })).unwrap_err();
        assert_eq!(failure.code, "CANCELLED");
    }

}
