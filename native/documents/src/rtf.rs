//! Iterative RTF semantic subset with standalone PNG and bounded 8-bit JPEG pictures.
use crate::{
    append, bad, limit, unsupported, Context, Document, InlineStyle, ReflowImageKind, Result,
    TextBuffer, MAX_REFLOW_IMAGE_BYTES, MAX_REFLOW_PICTURES,
};
use encoding_rs::{Encoding, WINDOWS_1252};

#[derive(Clone, Copy, PartialEq)]
enum PictureScope {
    Body,
    Shape,
    Excluded,
}

#[derive(Clone, Copy)]
struct State {
    skip: bool,
    deleted: bool,
    hidden: bool,
    picture_scope: PictureScope,
    visible_picture_metadata: bool,
    in_table: bool,
    emphasis: u8,
    uc: usize,
    encoding: &'static Encoding,
}

const MAX_STYLE_RUNS: usize = 32768;
const LEGACY_WARNING: &str = "RTF preview omits pictures, objects, headers, footers and font-specific codepages.";
const OTHER_OMISSIONS: &str = "RTF preview omits objects, headers, footers and font-specific codepages.";
const JPEG_OTHER_OMISSIONS: &str = "RTF preview supports standalone PNG and bounded 8-bit JPEG pictures. Objects, headers, footers and font-specific codepages are omitted.";
const OMITTED_PICTURES: &str = "RTF preview omits inline or unsupported pictures and pictures beyond preview limits.";

enum Payload {
    Hex { start: usize, end: usize, digits: usize },
    Binary { start: usize, end: usize },
}

impl Payload {
    fn complete(&self) -> bool {
        !matches!(self, Self::Hex { digits, .. } if *digits % 2 != 0)
    }

    fn decode(self, input: &[u8], cx: &mut Context) -> Result<Vec<u8>> {
        match self {
            Self::Binary { start, end } => Ok(input[start..end].to_vec()),
            Self::Hex { start, end, digits } => {
                let mut encoded = Vec::with_capacity(digits / 2);
                let mut high = None;
                for (i, &byte) in input[start..end].iter().enumerate() {
                    if i != 0 && i % 4096 == 0 {
                        cx.check()?;
                    }
                    let Some(digit) = char::from(byte).to_digit(16) else { continue };
                    if let Some(nibble) = high.take() {
                        encoded.push(nibble << 4 | digit as u8);
                    } else {
                        high = Some(digit as u8);
                    }
                }
                Ok(encoded)
            }
        }
    }
}

struct Picture {
    kind: Option<ReflowImageKind>,
    width_twips: u32,
    payload: Option<Payload>,
}

impl Picture {
    fn metadata(&mut self, word: &[u8], number: Option<i32>) -> bool {
        if self.payload.is_some() {
            return false;
        }
        match (word, number) {
            (b"pngblip", None) if self.kind.is_none() => self.kind = Some(ReflowImageKind::Png),
            (b"jpegblip", None) if self.kind.is_none() => self.kind = Some(ReflowImageKind::Jpeg),
            (b"picwgoal", Some(width)) if width >= 0 => self.width_twips = width as u32,
            (b"picw" | b"pich" | b"pichgoal", Some(dimension)) if dimension >= 0 => {}
            (b"picscalex" | b"picscaley", Some(100)) => {}
            (b"piccropl" | b"piccropr" | b"piccropt" | b"piccropb", Some(0)) => {}
            _ => return false,
        }
        true
    }

    fn hex(&mut self, byte: u8, at: usize) -> bool {
        if byte.is_ascii_whitespace() {
            return true;
        }
        if self.kind.is_none() || !byte.is_ascii_hexdigit() {
            return false;
        }
        match &mut self.payload {
            None => self.payload = Some(Payload::Hex { start: at, end: at + 1, digits: 1 }),
            Some(Payload::Hex { end, digits, .. }) if *digits < MAX_REFLOW_IMAGE_BYTES * 2 => {
                *end = at + 1;
                *digits += 1;
            }
            _ => return false,
        }
        true
    }

    fn binary(&mut self, start: usize, end: usize) -> bool {
        if self.kind.is_none() || self.payload.is_some() || start == end
            || end - start > MAX_REFLOW_IMAGE_BYTES
        {
            return false;
        }
        self.payload = Some(Payload::Binary { start, end });
        true
    }

    fn display_width(&self) -> u32 {
        // There are 15 twips per logical pixel at 96 pixels per inch.
        if self.width_twips == 0 { 0 } else { ((self.width_twips + 7) / 15).clamp(1, 4096) }
    }
}

#[derive(Default)]
struct Pictures {
    active: Option<Picture>,
    pending: Vec<(ReflowImageKind, u32, Payload)>,
    admitted: bool,
    omitted: bool,
    jpeg_omitted_before_admission: bool,
}

impl Pictures {
    fn start(&mut self, doc: &Document, standalone: bool) {
        if !standalone || doc.full() || !doc.can_add_reflow_image() {
            self.omitted = true;
            return;
        }
        // Hold input spans until a body boundary resolves placement.
        self.active = Some(Picture {
            kind: None, width_twips: 0, payload: None,
        });
    }

    fn reject_active(&mut self) {
        if let Some(picture) = self.active.take() {
            self.omit(picture.kind);
        }
    }

    fn omit(&mut self, kind: Option<ReflowImageKind>) {
        self.omitted = true;
        self.jpeg_omitted_before_admission |= kind == Some(ReflowImageKind::Jpeg);
    }

    fn close(&mut self) {
        let Some(picture) = self.active.take() else { return };
        let width = picture.display_width();
        let (Some(kind), Some(payload)) = (picture.kind, picture.payload.filter(Payload::complete)) else {
            self.omit(picture.kind);
            return;
        };
        // Give each kind its own bounded candidate slots. Shared admission validates
        // the PNG before displacing any JPEG and still caps total retained placements.
        if self.pending.iter().filter(|(queued, _, _)| *queued == kind).count() == MAX_REFLOW_PICTURES {
            self.omit(Some(kind));
            return;
        }
        self.pending.push((kind, width, payload));
    }

    fn discard_pending(&mut self) {
        self.omitted |= !self.pending.is_empty();
        self.jpeg_omitted_before_admission |= self.pending.iter().any(|(kind, _, _)| *kind == ReflowImageKind::Jpeg);
        self.pending.clear();
    }

    fn paragraph(
        &mut self, doc: &mut Document, section: Option<usize>, empty: bool, input: &[u8], cx: &mut Context,
    ) -> Result<()> {
        if self.pending.is_empty() {
            return Ok(());
        }
        let Some(section) = section.filter(|_| empty && !doc.full()) else {
            self.discard_pending();
            return Ok(());
        };
        // Resolve only at the proved boundary, before any legacy block is emitted.
        let before_block = doc.sections[section].blocks.len();
        for (kind, display_width, payload) in self.pending.drain(..) {
            cx.check()?;
            let encoded = payload.decode(input, cx)?;
            cx.check()?;
            let added = doc.add_reflow_image(section, before_block, display_width, kind, encoded);
            self.admitted |= added;
            self.omitted |= !added;
        }
        Ok(())
    }
}

#[derive(Default)]
struct Emphasis {
    start_byte: usize,
    runs: Vec<InlineStyle>,
    count: usize,
    omitted: bool,
}

impl Emphasis {
    fn finish_run(&mut self, end: usize, flags: u8) {
        let start = self.start_byte;
        self.start_byte = end;
        if flags == 0 || start >= end { return; }
        if let Some(previous) = self.runs.last_mut() {
            if previous.end == start && previous.flags == flags {
                previous.end = end;
                return;
            }
        }
        if self.count == MAX_STYLE_RUNS {
            self.omitted = true;
            return;
        }
        self.count += 1;
        self.runs.push(InlineStyle { start, end, flags });
    }

