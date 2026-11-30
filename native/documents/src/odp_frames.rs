//! Optional physical placements for plain ODP text frames. Semantic blocks own all text.
use crate::{
    package::Package,
    put_int,
    xml::{self, Token, Xml},
    Context, Document, Result,
};
use std::collections::BTreeMap;

const OFFICE: &str = "urn:oasis:names:tc:opendocument:xmlns:office:1.0";
const DRAW: &str = "urn:oasis:names:tc:opendocument:xmlns:drawing:1.0";
const TEXT: &str = "urn:oasis:names:tc:opendocument:xmlns:text:1.0";
const PRESENTATION: &str = "urn:oasis:names:tc:opendocument:xmlns:presentation:1.0";
const STYLE: &str = "urn:oasis:names:tc:opendocument:xmlns:style:1.0";
const SVG: &str = "urn:oasis:names:tc:opendocument:xmlns:svg-compatible:1.0";
const FO: &str = "urn:oasis:names:tc:opendocument:xmlns:xsl-fo-compatible:1.0";

type Attributes = [(String, String)];
fn only(xml: &Xml, a: &Attributes, keys: &[(&str, &str)]) -> bool {
    // Counting matched expanded names also excludes aliases that duplicate one attribute.
    a.iter().filter(|(k, _)| k != "xmlns" && !k.starts_with("xmlns:")).count()
        == keys.iter().filter(|(ns, key)| xml.attr_in(a, ns, key).is_some()).count()
}
fn name(value: &str) -> Option<&str> {
    (!value.is_empty() && value.len() <= 1024).then_some(value)
}
fn length(value: &str) -> Option<i32> {
    let (number, scale) =
        [("cm", 72000.0 / 2.54), ("mm", 72000.0 / 25.4), ("in", 72000.0), ("pt", 1000.0)]
            .into_iter()
            .find_map(|(unit, factor)| Some((value.strip_suffix(unit)?, factor)))?;
    if !number.bytes().all(|c| c.is_ascii_digit() || c == b'.') {
        return None;
    }
    let mpt = (number.parse::<f64>().ok()? * scale).round();
    (mpt.is_finite() && mpt <= i32::MAX as f64).then_some(mpt as i32)
}
fn positive(value: &str) -> Option<i32> {
    length(value).filter(|n| *n > 0)
}

