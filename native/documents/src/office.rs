use crate::{append, bad, limit, unsupported, Context, Document, Result, TextBuffer, VisibilityScope, TEXT};
use crate::{
    package::Package,
    xml::{self, attr, Token, Xml},
};
use std::collections::{BTreeMap, BTreeSet};

pub(crate) fn path(base: &str, target: &str) -> Result<String> {
    if target.len() > 1024 || target.contains(['\\', ':', '?', '#']) {
        return Err(unsupported("Unsupported document relationship target"));
    }
    let mut decoded = Vec::new();
    let mut i = 0;
    let bytes = target.as_bytes();
    while i < bytes.len() {
        if bytes[i] == b'%' {
            let h = std::str::from_utf8(
                bytes
                    .get(i + 1..i + 3)
                    .ok_or_else(|| bad("Invalid relationship escape"))?,
            )
            .map_err(|_| bad("Invalid relationship escape"))?;
            decoded
                .push(u8::from_str_radix(h, 16).map_err(|_| bad("Invalid relationship escape"))?);
            i += 3;
        } else {
            decoded.push(bytes[i]);
            i += 1;
        }
    }
    let target = std::str::from_utf8(&decoded).map_err(|_| bad("Invalid relationship Unicode"))?;
    if target.contains(['\\', ':', '?', '#']) || target.chars().any(|c| c < ' ' || c == '\u{7f}') {
        return Err(bad("Unsafe relationship target"));
    }
    let mut parts: Vec<&str> = if target.starts_with('/') {
        vec![]
    } else {
        base.rsplit_once('/')
            .map(|(p, _)| p.split('/').collect())
            .unwrap_or_default()
    };
    for part in target.split('/') {
        match part {
            "" | "." => {}
            ".." => {
                if parts.pop().is_none() {
                    return Err(bad("Relationship escapes package"));
                }
            }
            p => parts.push(p),
        }
    }
    if parts.is_empty() {
        return Err(bad("Empty relationship target"));
    }
    Ok(parts.join("/"))
}
fn rels(package: &mut Package, base: &str, cx: &mut Context) -> Result<BTreeMap<String, String>> {
    rels_with_type(package, base, None, None, cx)
}

const SLIDE_REL: [&str; 2] = [
    "http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide",
    "http://purl.oclc.org/ooxml/officeDocument/relationships/slide",
];
const WORKSHEET_REL: [&str; 2] = [
    "http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet",
    "http://purl.oclc.org/ooxml/officeDocument/relationships/worksheet",
];
const CHARTSHEET_REL: [&str; 2] = [
    "http://schemas.openxmlformats.org/officeDocument/2006/relationships/chartsheet",
    "http://purl.oclc.org/ooxml/officeDocument/relationships/chartsheet",
];
const SST_REL: [&str; 2] = [
    "http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings",
    "http://purl.oclc.org/ooxml/officeDocument/relationships/sharedStrings",
];

#[derive(Default)]
struct WorkbookParts {
    charts: BTreeMap<String, String>,
    pick_sst: bool,
    sst: Option<(String, &'static str)>, // resolved member and its SpreadsheetML family
}

const OPC_RELATIONSHIPS: &str = "http://schemas.openxmlformats.org/package/2006/relationships";
const MC: &str = "http://schemas.openxmlformats.org/markup-compatibility/2006";

// Small internal URI subset for the implicit shared-string relationship only.
fn sst_target(base: &str, a: &[(String, String)], id: &str) -> Result<String> {
    if !xml::xml_ncname(id) { return Err(bad("Invalid shared strings relationship ID")); }
    if !a.iter().all(|(k, _)| matches!(k.as_str(), "Id" | "Type" | "Target" | "TargetMode")
        || sheet_namespace_declaration(k))
        || !matches!(unqualified_attr(a, "TargetMode"), None | Some("Internal")) {
        return Err(unsupported("Unsupported shared strings relationship"));
    }
    let target = unqualified_attr(a, "Target").ok_or_else(|| bad("Missing relationship target"))?;
    // path() normally decodes escapes and collapses empty/final dot segments.
    // Do not reinterpret a different member, an authority or a directory as the table.
    if target.is_empty() || target.contains("//") || matches!(target.rsplit('/').next(), Some("" | "." | ".."))
        || !target.bytes().all(|c| c.is_ascii_alphanumeric() || b"-._~/".contains(&c)) {
        return Err(unsupported("Unsupported shared strings target"));
    }
    path(base, target)
}

fn rels_with_type(
    package: &mut Package,
    base: &str,
    expected: Option<[&str; 2]>,
    parts: Option<&mut WorkbookParts>,
    cx: &mut Context,
) -> Result<BTreeMap<String, String>> {
    let (directory, file) = base
        .rsplit_once('/')
        .ok_or_else(|| bad("Invalid package base"))?;
    let bytes = package.read(&format!("{directory}/_rels/{file}.rels"), cx)?;
    relationship_xml(&bytes, base, expected, parts, cx)
}

fn relationship_xml(
    bytes: &[u8],
    base: &str,
    expected: Option<[&str; 2]>,
    mut parts: Option<&mut WorkbookParts>,
    cx: &mut Context,
) -> Result<BTreeMap<String, String>> {
    let text = xml::source(bytes)?;
    let picker = expected.is_some();
    let mut xml = if picker { Xml::namespaced(&text) } else { Xml::new(&text) };
    let mut result = BTreeMap::new();
    let mut seen = BTreeSet::new();
    let mut count = 0;
    let mut root = false;
    let mut sst_root = false;
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                if !root {
                    if n != "Relationships" || (picker && !xml.element_in(OPC_RELATIONSHIPS)) {
                        return Err(bad("Invalid relationship XML root"));
                    }
                    sst_root = parts.as_ref().is_some_and(|p| p.pick_sst)
                        && sheet_element(&xml, OPC_RELATIONSHIPS, "Relationships")
                        && !a.iter().any(|(k, _)| k == "xml:base");
                    root = true;
                }
                if n == "Relationship" {
                    if picker && (xml.depth() != 2 || !xml.element_in(OPC_RELATIONSHIPS)) {
                        continue;
                    }
                    if count == 4096 {
                        return Err(limit("Too many document relationships"));
                    }
                    count += 1;
                    let get = |key| if picker { unqualified_attr(&a, key) } else { attr(&a, key) };
                    let id = get("Id").ok_or_else(|| bad("Missing relationship ID"))?;
                    if id.len() > 128 {
                        return Err(limit("Relationship ID is too long"));
                    }
                    let mut chart = false;
                    if let Some(types) = expected {
                        if !seen.insert(id.to_owned()) {
                            return Err(bad("Duplicate relationship ID"));
                        }
                        let Some(ty) = get("Type") else { continue };
                        if let Some(parts) = parts.as_deref_mut().filter(|p| p.pick_sst) {
                            if let Some(i) = SST_REL.iter().position(|&v| v == ty) {
                                if parts.sst.is_some() { return Err(bad("Ambiguous shared strings relationship")); }
                                if !sst_root || !sheet_element(&xml, OPC_RELATIONSHIPS, "Relationship") {
                                    return Err(unsupported("Unsupported shared strings relationship scope"));
                                }
                                parts.sst = Some((sst_target(base, &a, id)?, SPREADSHEETML[i]));
                                continue;
                            }
                        }
                        chart = parts.is_some() && CHARTSHEET_REL.contains(&ty);
                        if !chart && !types.contains(&ty) {
                            continue;
                        }
                    }
                    let target = get("Target").ok_or_else(|| bad("Missing relationship target"))?;
                    let value = if get("TargetMode") == Some("External") {
                        String::new()
                    } else {
                        path(base, target)?
                    };
                    let entries = parts.as_deref_mut().filter(|_| chart).map(|p| &mut p.charts).unwrap_or(&mut result);
                    if entries.insert(id.into(), value).is_some() {
                        return Err(bad("Duplicate relationship ID"));
                    }
                }
            }
            Token::Done => break,
            _ => {}
        }
    }
    Ok(result)
}
fn resolve<'a>(rels: &'a BTreeMap<String, String>, id: &str) -> Result<&'a str> {
    let p = rels
        .get(id)
        .ok_or_else(|| bad("Unresolved document relationship"))?;
    if p.is_empty() {
        return Err(unsupported("External document parts are unsupported"));
    }
    Ok(p)
}

const WORDPROCESSINGML: [&str; 2] = [
    "http://schemas.openxmlformats.org/wordprocessingml/2006/main",
    "http://purl.oclc.org/ooxml/wordprocessingml/main",
];

// Token names are the suffix after the last colon. For new run characters,
// require an actual QName (XML 1.0 Name productions [4,4a], without ':').
fn word_character_qname(raw: &str, local: &str) -> bool {
    fn initial(c: char) -> bool {
        matches!(c, 'A'..='Z' | 'a'..='z' | '_' | '\u{c0}'..='\u{d6}' | '\u{d8}'..='\u{f6}'
            | '\u{f8}'..='\u{2ff}' | '\u{370}'..='\u{37d}' | '\u{37f}'..='\u{1fff}'
            | '\u{200c}'..='\u{200d}' | '\u{2070}'..='\u{218f}' | '\u{2c00}'..='\u{2fef}'
            | '\u{3001}'..='\u{d7ff}' | '\u{f900}'..='\u{fdcf}' | '\u{fdf0}'..='\u{fffd}'
            | '\u{10000}'..='\u{effff}')
    }
    let Some((prefix, name)) = raw.split_once(':') else { return raw == local };
    let mut chars = prefix.chars();
    name == local && chars.next().is_some_and(initial) && chars.all(|c| initial(c)
        || matches!(c, '-' | '.' | '0'..='9' | '\u{b7}' | '\u{300}'..='\u{36f}' | '\u{203f}'..='\u{2040}'))
}

pub fn word(package: &mut Package, picker: bool, cx: &mut Context) -> Result<Document> {
    let bytes = package.read("word/document.xml", cx)?;
    word_xml_with_outline(&bytes, picker, cx)
}

#[cfg(test)]
fn word_xml(bytes: &[u8], cx: &mut Context) -> Result<Document> {
    word_xml_with_outline(bytes, false, cx)
}

// A direct paragraph property, not style inheritance. No style or second part is read.
#[derive(Default)]
struct BodyOutline {
    body: bool, paragraph: bool, first_child_seen: bool, properties: bool, leaf: bool,
    level: Option<u8>, // None: not declared; Some(0): unusable/ambiguous
}

impl BodyOutline {
    fn declared_level(xml: &Xml<'_>, ns: &str, attrs: &[(String, String)]) -> u8 {
        let mut level = 0;
        for (key, value) in attrs {
            if key == "xmlns" || key.strip_prefix("xmlns:").is_some_and(xml::xml_ncname) { continue; }
            if level != 0 || !word_character_qname(key, "val") || xml.attribute_namespace(key) != Some(ns) {
                return 0;
            }
            let [digit @ b'0'..=b'5'] = value.as_bytes() else { return 0 };
            level = *digit - b'0' + 1;
        }
        level
    }

    fn observe(&mut self, xml: &Xml<'_>, ns: &str, token: &Token) {
        let d = xml.depth();
        if self.leaf {
            match token {
                Token::Start(_, _) => self.level = Some(0), // outlineLvl has no children
                Token::Text(t) if !t.is_empty() => self.level = Some(0),
                Token::End(_) if d == 4 => self.leaf = false,
                _ => {}
            }
        }
        let Token::Start(n, attrs) = token else { return };
        let is = |name: &str| n == name && word_character_qname(xml.start_qname(), name) && xml.element_in(ns);
        match d {
            2 => self.body = is("body"),
            3 => {
                self.paragraph = self.body && is("p");
                self.first_child_seen = false;
                self.properties = false;
                self.level = None;
            }
            4 if self.paragraph => {
                self.properties = is("pPr");
                if self.properties && self.first_child_seen { self.level = Some(0); }
                self.first_child_seen = true;
            }
            5 if self.properties && is("outlineLvl") => {
                self.level = Some(if self.level.is_none() { Self::declared_level(xml, ns, attrs) } else { 0 });
                self.leaf = true;
            }
            _ => {}
        }
    }
}

