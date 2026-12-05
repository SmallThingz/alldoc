//! MS-PPT current-edit -> persist directory -> current slide list. No raw stream text scan.
use crate::package::{u16le, u32le};
use crate::{bad, encrypted, limit, unsupported, Context, Document, Result};
use std::collections::{BTreeMap, BTreeSet};
struct Record<'a> {
    kind: u16,
    version: u16,
    instance: u16,
    body: &'a [u8],
    end: usize,
}
fn record(bytes: &[u8], pos: usize) -> Result<Record<'_>> {
    let flags = u16le(bytes, pos)?;
    let kind = u16le(bytes, pos + 2)?;
    let len = u32le(bytes, pos + 4)? as usize;
    let end = pos
        .checked_add(8)
        .and_then(|v| v.checked_add(len))
        .ok_or_else(|| bad("PowerPoint record size overflow"))?;
    let body = bytes
        .get(pos + 8..end)
        .ok_or_else(|| bad("Truncated PowerPoint record"))?;
    Ok(Record {
        kind,
        version: flags & 15,
        instance: flags >> 4,
        body,
        end,
    })
}
fn container(bytes: &[u8], pos: usize, kind: u16) -> Result<&[u8]> {
    let r = record(bytes, pos)?;
    if r.kind != kind || r.version != 15 {
        return Err(bad("Invalid PowerPoint container"));
    }
    Ok(r.body)
}
fn text(r: &Record) -> Result<String> {
    if r.body.len() > 1024 * 1024 {
        return Err(limit("PowerPoint text atom exceeds limits"));
    }
    if r.kind == 0x0fa0 {
        crate::utf16(r.body)
    } else {
        // MS-PPT TextBytesAtom: each byte is the low byte of a UTF-16 unit.
        Ok(r.body.iter().map(|b| char::from(*b)).collect())
    }
}
struct Slide {
    id: u32,
    outline: Vec<String>,
}
fn list(bytes: &[u8], cx: &mut Context) -> Result<Vec<Slide>> {
    let mut pos = 0;
    let mut slides: Vec<Slide> = vec![];
    let mut total = 0usize;
    let mut runs = 0usize;
    while pos < bytes.len() {
        cx.tick()?;
        let r = record(bytes, pos)?;
        pos = r.end;
        match r.kind {
            0x03f3 => {
                if r.body.len() < 20 {
                    return Err(bad("Truncated slide persist atom"));
                }
                if slides.len() == 4096 {
                    return Err(limit("Too many legacy slides"));
                }
                slides.push(Slide {
                    id: u32le(r.body, 0)?,
                    outline: vec![],
                });
            }
            0x0f9f => {
                if r.body.len() != 4 {
                    return Err(bad("Invalid text header atom"));
                }
                runs += 1;
                if runs > 8192 {
                    return Err(limit("PowerPoint outline count exceeds bounds"));
                }
                slides
                    .last_mut()
                    .ok_or_else(|| bad("Outline outside slide entry"))?
                    .outline
                    .push(String::new());
            }
            0x0fa0 | 0x0fa8 => {
                let t = text(&r)?;
                total += t.len();
                if total > 8 * 1024 * 1024 {
                    return Err(limit("PowerPoint outline data exceeds bounds"));
                }
                slides
                    .last_mut()
                    .and_then(|s| s.outline.last_mut())
                    .ok_or_else(|| bad("PowerPoint outline has no text header"))?
                    .push_str(&t);
            }
            _ => {}
        }
    }
    Ok(slides)
}
fn paragraphs(text: &str, doc: &mut Document, section: Option<usize>) {
    for p in text.split(['\r', '\u{b}']) {
        if doc.full() {
            doc.truncated = true;
            break;
        }
        doc.paragraph(section, p);
    }
}
fn shapes(
    bytes: &[u8],
    outline: &[String],
    depth: usize,
    doc: &mut Document,
    section: Option<usize>,
    cx: &mut Context,
) -> Result<()> {
    if depth > 64 {
        return Err(limit("PowerPoint record nesting exceeds bounds"));
    }
    let mut pos = 0;
    while pos < bytes.len() {
        cx.tick()?;
        let r = record(bytes, pos)?;
        pos = r.end;
        match r.kind {
            0x0fa0 | 0x0fa8 => paragraphs(&text(&r)?, doc, section),
            0x0f9e => {
                if r.body.len() != 4 {
                    return Err(bad("Invalid outline text reference"));
                }
                let n = u32le(r.body, 0)? as usize;
                paragraphs(
                    outline
                        .get(n)
                        .ok_or_else(|| bad("Unresolved outline text reference"))?,
                    doc,
                    section,
                );
            }
            _ if r.kind == 1036
                || r.kind == 0xf00d
                || (matches!(r.kind, 0xf002 | 0xf003 | 0xf004) && r.version == 15) =>
            {
                shapes(r.body, outline, depth + 1, doc, section, cx)?
            }
            _ => {}
        }
    }
    Ok(())
}
const SHOW_INFO: u16 = 0x03f9;
const UNKNOWN_VISIBILITY: &str =
    "Some slides have no explicit slide-show visibility; this preview may include hidden slides.";

