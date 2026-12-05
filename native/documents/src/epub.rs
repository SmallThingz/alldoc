//! EPUB semantic chapters in OPF spine order. No CSS, scripts or external fetches.
use crate::{bad, limit, unsupported, Context, Document, ReflowImageKind, Result, TextBuffer,
    MAX_REFLOW_ALT_BYTES, MAX_REFLOW_IMAGE_BYTES, MAX_REFLOW_PICTURES};
use crate::epub_direction::Directions;
use crate::{
    office::path,
    package::Package,
    xml::{self, attr, Token, Xml},
};
use std::collections::{BTreeMap, BTreeSet, VecDeque};

// Static text retains searchable until-found content, but not ordinary hidden subtrees.
fn omitted(name: &str, attrs: &[(String, String)]) -> bool {
    matches!(name, "script" | "style" | "template" | "noscript")
        || attrs.iter().any(|(key, value)| key == "hidden" && !value.eq_ignore_ascii_case("until-found"))
}

fn ordinal(attrs: &[(String, String)], key: &str) -> Option<i64> {
    attr(attrs, key)?.trim().parse::<i32>().ok().map(i64::from)
}

const SPINE_WARNING: &str = "Book text follows the linear OPF spine; CSS, images, scripts, navigation-only items and page geometry are omitted.";
const SPINE_WITH_PICTURES_WARNING: &str = "Book text follows the linear OPF spine; CSS, scripts, navigation-only items and page geometry are omitted.";
const SPINE_WITH_JPEG_WARNING: &str = "Book text follows the linear OPF spine. The preview supports standalone local PNG and bounded 8-bit JPEG images. CSS, scripts, navigation-only items and page geometry are omitted.";
const PICTURE_WARNING: &str = "Some EPUB pictures were omitted. The preview supports standalone local PNG images within its limits.";
const PICTURE_WITH_JPEG_WARNING: &str = "Some EPUB pictures were omitted. The preview supports standalone local PNG and bounded 8-bit JPEG images.";
const PICTURE_INSPECTION_WARNING: &str = "Some EPUB picture markup could not be inspected. Text preview was retained.";

#[derive(Clone, Copy)]
struct PicturePart {
    kind: ReflowImageKind,
    within_encoded_bound: bool,
    density_opf_declaration: bool,
}

#[derive(Default)]
struct Pictures {
    parts: BTreeMap<String, PicturePart>,
    picker: bool,
    pending: Vec<AnchoredPicture>,
    omitted: bool,
    inspection_failed: bool,
}

struct Picture {
    start_index: usize,
    member: String,
    display_width: u32,
    kind: ReflowImageKind,
    alt: Option<Box<str>>,
}

struct AnchoredPicture {
    section: usize,
    before_block: usize,
    picture: Picture,
}

fn plain_attr<'a>(attrs: &'a [(String, String)], key: &str) -> Option<&'a str> {
    attrs.iter().find(|(name, _)| name == key).map(|(_, value)| value.as_str())
}

fn image_dimension(attrs: &[(String, String)], key: &str) -> Option<u32> {
    plain_attr(attrs, key)?.trim().parse().ok()
}

// Picker-only subset: explicit integral densities, bounded list, and only
// same-type manifest-local members. No companion is opened by this check.
const MAX_DENSITY_LIST_BYTES: usize = 1024;
const MAX_DENSITY: usize = 4;

fn density_relative_href(href: &str) -> bool {
    !href.is_empty() && !href.starts_with('/') && !href.as_bytes().iter().any(u8::is_ascii_whitespace)
        && !href.as_bytes().windows(3).any(|bytes| bytes.eq_ignore_ascii_case(b"%2f"))
}

fn density_member(part: &str, href: &str) -> Option<String> {
    if !density_relative_href(href) { return None; }
    path(part, href).ok()
}

fn fixed_one_x(
    list: &str, part: &str, source: &str, kind: ReflowImageKind,
    parts: &BTreeMap<String, PicturePart>,
) -> Option<()> {
    if list.len() > MAX_DENSITY_LIST_BYTES { return None; }
    let mut seen = [None; MAX_DENSITY];
    for entry in list.split(',') {
        let mut words = entry.split_ascii_whitespace();
        let member = density_member(part, words.next()?)?;
        let slot = match words.next()? {
            "1x" => 0, "2x" => 1, "3x" => 2, "4x" => 3, _ => return None,
        };
        if words.next().is_some() { return None; }
        let (canonical, declaration) = parts.get_key_value(&member)?;
        let canonical = canonical.as_str();
        if declaration.kind != kind || !declaration.within_encoded_bound
            || !declaration.density_opf_declaration || seen[slot].is_some()
            || seen.iter().flatten().any(|&prior| prior == canonical) {
            return None;
        }
        seen[slot] = Some(canonical);
    }
    (seen[0] == Some(source)).then_some(())
}

fn standalone_picture(
    attrs: &[(String, String)], part: &str, pictures: &Pictures, start_index: usize,
) -> Option<Picture> {
    let src = plain_attr(attrs, "src")?;
    if src.is_empty() || src.starts_with("//") { return None; }
    let srcset = plain_attr(attrs, "srcset");
    let member = match srcset {
        Some(_) if !pictures.picker => return None,
        Some(_) => density_member(part, src)?,
        None => path(part, src).ok()?,
    };
    let kind = pictures.parts.get(&member)?.kind;
    if let Some(list) = srcset { fixed_one_x(list, part, &member, kind, &pictures.parts)?; }
    let display_width = image_dimension(attrs, "width")
        .filter(|width| *width <= 4096).unwrap_or(0);
    let alt = if pictures.picker {
        plain_attr(attrs, "alt").filter(|value| value.len() <= MAX_REFLOW_ALT_BYTES).map(Box::<str>::from)
    } else { None };
    Some(Picture { start_index, member, display_width, kind, alt })
}

fn picture_parts(
    rootfile: &str, items: &BTreeMap<String, (String, String)>, package: &Package,
    picker: bool, cx: &mut Context,
) -> Result<BTreeMap<String, PicturePart>> {
    let mut declarations = BTreeMap::new();
    for (href, media) in items.values() {
        cx.check()?;
        if href.starts_with("//") { continue; }
        let Ok(member) = path(rootfile, href) else { continue; };
        let media = Some(media.as_str());
        // Check all previously considered aliases for MIME conflicts, even
        // if an alias cannot qualify a density list. None stays poisoned.
        declarations.entry(member).and_modify(|previous| {
            if *previous != media { *previous = None; }
        }).or_insert(media);
    }
    Ok(declarations.into_iter().filter_map(|(member, media)| {
        let kind = match media? {
            "image/png" => ReflowImageKind::Png,
            "image/jpeg" => ReflowImageKind::Jpeg,
            _ => return None,
        };
        if !package.has(&member) { return None; }
        // Metadata only. Ordinary src placements keep their existing read
        // and warning behavior; the density-list gate also checks companions.
        let within_encoded_bound = picker && package.has_bounded_image_part(&member, MAX_REFLOW_IMAGE_BYTES);
        Some((member, PicturePart { kind, within_encoded_bound, density_opf_declaration: false }))
    }).collect())
}

const MAX_DENSITY_OPF_BYTES: usize = 256 * 1024;

// This density subset accepts only ASCII namespace prefixes, not arbitrary
// XML QNames. In particular, local-tail tokenization cannot certify :item or
// a prefixed name with a second colon.
fn density_qname(raw: &str, local: &str) -> bool {
    match raw.split_once(':') {
        None => raw == local,
        Some((prefix, tail)) => {
            let mut prefix = prefix.bytes();
            tail == local
                && prefix.next().is_some_and(|first| first.is_ascii_alphabetic() || first == b'_')
                && prefix.all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
        }
    }
}

// Prove only the density exception. The established permissive OPF pass still
// owns document/text admission and MIME conflicts. On an incomplete optional
// scan, none of these positive receipts escape.
fn density_opf_members(
    source: &str, rootfile: &str, items: &BTreeMap<String, (String, String)>, cx: &mut Context,
) -> Result<BTreeSet<String>> {
    const OPF: &str = "http://www.idpf.org/2007/opf";
    const XML: &str = "http://www.w3.org/XML/1998/namespace";
    let mut xml = Xml::picker_namespaced(source);
    let mut saw_manifest = false;
    let mut manifest = false;
    let mut proven = BTreeSet::new();
    loop {
        match xml.next(cx)? {
            Token::Start(name, attrs) => {
                let unbased = || plain_attr(&attrs, "xml:base").is_none()
                    && xml.attr_in(&attrs, XML, "base").is_none();
                match (xml.depth(), name.as_str()) {
                    (1, "package") if density_qname(xml.start_qname(), "package")
                        && xml.element_in(OPF) && unbased() => {}
                    (1, _) => return Ok(BTreeSet::new()),
                    (2, "manifest") => {
                        // Count genuine manifests even if based. Never merge two.
                        if !density_qname(xml.start_qname(), "manifest") {
                            return Ok(BTreeSet::new());
                        }
                        manifest = false;
                        if xml.element_in(OPF) {
                            if saw_manifest { return Ok(BTreeSet::new()); }
                            saw_manifest = true;
                            manifest = unbased();
                        }
                    }
                    (3, "item") if manifest => {
                        if !density_qname(xml.start_qname(), "item") {
                            return Ok(BTreeSet::new());
                        }
                        if !xml.element_in(OPF) || !unbased() { continue; }
                        let (Some(id), Some(href), Some(media)) = (
                            plain_attr(&attrs, "id"), plain_attr(&attrs, "href"), plain_attr(&attrs, "media-type"),
                        ) else { continue; };
                        if !matches!(media, "image/png" | "image/jpeg") { continue; }
                        if items.get(id).is_some_and(|(h, m)| h.as_str() == href && m.as_str() == media) {
                            if let Some(member) = density_member(rootfile, href) { proven.insert(member); }
                        }
                    }
                    _ => {}
                }
            }
            Token::End(_) if xml.depth() == 1 => manifest = false,
            Token::Done => return Ok(proven),
            _ => {}
        }
    }
}

// Only a paragraph or figure with one direct image child and whitespace is a
// picture boundary here. The legacy parser still owns all text and block counts.
fn picture_slots(
    source: &str, part: &str, pictures: &Pictures,
    mut png_room: usize, mut jpeg_room: usize,
    image_count: &mut usize, cx: &mut Context,
) -> Result<Vec<Picture>> {
    let mut xml = Xml::xhtml_with_directions(source);
    let mut body_depth = None;
    let mut hidden_depth = None;
    let mut blocked_depth = None;
    let mut wrapper: Option<(usize, Option<Picture>)> = None;
    let mut start_index = 0;
    let mut has_base = false;
    let mut slots = Vec::new();
    loop {
        match xml.next(cx)? {
            Token::Start(n, attrs) => {
                start_index += 1;
                let depth = xml.depth();
                let xhtml = xml.xhtml_element();
                if xhtml && n == "base" && plain_attr(&attrs, "href").is_some() {
                    has_base = true;
                }
                if xhtml && n == "body" && depth == 2 {
                    body_depth = Some(depth);
                }
                let zero_sized_image = xhtml && n == "img" &&
                    (image_dimension(&attrs, "width") == Some(0) || image_dimension(&attrs, "height") == Some(0));
                if hidden_depth.is_some() || omitted(&n, &attrs) || plain_attr(&attrs, "hidden").is_some() || zero_sized_image {
                    wrapper = None;
                    if hidden_depth.is_none() { hidden_depth = Some(depth); }
                    continue;
                }
                if body_depth.is_some() && (xhtml && n == "img" || n == "svg") {
                    *image_count += 1;
                }
                let blocked = blocked_depth.is_some() || !xhtml
                    || attrs.iter().any(|(key, _)| matches!(key.as_str(), "style" | "xml:base"));
                if blocked {
                    if wrapper.is_some() { wrapper = None; }
                    if blocked_depth.is_none() { blocked_depth = Some(depth); }
                    continue;
                }
                if body_depth.is_none() { continue; }
                if let Some((parent, image)) = &mut wrapper {
                    if n == "img" && depth == *parent + 1 && image.is_none() {
                        *image = standalone_picture(&attrs, part, pictures, start_index);
                        if image.is_none() { wrapper = None; }
                    } else {
                        wrapper = None;
                    }
                }
                if matches!(n.as_str(), "p" | "figure") && (png_room > 0 || jpeg_room > 0) {
                    wrapper = Some((depth, None));
                }
            }
            Token::Text(text) => {
                if wrapper.is_some() && !text.bytes().all(|byte| matches!(byte, b' ' | b'\t' | b'\n' | b'\r')) {
                    wrapper = None;
                }
            }
            Token::End(_) => {
                let ended = xml.depth() + 1;
                if hidden_depth == Some(ended) { hidden_depth = None; }
                if blocked_depth == Some(ended) { blocked_depth = None; }
                if body_depth == Some(ended) { body_depth = None; }
                if wrapper.as_ref().is_some_and(|(depth, _)| *depth == ended) {
                    if let Some((_, Some(image))) = wrapper.take() {
                        let room = match image.kind {
                            ReflowImageKind::Png => &mut png_room,
                            ReflowImageKind::Jpeg => &mut jpeg_room,
                        };
                        if *room > 0 {
                            *room -= 1;
                            slots.push(image);
                        }
                    }
                }
            }
            Token::Done => {
                if has_base { slots.clear(); }
                return Ok(slots);
            }
        }
    }
}