fn word_xml_with_outline(bytes: &[u8], picker: bool, cx: &mut Context) -> Result<Document> {
    let text = xml::source(bytes)?;
    let mut xml = Xml::namespaced(&text);
    let mut doc = Document::new("DOCX");
    let section = doc.section("Document", "document");
    let mut p = TextBuffer::default();
    #[derive(Default)]
    struct Cell {
        text: TextBuffer,
        blocks: bool,
    }
    impl Cell {
        fn append(&mut self, text: &TextBuffer, truncated: &mut bool) {
            if self.blocks { append(&mut self.text, "\n", truncated); }
            self.text.append_buffer(text, truncated);
            self.blocks = true;
        }
    }
    struct Table {
        row: i32,
        column: i32,
        cell: Option<Cell>,
        text: TextBuffer,
        paragraph: Option<(TextBuffer, i32, usize)>,
    }
    // XML depth bounds this stack. Nested structure is flattened only in the
    // text export; the original package still reaches WordCraft unchanged.
    let mut tables: Vec<Table> = Vec::new();
    let (mut capture, mut in_p, mut root) = (false, false, false);
    let mut level = 0;
    let (mut paragraph_depth, mut textbox_depth) = (0, 0);
    struct Alternative {
        depth: usize,
        chosen: bool,
        word_transparent: bool,
        selected_depth: Option<usize>,
    }
    // Existing first-branch selection remains unchanged. Only genuine, direct
    // selected MC wrapper pairs can be transparent to the new run controls.
    fn run_parent(depth: usize, run_depth: usize, alternatives: &[Alternative]) -> bool {
        let mut parent = depth - 1;
        for alt in alternatives.iter().rev() {
            if parent == run_depth || alt.selected_depth != Some(parent) { break; }
            parent = alt.depth - 1;
        }
        parent == run_depth
    }
    let mut alternatives: Vec<Alternative> = Vec::new();
    let mut skipped = 0;
    // Only direct run formatting is handled here; inherited styles remain outside this extractor.
    struct Run {
        depth: usize,
        hidden: bool,
        word_characters: bool,
    }
    let mut runs: Vec<Run> = Vec::new();
    let mut word_paragraphs = Vec::new();
    let mut word_root = None;
    let mut run_properties = None;
    let mut outline = BodyOutline::default();
    loop {
        let token = xml.next(cx)?;
        if picker {
            if let Some(ns) = word_root { outline.observe(&xml, ns, &token); }
        }
        match token {
            Token::Start(n, a) => {
                if skipped > 0 {
                    skipped += 1;
                    continue;
                }
                let word_ns = if matches!(n.as_str(), "r" | "rPr" | "vanish" | "del" | "moveFrom") {
                    WORDPROCESSINGML.into_iter().find(|ns| xml.element_in(ns))
                } else { None };
                if let Some(namespace) = word_ns {
                    // Current semantic text excludes whole deleted and moved-from subtrees.
                    if root && matches!(n.as_str(), "del" | "moveFrom") {
                        skipped = 1;
                        continue;
                    }
                    if n == "r" {
                        runs.push(Run {
                            depth: xml.depth(),
                            hidden: false,
                            word_characters: word_root == Some(namespace)
                                && word_character_qname(xml.start_qname(), "r"),
                        });
                    }
                    if n == "rPr" && runs.last().is_some_and(|run| run.depth + 1 == xml.depth()) {
                        run_properties = Some(xml.depth());
                    }
                    if n == "vanish" && run_properties == Some(xml.depth() - 1) {
                        if let Some(run) = runs.last_mut() {
                            run.hidden = matches!(xml.attr_in(&a, namespace, "val").unwrap_or("true"),
                                "true" | "1" | "on");
                        }
                    }
                }
                if n == "AlternateContent" {
                    alternatives.push(Alternative {
                        depth: xml.depth(),
                        chosen: false,
                        word_transparent: xml.element_in(MC)
                            && word_character_qname(xml.start_qname(), &n),
                        selected_depth: None,
                    });
                }
                if matches!(n.as_str(), "Choice" | "Fallback") {
                    if let Some(alt) = alternatives.last_mut() {
                        if alt.chosen {
                            skipped = 1;
                            continue;
                        }
                        alt.chosen = true;
                        if alt.word_transparent && alt.depth + 1 == xml.depth()
                            && xml.element_in(MC) && word_character_qname(xml.start_qname(), &n) {
                            alt.selected_depth = Some(xml.depth());
                        }
                    }
                }
                if !root {
                    if n != "document" {
                        return Err(bad("Invalid Word document root"));
                    }
                    root = true;
                    word_root = WORDPROCESSINGML.into_iter().find(|ns| xml.element_in(ns)
                        && word_character_qname(xml.start_qname(), "document"));
                }
                match n.as_str() {
                    "tbl" => {
                        if let Some(parent) = tables.last() {
                            if parent.cell.is_none() { return Err(bad("Word table has no containing cell")); }
                            doc.warn("Text and JSON flatten nested Word tables within their containing cells.");
                        }
                        let paragraph = if in_p {
                            if textbox_depth == 0 { return Err(bad("Word table inside a paragraph")); }
                            doc.warn("Text and JSON flatten Word text-box tables within their containing paragraph.");
                            in_p = false;
                            Some((std::mem::take(&mut p), level, std::mem::take(&mut paragraph_depth)))
                        } else { None };
                        tables.push(Table { row: -1, column: -1, cell: None, text: TextBuffer::default(), paragraph });
                    }
                    "tr" => {
                        let nested = tables.len() > 1;
                        let table = tables.last_mut().ok_or_else(|| bad("Word row has no table"))?;
                        table.row += 1;
                        table.column = -1;
                        if (nested || table.paragraph.is_some()) && table.row > 0 {
                            append(&mut table.text, "\n", &mut doc.truncated);
                        }
                    }
                    "tc" => {
                        let table = tables.last_mut().ok_or_else(|| bad("Word cell has no table"))?;
                        if table.cell.is_some() { return Err(bad("Unclosed Word cell")); }
                        table.column += 1;
                        table.cell = Some(Cell::default());
                    }
                    "txbxContent" => {
                        // The existing flattener gives the owner and this box one body;
                        // its outline cannot label text from another paragraph or table.
                        if in_p { outline.level = Some(0); }
                        textbox_depth += 1;
                    }
                    "p" => {
                        if in_p && textbox_depth == 0 {
                            return Err(bad("Nested Word paragraphs"));
                        }
                        if in_p {
                            if !p.is_empty() && !p.ends_with('\n') {
                                append(&mut p, "\n", &mut doc.truncated);
                            }
                        } else {
                            p.clear();
                            level = 0;
                        }
                        in_p = true;
                        paragraph_depth += 1;
                        if let Some(namespace) = word_root {
                            // Preserve the existing permissive text path. Only
                            // the new character controls need this proof.
                            let qualified = xml.element_in(namespace)
                                && word_character_qname(xml.start_qname(), "p");
                            word_paragraphs.push((xml.depth(), qualified));
                        }
                    }
                    "pStyle" if in_p && paragraph_depth == 1 => {
                        if let Some(v) = attr(&a, "val") {
                            let v = v.to_ascii_lowercase();
                            if let Some(v) = v.strip_prefix("heading") {
                                level = v.parse::<i32>().unwrap_or(0).clamp(0, 6);
                            }
                        }
                    }
                    "t" if in_p => capture = !runs.iter().any(|run| run.hidden),
                    "tab" if in_p && !runs.iter().any(|run| run.hidden) => append(&mut p, "\t", &mut doc.truncated),
                    "br" | "cr" if in_p && !runs.iter().any(|run| run.hidden) => append(&mut p, "\n", &mut doc.truncated),
                    "noBreakHyphen" | "softHyphen" if in_p && !capture
                        && word_paragraphs.last().is_some_and(|&(_, qualified)| qualified)
                        && runs.last().is_some_and(|run| run.word_characters
                            && run_parent(xml.depth(), run.depth, &alternatives))
                        && word_root.is_some_and(|ns| xml.element_in(ns))
                        && word_character_qname(xml.start_qname(), &n)
                        && !runs.iter().any(|run| run.hidden) =>
                    {
                        // Unicode text equivalents of the two Word layout controls.
                        let text = if n == "noBreakHyphen" { "\u{2011}" } else { "\u{ad}" };
                        append(&mut p, text, &mut doc.truncated);
                    }
                    _ => {}
                }
            }
            Token::Text(_) if skipped > 0 => {}
            Token::End(_) if skipped > 0 => skipped -= 1,
            Token::Text(t) if capture => append(&mut p, &t, &mut doc.truncated),
            Token::End(n) => {
                if run_properties == Some(xml.depth() + 1) { run_properties = None; }
                if runs.last().is_some_and(|run| run.depth == xml.depth() + 1) {
                    runs.pop();
                }
                if word_paragraphs.last().is_some_and(|&(depth, _)| depth == xml.depth() + 1) {
                    word_paragraphs.pop();
                }
                if let Some(alt) = alternatives.last_mut() {
                    if alt.selected_depth == Some(xml.depth() + 1) { alt.selected_depth = None; }
                }
                match n.as_str() {
                "AlternateContent" => {
                    alternatives.pop();
                }
                "t" => capture = false,
                "txbxContent" => textbox_depth -= 1,
                "p" if paragraph_depth > 1 => {
                    paragraph_depth -= 1;
                    if !p.ends_with('\n') {
                        append(&mut p, "\n", &mut doc.truncated);
                    }
                }
                "p" => {
                    paragraph_depth = 0;
                    in_p = false;
                    if let Some(cell) = tables.last_mut().and_then(|table| table.cell.as_mut()) {
                        cell.append(&p, &mut doc.truncated);
                    } else {
                        // Never override an existing HeadingN. Only the owning direct
                        // body's paragraph can use its property, not flattened descendants.
                        let level = if level == 0 && outline.paragraph && xml.depth() == 2 {
                            i32::from(outline.level.unwrap_or(0))
                        } else { level };
                        doc.push(
                            section,
                            if level > 0 { "heading" } else { "paragraph" },
                            &p,
                            -1,
                            -1,
                            level,
                        );
                    }
                }
                "tc" => {
                    let nested = tables.len() > 1;
                    let table = tables.last_mut().ok_or_else(|| bad("Word cell has no table"))?;
                    let cell = table.cell.take().ok_or_else(|| bad("Unopened Word cell"))?;
                    if nested || table.paragraph.is_some() {
                        if table.column > 0 { append(&mut table.text, "\t", &mut doc.truncated); }
                        table.text.append_buffer(&cell.text, &mut doc.truncated);
                    } else {
                        doc.push(section, "cell", &cell.text, table.row.max(0), table.column.max(0), 0);
                    }
                }
                "tbl" => {
                    let table = tables.pop().ok_or_else(|| bad("Unopened Word table"))?;
                    if let Some((saved, saved_level, saved_depth)) = table.paragraph {
                        p = saved; level = saved_level; paragraph_depth = saved_depth; in_p = true;
                        if !p.is_empty() && !p.ends_with('\n') { append(&mut p, "\n", &mut doc.truncated); }
                        p.append_buffer(&table.text, &mut doc.truncated);
                        if !p.ends_with('\n') { append(&mut p, "\n", &mut doc.truncated); }
                    } else if let Some(parent) = tables.last_mut() {
                        parent.cell.as_mut().ok_or_else(|| bad("Word table has no containing cell"))?
                            .append(&table.text, &mut doc.truncated);
                    }
                }
                _ => {}
                }
            },
            Token::Done => break,
            _ => {}
        }
    }
    Ok(doc)
}

const PRESENTATIONML: [&str; 2] = [
    "http://schemas.openxmlformats.org/presentationml/2006/main",
    "http://purl.oclc.org/ooxml/presentationml/main",
];
const SPREADSHEETML: [&str; 2] = [
    "http://schemas.openxmlformats.org/spreadsheetml/2006/main",
    "http://purl.oclc.org/ooxml/spreadsheetml/main",
];

fn picker_namespace(xml: &Xml<'_>, supported: [&'static str; 2]) -> Result<&'static str> {
    supported.into_iter().find(|ns| xml.element_in(ns))
        .ok_or_else(|| bad("Unrecognized OOXML metadata namespace"))
}

fn rel_id<'a>(xml: &Xml<'_>, attrs: &'a [(String, String)], namespace: Option<&str>) -> Option<&'a str> {
    if let Some(ns) = namespace {
        let rels = if ns == PRESENTATIONML[1] || ns == SPREADSHEETML[1] {
            "http://purl.oclc.org/ooxml/officeDocument/relationships"
        } else {
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        };
        xml.attr_in(attrs, rels, "id")
    } else {
        attrs.iter().find(|(key, _)| key.ends_with(":id")).map(|(_, value)| value.as_str())
    }
}

fn unqualified_attr<'a>(attrs: &'a [(String, String)], name: &str) -> Option<&'a str> {
    attrs.iter().find_map(|(key, value)| {
        (key == name).then_some(value.as_str())
    })
}

fn visibility_attr<'a>(attrs: &'a [(String, String)], name: &str) -> Option<&'a str> {
    // A foreign namespaced attribute must not override a real flag.
    unqualified_attr(attrs, name).map(str::trim_ascii)
}

fn check_alternate_list(
    xml: &Xml<'_>,
    name: &str,
    attrs: &[(String, String)],
    ns: &str,
    list_and_item: [&str; 2],
    in_list: bool,
    alternate_scope: &mut Option<(usize, bool)>,
) -> Result<()> {
    let depth = xml.depth();
    if alternate_scope.is_some_and(|(start, _)| depth <= start) {
        *alternate_scope = None;
    }
    let alternate = name == "AlternateContent" && xml.element_in(MC);
    if alternate && (depth == 2 || (in_list && depth == 3)) {
        *alternate_scope = Some((depth, false));
    }
    let mut in_branch_payload = false;
    if let Some((start, in_branch)) = alternate_scope {
        if depth == *start + 1 {
            *in_branch = matches!(name, "Choice" | "Fallback") && xml.element_in(MC);
        }
        in_branch_payload = *in_branch && depth <= *start + 2;
        // Examine only potential insertions from a compatibility branch, not
        // list-shaped tags nested inside its opaque extension metadata.
        if *in_branch && depth == *start + 2
            && (alternate || (list_and_item.contains(&name) && xml.element_in(ns)))
        {
            return Err(unsupported("Text preview cannot verify visibility or order with alternate sheet or slide lists"));
        }
    }
    if (depth <= 2 || (in_list && depth == 3) || in_branch_payload)
        && xml.attr_in(attrs, MC, "ProcessContent").is_some()
    {
        return Err(unsupported("Text preview cannot verify sheet or slide order with markup compatibility wrappers"));
    }
    Ok(())
}

fn slide_text(
    bytes: &[u8],
    doc: &mut Document,
    source_number: u16,
    omit_hidden: bool,
    cx: &mut Context,
) -> Result<()> {
    let text = xml::source(bytes)?;
    let mut xml = if omit_hidden { Xml::namespaced(&text) } else { Xml::new(&text) };
    let mut p = TextBuffer::default();
    let (mut capture, mut in_p, mut root) = (false, false, false);
    let mut section = None;
    loop {
        match xml.next(cx)? {
            Token::Start(n, attrs) => {
                if !root {
                    if n != "sld" {
                        return Err(bad("Invalid slide XML root"));
                    }
                    if omit_hidden {
                        picker_namespace(&xml, PRESENTATIONML)?;
                        match visibility_attr(&attrs, "show") {
                            Some("false" | "0") => return Ok(()),
                            None | Some("true" | "1") => {}
                            Some(_) => return Err(bad("Invalid slide visibility")),
                        }
                    }
                    section = doc.section(&format!("Slide {source_number}"), "slide");
                    if let Some(section) = section.filter(|_| omit_hidden) {
                        doc.sections[section].source_ordinal = source_number;
                    }
                    root = true;
                }
                match n.as_str() {
                    "p" => {
                        if in_p {
                            return Err(bad("Nested slide paragraphs"));
                        }
                        in_p = true;
                        p.clear();
                    }
                    "t" if in_p => capture = true,
                    "br" if in_p => append(&mut p, "\n", &mut doc.truncated),
                    _ => {}
                }
            }
            Token::Text(t) if capture => append(&mut p, &t, &mut doc.truncated),
            Token::End(n) if n == "t" => capture = false,
            Token::End(n) if n == "p" => {
                doc.paragraph(section, &p);
                in_p = false;
            }
            Token::Done => break,
            _ => {}
        }
    }
    Ok(())
}
fn slide_refs(
    bytes: &[u8],
    relations: &BTreeMap<String, String>,
    omit_hidden: bool,
    cx: &mut Context,
) -> Result<Vec<String>> {
    let text = xml::source(bytes)?;
    let mut xml = if omit_hidden { Xml::namespaced(&text) } else { Xml::new(&text) };
    let mut slides = vec![];
    let mut root = false;
    let mut namespace = None;
    let mut in_main_list = false;
    let mut list_seen = false;
    let mut alternate_scope = None;
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                if !root {
                    if n != "presentation" {
                        return Err(bad("Invalid presentation root"));
                    }
                    if omit_hidden {
                        namespace = Some(picker_namespace(&xml, PRESENTATIONML)?);
                    }
                    root = true;
                }
                if let Some(ns) = namespace {
                    check_alternate_list(&xml, &n, &a, ns, ["sldIdLst", "sldId"], in_main_list, &mut alternate_scope)?;
                    if xml.depth() == 2 {
                        in_main_list = n == "sldIdLst" && xml.element_in(ns);
                        if in_main_list && std::mem::replace(&mut list_seen, true) {
                            return Err(bad("Duplicate presentation slide list"));
                        }
                    }
                    if !in_main_list || xml.depth() != 3 || !xml.element_in(ns) {
                        continue;
                    }
                }
                if n == "sldId" {
                    let id = rel_id(&xml, &a, namespace)
                        .ok_or_else(|| bad("Missing slide relationship"))?;
                    if slides.len() == 4096 {
                        return Err(limit("Too many slide references"));
                    }
                    slides.push(resolve(relations, id)?.to_owned());
                }
            }
            Token::Done => break,
            _ => {}
        }
    }
    Ok(slides)
}

pub fn presentation(package: &mut Package, omit_hidden: bool, cx: &mut Context) -> Result<Document> {
    let relations = rels_with_type(package, "ppt/presentation.xml", omit_hidden.then_some(SLIDE_REL), None, cx)?;
    let bytes = package.read("ppt/presentation.xml", cx)?;
    let slides = slide_refs(&bytes, &relations, omit_hidden, cx)?;
    let mut doc = Document::new("PPTX");
    // Picker can inspect more roots to find visible slides, while both paths
    // retain at most 64 sections and share the existing inflation/work caps.
    let scan_cap = if omit_hidden { 256 } else { 64 };
    if slides.len() > scan_cap {
        doc.truncated = true;
    }
    for (i, path) in slides.iter().take(scan_cap).enumerate() {
        if doc.sections.len() == 64 {
            doc.truncated = true;
            break;
        }
        let bytes = package.read(path, cx)?;
        slide_text(&bytes, &mut doc, (i + 1) as u16, omit_hidden, cx)?;
    }
    Ok(doc)
}

// A compatibility envelope is separate from the projected table. An ignored
// nested local-name si can reset the former, but never the latter (or its index).
#[derive(Clone, Copy)]
enum SstOp<'a> { None, Begin, Text(&'a str), EndLeaf, Finish }

#[derive(Default)]
struct SstBudget { item: usize, total: usize, slots: usize }