    fn paragraph(&mut self, doc: &mut Document, section: Option<usize>, text: &str, flags: u8) {
        self.finish_run(text.len(), flags);
        self.start_byte = 0;
        let before = doc.blocks;
        doc.paragraph(section, text);
        if doc.blocks == before {
            self.runs.clear();
            return;
        }
        let block = doc.sections[section.unwrap()].blocks.last_mut().unwrap();
        // Convert only the retained scalar-aligned prefix. Android spans index UTF-16.
        let mut byte = 0;
        let mut units = 0;
        for run in self.runs.drain(..) {
            let end = run.end.min(block.text.len());
            if run.start >= end { break; }
            let start = units + block.text[byte..run.start].encode_utf16().count();
            units = start + block.text[run.start..end].encode_utf16().count();
            block.styles.push(InlineStyle { start, end: units, flags: run.flags });
            byte = end;
        }
    }
}
fn flush(
    raw: &mut Vec<u8>,
    text: &mut TextBuffer,
    doc: &mut Document,
    encoding: &'static Encoding,
) -> Result<()> {
    if raw.is_empty() {
        return Ok(());
    }
    // The RTF group sets the codepage for every body byte, including the first.
    let (value, errors) = encoding.decode_without_bom_handling(raw);
    if errors {
        return Err(bad("Malformed RTF codepage text"));
    }
    append(text, &value, &mut doc.truncated);
    raw.clear();
    Ok(())
}
fn unicode(
    value: u16,
    high: &mut Option<u16>,
    text: &mut TextBuffer,
    doc: &mut Document,
) -> Result<()> {
    if (0xd800..=0xdbff).contains(&value) {
        if high.replace(value).is_some() {
            return Err(bad("Unpaired RTF surrogate"));
        }
        return Ok(());
    }
    let scalar = if (0xdc00..=0xdfff).contains(&value) {
        let h = high.take().ok_or_else(|| bad("Unpaired RTF surrogate"))?;
        0x10000 + (((h as u32 - 0xd800) << 10) | (value as u32 - 0xdc00))
    } else {
        if high.is_some() {
            return Err(bad("Unpaired RTF surrogate"));
        }
        value as u32
    };
    let c = char::from_u32(scalar).ok_or_else(|| bad("Invalid RTF Unicode"))?;
    append(text, c.encode_utf8(&mut [0; 4]), &mut doc.truncated);
    Ok(())
}
pub fn parse(bytes: &[u8], cx: &mut Context) -> Result<Document> {
    let mut doc = Document::new("RTF");
    doc.warn(LEGACY_WARNING);
    let section = doc.section("Document", "document");
    let mut state = State {
        skip: false,
        deleted: false,
        hidden: false,
        picture_scope: PictureScope::Body,
        visible_picture_metadata: false,
        in_table: false,
        emphasis: 0,
        uc: 1,
        encoding: WINDOWS_1252,
    };
    let mut stack = vec![];
    let mut emphasis = Emphasis::default();
    let mut pictures = Pictures::default();
    let (mut text, mut raw) = (TextBuffer::default(), Vec::new());
    let mut i = 0;
    let mut fallback = 0usize;
    let mut high = None;
    let mut cell_end = None;
    let mut closed = false;
    let mut group_start = usize::MAX;
    let mut starred_destination = None;
    // Line and cell boundaries can reset the text buffer without starting a picture paragraph.
    let mut hard_paragraph_start = true;
    while i < bytes.len() {
        let b = bytes[i];
        if matches!(b, b'{' | b'}' | b'\\') || i % 4096 == 0 {
            cx.tick()?;
        }
        if i % 4096 == 0 {
            cx.check()?;
        }
        i += 1;
        if closed {
            if !b.is_ascii_whitespace() {
                return Err(bad("Trailing RTF data"));
            }
            continue;
        }
        match b {
            b'{' => {
                pictures.reject_active();
                group_start = i;
                fallback = 0;
                flush(&mut raw, &mut text, &mut doc, state.encoding)?;
                if stack.len() == 64 {
                    return Err(limit("RTF nesting limit exceeded"));
                }
                stack.push(state);
                state.visible_picture_metadata = false;
            }
            b'}' => {
                fallback = 0;
                flush(&mut raw, &mut text, &mut doc, state.encoding)?;
                let restored = stack.pop().ok_or_else(|| bad("Unbalanced RTF group"))?;
                if state.emphasis != restored.emphasis {
                    emphasis.finish_run(text.len(), state.emphasis);
                }
                pictures.close();
                state = restored;
                if stack.is_empty() {
                    closed = true;
                }
            }
            b'\r' | b'\n' => {
                if group_start == i - 1 {
                    group_start = i;
                }
                if starred_destination == Some(i - 1) {
                    starred_destination = Some(i);
                }
            }
            b'\\' => {
                let c = *bytes.get(i).ok_or_else(|| bad("Truncated RTF escape"))?;
                i += 1;
                if !c.is_ascii_alphabetic() {
                    pictures.reject_active();
                }
                if matches!(c, b'\\' | b'{' | b'}') {
                    if fallback > 0 {
                        fallback -= 1;
                    } else if !state.skip && !state.deleted && !state.hidden {
                        raw.push(c);
                    }
                    continue;
                }
                if c == b'\'' {
                    let h = std::str::from_utf8(
                        bytes
                            .get(i..i + 2)
                            .ok_or_else(|| bad("Truncated RTF hex escape"))?,
                    )
                    .map_err(|_| bad("Invalid RTF hex escape"))?;
                    let value =
                        u8::from_str_radix(h, 16).map_err(|_| bad("Invalid RTF hex escape"))?;
                    i += 2;
                    if fallback > 0 {
                        fallback -= 1;
                    } else if !state.skip && !state.deleted && !state.hidden {
                        raw.push(value);
                    }
                    continue;
                }
                flush(&mut raw, &mut text, &mut doc, state.encoding)?;
                // A whole control symbol counts as one Unicode fallback token.
                if fallback > 0 && !c.is_ascii_alphabetic() {
                    fallback -= 1;
                    continue;
                }
                if c == b'*' {
                    if group_start == i - 2 && !state.skip {
                        starred_destination = Some(i);
                    }
                    state.skip = true;
                    state.picture_scope = PictureScope::Excluded;
                    continue;
                }
                if matches!(c, b'~' | b'-' | b'_') {
                    if fallback > 0 {
                        fallback -= 1;
                    } else if !state.skip && !state.deleted && !state.hidden {
                        append(
                            &mut text,
                            if c == b'~' {
                                "\u{a0}"
                            } else if c == b'_' {
                                "\u{2011}"
                            } else {
                                "\u{ad}"
                            },
                            &mut doc.truncated,
                        );
                    }
                    continue;
                }
                if !c.is_ascii_alphabetic() {
                    continue;
                }
                let start = i - 1;
                while i < bytes.len() && bytes[i].is_ascii_alphabetic() {
                    i += 1;
                    if i - start > 32 {
                        return Err(limit("RTF control word exceeds limit"));
                    }
                }
                let word = &bytes[start..i];
                let number_start = i;
                if bytes.get(i) == Some(&b'-') {
                    i += 1;
                }
                while i < bytes.len() && bytes[i].is_ascii_digit() {
                    i += 1;
                    if i - number_start > 11 {
                        return Err(bad("RTF numeric overflow"));
                    }
                }
                let number = if i > number_start {
                    Some(
                        std::str::from_utf8(&bytes[number_start..i])
                            .unwrap()
                            .parse::<i32>()
                            .map_err(|_| bad("Invalid RTF number"))?,
                    )
                } else {
                    None
                };
                if bytes.get(i) == Some(&b' ') {
                    i += 1;
                }
                if word == b"bin" {
                    fallback = fallback.saturating_sub(1);
                    let n = number
                        .filter(|n| *n >= 0)
                        .ok_or_else(|| bad("Invalid RTF binary length"))?
                        as usize;
                    let end = i
                        .checked_add(n)
                        .filter(|n| *n <= bytes.len())
                        .ok_or_else(|| bad("Truncated RTF binary data"))?;
                    if let Some(picture) = &mut pictures.active {
                        cx.check()?;
                        if !picture.binary(i, end) {
                            pictures.reject_active();
                        }
                    }
                    i = end;
                    continue;
                }
                // Ignore the complete fallback word, including its parameter.
                if fallback > 0 {
                    fallback -= 1;
                    continue;
                }
                if let Some(picture) = &mut pictures.active {
                    if !picture.metadata(word, number) {
                        if word == b"jpegblip" {
                            pictures.omit(Some(ReflowImageKind::Jpeg));
                        }
                        pictures.reject_active();
                    }
                    continue;
                }
                // A visible picture may already be ineligible because of placement, budget or
                // malformed metadata. Read only its top-level kind for the omission warning.
                if state.visible_picture_metadata && word == b"jpegblip" {
                    pictures.omit(Some(ReflowImageKind::Jpeg));
                }
                // Shape results retain their legacy text, but their pictures are drawing content.
                // A leading starred shppict keeps the text skip and only enables omission tracking.
                if (state.picture_scope != PictureScope::Excluded
                    && matches!(word, b"shp" | b"shpgrp" | b"shpinst" | b"shprslt" | b"shptxt"
                        | b"shppict" | b"nonshppict"))
                    || (word == b"shppict" && starred_destination == Some(start - 1))
                {
                    state.picture_scope = PictureScope::Shape;
                }
                if word == b"pict" && !state.deleted && !state.hidden {
                    state.visible_picture_metadata = state.picture_scope != PictureScope::Excluded;
                    match state.picture_scope {
                        PictureScope::Body => {
                            let destination = stack.len() > 1 && group_start == start - 1 && number.is_none();
                            let empty = hard_paragraph_start && !state.in_table && text.is_empty() && high.is_none();
                            pictures.start(&doc, destination && empty);
                        }
                        PictureScope::Shape => pictures.omitted = true,
                        PictureScope::Excluded => {}
                    }
                }
                if matches!(
                    word,
                    b"fonttbl"
                        | b"colortbl"
                        | b"stylesheet"
                        | b"info"
                        | b"pict"
                        | b"object"
                        | b"fldinst"
                        | b"header"
                        | b"footer"
                        | b"headerl"
                        | b"headerr"
                        | b"headerf"
                        | b"footerl"
                        | b"footerr"
                        | b"footerf"
                        | b"datafield"
                        | b"themedata"
                        | b"datastore"
                        | b"xmlnstbl"
                ) {
                    state.skip = true;
                    state.picture_scope = PictureScope::Excluded;
                    continue;
                }
                if state.skip {
                    if state.picture_scope == PictureScope::Shape {
                        match word {
                            b"deleted" => state.deleted = number != Some(0),
                            b"v" => state.hidden = number != Some(0),
                            b"plain" => { state.deleted = false; state.hidden = false; }
                            _ => {}
                        }
                    }
                    continue;
                }
                match word {
                    // Revision and hidden-text visibility are group-scoped character properties.
                    b"deleted" => state.deleted = number != Some(0),
                    b"v" => state.hidden = number != Some(0),
                    b"pard" => state.in_table = false,
                    b"trowd" | b"intbl" | b"itap" if !state.deleted && !state.hidden => {
                        state.in_table = word == b"trowd" || number != Some(0);
                        if state.in_table {
                            pictures.discard_pending();
                            hard_paragraph_start = false;
                        }
                    }
                    b"b" | b"i" | b"plain" => {
                        let previous = state.emphasis;
                        if word == b"plain" {
                            state.deleted = false;
                            state.hidden = false;
                            state.emphasis = 0;
                        } else {
                            let mask = if word == b"b" { 1 } else { 2 };
                            if number == Some(0) { state.emphasis &= !mask; }
                            else { state.emphasis |= mask; }
                        }
                        if state.emphasis != previous { emphasis.finish_run(text.len(), previous); }
                    }
                    b"uc" => {
                        state.uc = number
                            .filter(|v| *v >= 0 && *v <= 16)
                            .ok_or_else(|| bad("Invalid RTF Unicode fallback count"))?
                            as usize;
                    }
                    b"u" => {
                        let n = number
                            .filter(|v| *v >= -32768 && *v <= 65535)
                            .ok_or_else(|| bad("Invalid RTF Unicode value"))?;
                        if !state.deleted && !state.hidden {
                            unicode(n as u16, &mut high, &mut text, &mut doc)?;
                        }
                        fallback = state.uc;
                    }
                    b"par" | b"line" | b"page" | b"sect" if !state.deleted && !state.hidden => {
                        if high.is_some() {
                            return Err(bad("Unpaired RTF surrogate"));
                        }
                        // A soft line break emits a legacy block inside the same RTF paragraph.
                        let hard_break = word != b"line";
                        pictures.paragraph(&mut doc, section,
                            hard_break && hard_paragraph_start && !state.in_table && text.is_empty(), bytes, cx)?;
                        hard_paragraph_start = hard_break;
                        emphasis.paragraph(&mut doc, section, &text, state.emphasis);
                        text.clear();
                        cell_end = None;
                    }
                    b"row" | b"nestrow" if !state.deleted && !state.hidden => {
                        pictures.discard_pending();
                        hard_paragraph_start = false;
                        // A cell marker terminates the final cell; earlier markers and
                        // authored tabs are content. A full buffer may omit the marker.
                        let end = text.len() - usize::from(cell_end == Some(text.len()));
                        emphasis.paragraph(&mut doc, section, &text[..end], state.emphasis);
                        text.clear();
                        cell_end = None;
                    }
                    b"cell" | b"nestcell" if !state.deleted && !state.hidden => {
                        pictures.discard_pending();
                        hard_paragraph_start = false;
                        let before = text.len();
                        append(&mut text, "\t", &mut doc.truncated);
                        cell_end = (text.len() > before).then_some(text.len());
                    }
                    b"tab" if !state.deleted && !state.hidden => append(&mut text, "\t", &mut doc.truncated),
                    b"lquote" if !state.deleted && !state.hidden => append(&mut text, "‘", &mut doc.truncated),
                    b"rquote" if !state.deleted && !state.hidden => append(&mut text, "’", &mut doc.truncated),
                    b"ldblquote" if !state.deleted && !state.hidden => append(&mut text, "“", &mut doc.truncated),
                    b"rdblquote" if !state.deleted && !state.hidden => append(&mut text, "”", &mut doc.truncated),
                    b"emspace" if !state.deleted && !state.hidden => unicode(0x2003, &mut high, &mut text, &mut doc)?,
                    b"enspace" if !state.deleted && !state.hidden => unicode(0x2002, &mut high, &mut text, &mut doc)?,
                    b"emdash" if !state.deleted && !state.hidden => append(&mut text, "\u{2014}", &mut doc.truncated),
                    b"endash" if !state.deleted && !state.hidden => append(&mut text, "\u{2013}", &mut doc.truncated),
                    b"bullet" if !state.deleted && !state.hidden => append(&mut text, "\u{2022}", &mut doc.truncated),
                    b"ansicpg" => {
                        let n = number.ok_or_else(|| bad("Missing RTF codepage"))?;
                        let label = match n {
                            65001 => "utf-8".into(),
                            932 => "shift_jis".into(),
                            936 => "gbk".into(),
                            949 => "euc-kr".into(),
                            950 => "big5".into(),
                            n => format!("windows-{n}"),
                        };
                        state.encoding = Encoding::for_label(label.as_bytes())
                            .ok_or_else(|| unsupported("RTF codepage is unsupported"))?;
                    }
                    b"mac" | b"pc" | b"pca" | b"upr" => {
                        return Err(unsupported("This RTF text encoding variant is unsupported"))
                    }
                    _ => {}
                }
            }
            _ => {
                if stack.is_empty() {
                    return Err(bad("RTF text outside a group"));
                }
                if let Some(picture) = &mut pictures.active {
                    if !picture.hex(b, i - 1) {
                        pictures.reject_active();
                    }
                } else if fallback > 0 {
                    fallback -= 1;
                } else if !state.skip && !state.deleted && !state.hidden {
                    if high.is_some() {
                        return Err(bad("Unpaired RTF surrogate"));
                    }
                    raw.push(b);
                    if raw.len() >= 16384 && state.encoding.is_single_byte() {
                        flush(&mut raw, &mut text, &mut doc, state.encoding)?;
                        cx.check()?;
                    }
                }
            }
        }
        if raw.len() > 8 * 1024 * 1024 {
            return Err(limit("RTF text run exceeds bounds"));
        }
    }
    if !closed || !stack.is_empty() || high.is_some() {
        return Err(bad("Truncated RTF document"));
    }
    flush(&mut raw, &mut text, &mut doc, state.encoding)?;
    pictures.paragraph(&mut doc, section, hard_paragraph_start && text.is_empty(), bytes, cx)?;
    if !text.is_empty() {
        emphasis.paragraph(&mut doc, section, &text, state.emphasis);
    }
    if pictures.admitted {
        let omissions = if doc.has_reflow_jpeg() { JPEG_OTHER_OMISSIONS } else { OTHER_OMISSIONS };
        if let Some(warning) = doc.warnings.iter_mut().find(|warning| warning.as_str() == LEGACY_WARNING) {
            *warning = omissions.into();
        }
    }
    if pictures.jpeg_omitted_before_admission || (pictures.admitted && pictures.omitted) {
        doc.warn(OMITTED_PICTURES);
    }
    if emphasis.omitted { doc.warn("Additional RTF emphasis was omitted."); }
    Ok(doc)
}