// Only an implicit reversed start needs lookahead. Count direct items with the
// same XML/cancellation/work limits, once per chapter that uses this feature.
fn reversed_list_starts(source: &str, cx: &mut Context) -> Result<BTreeMap<usize, i64>> {
    let mut xml = Xml::xhtml(source);
    let (mut depth, mut start_index) = (0usize, 0usize);
    let mut skipped = 0usize;
    let mut lists: Vec<(usize, usize, bool, i64)> = Vec::new();
    let mut starts = BTreeMap::new();
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                depth += 1;
                start_index += 1;
                if skipped > 0 {
                    skipped += 1;
                    continue;
                }
                if omitted(&n, &a) {
                    skipped = 1;
                    continue;
                }
                if n == "li" {
                    if let Some((list_depth, _, _, count)) = lists.last_mut() {
                        if depth == *list_depth + 1 {
                            *count += 1;
                        }
                    }
                }
                if matches!(n.as_str(), "ol" | "ul") {
                    lists.push((depth, start_index,
                        n == "ol" && attr(&a, "reversed").is_some() && ordinal(&a, "start").is_none(), 0));
                }
            }
            Token::End(_) => {
                if skipped > 0 {
                    skipped -= 1;
                    depth -= 1;
                    continue;
                }
                if lists.last().is_some_and(|list| list.0 == depth) {
                    let (_, index, reversed, count) = lists.pop().unwrap();
                    if reversed {
                        starts.insert(index, count);
                    }
                }
                depth -= 1;
            }
            Token::Done => return Ok(starts),
            _ => {}
        }
    }
}

fn chapter(
    bytes: &[u8],
    doc: &mut Document,
    section: Option<usize>,
    mut pictures: Option<(&str, &mut Pictures)>,
    cx: &mut Context,
) -> Result<()> {
    let source = xml::source(bytes)?;
    let mut slots = Vec::new();
    if let Some((part, pictures)) = pictures.as_mut() {
        if source.contains("img") || source.contains("svg") {
            cx.check()?;
            // Optional namespace-aware recognition leaves the legacy XML event
            // budget and parser admission intact. Cancellation still propagates.
            let mut cancel = || cx.check().is_err();
            let mut image_count = 0;
            // Keep the same first eight PNG candidates the PNG-only reader considered.
            // JPEG candidates have a separate lookahead bound, not more placement room.
            let png_count = pictures.pending.iter()
                .filter(|item| item.picture.kind == ReflowImageKind::Png).count();
            let jpeg_count = pictures.pending.len() - png_count;
            match picture_slots(&source, *part, pictures,
                MAX_REFLOW_PICTURES - png_count, MAX_REFLOW_PICTURES - jpeg_count,
                &mut image_count, &mut Context::new(&mut cancel)) {
                Ok(found) => slots = found,
                Err(error) if error.code == "CANCELLED" => return Err(error),
                Err(_) => pictures.inspection_failed = true,
            }
            pictures.omitted |= image_count > slots.len();
        }
    }
    let mut slots = slots.into_iter().peekable();
    // Bare HTML5 doctype defines no external or internal entities. Other DTDs
    // remain rejected by the shared XML reader; no entity/resource resolution.
    let has_direction_markup = ["dir", "bdi", "bdo"].iter().any(|token| source.contains(token));
    let mut xml = if has_direction_markup { Xml::xhtml_with_directions(&source) } else { Xml::xhtml(&source) };
    let mut directions = Directions::default();
    let (mut root, mut body) = (false, false);
    let mut skipped = 0usize;
    let mut text = TextBuffer::default();
    let mut level = 0;
    let mut preformatted = 0usize;
    let mut pending_space = false;
    let mut space_direction = None;
    struct ListCounter {
        next: i64,
        step: i64,
    }
    let mut lists: Vec<Option<ListCounter>> = Vec::new();
    let mut item_markers: Vec<Option<String>> = Vec::new();
    let mut reversed_starts = None;
    let mut start_index = 0usize;
    fn begin_item(text: &mut TextBuffer, markers: &mut [Option<String>], truncated: &mut bool,
        directions: &mut Directions) {
        if let Some(marker) = markers.last_mut().and_then(Option::take) {
            directions.append(text, &marker, truncated, None);
        }
    }
    fn boundary(name: &str) -> bool {
        matches!(name, "p" | "div" | "li" | "pre" | "blockquote" |
            "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "td" | "th" |
            "dl" | "dt" | "dd" | "section" | "article" | "aside" | "header" |
            "footer" | "main" | "nav" | "figure" | "figcaption" | "address" |
            "table" | "caption" | "thead" | "tbody" | "tfoot" | "tr" |
            "ol" | "ul" | "hr" | "details" | "summary")
    }
    fn flush(doc: &mut Document, section: Option<usize>, text: &mut TextBuffer, level: i32,
        directions: &mut Directions) {
        // Prose whitespace is normalized while appending. Keep authored pre/br/NBSP edges.
        if !text.is_empty() {
            let before = section.map(|i| doc.sections[i].blocks.len());
            doc.push(
                section,
                if level > 0 { "heading" } else { "paragraph" },
                text.as_str(),
                -1,
                -1,
                level,
            );
            if let Some((index, before)) = section.zip(before) {
                if doc.sections[index].blocks.len() > before {
                    directions.finish_block(before, text.as_str());
                }
            }
        }
        text.clear();
    }
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                start_index += 1;
                if slots.peek().is_some_and(|picture| picture.start_index == start_index) {
                    let picture = slots.next().unwrap();
                    if let Some((_, pictures)) = pictures.as_mut() {
                        match section {
                            Some(section) if !doc.truncated => pictures.pending.push(AnchoredPicture {
                                section, before_block: doc.sections[section].blocks.len(), picture,
                            }),
                            _ => pictures.omitted = true,
                        }
                    }
                }
                if !root {
                    if n != "html" {
                        return Err(unsupported("EPUB spine item is not XHTML"));
                    }
                    root = true;
                }
                if skipped > 0 {
                    skipped += 1;
                    continue;
                }
                if omitted(&n, &a) {
                    skipped = 1;
                    continue;
                }
                if n == "body" {
                    body = true;
                }
                if body && boundary(&n) {
                    flush(doc, section, &mut text, level, &mut directions);
                    pending_space = false;
                    level = if n.len() == 2 && n.starts_with('h') {
                        n[1..].parse().unwrap_or(0)
                    } else {
                        0
                    };
                }
                if has_direction_markup {
                    let dir = a.iter().find(|(key, _)| key == "dir").map(|(_, value)| value.as_str());
                    directions.enter(&n, dir, xml.xhtml_element(), n == "html" || n == "body" || boundary(&n));
                }
                if body {
                    match n.as_str() {
                        "ol" => {
                            let reversed = attr(&a, "reversed").is_some();
                            let next = if let Some(start) = ordinal(&a, "start") {
                                start
                            } else if reversed {
                                if reversed_starts.is_none() {
                                    reversed_starts = Some(reversed_list_starts(&source, cx)?);
                                }
                                reversed_starts.as_ref().and_then(|counts| counts.get(&start_index))
                                    .copied().ok_or_else(|| bad("Missing EPUB list counter"))?
                            } else {
                                1
                            };
                            lists.push(Some(ListCounter { next, step: if reversed { -1 } else { 1 } }));
                        }
                        "ul" => lists.push(None),
                        "li" => {
                            let marker = if let Some(Some(counter)) = lists.last_mut() {
                                let number = ordinal(&a, "value").unwrap_or(counter.next);
                                counter.next = number + counter.step;
                                format!("{number}. ")
                            } else {
                                "• ".into()
                            };
                            item_markers.push(Some(marker));
                        }
                        _ => {}
                    }
                }
                if body && n == "pre" {
                    preformatted += 1;
                }
                if body && n == "br" {
                    pending_space = false;
                    begin_item(&mut text, &mut item_markers, &mut doc.truncated, &mut directions);
                    let inline = directions.inline();
                    directions.append(&mut text, "\n", &mut doc.truncated, inline);
                }
            }
            Token::Text(t) if body && skipped == 0 => {
                let inline = directions.inline();
                directions.observe(&t, cx)?;
                if preformatted > 0 {
                    if !t.is_empty() {
                        begin_item(&mut text, &mut item_markers, &mut doc.truncated, &mut directions);
                    }
                    directions.append(&mut text, &t, &mut doc.truncated, inline);
                } else {
                    for (i, c) in t.chars().enumerate() {
                        if i % 4096 == 0 {
                            cx.check()?;
                        }
                        if matches!(c, ' ' | '\t' | '\r' | '\n' | '\u{c}') {
                            if !pending_space { space_direction = inline; }
                            pending_space = !text.is_empty() && !text.ends_with('\n');
                        } else {
                            begin_item(&mut text, &mut item_markers, &mut doc.truncated, &mut directions);
                            if pending_space {
                                directions.append(&mut text, " ", &mut doc.truncated, space_direction);
                                pending_space = false;
                            }
                            directions.append(&mut text, c.encode_utf8(&mut [0; 4]), &mut doc.truncated, inline);
                        }
                    }
                }
            }
            Token::End(n) => {
                if skipped > 0 {
                    skipped -= 1;
                    continue;
                }
                if body && (boundary(&n) || n == "body") {
                    flush(doc, section, &mut text, level, &mut directions);
                    pending_space = false;
                    level = 0;
                }
                if body && n == "pre" {
                    preformatted = preformatted.saturating_sub(1);
                }
                if body && n == "li" {
                    item_markers.pop();
                }
                if body && matches!(n.as_str(), "ol" | "ul") {
                    lists.pop();
                }
                if n == "body" {
                    body = false;
                }
                if has_direction_markup { directions.exit(); }
            }
            Token::Done => break,
            _ => {}
        }
    }
    directions.finish(doc, section);
    Ok(())
}
fn read_picture(package: &Package, member: &str, cx: &mut Context) -> Result<Option<Vec<u8>>> {
    cx.check()?;
    let encoded = package.read_bounded(member, MAX_REFLOW_IMAGE_BYTES, cx);
    cx.check()?;
    match encoded {
        Ok(encoded) => Ok(Some(encoded)),
        Err(error) if error.code == "CANCELLED" => Err(error),
        Err(_) => Ok(None),
    }
}