impl SstBudget {
    fn account(&mut self, op: SstOp<'_>) -> Result<()> {
        match op {
            SstOp::Begin => self.item = 0,
            SstOp::Text(t) => {
                if t.len() > TEXT - self.item { return Err(limit("Shared string exceeds text limit")); }
                self.item += t.len();
            }
            SstOp::Finish => {
                if self.slots == 65536 || self.item > 8 * 1024 * 1024 - self.total {
                    return Err(limit("Shared strings limit exceeded"));
                }
                self.total += std::mem::take(&mut self.item);
                self.slots += 1;
            }
            SstOp::None | SstOp::EndLeaf => {}
        }
        Ok(())
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum InlineScope { AllowIgnored, Plain, Required }

#[derive(Default)]
struct PickedRichText { ignored: Vec<String>, opaque: usize, text: usize }

impl PickedRichText {
    fn allows(&self, uri: &str) -> bool {
        self.ignored.binary_search_by(|bound| bound.as_str().cmp(uri)).is_ok()
    }
    fn add_ignorable(&mut self, attrs: &[(String, String)], value: &str) -> bool {
        for (i, p) in value.split_ascii_whitespace().enumerate() {
            if i >= 64 || !xml::xml_ncname(p) || matches!(p, "xml" | "xmlns") { return false; }
            let Some(bound) = attrs.iter().find_map(|(k, v)| (k.strip_prefix("xmlns:") == Some(p)).then_some(v))
                else { return false };
            if bound.is_empty() || bound.len() > 1024 || SPREADSHEETML.contains(&bound.as_str())
                || matches!(bound.as_str(), MC | "http://www.w3.org/XML/1998/namespace" | "http://www.w3.org/2000/xmlns/") {
                return false;
            }
            if let Err(at) = self.ignored.binary_search(bound) { self.ignored.insert(at, bound.clone()); }
        }
        true
    }
    // Root-declared Ignorable URIs only. Unhandled processing rules disable
    // extension skipping; MustUnderstand is a refusal even with plain text.
    fn inline_scope(&mut self, mut scope: InlineScope, xml: &Xml<'_>, attrs: &[(String, String)]) -> InlineScope {
        if scope == InlineScope::Required { return scope; }
        let mut root = xml.depth() == 1;
        for (key, value) in attrs {
            let Some((prefix, local)) = key.split_once(':') else { continue };
            if prefix == "xmlns" || xml.attribute_namespace(key) != Some(MC) { continue; }
            // MustUnderstand requires actual namespace support even with plain children.
            // No implementation claim for any required namespace in this projection.
            if local == "MustUnderstand" { return InlineScope::Required; }
            if !root || local != "Ignorable" || !xml::xml_ncname(prefix) || !self.add_ignorable(attrs, value) {
                scope = InlineScope::Plain;
            }
            root = false;
        }
        scope
    }
    fn op<'a>(&mut self, xml: &Xml<'_>, ns: &str, event: &'a Token, inline: bool) -> Result<SstOp<'a>> {
        // Inside a direct worksheet cell, c/is occupies the same relative
        // levels as sst/si. The cursor and returned text are independent of quotas/escapes.
        let d = xml.depth() - if inline { 3 } else { 0 };
        let item = if inline { "is" } else { "si" };
        let unknown = || unsupported(if inline { "Cannot verify inline cell text with this markup" }
            else { "Cannot verify shared string order or text with this markup" });
        // End tokens have already popped their element, including empty tags.
        if self.opaque != 0 {
            if d < self.opaque { self.opaque = 0; }
            return Ok(SstOp::None);
        }
        match event {
            Token::Start(n, attrs) => {
                let element = xml.element_namespace();
                let raw = xml.start_qname();
                let spelled = raw == n.as_str() || raw.split_once(':')
                    .is_some_and(|(p, local)| local == n.as_str() && xml::xml_ncname(p));
                if d == 1 && (!spelled || element != Some(ns)) { return Err(bad("Invalid shared strings root")); }
                if !spelled { return Err(unknown()); }

                let mut saw_ignorable = false;
                // Attribute order has no meaning. Only at the root may a qualified
                // attribute need a later Ignorable declaration; borrow its resolved URI.
                let mut pending = Vec::new();
                for (key, value) in attrs {
                    let Some((prefix, local)) = key.split_once(':') else { continue };
                    if prefix == "xmlns" { continue; }
                    if !xml::xml_ncname(prefix) || !xml::xml_ncname(local) { return Err(unknown()); }
                    if prefix == "xml" { continue; }
                    let uri = xml.attribute_namespace(key).ok_or_else(unknown)?;
                    if uri == MC {
                        if d != 1 || local != "Ignorable" || saw_ignorable { return Err(unknown()); }
                        saw_ignorable = true;
                        if !self.add_ignorable(attrs, value) { return Err(unknown()); }
                    } else if d == 1 && !saw_ignorable {
                        pending.push(uri);
                    } else if !self.allows(uri) { return Err(unknown()); }
                }
                if pending.into_iter().any(|uri| !self.allows(uri)) { return Err(unknown()); }
                if element != Some(ns) {
                    if !xml::xml_ncname(n) || !element.is_some_and(|uri| self.allows(uri)) { return Err(unknown()); }
                    self.opaque = d;
                } else {
                    match (d, n.as_str(), self.text) {
                        (1, "sst", 0) | (3, "r", 0) => {}
                        (2, name, 0) if name == item => return Ok(SstOp::Begin),
                        (3 | 4, "t", 0) => self.text = d,
                        (2, "extLst", 0) | (3, "rPh" | "phoneticPr", 0) | (4, "rPr", 0) => self.opaque = d,
                        _ => return Err(unknown()),
                    }
                }
            }
            Token::End(n) => {
                if self.text != 0 && d < self.text { self.text = 0; return Ok(SstOp::EndLeaf); }
                if d == 1 && n == item { return Ok(SstOp::Finish); }
            }
            Token::Text(t) if self.text != 0 => return Ok(SstOp::Text(t)),
            Token::Text(t) if d != 0 && has_sheet_text(t) => return Err(unknown()),
            _ => {}
        }
        Ok(SstOp::None)
    }
}

// Picker subset of ST_Xstring, after XML unescaping: saved CR and a
// writer-protected literal _xHHHH_. Never rescan output or decode other units.
fn next_sst_escape(s: &[u8], mut pos: usize) -> Option<(usize, u8)> {
    let unit = |b: &[u8]| b.len() >= 6 && b[0] == b'x' && b[5] == b'_'
        && b[1..5].iter().all(u8::is_ascii_hexdigit);
    while let Some(delta) = s[pos..].iter().position(|&b| b == b'_') {
        let at = pos + delta;
        let tail = &s[at + 1..];
        if !unit(tail) { pos = at + 1; continue; }
        let hex = &tail[1..5];
        if hex.eq_ignore_ascii_case(b"000D") { return Some((at, b'\r')); }
        if hex.eq_ignore_ascii_case(b"005F") && unit(&tail[6..]) { return Some((at, b'_')); }
        pos = at + 7; // an unsupported complete unit owns its terminator
    }
    None
}

fn finish_sst_leaf(value: &mut String, edited: &mut Option<Vec<u8>>, start: &mut usize) {
    let src = edited.as_deref().unwrap_or(value.as_bytes());
    let Some((mut read, mut byte)) = next_sst_escape(src, *start) else { *start = src.len(); return };
    // Reuse the same allocation only if editing; ordinary UTF-8 stays a String.
    let buf = edited.get_or_insert_with(|| std::mem::take(value).into_bytes());
    let mut write = read;
    loop {
        buf[write] = byte;
        write += 1;
        read += 7; // protection lookahead is not consumed (literal spellings can overlap)
        let next = next_sst_escape(buf, read);
        let end = next.map_or(buf.len(), |(i, _)| i);
        buf.copy_within(read..end, write);
        write += end - read;
        let Some(found) = next else { break };
        (read, byte) = found;
    }
    buf.truncate(write);
    *start = write;
}

fn shared_strings(package: &mut Package, member: &str, ns: Option<&str>, cx: &mut Context) -> Result<Vec<String>> {
    let bytes = package.read(member, cx)?;
    let text = xml::source(&bytes)?;
    let mut xml = if ns.is_some() { Xml::namespaced(&text) } else { Xml::new(&text) };
    let mut strings = vec![];
    let (mut value, mut capture, mut phonetic, mut root) = (String::new(), false, false, false);
    let mut picked = PickedRichText::default();
    let (mut edited, mut leaf_start): (Option<Vec<u8>>, usize) = (None, 0);
    let (mut raw, mut output) = (SstBudget::default(), SstBudget::default());
    loop {
        let event = xml.next(cx)?;
        let legacy = match &event {
            Token::Start(n, _) => {
                if !root {
                    if n != "sst" {
                        return Err(bad("Invalid shared strings root"));
                    }
                    root = true;
                }
                match n.as_str() {
                    "si" => SstOp::Begin,
                    "rPh" => { phonetic = true; SstOp::None }
                    "t" if !phonetic => { capture = true; SstOp::None }
                    _ => SstOp::None,
                }
            }
            Token::Text(t) if capture => SstOp::Text(t),
            Token::End(n) => match n.as_str() {
                "rPh" => { phonetic = false; SstOp::None }
                "t" => { capture = false; SstOp::None }
                "si" => SstOp::Finish,
                _ => SstOp::None,
            },
            Token::Done => break,
            _ => SstOp::None,
        };
        let op = if let Some(ns) = ns {
            raw.account(legacy)?; // same limits on skipped input, no second buffer or pass
            picked.op(&xml, ns, &event, false)?
        } else { legacy };
        output.account(op)?;
        match op {
            SstOp::Begin => { value.clear(); leaf_start = 0; }
            SstOp::Text(t) => match &mut edited {
                Some(buf) => buf.extend_from_slice(t.as_bytes()), None => value.push_str(t),
            },
            SstOp::EndLeaf => finish_sst_leaf(&mut value, &mut edited, &mut leaf_start),
            SstOp::Finish => strings.push(match edited.take() {
                Some(buf) => String::from_utf8(buf).map_err(|_| bad("Invalid shared string UTF-8"))?,
                None => std::mem::take(&mut value),
            }),
            SstOp::None => {}
        }
    }
    Ok(strings)
}
fn coordinate(value: &str) -> Result<(i32, i32)> {
    let mut col = 0i32;
    let mut p = 0;
    for c in value.bytes() {
        if !c.is_ascii_uppercase() {
            break;
        }
        col = col
            .checked_mul(26)
            .and_then(|v| v.checked_add((c - b'A' + 1) as i32))
            .ok_or_else(|| bad("Invalid cell reference"))?;
        p += 1;
    }
    let row = value
        .get(p..)
        .ok_or_else(|| bad("Invalid cell reference"))?
        .parse::<i32>()
        .map_err(|_| bad("Invalid cell reference"))?;
    if !(1..=1048576).contains(&row) || !(1..=16384).contains(&col) {
        return Err(bad("Cell reference is out of range"));
    }
    Ok((row - 1, col - 1))
}
// Track the one authoritative direct sheetData stream only for the waiver.
#[derive(Clone, Copy)]
enum PickedSheetData { Unseen, One, OmissionUsed, Multiple }

impl PickedSheetData {
    fn can_omit(self) -> bool { matches!(self, Self::One | Self::OmissionUsed) }
}

// Only direct, qualified picker cells can prove an absent typed cache.
// Unknown children never qualify as a style-only cell or formula-only cell.
#[derive(Clone, Copy, PartialEq, Eq)]
enum PickedCellCache { Legacy, Empty, FormulaPending, Formula, Unknown, Value }

impl PickedCellCache {
    fn can_omit(self) -> bool { matches!(self, Self::Empty | Self::Formula) }
    fn possible_absence(self) -> bool { self.can_omit() || self == Self::FormulaPending }
}

fn sheet_element(xml: &Xml<'_>, ns: &str, local: &str) -> bool {
    let raw = xml.start_qname();
    xml.element_in(ns) && (raw == local ||
        raw.split_once(':').is_some_and(|(prefix, name)| name == local && xml::xml_ncname(prefix)))
}

fn sheet_namespace_declaration(key: &str) -> bool {
    key == "xmlns" || key.strip_prefix("xmlns:").is_some_and(xml::xml_ncname)
}

fn row_identifier_for_absence(attrs: &[(String, String)]) -> bool {
    // A foreign lookalike cannot supply or shadow the legacy row coordinate,
    // even if its spelling happens to have the same value as the real one.
    attrs.iter().all(|(key, value)| match key.as_str() {
        "r" => value.bytes().all(|b| b.is_ascii_digit()) &&
            value.parse::<u32>().is_ok_and(|r| (1..=1_048_576).contains(&r)),
        other => other.rsplit(':').next() != Some("r"),
    })
}

fn cell_reference_for_absence(attrs: &[(String, String)], consumed: Option<&str>) -> bool {
    let mut unqualified = None;
    for (key, value) in attrs {
        if key == "r" {
            unqualified = Some(value.as_str());
        } else if key.ends_with(":r") {
            // Legacy local-name lookup includes namespace declarations.
            return false;
        }
    }
    unqualified == consumed && consumed.is_none_or(|r|
        r.bytes().all(|b| b.is_ascii_uppercase() || b.is_ascii_digit()))
}

fn cell_attrs_for_absence(attrs: &[(String, String)]) -> bool {
    attrs.iter().all(|(key, value)| match key.as_str() {
        "r" => value.bytes().all(|b| b.is_ascii_uppercase() || b.is_ascii_digit()),
        "t" => matches!(value.as_str(), "s" | "b"),
        "s" => value.bytes().all(|b| b.is_ascii_digit()) && value.parse::<u32>().is_ok(),
        "xmlns:r" | "xmlns:t" | "xmlns:s" => false,
        other => sheet_namespace_declaration(other),
    })
}

fn ordinary_formula_attrs(attrs: &[(String, String)]) -> bool {
    // No interpretation of formula text or of shared/array/table metadata.
    attrs.iter().all(|(key, value)| matches!((key.as_str(), value.as_str()), ("t", "normal"))
        || (key != "xmlns:t" && sheet_namespace_declaration(key)))
}

fn has_sheet_text(text: &str) -> bool {
    text.bytes().any(|b| !matches!(b, b' ' | b'\t' | b'\r' | b'\n'))
}

// The outer worksheet cursor admits the cell and its address before this read.
// Keep the historical local-name truncation signal without storing ignored text.
fn read_inline(xml: &mut Xml<'_>, ns: &str, rich: &mut PickedRichText, value: &mut TextBuffer,
    truncated: &mut bool, cx: &mut Context) -> Result<()> {
    let (mut seen_is, mut capture, mut phonetic, mut remaining) = (false, false, false, TEXT);
    loop {
        let event = xml.next(cx)?;
        match &event {
            Token::End(n) if xml.depth() == 3 && n == "c" => return Ok(()),
            Token::Start(n, _) if n == "rPh" => phonetic = true,
            Token::Start(n, _) if n == "v" || (n == "t" && !phonetic) => capture = true,
            Token::End(n) if n == "rPh" => phonetic = false,
            Token::End(n) if n == "t" || n == "v" => capture = false,
            Token::Text(t) if capture => {
                *truncated |= t.len() > remaining;
                remaining = remaining.saturating_sub(t.len());
            }
            _ => {}
        }
        match rich.op(xml, ns, &event, true)? {
            SstOp::Begin if std::mem::replace(&mut seen_is, true) => return Err(bad("Duplicate inline cell string")),
            SstOp::Text(t) => append(value, t, truncated), // raw inline spellings, no SST decoding
            _ => {}
        }
    }
}

fn worksheet(
    bytes: &[u8],
    shared: &[String],
    doc: &mut Document,
    section: Option<usize>,
    picker: bool,
    cx: &mut Context,
) -> Result<bool> {
    let text = xml::source(bytes)?;
    let mut xml = if picker { Xml::namespaced(&text) } else { Xml::new(&text) };
    let (mut root, mut active, mut capture, mut phonetic) = (false, false, false, false);
    let (mut row, mut col) = (-1i32, -1i32);
    let (mut typ, mut value) = (String::new(), TextBuffer::default());
    let mut seen = BTreeSet::new();
    let mut records = 0usize;
    let mut namespace = None;
    let (mut sheet_data, mut direct_row) = (false, false);
    let mut inline = PickedRichText::default();
    let mut inline_scope = [InlineScope::Plain; 3]; // worksheet, sheetData, row
    let mut sheet_data_proof = PickedSheetData::Unseen;
    let mut declared_parent_row = None;
    // The initial -1 is a trusted seed for the first implicit row. These
    // flags follow the legacy indices but only gate the new absence proof.
    let (mut trusted_row, mut trusted_col) = (true, false);
    let mut cache = PickedCellCache::Legacy;
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                if !root {
                    if n != "worksheet" {
                        return Err(bad("Invalid worksheet root"));
                    }
                    if picker {
                        namespace = SPREADSHEETML.into_iter().find(|&ns| sheet_element(&xml, ns, "worksheet"));
                    }
                    root = true;
                }
                if let Some(ns) = namespace {
                    let depth = xml.depth();
                    match depth {
                        1 => inline_scope[0] = inline.inline_scope(InlineScope::AllowIgnored, &xml, &a),
                        2 => {
                            sheet_data = n == "sheetData" && sheet_element(&xml, ns, &n);
                            if sheet_data {
                                inline_scope[1] = inline.inline_scope(inline_scope[0], &xml, &a);
                                sheet_data_proof = match sheet_data_proof {
                                    PickedSheetData::Unseen => PickedSheetData::One,
                                    PickedSheetData::One | PickedSheetData::Multiple => PickedSheetData::Multiple,
                                    PickedSheetData::OmissionUsed => {
                                        return Err(bad("Duplicate worksheet sheetData after typed cache omission"));
                                    }
                                };
                            }
                            direct_row = false;
                            declared_parent_row = None;
                        }
                        3 => {
                            direct_row = sheet_data && n == "row" && sheet_element(&xml, ns, &n)
                                && row_identifier_for_absence(&a);
                            if direct_row { inline_scope[2] = inline.inline_scope(inline_scope[1], &xml, &a); }
                            declared_parent_row = None;
                        }
                        _ => {}
                    }
                    if cache != PickedCellCache::Legacy && xml.depth() > 4 {
                        match n.as_str() {
                            "v" => {
                                if xml.depth() != 5 || !sheet_element(&xml, ns, &n) || cache == PickedCellCache::Value {
                                    return Err(bad("Invalid typed worksheet value element"));
                                }
                                cache = PickedCellCache::Value;
                            }
                            _ if cache == PickedCellCache::Value && capture => {
                                return Err(bad("Invalid typed worksheet value element"));
                            }
                            "f" if cache == PickedCellCache::Empty && xml.depth() == 5
                                && sheet_element(&xml, ns, &n) && ordinary_formula_attrs(&a) => {
                                cache = PickedCellCache::FormulaPending;
                            }
                            _ if cache.possible_absence() => cache = PickedCellCache::Unknown,
                            _ => {}
                        }
                    }
                }
                match n.as_str() {
                    "row" => {
                        // A cell can supply its own coordinate. Keep the existing grid
                        // validation at cell admission, but reject overflow here.
                        let reference = attr(&a, "r");
                        row = match reference {
                            Some(r) => r
                                .parse::<i32>()
                                .map_err(|_| bad("Invalid row"))?
                                .checked_sub(1),
                            None => row.checked_add(1),
                        }
                        .ok_or_else(|| bad("Worksheet row is out of range"))?;
                        col = -1;
                        // Every local-name row mutates both cursors. Only a
                        // genuine direct row can seed or inherit their trust.
                        let qualified = direct_row && xml.depth() == 3;
                        trusted_row = qualified && (reference.is_some() || trusted_row);
                        trusted_col = qualified;
                        if qualified { declared_parent_row = reference.map(|_| row); }
                    }
                    "c" => {
                        if active {
                            return Err(bad("Nested cells"));
                        }
                        if doc.full() || records == 8192 {
                            cx.check()?;
                            doc.truncated = true;
                            doc.warn("Spreadsheet text preview is incomplete; remaining worksheet data was not parsed.");
                            return Ok(false);
                        }
                        active = true;
                        value.clear();
                        // Same first local-name match as attr(). Remember its key to
                        // avoid a second lookup for an ordinary numeric/shared cell.
                        let ty = a.iter().find(|(k, _)| k.rsplit(':').next() == Some("t"));
                        typ = ty.map_or("n", |(_, v)| v.as_str()).into();
                        let reference = attr(&a, "r");
                        let qualified = direct_row && xml.depth() == 4
                            && namespace.is_some_and(|ns| sheet_element(&xml, ns, &n));
                        let trusted_reference = qualified && cell_reference_for_absence(&a, reference);
                        if let Some(r) = reference {
                            (row, col) = coordinate(r)?;
                            // A genuine absolute cell address can recover a
                            // tainted cursor, not contradict a declared row.
                            trusted_row = trusted_reference && declared_parent_row.is_none_or(|r| r == row);
                            trusted_col = trusted_row;
                        } else {
                            col += 1;
                            trusted_col &= trusted_reference;
                        }
                        if !(0..1048576).contains(&row) || !(0..16384).contains(&col) {
                            return Err(bad("Cell reference out of range"));
                        }
                        records += 1;
                        if !seen.insert((row, col)) {
                            return Err(bad("Duplicate worksheet cell"));
                        }
                        if picker && (typ == "inlineStr" || (ty.is_some_and(|(k, _)| k != "t")
                            && unqualified_attr(&a, "t") == Some("inlineStr"))) {
                            let ns = namespace.filter(|_| qualified && trusted_row && trusted_col
                                && ty.is_some_and(|(k, _)| k == "t")
                                && !a.iter().any(|(k, _)| k.ends_with(":t")))
                                .ok_or_else(|| unsupported("Cannot verify inline cell scope"))?;
                            let mut plain;
                            let rich = match inline.inline_scope(inline_scope[2], &xml, &a) {
                                InlineScope::Required => return Err(unsupported("Required inline cell namespace is unsupported")),
                                InlineScope::Plain => { plain = PickedRichText::default(); &mut plain }
                                InlineScope::AllowIgnored => &mut inline,
                            };
                            read_inline(&mut xml, ns, rich, &mut value, &mut doc.truncated, cx)?;
                            active = false;
                            if !value.is_empty() { doc.push(section, "cell", &value, row, col, 0); }
                        }
                        if qualified && matches!(typ.as_str(), "s" | "b")
                            && unqualified_attr(&a, "t") == Some(typ.as_str()) {
                            cache = if sheet_data_proof.can_omit() && trusted_row && trusted_col
                                && cell_attrs_for_absence(&a) {
                                PickedCellCache::Empty
                            } else { PickedCellCache::Unknown };
                        }
                    }
                    "rPh" => phonetic = true,
                    "v" if active => capture = true,
                    "t" if active && typ == "inlineStr" && !phonetic => capture = true,
                    "f" if active => {
                        doc.warn("Formula cells show saved values; formulas are not recalculated.")
                    }
                    _ => {}
                }
            }
            Token::Text(t) if capture => append(&mut value, &t, &mut doc.truncated),
            Token::Text(t) if cache.possible_absence() && has_sheet_text(&t) => {
                match xml.depth() {
                    4 => cache = PickedCellCache::Unknown,
                    5 if cache == PickedCellCache::FormulaPending => cache = PickedCellCache::Formula,
                    _ => {}
                }
            }
            Token::End(n) => match n.as_str() {
                "v" | "t" => capture = false,
                "rPh" => phonetic = false,
                "c" => {
                    if !active {
                        return Err(bad("Invalid cell end"));
                    }
                    active = false;
                    let cache = std::mem::replace(&mut cache, PickedCellCache::Legacy);
                    // CT_Cell permits no <v>, including an uncached <f>.
                    // A present (even empty) <v> must still decode strictly.
                    if cache.can_omit() {
                        sheet_data_proof = PickedSheetData::OmissionUsed;
                        continue;
                    }
                    let display = if typ == "s" {
                        let index = value
                            .parse::<usize>()
                            .map_err(|_| bad("Invalid shared string reference"))?;
                        shared
                            .get(index)
                            .ok_or_else(|| bad("Missing shared string"))?
                            .as_str()
                    } else if typ == "b" {
                        match value.as_str() {
                            "0" => "FALSE",
                            "1" => "TRUE",
                            _ => return Err(bad("Invalid boolean cell")),
                        }
                    } else {
                        &value
                    };
                    if !display.is_empty() {
                        doc.push(section, "cell", display, row, col, 0);
                    }
                }
                _ => {}
            },
            Token::Done => break,
            _ => {}
        }
    }
    Ok(true)
}
fn worksheet_refs(
    bytes: &[u8],
    relations: &BTreeMap<String, String>,
    chartsheets: &BTreeMap<String, String>,
    omit_hidden: bool,
    sst_ns: Option<&str>,
    cx: &mut Context,
) -> Result<(Vec<(u16, String, String)>, bool)> {
    let text = xml::source(bytes)?;
    let mut xml = if omit_hidden { Xml::namespaced(&text) } else { Xml::new(&text) };
    let mut sheets = vec![];
    let mut visibility_by_part = BTreeMap::new();
    let mut references = 0;
    let mut root = false;
    let mut namespace = None;
    let mut in_main_list = false;
    let mut list_seen = false;
    let mut alternate_scope = None;
    let mut omitted_visible_chart = false;
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                if !root {
                    if n != "workbook" {
                        return Err(bad("Invalid workbook root"));
                    }
                    if omit_hidden {
                        namespace = Some(picker_namespace(&xml, SPREADSHEETML)?);
                        if sst_ns.is_some_and(|ns| !sheet_element(&xml, ns, "workbook")) {
                            return Err(bad("Mismatched workbook and shared strings namespaces"));
                        }
                    }
                    root = true;
                }
                if let Some(ns) = namespace {
                    let depth = xml.depth();
                    check_alternate_list(&xml, &n, &a, ns, ["sheets", "sheet"], in_main_list, &mut alternate_scope)?;
                    if depth == 2 {
                        in_main_list = n == "sheets" && xml.element_in(ns);
                        if in_main_list && std::mem::replace(&mut list_seen, true) {
                            return Err(bad("Duplicate workbook sheet list"));
                        }
                    }
                    if !in_main_list || depth != 3 || !xml.element_in(ns) {
                        continue;
                    }
                }
                if n == "sheet" {
                    if references == 4096 {
                        return Err(limit("Too many worksheet references"));
                    }
                    references += 1;
                    let title = attr(&a, "name").ok_or_else(|| bad("Missing sheet name"))?;
                    let id = rel_id(&xml, &a, namespace)
                        .ok_or_else(|| bad("Missing sheet relationship"))?;
                    let chart = omit_hidden && chartsheets.contains_key(id);
                    let target = resolve(if chart { chartsheets } else { relations }, id)?;
                    if omit_hidden {
                        let visible = match visibility_attr(&a, "state") {
                            Some("hidden" | "veryHidden") => false,
                            None | Some("visible") => true,
                            Some(_) => return Err(bad("Invalid worksheet visibility")),
                        };
                        // OPC part names compare case-insensitively. Only the
                        // conflict key is folded; ZIP lookup keeps original spelling.
                        let alias = if target.bytes().any(|b| b.is_ascii_uppercase()) {
                            std::borrow::Cow::Owned(target.to_ascii_lowercase())
                        } else {
                            std::borrow::Cow::Borrowed(target)
                        };
                        if visibility_by_part.insert(alias, visible).is_some_and(|previous| previous != visible) {
                            return Err(bad("Conflicting worksheet visibility"));
                        }
                        if !visible {
                            continue;
                        }
                        if chart {
                            omitted_visible_chart = true;
                            continue;
                        }
                    }
                    sheets.push((references, title.to_owned(), target.to_owned()));
                }
            }
            Token::Done => break,
            _ => {}
        }
    }
    Ok((sheets, omitted_visible_chart))
}