#[cfg(test)]
mod regression_tests {
    use super::*;
    use std::fmt::Write as _;

    const JPEG: &[u8] = include_bytes!("../fixtures/reflow-checker.jpg");
    const JPEG_PROFILE_WARNING: &str = "Some JPEG pictures were omitted because their encoding or metadata is unsupported.";
    const PNG_HEX: &str = concat!(
        "89504e470d0a1a0a0000000d494844520000001000000010080200000090916836",
        "0000002149444154789c6378a1c98d1571249dc38a184635d044032e095c068d6aa089060079482a1051a7824e",
        "0000000049454e44ae426082",
    );

    fn document(input: &[u8]) -> Document {
        let mut cancel = || false;
        parse(input, &mut Context::new(&mut cancel)).unwrap()
    }

    fn png_group(hex: &str) -> String {
        format!("{{\\pict\\pngblip\\picw16\\pich16\\picwgoal1440\\pichgoal1440 {hex}}}")
    }

    fn jpeg_hex_group(encoded: &[u8], width_twips: u32) -> String {
        let mut group = format!("{{\\pict\\jpegblip\\picwgoal{width_twips} ");
        for byte in encoded {
            write!(&mut group, "{byte:02x}").unwrap();
        }
        group.push('}');
        group
    }

    fn png_bytes() -> Vec<u8> {
        (0..PNG_HEX.len()).step_by(2)
            .map(|i| u8::from_str_radix(&PNG_HEX[i..i + 2], 16).unwrap()).collect()
    }