pub fn parse(package: &mut Package, cx: &mut Context, picker: bool) -> Result<Document> {
    if !package.has("mimetype") || package.read("mimetype", cx)? != b"application/epub+zip" {
        return Err(unsupported("Unsupported book package type"));
    }
    if package.has("META-INF/encryption.xml") {
        return Err(unsupported(
            "EPUB encrypted or obfuscated resources are unsupported",
        ));
    }
    let data = package.read("META-INF/container.xml", cx)?;
    let source = xml::source(&data)?;
    let mut xml = Xml::new(&source);
    let mut rootfile = None;
    let mut root = false;
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                if !root {
                    if n != "container" {
                        return Err(bad("Invalid EPUB container root"));
                    }
                    root = true;
                }
                if n == "rootfile"
                    && attr(&a, "media-type") == Some("application/oebps-package+xml")
                    && rootfile.is_none()
                {
                    rootfile = Some(path(
                        "root",
                        attr(&a, "full-path").ok_or_else(|| bad("Missing EPUB rootfile path"))?,
                    )?);
                }
            }
            Token::Done => break,
            _ => {}
        }
    }
    let rootfile = rootfile.ok_or_else(|| unsupported("No supported EPUB package document"))?;
    let data = package.read(&rootfile, cx)?;
    let source = xml::source(&data)?;
    let mut xml = Xml::new(&source);
    let mut items = BTreeMap::new();
    let mut spine = vec![];
    let (mut root, mut manifest, mut in_spine) = (false, false, false);
    loop {
        match xml.next(cx)? {
            Token::Start(n, a) => {
                if !root {
                    if n != "package" {
                        return Err(bad("Invalid EPUB OPF root"));
                    }
                    root = true;
                }
                if n == "manifest" {
                    manifest = true;
                }
                if n == "spine" {
                    in_spine = true;
                }
                if manifest && n == "item" {
                    if items.len() == 4096 {
                        return Err(limit("EPUB manifest count exceeds bounds"));
                    }
                    let id = attr(&a, "id").ok_or_else(|| bad("Missing EPUB manifest ID"))?;
                    let href = attr(&a, "href").ok_or_else(|| bad("Missing EPUB item path"))?;
                    let media = attr(&a, "media-type").unwrap_or("");
                    if items
                        .insert(id.to_owned(), (href.to_owned(), media.to_owned()))
                        .is_some()
                    {
                        return Err(bad("Duplicate EPUB manifest ID"));
                    }
                }
                if in_spine && n == "itemref" && attr(&a, "linear") != Some("no") {
                    if spine.len() == 4096 {
                        return Err(limit("EPUB spine count exceeds bounds"));
                    }
                    spine.push(
                        attr(&a, "idref")
                            .ok_or_else(|| bad("Missing EPUB spine reference"))?
                            .to_owned(),
                    );
                }
            }
            Token::End(n) => {
                if n == "manifest" {
                    manifest = false;
                }
                if n == "spine" {
                    in_spine = false;
                }
            }
            Token::Done => break,
            _ => {}
        }
    }
    let mut doc = Document::new("EPUB");
    doc.warn(SPINE_WARNING);
    let mut pictures = Pictures {
        parts: picture_parts(&rootfile, &items, package, picker, cx)?,
        picker,
        ..Pictures::default()
    };
    if picker && data.len() <= MAX_DENSITY_OPF_BYTES && source.len() <= MAX_DENSITY_OPF_BYTES
        && pictures.parts.values().any(|part| part.within_encoded_bound) {
        // Use the OPF bytes already read above, and a separate bounded work
        // allowance so optional proof cannot exhaust the text parser's budget.
        let proof = {
            let mut cancel = || cx.check().is_err();
            density_opf_members(&source, &rootfile, &items, &mut Context::new(&mut cancel))
        };
        match proof {
            Ok(members) => for member in members {
                if let Some(part) = pictures.parts.get_mut(&member) { part.density_opf_declaration = true; }
            },
            Err(error) if error.code == "CANCELLED" => return Err(error),
            Err(_) => {} // Incomplete proof: only ordinary src placements remain eligible.
        }
        cx.check()?;
    }
    for (i, id) in spine.iter().take(64).enumerate() {
        let (href, media) = items
            .get(id)
            .ok_or_else(|| bad("Unresolved EPUB spine reference"))?;
        if media != "application/xhtml+xml" {
            return Err(unsupported("EPUB spine media type is unsupported"));
        }
        let part = path(&rootfile, href)?;
        let data = package.read(&part, cx)?;
        let section = doc.section(&format!("Chapter {}", i + 1), "document");
        chapter(&data, &mut doc, section, Some((&part, &mut pictures)), cx)?;
    }
    if spine.len() > 64 {
        doc.truncated = true;
    }
    // Required chapters already own their full expansion budget. Missing,
    // oversized and malformed optional resources can only omit pictures.
    // If a JPEG precedes a PNG, read the bounded PNG candidates first so JPEG
    // expansion cannot exhaust package capacity that the PNG reader could use.
    // Admission below still follows the original chapter and paragraph order.
    let first_jpeg = pictures.pending.iter().position(|item| item.picture.kind == ReflowImageKind::Jpeg);
    let mut prepared_pngs = if first_jpeg.is_some_and(|i| pictures.pending[i + 1..].iter()
        .any(|item| item.picture.kind == ReflowImageKind::Png)) {
        pictures.pending.iter().filter(|item| item.picture.kind == ReflowImageKind::Png)
            .map(|item| read_picture(package, &item.picture.member, cx))
            .collect::<Result<VecDeque<_>>>()?
    } else { VecDeque::new() };
    // Only this append-only PNG pass can prove the IDs won't be renumbered.
    // A name enters the small table only after bounded ZIP read/CRC and
    // successful resource admission from this immutable package.
    let reuse_png = picker && first_jpeg.is_none();
    let mut admitted: [Option<(String, usize)>; MAX_REFLOW_PICTURES] = Default::default();
    let mut admitted_len = 0;
    let mut has_picture = false;
    let mut considered_jpeg = false;
    for AnchoredPicture { section, before_block, picture } in pictures.pending {
        cx.check()?;
        let prior = admitted[..admitted_len].iter().flatten()
            .find_map(|(member, id)| (member == &picture.member).then_some(*id));
        if let Some(resource) = prior {
            if doc.can_place_reflow_picture(section, before_block, picture.display_width)
                && doc.reflow_fits(0, 0, false) {
                if let Some(image) = doc.reflow_images.get(resource).filter(|image| image.kind == ReflowImageKind::Png) {
                    if cx.charge_verified_package_bytes(image.encoded.len())? {
                        doc.push_reflow_placement(section, before_block, picture.display_width, resource, picture.alt);
                        continue;
                    }
                }
            }
        }
        let encoded = if picture.kind == ReflowImageKind::Png && !prepared_pngs.is_empty() {
            prepared_pngs.pop_front().unwrap()
        } else if doc.can_add_reflow_image() {
            read_picture(package, &picture.member, cx)?
        } else { None };
        let shown = encoded.is_some_and(|bytes|
            doc.add_reflow_image_with_alt(section, before_block, picture.display_width, picture.kind, bytes, picture.alt));
        if reuse_png && shown && prior.is_none() {
            let resource = doc.reflow_pictures.last().unwrap().resource;
            admitted[admitted_len] = Some((picture.member, resource));
            admitted_len += 1;
        }
        has_picture |= shown;
        pictures.omitted |= !shown;
        considered_jpeg |= picture.kind == ReflowImageKind::Jpeg;
    }
    let has_jpeg = doc.has_reflow_jpeg();
    if has_picture {
        if let Some(warning) = doc.warnings.iter_mut().find(|w| w.as_str() == SPINE_WARNING) {
            *warning = if has_jpeg { SPINE_WITH_JPEG_WARNING } else { SPINE_WITH_PICTURES_WARNING }.into();
        }
    }
    if pictures.omitted {
        doc.warn(if considered_jpeg { PICTURE_WITH_JPEG_WARNING } else { PICTURE_WARNING });
    }
    if pictures.inspection_failed { doc.warn(PICTURE_INSPECTION_WARNING); }
    Ok(doc)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picker_epub_keeps_spine_order_authored_whitespace_and_empty_chapter_distinct() {
        // Neither manifest order nor physical ZIP member order is reading order.
        let bytes = crate::office::tests::stored_test_package(&[
            ("mimetype", "application/epub+zip"),
            ("META-INF/container.xml", r#"<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                <rootfiles><rootfile full-path="OPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"#),
            ("OPS/book.opf", r#"<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:alldoc:test:spine</dc:identifier>
                <dc:title>Spine order</dc:title><dc:language>en</dc:language><meta property="dcterms:modified">2026-12-05T00:00:00Z</meta></metadata>
                <manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="empty" href="z.xhtml" media-type="application/xhtml+xml"/>
                <item id="after" href="a.xhtml" media-type="application/xhtml+xml"/>
                <item id="before" href="m.xhtml" media-type="application/xhtml+xml"/>
                <item id="appendix" href="appendix.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="before"/><itemref idref="appendix" linear="no"/>
                <itemref idref="empty"/><itemref idref="after"/></spine></package>"#),
            ("OPS/m.xhtml", concat!(r#"<html xmlns="http://www.w3.org/1999/xhtml"><head><title>First resource</title></head>
                <body><h1>First chapter</h1><pre>"#, " \t ", r#"</pre><p>   </p>
                <p id="later">Still in chapter one.</p></body></html>"#)),
            ("OPS/a.xhtml", r#"<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Last resource</title></head>
                <body><h2>Last chapter</h2><p>After the empty chapter.</p></body></html>"#),
            ("OPS/z.xhtml", r#"<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Empty resource</title></head><body/></html>"#),
            ("OPS/appendix.xhtml", r#"<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Appendix</title></head><body><p>Nonlinear appendix.</p></body></html>"#),
            ("OPS/nav.xhtml", r#"<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head><title>Navigation</title></head><body><nav epub:type="toc"><ol>
                <li><a href="m.xhtml">First</a><ol><li><a href="m.xhtml#later">Later in the first chapter</a></li></ol></li>
                <li><a href="appendix.xhtml">Appendix</a></li><li><a href="z.xhtml">Empty</a></li>
                <li><a href="a.xhtml">Last</a></li></ol></nav></body></html>"#),
        ]);
        let doc = crate::preview_for_picker(&bytes, &mut || false).unwrap();
        assert_eq!(doc.format, "EPUB");
        assert!(!doc.truncated);
        let [first, empty, last] = doc.sections.as_slice() else { panic!("expected three linear spine sections") };
        assert_eq!([first.title.as_str(), empty.title.as_str(), last.title.as_str()], ["Chapter 1", "Chapter 2", "Chapter 3"]);
        assert!(first.blocks.iter().map(|b| (b.kind, b.text.as_str())).eq([
            ("heading", "First chapter"), ("paragraph", " \t "), ("paragraph", "Still in chapter one."),
        ]));
        assert!(empty.blocks.is_empty());
        assert!(last.blocks.iter().map(|b| (b.kind, b.text.as_str())).eq([
            ("heading", "Last chapter"), ("paragraph", "After the empty chapter."),
        ]));
    }

    // Exact 16 × 16 PNG from the frozen EPUB picture fixture.
    const PNG: &[u8] = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR\0\0\0\x10\0\0\0\x10\x08\x02\0\0\0\x90\x91h6\
        \0\0\0!IDATx\x9ccx\xa1\xc9\x8d\x15q$\x9d\xc3\x8a\x18F5\xd0D\x03.\x09\\\x06\x8dj\xa0\x89\x06\0yH*\x10Q\xa7\x82N\
        \0\0\0\0IEND\xaeB\x60\x82";
    const JPEG: &[u8] = include_bytes!("../fixtures/reflow-checker.jpg");
    const PNG_ITEM: &str = "<item id='image' href='media/fixture.png' media-type='image/png'/>";
    const JPEG_ITEM: &str = "<item id='checker' href='media/reflow-checker.jpg' media-type='image/jpeg'/>";
    const SECOND_CHAPTER: &[u8] = b"<html><body><p>Second chapter.</p></body></html>";
    const JPEG_CAPABILITY: &str = "Reflow preview supports bounded standalone PNG and 8-bit grayscale or three-component JPEG pictures. Original layout, other drawings and embedded objects may be omitted.";
    const PNG_CAPABILITY: &str = "Reflow preview supports bounded standalone PNG pictures. Original layout, other drawings and embedded objects may be omitted.";
    const PNG_AFTER_JPEG_CHAPTER: &[u8] = b"<html><body><p>Before PNG.</p>\
        <p><img src='media/fixture.png' width='72'/></p><p>After PNG.</p></body></html>";

    fn book(first: &[u8], png: &[u8], cx: &mut Context) -> Result<Document> {
        book_with_chapters(first, SECOND_CHAPTER, png, cx)
    }

    fn book_with_chapters(first: &[u8], second: &[u8], png: &[u8], cx: &mut Context) -> Result<Document> {
        book_with_media(first, second, PNG_ITEM, &[("OPS/media/fixture.png", png)], cx)
    }

    fn book_with_media(
        first: &[u8], second: &[u8], image_manifest: &str, images: &[(&str, &[u8])], cx: &mut Context,
    ) -> Result<Document> {
        let local = epub_bytes(first, second, image_manifest, images);
        parse(&mut Package::open(&local, cx)?, cx, false)
    }

    fn test_opf(image_manifest: &str) -> String {
        format!("<package xmlns='http://www.idpf.org/2007/opf'><manifest>\
            <item id='first' href='chapters/first.xhtml' media-type='application/xhtml+xml'/>\
            <item id='second' href='second.xhtml' media-type='application/xhtml+xml'/>\
            {image_manifest}</manifest><spine><itemref idref='first'/><itemref idref='second'/></spine></package>")
    }

    fn epub_bytes(first: &[u8], second: &[u8], image_manifest: &str, images: &[(&str, &[u8])]) -> Vec<u8> {
        epub_bytes_with_opf(first, second, test_opf(image_manifest).as_bytes(), images, false)
    }

    fn epub_bytes_with_opf(first: &[u8], second: &[u8], opf: &[u8], images: &[(&str, &[u8])],
        deflate_png: bool) -> Vec<u8> {
        let required: [(&str, &[u8]); 5] = [
            ("mimetype", b"application/epub+zip"),
            ("META-INF/container.xml", b"<container><rootfile full-path='OPS/book.opf' media-type='application/oebps-package+xml'/></container>"),
            ("OPS/book.opf", opf),
            ("OPS/chapters/first.xhtml", first),
            ("OPS/second.xhtml", second),
        ];
        let count = ((required.len() + images.len()) as u16).to_le_bytes();
        let mut local = Vec::new();
        let mut directory = Vec::new();
        for (name, body) in required.into_iter().chain(images.iter().copied()) {
            let compressed;
            let (method, payload) = if deflate_png && name.ends_with(".png") {
                use std::io::Write;
                let mut encoder = flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::fast());
                encoder.write_all(body).unwrap();
                compressed = encoder.finish().unwrap();
                (8u16, compressed.as_slice())
            } else { (0, body) };
            let size = (body.len() as u32).to_le_bytes();
            let name_len = (name.len() as u16).to_le_bytes();
            let offset = (local.len() as u32).to_le_bytes();
            let mut header = [0; 30];
            header[..4].copy_from_slice(b"PK\x03\x04");
            header[8..10].copy_from_slice(&method.to_le_bytes());
            header[14..18].copy_from_slice(&crc32fast::hash(body).to_le_bytes());
            header[18..22].copy_from_slice(&(payload.len() as u32).to_le_bytes());
            header[22..26].copy_from_slice(&size);
            header[26..28].copy_from_slice(&name_len);
            local.extend_from_slice(&header);
            local.extend_from_slice(name.as_bytes());
            local.extend_from_slice(payload);
            let mut entry = [0; 46];
            entry[..4].copy_from_slice(b"PK\x01\x02");
            entry[6..32].copy_from_slice(&header[4..30]);
            entry[42..46].copy_from_slice(&offset);
            directory.extend_from_slice(&entry);
            directory.extend_from_slice(name.as_bytes());
        }
        let mut end = [0; 22];
        end[..4].copy_from_slice(b"PK\x05\x06");
        end[8..10].copy_from_slice(&count);
        end[10..12].copy_from_slice(&count);
        end[12..16].copy_from_slice(&(directory.len() as u32).to_le_bytes());
        end[16..20].copy_from_slice(&(local.len() as u32).to_le_bytes());
        local.extend_from_slice(&directory);
        local.extend_from_slice(&end);
        local
    }

    fn take<'a>(input: &mut &'a [u8], size: usize) -> &'a [u8] {
        let (value, rest) = (*input).split_at(size);
        *input = rest;
        value
    }

    fn wire_i32(input: &mut &[u8]) -> i32 {
        i32::from_be_bytes(take(input, 4).try_into().unwrap())
    }

    fn wire_string<'a>(input: &mut &'a [u8]) -> &'a str {
        let size = usize::try_from(wire_i32(input)).unwrap();
        std::str::from_utf8(take(input, size)).unwrap()
    }

    fn check_epub_wire_text(input: &mut &[u8], warnings: &[&str], chapters: &[&[&str]]) {
        assert_eq!(wire_string(input), "EPUB");
        assert_eq!(take(input, 1), b"\0"); // No excerpt.
        assert_eq!(wire_i32(input), warnings.len() as i32);
        for &warning in warnings { assert_eq!(wire_string(input), warning); }
        assert_eq!(wire_i32(input), chapters.len() as i32);
        for (i, blocks) in chapters.iter().enumerate() {
            assert_eq!(wire_string(input), format!("Chapter {}", i + 1));
            assert_eq!(wire_string(input), "document");
            assert_eq!(wire_i32(input), blocks.len() as i32);
            for &text in *blocks {
                assert_eq!(wire_string(input), "paragraph");
                assert_eq!(wire_string(input), text);
                assert_eq!((wire_i32(input), wire_i32(input), wire_i32(input)), (-1, -1, 0));
            }
        }
    }

    fn check_encoded_picture_table(input: &mut &[u8], resources: &[(u8, &[u8])], placements: &[[i32; 4]]) {
        assert_eq!(wire_i32(input), resources.len() as i32);
        for &(kind, bytes) in resources {
            assert_eq!(take(input, 1), &[kind]);
            assert_eq!((wire_i32(input), wire_i32(input)), (16, 16));
            assert_eq!(wire_i32(input), bytes.len() as i32);
            assert_eq!(take(input, bytes.len()), bytes);
        }
        assert_eq!(wire_i32(input), placements.len() as i32);
        for placement in placements {
            let actual: [i32; 4] = std::array::from_fn(|_| wire_i32(input));
            assert_eq!(actual, *placement);
        }
        assert!(input.is_empty());
    }

    #[test]
    fn epub_mixed_pictures_keep_exact_resources_and_ordered_independent_placements() {
        let first = "<html xmlns='http://www.w3.org/1999/xhtml'><body>\
            <p>Start 🌱.</p><p><img src='../media/fixture.png' width='32'/></p>\
            <figure><img src='../media/reflow-checker.jpg' width='96'/></figure>\
            <p>Middle.</p><p><img src='../media/./reflow-checker.jpg' width='48'/></p>\
            <p><img src='../media/reflow-checker.jpg' height='0'/></p>\
            <p hidden=''><img src='../media/reflow-checker.jpg'/></p><p>End.</p></body></html>";
        let second = b"<html><body><p>Second chapter.</p><p><img src='media/fixture.png'/></p></body></html>";
        let manifest = format!("{PNG_ITEM}{JPEG_ITEM}\
            <item id='checker-alias' href='./media/%72eflow-checker.jpg' media-type='image/jpeg'/>");
        let doc = book_with_media(first.as_bytes(), second, &manifest,
            &[("OPS/media/fixture.png", PNG), ("OPS/media/reflow-checker.jpg", JPEG)],
            &mut Context::new(&mut || false)).unwrap();
        assert!(doc.has_reflow_jpeg());
        assert!(doc.warnings.iter().any(|w| w == SPINE_WITH_JPEG_WARNING));
        assert!(!doc.warnings.iter().any(|w| matches!(w.as_str(),
            SPINE_WARNING | SPINE_WITH_PICTURES_WARNING | PICTURE_WARNING |
            PICTURE_WITH_JPEG_WARNING | PICTURE_INSPECTION_WARNING)));
        let wire = crate::encode(Ok(doc));
        let mut body = wire.strip_prefix(b"ZFD7\x01\0").unwrap();
        check_epub_wire_text(&mut body, &[JPEG_CAPABILITY, SPINE_WITH_JPEG_WARNING],
            &[&["Start 🌱.", "Middle.", "End."], &["Second chapter."]]);
        check_encoded_picture_table(&mut body, &[(1, PNG), (2, JPEG)],
            &[[0, 1, 32, 0], [0, 1, 96, 1], [0, 2, 48, 1], [1, 1, 0, 0]]);
    }

    #[test]
    fn epub_conflicting_normalized_manifest_declarations_stay_ineligible() {
        let first = b"<html><body><p>Before.</p><p><img src='../media/fixture.png'/></p>\
            <p><img src='../media/conflict.jpg'/></p>\
            <p>Inline <img src='../media/reflow-checker.jpg'/> prose.</p>\
            <p><img src='../media/reflow-checker.jpg'/></p><p>After.</p></body></html>";
        let manifest = format!("{PNG_ITEM}{JPEG_ITEM}\
            <item id='other-media' href='media/%66ixture.png' media-type='image/gif'/>\
            <item id='z-png-alias' href='media/./fixture.png' media-type='image/png'/>\
            <item id='a-conflict' href='media/conflict.jpg' media-type='image/png'/>\
            <item id='z-conflict' href='./media/conflict.jpg' media-type='image/jpeg'/>");
        let doc = book_with_media(first, SECOND_CHAPTER, &manifest, &[
            ("OPS/media/fixture.png", PNG), ("OPS/media/conflict.jpg", JPEG),
            ("OPS/media/reflow-checker.jpg", JPEG),
        ], &mut Context::new(&mut || false)).unwrap();
        assert!(doc.warnings.iter().any(|w| w == PICTURE_WITH_JPEG_WARNING));
        assert!(!doc.warnings.iter().any(|w| w == PICTURE_WARNING));
        let wire = crate::encode(Ok(doc));
        let mut body = wire.strip_prefix(b"ZFD7\x01\0").unwrap();
        check_epub_wire_text(&mut body, &[JPEG_CAPABILITY, SPINE_WITH_JPEG_WARNING, PICTURE_WITH_JPEG_WARNING],
            &[&["Before.", "Inline prose.", "After."], &["Second chapter."]]);
        check_encoded_picture_table(&mut body, &[(2, JPEG)], &[[0, 2, 0, 0]]);
    }

    #[test]
    fn epub_unsupported_jpeg_profile_preserves_ordinary_wire_and_prose() {
        let first = b"<html><body><p>Before.</p><p><img src='../media/reflow-checker.jpg'/></p>\
            <p>After.</p></body></html>";
        let mut progressive = JPEG.to_vec();
        let frame = JPEG.windows(5).position(|bytes| bytes == b"\xff\xc0\0\x11\x08").unwrap();
        progressive[frame + 1] = 0xc2;
        let doc = book_with_media(first, SECOND_CHAPTER, JPEG_ITEM,
            &[("OPS/media/reflow-checker.jpg", &progressive)], &mut Context::new(&mut || false)).unwrap();
        assert!(!doc.has_reflow_jpeg());
        assert!(doc.warnings.iter().any(|w|
            w == "Some JPEG pictures were omitted because their encoding or metadata is unsupported."));
        assert!(!doc.warnings.iter().any(|w| w == SPINE_WITH_JPEG_WARNING));
        let wire = crate::encode(Ok(doc));
        let mut body = wire.strip_prefix(b"ZFD1\0").unwrap();
        check_epub_wire_text(&mut body, &[
            "Text and structure preview; page layout, drawings and embedded objects are omitted.",
            SPINE_WARNING,
            "Some JPEG pictures were omitted because their encoding or metadata is unsupported.",
            "Some EPUB pictures were omitted. The preview supports standalone local PNG and bounded 8-bit JPEG images.",
        ], &[&["Before.", "After."], &["Second chapter."]]);
        assert!(body.is_empty());
    }

    fn jpeg_chapter(images: &str) -> String {
        format!("<html><body><p>Before JPEG.</p>{images}<p>After JPEG.</p></body></html>")
    }

    fn repeated_jpegs() -> String {
        let images: String = (32..40).map(|width|
            format!("<p><img src='../media/reflow-checker.jpg' width='{width}'/></p>")).collect();
        jpeg_chapter(&images)
    }

    #[test]
    fn epub_eight_rejected_jpegs_leave_the_later_png_and_its_anchor() {
        let first = repeated_jpegs();
        let manifest = format!("{PNG_ITEM}{JPEG_ITEM}");
        let mut rejected = JPEG.to_vec();
        let frame = JPEG.windows(5).position(|bytes| bytes == b"\xff\xc0\0\x11\x08").unwrap();
        rejected[frame + 1] = 0xc2;
        let images: [(&str, &[u8]); 2] = [
            ("OPS/media/reflow-checker.jpg", &rejected), ("OPS/media/fixture.png", PNG),
        ];
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        book_with_media(first.as_bytes(), PNG_AFTER_JPEG_CHAPTER, &manifest, &[], &mut cx).unwrap();
        let required_bytes = cx.inflated;
        // At the second budget, the PNG can still use the last package bytes
        // that a preceding JPEG read would have exhausted.
        for (already_inflated, expected_profile_warning) in [
            (0, true), (32 * 1024 * 1024 - required_bytes - PNG.len(), false),
        ] {
            let mut cx = Context::new(&mut cancel);
            cx.inflated = already_inflated;
            let doc = book_with_media(first.as_bytes(), PNG_AFTER_JPEG_CHAPTER, &manifest, &images, &mut cx).unwrap();
            assert!(!doc.has_reflow_jpeg());
            let mut warnings = vec![PNG_CAPABILITY, SPINE_WITH_PICTURES_WARNING];
            if expected_profile_warning {
                warnings.push("Some JPEG pictures were omitted because their encoding or metadata is unsupported.");
            }
            warnings.push(PICTURE_WITH_JPEG_WARNING);
            let wire = crate::encode(Ok(doc));
            let mut body = wire.strip_prefix(b"ZFD6\x01\0").unwrap();
            check_epub_wire_text(&mut body, &warnings, &[
                &["Before JPEG.", "After JPEG."], &["Before PNG.", "After PNG."],
            ]);
            assert_eq!(wire_i32(&mut body), 1);
            assert_eq!(wire_i32(&mut body), PNG.len() as i32);
            assert_eq!(take(&mut body, PNG.len()), PNG);
            assert_eq!(wire_i32(&mut body), 1);
            let placement: [i32; 4] = std::array::from_fn(|_| wire_i32(&mut body));
            assert_eq!(placement, [1, 1, 72, 0]);
            assert!(body.is_empty());
        }
    }

    fn jpeg_with_incomplete_entropy() -> Vec<u8> {
        let scan = JPEG.windows(2).position(|bytes| bytes == b"\xff\xda").unwrap();
        let header_len = u16::from_be_bytes(JPEG[scan + 2..scan + 4].try_into().unwrap()) as usize;
        let mut jpeg = JPEG[..scan + 2 + header_len].to_vec();
        // Preserve the admitted baseline envelope with an incomplete 16 × 16 scan.
        jpeg.extend_from_slice(b"\0\xff\xd9");
        jpeg
    }

    fn check_png_priority_wire(doc: Document, resources: &[(u8, &[u8])], placements: &[[i32; 4]]) {
        let warning = doc.warnings.get(2).expect("JPEG displacement warning").clone();
        assert!(warning.contains("JPEG") && warning.contains("omitted"), "{warning}");
        let wire = crate::encode(Ok(doc));
        let mut body = wire.strip_prefix(b"ZFD7\x01\0").unwrap();
        check_epub_wire_text(&mut body, &[JPEG_CAPABILITY, SPINE_WITH_JPEG_WARNING, &warning], &[
            &["Before JPEG.", "After JPEG."], &["Before PNG.", "After PNG."],
        ]);
        check_encoded_picture_table(&mut body, resources, placements);
    }

    #[test]
    fn epub_eight_header_admitted_jpegs_leave_a_placement_for_png() {
        let jpeg = jpeg_with_incomplete_entropy();
        let doc = book_with_media(repeated_jpegs().as_bytes(), PNG_AFTER_JPEG_CHAPTER,
            &format!("{PNG_ITEM}{JPEG_ITEM}"),
            &[("OPS/media/reflow-checker.jpg", &jpeg), ("OPS/media/fixture.png", PNG)],
            &mut Context::new(&mut || false)).unwrap();
        let mut placements: Vec<_> = (32..39).map(|width| [0, 1, width, 0]).collect();
        placements.push([1, 1, 72, 1]);
        check_png_priority_wire(doc, &[(2, &jpeg), (1, PNG)], &placements);
    }

    #[test]
    fn epub_png_reclaims_aggregate_bytes_from_header_admitted_jpegs() {
        let short_jpeg = jpeg_with_incomplete_entropy();
        let padding = MAX_REFLOW_IMAGE_BYTES - short_jpeg.len();
        let after_jfif = 4 + u16::from_be_bytes(short_jpeg[4..6].try_into().unwrap()) as usize;
        let jpegs: Vec<_> = (0..4u8).map(|value| {
            let mut jpeg = short_jpeg[..after_jfif].to_vec();
            for size in [padding / 2, padding - padding / 2] {
                jpeg.extend_from_slice(b"\xff\xfe");
                jpeg.extend_from_slice(&((size - 2) as u16).to_be_bytes());
                jpeg.resize(jpeg.len() + size - 4, value);
            }
            jpeg.extend_from_slice(&short_jpeg[after_jfif..]);
            assert_eq!(jpeg.len(), MAX_REFLOW_IMAGE_BYTES);
            jpeg
        }).collect();
        let mut manifest = PNG_ITEM.to_owned();
        let mut occurrences = String::new();
        let mut images = vec![("OPS/media/fixture.png", PNG)];
        let names = ["OPS/media/0.jpg", "OPS/media/1.jpg", "OPS/media/2.jpg", "OPS/media/3.jpg"];
        for (i, jpeg) in jpegs.iter().enumerate() {
            manifest.push_str(&format!("<item id='jpeg{i}' href='media/{i}.jpg' media-type='image/jpeg'/>"));
            occurrences.push_str(&format!("<p><img src='../media/{i}.jpg'/></p>"));
            images.push((names[i], jpeg.as_slice()));
        }
        let doc = book_with_media(jpeg_chapter(&occurrences).as_bytes(), PNG_AFTER_JPEG_CHAPTER,
            &manifest, &images, &mut Context::new(&mut || false)).unwrap();
        check_png_priority_wire(doc, &[(2, &jpegs[0]), (2, &jpegs[1]), (2, &jpegs[2]), (1, PNG)],
            &[[0, 1, 0, 0], [0, 1, 0, 1], [0, 1, 0, 2], [1, 1, 72, 3]]);
    }

    #[test]
    fn epub_suppressed_jpeg_keeps_the_png_only_omission_wire() {
        let png_only = b"<html><body><p>Before.</p><p><img src='../media/fixture.png'/></p>\
            <p>After.</p></body></html>";
        let with_suppressed_jpeg = b"<html><body><p>Before.</p><p><img src='../media/fixture.png'/></p>\
            <p><img src='../media/reflow-checker.jpg' hidden=''/></p>\
            <p><img src='../media/reflow-checker.jpg' height='0'/></p><p>After.</p></body></html>";
        let bad_png = b"not a PNG";
        let baseline = book(png_only, bad_png, &mut Context::new(&mut || false)).unwrap();
        assert!(baseline.warnings.iter().any(|w| w == PICTURE_WARNING));
        let doc = book_with_media(with_suppressed_jpeg, SECOND_CHAPTER, &format!("{PNG_ITEM}{JPEG_ITEM}"),
            &[("OPS/media/fixture.png", bad_png), ("OPS/media/reflow-checker.jpg", JPEG)],
            &mut Context::new(&mut || false)).unwrap();
        assert_eq!(crate::encode(Ok(doc)), crate::encode(Ok(baseline)));
    }

    #[test]
    fn epub_incomplete_picture_inspection_preserves_prose_and_another_chapters_picture() {
        // The reserved prefix binding fails only the optional namespace-aware scan.
        let first = b"<html xmlns:xml='urn:wrong'><body><p>First chapter.</p>\
            <p><img src='../media/fixture.png'/></p></body></html>";
        let second = b"<html><body><p>Second chapter.</p>\
            <p><img src='media/fixture.png' width='96'/></p></body></html>";
        let doc = book_with_chapters(first, second, PNG, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks.len(), 1);
        assert_eq!(doc.sections[0].blocks[0].text, "First chapter.");
        assert_eq!(doc.sections[1].blocks.len(), 1);
        assert_eq!(doc.sections[1].blocks[0].text, "Second chapter.");
        assert!(!doc.truncated);
        assert!(doc.warnings.iter().any(|w| w == PICTURE_INSPECTION_WARNING));
        assert!(!doc.warnings.iter().any(|w| w == PICTURE_WARNING || w == SPINE_WARNING));
        let wire = crate::encode(Ok(doc));
        assert_eq!(&wire[..4], b"ZFD6");
        assert_eq!(wire.windows(PNG.len()).filter(|bytes| *bytes == PNG).count(), 1);
        // One placement in the second section, before block 1, with resource index 0.
        let placement: Vec<u8> = [1i32, 1, 1, 96, 0].into_iter().flat_map(i32::to_be_bytes).collect();
        assert!(wire.ends_with(&placement));
    }

    #[test]
    fn epub_standalone_pictures_keep_paragraph_anchors_and_original_bytes() {
        let source = b"<html xmlns='http://www.w3.org/1999/xhtml'><body><p>Before.</p>\
            <p> <img src='../media/fixture.png' width='96'/> </p>\
            <figure><img src='../media/fixture.png' width='48'/></figure>\
            <p>After.</p><p><img src='../media/fixture.png'/></p></body></html>";
        let mut pictures = Pictures {
            parts: BTreeMap::from([("OPS/media/fixture.png".into(),
                PicturePart { kind: ReflowImageKind::Png, within_encoded_bound: true,
                    density_opf_declaration: true })]),
            ..Pictures::default()
        };
        let mut chapter_doc = Document::new("EPUB");
        let section = chapter_doc.section("Chapter 1", "document");
        chapter(source, &mut chapter_doc, section, Some(("OPS/chapters/first.xhtml", &mut pictures)),
            &mut Context::new(&mut || false)).unwrap();
        assert_eq!(pictures.pending.iter().map(|p| (p.section, p.before_block, p.picture.display_width,
            p.picture.member.as_str())).collect::<Vec<_>>(), [
                (0, 1, 96, "OPS/media/fixture.png"),
                (0, 1, 48, "OPS/media/fixture.png"),
                (0, 2, 0, "OPS/media/fixture.png"),
            ]);
        let doc = book(source, PNG, &mut Context::new(&mut || false)).unwrap();
        assert_eq!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(), ["Before.", "After."]);
        assert_eq!(doc.sections[1].blocks[0].text, "Second chapter.");
        assert!(doc.warnings.iter().any(|w| w == SPINE_WITH_PICTURES_WARNING));
        assert!(!doc.warnings.iter().any(|w| w == SPINE_WARNING));
        assert!(!doc.warnings.iter().any(|w| w == PICTURE_WARNING));
        let wire = crate::encode(Ok(doc));
        let mut body = wire.strip_prefix(b"ZFD6\x01\0").unwrap();
        check_epub_wire_text(&mut body, &[
            "Reflow preview supports bounded standalone PNG pictures. Original layout, other drawings and embedded objects may be omitted.",
            "Book text follows the linear OPF spine; CSS, scripts, navigation-only items and page geometry are omitted.",
        ], &[&["Before.", "After."], &["Second chapter."]]);
        let mut table: Vec<u8> = [1i32, PNG.len() as i32].into_iter().flat_map(i32::to_be_bytes).collect();
        table.extend_from_slice(PNG);
        table.extend([3i32, 0, 1, 96, 0, 0, 1, 48, 0, 0, 2, 0, 0]
            .into_iter().flat_map(i32::to_be_bytes));
        assert_eq!(body, table.as_slice());
    }

    #[test]
    fn epub_authored_image_alt_is_bounded_and_owned_by_each_placement() {
        let oversized = "é".repeat(MAX_REFLOW_ALT_BYTES / 2 + 1);
        let source = format!(r#"<html xmlns="http://www.w3.org/1999/xhtml"
            xmlns:other="urn:other"><body><p>Before.</p>
            <p><img src="../media/fixture.png" alt="Deck &amp; rail"/></p>
            <figure><img src="../media/./%66ixture.png" width="96" alt="Cabin"/></figure>
            <p><img src="../media/fixture.png" other:alt="Not the authored attribute"/></p>
            <p><img src="../media/fixture.png" alt=""/></p>
            <p><img src="../media/fixture.png" alt="{oversized}"/></p>
            <p>After.</p><p><img src="../media/fixture.png" alt="Stern"/></p>
            </body></html>"#);
        let images = [("OPS/media/fixture.png", PNG)];
        let bytes = epub_bytes_with_opf(source.as_bytes(), SECOND_CHAPTER,
            test_opf(PNG_ITEM).as_bytes(), &images, true);
        let run = |bytes: &[u8], picker, initial_charge| {
            let mut cancel = || false;
            let mut cx = Context::new(&mut cancel);
            cx.inflated = initial_charge;
            let mut package = Package::open(bytes, &mut cx).unwrap();
            let doc = parse(&mut package, &mut cx, picker).unwrap();
            (doc, cx.deflate_starts, cx.inflated)
        };
        let (legacy, old_deflates, old_charge) = run(&bytes, false, 0);
        let (picker, new_deflates, new_charge) = run(&bytes, true, 0);
        assert_eq!((old_deflates, new_deflates), (6, 1));
        assert_eq!(old_charge, new_charge);
        let placements: Vec<_> = picker.reflow_pictures().map(|p| {
            assert_eq!(p.encoded, PNG);
            (p.section, p.before_block, p.resource, p.display_width, p.alt)
        }).collect();
        assert_eq!(placements, [
            (0, 1, 0, 0, Some("Deck & rail")), (0, 1, 0, 96, Some("Cabin")),
            (0, 1, 0, 0, None), (0, 1, 0, 0, Some("")), (0, 1, 0, 0, None),
            (0, 2, 0, 0, Some("Stern")),
        ]);
        assert!(picker.sections[0].blocks.iter().map(|b| b.text.as_str()).eq(["Before.", "After."]));
        assert!(legacy.reflow_pictures().all(|p| p.alt.is_none()));
        // The label is only on the retained Rust placement, not on the ZFD wire.
        assert_eq!(crate::encode(Ok(picker)), crate::encode(Ok(legacy)));

        // Keep the original IDAT; a legal ancillary tEXt chunk makes this
        // PNG expand across at least three ZIP reads without adding a fixture.
        const CHUNK: usize = 16 * 1024;
        const KEYWORD: &[u8] = b"Comment\0";
        const COMMENT_LEN: usize = 40 * 1024;
        let iend = PNG.len() - 12;
        let mut large = Vec::with_capacity(PNG.len() + 12 + KEYWORD.len() + COMMENT_LEN);
        large.extend_from_slice(&PNG[..iend]);
        large.extend_from_slice(&((KEYWORD.len() + COMMENT_LEN) as u32).to_be_bytes());
        let crc_start = large.len();
        large.extend_from_slice(b"tEXt");
        large.extend_from_slice(KEYWORD);
        large.resize(large.len() + COMMENT_LEN, b'x');
        let crc = crc32fast::hash(&large[crc_start..]);
        large.extend_from_slice(&crc.to_be_bytes());
        large.extend_from_slice(&PNG[iend..]);
        assert!(large.len() > 2 * CHUNK && large.len() <= MAX_REFLOW_IMAGE_BYTES);
        let two_repeats = br#"<html><body><p>Before.</p>
            <p><img src="../media/fixture.png" alt="First"/></p>
            <figure><img src="../media/./%66ixture.png" alt="Second"/></figure>
            <p>After.</p></body></html>"#;
        let big_book = epub_bytes_with_opf(two_repeats, SECOND_CHAPTER,
            test_opf(PNG_ITEM).as_bytes(), &[("OPS/media/fixture.png", &large)], true);

        // Leave one full PNG plus one read chunk. A bulk-charge regression
        // would debit the entire second member instead of only the chunks
        // reached before the limit. Compare to the actual old path's ledger.
        let (_, full_starts, full_charge) = run(&big_book, false, 0);
        assert_eq!(full_starts, 2);
        let cap = crate::MAX_PACKAGE_EXPANSION;
        let initial_charge = cap - full_charge + large.len() - CHUNK;
        let (old_at_cap, old_starts_at_cap, old_at_cap_charge) = run(&big_book, false, initial_charge);
        let (picker_at_cap, new_starts_at_cap, new_at_cap_charge) = run(&big_book, true, initial_charge);
        assert_eq!((old_starts_at_cap, new_starts_at_cap), (2, 2));
        assert!(old_at_cap_charge > cap && old_at_cap_charge < cap + large.len() - CHUNK);
        assert_eq!(old_at_cap_charge, new_at_cap_charge);
        for doc in [&old_at_cap, &picker_at_cap] {
            let mut pictures = doc.reflow_pictures();
            assert_eq!(pictures.next().unwrap().encoded, large.as_slice());
            assert!(pictures.next().is_none());
            assert!(doc.warnings.iter().any(|w| w == PICTURE_WARNING));
        }
        assert_eq!(crate::encode(Ok(old_at_cap)), crate::encode(Ok(picker_at_cap)));

        // A JPEG before PNGs still uses the original prefetch/admission path.
        let opf = test_opf(&format!("{PNG_ITEM}{JPEG_ITEM}"));
        let mixed = source.replacen("<body>", r#"<body><p><img src="../media/reflow-checker.jpg"/></p>"#, 1);
        let bytes = epub_bytes_with_opf(mixed.as_bytes(), SECOND_CHAPTER, opf.as_bytes(),
            &[images[0], ("OPS/media/reflow-checker.jpg", JPEG)], true);
        let (mixed, deflates, _) = run(&bytes, true, 0);
        assert_eq!(deflates, 6);
        assert!(mixed.has_reflow_jpeg());
        assert_eq!(mixed.reflow_pictures().len(), 7);
    }

    #[test]
    fn epub_authored_image_take_moves_buffers_and_keeps_semantic_text() {
        let source = br#"<html xmlns="http://www.w3.org/1999/xhtml"><body>
            <p>Before.</p><p><img src="../media/fixture.png" alt="First"/></p>
            <p><img src="../media/fixture.png" alt="Second"/></p><p>After.</p>
            </body></html>"#;
        let bytes = epub_bytes(source, SECOND_CHAPTER, PNG_ITEM,
            &[("OPS/media/fixture.png", PNG)]);
        let mut doc = crate::preview_for_picker(&bytes, &mut || false).unwrap();
        let original = doc.reflow_pictures().next().unwrap().encoded.as_ptr();
        let table = doc.take_reflow_pictures();
        assert_eq!(table.resources.len(), 1);
        let resource = &table.resources[0];
        assert_eq!((resource.kind, resource.width, resource.height), (ReflowImageKind::Png, 16, 16));
        assert_eq!(resource.encoded.as_ptr(), original);
        assert_eq!(resource.encoded.as_slice(), PNG);
        assert!(table.placements.iter().map(|p| (p.section, p.before_block, p.display_width, p.resource, p.alt.as_deref()))
            .eq([(0, 1, 0, 0, Some("First")), (0, 1, 0, 0, Some("Second"))]));
        assert_eq!(doc.reflow_pictures().len(), 0);
        let second = doc.take_reflow_pictures();
        assert!(second.resources.is_empty() && second.placements.is_empty());
        assert_eq!(doc.format, "EPUB");
        assert!(doc.sections[0].blocks.iter().map(|b| b.text.as_str()).eq(["Before.", "After."]));
    }

    #[test]
    fn epub_authored_image_density_list_checks_all_local_candidates() {
        let part = "OPS/chapters/first.xhtml";
        let png = PicturePart { kind: ReflowImageKind::Png, within_encoded_bound: true,
            density_opf_declaration: true };
        let parts = BTreeMap::from([
            ("OPS/media/fixture.png".into(), png),
            ("OPS/media/large.png".into(), png),
            ("OPS/media/extra.png".into(), png),
            ("OPS/media/oversized.png".into(), PicturePart { within_encoded_bound: false, ..png }),
            ("OPS/media/other.jpg".into(), PicturePart { kind: ReflowImageKind::Jpeg, ..png }),
        ]);
        let select = |set: &str| fixed_one_x(set, part, "OPS/media/fixture.png", ReflowImageKind::Png, &parts);
        assert!(select("../media/large.png 2x, ../media/./%66ixture.png 1x").is_some());
        assert!(select("../media/fixture.png 1x").is_some());
        for rejected in [
            "",
            "../media/large.png 2x", // no explicit 1x
            "../media/large.png 1x", // must match src
            "../media/fixture.png", // no implicit density
            "../media/fixture.png 1w", // width descriptors are not densities
            "../media/fixture.png 1.0x", // only exact integral descriptors in this subset
            "../media/fixture.png 0x",
            "../media/fixture.png 1x, ../media/large.png 900w",
            "../media/fixture.png 1x, ../media/large.png 2x 3x",
            "../media/fixture.png 1x, ../media/large.png 1x",
            "../media/fixture.png 1x, ../media/%66ixture.png 2x",
            "../media/fixture.png 1x, ../media/large.png 2x, ../media/extra.png 2x",
            "../media/fixture.png 1x, ../media/large.png 5x",
            "../media/fixture.png 1x, https://example.test/large.png 2x",
            "../media/fixture.png 1x, //example.test/large.png 2x",
            "../media/fixture.png 1x, %2F%2FOPS/media/large.png 2x",
            "../media/fixture.png 1x, ../../../../OPS/media/large.png 2x",
            "../media/fixture.png 1x, /OPS/media/large.png 2x",
            "../media/fixture.png 1x, ../media/large.png?query 2x",
            "../media/fixture.png 1x, ../media/large.png#fragment 2x",
            "../media/fixture.png 1x, ../media/unmanifested.png 2x",
            "../media/fixture.png 1x, ../media/oversized.png 2x",
            "../media/fixture.png 1x, ../media/other.jpg 2x",
            "../media/fixture.png 1x,",
        ] {
            assert!(select(rejected).is_none(), "{rejected}");
        }
        let over_cap = format!("{}../media/fixture.png 1x", " ".repeat(MAX_DENSITY_LIST_BYTES));
        assert!(select(&over_cap).is_none());
    }

    #[test]
    fn epub_authored_image_picker_reads_only_the_one_x_member() {
        let manifest = format!("{PNG_ITEM}<item id='large' href='media/large.png' media-type='image/png'/>");
        let chapter = br#"<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Before.</p>
            <figure><img src="../media/fixture.png" alt="A test diagram"
              srcset="../media/large.png 2x, ../media/./fixture.png 1x"/></figure>
            <p><img src="../media/fixture.png" srcset="../media/fixture.png 1x, https://example.test/large.png 2x"/></p>
            <p>After.</p></body></html>"#;
        // The companion exists and is a PNG. Resource dedup would hide a
        // spurious read of it; the expansion ledger must not be charged.
        let bytes = epub_bytes(chapter, SECOND_CHAPTER, &manifest,
            &[("OPS/media/fixture.png", PNG), ("OPS/media/large.png", PNG)]);
        let mut cancel = || false;
        let mut legacy_cx = Context::new(&mut cancel);
        let legacy = parse(&mut Package::open(&bytes, &mut legacy_cx).unwrap(), &mut legacy_cx, false).unwrap();
        assert_eq!(legacy.reflow_pictures().len(), 0);
        let legacy_inflated = legacy_cx.inflated;
        let mut picker_cx = Context::new(&mut cancel);
        let picker = parse(&mut Package::open(&bytes, &mut picker_cx).unwrap(), &mut picker_cx, true).unwrap();
        assert_eq!(picker_cx.inflated, legacy_inflated + PNG.len());
        let mut pictures = picker.reflow_pictures();
        let p = pictures.next().unwrap();
        assert_eq!((p.section, p.before_block, p.alt, p.encoded), (0, 1, Some("A test diagram"), PNG));
        assert!(pictures.next().is_none());
        assert!(picker.sections[0].blocks.iter().map(|b| b.text.as_str()).eq(["Before.", "After."]));

        // Present in the ZIP and mentioned as PNG, but outside the encoded
        // bound. This cannot fall back to the otherwise valid src.
        let oversize = vec![0; MAX_REFLOW_IMAGE_BYTES + 1];
        let bytes = epub_bytes(chapter, SECOND_CHAPTER, &manifest,
            &[("OPS/media/fixture.png", PNG), ("OPS/media/large.png", &oversize)]);
        assert_eq!(crate::preview_for_picker(&bytes, &mut || false).unwrap().reflow_pictures().len(), 0);

        let ambiguous = format!("{manifest}<item id='other' href='media/%6carge.png' media-type='image/jpeg'/>");
        let bytes = epub_bytes(chapter, SECOND_CHAPTER, &ambiguous,
            &[("OPS/media/fixture.png", PNG), ("OPS/media/large.png", PNG)]);
        assert_eq!(crate::preview_for_picker(&bytes, &mut || false).unwrap().reflow_pictures().len(), 0);
    }

    #[test]
    fn epub_authored_image_density_requires_relative_opf_declarations() {
        const DENSITY_CHAPTER: &[u8] = br#"<html xmlns="http://www.w3.org/1999/xhtml"><body>
            <p>Before.</p><figure><img src="../media/fixture.png"
                srcset="../media/large.png 2x, ../media/fixture.png 1x"/></figure>
            <p>After.</p></body></html>"#;
        const PLAIN_CHAPTER: &[u8] = br#"<html xmlns="http://www.w3.org/1999/xhtml"><body>
            <figure><img src="../media/fixture.png"/></figure></body></html>"#;
        let images = [("OPS/media/fixture.png", PNG), ("OPS/media/large.png", PNG)];
        let picker_count = |manifest: &str, chapter: &[u8]| {
            let bytes = epub_bytes(chapter, SECOND_CHAPTER, manifest, &images);
            crate::preview_for_picker(&bytes, &mut || false).unwrap().reflow_pictures().len()
        };
        let manifest = |id: &str, href: &str, mime: &str|
            format!(r#"<item id="{id}" href="{href}" media-type="{mime}"/>"#);
        let valid_source = manifest("one", "media/fixture.png", "image/png");
        let valid_companion = manifest("two", "media/large.png", "image/png");
        assert_eq!(picker_count(&format!("{valid_source}{valid_companion}"), DENSITY_CHAPTER), 1);

        for href in ["/OPS/media/large.png", "%2f%2fOPS/media/large.png"] {
            // These previously accepted OPF spellings canonicalize to the
            // actual archive member, but have no package-relative declaration.
            assert_eq!(path("OPS/book.opf", href).unwrap(), "OPS/media/large.png");
            let alias = manifest("alias", href, "image/png");
            assert_eq!(picker_count(&format!("{valid_source}{alias}"), DENSITY_CHAPTER), 0);
            assert_eq!(picker_count(&format!("{valid_source}{alias}{valid_companion}"), DENSITY_CHAPTER), 1);
            let conflicting = manifest("conflict", href, "image/jpeg");
            assert_eq!(picker_count(&format!("{valid_source}{valid_companion}{conflicting}"), DENSITY_CHAPTER), 0);
        }

        let rooted_source = manifest("rooted", "/OPS/media/fixture.png", "image/png");
        assert_eq!(picker_count(&format!("{rooted_source}{valid_companion}"), DENSITY_CHAPTER), 0);
        assert_eq!(picker_count(&rooted_source, PLAIN_CHAPTER), 1); // ordinary src unchanged
        let bytes = epub_bytes(PLAIN_CHAPTER, SECOND_CHAPTER, &rooted_source, &images);
        assert_eq!(crate::preview(&bytes, "", &mut || false).unwrap().reflow_pictures().len(), 1);
    }

    #[test]
    fn epub_authored_image_density_requires_qualified_unbased_opf_declarations() {
        const CHAPTER: &[u8] = br#"<html xmlns="http://www.w3.org/1999/xhtml"><body>
            <p><img src="../media/fixture.png" srcset="../media/large.png 2x, ../media/fixture.png 1x"/></p>
            <p>Text survives.</p><p><img src="../media/fixture.png" alt="Plain src"/></p></body></html>"#;
        const GOOD: &str = "<item id='large' href='media/large.png' media-type='image/png'/>";
        const OPF: &str = "xmlns='http://www.idpf.org/2007/opf'";
        let images = [("OPS/media/fixture.png", PNG), ("OPS/media/large.png", PNG)];
        let count_opf = |opf: &[u8]| {
            let bytes = epub_bytes_with_opf(CHAPTER, SECOND_CHAPTER, opf, &images, false);
            let doc = crate::preview_for_picker(&bytes, &mut || false).unwrap();
            assert_eq!(doc.sections[0].blocks[0].text, "Text survives.");
            let mut pictures = doc.reflow_pictures();
            let first = pictures.next().expect("plain-src image survives");
            let (density_count, plain) = if first.before_block == 0 {
                assert_eq!(first.section, 0);
                (1, pictures.next().expect("plain-src image follows prose"))
            } else {
                (0, first)
            };
            assert_eq!((plain.section, plain.before_block, plain.alt), (0, 1, Some("Plain src")));
            assert_eq!(plain.encoded, PNG);
            assert!(pictures.next().is_none());
            density_count
        };
        let opf_for = |root: &str, manifest: &str, companion: &str| {
            format!("<package {root} xmlns:ext='urn:foreign' xmlns:o='http://www.idpf.org/2007/opf'>\
                <manifest {manifest}><item id='first' href='chapters/first.xhtml' media-type='application/xhtml+xml'/>\
                <item id='second' href='second.xhtml' media-type='application/xhtml+xml'/>\
                {PNG_ITEM}{companion}</manifest>\
                <spine><itemref idref='first'/><itemref idref='second'/></spine></package>")
        };
        let count = |root: &str, manifest: &str, companion: &str| count_opf(opf_for(root, manifest, companion).as_bytes());
        assert_eq!(count(OPF, "", GOOD), 1);
        assert_eq!(count(OPF, "", "<o:item id='large' href='media/large.png' media-type='image/png'/>"), 1);
        assert_eq!(count("xmlns='urn:foreign'", "", GOOD), 0); // foreign root
        assert_eq!(count(OPF, "xmlns='urn:foreign'", GOOD), 0); // redeclared manifest
        assert_eq!(count(&format!("{OPF} xml:base='other/'"), "", GOOD), 0);
        assert_eq!(count(OPF, "xml:base='other/'", GOOD), 0);
        for forged in [
            "<ext:item id='large' href='media/large.png' media-type='image/png'/>",
            "<:item id='large' href='media/large.png' media-type='image/png'/>",
            "<o:x:item id='large' href='media/large.png' media-type='image/png'/>",
            "<o:item xmlns:o='urn:foreign' id='large' href='media/large.png' media-type='image/png'/>",
            "<item id='large' ext:href='media/large.png' media-type='image/png'/>",
            "<item id='large' href='media/large.png' ext:media-type='image/png'/>",
            "<item ext:id='large' href='media/large.png' media-type='image/png'/>",
            "<item id='large' href='media/large.png' media-type='image/png' xml:base='other/'/>",
        ] {
            assert_eq!(count(OPF, "", forged), 0, "{forged}");
        }
        let bad_scope = format!("{GOOD}<item id='bad' href='unused.png' media-type='image/png' xmlns:xml='urn:invalid'/>");
        assert_eq!(count(OPF, "", &bad_scope), 0); // no partial proof escapes

        let ordinary = opf_for(OPF, "", GOOD);
        let split = ordinary.replace(GOOD, &format!("</manifest><manifest>{GOOD}"));
        assert_eq!(count_opf(split.as_bytes()), 0); // do not merge two genuine manifests
        let based_second = ordinary.replace("</manifest>", "</manifest><manifest xml:base='later/'/>");
        assert_eq!(count_opf(based_second.as_bytes()), 0); // even after complete first proof

        let utf16 = |source: &str| {
            let mut bytes = vec![0xff, 0xfe];
            bytes.extend(source.encode_utf16().flat_map(u16::to_le_bytes));
            bytes
        };
        assert_eq!(count_opf(&utf16(&ordinary)), 1);
        let padded = ordinary.replacen(
            "</manifest>", &format!("</manifest><!--{}-->", "x".repeat(150_000)), 1,
        );
        let raw = utf16(&padded);
        assert!(padded.len() <= MAX_DENSITY_OPF_BYTES && raw.len() > MAX_DENSITY_OPF_BYTES);
        assert_eq!(count_opf(&raw), 0); // ordinary prose and plain-src image survive
    }

    #[test]
    #[ignore = "requires the pinned publisher EPUB in ALLDOC_FLATLAND_EPUB"]
    fn epub_authored_image_flatland_picker_retains_original_one_x_at_the_prose_edge() {
        use std::{fs::File, io::Read};
        const SIZE: usize = 1_004_499;
        const MEMBER: &str = "epub/images/illustration-1.png";
        const ALT: &str = "A diagram of three triangles, points downwards. They all have the same width, but the second has a smaller height than the first, and the third has a smaller height again.";
        let path = std::env::var_os("ALLDOC_FLATLAND_EPUB").expect("set the exact retained compatible EPUB");
        let file = File::open(path).expect("open retained publisher EPUB");
        let mut bytes = Vec::with_capacity(SIZE);
        file.take(SIZE as u64 + 1).read_to_end(&mut bytes).expect("read bounded publisher EPUB");
        assert_eq!(bytes.len(), SIZE);
        let doc = crate::preview_for_picker(&bytes, &mut || false).expect("admit original EPUB through picker");
        assert_eq!(doc.format, "EPUB");
        assert_eq!(doc.sections.len(), 33);
        let c = &doc.sections[6];
        assert_eq!(c.title, "Chapter 7");
        assert!(c.blocks[7].text.starts_with("The same thing would happen"));
        assert!(c.blocks[8].text.starts_with("When I was in Spaceland"));
        let mut placed = doc.reflow_pictures().filter(|p| (p.section, p.before_block) == (6, 8));
        let p = placed.next().unwrap_or_else(|| panic!("missing chapter-1 PNG at (6,8): {:?}", doc.warnings));
        assert!(placed.next().is_none());
        assert_eq!((p.kind, p.width, p.height, p.display_width, p.alt),
            (ReflowImageKind::Png, 592, 140, 0, Some(ALT)));
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        let package = Package::open(&bytes, &mut cx).expect("open the same original ZIP");
        let original = package.read_bounded(MEMBER, MAX_REFLOW_IMAGE_BYTES, &mut cx).expect("read exact 1x member");
        assert_eq!(original.len(), 4_903);
        assert_eq!(crc32fast::hash(&original), 0x6ebe_1f13);
        assert_eq!(p.encoded, original.as_slice());
    }

    #[test]
    fn epub_zero_dimension_pictures_do_not_replace_the_intrinsic_picture() {
        let source = b"<html xmlns='http://www.w3.org/1999/xhtml'><body>\
            <p>Before zero width.</p><p><img src='../media/fixture.png' width=' 00 ' height='96'/></p>\
            <p>Before zero height.</p><p><img src='../media/fixture.png' width='96' height='0'/></p>\
            <p>Before intrinsic.</p><p><img src='../media/fixture.png'/></p>\
            <p>After intrinsic.</p></body></html>";
        let doc = book(source, PNG, &mut Context::new(&mut || false)).unwrap();
        let blocks: Vec<_> = doc.sections[0].blocks.iter().map(|b| b.text.as_str()).collect();
        assert_eq!(blocks, ["Before zero width.", "Before zero height.", "Before intrinsic.", "After intrinsic."]);
        assert!(!doc.truncated);
        assert!(!doc.warnings.iter().any(|w| w == PICTURE_WARNING || w == PICTURE_INSPECTION_WARNING));
        let wire = crate::encode(Ok(doc));
        assert_eq!(&wire[..4], b"ZFD6");
        let mut table: Vec<u8> = [1i32, PNG.len() as i32].into_iter().flat_map(i32::to_be_bytes).collect();
        table.extend_from_slice(PNG);
        // One placement in section 0 before block 3, intrinsic width, resource index 0.
        table.extend([1i32, 0, 3, 0, 0].into_iter().flat_map(i32::to_be_bytes));
        assert!(wire.ends_with(&table));
    }

    #[test]
    fn epub_without_pictures_keeps_the_historical_wire_bytes() {
        let source = b"<html><body><p>Image-free prose mentions an img tag.</p></body></html>";
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        let doc = book(source, PNG, &mut cx).unwrap();
        let mut legacy = Document::new("EPUB");
        legacy.warn("Book text follows the linear OPF spine; CSS, images, scripts, navigation-only items and page geometry are omitted.");
        let first = legacy.section("Chapter 1", "document");
        chapter(source, &mut legacy, first, None, &mut cx).unwrap();
        let second = legacy.section("Chapter 2", "document");
        chapter(b"<html><body><p>Second chapter.</p></body></html>", &mut legacy, second, None, &mut cx).unwrap();
        assert_eq!(crate::encode(Ok(doc)), crate::encode(Ok(legacy)));
    }

    #[test]
    fn epub_skipped_pictures_preserve_prose_and_optional_reads_follow_all_text() {
        let source = b"<html xmlns:f='urn:foreign'><body>\
            <p>Inline <img src='../media/fixture.png'/> prose.</p>\
            <p><img src='../media/fixture.png' hidden=''/></p>\
            <p><f:img src='../media/fixture.png'/></p>\
            <p><img src='https://example.invalid/image.png'/></p>\
            <p><img src='../media/fixture.png'/></p></body></html>";
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        let doc = book(source, PNG, &mut cx).unwrap();
        assert_eq!(doc.sections[0].blocks[0].text, "Inline prose.");
        assert!(doc.warnings.iter().any(|w| w == PICTURE_WARNING));
        assert_eq!(&crate::encode(Ok(doc))[..4], b"ZFD6");
        let required = cx.inflated - PNG.len();
        for (bytes, already_inflated) in [
            (&b"not a PNG"[..], 0),
            (PNG, 32 * 1024 * 1024 - required),
        ] {
            let mut cx = Context::new(&mut cancel);
            cx.inflated = already_inflated;
            let doc = book(source, bytes, &mut cx).unwrap();
            assert!(!doc.truncated);
            assert_eq!(doc.sections[0].blocks[0].text, "Inline prose.");
            assert_eq!(doc.sections[1].blocks[0].text, "Second chapter.");
            assert!(doc.warnings.iter().any(|w| w == PICTURE_WARNING));
            assert_eq!(&crate::encode(Ok(doc))[..4], b"ZFD1");
        }
    }

    fn read_chapter(body: &str) -> Document {
        let source = format!("<html><body>{body}</body></html>");
        let mut doc = Document::new("EPUB");
        let section = doc.section("Chapter", "document");
        chapter(source.as_bytes(), &mut doc, section, None, &mut Context::new(&mut || false)).unwrap();
        doc
    }

    fn text(body: &str) -> Vec<String> {
        read_chapter(body).sections.remove(0).blocks.into_iter().map(|block| block.text).collect()
    }

    #[test]
    fn epub_hidden_content_is_omitted_without_losing_searchable_until_found_text() {
        for attribute in ["hidden=''", "hidden='hidden'", "hidden='false'", "hidden='unknown'",
            "hidden=' until-found '", "hidden='untıl-found'"] {
            let body = format!("<p>A<span {attribute}>Discarded <b>nested</b></span>B</p>");
            let doc = read_chapter(&body);
            assert!(!doc.truncated, "{attribute}");
            assert_eq!(doc.sections[0].blocks[0].text, "AB", "{attribute}");
        }
        for attribute in ["", "aria-hidden='true'", "hidden='until-found'", "hidden='UnTiL-FoUnD'",
            "xmlns:meta='urn:meta' meta:hidden=''", "HIDDEN=''"] {
            assert_eq!(text(&format!("<p>A<span {attribute}>retained</span>B</p>")), ["AretainedB"], "{attribute}");
        }
        assert_eq!(text("<section hidden=''><h1>Discarded</h1><p>gone</p></section><p>Visible</p>"), ["Visible"]);
        assert_eq!(text("<ol reversed=''><li>A</li><li hidden=''>B</li><li>C</li></ol>"), ["2. A", "1. C"]);
        assert_eq!(text("<ol reversed=''><li>A</li><li hidden='until-found'>B</li><li>C</li></ol>"), ["3. A", "2. B", "1. C"]);
    }

    #[test]
    fn epub_direction_metadata_excludes_hidden_and_foreign_markup_and_keeps_text() {
        let doc = read_chapter("<section dir='rtl'><p>A <bdi>009-?</bdi> שלום.</p>\
            <p dir='auto'><bdi>Latin</bdi><span hidden=''>Ignored</span> עברית <bdo dir='rtl'>ABC</bdo> 🌱</p>\
            <pre dir='auto'>Latin\nעברית</pre>\
            <p xmlns:x='urn:foreign' x:dir='ltr'>A<x:bdi>א</x:bdi>B</p></section>");
        let rows = &doc.sections[0].blocks;
        assert_eq!(rows.iter().map(|block| block.text.as_str()).collect::<Vec<_>>(),
            ["A 009-? שלום.", "Latin עברית ABC 🌱", "Latin\nעברית", "AאB"]);
        let directions = rows.iter().map(|r| r.direction.as_ref().unwrap()).collect::<Vec<_>>();
        assert_eq!(directions.iter().map(|d| d.base).collect::<Vec<_>>(), [2, 2, 3, 2]);
        let ranges = |index: usize| directions[index].runs.iter().map(|x| (x.start, x.end, x.kind)).collect::<Vec<_>>();
        assert_eq!(ranges(0), [(2, 7, 1)]); // A retained space sits outside the no-strong LTR isolate.
        assert_eq!(ranges(1), [(0, 5, 1), (12, 15, 4)]);
        assert!(ranges(2).is_empty() && ranges(3).is_empty());
        assert_eq!(&crate::encode(Ok(doc))[..4], b"ZFD3");
        assert_eq!(&crate::encode(Ok(read_chapter("<p>Plain EPUB</p>")))[..4], b"ZFD1");
    }

    #[test]
    fn epub_direction_budget_is_shared_across_many_chapters() {
        let mut doc = Document::new("EPUB");
        let mut cancel = || false;
        let mut context = Context::new(&mut cancel);
        let chapter_source = format!("<html><body><p>{}</p></body></html>", "<bdi>x</bdi>".repeat(257));
        for index in 0..32 {
            let section = doc.section("", "document");
            chapter(chapter_source.as_bytes(), &mut doc, section, None, &mut context).unwrap();
            let block = &doc.sections[index].blocks[0];
            assert_eq!(block.text, "x".repeat(257));
            let run_count = block.direction.as_ref().map_or(0, |direction| direction.runs.len());
            assert_eq!(run_count, if index < 31 { 257 } else { 0 });
        }
        assert_eq!(doc.epub_direction_runs, 31 * 257);
        let section = doc.section("", "document");
        chapter(b"<html><body><p>Without direction records.</p></body></html>", &mut doc, section, None, &mut context).unwrap();
        assert_eq!(doc.epub_direction_runs, 31 * 257);
        assert!(doc.warnings.iter().any(|warning| warning.contains("EPUB text direction")));
        assert!(!doc.truncated);
    }

    #[test]
    fn epub_glossary_and_html5_blocks_keep_boundaries() {
        assert_eq!(text("<dl><dt>Term</dt><dd>Definition</dd><dt>Next</dt><dd>Meaning</dd></dl>"),
            ["Term", "Definition", "Next", "Meaning"]);
        assert_eq!(text("<section>First</section><article>Second</article><figure><figcaption>Caption</figcaption></figure>"),
            ["First", "Second", "Caption"]);
        assert_eq!(text("Before<hr/>After"), ["Before", "After"]);
    }

    #[test]
    fn epub_inline_words_and_explicit_breaks_keep_their_roles() {
        assert_eq!(text("<p>Un<strong>broken</strong> <em>inline</em> text.</p>"),
            ["Unbroken inline text."]);
        assert_eq!(text("<p><br/>First <br/> Second<br/><br/></p>"), ["\nFirst\nSecond\n\n"]);
        assert_eq!(text("<h2>Heading</h2><p>Before<script>ignored</script> after</p>"),
            ["Heading", "Before after"]);
        assert_eq!(read_chapter("<h2>Heading</h2>").sections[0].blocks[0].level, 2);
    }

    #[test]
    fn epub_prose_collapses_xml_whitespace_but_keeps_nbsp() {
        assert_eq!(text("<p>  First\n  <span>second</span>\t third  </p>"), ["First second third"]);
        assert_eq!(text("<p>&#160;A&#160;<span>B</span>&#160;</p>"), ["\u{a0}A\u{a0}B\u{a0}"]);
    }

    #[test]
    fn epub_preformatted_edges_and_blank_content_are_preserved() {
        assert_eq!(text("<pre>  first\n  second  </pre><p>After</p>"),
            ["  first\n  second  ", "After"]);
        assert_eq!(text("<pre> \t </pre>"), [" \t "]);
        assert_eq!(text("<p>  ordinary   prose  </p>"), ["ordinary prose"]);
    }

    #[test]
    fn epub_lists_keep_labels_ordinals_and_first_paragraph_ownership() {
        for (body, expected) in [
            ("<ul><li>First</li><li>Second</li></ul>", vec!["• First", "• Second"]),
            ("<ol start='7'><li>First</li><li value='20'>Second</li><li>Third</li></ol>",
                vec!["7. First", "20. Second", "21. Third"]),
            ("<ol><li><p>First</p><p>More</p><ul><li><p>Child</p></li></ul><p>After</p></li><li><p>Second</p></li></ol>",
                vec!["1. First", "More", "• Child", "After", "2. Second"]),
            ("<ol reversed=''><li><p>A</p></li><li value='-4'><p>B</p><p>More</p></li><li>C</li></ol>",
                vec!["3. A", "-4. B", "More", "-5. C"]),
            ("<ol reversed='' start='0'><li>A</li><li>B</li></ol>",
                vec!["0. A", "-1. B"]),
            ("<ol><li><p> </p></li><li>Second</li></ol>", vec!["2. Second"]),
            ("<ol><li><ul><li><p>Child</p></li></ul><p>Parent tail</p></li><li>Next</li></ol>",
                vec!["• Child", "1. Parent tail", "2. Next"]),
            ("<ul><li><pre>  code  </pre><p>More</p></li></ul>", vec!["•   code  ", "More"]),
            ("<ol start='2147483647'><li>A</li><li>B</li></ol>",
                vec!["2147483647. A", "2147483648. B"]),
            ("<ol reversed='' start='-2147483648'><li>A</li><li>B</li></ol>",
                vec!["-2147483648. A", "-2147483649. B"]),
        ] {
            let doc = read_chapter(body);
            assert!(!doc.truncated, "{body}");
            let actual: Vec<_> = doc.sections[0].blocks.iter().map(|block| block.text.as_str()).collect();
            assert_eq!(actual, expected, "{body}");
        }
    }

    #[test]
    fn reversed_epub_lists_count_direct_items_and_ignore_skipped_markup() {
        assert_eq!(text(
            "<template><ol reversed=''><li>Ignored</li></ol></template>\
             <ol reversed=''><li>A<ul><li>X</li><li>Y</li><li>Z</li></ul></li><li>B</li></ol>"),
            ["2. A", "• X", "• Y", "• Z", "1. B"]);
        assert_eq!(text(
            "<ol reversed=''><li>A<ol reversed=''><li>X</li><li>Y</li></ol></li><li>B</li></ol>"),
            ["2. A", "2. X", "1. Y", "1. B"]);
    }

    #[test]
    fn epub_list_labels_share_text_limits_and_reversed_counting_is_cancellable() {
        let prefix = "x".repeat(crate::TEXT - 4);
        let doc = read_chapter(&format!("<ol><li><p>{prefix}😀Z</p></li></ol>"));
        assert!(doc.truncated);
        assert_eq!(doc.sections[0].blocks[0].text, format!("1. {prefix}"));
        let source = format!("<html><body><ol reversed=''>{}</ol></body></html>", "<li>Item</li>".repeat(200));
        let mut doc = Document::new("EPUB");
        let section = doc.section("Chapter", "document");
        let mut polls = 0;
        let error = chapter(source.as_bytes(), &mut doc, section, None, &mut Context::new(&mut || {
            polls += 1;
            polls >= 2
        })).unwrap_err();
        assert_eq!(error.code, "CANCELLED");
    }

    #[test]
    fn epub_chapter_text_limits_and_cancellation_remain_bounded() {
        let doc = read_chapter(&format!("<pre>{}</pre>", "x".repeat(crate::TEXT + 8)));
        assert!(doc.truncated);
        assert_eq!(doc.sections[0].blocks[0].text.len(), crate::TEXT);
        let prefix = "x".repeat(crate::TEXT - 1);
        let unicode = read_chapter(&format!("<p>{prefix}😀Z</p>"));
        assert!(unicode.truncated);
        assert_eq!(unicode.sections[0].blocks[0].text, prefix);
        let source = format!("<html><body><p>{}</p></body></html>", "word ".repeat(2000));
        let mut doc = Document::new("EPUB");
        let section = doc.section("Chapter", "document");
        let mut polls = 0;
        let error = chapter(source.as_bytes(), &mut doc, section, None, &mut Context::new(&mut || {
            polls += 1;
            polls >= 2
        })).unwrap_err();
        assert_eq!(error.code, "CANCELLED");
    }
}