#[derive(Default, Clone, Copy)]
struct Font {
    size: Option<i32>,
    bold: Option<bool>,
    color: Option<i32>,
}
impl Font {
    fn read(xml: &Xml, a: &Attributes) -> Option<Self> {
        if !only(xml, a, &[(FO, "font-size"), (FO, "font-weight"), (FO, "color")]) {
            return None;
        }
        let size = match xml.attr_in(a, FO, "font-size") {
            Some(s) => Some(positive(s)?),
            None => None,
        };
        let bold = match xml.attr_in(a, FO, "font-weight") {
            Some("bold") => Some(true),
            Some("normal") => Some(false),
            None => None,
            _ => return None,
        };
        let color = match xml.attr_in(a, FO, "color") {
            Some(s) => {
                let hex = s.strip_prefix('#')?;
                if hex.len() != 6 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                    return None;
                }
                Some(i32::from_str_radix(hex, 16).ok()?)
            }
            None => None,
        };
        Some(Self { size, bold, color })
    }
}
struct Frame {
    rect: [i32; 4],
    first: usize,
    count: usize,
}
struct Slide {
    master: String,
    frames: Vec<Frame>,
    styles: Vec<Option<String>>,
}
#[derive(Default)]
struct Definitions {
    default: Option<Font>,
    named: BTreeMap<String, Option<Font>>,
    masters: BTreeMap<String, String>,
    layouts: BTreeMap<String, [i32; 2]>,
}
#[derive(Clone, Copy, PartialEq)]
enum Part {
    Packaged,
    Flat,
    Styles,
}
enum Role {
    Root,
    Auto,
    Common,
    Masters,
    Body,
    Presentation,
    Page,
    Box,
    Paragraph,
    Notes,
    Empty,
    Frame { rect: [i32; 4], first: usize, boxed: bool },
    Style { name: Option<String>, font: Option<Font>, unsupported: bool },
    Layout { name: String, size: Option<[i32; 2]> },
}
#[derive(Default)]
pub(super) struct Draft {
    part: Option<Part>,
    path: Vec<Role>,
    definitions: Definitions,
    pages: Vec<Slide>,
    seen: u8,
}
impl Draft {
    pub(super) fn observe(&mut self, token: &Token, xml: &Xml, doc: &Document) -> Option<()> {
        match token {
            Token::Start(n, a) => {
                let role = self.start(xml, n, a, doc)?;
                self.path.push(role);
            }
            Token::End(_) => match self.path.pop()? {
                Role::Style { name: Some(key), font, unsupported } => {
                    let value = if unsupported { None } else { Some(font.unwrap_or_default()) };
                    if self.definitions.named.insert(key, value).is_some() {
                        return None;
                    }
                }
                Role::Style { name: None, font, unsupported } => {
                    if unsupported || self.definitions.default.replace(font?).is_some() {
                        return None;
                    }
                }
                Role::Layout { name, size } => {
                    if self.definitions.layouts.insert(name, size?).is_some() {
                        return None;
                    }
                }
                Role::Frame { rect, first, boxed } => {
                    if !boxed {
                        return None;
                    }
                    let page = self.pages.last_mut()?;
                    let count = page.styles.len().checked_sub(first)?;
                    if count != 0 {
                        page.frames.push(Frame { rect, first, count });
                    }
                }
                _ => {}
            },
            Token::Text(t)
                if !matches!(self.path.last(), Some(Role::Paragraph | Role::Notes))
                    && !t.bytes().all(|c| matches!(c, b' ' | b'\r' | b'\n' | b'\t')) =>
            {
                return None
            }
            _ => {}
        }
        Some(())
    }
    fn start(&mut self, xml: &Xml, n: &str, a: &Attributes, doc: &Document) -> Option<Role> {
        use Role::*;
        let get = |ns, k| xml.attr_in(a, ns, k);
        let attrs = |keys: &[(&str, &str)]| only(xml, a, keys);
        let tag = |ns, k| n == k && xml.element_in(ns);
        let named = || name(get(STYLE, "name")?).map(str::to_owned);
        let role = match self.path.last_mut() {
            None if xml.element_in(OFFICE) => {
                let part = match n {
                    "document-content" if attrs(&[(OFFICE, "version")]) => Part::Packaged,
                    "document-styles" if attrs(&[(OFFICE, "version")]) => Part::Styles,
                    "document"
                        if attrs(&[(OFFICE, "version"), (OFFICE, "mimetype")])
                            && matches!(
                                get(OFFICE, "mimetype"),
                                None | Some("application/vnd.oasis.opendocument.presentation")
                            ) =>
                    {
                        Part::Flat
                    }
                    _ => return None,
                };
                self.part = Some(part);
                Root
            }
            Some(Root) if xml.element_in(OFFICE) && attrs(&[]) => {
                let (bit, r) = match n {
                    "automatic-styles" => (1, Auto),
                    "styles" if self.part != Some(Part::Packaged) => (2, Common),
                    "master-styles" if self.part != Some(Part::Packaged) => (4, Masters),
                    "body" if self.part != Some(Part::Styles) => (8, Body),
                    _ => return None,
                };
                if self.seen & bit != 0 {
                    return None;
                }
                self.seen |= bit;
                r
            }
            Some(Common)
                if tag(STYLE, "default-style")
                    && attrs(&[(STYLE, "family")])
                    && get(STYLE, "family") == Some("paragraph") =>
            {
                Style { name: None, font: None, unsupported: false }
            }
            Some(Auto)
                if tag(STYLE, "style")
                    && attrs(&[(STYLE, "family"), (STYLE, "name")])
                    && get(STYLE, "family") == Some("paragraph")
                    && self.definitions.named.len() < 4096 =>
            {
                Style { name: Some(named()?), font: None, unsupported: false }
            }
            Some(Style { font, .. }) if tag(STYLE, "text-properties") && font.is_none() => {
                *font = Some(Font::read(xml, a)?);
                Empty
            }
            Some(Style { unsupported, .. }) if tag(STYLE, "paragraph-properties") => {
                *unsupported = true;
                Empty
            }
            Some(Auto)
                if tag(STYLE, "page-layout")
                    && attrs(&[(STYLE, "name")])
                    && self.definitions.layouts.len() < 4096 =>
            {
                Layout { name: named()?, size: None }
            }
            Some(Layout { size, .. })
                if size.is_none()
                    && tag(STYLE, "page-layout-properties")
                    && attrs(&[
                        (FO, "page-width"),
                        (FO, "page-height"),
                        (STYLE, "print-orientation"),
                    ]) =>
            {
                let w = positive(get(FO, "page-width")?)?;
                let h = positive(get(FO, "page-height")?)?;
                match get(STYLE, "print-orientation") {
                    None => {}
                    Some("landscape") if w >= h => {}
                    Some("portrait") if w <= h => {}
                    _ => return None,
                }
                *size = Some([w, h]);
                Empty
            }
            Some(Masters)
                if tag(STYLE, "master-page")
                    && attrs(&[(STYLE, "name"), (STYLE, "page-layout-name")])
                    && self.definitions.masters.len() < 4096 =>
            {
                let layout = name(get(STYLE, "page-layout-name")?)?.to_owned();
                if self.definitions.masters.insert(named()?, layout).is_some() {
                    return None;
                }
                Empty
            }
            Some(Body) if tag(OFFICE, "presentation") && attrs(&[]) && self.seen & 16 == 0 => {
                self.seen |= 16;
                Presentation
            }
            Some(Presentation)
                if tag(DRAW, "page")
                    && attrs(&[(DRAW, "name"), (DRAW, "master-page-name")])
                    && self.pages.len() < 64 =>
            {
                self.pages.push(Slide {
                    master: name(get(DRAW, "master-page-name")?)?.to_owned(),
                    frames: vec![],
                    styles: vec![],
                });
                Page
            }
            Some(Page)
                if tag(DRAW, "frame")
                    && attrs(&[(SVG, "x"), (SVG, "y"), (SVG, "width"), (SVG, "height")]) =>
            {
                let rect = [
                    length(get(SVG, "x")?)?,
                    length(get(SVG, "y")?)?,
                    positive(get(SVG, "width")?)?,
                    positive(get(SVG, "height")?)?,
                ];
                Frame { rect, first: self.pages.last()?.styles.len(), boxed: false }
            }
            Some(Frame { boxed, .. }) if !*boxed && tag(DRAW, "text-box") && attrs(&[]) => {
                *boxed = true;
                Box
            }
            Some(Box) if tag(TEXT, "p") && attrs(&[(TEXT, "style-name")]) && !doc.full() => {
                let page = self.pages.last_mut()?;
                if doc.sections.last()?.blocks.len() != page.styles.len() {
                    return None;
                }
                page.styles.push(match get(TEXT, "style-name") {
                    Some(s) => Some(name(s)?.to_owned()),
                    None => None,
                });
                Paragraph
            }
            Some(Page) if tag(PRESENTATION, "notes") => Notes,
            Some(Notes) => Notes,
            _ => return None,
        };
        Some(role)
    }