    fn binary_png_group() -> Vec<u8> {
        binary_picture_group(r"\pngblip", &png_bytes())
    }

    fn binary_picture_group(metadata: &str, encoded: &[u8]) -> Vec<u8> {
        let mut group = format!("{{\\pict{metadata}\\bin{} ", encoded.len()).into_bytes();
        group.extend_from_slice(encoded);
        group.push(b'}');
        group
    }

    fn check_pictures(doc: Document, expected: usize) {
        assert_eq!(doc.reflow_pictures.len(), expected);
        let png = png_bytes();
        let wire = crate::encode(Ok(doc));
        assert_eq!(wire.starts_with(b"ZFD6"), expected > 0);
        // These fixtures reuse one PNG across all placements.
        assert_eq!(wire.windows(png.len()).filter(|window| *window == png.as_slice()).count(),
            usize::from(expected > 0));
    }

    fn expected_picture_wire(
        legacy: Document, magic: &[u8; 4], text_schema: u8,
        resources: &[(u8, i32, i32, &[u8])], placements: &[[i32; 4]],
    ) -> Vec<u8> {
        let mut wire = crate::encode(Ok(legacy));
        assert_eq!(wire[3] - b'0', text_schema);
        wire[..4].copy_from_slice(magic);
        wire.insert(4, text_schema);
        wire.extend_from_slice(&(resources.len() as i32).to_be_bytes());
        for &(kind, width, height, bytes) in resources {
            if magic == b"ZFD7" {
                wire.push(kind);
                wire.extend_from_slice(&width.to_be_bytes());
                wire.extend_from_slice(&height.to_be_bytes());
            }
            wire.extend_from_slice(&(bytes.len() as i32).to_be_bytes());
            wire.extend_from_slice(bytes);
        }
        wire.extend_from_slice(&(placements.len() as i32).to_be_bytes());
        for placement in placements {
            for field in placement {
                wire.extend_from_slice(&field.to_be_bytes());
            }
        }
        wire
    }

    #[test]
    fn mixed_png_and_jpeg_keep_order_widths_styles_and_exact_resources() {
        let png = png_group(PNG_HEX);
        let jpeg = jpeg_hex_group(JPEG, 720);
        let shape = format!("{{\\*\\shppict {jpeg}}}");
        let mut source = format!(
            "{{\\rtf1 \\b Lead \\u-10179?\\u-8704?\\b0\\par {png}{jpeg}\\par{shape}\\i Tail\\i0\\par "
        ).into_bytes();
        source.extend(binary_picture_group(r"\jpegblip\picwgoal2160", JPEG));
        source.push(b'}');
        let doc = document(&source);
        assert!(doc.has_reflow_jpeg());
        assert_eq!(doc.reflow_pictures.len(), 3);
        assert_eq!(text(&source), "Lead 😀\n\nTail");

        let mut legacy = Document::new("RTF");
        legacy.warnings = vec![
            "Reflow preview supports bounded standalone PNG and 8-bit grayscale or three-component JPEG pictures. Original layout, other drawings and embedded objects may be omitted.".into(),
            JPEG_OTHER_OMISSIONS.into(),
            OMITTED_PICTURES.into(),
        ];
        let section = legacy.section("Document", "document");
        for value in ["Lead 😀", "", "Tail"] {
            legacy.paragraph(section, value);
        }
        legacy.sections[0].blocks[0].styles.push(InlineStyle { start: 0, end: 7, flags: 1 });
        legacy.sections[0].blocks[2].styles.push(InlineStyle { start: 0, end: 4, flags: 2 });
        let expected = expected_picture_wire(legacy, b"ZFD7", 2,
            &[(1, 16, 16, &png_bytes()), (2, 16, 16, JPEG)],
            &[[0, 1, 96, 0], [0, 1, 48, 1], [0, 3, 144, 1]]);
        assert_eq!(crate::encode(Ok(doc)), expected);
    }

    #[test]
    fn png_and_hidden_jpeg_keep_the_original_zfd6_bytes_and_warnings() {
        let png = png_group(PNG_HEX);
        let jpeg = jpeg_hex_group(JPEG, 720);
        let hidden = format!("{{\\v {jpeg}}}{{\\deleted {jpeg}}}{{\\header {jpeg}}}\
            {{\\*\\private {jpeg}}}{{\\*\\shppict{{\\v {jpeg}}}{{\\*\\private {jpeg}}}}}");
        let mut legacy = Document::new("RTF");
        legacy.warnings = vec![
            "Reflow preview supports bounded standalone PNG pictures. Original layout, other drawings and embedded objects may be omitted.".into(),
            "RTF preview omits objects, headers, footers and font-specific codepages.".into(),
        ];
        let section = legacy.section("Document", "document");
        legacy.paragraph(section, "");
        legacy.paragraph(section, "Body");
        let expected = expected_picture_wire(legacy, b"ZFD6", 1, &[(1, 16, 16, &png_bytes())], &[[0, 0, 96, 0]]);
        for suffix in ["", hidden.as_str()] {
            let source = format!("{{\\rtf1 {png}\\par {suffix}Body}}");
            assert_eq!(crate::encode(Ok(document(source.as_bytes()))), expected);
        }
    }