// MS-PPT 2.5.1 / 2.6.6: only a direct SlideShowSlideInfoAtom on this
// persisted SlideContainer describes this slide. Do not descend into shapes,
// consult a master, or interpret custom-show membership as a hidden bit.
fn hidden(body: &[u8], cx: &mut Context) -> Result<Option<bool>> {
    let mut result = None;
    let mut pos = 0;
    while pos < body.len() {
        cx.tick()?;
        let r = record(body, pos)?;
        pos = r.end;
        if r.kind == SHOW_INFO {
            if result.is_some() || r.version != 0 || r.instance != 0 || r.body.len() != 16 {
                return Err(bad("Duplicate or invalid PowerPoint slide show info"));
            }
            result = Some(r.body[10] & 0x04 != 0);
        }
    }
    Ok(result)
}

pub fn parse(bytes: &[u8], current_user: &[u8], picker: bool, cx: &mut Context) -> Result<Document> {
    let user = record(current_user, 0)?;
    if user.kind != 0x0ff6 || user.body.len() < 20 {
        return Err(bad("Invalid PowerPoint Current User stream"));
    }
    match u32le(user.body, 4)? {
        0xf3d1c4df => return Err(encrypted()),
        0xe391c05f => {}
        _ => {
            return Err(unsupported(
                "PowerPoint Current User variant is unsupported",
            ))
        }
    }
    let mut edit = u32le(user.body, 8)? as usize;
    let mut seen = BTreeSet::new();
    let mut directory = BTreeMap::new();
    let mut document_id = None;
    loop {
        cx.tick()?;
        if !seen.insert(edit) {
            return Err(bad("Cyclic PowerPoint edit chain"));
        }
        if seen.len() > 512 {
            return Err(limit("PowerPoint edit history exceeds bounds"));
        }
        let r = record(bytes, edit)?;
        if r.kind != 0x0ff5 || r.body.len() < 28 {
            return Err(bad("Invalid PowerPoint current edit"));
        }
        if r.body.len() > 28 && u32le(r.body, 28)? != 0 {
            return Err(encrypted());
        }
        if document_id.is_none() {
            document_id = Some(u32le(r.body, 16)?);
        }
        let p = record(bytes, u32le(r.body, 12)? as usize)?;
        if p.kind != 0x1772 {
            return Err(unsupported(
                "PowerPoint persist directory variant is unsupported",
            ));
        }
        let mut i = 0;
        let mut local = BTreeSet::new();
        while i < p.body.len() {
            cx.tick()?;
            let header = u32le(p.body, i)?;
            i += 4;
            let id = header & 0x000fffff;
            let count = header >> 20;
            if id == 0 || count == 0 || id + count > 0x00100000 {
                return Err(bad("Invalid PowerPoint persist range"));
            }
            for n in 0..count {
                let offset = u32le(p.body, i)? as usize;
                i += 4;
                if offset >= bytes.len() {
                    return Err(bad("PowerPoint persist offset exceeds stream"));
                }
                if !local.insert(id + n) {
                    return Err(bad("Duplicate persist ID in one edit"));
                }
                directory.entry(id + n).or_insert(offset);
                if directory.len() > 65536 {
                    return Err(limit("PowerPoint persist count exceeds bounds"));
                }
            }
        }
        let previous = u32le(r.body, 8)? as usize;
        if previous == 0 {
            break;
        }
        edit = previous;
    }
    let resolve = |id: u32| -> Result<usize> {
        directory
            .get(&id)
            .copied()
            .ok_or_else(|| bad("Missing current PowerPoint persist object"))
    };
    let document = container(
        bytes,
        resolve(document_id.ok_or_else(|| bad("Missing current document ID"))?)?,
        0x03e8,
    )?;
    let mut pos = 0;
    let mut slide_list = None;
    while pos < document.len() {
        cx.tick()?;
        let r = record(document, pos)?;
        pos = r.end;
        if r.kind == 0x0ff0 && r.instance == 0 {
            if slide_list.is_some() || r.version != 15 {
                return Err(bad("Invalid duplicate slide list"));
            }
            slide_list = Some(r.body);
        }
    }
    let slides = list(
        slide_list.ok_or_else(|| unsupported("PowerPoint has no supported current slide list"))?,
        cx,
    )?;
    let mut doc = Document::new("PPT");
    doc.warn("Current saved slide text only; masters, notes, drawings, fields, fonts and animation are omitted.");
    if slides.len() > 64 {
        doc.truncated = true;
    }
    for (i, slide) in slides.iter().take(64).enumerate() {
        let body = container(bytes, resolve(slide.id)?, 0x03ee)?;
        if picker {
            match hidden(body, cx)? {
                Some(true) => continue,
                Some(false) => {}
                None => doc.warn(UNKNOWN_VISIBILITY),
            }
        }
        let section = doc.section(&format!("Slide {}", i + 1), "slide");
        if picker {
            if let Some(section) = section {
                doc.sections[section].source_ordinal = (i + 1) as u16;
            }
        }
        shapes(body, &slide.outline, 0, &mut doc, section, cx)?;
    }
    Ok(doc)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Cursor, Read, Write};

    fn fixture() -> (Vec<u8>, Vec<u8>) {
        let bytes = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.ppt");
        let mut cfb = cfb::OpenOptions::new().open_with(Cursor::new(bytes.as_slice())).unwrap();
        let mut stream = |path: &str| {
            let mut bytes = Vec::new();
            cfb.open_stream(path).unwrap().read_to_end(&mut bytes).unwrap();
            bytes
        };
        (stream("/PowerPoint Document"), stream("/Current User"))
    }

    fn picker(bytes: &[u8], user: &[u8]) -> Result<Document> {
        parse(bytes, user, true, &mut Context::new(&mut || false))
    }

    // Drive normal preview through content detection and the legacy dispatcher
    // using the same two streams as the picker, including any test mutations.
    fn normal_preview(bytes: &[u8], user: &[u8]) -> Result<Document> {
        let mut file = cfb::CompoundFile::create_with_version(
            cfb::Version::V3, Cursor::new(Vec::new()),
        ).unwrap();
        for (name, data) in [("/PowerPoint Document", bytes), ("/Current User", user)] {
            let mut stream = file.create_stream(name).unwrap();
            stream.write_all(data).unwrap();
            stream.flush().unwrap();
        }
        file.flush().unwrap();
        crate::preview(&file.into_inner().into_inner(), "office-guide.ppt", &mut || false)
    }

    // Offset in the fixture's PowerPoint Document stream (persist ID 5 in
    // the current slide list). Only visit direct children of this SlideContainer.
    fn slide_two_child(bytes: &[u8], kind: u16) -> usize {
        let slide = record(bytes, 0x2192).unwrap();
        assert_eq!((slide.kind, slide.version), (0x03ee, 15));
        let mut pos = 0x2192 + 8;
        while pos < slide.end {
            let child = record(&bytes[..slide.end], pos).unwrap();
            if child.kind == kind {
                return pos;
            }
            pos = child.end;
        }
        panic!("missing fixture slide child {kind:#x}")
    }

    const TITLES: [&str; 5] = ["AllDoc field guide", "Read without interruption",
        "One page at a time", "Keep the useful details", "Make room for questions"];

    fn assert_slides(doc: &Document, numbers: &[usize], picker: bool) {
        assert_eq!(doc.sections.len(), numbers.len());
        assert!(!doc.truncated);
        for (s, &n) in doc.sections.iter().zip(numbers) {
            assert_eq!(s.source_ordinal(), picker.then_some(n));
            assert_eq!(s.title, format!("Slide {n}"));
            assert_eq!(s.blocks[0].text, TITLES[n - 1]);
            assert_eq!(s.blocks.len(), 3);
            assert_eq!(s.blocks[2].text, format!("AllDoc / {n} of 5"));
        }
    }

    #[test]
    fn persisted_fixture_filters_only_the_hidden_bit_before_shape_decoding() {
        let (mut bytes, user) = fixture();
        let show = slide_two_child(&bytes, SHOW_INFO);
        let drawing = slide_two_child(&bytes, 1036);
        let r = record(&bytes, show).unwrap();
        assert_eq!((r.version, r.instance, r.body.len(), r.body[10]), (0, 0, 16, 0x11));
        let original = picker(&bytes, &user).unwrap();
        assert_slides(&original, &[1, 2, 3, 4, 5], true);
        assert!(!original.warnings.iter().any(|w| w == UNKNOWN_VISIBILITY));

        bytes[show + 8 + 10] |= 0x04;
        assert_slides(&picker(&bytes, &user).unwrap(), &[1, 3, 4, 5], true);
        assert_slides(&normal_preview(&bytes, &user).unwrap(), &[1, 2, 3, 4, 5], false);

        // Poison the length of the drawing's first nested record. Ordinary
        // decode reaches it; picker must not open shapes on the hidden slide.
        bytes[drawing + 12..drawing + 16].copy_from_slice(&u32::MAX.to_le_bytes());
        assert_slides(&picker(&bytes, &user).unwrap(), &[1, 3, 4, 5], true);
        assert_eq!(normal_preview(&bytes, &user).unwrap_err().code, "MALFORMED");
    }

    #[test]
    fn absent_visibility_retains_slide_and_warns_only_in_picker() {
        let (mut bytes, user) = fixture();
        let at = slide_two_child(&bytes, SHOW_INFO);
        bytes[at + 2..at + 4].copy_from_slice(&0xeeeeu16.to_le_bytes());
        let doc = picker(&bytes, &user).unwrap();
        assert_slides(&doc, &[1, 2, 3, 4, 5], true);
        assert!(doc.warnings.iter().any(|w| w == UNKNOWN_VISIBILITY));
        let ordinary = normal_preview(&bytes, &user).unwrap();
        assert_slides(&ordinary, &[1, 2, 3, 4, 5], false);
        assert!(!ordinary.warnings.iter().any(|w| w == UNKNOWN_VISIBILITY));
    }

    fn append(to: &mut Vec<u8>, attrs: u16, kind: u16, body: &[u8]) -> u32 {
        let offset = to.len() as u32;
        to.extend_from_slice(&attrs.to_le_bytes());
        to.extend_from_slice(&kind.to_le_bytes());
        to.extend_from_slice(&(body.len() as u32).to_le_bytes());
        to.extend_from_slice(body);
        offset
    }

    #[test]
    fn ambiguous_or_invalid_direct_info_fails_closed_and_nested_info_is_ignored() {
        let mut flags = [0u8; 16];
        flags[10] = 4;
        let mut never_cancel = || false;
        let mut cx = Context::new(&mut never_cancel);
        for (a, b) in [(0, 4), (4, 0), (4, 4), (0, 0)] {
            let mut children = Vec::new();
            flags[10] = a;
            append(&mut children, 0, SHOW_INFO, &flags);
            flags[10] = b;
            append(&mut children, 0, SHOW_INFO, &flags);
            assert_eq!(hidden(&children, &mut cx).unwrap_err().code, "MALFORMED");
        }
        flags[10] = 4;
        for (attrs, n) in [(1, 16), (16, 16), (0, 15)] {
            let mut children = Vec::new();
            append(&mut children, attrs, SHOW_INFO, &flags[..n]);
            assert_eq!(hidden(&children, &mut cx).unwrap_err().code, "MALFORMED");
        }
        let mut nested = Vec::new();
        append(&mut nested, 0, SHOW_INFO, &flags);
        let mut children = Vec::new();
        append(&mut children, 15, 1036, &nested);
        assert_eq!(hidden(&children, &mut cx).unwrap(), None);
    }

    #[test]
    fn cap_applies_to_source_positions_before_filtering_without_backfill() {
        // Current list: hidden, 63 unhidden entries, then an unresolved ID.
        // Resolving the 65th entry to fill a picker gap would be an error.
        let mut bytes = Vec::new();
        let mut entries = Vec::new();
        for n in 1..=65 {
            let id: u32 = match n { 1 => 2, 65 => 4, _ => 3 };
            let mut entry = [0u8; 20];
            entry[..4].copy_from_slice(&id.to_le_bytes());
            append(&mut entries, 0, 0x03f3, &entry);
        }
        let mut list = Vec::new();
        append(&mut list, 15, 0x0ff0, &entries);
        let document = append(&mut bytes, 15, 0x03e8, &list);
        let mut make_slide = |flag| {
            let mut info = [0u8; 16];
            info[10] = flag;
            let mut body = Vec::new();
            append(&mut body, 0, SHOW_INFO, &info);
            append(&mut body, 0, 0x0fa8, b"Reading");
            append(&mut bytes, 15, 0x03ee, &body)
        };
        let hidden = make_slide(4);
        let shown = make_slide(0);
        let mut directory = Vec::new();
        for v in [(3 << 20) | 1, document, hidden, shown] {
            directory.extend_from_slice(&v.to_le_bytes());
        }
        let dp = append(&mut bytes, 0, 0x1772, &directory);
        let mut edit = [0u8; 28];
        edit[12..16].copy_from_slice(&dp.to_le_bytes());
        edit[16..20].copy_from_slice(&1u32.to_le_bytes());
        let ep = append(&mut bytes, 0, 0x0ff5, &edit);
        let mut user = [0u8; 20];
        user[4..8].copy_from_slice(&0xe391c05fu32.to_le_bytes());
        user[8..12].copy_from_slice(&ep.to_le_bytes());
        let mut cu = Vec::new();
        append(&mut cu, 0, 0x0ff6, &user);
        let doc = picker(&bytes, &cu).unwrap();
        assert!(doc.truncated);
        assert!(doc.sections.iter().map(|s| s.source_ordinal()).eq((2..=64).map(Some)));
        let ordinary = normal_preview(&bytes, &cu).unwrap();
        assert!(ordinary.truncated);
        assert_eq!(ordinary.sections.len(), 64);
    }
}