    fn trailer(&self, doc: &Document, defs: &Definitions, cx: &mut Context) -> Result<Option<Vec<u8>>> {
        let mut out = vec![];
        if self.pages.is_empty() || self.pages.len() != doc.sections.len() {
            return Ok(None);
        }
        let Some(default) = defs.default else {
            return Ok(None);
        };
        for (page, section) in self.pages.iter().zip(&doc.sections) {
            cx.check()?;
            if section.kind != "slide" || page.styles.len() != section.blocks.len() {
                return Ok(None);
            }
            let Some(layout) = defs.masters.get(&page.master) else {
                return Ok(None);
            };
            let Some(&[w, h]) = defs.layouts.get(layout) else {
                return Ok(None);
            };
            if self.definitions.layouts.get(layout).is_some_and(|s| *s != [w, h]) {
                return Ok(None);
            }
            for n in [w, h, page.frames.len() as i32] {
                put_int(&mut out, n);
            }
            let mut bottom = 0;
            for (i, f) in page.frames.iter().enumerate() {
                if i % 64 == 0 {
                    cx.check()?;
                }
                let [x, y, fw, fh] = f.rect;
                if y < bottom || fw > w || fh > h || x > w - fw || y > h - fh {
                    return Ok(None);
                }
                bottom = y + fh;
                for n in [x, y, fw, fh, f.first as i32, f.count as i32] {
                    put_int(&mut out, n);
                }
            }
            for (i, key) in page.styles.iter().enumerate() {
                if i % 64 == 0 {
                    cx.check()?;
                }
                let font = match key {
                    None => Font::default(),
                    Some(k) => match self.definitions.named.get(k) {
                        Some(Some(f)) => *f,
                        _ => return Ok(None),
                    },
                };
                let Some(size) = font.size.or(default.size) else {
                    return Ok(None);
                };
                for n in [
                    size,
                    font.bold.or(default.bold).unwrap_or(false) as i32,
                    font.color.or(default.color).unwrap_or(-1),
                ] {
                    put_int(&mut out, n);
                }
            }
        }
        Ok(Some(out))
    }
    pub(super) fn finish(
        self,
        doc: &Document,
        package: Option<&mut Package>,
        cx: &mut Context,
    ) -> Result<Option<Vec<u8>>> {
        if doc.format != "ODP" || doc.truncated {
            return Ok(None);
        }
        match (self.part, package) {
            (Some(Part::Flat), None) => self.trailer(doc, &self.definitions, cx),
            (Some(Part::Packaged), Some(pkg)) if pkg.has("styles.xml") => {
                let bytes = pkg.read("styles.xml", cx)?;
                let text = xml::source(&bytes)?;
                let mut xml = Xml::namespaced(&text);
                let mut styles = Draft::default();
                loop {
                    let token = xml.next(cx)?;
                    if matches!(token, Token::Done) {
                        break;
                    }
                    if styles.observe(&token, &xml, doc).is_none()
                        || styles.part.is_some_and(|p| p != Part::Styles)
                    {
                        return Ok(None);
                    }
                }
                self.trailer(doc, &styles.definitions, cx)
            }
            _ => Ok(None),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{encode, odf, preview};
    const GUIDE: &[u8] = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.odp");

    fn parts() -> (Package<'static>, Vec<u8>) {
        let mut never = || false;
        let mut cx = Context::new(&mut never);
        let mut package = Package::open(GUIDE, &mut cx).unwrap();
        let content = package.read("content.xml", &mut cx).unwrap();
        (package, content)
    }

    #[test]
    fn guide_positions_borrow_the_existing_paragraphs_and_resolve_master_and_styles() {
        let doc = preview(GUIDE, "guide.odp", &mut || false).unwrap();
        let table = doc.odp_placement.as_ref().unwrap();
        let page = [
            793701, 446457, 2, 42520, 56693, 680315, 85039, 0, 1, 42520, 170079, 680315, 141732, 1, 2,
            28000, 1, 0x235d75, 18000, 0, -1, 18000, 0, -1,
        ];
        let values: Vec<_> =
            table.chunks_exact(4).map(|n| i32::from_be_bytes(n.try_into().unwrap())).collect();
        assert_eq!(values, page.repeat(5));
        assert_eq!(
            doc.sections[1].blocks.iter().map(|b| b.text.as_str()).collect::<Vec<_>>(),
            ["Read without interruption", "Normal view scrolls from top to bottom.", "AllDoc / 2 of 5"]
        );
        let (_, content) = parts();
        let base = encode(odf::parse(&content, &mut Context::new(&mut || false)));
        let wire = encode(Ok(doc));
        assert_eq!(&wire[..4], b"ZFD4");
        assert_eq!(&wire[4..base.len()], &base[4..]);
        assert_eq!(wire.len(), base.len() + 4 * values.len());

        let flat = include_str!("../../../app/src/main/assets/examples/office/office-guide.fodp");
        assert_eq!(encode(preview(flat.as_bytes(), "guide.fodp", &mut || false)), wire);
        let mime = r#" office:mimetype="application/vnd.oasis.opendocument.presentation""#;
        assert!(flat.contains(mime));
        let no_mime = flat.replacen(mime, "", 1);
        assert_eq!(encode(preview(no_mime.as_bytes(), "guide.fodp", &mut || false)), wire);
        let wrong_mime =
            flat.replacen(mime, r#" office:mimetype="application/vnd.oasis.opendocument.text""#, 1);
        assert_eq!(encode(preview(wrong_mime.as_bytes(), "guide.fodp", &mut || false)), base);
    }

    #[test]
    fn unresolved_transformed_or_overlapping_slide_keeps_the_complete_semantic_preview() {
        let (mut package, bytes) = parts();
        let content = std::str::from_utf8(&bytes).unwrap();
        let base = encode(odf::parse(&bytes, &mut Context::new(&mut || false)));
        for (from, to) in [
            ("draw:master-page-name=\"Default\"", "draw:master-page-name=\"Missing\""),
            ("<draw:frame svg:x", "<draw:frame draw:transform=\"rotate(0.2)\" svg:x"),
            ("svg:y=\"6cm\"", "svg:y=\"3cm\""),
            ("text:style-name=\"Heading\"", "text:style-name=\"PageBreak\""),
            ("fo:page-width=\"28cm\"", "fo:page-width=\"30cm\""),
        ] {
            let edited = content.replacen(from, to, 1);
            assert_ne!(edited, content);
            let actual = odf::parse_with_package(
                edited.as_bytes(),
                &mut Context::new(&mut || false),
                Some(&mut package),
            );
            assert_eq!(encode(actual), base);
        }
    }

    #[test]
    fn optional_style_budget_falls_back_but_a_one_shot_cancel_propagates() {
        let (mut package, content) = parts();
        let mut polls = 0;
        let mut count = || {
            polls += 1;
            false
        };
        let mut counting = Context::new(&mut count);
        let base = encode(odf::parse(&content, &mut counting));
        let semantic_events = counting.events;
        let mut never = || false;
        let mut cx = Context::new(&mut never);
        cx.events = 200_000 - semantic_events;
        let actual = odf::parse_with_package(&content, &mut cx, Some(&mut package));
        assert!(cx.events > 200_000, "optional styles reached the original shared limit");
        assert_eq!(encode(actual), base);
        let mut current = 0;
        let mut once = || {
            current += 1;
            current == polls
        };
        let error = odf::parse_with_package(&content, &mut Context::new(&mut once), Some(&mut package))
            .unwrap_err();
        assert_eq!(error.code, "CANCELLED");
    }
}