    #[test]
    fn visible_jpeg_omissions_before_admission_warn_with_no_picture_output() {
        let jpeg = jpeg_hex_group(JPEG, 720);
        for (body, expected) in [
            (format!("Before{jpeg}\\par After"), "Before\nAfter"),
            (format!("{jpeg}After\\par Next"), "After\nNext"),
            (format!("{{\\*\\shppict {jpeg}}}\\par After"), "\nAfter"),
            (format!("{{\\shp{{\\shprslt {jpeg}}}}}\\par After"), "\nAfter"),
            (r"{\pict\jpegblip a}\par After".into(), "\nAfter"),
            (format!("{{\\pict\\pngblip\\jpegblip {PNG_HEX}}}\\par After"), "\nAfter"),
            (format!("{}\\par After", jpeg.replace(r"\jpegblip", r"\jpegblip\pngblip")), "\nAfter"),
        ] {
            let source = format!("{{\\rtf1 {body}}}");
            let doc = document(source.as_bytes());
            assert_eq!(text(source.as_bytes()), expected);
            assert!(!doc.truncated);
            assert!(doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES));
            assert!(!doc.warnings.iter().any(|warning| warning == JPEG_PROFILE_WARNING));
            check_pictures(doc, 0);
        }
    }

    #[test]
    fn unsupported_jpeg_profile_keeps_prose_and_reports_the_shared_warning() {
        let mut unsupported = JPEG.to_vec();
        assert_eq!(&unsupported[0x59..0x5b], b"\xff\xc0");
        unsupported[0x5a] = 0xc2; // Signal progressive SOF.
        let jpeg = jpeg_hex_group(&unsupported, 720);
        let source = format!("{{\\rtf1 Before\\par {jpeg}\\par After}}");
        let doc = document(source.as_bytes());
        assert_eq!(text(source.as_bytes()), "Before\n\nAfter");
        assert_eq!(doc.warnings, [
            "Text and structure preview; page layout, drawings and embedded objects are omitted.",
            LEGACY_WARNING,
            JPEG_PROFILE_WARNING,
        ]);
        assert!(!doc.truncated);
        check_pictures(doc, 0);
    }

    #[test]
    fn rejected_jpeg_rows_leave_room_for_later_png_in_same_paragraph() {
        let malformed = r"{\pict\jpegblip 00}";
        let binary = binary_picture_group(r"\jpegblip", b"\0");
        let wrapped_png = format!("{}\r\n {}\t{}", &PNG_HEX[..1], &PNG_HEX[1..11], &PNG_HEX[11..]);
        let mut source = br"{\rtf1 Before\par ".to_vec();
        for row in 0..MAX_REFLOW_PICTURES {
            source.extend_from_slice(if row % 2 == 0 { malformed.as_bytes() } else { &binary });
        }
        source.extend_from_slice(format!("{}\\par After}}", png_group(&wrapped_png)).as_bytes());
        let doc = document(&source);
        assert_eq!(text(&source), "Before\n\nAfter");
        assert_eq!(doc.reflow_pictures[0].before_block, 1);
        assert!(doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES));
        assert!(doc.warnings.iter().any(|warning| warning == JPEG_PROFILE_WARNING));
        check_pictures(doc, 1);
    }

    fn jpeg_with_untrusted_entropy(total_bytes: usize, entropy_byte: u8) -> Vec<u8> {
        let mut jpeg = JPEG[..0xaa].to_vec(); // Baseline headers through the SOS header.
        jpeg.resize(total_bytes - 2, entropy_byte);
        jpeg.extend_from_slice(b"\xff\xd9");
        jpeg
    }

    #[test]
    fn header_accepted_jpeg_rows_cannot_displace_later_png_at_either_boundary() {
        let jpeg = jpeg_with_untrusted_entropy(0xad, 0);
        let mut rows = String::new();
        for width in 1..=MAX_REFLOW_PICTURES {
            rows.push_str(&jpeg_hex_group(&jpeg, (width * 15) as u32));
        }
        let control = document(format!("{{\\rtf1 {rows}\\par After}}").as_bytes());
        assert!(control.has_reflow_jpeg());
        assert_eq!(control.reflow_pictures.len(), MAX_REFLOW_PICTURES);

        let png = png_group(PNG_HEX);
        for (separator, anchor, prose) in [("", 1, "Before\n\nAfter"), ("\\par", 2, "Before\n\n\nAfter")] {
            let source = format!("{{\\rtf1 Before\\par {rows}{separator}{png}\\par After}}");
            let doc = document(source.as_bytes());
            assert_eq!(text(source.as_bytes()), prose);
            let (last, earlier) = doc.reflow_pictures.split_last().unwrap();
            assert_eq!(earlier.len(), MAX_REFLOW_PICTURES - 1);
            for (index, picture) in earlier.iter().enumerate() {
                assert_eq!((picture.before_block, picture.display_width), (1, index as u32 + 1));
                assert_eq!(doc.reflow_images[picture.resource].encoded, jpeg);
            }
            assert_eq!((last.before_block, last.display_width), (anchor, 96));
            assert_eq!(doc.reflow_images[last.resource].encoded, png_bytes());
            assert!(doc.warnings.iter().any(|warning| warning == crate::JPEG_BUDGET_WARNING));
        }

        let bad_png = png_group("00");
        let source = format!("{{\\rtf1 {rows}{bad_png}\\par After}}");
        let doc = document(source.as_bytes());
        assert_eq!(doc.reflow_pictures.len(), MAX_REFLOW_PICTURES);
        assert!(doc.reflow_images.iter().all(|image| image.kind == ReflowImageKind::Jpeg));
        assert!(!doc.warnings.iter().any(|warning| warning == crate::JPEG_BUDGET_WARNING));
    }

    #[test]
    fn earlier_jpeg_resources_at_the_shared_encoded_budget_leave_room_for_png() {
        let mut source = br"{\rtf1 ".to_vec();
        for byte in 1..=4 {
            let jpeg = jpeg_with_untrusted_entropy(MAX_REFLOW_IMAGE_BYTES, byte);
            source.extend(binary_picture_group(r"\jpegblip", &jpeg));
            source.extend_from_slice(br"\par");
        }
        source.extend_from_slice(format!("{}\\par After}}", png_group(PNG_HEX)).as_bytes());
        let doc = document(&source);
        assert_eq!(text(&source), "\n\n\n\n\nAfter");
        assert_eq!(doc.reflow_pictures.iter().map(|p| p.before_block).collect::<Vec<_>>(), [0, 1, 2, 4]);
        for (index, picture) in doc.reflow_pictures[..3].iter().enumerate() {
            assert_eq!(doc.reflow_images[picture.resource].encoded,
                jpeg_with_untrusted_entropy(MAX_REFLOW_IMAGE_BYTES, index as u8 + 1));
        }
        let last = doc.reflow_pictures.last().unwrap();
        assert_eq!(doc.reflow_images[last.resource].encoded, png_bytes());
        assert!(doc.warnings.iter().any(|warning| warning == crate::JPEG_BUDGET_WARNING));
    }

    #[test]
    fn image_free_rtf_preserves_exact_legacy_warning_order_and_wire() {
        let actual = document(br"{\rtf1 Before\par\par{\v Hidden}After}");
        let mut legacy = Document::new("RTF");
        legacy.warnings = vec![
            "Text and structure preview; page layout, drawings and embedded objects are omitted.".into(),
            "RTF preview omits pictures, objects, headers, footers and font-specific codepages.".into(),
        ];
        let section = legacy.section("Document", "document");
        for value in ["Before", "", "After"] {
            legacy.paragraph(section, value);
        }
        assert_eq!(crate::encode(Ok(actual)), crate::encode(Ok(legacy)));
    }

    #[test]
    fn standalone_and_trailing_png_keep_original_bytes_empty_blocks_and_emphasis() {
        let pict = png_group(PNG_HEX);
        let source = format!("{{\\rtf1 \\b Before\\b0\\par {pict}\\par {{\\i After}}\\par{pict}}}");
        let doc = document(source.as_bytes());
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(), ["Before", "", "After"]);
        assert_eq!(blocks[0].styles, [InlineStyle { start: 0, end: 6, flags: 1 }]);
        assert!(blocks[1].styles.is_empty());
        assert_eq!(blocks[2].styles, [InlineStyle { start: 0, end: 5, flags: 2 }]);
        assert_eq!(doc.reflow_pictures.iter().map(|p| (p.section, p.before_block, p.display_width))
            .collect::<Vec<_>>(), [(0, 1, 96), (0, 3, 96)]);
        assert!(doc.warnings.iter().any(|w| w == OTHER_OMISSIONS));
        assert!(!doc.warnings.iter().any(|w| w == LEGACY_WARNING || w == OMITTED_PICTURES));
        check_pictures(doc, 2);
    }

    #[test]
    fn picture_goal_width_uses_logical_pixels_and_respects_the_cap() {
        let mut picture = Picture {
            kind: None, width_twips: 0, payload: None,
        };
        assert_eq!(picture.display_width(), 0);
        assert!(picture.metadata(b"picwgoal", Some(1440)));
        assert_eq!(picture.display_width(), 96);
        assert!(picture.metadata(b"picwgoal", Some(i32::MAX)));
        assert_eq!(picture.display_width(), 4096);
    }

    #[test]
    fn picture_only_paragraph_accepts_binary_and_hex_with_shared_anchor() {
        let mut source = br"{\rtf1 ".to_vec();
        source.extend(binary_png_group());
        source.extend_from_slice(format!("{}\\par Visible}}", png_group(PNG_HEX)).as_bytes());
        let doc = document(&source);
        assert_eq!(text(&source), "\nVisible");
        assert_eq!(doc.reflow_pictures.iter().map(|p| (p.section, p.before_block, p.display_width))
            .collect::<Vec<_>>(), [(0, 0, 0), (0, 0, 96)]);
        assert!(!doc.warnings.iter().any(|w| w == LEGACY_WARNING || w == OMITTED_PICTURES));
        check_pictures(doc, 2);
    }

    #[test]
    fn shape_result_picture_keeps_legacy_blocks_and_styles_without_a_placement() {
        let pict = png_group(PNG_HEX);
        let shape = format!("{{\\shp\\shpleft0\\shptop0\\shpright1440\\shpbottom1440{{\\*\\shpinst}}{{\\shprslt {pict}}}}}");
        let fallback = r"{\shp{\shprslt {\b Shape \u-10179?\u-8704?}}}";
        let source = format!("{{\\rtf1 \\b Before\\b0\\par {pict}\\par{shape}\\par{fallback}\\par\\i After}}");
        let doc = document(source.as_bytes());
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["Before", "", "", "Shape 😀", "After"]);
        assert_eq!(text(source.as_bytes()), "Before\n\n\nShape 😀\nAfter");
        assert_eq!(blocks[0].styles, [InlineStyle { start: 0, end: 6, flags: 1 }]);
        assert!(blocks[1].styles.is_empty());
        assert!(blocks[2].styles.is_empty());
        assert_eq!(blocks[3].styles, [InlineStyle { start: 0, end: 8, flags: 1 }]);
        assert_eq!(blocks[4].styles, [InlineStyle { start: 0, end: 5, flags: 2 }]);
        assert_eq!(doc.reflow_pictures.iter().map(|p| (p.section, p.before_block, p.display_width))
            .collect::<Vec<_>>(), [(0, 1, 96)]);
        assert!(doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES));
        check_pictures(doc, 1);
    }

    #[test]
    fn visible_starred_shape_pictures_keep_the_mixed_document_omission_warning() {
        let pict = png_group(PNG_HEX);
        let starred = format!("{{\\*\\shppict {pict}}}");
        for (shape, omitted) in [
            (starred.clone(), true),
            (format!("{{\\*\r\n\\shppict {pict}}}"), true),
            (format!("{{\\v {starred}}}"), false),
            (format!("{{\\deleted {starred}}}"), false),
            (format!("{{\\header {starred}}}"), false),
            (format!("{{\\*\\private {starred}}}"), false),
            (format!("{{\\*\\shppict{{\\v {pict}}}}}"), false),
            (format!("{{\\*\\shppict{{\\*\\private {pict}}}}}"), false),
            (r"{\*\shppict}".into(), false),
        ] {
            let source = format!("{{\\rtf1 Before\\par {pict}\\par{shape}\\par After}}");
            let doc = document(source.as_bytes());
            assert_eq!(text(source.as_bytes()), "Before\n\n\nAfter", "{shape}");
            assert_eq!(doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES), omitted, "{shape}");
            assert!(!doc.warnings.iter().any(|warning| warning == LEGACY_WARNING));
            check_pictures(doc, 1);
        }
    }

    #[test]
    fn inline_soft_break_and_table_pictures_do_not_leave_stale_anchors() {
        let pict = png_group(PNG_HEX);
        for (body, expected) in [
            (format!("Head {pict}tail\\par Next"), "Head tail\nNext"),
            (format!("{pict}{{\\header hidden\\par}}After\\par Next"), "After\nNext"),
            (format!("{pict}Trailing text"), "Trailing text"),
            (format!("Head\\line{pict}\\par Next"), "Head\n\nNext"),
            (format!("{pict}\\line\\par Next"), "\n\nNext"),
            (format!("\\trowd\\intbl {pict}\\par\\pard Next"), "\nNext"),
        ] {
            let source = format!("{{\\rtf1 {body}}}");
            let doc = document(source.as_bytes());
            assert_eq!(text(source.as_bytes()), expected, "{body}");
            assert!(doc.warnings.iter().any(|warning| warning == LEGACY_WARNING));
            assert!(!doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES));
            check_pictures(doc, 0);
        }
    }

    #[test]
    fn hidden_deleted_and_skipped_destinations_do_not_publish_pictures() {
        let pict = png_group(PNG_HEX);
        let source = format!(
            "{{\\rtf1 {{\\v {pict}\\par}}{{\\deleted {pict}\\par}}{{\\header {pict}\\par}}{{\\*\\private {pict}\\par}}Body}}"
        );
        let doc = document(source.as_bytes());
        assert_eq!(text(source.as_bytes()), "Body");
        assert!(doc.warnings.iter().any(|warning| warning == LEGACY_WARNING));
        assert!(!doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES));
        check_pictures(doc, 0);
    }

    #[test]
    fn optional_picture_errors_and_budgets_preserve_readable_body_text() {
        let too_large = format!("{PNG_HEX}{}", "00".repeat(MAX_REFLOW_IMAGE_BYTES));
        let groups = format!("{}{}{}{}{{\\pict\\emfblip 00}}",
            png_group("abc"), png_group("z1"), png_group("0000"), png_group(&too_large));
        let source = format!("{{\\rtf1 Before\\par {groups}\\par After}}");
        let doc = document(source.as_bytes());
        assert_eq!(text(source.as_bytes()), "Before\n\nAfter");
        assert!(doc.warnings.iter().any(|warning| warning == LEGACY_WARNING));
        assert!(!doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES));
        assert!(!doc.truncated);
        check_pictures(doc, 0);

        let groups = png_group(PNG_HEX).repeat(MAX_REFLOW_PICTURES + 1);
        let source = format!("{{\\rtf1 {groups}\\par After}}");
        let doc = document(source.as_bytes());
        assert_eq!(text(source.as_bytes()), "\nAfter");
        assert!(doc.warnings.iter().any(|warning| warning == OMITTED_PICTURES));
        assert!(!doc.warnings.iter().any(|warning| warning == LEGACY_WARNING));
        assert!(!doc.truncated);
        check_pictures(doc, MAX_REFLOW_PICTURES);
    }

    #[test]
    fn picture_collection_keeps_cancellation() {
        let source = format!("{{\\rtf1 {}}}", png_group(&"00".repeat(8192)));
        let mut checks = 0;
        let mut cancel = || {
            checks += 1;
            checks == 2
        };
        let error = parse(source.as_bytes(), &mut Context::new(&mut cancel)).unwrap_err();
        assert_eq!(error.code, "CANCELLED");
    }

    #[test]
    fn binary_picture_polling_propagates_cancellation_before_copy_and_admission() {
        for picture in [binary_png_group(), binary_picture_group(r"\jpegblip", JPEG)] {
            let mut source = br"{\rtf1 ".to_vec();
            source.extend(picture);
            source.extend_from_slice(br"\par After}");
            // These short inputs reach neither periodic scanner checkpoint after the initial check.
            for cancel_at in [2, 3, 4] {
                let mut checks = 0;
                let mut cancel = || {
                    checks += 1;
                    checks == cancel_at
                };
                let error = parse(&source, &mut Context::new(&mut cancel)).unwrap_err();
                assert_eq!(error.code, "CANCELLED");
            }
        }
    }

    #[test]
    fn emphasis_follows_nested_groups_and_retained_utf16_text() {
        let source = br"{\rtf1 A{\b B{\i \u-10179?\u-8704?}{\v hidden}{\deleted old}{\header hidden}{\b0 C}\par D\plain E}F\page\i\u946?\cell\row}";
        let doc = document(source);
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(), ["AB😀C", "DEF", "β"]);
        let runs = |b: &crate::Block| b.styles.iter().map(|s| (s.start, s.end, s.flags)).collect::<Vec<_>>();
        assert_eq!(runs(&blocks[0]), [(1, 2, 1), (2, 4, 3)]);
        assert_eq!(runs(&blocks[1]), [(0, 1, 1)]);
        assert_eq!(runs(&blocks[2]), [(0, 1, 2)]);
        assert_eq!(&crate::encode(Ok(doc))[..4], b"ZFD2");
        assert_eq!(&crate::encode(Ok(document(br"{\rtf1 A{\b}{\v\i hidden}B}")))[..4], b"ZFD1");
    }

    #[test]
    fn emphasis_budget_preserves_all_body_text() {
        let source = format!("{{\\rtf1 {}}}", "{\\b X}Y".repeat(MAX_STYLE_RUNS + 1));
        let doc = document(source.as_bytes());
        assert_eq!(doc.sections[0].blocks[0].text, "XY".repeat(MAX_STYLE_RUNS + 1));
        assert_eq!(doc.sections[0].blocks[0].styles.len(), MAX_STYLE_RUNS);
        assert!(doc.warnings.iter().any(|w| w.contains("emphasis")));
        assert!(!doc.truncated);
    }

    #[test]
    fn style_end_is_clipped_to_the_emitted_block() {
        let source = format!("{{\\rtf1 {}\\par\\b A\\u-10179?\\u-8704?B\\cell\\row}}", "x".repeat(crate::TEXT - 5));
        let doc = document(source.as_bytes());
        assert!(doc.truncated);
        let block = &doc.sections[0].blocks[1];
        assert_eq!(block.text, "A😀");
        assert_eq!(block.styles, [InlineStyle { start: 0, end: 3, flags: 1 }]);
    }
    fn text(input: &[u8]) -> String {
        document(input)
            .sections
            .into_iter()
            .flat_map(|s| s.blocks)
            .map(|b| b.text)
            .collect::<Vec<_>>()
            .join("\n")
    }
    #[test]
    fn codepage_body_bytes_survive_escapes_and_group_flushes() {
        let escaped = br"{\rtf1\ansi\ansicpg1252 \'ef\'bb\'bfBell\par \'ff\'feAB\par \'fe\'ffCD}";
        let literal = b"{\\rtf1\\ansi\\ansicpg1252 {\xef\xbb\xbfBell}\\par {\xff\xfeAB}\\par {\xfe\xffCD}}";
        let split = b"{\\rtf1\\ansi\\ansicpg1252 \xef{\xbb}\xbfBell\\par \xff{\xfe}AB\\par \xfe{\xff}CD}";
        for input in [escaped.as_slice(), literal.as_slice(), split.as_slice()] {
            assert_eq!(text(input), "ï»¿Bell\nÿþAB\nþÿCD");
        }
    }

    #[test]
    fn utf8_body_keeps_feff_and_restores_the_outer_codepage_after_emphasis() {
        let input = br"{\rtf1\ansi\ansicpg1252 A{\ansicpg65001\i \'ef\'bb\'bf\'f0\'9f\'98\'80}\'ef\'bb\'bfZ}";
        let doc = document(input);
        let block = &doc.sections[0].blocks[0];
        assert_eq!(block.text, "A\u{feff}😀ï»¿Z");
        assert_eq!(block.styles, [InlineStyle { start: 1, end: 4, flags: 2 }]);
    }

    #[test]
    fn utf8_body_rejects_malformed_bytes_including_a_utf16_signature() {
        for input in [
            br"{\rtf1\ansi\ansicpg65001 \'ff\'feAB}".as_slice(),
            br"{\rtf1\ansi\ansicpg65001 \'ef\'bb\'bf\'80}",
            br"{\rtf1\ansi\ansicpg65001 \'c3}",
        ] {
            let error = crate::preview_for_picker(input, &mut || false).unwrap_err();
            assert_eq!((error.code, error.message), ("MALFORMED", "Malformed RTF codepage text"));
        }
    }

    #[test]
    fn bom_before_rtf_header_is_outside_the_body_codepage() {
        for prefix in [b"\xef\xbb\xbf".as_slice(), b"\xff\xfe", b"\xfe\xff"] {
            let input = [prefix, br"{\rtf1 Bell}"].concat();
            assert!(crate::preview(&input, "sample.rtf", &mut || false).is_err());
            assert!(crate::preview_for_picker(&input, &mut || false).is_err());
        }
    }

    #[test]
    fn header_and_footer_destinations_never_enter_body_text() {
        for destination in [
            "header", "headerl", "headerr", "headerf",
            "footer", "footerl", "footerr", "footerf",
        ] {
            let source = format!(
                "{{\\rtf1\\ansi\\titlepg Before\\par{{\\{destination} Omitted {{\\b running text}}\\par}}After\\par}}"
            );
            assert_eq!(text(source.as_bytes()), "Before\nAfter", "{destination}");
        }
    }

    #[test]
    fn hidden_text_preserves_visible_prose_and_group_scoped_resets() {
        for (input, expected) in [
            (br"{\rtf1 A{\v hidden}B}".as_slice(), "AB"),
            (br"{\rtf1 A\v hidden\v0 B}", "AB"),
            (br"{\rtf1 A{\v hidden{\v0 B}hidden}C}", "ABC"),
            (br"{\rtf1 A{\v0 B}C}", "ABC"),
            (br"{\rtf1 A{\v1 hidden{\b still hidden}\plain B}C}", "ABC"),
            (br"{\rtf1 A{\deleted old\v0 old}{\v hidden\deleted0 hidden}\plain B}", "AB"),
            (br"{\rtf1 A{\header\v0 hidden}B}", "AB"),
        ] {
            let doc = document(input);
            assert!(!doc.truncated, "{input:?}");
            assert_eq!(text(input), expected, "{input:?}");
        }
    }

    #[test]
    fn hidden_text_controls_and_unicode_fallback_do_not_enter_body() {
        let input = br"{\rtf1\ansi A{\v raw\'e9\\\{\}\~\-\_\tab\lquote\rquote\ldblquote\rdblquote\emdash\endash\bullet\u945?\u-10179?\u-8704?\par\line\page\sect\cell\nestcell\row\nestrow}\u946?B}";
        assert_eq!(text(input), "AβB");
        assert_eq!(text(br"{\rtf1 A\v\uc2\u945??\v0\u946??B}"), "AβB");
    }

    #[test]
    fn tracked_deletions_preserve_current_text_and_group_scoped_resets() {
        for (input, expected) in [
            (br"{\rtf1\ansi Pay {\deleted 10}{\revised 20}.}".as_slice(), "Pay 20."),
            (br"{\rtf1 A{\deleted old{\deleted0 B}old}C}", "ABC"),
            (br"{\rtf1 A\deleted old\deleted0 B}", "AB"),
            (br"{\rtf1 A{\deleted1 old}{\revised1 B}\deleted0 C}", "ABC"),
            (br"{\rtf1 A\deleted old\revised still old\revised0 old\deleted0 B}", "AB"),
            (br"{\rtf1 A{\deleted old\plain B}C}", "ABC"),
            (br"{\rtf1 A{\header\deleted0 hidden}B{\revised C}\revised0 D}", "ABCD"),
        ] {
            let doc = document(input);
            assert!(!doc.truncated, "{input:?}");
            assert_eq!(text(input), expected, "{input:?}");
        }
    }

    #[test]
    fn deleted_text_controls_and_unicode_fallback_do_not_enter_current_body() {
        let input = br"{\rtf1\ansi A{\deleted raw\'e9\\\{\}\~\-\_\tab\lquote\rquote\ldblquote\rdblquote\emdash\endash\bullet\u945?\u-10179?\u-8704?\par\line\page\sect\cell\nestcell\row\nestrow}\u946?B}";
        assert_eq!(text(input), "AβB");
        assert_eq!(text(br"{\rtf1 A\deleted\uc2\u945??\deleted0\u946??B}"), "AβB");
    }

    #[test]
    fn named_spaces_preserve_visible_text_and_surrogate_boundaries() {
        let visible = concat!(
            r"{\rtf1\ansi Red\emspace blue\enspace  bell",
            r"{\v\emspace\enspace}{\deleted\enspace\emspace}{\header\emspace\enspace}",
            r"\uc2\u33\emspace\enspace X}",
        );
        for picker in [false, true] {
            let read = |input: &[u8]| if picker {
                crate::preview_for_picker(input, &mut || false)
            } else {
                crate::preview(input, "spaces.rtf", &mut || false)
            };
            let doc = read(visible.as_bytes()).unwrap();
            let blocks = &doc.sections[0].blocks;
            assert_eq!(blocks.len(), 1);
            assert_eq!(blocks[0].text, "Red\u{2003}blue\u{2002} bell!X");

            for input in [
                br"{\rtf1\ansi\uc0\u-10179\emspace\u-8704X}",
                br"{\rtf1\ansi\uc0\u-10179\enspace\u-8704X}",
            ] {
                let error = read(input).unwrap_err();
                assert_eq!((error.code, error.message), ("MALFORMED", "Unpaired RTF surrogate"));
            }
            let fallback = read(br"{\rtf1\ansi\uc1\u-10179\emspace\u-8704\enspace}").unwrap();
            assert_eq!(fallback.sections[0].blocks[0].text, "😀");
        }
    }

    #[test]
    fn table_cells_rows_and_typographic_quotes_remain_readable() {
        assert_eq!(
            text(br"{\rtf1\trowd Name\cell Value\cell\row\trowd Sea\cell 12\cell\row}"),
            "Name\tValue\nSea\t12"
        );
        assert_eq!(
            text(br"{\rtf1 \ldblquote Read\rdblquote  and \lquote write\rquote .}"),
            "“Read” and ‘write’."
        );
    }

    #[test]
    fn rows_preserve_final_empty_cells_and_authored_tabs() {
        for (input, expected) in [
            (br"{\rtf1 A\cell\cell\row}".as_slice(), "A\t"),
            (br"{\rtf1 \cell\cell\cell\row}", "\t\t"),
            (br"{\rtf1 A\tab\cell\row}", "A\t"),
            (br"{\rtf1 A\tab\row}", "A\t"),
            (br"{\rtf1 A\cell\tab\row}", "A\t\t"),
            (br"{\rtf1 A\nestcell\nestcell\nestrow}", "A\t"),
            (br"{\rtf1 A\cell\par B\tab\row}", "A\t\nB\t"),
        ] {
            assert_eq!(text(input), expected, "{input:?}");
        }
    }

    #[test]
    fn omitted_cell_marker_does_not_remove_authored_tab_at_text_limit() {
        let value = "x".repeat(crate::TEXT - 1);
        let source = format!("{{\\rtf1 {value}\\tab\\cell\\row}}");
        let doc = document(source.as_bytes());
        assert!(doc.truncated);
        assert_eq!(doc.sections[0].blocks[0].text, format!("{value}\t"));
    }

    #[test]
    fn page_breaks_preserve_semantic_text_boundaries() {
        assert_eq!(
            text(br"{\rtf1 Present view shows one page at a time.\page Second page\par Keep reading.}"),
            "Present view shows one page at a time.\nSecond page\nKeep reading."
        );
        assert_eq!(
            text(br"{\rtf1 First\page\page Second\line Third}"),
            "First\n\nSecond\nThird"
        );
    }

    #[test]
    fn section_breaks_preserve_semantic_text_boundaries() {
        assert_eq!(
            text(br"{\rtf1 First\sect Second\par Third}"),
            "First\nSecond\nThird"
        );
        assert_eq!(
            text(br"{\rtf1 First\sect\sect Second}"),
            "First\n\nSecond"
        );
        assert_eq!(
            text(br"{\rtf1 Before{\header Hidden\sect text} after\sect Last}"),
            "Before after\nLast"
        );
    }

    #[test]
    fn unicode_fallback_counts_whole_tokens() {
        for input in [
            br"{\rtf1\ansi\uc1\u945\tab X}".as_slice(),
            br"{\rtf1\ansi\uc1\u945\b X}",
            br"{\rtf1\ansi\uc1\u945\bin3 abcX}",
            br"{\rtf1\ansi\uc1\u945\*X}",
            br"{\rtf1\ansi\uc1\u945\;X}",
            br"{\rtf1\ansi\uc1\u945\~X}",
            br"{\rtf1\ansi\uc1\u945\'3fX}",
            br"{\rtf1\ansi\uc1\u945\\X}",
            br"{\rtf1\ansi\uc1\u945?X}",
        ] {
            assert_eq!(text(input), "αX", "{input:?}");
        }
        assert_eq!(text(br"{\rtf1\ansi\uc1\u8226\bullet X}"), "•X");
    }
    #[test]
    fn unicode_fallback_ends_at_group_boundaries() {
        for input in [
            br"{\rtf1\ansi{\uc1\u945}X}".as_slice(),
            br"{\rtf1\ansi\uc1\u945{X}}",
            br"{\rtf1\ansi\uc2\u945?{X}}",
        ] {
            assert_eq!(text(input), "αX");
        }
    }
    #[test]
    fn unicode_fallback_preserves_surrogate_pairs() {
        assert_eq!(text(br"{\rtf1\ansi\uc1\u-10179?\u-8704?X}"), "😀X");
        assert_eq!(text(br"{\rtf1\ansi\uc0\u-10179\u-8704X}"), "😀X");
    }
    #[test]
    fn unicode_fallback_does_not_hide_binary_truncation() {
        let mut cancel = || false;
        let error = parse(
            br"{\rtf1\uc1\u945\bin20 abc}",
            &mut Context::new(&mut cancel),
        )
        .unwrap_err();
        assert_eq!(error.code, "MALFORMED");
    }
}