pub(super) fn workbook(package: &mut Package, visibility: VisibilityScope, cx: &mut Context) -> Result<Document> {
    let omit_hidden = visibility != VisibilityScope::Standard;
    let picker = visibility == VisibilityScope::Picker;
    let mut parts = WorkbookParts { pick_sst: picker, ..Default::default() };
    let relations = rels_with_type(package, "xl/workbook.xml", omit_hidden.then_some(WORKSHEET_REL),
        omit_hidden.then_some(&mut parts), cx)?;
    // Eager as before; the picker reads only the workbook's declared table.
    // A missing relationship is normal for inline-only sheets; never try an orphan.
    let shared = if let Some((target, ns)) = &parts.sst {
        shared_strings(package, target, Some(*ns), cx)?
    } else if !picker && package.has("xl/sharedStrings.xml") {
        shared_strings(package, "xl/sharedStrings.xml", None, cx)?
    } else { Vec::new() };
    let bytes = package.read("xl/workbook.xml", cx)?;
    let (sheets, omitted_visible_chart) = worksheet_refs(&bytes, &relations, &parts.charts, omit_hidden,
        parts.sst.as_ref().map(|(_, ns)| *ns), cx)?;
    let mut doc = Document::new("XLSX");
    doc.warn("Text and JSON exports show stored cell values without spreadsheet number formats or charts; formulas are not recalculated.");
    if omitted_visible_chart {
        doc.warn("Chart sheets are not included in this text preview.");
    }
    if omitted_visible_chart || sheets.len() > 64 {
        doc.truncated = true;
    }
    for (source_number, title, path) in sheets.iter().take(64) {
        let section = doc.section(title, "sheet");
        if let Some(section) = section.filter(|_| omit_hidden) {
            doc.sections[section].source_ordinal = *source_number;
        }
        let bytes = package.read(path, cx)?;
        if !worksheet(&bytes, &shared, &mut doc, section, picker, cx)? {
            break;
        }
    }
    Ok(doc)
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;
    use std::fmt::Write;

    include!("../test_support/stored_zip.rs");

    fn chart_tab_book(workbook_body: &str) -> Vec<u8> {
        let workbook = format!(r#"<workbook xmlns="{ns}" xmlns:mc="{MC}" xmlns:x="urn:test:extension"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" mc:Ignorable="x">
            <bookViews><workbookView/></bookViews>{workbook_body}</workbook>"#, ns = SPREADSHEETML[0]);
        stored_test_package(&[
            ("[Content_Types].xml", r#"<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                <Override PartName="/xl/worksheets/first.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                <Override PartName="/xl/chartsheets/chart1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.chartsheet+xml"/>
                <Override PartName="/xl/worksheets/last.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                </Types>"#),
            ("_rels/.rels", r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="root" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>"#),
            ("xl/workbook.xml", &workbook),
            ("xl/_rels/workbook.xml.rels", r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="first" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/first.xml"/>
                <Relationship Id="chart" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/chartsheet" Target="chartsheets/chart1.xml"/>
                <Relationship Id="last" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/last.xml"/>
                </Relationships>"#),
            ("xl/worksheets/first.xml", r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                <sheetData><row r="1"><c r="A1"><v>7</v></c></row></sheetData></worksheet>"#),
            ("xl/chartsheets/chart1.xml", r#"<chartsheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                <sheetViews><sheetView workbookViewId="0"/></sheetViews></chartsheet>"#),
            ("xl/worksheets/last.xml", r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                <sheetData><row r="2"><c r="C2"><v>43</v></c></row></sheetData></worksheet>"#),
        ])
    }

    const FIRST_TAB: &str = r#"<sheet name="First" sheetId="11" r:id="first"/>"#;
    const LAST_TAB: &str = r#"<sheet name="Last" sheetId="58" r:id="last"/>"#;

    #[test]
    fn picker_skips_chartsheet_parts_and_keeps_worksheet_ordinals() {
        for state in ["hidden", "veryHidden", "visible"] {
            let bytes = chart_tab_book(&format!(r#"<sheets>{FIRST_TAB}
                <sheet name="Chart" sheetId="24" r:id="chart" state="{state}"/>{LAST_TAB}</sheets>"#));
            let doc = crate::preview_omitting_hidden_ooxml(&bytes, &mut || false).unwrap();
            assert_eq!(doc.format, "XLSX");
            assert!(doc.sections.iter().map(|section| (section.source_ordinal(), section.title.as_str()))
                .eq([(Some(1), "First"), (Some(3), "Last")]));
            assert!(doc.sections.iter().flat_map(|s| &s.blocks)
                .map(|b| (b.row, b.column, b.text.as_str())).eq([(0, 0, "7"), (1, 2, "43")]));
            assert_eq!(doc.truncated, state == "visible");
            assert_eq!(doc.warnings.iter().any(|w| w == "Chart sheets are not included in this text preview."), state == "visible");
        }
    }

    #[test]
    fn picker_rejects_alternate_sheet_lists_without_guessing_ordinals() {
        let chart = r#"<sheet name="Chart" sheetId="24" r:id="chart" state="hidden"/>"#;
        for body in [
            format!(r#"<sheets>{FIRST_TAB}<mc:AlternateContent><mc:Choice Requires="x">{chart}</mc:Choice>
                <mc:Fallback/></mc:AlternateContent>{LAST_TAB}</sheets>"#),
            format!(r#"<mc:AlternateContent><mc:Choice Requires="x"><sheets>{FIRST_TAB}{chart}{LAST_TAB}</sheets></mc:Choice>
                <mc:Fallback><sheets>{FIRST_TAB}{LAST_TAB}</sheets></mc:Fallback></mc:AlternateContent>"#),
        ] {
            let error = crate::preview_omitting_hidden_ooxml(&chart_tab_book(&body), &mut || false).unwrap_err();
            assert_eq!(error.code, "UNSUPPORTED");
            assert!(error.message.contains("alternate sheet or slide lists"));
        }
        let safe = chart_tab_book(&format!(r#"<mc:AlternateContent><mc:Choice Requires="x"><x:metadata><sheets/></x:metadata></mc:Choice>
            <mc:Fallback/></mc:AlternateContent><sheets>{FIRST_TAB}<mc:AlternateContent><mc:Choice Requires="x"/>
            <mc:Fallback/></mc:AlternateContent>{chart}{LAST_TAB}</sheets>"#));
        let doc = crate::preview_omitting_hidden_ooxml(&safe, &mut || false).unwrap();
        assert!(doc.sections.iter().map(|section| section.source_ordinal()).eq([Some(1), Some(3)]));

        let wrapper = chart_tab_book(&format!(r#"<sheets mc:ProcessContent="x:wrap">{FIRST_TAB}
            <x:wrap>{chart}</x:wrap>{LAST_TAB}</sheets>"#));
        let error = crate::preview_omitting_hidden_ooxml(&wrapper, &mut || false).unwrap_err();
        assert_eq!(error.code, "UNSUPPORTED");
        assert!(error.message.contains("markup compatibility wrappers"));
    }

    #[test]
    fn picker_does_not_number_from_an_alternate_slide_list() {
        let xml = br#"<presentation xmlns="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:x="urn:test:extension">
            <sldIdLst><mc:AlternateContent><mc:Choice Requires="x"><sldId id="256"/></mc:Choice>
            <mc:Fallback/></mc:AlternateContent></sldIdLst>
            </presentation>"#;
        let error = slide_refs(xml, &BTreeMap::new(), true, &mut Context::new(&mut || false)).unwrap_err();
        assert_eq!(error.code, "UNSUPPORTED");
    }

    #[test]
    fn picker_omits_hidden_and_very_hidden_worksheet_references_only() {
        let workbook = br#"<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:x="urn:extension">
            <sheets><sheet name="First" r:id="first"/>
            <sheet name="Hidden" r:id="hidden" x:state="visible" state="hidden"/>
            <sheet name="Very hidden" r:id="very" state="veryHidden"/>
            <sheet name="Last" r:id="last" state="visible"/></sheets></workbook>"#;
        let relations = ["first", "hidden", "very", "last"].into_iter()
            .map(|id| (id.into(), format!("xl/worksheets/{id}.xml")))
            .collect();
        for (omit, expected) in [(false, &[(1, "First"), (2, "Hidden"), (3, "Very hidden"), (4, "Last")][..]),
                                 (true, &[(1, "First"), (4, "Last")][..])] {
            let (refs, partial) = worksheet_refs(workbook, &relations, &BTreeMap::new(), omit, None, &mut Context::new(&mut || false)).unwrap();
            assert!(!partial);
            assert!(refs.iter().map(|(n, title, _)| (*n, title.as_str())).eq(expected.iter().copied()));
        }
        let all_hidden = br#"<workbook xmlns="http://purl.oclc.org/ooxml/spreadsheetml/main"
            xmlns:r="http://purl.oclc.org/ooxml/officeDocument/relationships">
            <sheets><sheet state="veryHidden" name="Hidden" r:id="hidden"/></sheets></workbook>"#;
        assert!(worksheet_refs(all_hidden, &relations, &BTreeMap::new(), true, None, &mut Context::new(&mut || false))
            .unwrap().0.is_empty());
    }

    #[test]
    fn picker_rejects_conflicting_visibility_for_the_same_worksheet_part() {
        let xml = br#"<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
            <sheets><sheet name="Visible alias" r:id="a"/><sheet name="Hidden" r:id="b" state="hidden"/>
            </sheets></workbook>"#;
        let path = "xl/worksheets/sheet1.xml";
        let relations = [("a".into(), path.into()), ("b".into(), path.into())].into();
        assert_eq!(worksheet_refs(xml, &relations, &BTreeMap::new(), true, None, &mut Context::new(&mut || false))
            .unwrap_err().message, "Conflicting worksheet visibility");
        let worksheets = [("a".into(), path.into())].into();
        let chartsheets = [("b".into(), "XL/WORKSHEETS/SHEET1.XML".into())].into();
        assert_eq!(worksheet_refs(xml, &worksheets, &chartsheets, true, None, &mut Context::new(&mut || false))
            .unwrap_err().message, "Conflicting worksheet visibility");
    }

    #[test]
    fn picker_does_not_create_hidden_slide_sections_or_renumber_later_slides() {
        let slides: &[&[u8]] = &[
            br#"<sld xmlns="http://schemas.openxmlformats.org/presentationml/2006/main"><p><t>First</t></p></sld>"#,
            br#"<sld xmlns="http://schemas.openxmlformats.org/presentationml/2006/main"
               xmlns:x="urn:extension" x:show="true" show="false"><p><t>Hidden text</t></p></sld>"#,
            br#"<sld xmlns="http://schemas.openxmlformats.org/presentationml/2006/main"
               show="0"><p><t>Also hidden</t></p></sld>"#,
            br#"<sld xmlns="http://schemas.openxmlformats.org/presentationml/2006/main"
               show="1"><p><t>Last</t></p></sld>"#,
        ];
        for (omit, expected) in [
            (false, &[("Slide 1", "First"), ("Slide 2", "Hidden text"),
                      ("Slide 3", "Also hidden"), ("Slide 4", "Last")][..]),
            (true, &[("Slide 1", "First"), ("Slide 4", "Last")][..]),
        ] {
            let mut doc = Document::new("PPTX");
            for (i, bytes) in slides.iter().enumerate() {
                slide_text(bytes, &mut doc, (i + 1) as u16, omit, &mut Context::new(&mut || false)).unwrap();
            }
            assert!(doc.sections.iter()
                .map(|s| (s.title.as_str(), s.blocks[0].text.as_str())).eq(expected.iter().copied()));
            if omit {
                assert!(doc.sections.iter().map(|s| s.source_ordinal()).eq([Some(1), Some(4)]));
            } else {
                assert!(doc.sections.iter().all(|s| s.source_ordinal().is_none()));
            }
            assert!(!doc.truncated);
        }
    }

    #[test]
    fn picker_does_not_guess_invalid_visibility() {
        let bad_sheet = br#"<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
            <sheets><sheet name="Unknown" r:id="a" state="unknown"/></sheets></workbook>"#;
        let relations = [("a".into(), "xl/worksheets/sheet1.xml".into())].into();
        assert_eq!(worksheet_refs(bad_sheet, &relations, &BTreeMap::new(), true, None, &mut Context::new(&mut || false))
            .unwrap_err().message, "Invalid worksheet visibility");
        let mut doc = Document::new("PPTX");
        let bad_slide = br#"<sld xmlns="http://schemas.openxmlformats.org/presentationml/2006/main" show="unknown"/>"#;
        assert_eq!(slide_text(bad_slide, &mut doc, 1, true, &mut Context::new(&mut || false))
            .unwrap_err().message, "Invalid slide visibility");
        assert!(doc.sections.is_empty());
    }

    #[test]
    fn picker_reads_authoritative_slide_list_not_extension_ids() {
        let xml = br#"<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:x="urn:extension">
            <p:sldIdLst><p:sldId x:id="foreign" r:id="last"/><x:sldId id="ignored"/>
            <p:sldId r:id="first"/></p:sldIdLst>
            <p:extLst><x:section><x:sldId id="ignored"/><p:sldId id="also ignored"/></x:section></p:extLst>
            </p:presentation>"#;
        let relations = [("first".into(), "ppt/slides/slide1.xml".into()),
                         ("last".into(), "ppt/slides/slide2.xml".into())].into();
        let refs = slide_refs(xml, &relations, true, &mut Context::new(&mut || false)).unwrap();
        assert!(refs.iter().map(String::as_str).eq(["ppt/slides/slide2.xml", "ppt/slides/slide1.xml"]));
    }

    #[test]
    fn picker_resolves_only_direct_opc_relationships_of_the_expected_type() {
        let xml = br#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships" xmlns:x="urn:extension">
            <Relationship Id="slide" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
            <Relationship Id="notes" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="notesSlides/notesSlide1.xml"/>
            <x:Relationship Id="foreign" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/foreign.xml"/>
            <x:extension><Relationship Id="nested" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/nested.xml"/></x:extension>
            </Relationships>"#;
        let rels = relationship_xml(xml, "ppt/presentation.xml", Some(SLIDE_REL), None,
            &mut Context::new(&mut || false)).unwrap();
        assert_eq!(rels.len(), 1);
        assert_eq!(rels["slide"], "ppt/slides/slide1.xml");
    }

    #[test]
    fn word_cells_preserve_empty_paragraph_boundaries() {
        let xml = br#"<document><body><tbl><tr><tc><p/><p><r><t>value</t></r></p><p/><p/></tc><tc><p/><p/></tc><tc><p><r><t>next</t></r></p></tc></tr></tbl></body></document>"#;
        let doc = word_xml(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(
            doc.sections[0].blocks.iter()
                .map(|b| (b.row, b.column, b.text.as_str())).collect::<Vec<_>>(),
            vec![(0, 0, "\nvalue\n\n"), (0, 1, "\n"), (0, 2, "next")]
        );
        assert!(!doc.truncated);
    }

    #[test]
    fn word_nested_tables_keep_parent_cells_and_reading_order() {
        let xml = br#"<document><body><p><r><t>Intro</t></r></p><tbl><tr><tc>
            <p><r><t>Before</t></r></p><tbl>
                <tr><tc><p><r><t>A</t></r></p></tc><tc><p/></tc></tr>
                <tr><tc><p><r><t>B</t></r></p></tc><tc><p><r><t>C</t></r></p></tc></tr>
            </tbl><p><r><t>After</t></r></p></tc>
            <tc><p><r><t>Sibling</t></r></p></tc></tr>
            <tr><tc><p><r><t>Next row</t></r></p></tc></tr>
            </tbl><p><r><t>End</t></r></p></body></document>"#;
        let doc = word_xml(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.format, "DOCX");
        assert_eq!(doc.sections[0].blocks.iter().map(|b|
            (b.kind, b.row, b.column, b.text.as_str())).collect::<Vec<_>>(), [
            ("paragraph", -1, -1, "Intro"),
            ("cell", 0, 0, "Before\nA\t\nB\tC\nAfter"),
            ("cell", 0, 1, "Sibling"),
            ("cell", 1, 0, "Next row"),
            ("paragraph", -1, -1, "End"),
        ]);
        assert!(!doc.truncated);
        assert_eq!(doc.warnings.iter().filter(|w| w.contains("flatten nested Word tables")).count(), 1);
    }

    #[test]
    fn word_recursive_nested_tables_keep_empty_blocks_and_restore_outer_coordinates() {
        let xml = br#"<document><body><tbl><tr><tc><p/>
            <tbl><tr><tc><p/><tbl><tr><tc><p><r><t>Deep</t></r></p></tc>
            <tc><p/></tc></tr></tbl><p/></tc><tc><p><r><t>Inner sibling</t></r></p></tc></tr></tbl>
            <p/></tc><tc><p><r><t>Outer sibling</t></r></p></tc></tr>
            <tr><tc><p><r><t>Outer next</t></r></p></tc></tr></tbl></body></document>"#;
        let doc = word_xml(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks.iter().map(|b|
            (b.row, b.column, b.text.as_str())).collect::<Vec<_>>(), [
            (0, 0, "\n\nDeep\t\n\tInner sibling\n"), (0, 1, "Outer sibling"), (1, 0, "Outer next"),
        ]);
        assert!(!doc.truncated);
        assert_eq!(doc.warnings.iter().filter(|w| w.contains("flatten nested Word tables")).count(), 1);
    }

    #[test]
    fn word_text_box_tables_keep_their_position_inside_the_enclosing_paragraph() {
        let paragraph = r#"<p><r><t>Before</t></r><r><pict><shape><textbox><txbxContent>
            <tbl><tr><tc><p><r><t>A</t></r></p></tc><tc><p><r><t>B</t></r></p></tc></tr></tbl>
            </txbxContent></textbox></shape></pict></r><r><t>After</t></r></p>"#;
        for in_cell in [false, true] {
            let body = if in_cell { format!("<tbl><tr><tc>{paragraph}</tc></tr></tbl>") }
                else { paragraph.to_owned() };
            let xml = format!("<document><body>{body}<p><r><t>End</t></r></p></body></document>");
            let doc = word_xml(xml.as_bytes(), &mut Context::new(&mut || false)).unwrap();
            let blocks = &doc.sections[0].blocks;
            assert_eq!(blocks.len(), 2);
            assert_eq!(blocks[0].kind, if in_cell { "cell" } else { "paragraph" });
            assert_eq!((blocks[0].row, blocks[0].column), if in_cell { (0, 0) } else { (-1, -1) });
            assert_eq!(blocks[0].text, "Before\nA\tB\nAfter");
            assert_eq!(blocks[1].text, "End");
            assert_eq!((blocks[1].kind, blocks[1].row, blocks[1].column), ("paragraph", -1, -1));
            assert!(!doc.truncated);
            assert!(doc.warnings.iter().any(|w| w.contains("flatten Word text-box tables")));
        }
    }

    #[test]
    fn word_nested_tables_keep_scalar_prefix_limits_and_cancellation() {
        let prefix = "x".repeat(crate::TEXT - 2);
        let xml = format!("<document><body><tbl><tr><tc><p><r><t>{prefix}</t></r></p>
            <tbl><tr><tc><p><r><t>😀Z</t></r></p></tc></tr></tbl>
            <p><r><t>After</t></r></p></tc></tr></tbl></body></document>");
        let doc = word_xml(xml.as_bytes(), &mut Context::new(&mut || false)).unwrap();
        assert!(doc.truncated);
        assert_eq!(doc.sections[0].blocks.len(), 1);
        assert_eq!(doc.sections[0].blocks[0].text, format!("{prefix}\n"));
        assert!(doc.bytes <= crate::TEXT);
        let rows = "<tr><tc><p/><tbl><tr><tc><p><r><t>Nested</t></r></p></tc></tr></tbl><p/></tc></tr>".repeat(128);
        let xml = format!("<document><body><tbl>{rows}</tbl></body></document>");
        let mut checks = 0;
        let error = word_xml(xml.as_bytes(), &mut Context::new(&mut || {
            checks += 1;
            true
        })).unwrap_err();
        assert_eq!(error.code, "CANCELLED");
        assert_eq!(checks, 1);
    }

    #[test]
    fn word_text_boxes_preserve_outer_and_inner_text() {
        let xml = br#"<document><body><p><r><t>Before</t></r><r><pict><shape><textbox><txbxContent><p><r><t>Box first</t></r></p><p><r><t>Box second</t></r></p></txbxContent></textbox></shape></pict></r><r><t>After</t></r></p><p><r><t>Last</t></r></p></body></document>"#;
        let doc = word_xml(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(
            doc.sections[0].blocks[0].text,
            "Before\nBox first\nBox second\nAfter"
        );
        assert_eq!(doc.sections[0].blocks[1].text, "Last");
        let invalid = b"<document><body><p><p><r><t>Nested</t></r></p></p></body></document>";
        assert_eq!(
            word_xml(invalid, &mut Context::new(&mut || false))
                .unwrap_err()
                .code,
            "MALFORMED"
        );
    }

    #[test]
    fn word_alternative_text_boxes_are_read_once() {
        let xml = br#"<document><body><p><r><t>Before</t></r><AlternateContent><Choice Requires="wps"><txbxContent><p><r><t>Box</t></r></p></txbxContent></Choice><Fallback><txbxContent><p><r><t>Box</t></r></p></txbxContent></Fallback></AlternateContent><r><t>After</t></r></p><AlternateContent><Fallback><p><r><t>Fallback only</t></r></p></Fallback></AlternateContent></body></document>"#;
        let doc = word_xml(xml, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks[0].text, "Before\nBox\nAfter");
        assert_eq!(doc.sections[0].blocks[1].text, "Fallback only");
    }

    #[test]
    fn worksheet_rejects_explicit_and_inferred_row_overflow() {
        // The maximum explicit seed and one implicit row still fit in i32.
        let mut doc = Document::new("XLSX");
        assert!(worksheet(
            br#"<worksheet><sheetData><row r="2147483647"/><row/></sheetData></worksheet>"#,
            &[],
            &mut doc,
            None,
            false,
            &mut Context::new(&mut || false),
        )
        .unwrap());
        for text in [
            // The original overflow: i32::MIN minus one for the zero-based row.
            r#"<worksheet><sheetData><row r="-2147483648"/></sheetData></worksheet>"#,
            r#"<worksheet><sheetData><row r="2147483647"/><row/><row/></sheetData></worksheet>"#,
        ] {
            let mut doc = Document::new("XLSX");
            let section = doc.section("Data", "sheet");
            let error = worksheet(
                text.as_bytes(),
                &[],
                &mut doc,
                section,
                false,
                &mut Context::new(&mut || false),
            )
            .unwrap_err();
            assert_eq!(
                (error.code, error.message),
                ("MALFORMED", "Worksheet row is out of range")
            );
        }
    }

    #[test]
    fn worksheet_checks_grid_at_cell_admission() {
        let xml = br#"<worksheet><sheetData>
            <row r="0"><c r="A1"><v>1</v></c></row>
            <row r="1048576"><c><v>2</v></c></row>
            <row r="1048577"/>
            <row><c><v>3</v></c></row>
            </sheetData></worksheet>"#;
        let mut doc = Document::new("XLSX");
        let section = doc.section("Data", "sheet");
        let error = worksheet(xml, &[], &mut doc, section, false, &mut Context::new(&mut || false))
            .unwrap_err();
        assert_eq!(
            (error.code, error.message),
            ("MALFORMED", "Cell reference out of range")
        );
        assert!(doc.sections[0]
            .blocks
            .iter()
            .map(|b| (b.row, b.column, b.text.as_str()))
            .eq([(0, 0, "1"), (1_048_575, 0, "2")]));
    }

    #[test]
    fn worksheet_keeps_sparse_and_inferred_cell_positions_through_last_row() {
        let xml = br#"<worksheet><sheetData>
            <row><c><v>10</v></c><c r="C1"><v>11</v></c><c><v>12</v></c></row>
            <row r="3"><c><v>30</v></c></row>
            <row><c><v>40</v></c></row>
            <row r="1048575"><c r="XFD1048575"><v>49</v></c></row>
            <row><c><v>50</v></c></row>
            </sheetData></worksheet>"#;
        let mut doc = Document::new("XLSX");
        let section = doc.section("Data", "sheet");
        assert!(worksheet(xml, &[], &mut doc, section, false, &mut Context::new(&mut || false)).unwrap());
        assert!(doc.sections[0]
            .blocks
            .iter()
            .map(|b| (b.row, b.column, b.text.as_str()))
            .eq([
                (0, 0, "10"),
                (0, 2, "11"),
                (0, 3, "12"),
                (2, 0, "30"),
                (3, 0, "40"),
                (1_048_574, 16_383, "49"),
                (1_048_575, 0, "50"),
            ]));
    }

    #[test]
    fn worksheet_excerpt_keeps_existing_output_and_record_budgets() {
        for (cells, filled, complete) in [
            (4096, true, true),
            (120012, true, false),
            (8192, false, true),
            (8193, false, false),
        ] {
            let mut text = String::from("<worksheet><sheetData>");
            for i in 0..cells {
                if i % 12 == 0 {
                    text.push_str("<row>");
                }
                write!(
                    text,
                    "<c r=\"{}{}\">",
                    (b'A' + (i % 12) as u8) as char,
                    i / 12 + 1
                )
                .unwrap();
                if filled {
                    write!(text, "<v>{i}</v>").unwrap();
                }
                text.push_str("</c>");
                if i % 12 == 11 || i + 1 == cells {
                    text.push_str("</row>");
                }
            }
            text.push_str("</sheetData></worksheet>");
            let mut doc = Document::new("XLSX");
            let section = doc.section("Data", "sheet");
            let mut cancel = || false;
            let mut cx = Context::new(&mut cancel);
            assert_eq!(
                worksheet(text.as_bytes(), &[], &mut doc, section, false, &mut cx).unwrap(),
                complete
            );
            assert_eq!(doc.truncated, !complete);
            assert_eq!(doc.blocks, if filled { cells.min(4096) } else { 0 });
            assert_eq!(
                doc.warnings
                    .iter()
                    .any(|w| w.contains("remaining worksheet data was not parsed")),
                !complete
            );
            if filled {
                assert_eq!(doc.sections[0].blocks.first().unwrap().text, "0");
                assert_eq!(doc.sections[0].blocks.last().unwrap().text, "4095");
            }
        }
    }

    #[test]
    fn worksheet_excerpt_preserves_processed_validation_and_cancellation() {
        for text in [
            "<worksheet><row><c r=\"A1\"><v>1</v></c><c r=\"A1\"/></row></worksheet>",
            "<worksheet><row><c r=\"A1\"><v>1</c></row></worksheet>",
            "<worksheet><row><c r=\"A1\"><c r=\"A2\"/></c></row></worksheet>",
        ] {
            let mut doc = Document::new("XLSX");
            let section = doc.section("Data", "sheet");
            let mut cancel = || false;
            assert_eq!(
                worksheet(
                    text.as_bytes(),
                    &[],
                    &mut doc,
                    section,
                    false,
                    &mut Context::new(&mut cancel)
                )
                .unwrap_err()
                .code,
                "MALFORMED"
            );
        }
        let mut doc = Document::new("XLSX");
        let section = doc.section("Data", "sheet");
        for _ in 0..4096 {
            doc.push(section, "cell", "1", 0, 0, 0);
        }
        let mut cancel = || true;
        assert_eq!(
            worksheet(
                b"<worksheet><row><c r=\"A1\"/></row></worksheet>",
                &[],
                &mut doc,
                section,
                false,
                &mut Context::new(&mut cancel)
            )
            .unwrap_err()
            .code,
            "CANCELLED"
        );
    }
    fn sst_target_book(strict: bool, edge: &str, table: &str, decoy: Option<&str>, cells: &str) -> Vec<u8> {
        let ns = SPREADSHEETML[strict as usize];
        let rel = SST_REL[strict as usize].strip_suffix("/sharedStrings").unwrap();
        let book = format!(r#"<workbook xmlns="{ns}" xmlns:r="{rel}"><sheets>
            <sheet name="Reading plan" sheetId="1" r:id="sheet"/></sheets></workbook>"#);
        let sheet = format!(r#"<worksheet xmlns="{ns}"><sheetData>{cells}</sheetData></worksheet>"#);
        let root = format!(r#"<Relationships xmlns="{OPC_RELATIONSHIPS}">
            <Relationship Id="book" Type="{rel}/officeDocument" Target="xl/workbook.xml"/></Relationships>"#);
        let edges = format!(r#"<p:Relationships xmlns:p="{OPC_RELATIONSHIPS}" xmlns:x="urn:other">
            <p:Relationship Id="sheet" Type="{rel}/worksheet" Target="worksheets/1.xml"/>{edge}</p:Relationships>"#);
        let mut parts = vec![
            ("[Content_Types].xml", r#"<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                <Override PartName="/xl/worksheets/1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                <Override PartName="/tables/guide.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>
                </Types>"#),
            ("_rels/.rels", root.as_str()), ("xl/workbook.xml", &book),
            ("xl/_rels/workbook.xml.rels", &edges), ("xl/worksheets/1.xml", &sheet),
            ("tables/guide.xml", table),
        ];
        if let Some(decoy) = decoy { parts.push(("xl/sharedStrings.xml", decoy)); }
        stored_test_package(&parts)
    }

    #[test]
    fn picker_reads_the_declared_shared_string_table_not_a_canonical_decoy() {
        // The shipped Calc book is canonical. Relocate its actual string table in memory;
        // Strict is a derived case, not a claim about the original producer.
        let guide = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.xlsx");
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        let original = String::from_utf8(Package::open(guide, &mut cx).unwrap()
            .read("xl/sharedStrings.xml", &mut cx).unwrap()).unwrap();
        let parsed = crate::preview_for_picker(guide, &mut || false).unwrap();
        assert_eq!(parsed.sections[0].blocks.len(), 12);
        for strict in [false, true] {
            let ns = SPREADSHEETML[strict as usize];
            let ty = if strict { "http://purl.oclc.org/ooxml/officeDocument/relationships/sharedStrings" }
                else { "http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" };
            let table = original.replace(SPREADSHEETML[0], ns);
            let decoy = table.replace("AllDoc reading plan", "Wrong first").replace("Saved", "Wrong last");
            let cells = r#"<row r="1"><c r="A1" t="s"><v>0</v></c></row><row r="4"><c r="C4" t="s"><v>11</v></c></row>"#;
            for (target, mode, orphan) in [("../tables/guide.xml", "", Some(decoy.as_str())),
                ("/tables/guide.xml", r#" TargetMode="Internal""#, None)] {
                let edge = format!(r#"<p:Relationship Id="strings" Type="{ty}" Target="{target}"{mode}/>"#);
                let zip = sst_target_book(strict, &edge, &table, orphan, cells);
                let doc = crate::preview_for_picker(&zip, &mut || false).unwrap();
                assert!(!doc.truncated);
                assert_eq!(doc.sections[0].title, "Reading plan");
                assert_eq!(doc.sections[0].source_ordinal(), Some(1));
                assert!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str()))
                    .eq([(0, 0, "AllDoc reading plan"), (3, 2, "Saved")]));
                if orphan.is_some() {
                    for old in [crate::preview(&zip, "", &mut || false),
                        crate::preview_omitting_hidden_ooxml(&zip, &mut || false)] {
                        assert!(old.unwrap().sections[0].blocks.iter().map(|b| b.text.as_str())
                            .eq(["Wrong first", "Wrong last"]));
                    }
                }
            }
        }
    }

    #[test]
    fn picker_never_substitutes_an_undeclared_or_ambiguous_shared_string_table() {
        let ns = SPREADSHEETML[0];
        let ty = SST_REL[0];
        let table = format!(r#"<sst xmlns="{ns}"><si><t>Author</t></si></sst>"#);
        let decoy = table.replace("Author", "Decoy");
        let index = r#"<row><c t="s"><v>0</v></c></row>"#;
        let inline = r#"<row><c t="inlineStr"><is><t>Inline</t></is></c></row>"#;
        let edge = format!(r#"<p:Relationship Id="a" Type="{ty}" Target="../tables/guide.xml"/>"#);
        let read = |e: &str, t: &str, cells: &str| crate::preview_for_picker(
            &sst_target_book(false, e, t, Some(&decoy), cells), &mut || false);
        assert_eq!(read("", &table, inline).unwrap().sections[0].blocks[0].text, "Inline");
        for e in [String::new(), edge.replace("p:Relationship", "x:Relationship"),
            format!("<x:wrap>{edge}</x:wrap>"), edge.replace(" Type=", " x:Type=")] {
            assert_eq!(read(&e, &table, index).unwrap_err().message, "Missing shared string");
        }
        for e in [format!("{edge}{}", edge.replace("Id=\"a\"", "Id=\"b\"")),
                  format!("{edge}{}", edge.replace("Id=\"a\"", "Id=\"b\"").replace("../tables/guide.xml", "sharedStrings.xml"))] {
            assert_eq!(read(&e, &table, index).unwrap_err().message, "Ambiguous shared strings relationship");
        }
        for changed in ["//tables/guide.xml", "../tables/%67uide.xml", "sharedStrings.xml/.", "sharedStrings.xml/x/.."] {
            assert_eq!(read(&edge.replace("../tables/guide.xml", changed), &table, index).unwrap_err().code, "UNSUPPORTED");
        }
        let external = edge.replace(" Target=", " TargetMode='External' Target=");
        assert_eq!(read(&external, &table, inline).unwrap_err().code, "UNSUPPORTED"); // eager for a declared table
        assert_eq!(read(&edge.replace("guide.xml", "missing.xml"), &table, index).unwrap_err().message, "Missing document package part");
        assert_eq!(read(&edge, &table.replace(ns, "urn:other"), index).unwrap_err().message, "Invalid shared strings root");
        assert_eq!(read(&edge, &table.replace("Author", &"A".repeat(TEXT + 1)), index).unwrap_err().code, "LIMIT");
        assert_eq!(read(&edge.replace(ty, SST_REL[1]), &table.replace(ns, SPREADSHEETML[1]), index)
            .unwrap_err().message, "Mismatched workbook and shared strings namespaces");
    }

    // Both public compatibility entry points see the same table, at their usual path.
    fn ordinal_book(strict: bool, table: &str, cells: &str) -> Vec<u8> {
        let edge = format!(r#"<p:Relationship Id="strings" Type="{}" Target="../tables/guide.xml"/>"#, SST_REL[strict as usize]);
        sst_target_book(strict, &edge, table, Some(table), cells)
    }

    #[test]
    fn picker_indexes_only_direct_string_items_including_the_empty_one() {
        // Authored values and saved indices of the shipped Calc guide. The extension,
        // rich/phonetic text and the empty C1 are derived, NOT in the shipped book.
        let guide = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.xlsx");
        let parsed = crate::preview_for_picker(guide, &mut || false).unwrap();
        let values = ["AllDoc reading plan", "Minutes", "Status", "Field guide", "15", "Read",
            "Research notes", "30", "Next", "Short story", "20", "Saved"];
        assert!(parsed.sections[0].blocks.iter().map(|b| b.text.as_str()).eq(values));
        let mut cells = String::new();
        for row in 0..4 {
            write!(cells, "<row r='{}'>", row + 1).unwrap();
            for (col, letter) in ["A", "B", "C"].into_iter().enumerate() {
                write!(cells, "<c r='{letter}{}' t='s'><v>{}</v></c>", row + 1, row * 3 + col).unwrap();
            }
            cells.push_str("</row>");
        }
        for strict in [false, true] {
            let ns = SPREADSHEETML[strict as usize];
            let mut table = format!(r#"<sst xmlns="{ns}" xmlns:i="urn:ignored" xmlns:m="{MC}" i:note="before" m:Ignorable="i" i:tail="after">
                <si><t>AllDoc reading plan</t></si>
                <j:opaque xmlns:j="urn:ignored"><si><t>NOT_A_SLOT</t></si></j:opaque>
                <si><r><rPr><b/></rPr><t>Min</t></r><i:t>audit</i:t><r><t>utes</t></r>
                    <rPh sb="0" eb="1"><t>reading</t></rPh></si><si><t/></si>"#);
            for value in &values[3..] { write!(table, "<si><t>{value}</t></si>").unwrap(); }
            table.push_str("</sst>");
            let book = ordinal_book(strict, &table, &cells);
            let doc = crate::preview_for_picker(&book, &mut || false).unwrap();
            assert!(!doc.truncated);
            assert_eq!(doc.sections[0].title, "Reading plan");
            assert!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).eq(
                values.iter().enumerate().filter(|(i, _)| *i != 2)
                    .map(|(i, v)| ((i / 3) as i32, (i % 3) as i32, *v))));
            for old in [crate::preview(&book, "", &mut || false), crate::preview_omitting_hidden_ooxml(&book, &mut || false)] {
                let old = old.unwrap();
                assert_eq!(old.sections[0].blocks[1].text, "NOT_A_SLOT");
                assert_eq!(old.sections[0].blocks[2].text, "Minauditutes");
            }
            let processed = table.replace("m:Ignorable=", "m:ProcessContent='i:opaque' m:Ignorable=");
            assert_eq!(crate::preview_for_picker(&ordinal_book(strict, &processed, &cells), &mut || false)
                .unwrap_err().code, "UNSUPPORTED");
        }
    }

    #[test]
    fn picker_refuses_unproved_sst_wrappers_and_bounds_visible_and_ignored_text() {
        let ns = SPREADSHEETML[0];
        let cells = "<row><c t='s'><v>0</v></c></row>";
        let book = |attrs: &str, body: &str| ordinal_book(false,
            &format!("<sst xmlns='{ns}' xmlns:x='urn:x' xmlns:m='{MC}' {attrs}>{body}</sst>"), cells);
        let error = |attrs: &str, body: &str| crate::preview_for_picker(&book(attrs, body), &mut || false).unwrap_err().code;
        for (attrs, body) in [
            ("", "<x:wrap><si><t>unknown</t></si></x:wrap>"),
            ("m:Ignorable='missing'", "<si/>"),
            ("m:Ignorable='x'", "<wrap xmlns=''><si/></wrap>"),
            ("m:Ignorable='x'", "<unbound:wrap><si/></unbound:wrap>"),
            ("m:Ignorable='x'", "<x:wrap xmlns:x='urn:other'><si/></x:wrap>"),
            ("m:Ignorable='x'", "<x:wrap m:ProcessContent='x:wrap'><si/></x:wrap>"),
            ("m:Ignorable='x'", "<si m:MustUnderstand='x'><t>unknown</t></si>"),
            ("", "<m:AlternateContent><m:Fallback><si/></m:Fallback></m:AlternateContent>"),
            ("m:Ignorable='x'", "<si><t>A<rPh><t>not an annotation here</t></rPh></t></si>"),
        ] { assert_eq!(error(attrs, body), "UNSUPPORTED", "{attrs} {body}"); }

        let part = "a".repeat(TEXT / 2 + 1);
        let oversized = format!("<si><r><t>{part}</t></r><x:wrap><si/></x:wrap><r><t>{part}</t></r></si>");
        assert_eq!(error("m:Ignorable='x'", &oversized), "LIMIT"); // reset only the old local-name counter
        let ghost = format!("<x:wrap><si><t>{}</t></si></x:wrap><si><t>ok</t></si>", "a".repeat(TEXT + 1));
        assert_eq!(error("m:Ignorable='x'", &ghost), "LIMIT"); // zero projected bytes from the oversized entry
        let slots = format!("<x:wrap>{}</x:wrap><si/>", "<si/>".repeat(65536));
        assert_eq!(error("m:Ignorable='x'", &slots), "LIMIT");
        let input = book("m:Ignorable='x'", &slots);
        let mut package = Package::open(&input, &mut Context::new(&mut || false)).unwrap();
        let mut checks = 0;
        assert_eq!(shared_strings(&mut package, "tables/guide.xml", Some(ns), &mut Context::new(&mut || {
            checks += 1; checks == 2 // stored-part charge first, then XML ticks inside the opaque subtree
        })).unwrap_err().code, "CANCELLED");
    }

    // Repack the known openpyxl sample in memory, changing only sheet1.xml.
    const INLINE_SAMPLE: &[u8] = include_bytes!("../../../app/src/androidTest/assets/office/sample.xlsx");
    fn edited_inline_sample(edit: impl FnOnce(String) -> String) -> Vec<u8> {
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        let mut zip = Package::open(INLINE_SAMPLE, &mut cx).unwrap();
        let sheet = "xl/worksheets/sheet1.xml";
        let mut parts = vec![(sheet, edit(String::from_utf8(zip.read(sheet, &mut cx).unwrap()).unwrap()))];
        for part in ["[Content_Types].xml", "_rels/.rels", "docProps/app.xml", "docProps/core.xml",
            "xl/workbook.xml", "xl/_rels/workbook.xml.rels", "xl/theme/theme1.xml", "xl/styles.xml"] {
            parts.push((part, String::from_utf8(zip.read(part, &mut cx).unwrap()).unwrap()));
        }
        stored_test_package(&parts.iter().map(|(name, body)| (*name, body.as_str())).collect::<Vec<_>>())
    }

    #[test]
    fn picker_reads_only_authored_inline_leaves_in_the_openpyxl_sheet() {
        let original = crate::preview_for_picker(INLINE_SAMPLE, &mut || false).unwrap();
        let values = [(0, 0, "Item"), (0, 1, "Amount"), (1, 0, "Reader"), (1, 1, "42"),
            (2, 0, "Renderer"), (2, 1, "7")];
        assert_eq!(original.sections[0].title, "Costs");
        assert!(!original.truncated && original.sections[0].blocks.iter()
            .map(|b| (b.row, b.column, b.text.as_str())).eq(values));

        let derived = edited_inline_sample(|s| s.replace("<worksheet ", &format!(
            "<worksheet xmlns:m='{MC}' xmlns:x='urn:inline-test' m:Ignorable='x' "))
            .replace("<t>Reader</t>", "<r><rPr><b/></rPr><t>Re<!--not body-->&#97;</t></r>\
                <r><t><![CDATA[der]]></t></r><x:note><t>audit</t></x:note>\
                <rPh sb='0' eb='2'><t>phonetic</t></rPh>")
            .replace("<t>Renderer</t>", "<t xml:space='preserve'> 帆_x000D_ </t>"));
        let picked = crate::preview_for_picker(&derived, &mut || false).unwrap();
        let mut expected = values;
        expected[4].2 = " 帆_x000D_ ";
        assert!(!picked.truncated && picked.sections[0].blocks.iter()
            .map(|b| (b.row, b.column, b.text.as_str())).eq(expected));
        for old in [crate::preview(&derived, "", &mut || false), crate::preview_omitting_hidden_ooxml(&derived, &mut || false)] {
            let old = old.unwrap();
            assert_eq!(old.sections[0].blocks[2].text, "Readeraudit");
        }
        let strict = sst_target_book(true, "", "", None,
            "<row><c t='inlineStr'><is/></c><c t='inlineStr'><is><r><t>_x000D_</t></r></is></c></row>");
        let strict = crate::preview_for_picker(&strict, &mut || false).unwrap();
        assert!(!strict.truncated && strict.sections[0].blocks.iter()
            .map(|b| (b.row, b.column, b.text.as_str())).eq([(0, 1, "_x000D_")]));
    }

    #[test]
    fn picker_refuses_ambiguous_inline_text_and_keeps_worksheet_truncation() {
        let book = |body: &str, row_scope: &str| edited_inline_sample(|s| s.replace("<worksheet ", &format!(
            "<worksheet xmlns:m='{MC}' xmlns:x='urn:inline-test' m:Ignorable='x' "))
            .replace("<row r=\"2\">", &format!("<row r=\"2\" {row_scope}>"))
            .replace("<is><t>Reader</t></is>", body));
        for (body, scope, code) in [
            ("<is/><is><t>extra</t></is>", "", "MALFORMED"),
            ("<v>audit</v>", "", "UNSUPPORTED"),
            ("<is><t>Reader</t><x:note xmlns:x='urn:other'><t>audit</t></x:note></is>", "", "UNSUPPORTED"),
            ("<is><t>Reader</t><x:note><t>audit</t></x:note></is>", "m:ProcessContent='x:note'", "UNSUPPORTED"),
        ] {
            assert_eq!(crate::preview_for_picker(&book(body, scope), &mut || false).unwrap_err().code, code);
        }
        // The same inherited directive alone cannot invalidate plain cells.
        let plain = crate::preview_for_picker(&book("<is><t>Reader</t></is>", "m:ProcessContent='x:note'"),
            &mut || false).unwrap();
        assert!(!plain.truncated && plain.sections[0].blocks[2].text == "Reader");

        // No Ignorable declaration for x. A required namespace cannot be waived
        // by finding a plain t or by an already-soft ProcessContent ancestor.
        let required = |at: &str, soft_row: bool| edited_inline_sample(|s| {
            let s = s.replace("<worksheet ", &format!("<worksheet xmlns:m='{MC}' xmlns:x='urn:required' xmlns:y='urn:optional' m:Ignorable='y' "));
            let s = s.replace(at, &format!("{at} m:MustUnderstand='x'"));
            if soft_row { s.replace("<row r=\"2\"", "<row r=\"2\" m:ProcessContent='y:note'") } else { s }
        });
        for (at, soft) in [("<worksheet", false), ("<row r=\"2\"", false),
            ("<c r=\"A2\"", false), ("<c r=\"A2\"", true)] {
            assert_eq!(crate::preview_for_picker(&required(at, soft), &mut || false).unwrap_err().code, "UNSUPPORTED");
        }
        // Numeric-only row between two inline rows: no enrollment or scope leak.
        let isolated = edited_inline_sample(|s| s.replace("<row r=\"2\">", &format!(
            "<row r='2' xmlns:m='{MC}' xmlns:x='urn:required' m:MustUnderstand='x'>"))
            .replace("<c r=\"A2\" t=\"inlineStr\"><is><t>Reader</t></is></c>", "<c r='A2'><v>8</v></c>"));
        let picked = crate::preview_for_picker(&isolated, &mut || false).unwrap();
        assert!(!picked.truncated && picked.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str()))
            .eq([(0, 0, "Item"), (0, 1, "Amount"), (1, 0, "8"), (1, 1, "42"), (2, 0, "Renderer"), (2, 1, "7")]));

        // Each token fits; the six visible bytes plus ignored bytes straddle the raw cell limit.
        for (n, truncated) in [(TEXT - 6, false), (TEXT - 5, true)] {
            let ghost = format!("<is><t>Reader</t><x:note><t>{}</t></x:note></is>", "a".repeat(n));
            let picked = crate::preview_for_picker(&book(&ghost, ""), &mut || false).unwrap();
            assert_eq!(picked.truncated, truncated);
            assert!(picked.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str()))
                .eq([(0, 0, "Item"), (0, 1, "Amount"), (1, 0, "Reader"), (1, 1, "42"), (2, 0, "Renderer"), (2, 1, "7")]));
        }

        // Split a non-fitting scalar and the next ASCII leaf from the prefix.
        let head = "a".repeat(TEXT - 1);
        let zip = edited_inline_sample(|s| s.replace("<t>Item</t>", &format!(
            "<r><t>{head}</t></r><r><t>😀</t></r><r><t>Z</t></r>")));
        let picked = crate::preview_for_picker(&zip, &mut || false).unwrap();
        assert!(picked.truncated);
        assert_eq!(picked.sections[0].blocks[0].text, head);
    }

    #[test]
    fn picker_decodes_writer_escapes_only_within_qualified_shared_text_leaves() {
        // GridCraft si_body/t_el protects an authored literal "_x0041_" and writes
        // an authored CR as "_x000D_". These package inputs are derived, not guide bytes.
        let cells = r#"<row r="2"><c r="B2" t="s"><v>0</v></c><c r="D2" t="s"><v>1</v></c>
            <c r="E2" t="s"><v>2</v></c><c r="F2" t="s"><v>3</v></c>
            <c r="G2" t="inlineStr"><is><t>inline_x000D_</t></is></c></row>"#;
        for strict in [false, true] {
            let ns = SPREADSHEETML[strict as usize];
            let table = format!(r#"<sst xmlns="{ns}" xmlns:i="urn:ignored" xmlns:m="{MC}" m:Ignorable="i">
                <si><t xml:space="preserve"> &#95;x005<![CDATA[F_x00]]>41_ &amp; a_x0&#48;0<![CDATA[D_]]>b </t></si>
                <si><r><t>literal:_x005f_x000D_;split:_x00</t></r><i:t>ghost_x000D_</i:t>
                    <r><t>0D_;split-protection:_x005F_</t></r><r><t>x0041_;cr:_x000d_</t></r>
                    <rPh sb="0" eb="1"><t>annotation_x000D_</t></rPh></si>
                <si/><si><t>Saved</t></si></sst>"#);
            let book = ordinal_book(strict, &table, cells);
            let doc = crate::preview_for_picker(&book, &mut || false).unwrap();
            assert!(!doc.truncated);
            assert_eq!(doc.sections[0].title, "Reading plan");
            assert!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).eq([
                (1, 1, " _x0041_ & a\rb "), (1, 3, "literal:_x000D_;split:_x000D_;split-protection:_x005F_x0041_;cr:\r"),
                (1, 5, "Saved"), (1, 6, "inline_x000D_"),
            ]));
            for old in [crate::preview(&book, "", &mut || false), crate::preview_omitting_hidden_ooxml(&book, &mut || false)] {
                assert_eq!(old.unwrap().sections[0].blocks[0].text, " _x005F_x0041_ & a_x000D_b ");
            }
        }
    }

    #[test]
    fn picker_preserves_other_xstring_units_and_charges_predecode_shared_bytes() {
        let cells = "<row><c t='s'><v>0</v></c></row>";
        let ns = SPREADSHEETML[0];
        let book = |items: &str| ordinal_book(false,
            &format!("<sst xmlns='{ns}' xmlns:x='urn:x' xmlns:m='{MC}' m:Ignorable='x'>{items}</sst>"), cells);
        let unchanged = "😀:_xD83D__xDE00_;_xD800_;_xDFFF_;_x0000_;_xFFFF_;_x0041_x000D_;_X000D_;_x000G_;_x005F_";
        // The overlapping literal spellings share '_'. Consuming the lookahead
        // would swallow the next protection; rescanning would turn literal CR text into CR.
        let zip = book(&format!("<si><t>{unchanged}|_x005F_x0041_x005F_x000D_|_x005F__x000D_|_x000D__x000D_</t></si>"));
        let doc = crate::preview_for_picker(&zip, &mut || false).unwrap();
        assert_eq!(doc.sections[0].blocks[0].text, format!("{unchanged}|_x0041_x000D_|_x005F_\r|\r\r"));
        let half = "_x000D_".repeat(TEXT / 14 + 1);
        for items in [
            // Ignored nested si resets the old local-name ledger, not the selected one.
            format!("<si><r><t>{half}</t></r><x:opaque><si/></x:opaque><r><t>{half}</t></r></si>"),
            format!("<x:opaque><si><t>{half}{half}</t></si></x:opaque><si><t>Saved</t></si>"),
        ] {
            let err = crate::preview_for_picker(&book(&items), &mut || false).unwrap_err();
            assert_eq!((err.code, err.message), ("LIMIT", "Shared string exceeds text limit"));
        }
    }

    fn typed_cache_book(rows: &str, strict: bool) -> Vec<u8> {
        let ns = SPREADSHEETML[strict as usize];
        let rel = if strict { "http://purl.oclc.org/ooxml/officeDocument/relationships" }
            else { "http://schemas.openxmlformats.org/officeDocument/2006/relationships" };
        let workbook = format!(r#"<workbook xmlns="{ns}" xmlns:r="{rel}">
            <sheets><sheet name="Values" sheetId="1" r:id="first"/>
            <sheet name="After" sheetId="2" r:id="second"/></sheets></workbook>"#);
        let first = format!(r#"<worksheet xmlns="{ns}" xmlns:x="urn:foreign" xmlns:mc="{MC}" mc:Ignorable="x">
            <sheetData>{rows}</sheetData></worksheet>"#);
        let second = format!(r#"<worksheet xmlns="{ns}"><sheetData>
            <row r="5"><c r="C5" t="inlineStr"><is><t>Next sheet</t></is></c></row>
            </sheetData></worksheet>"#);
        let shared = format!(r#"<sst xmlns="{ns}" count="1" uniqueCount="1"><si><t>Anchor &amp; rail</t></si></sst>"#);
        // Both style indexes are real, including the style-only cell's s=1.
        let styles = format!(r#"<styleSheet xmlns="{ns}"><fonts count="1"><font/></fonts>
            <fills count="2"><fill><patternFill patternType="none"/></fill>
                <fill><patternFill patternType="gray125"/></fill></fills>
            <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
            <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
            <cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
                <xf numFmtId="1" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/></cellXfs>
            <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>"#);
        let root_rels = format!(r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
            <Relationship Id="rId1" Type="{rel}/officeDocument" Target="xl/workbook.xml"/></Relationships>"#);
        let rels = format!(r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
            <Relationship Id="first" Type="{rel}/worksheet" Target="worksheets/first.xml"/>
            <Relationship Id="second" Type="{rel}/worksheet" Target="worksheets/second.xml"/>
            <Relationship Id="styles" Type="{rel}/styles" Target="styles.xml"/>
            <Relationship Id="shared" Type="{rel}/sharedStrings" Target="sharedStrings.xml"/></Relationships>"#);
        stored_test_package(&[
            ("[Content_Types].xml", r#"<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                <Override PartName="/xl/worksheets/first.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                <Override PartName="/xl/worksheets/second.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
                <Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>
                </Types>"#),
            ("_rels/.rels", &root_rels),
            ("xl/workbook.xml", &workbook),
            ("xl/_rels/workbook.xml.rels", &rels),
            ("xl/worksheets/first.xml", &first),
            ("xl/worksheets/second.xml", &second),
            ("xl/styles.xml", &styles),
            ("xl/sharedStrings.xml", &shared),
        ])
    }

    #[test]
    fn picked_xlsx_omits_only_absent_typed_caches_and_keeps_authored_coordinates() {
        let rows = r#"<row r="2">
            <c r="A2" t="s"><v>0</v></c>
            <c s="1" t="s"/>
            <c t="b"><f t="normal">A2="Anchor"</f></c>
            <c t="s"><f>IF(1=1,"Uncached","")</f></c>
            <c t="b"><f x:keep="yes">TRUE()</f><v>0</v></c><c t="b" x:keep="yes"><v>1</v></c><c><v>0</v></c>
            <c t="inlineStr"><is><t>Tail value</t></is></c>
            </row><row><c><v>42</v></c></row>"#;
        for strict in [false, true] {
            let bytes = typed_cache_book(rows, strict);
            let doc = crate::preview_for_picker(&bytes, &mut || false).unwrap();
            assert_eq!(doc.format, "XLSX");
            assert!(!doc.truncated);
            assert!(doc.sections.iter().map(|s| (s.source_ordinal(), s.title.as_str()))
                .eq([(Some(1), "Values"), (Some(2), "After")]));
            assert!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).eq([
                (1, 0, "Anchor & rail"), (1, 4, "FALSE"), (1, 5, "TRUE"),
                (1, 6, "0"), (1, 7, "Tail value"), (2, 0, "42"),
            ]));
            assert!(doc.sections[1].blocks.iter().map(|b| (b.row, b.column, b.text.as_str()))
                .eq([(4, 2, "Next sheet")]));
            assert_eq!(doc.warnings.iter().filter(|w|
                *w == "Formula cells show saved values; formulas are not recalculated.").count(), 1);

            assert_eq!(crate::preview(&bytes, "", &mut || false).unwrap_err().message, "Invalid shared string reference");
            assert_eq!(crate::preview_omitting_hidden_ooxml(&bytes, &mut || false).unwrap_err().message, "Invalid shared string reference");
        }
    }

    #[test]
    fn picked_xlsx_keeps_invalid_present_caches_and_unproved_absence_rejected() {
        for (cells, message) in [
            (r#"<c t="s"><v/></c>"#, "Invalid shared string reference"),
            (r#"<c t="s"><v> </v></c>"#, "Invalid shared string reference"),
            (r#"<c t="s"><v>0x</v></c>"#, "Invalid shared string reference"),
            (r#"<c t="s"><v>1</v></c>"#, "Missing shared string"),
            (r#"<c t="b"><f>TRUE()</f><v/></c>"#, "Invalid boolean cell"),
            (r#"<c t="b"><v> </v></c>"#, "Invalid boolean cell"),
            (r#"<c t="b"><v>2</v></c>"#, "Invalid boolean cell"),
            (r#"<c t="s"><x:v>0</x:v></c>"#, "Invalid typed worksheet value element"),
            (r#"<c t="s"><x:wrap><v>0</v></x:wrap></c>"#, "Invalid typed worksheet value element"),
            (r#"<c t="s"><v>0</v><v/></c>"#, "Invalid typed worksheet value element"),
            (r#"<c t="s"><v><x:wrap>0</x:wrap></v></c>"#, "Invalid typed worksheet value element"),
            (r#"<c t="s"><is><t>Not a cache</t></is></c>"#, "Invalid shared string reference"),
            (r#"<c t="s"><mc:AlternateContent/></c>"#, "Invalid shared string reference"),
            (r#"<c t="s"><x:f/></c>"#, "Invalid shared string reference"),
            (r#"<c bad:t="b" t="b"/>"#, "Invalid boolean cell"),
            (r#"<c x:t="b" t="b"/>"#, "Invalid boolean cell"),
            (r#"<c t="b"><f bad:whatever="x">TRUE()</f></c>"#, "Invalid boolean cell"),
            (r#"<c t="b"><f t="shared" si="0"/></c>"#, "Invalid boolean cell"),
            (r#"<c t="b"><f> </f></c>"#, "Invalid boolean cell"),
            (r#"<c t="s" s="not-a-style"/>"#, "Invalid shared string reference"),
            (r#"<x:c t="s"/>"#, "Invalid shared string reference"),
            (r#"<c x:t="s"/>"#, "Invalid shared string reference"),
            (r#"<c x:r="A2" t="s"/>"#, "Invalid shared string reference"),
            (r#"<c t="s">0</c>"#, "Invalid shared string reference"),
            (r#"<c r="A2" t="s"/><c r="A2"><v>5</v></c>"#, "Duplicate worksheet cell"),
        ] {
            let bytes = typed_cache_book(&format!("<row r='2'>{cells}</row>"), false);
            let error = crate::preview_for_picker(&bytes, &mut || false).unwrap_err();
            assert_eq!((error.code, error.message), ("MALFORMED", message), "{cells}");
        }
        for row in [r#"<x:row r="2"><c t="s"/></x:row>"#,
                    r#"<row bad:r="2" r="2"><c t="s"/></row>"#] {
            let bytes = typed_cache_book(row, false);
            assert_eq!(crate::preview_for_picker(&bytes, &mut || false).unwrap_err().message, "Invalid shared string reference");
        }
    }

    #[test]
    fn picked_xlsx_absence_requires_trusted_coordinate_provenance() {
        for rows in [
            r#"<row r="2"><c xmlns:r="D9" r="A2" t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><c xmlns:r="D9" t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><c xmlns:r="D9" r="A2"><v>6</v></c><c t="b"/><c><v>7</v></c></row>"#,
            r#"<row xmlns:r="8" r="1"><c><v>6</v></c></row><row><c t="b"/><c><v>7</v></c></row>"#,
            r#"<x:row/><row><c t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><x:row/><c t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><x:c><v>6</v></x:c><c t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><c r="D9" t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><c r="D9"><v>6</v></c><c t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><c xmlns:t="b" t="b"/><c><v>7</v></c></row>"#,
            r#"<row r="2"><c xmlns:s="urn:style" t="b"/><c><v>7</v></c></row>"#,
        ] {
            let bytes = typed_cache_book(rows, false);
            let error = crate::preview_for_picker(&bytes, &mut || false).unwrap_err();
            assert_eq!((error.code, error.message), ("MALFORMED", "Invalid boolean cell"), "{rows}");
        }
        for (rows, coordinate) in [
            (r#"<row><c t="b"/><c><v>7</v></c></row>"#, (0, 1)),
            (r#"<row r="2"><c r="A2" t="b"/><c><v>7</v></c></row>"#, (1, 1)),
            (r#"<row r="2"><c xmlns:r="D9" r="A2"><v>6</v></c><c r="A2" t="b"/><c><v>7</v></c></row>"#, (1, 1)),
            (r#"<x:row/><row r="2"><c t="b"/><c><v>7</v></c></row>"#, (1, 1)),
            (r#"<row r="2"><x:row/><c r="B2" t="b"/><c><v>7</v></c></row>"#, (1, 2)),
            (r#"<x:row/><row><c r="A2" t="b"/><c><v>7</v></c></row>"#, (1, 1)),
        ] {
            for strict in [false, true] {
                let bytes = typed_cache_book(rows, strict);
                let doc = crate::preview_for_picker(&bytes, &mut || false).unwrap();
                let last = doc.sections[0].blocks.last().unwrap();
                assert_eq!(((last.row, last.column), last.text.as_str()), (coordinate, "7"), "{rows}");
                assert!(!doc.truncated);
            }
        }
    }

    #[test]
    fn picked_xlsx_absence_requires_one_observed_sheet_data_stream() {
        let before = r#"<row r="9"><c><v>6</v></c></row></sheetData><sheetData>
            <row><c t="b"/><c><v>7</v></c></row>"#;
        let after = r#"<row r="2"><c t="b"/><c><v>6</v></c></row></sheetData><sheetData>
            <row><c><v>7</v></c></row>"#;
        for strict in [false, true] {
            for (rows, message) in [
                (before, "Invalid boolean cell"),
                (after, "Duplicate worksheet sheetData after typed cache omission"),
            ] {
                let bytes = typed_cache_book(rows, strict);
                let error = crate::preview_for_picker(&bytes, &mut || false).unwrap_err();
                assert_eq!((error.code, error.message), ("MALFORMED", message));
            }
            // A present-only sheet retains the old decoding and cursors,
            // not a blanket schema check for duplicate sheetData.
            let rows = before.replace(r#"<c t="b"/>"#, r#"<c t="b"><v>0</v></c>"#);
            let bytes = typed_cache_book(&rows, strict);
            let doc = crate::preview_for_picker(&bytes, &mut || false).unwrap();
            assert!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str()))
                .eq([(8, 0, "6"), (9, 0, "FALSE"), (9, 1, "7")]));
        }
    }

    #[test]
    fn picked_xlsx_absent_typed_caches_still_count_against_the_record_budget() {
        for (blanks, complete) in [(8191, true), (8192, false)] {
            let mut rows = format!(r#"<row r="1">{}<c><v>9</v></c></row>"#, r#"<c t="b"/>"#.repeat(blanks));
            if !complete {
                // The parser stops at the record cap and never sees this stream.
                rows.push_str("</sheetData><sheetData><row><c><v>7</v></c></row>");
            }
            let bytes = typed_cache_book(&rows, false);
            let doc = crate::preview_for_picker(&bytes, &mut || false).unwrap();
            assert_eq!(doc.truncated, !complete);
            assert_eq!(doc.warnings.iter().any(|w| w.contains("remaining worksheet data was not parsed")), !complete);
            if complete {
                assert!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).eq([(0, 8191, "9")]));
                assert_eq!(doc.sections.len(), 2);
            } else {
                assert_eq!(doc.sections.len(), 1);
                assert!(doc.sections[0].blocks.is_empty());
            }
        }
    }

    fn run_hyphen_docx(main: &str, relationships_ns: &str) -> Vec<u8> {
        let rels = format!(r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
            <Relationship Id="rId1" Type="{relationships_ns}/officeDocument" Target="word/document.xml"/>
            </Relationships>"#);
        stored_test_package(&[
            ("[Content_Types].xml", r#"<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Override PartName="/word/document.xml"
                    ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                </Types>"#),
            ("_rels/.rels", &rels),
            ("word/document.xml", main),
        ])
    }

    #[test]
    fn picked_docx_promotes_only_the_authored_direct_body_outline() {
        let guide = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.docx");
        let values = ["AllDoc field guide", "Five minutes outside. A notebook, a map, and a good place to read.",
            "Normal view scrolls from top to bottom. Present view shows one page at a time.\n", "Second page",
            "Keep a short reading list. Mark the ideas worth revisiting.", "Unicode: café, Ω, 日本, क्षि, 😀."];
        for (doc, picker) in [(crate::preview_for_picker(guide, &mut || false), true),
            (crate::preview(guide, "", &mut || false), false),
            (crate::preview_omitting_hidden_ooxml(guide, &mut || false), false)] {
            let doc = doc.unwrap();
            let [section] = doc.sections.as_slice() else { panic!("one Word body") };
            assert_eq!(section.title, "Document");
            assert!(!doc.truncated && section.blocks.iter().map(|b|
                (b.kind, b.level, b.text.as_str(), b.row, b.column)).eq(values.iter().enumerate().map(|(i, &t)| {
                    if picker && i == 0 { ("heading", 1, t, -1, -1) } else { ("paragraph", 0, t, -1, -1) }
                })));
        }

        // Derived Strict and Transitional packages, not alternate versions of the guide.
        for (ns, rel) in [(WORDPROCESSINGML[0], "http://schemas.openxmlformats.org/officeDocument/2006/relationships"),
            (WORDPROCESSINGML[1], "http://purl.oclc.org/ooxml/officeDocument/relationships")] {
            let props = [
                ("<a:pPr><a:outlineLvl a:val='5'/></a:pPr>", 6),
                ("<w:pPr><w:pStyle w:val='Heading3'/><w:outlineLvl w:val='0'/></w:pPr>", 3),
                ("<w:pPr><w:outlineLvl w:val='1'/><w:pPrChange w:id='1' w:author='Editor'><w:pPr><w:outlineLvl w:val='4'/></w:pPr></w:pPrChange></w:pPr>", 2),
                ("<w:pPr><w:pPrChange w:id='2' w:author='Editor'><w:pPr><w:outlineLvl w:val='0'/></w:pPr></w:pPrChange></w:pPr>", 0),
                ("<w:r/><w:pPr><w:outlineLvl w:val='0'/></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl w:val='0'/></w:pPr><w:pPr/>", 0),
                ("<w:pPr><w:outlineLvl w:val='0'/><w:outlineLvl w:val='1'/></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl w:val='0' a:val='0'/></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl bad:val='0'/></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl val='0'/></w:pPr>", 0),
                ("<w:pPr><x:outlineLvl w:val='0'/></w:pPr>", 0),
                ("<x:pPr><w:outlineLvl w:val='0'/></x:pPr>", 0),
                ("<w:pPr><w:outlineLvl w:val='0'><w:r/></w:outlineLvl></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl w:val='0'>1</w:outlineLvl></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl w:val='0x'/></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl w:val='6'/></w:pPr>", 0),
                ("<w:pPr><w:outlineLvl w:val='9'/></w:pPr>", 0),
            ];
            let mut main = format!("<w:document xmlns:w='{ns}' xmlns:a='{ns}' xmlns:x='urn:other'><w:body>");
            for (i, (p, _)) in props.iter().enumerate() {
                write!(main, "<w:p>{p}<w:r><w:t>Item {i}</w:t></w:r></w:p>").unwrap();
            }
            main.push_str("<w:p><w:r><w:t>Outside</w:t><w:pict><x:box><w:txbxContent>\
                <w:p><w:pPr><w:outlineLvl w:val='0'/></w:pPr><w:r><w:t>Inside</w:t></w:r></w:p>\
                </w:txbxContent></x:box></w:pict></w:r></w:p>\
                <w:p><w:pPr><w:outlineLvl w:val='0'/></w:pPr><w:r><w:pict><x:box><w:txbxContent>\
                <w:p><w:r><w:t>Box only</w:t></w:r></w:p></w:txbxContent></x:box></w:pict></w:r></w:p>\
                <w:p><w:pPr><w:outlineLvl w:val='0'/></w:pPr><w:r><w:t>Clean</w:t></w:r></w:p></w:body></w:document>");
            let doc = crate::preview_for_picker(&run_hyphen_docx(&main, rel), &mut || false).unwrap();
            let blocks = &doc.sections[0].blocks;
            assert!(!doc.truncated && blocks.len() == props.len() + 3);
            for (i, (b, (_, level))) in blocks.iter().zip(props).enumerate() {
                assert_eq!((b.level, b.kind), (level, if level > 0 { "heading" } else { "paragraph" }), "{i}");
                assert_eq!(b.text, format!("Item {i}"));
            }
            assert!(blocks[props.len()..].iter().map(|b| (b.kind, b.level, b.text.as_str())).eq([
                ("paragraph", 0, "Outside\nInside\n"), ("paragraph", 0, "Box only\n"), ("heading", 1, "Clean"),
            ]));
        }
    }

    #[test]
    fn packed_docx_run_hyphens_preserve_unicode_and_visibility() {
        for (namespace, other, relationships) in [
            (WORDPROCESSINGML[0], WORDPROCESSINGML[1], "http://schemas.openxmlformats.org/officeDocument/2006/relationships"),
            (WORDPROCESSINGML[1], WORDPROCESSINGML[0], "http://purl.oclc.org/ooxml/officeDocument/relationships"),
        ] {
            let main = format!(r#"<w:document xmlns:w="{namespace}" xmlns:a="{namespace}" xmlns:β="{namespace}" xmlns:mc="{MC}">
              <w:body>
                <w:p><w:r><w:t>café</w:t><a:noBreakHyphen/><w:t>au</w:t><β:softHyphen/><w:t>lait 🌿</w:t>
                  <w:tab/><w:t>tab</w:t><w:br/><w:t>break</w:t><w:cr/><w:t>end</w:t></w:r></w:p>
                <w:p><w:r><w:t>A</w:t></w:r>
                  <w:del w:id="1" w:author="Author"><w:r><w:delText>Deleted</w:delText><w:noBreakHyphen/></w:r></w:del>
                  <w:moveFrom w:id="2" w:author="Author"><w:r><w:t>Moved away</w:t><w:softHyphen/></w:r></w:moveFrom>
                  <w:r><w:rPr><a:vanish/></w:rPr><w:t>Hidden</w:t><w:noBreakHyphen/><w:softHyphen/></w:r>
                  <w:r><w:rPr><w:vanish w:val="false"/></w:rPr><w:t>B</w:t><w:softHyphen/><w:t>C</w:t></w:r>
                  <w:ins w:id="3" w:author="Author"><w:r><w:noBreakHyphen/><w:t>Insert</w:t></w:r></w:ins>
                  <w:moveTo w:id="4" w:author="Author"><w:r><w:softHyphen/><w:t>Here</w:t></w:r></w:moveTo>
                </w:p>
                <w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w="1800"/></w:tblGrid>
                  <w:tr><w:tc><w:p><w:r><w:t>Part</w:t><noBreakHyphen xmlns="{namespace}"></noBreakHyphen>
                    <w:t>number</w:t></w:r></w:p></w:tc></w:tr>
                </w:tbl>
                <w:p><w:r><w:t xml:space="preserve"> Plain-words U&#x2011;V X&#xAD;Y  </w:t></w:r></w:p>
                <w:p><w:r><w:t>One</w:t><mc:AlternateContent><mc:Choice Requires="w"><w:noBreakHyphen/>
                  <mc:AlternateContent><mc:Choice Requires="w"><w:t>Two</w:t><w:softHyphen/></mc:Choice>
                    <mc:Fallback><w:t>Skipped inner</w:t><w:noBreakHyphen/></mc:Fallback></mc:AlternateContent>
                  </mc:Choice><mc:Fallback><w:t>Skipped outer</w:t><w:softHyphen/></mc:Fallback>
                </mc:AlternateContent><w:t>Three</w:t></w:r></w:p>
              </w:body></w:document>"#);
            let input = run_hyphen_docx(&main, relationships);
            for decoded in [
                crate::preview_for_picker(&input, &mut || false),
                crate::preview(&input, "words.docx", &mut || false),
                crate::preview_omitting_hidden_ooxml(&input, &mut || false),
            ] {
                let doc = decoded.unwrap();
                assert_eq!(doc.format, "DOCX");
                assert!(!doc.truncated);
                let [section] = doc.sections.as_slice() else { panic!("expected one document section"); };
                assert!(section.blocks.iter().map(|b| (b.kind, b.row, b.column, b.text.as_str())).eq([
                    ("paragraph", -1, -1, "café\u{2011}au\u{ad}lait 🌿\ttab\nbreak\nend"),
                    ("paragraph", -1, -1, "AB\u{ad}C\u{2011}Insert\u{ad}Here"),
                    ("cell", 0, 0, "Part\u{2011}number"),
                    ("paragraph", -1, -1, " Plain-words U\u{2011}V X\u{ad}Y  "),
                    ("paragraph", -1, -1, "One\u{2011}Two\u{ad}Three"),
                ]));
            }

            // Malformed run placement and lookalike elements must not add
            // punctuation to the established permissive ordinary text path.
            let guards = format!(r#"<w:document xmlns:w="{namespace}" xmlns:q="{other}" xmlns:f="urn:foreign">
              <w:body>
                <w:p><w:noBreakHyphen/><f:r><w:softHyphen/></f:r><q:r><w:softHyphen/></q:r>
                  <w:r><w:rPr><w:noBreakHyphen/></w:rPr><f:noBreakHyphen/><q:softHyphen/>
                    <w:noBreakHyphen xmlns:w="urn:foreign"/><f:wrap><w:softHyphen/></f:wrap>
                    <f:AlternateContent><f:Choice><w:softHyphen/></f:Choice></f:AlternateContent>
                    <w:t>Ordinary.</w:t></w:r></w:p>
                <f:p><w:r><w:noBreakHyphen/><w:t>Foreign paragraph.</w:t></w:r></f:p>
                <w:p><w:r><w:rPr><w:vanish/></w:rPr><w:pict><f:box><w:txbxContent>
                  <w:p><w:r><w:softHyphen/><w:noBreakHyphen/><w:t>Hidden descendant</w:t></w:r></w:p>
                  </w:txbxContent></f:box></w:pict></w:r><w:r><w:t>Visible.</w:t></w:r></w:p>
              </w:body></w:document>"#);
            let input = run_hyphen_docx(&guards, relationships);
            let doc = crate::preview_for_picker(&input, &mut || false).unwrap();
            assert!(doc.sections[0].blocks.iter().map(|b| b.text.as_str())
                .eq(["Ordinary.", "Foreign paragraph.", "\nVisible."]));
        }
        assert!(!word_character_qname("x:other:softHyphen", "softHyphen"));
        assert!(!word_character_qname("9x:noBreakHyphen", "noBreakHyphen"));
    }

    fn direct_visibility_word(body: &str) -> Document {
        let source = format!(r#"<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
            xmlns:x="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:other="urn:other">
            <w:body>{body}</w:body></w:document>"#);
        word_xml(source.as_bytes(), &mut Context::new(&mut || false)).unwrap()
    }

    #[test]
    fn direct_hidden_word_runs_preserve_boolean_values_and_visible_spacing() {
        for value in ["", r#"w:val="true""#, r#"w:val="1""#, r#"w:val="on""#] {
            let doc = direct_visibility_word(&format!(r#"<w:p><w:r><w:t>Before </w:t></w:r>
                <w:r><w:rPr><w:vanish {value}/></w:rPr><w:t>hidden</w:t><w:tab/><w:br/></w:r>
                <w:r><w:t> after</w:t></w:r></w:p>"#));
            assert_eq!(doc.sections[0].blocks[0].text, "Before  after");
            assert!(!doc.truncated);
        }
        for value in ["false", "0", "off"] {
            let doc = direct_visibility_word(&format!(r#"<w:p><w:r><w:rPr><w:vanish w:val="{value}"/></w:rPr>
                <w:t>A</w:t><w:tab/><w:t>B</w:t><w:br/><w:t>C</w:t></w:r></w:p>"#));
            assert_eq!(doc.sections[0].blocks[0].text, "A\tB\nC");
        }
    }

    #[test]
    fn direct_word_visibility_resolves_namespaces_and_does_not_hide_neighbors() {
        let doc = direct_visibility_word(r#"<w:p>
            <w:r><w:rPr><other:vanish/></w:rPr><w:t>A</w:t></w:r>
            <w:r><w:rPr><x:vanish x:val="false"/></w:rPr><w:t>B</w:t></w:r>
            <w:r><w:rPr><w:vanish xmlns:w="urn:other"/></w:rPr><w:t>C</w:t></w:r>
            <w:r><w:rPr><x:vanish/></w:rPr><w:t>hidden</w:t></w:r>
            <w:r><w:t>D</w:t></w:r><w:r><w:rPr><w:rStyle w:val="UnresolvedStyle"/></w:rPr><w:t>E</w:t></w:r>
            </w:p><w:p><w:r><w:t>Next paragraph</w:t></w:r></w:p>"#);
        assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["ABCDE", "Next paragraph"]);
        assert!(!doc.truncated);

        let revisions = direct_visibility_word(r#"<w:p><w:r><w:t>A</w:t></w:r>
            <w:del><w:r><w:delText>old</w:delText><w:tab/><w:br/><w:cr/></w:r></w:del>
            <w:moveFrom><w:r><w:t>Moved</w:t><w:tab/><w:br/></w:r></w:moveFrom>
            <w:moveTo><w:r><w:t>Moved</w:t></w:r></w:moveTo>
            <w:ins><w:r><w:t>Inserted</w:t></w:r></w:ins>
            <x:del><w:r><w:t>alias deletion</w:t></w:r></x:del>
            <x:moveFrom><w:r><w:t>alias move</w:t></w:r></x:moveFrom>
            <other:del><w:r><w:t>Foreign</w:t></w:r></other:del>
            <other:moveFrom><w:r><w:t>Move</w:t></w:r></other:moveFrom>
            <w:del xmlns:w="urn:other"><x:r><x:t>Rebound</x:t></x:r></w:del>
            <w:r><w:t>Z</w:t></w:r></w:p>
            <w:del><w:p><w:r><w:t>deleted paragraph</w:t></w:r></w:p>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>deleted cell</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:del>
            <w:moveFrom><w:p><w:r><w:t>moved paragraph</w:t></w:r></w:p></w:moveFrom>
            <w:p><w:r><w:t>Next paragraph</w:t></w:r></w:p>"#);
        assert_eq!(revisions.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["AMovedInsertedForeignMoveReboundZ", "Next paragraph"]);
        assert!(!revisions.truncated);

        let strict = br#"<w:document xmlns:w="http://purl.oclc.org/ooxml/wordprocessingml/main">
            <w:body><w:p><w:del><w:r><w:t>old</w:t><w:br/></w:r></w:del>
            <w:moveFrom><w:r><w:t>moved</w:t></w:r></w:moveFrom>
            <w:moveTo><w:r><w:t>current</w:t></w:r></w:moveTo></w:p></w:body></w:document>"#;
        let doc = word_xml(strict, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks[0].text, "current");
        assert!(!doc.truncated);
        for revision in ["del", "moveFrom"] {
            let source = format!(r#"<w:{revision} xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                <w:p><w:r><w:t>Invalid root</w:t></w:r></w:p></w:{revision}>"#);
            let error = word_xml(source.as_bytes(), &mut Context::new(&mut || false)).unwrap_err();
            assert_eq!(error.code, "MALFORMED");
            assert_eq!(error.message, "Invalid Word document root");
        }
    }

    #[test]
    fn direct_hidden_word_runs_keep_cell_coordinates_and_text_limits() {
        let body = format!(r#"<w:tbl><w:tr><w:tc><w:p><w:r><w:rPr><w:vanish/></w:rPr><w:t>{}</w:t></w:r></w:p></w:tc>
            <w:tc><w:p><w:r><w:t>Visible</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"#, "x".repeat(TEXT + 16));
        let doc = direct_visibility_word(&body);
        assert_eq!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).collect::<Vec<_>>(),
            [(0, 0, ""), (0, 1, "Visible")]);
        assert!(!doc.truncated);

        for revision in ["del", "moveFrom"] {
            let body = format!(r#"<w:tbl><w:tr><w:tc><w:p><w:{revision}><w:r><w:t>{}</w:t>
                <w:tab/><w:br/></w:r></w:{revision}></w:p></w:tc>
                <w:tc><w:p><w:r><w:t>Visible</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"#, "x".repeat(TEXT + 16));
            let doc = direct_visibility_word(&body);
            assert_eq!(doc.sections[0].blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).collect::<Vec<_>>(),
                [(0, 0, ""), (0, 1, "Visible")]);
            assert!(!doc.truncated);
        }
    }

}
