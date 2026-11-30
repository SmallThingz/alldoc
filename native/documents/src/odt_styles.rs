//! Optional whole-paragraph ODT properties. Text ownership stays with the semantic parser.
use crate::package::Package;
use crate::xml::{self, Token, Xml};
use crate::{Context, Document, Result};
use std::collections::BTreeMap;

const OFFICE: &str = "urn:oasis:names:tc:opendocument:xmlns:office:1.0";
const TEXT: &str = "urn:oasis:names:tc:opendocument:xmlns:text:1.0";
const STYLE: &str = "urn:oasis:names:tc:opendocument:xmlns:style:1.0";
const FO: &str = "urn:oasis:names:tc:opendocument:xmlns:xsl-fo-compatible:1.0";
const MAX_NAME: usize = 256;
const MAX_STYLES: usize = 2048;
const MAX_CHAIN: usize = 32;
type Attrs = [(String, String)];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct Paragraph {
    pub(super) break_before: bool,
    pub(super) color: Option<i32>,
}

struct Reference {
    name: String, // Empty denotes the paragraph default.
    uniform: bool,
}

#[derive(Default)]
pub(super) struct Bindings {
    office_depth: usize,
    current: Option<Reference>,
    emitted: Vec<(usize, usize, Reference)>,
}

impl Bindings {
    pub(super) fn enter(&mut self, name: &str, attrs: &Attrs, xml: &Xml, in_para: bool) {
        let depth = xml.depth();
        self.office_depth = self.office_depth.min(depth - 1);
        if self.office_depth + 1 == depth && matches!((depth, name),
            (1, "document" | "document-content") | (2, "body") | (3, "text"))
            && xml.element_in(OFFICE)
        {
            self.office_depth = depth;
        }

        if !in_para && matches!(name, "p" | "h") {
            self.current = None;
            if self.office_depth != 3 || !xml.element_in(TEXT)
                || xml.attr_in(attrs, TEXT, "class-names").is_some()
                || xml.attr_in(attrs, TEXT, "cond-style-name").is_some()
            {
                return;
            }
            let style = xml.attr_in(attrs, TEXT, "style-name");
            if style.map_or(true, |s| !s.is_empty() && s.len() <= MAX_NAME) {
                self.current = Some(Reference {
                    name: style.unwrap_or_default().to_owned(),
                    uniform: true,
                });
            }
        } else if in_para {
            if let Some(reference) = &mut self.current {
                // A styled span, link, note, merged text box or unknown inline can have a
                // different foreground. Only carry color through known neutral content.
                let neutral = xml.element_in(TEXT) && match name {
                    "s" | "tab" | "line-break" => true,
                    "span" => attrs.iter().all(|(k, _)| k == "xmlns" || k.starts_with("xmlns:")),
                    _ => false,
                };
                reference.uniform &= neutral;
            }
        }
    }

    pub(super) fn emitted(&mut self, section: usize, index: usize) {
        if let Some(reference) = self.current.take() {
            self.emitted.push((section, index, reference));
        }
    }

    pub(super) fn apply(self, doc: &mut Document, content: &str, package: Option<&mut Package>,
                        cx: &mut Context) -> Result<()> {
        if self.emitted.is_empty() {
            return Ok(());
        }
        let mut styles = Styles::default();
        // Read optional parts after semantic extraction, with the same XML/inflate/cancel
        // budgets. Discard partial tables on error, including malformed optional styles.
        let read = (|| -> Result<()> {
            styles.read(content, false, cx)?;
            if let Some(pkg) = package.filter(|p| p.has("styles.xml")) {
                let bytes = pkg.read("styles.xml", cx)?;
                styles.read(&xml::source(&bytes)?, true, cx)?;
            }
            Ok(())
        })();
        if let Err(error) = read {
            return if error.code == "CANCELLED" { Err(error) } else { cx.check() };
        }
        for (n, (section, index, reference)) in self.emitted.into_iter().enumerate() {
            if n % 64 == 0 { cx.check()?; }
            if let Some(mut props) = styles.resolve(&reference.name) {
                if !reference.uniform { props.color = None; }
                doc.sections[section].blocks[index].odt = props;
            }
        }
        Ok(())
    }
}

#[derive(Default)]
struct Definition {
    parent: Option<String>,
    page: Option<bool>,
    // -1 is an explicit unsupported/automatic color. It masks an inherited color.
    color: Option<i32>,
    unsupported: bool,
}

impl Definition {
    fn property(&mut self, element: &str, attrs: &Attrs, xml: &Xml) {
        match element {
            "map" => self.unsupported = true,
            "paragraph-properties" => {
                if let Some(value) = xml.attr_in(attrs, FO, "break-before") {
                    self.unsupported |= self.page.is_some();
                    self.page = Some(value == "page");
                }
            }
            "text-properties" => {
                let window = xml.attr_in(attrs, STYLE, "use-window-font-color");
                let color = xml.attr_in(attrs, FO, "color");
                if matches!(window, Some("true" | "1")) {
                    self.unsupported |= self.color.is_some();
                    self.color = Some(-1);
                } else if let Some(value) = color {
                    self.unsupported |= self.color.is_some();
                    let rgb = value.strip_prefix('#').filter(|s| s.len() == 6
                        && s.bytes().all(|c| c.is_ascii_hexdigit()));
                    self.color = Some(rgb.and_then(|s| i32::from_str_radix(s, 16).ok()).unwrap_or(-1));
                }
            }
            _ => {}
        }
    }
}

type Table = BTreeMap<String, Option<Definition>>;

#[derive(Default)]
struct Styles {
    named: Table, // Also holds the paragraph default under the empty key.
    automatic: Table,
}

impl Styles {
    fn read(&mut self, source: &str, external: bool, cx: &mut Context) -> Result<()> {
        let mut xml = Xml::namespaced(source);
        let mut common_allowed = external;
        let mut group = None;
        let mut active: Option<(bool, String, Definition)> = None;
        loop {
            match xml.next(cx)? {
                Token::Start(n, a) => match xml.depth() {
                    1 => {
                        let valid = if external { n == "document-styles" }
                                    else { matches!(n.as_str(), "document-content" | "document") };
                        common_allowed |= n == "document";
                        if !valid || !xml.element_in(OFFICE) {
                            return Err(crate::bad("Unexpected ODT style part"));
                        }
                    }
                    2 => {
                        if !external && n == "body" && xml.element_in(OFFICE) {
                            break; // content.xml has already been fully parsed by odf.rs.
                        }
                        group = match n.as_str() {
                            "styles" if common_allowed && xml.element_in(OFFICE) => Some(false),
                            "automatic-styles" if !external && xml.element_in(OFFICE) => Some(true),
                            _ => None,
                        };
                    }
                    3 => {
                        active = None;
                        let Some(automatic) = group else { continue };
                        if !xml.element_in(STYLE) || xml.attr_in(&a, STYLE, "family") != Some("paragraph") {
                            continue;
                        }
                        let key = match n.as_str() {
                            "style" => match xml.attr_in(&a, STYLE, "name") {
                                Some(s) if !s.is_empty() && s.len() <= MAX_NAME => s,
                                _ => continue,
                            },
                            "default-style" if !automatic => "",
                            _ => continue,
                        };
                        let parent = xml.attr_in(&a, STYLE, "parent-style-name");
                        let valid = parent.map_or(true, |p| !key.is_empty() && !p.is_empty() && p.len() <= MAX_NAME);
                        active = Some((automatic, key.to_owned(), Definition {
                            parent: parent.filter(|_| valid).map(str::to_owned),
                            unsupported: !valid,
                            ..Default::default()
                        }));
                    }
                    4 if xml.element_in(STYLE) => {
                        let Some((_, _, def)) = &mut active else { continue };
                        def.property(&n, &a, &xml);
                    }
                    _ => {}
                },
                Token::End(_) if xml.depth() == 2 => {
                    if let Some((automatic, key, def)) = active.take() {
                        let table = if automatic { &mut self.automatic } else { &mut self.named };
                        if table.len() >= MAX_STYLES { return Err(crate::limit("ODT style table full")); }
                        table.entry(key).and_modify(|v| *v = None).or_insert(Some(def));
                    }
                }
                Token::Done => break,
                _ => {}
            }
        }
        Ok(())
    }

    fn resolve(&self, name: &str) -> Option<Paragraph> {
        let mut key = name;
        let mut table = if self.automatic.contains_key(key) { &self.automatic } else { &self.named };
        let mut page = None;
        let mut color = None;
        // Parents refer to common (named) styles, even for an automatic child of
        // the same name. Cycles and overlong chains drop both optional properties.
        let mut depth = 0;
        while !key.is_empty() {
            if depth == MAX_CHAIN { return None; }
            let def = table.get(key)?.as_ref()?;
            if def.unsupported { return None; }
            page = page.or(def.page);
            color = color.or(def.color);
            key = def.parent.as_deref().unwrap_or("");
            table = &self.named;
            depth += 1;
        }
        if let Some(default) = self.named.get("") {
            let def = default.as_ref()?;
            if def.unsupported { return None; }
            page = page.or(def.page);
            color = color.or(def.color);
        }
        Some(Paragraph { break_before: page.unwrap_or(false), color: color.filter(|c| *c >= 0) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{encode, preview};

    const GUIDE: &[u8] = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.odt");
    const FLAT_GUIDE: &[u8] = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fodt");
    const PAINT: &str = r##"<o:automatic-styles><s:style s:name="A" s:family="paragraph">
        <s:paragraph-properties f:break-before="page"/><s:text-properties f:color="#Ab1200"/>
        </s:style></o:automatic-styles>"##;

    fn flat(definitions: &str, body: &str) -> String {
        format!(r#"<o:document xmlns:o="{OFFICE}" xmlns:t="{TEXT}" xmlns:s="{STYLE}" xmlns:f="{FO}">
            {definitions}<o:body><o:text>{body}</o:text></o:body></o:document>"#)
    }

    fn read(input: &[u8]) -> Document {
        preview(input, "", &mut || false).unwrap()
    }

    fn props(page: bool, color: Option<i32>) -> Paragraph {
        Paragraph { break_before: page, color }
    }

    #[test]
    fn flat_and_packaged_guide_bind_the_actual_heading_and_second_page() {
        let doc = read(GUIDE);
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks.len(), 6);
        assert_eq!((blocks[0].kind, blocks[0].level, blocks[0].text.as_str()), ("heading", 1, "AllDoc field guide"));
        assert_eq!(blocks[3].text, "Second page");
        for (i, block) in blocks.iter().enumerate() {
            assert_eq!(block.odt, props(i == 3, (i == 0).then_some(0x235d75)));
        }
        let wire = encode(Ok(doc));
        assert_eq!(&wire[..4], b"ZFD5");
        assert_eq!(encode(Ok(read(FLAT_GUIDE))), wire);
    }

    // Build the expected bytes independently of the producer, through the final block.
    fn wire(magic: &[u8; 4], blocks: &[(&str, u8, i32)]) -> Vec<u8> {
        fn string(out: &mut Vec<u8>, value: &str) {
            out.extend_from_slice(&(value.len() as i32).to_be_bytes());
            out.extend_from_slice(value.as_bytes());
        }
        let mut out = magic.to_vec();
        out.push(0);
        string(&mut out, "ODT");
        out.push(0);
        out.extend_from_slice(&1i32.to_be_bytes());
        string(&mut out, "Text and structure preview; page layout, drawings and embedded objects are omitted.");
        out.extend_from_slice(&1i32.to_be_bytes());
        string(&mut out, "Document");
        string(&mut out, "document");
        out.extend_from_slice(&(blocks.len() as i32).to_be_bytes());
        for &(text, page, color) in blocks {
            string(&mut out, "paragraph");
            string(&mut out, text);
            for field in [-1i32, -1, 0] { out.extend_from_slice(&field.to_be_bytes()); }
            if magic == b"ZFD5" {
                out.push(page);
                out.extend_from_slice(&color.to_be_bytes());
            }
        }
        out
    }

    #[test]
    fn exact_bytes_include_default_fields_on_every_zfd5_block() {
        let body = r#"<t:p>first</t:p><t:p t:style-name="A">Ω</t:p><t:p/>"#;
        let expected = [("first", 0, -1), ("Ω", 1, 0xab1200), ("", 0, -1)];
        assert_eq!(encode(Ok(read(flat(PAINT, body).as_bytes()))), wire(b"ZFD5", &expected));
        assert_eq!(encode(Ok(read(flat("", body).as_bytes()))), wire(b"ZFD1", &expected));
    }

    // Small stored ZIP, using the crate's CRC dependency. Fixture XML stays readable.
    fn stored_zip(parts: &[(&str, &str)]) -> Vec<u8> {
        let mut local = Vec::new();
        let mut directory = Vec::new();
        for &(name, body) in parts {
            let size = (body.len() as u32).to_le_bytes();
            let name_size = (name.len() as u16).to_le_bytes();
            let offset = (local.len() as u32).to_le_bytes();
            let crc = crc32fast::hash(body.as_bytes()).to_le_bytes();
            let mut header = [0u8; 30];
            header[..4].copy_from_slice(b"PK\x03\x04");
            header[4..6].copy_from_slice(&20u16.to_le_bytes());
            header[12..14].copy_from_slice(&33u16.to_le_bytes()); // 1980-01-01
            header[14..18].copy_from_slice(&crc);
            header[18..22].copy_from_slice(&size);
            header[22..26].copy_from_slice(&size);
            header[26..28].copy_from_slice(&name_size);
            local.extend_from_slice(&header);
            local.extend_from_slice(name.as_bytes());
            local.extend_from_slice(body.as_bytes());

            let mut entry = [0u8; 46];
            entry[..4].copy_from_slice(b"PK\x01\x02");
            entry[4..6].copy_from_slice(&20u16.to_le_bytes());
            entry[6..32].copy_from_slice(&header[4..30]);
            entry[42..46].copy_from_slice(&offset);
            directory.extend_from_slice(&entry);
            directory.extend_from_slice(name.as_bytes());
        }
        let mut end = [0u8; 22];
        end[..4].copy_from_slice(b"PK\x05\x06");
        let count = (parts.len() as u16).to_le_bytes();
        end[8..10].copy_from_slice(&count);
        end[10..12].copy_from_slice(&count);
        end[12..16].copy_from_slice(&(directory.len() as u32).to_le_bytes());
        end[16..20].copy_from_slice(&(local.len() as u32).to_le_bytes());
        local.extend_from_slice(&directory);
        local.extend_from_slice(&end);
        local
    }

    #[test]
    fn package_resolves_content_automatic_then_common_parent_then_default() {
        let ns = format!(r#"xmlns:o="{OFFICE}" xmlns:t="{TEXT}" xmlns:s="{STYLE}" xmlns:f="{FO}""#);
        let styles = format!(r##"<o:document-styles {ns}><o:styles>
            <s:default-style s:family="paragraph"><s:text-properties f:color="#ffffff"/></s:default-style>
            <s:style s:family="paragraph" s:name="Shared"><s:text-properties f:color="#12AbEf"/></s:style>
            </o:styles><o:automatic-styles><s:style s:name="Shared" s:family="paragraph">
            <s:text-properties f:color="#dddddd"/></s:style></o:automatic-styles></o:document-styles>"##);
        let content = format!(r#"<o:document-content {ns}><o:automatic-styles>
            <s:style s:family="paragraph" s:name="Shared" s:parent-style-name="Shared">
            <s:paragraph-properties f:break-before="page"/></s:style></o:automatic-styles>
            <o:body><o:text><t:p>default</t:p><t:p t:style-name="Shared">from both parts</t:p>
            </o:text></o:body></o:document-content>"#);
        let package = stored_zip(&[("mimetype", "application/vnd.oasis.opendocument.text"),
            ("styles.xml", &styles), ("content.xml", &content)]);
        assert_eq!(encode(Ok(read(&package))), wire(b"ZFD5", &[
            ("default", 0, 0xffffff), ("from both parts", 1, 0x12abef),
        ]));
        // The optional common style part has a bad CRC. Keep all ordinary blocks.
        let mut damaged = package;
        let pos = damaged.windows(7).position(|w| w == b"#12AbEf").unwrap();
        damaged[pos + 1] = b'0';
        assert_eq!(encode(Ok(read(&damaged))), wire(b"ZFD1", &[
            ("default", 0, -1), ("from both parts", 0, -1),
        ]));
    }

    #[test]
    fn suppressed_or_unemitted_paragraphs_cannot_restyle_a_neighbor() {
        let body = r#"<t:p>old</t:p><t:p t:style-name="A">hidden<t:hidden-paragraph t:is-hidden="true"/></t:p>
            <t:p>new</t:p><t:p t:style-name="A">shown<o:annotation><t:p>ignored</t:p></o:annotation></t:p>"#;
        assert_eq!(encode(Ok(read(flat(PAINT, body).as_bytes()))), wire(b"ZFD5", &[
            ("old", 0, -1), ("new", 0, -1), ("shown", 1, 0xab1200),
        ]));
        for body in [
            format!("{}<t:p t:style-name=\"A\">overflow</t:p>", "<t:p/>".repeat(4096)),
            format!("<t:p>{}</t:p><t:p t:style-name=\"A\">overflow</t:p>", "x".repeat(crate::TEXT)),
        ] {
            let doc = read(flat(PAINT, &body).as_bytes());
            assert!(doc.truncated);
            assert!(doc.sections[0].blocks.iter().all(|b| b.odt == Paragraph::default()));
            assert_eq!(&encode(Ok(doc))[..4], b"ZFD1");
        }
    }

    #[test]
    fn unsupported_nested_content_keeps_the_outer_break_without_recoloring_mixed_text() {
        let body = r#"<t:p t:style-name="A"><t:span>a</t:span><t:s/>b</t:p>
            <t:p t:style-name="A">c<t:span t:style-name="Red">d</t:span></t:p>
            <t:p t:style-name="A">x<box:text-box xmlns:box="urn:draw"><t:p>y</t:p></box:text-box>z</t:p>
            <t:p t:style-name="A">ok</t:p>"#;
        assert_eq!(encode(Ok(read(flat(PAINT, body).as_bytes()))), wire(b"ZFD5", &[
            ("a b", 1, 0xab1200), ("cd", 1, -1), ("x\ny\nz", 1, -1), ("ok", 1, 0xab1200),
        ]));
    }

    #[test]
    fn scope_family_and_property_namespace_must_match() {
        let body = r#"<t:p t:style-name="A">x</t:p>"#;
        let plain = wire(b"ZFD1", &[("x", 0, -1)]);
        for (from, to) in [
            (OFFICE, "urn:foreign-office"), (STYLE, "urn:foreign-style"), (TEXT, "urn:foreign-text"),
            (FO, "urn:foreign-fo"), ("s:family=\"paragraph\"", "s:family=\"text\""),
            ("<t:p t:style-name", "<t:p xmlns:t=\"urn:other\" t:style-name"),
            ("<t:p t:style-name", "<t:p style-name"),
            ("<s:style ", "<s:style xmlns:f=\"urn:other\" "),
            ("<o:automatic-styles>", "<o:automatic-styles xmlns:o=\"urn:other\">"),
        ] {
            let source = flat(PAINT, body);
            let edited = source.replace(from, to);
            assert_ne!(source, edited);
            assert_eq!(encode(Ok(read(edited.as_bytes()))), plain, "{from}");
        }
        let sheet = flat(PAINT, body).replace("<o:text>", "<o:spreadsheet>").replace("</o:text>", "</o:spreadsheet>");
        assert_eq!(&encode(Ok(read(sheet.as_bytes())))[..4], b"ZFD1");
    }

    #[test]
    fn optional_style_budget_preserves_semantics_and_propagates_cancellation() {
        let content = flat(PAINT, r#"<t:p t:style-name="A">one</t:p>"#);
        for cancel in [false, true] {
            let mut doc = Document::new("ODT");
            let section = doc.section("Document", "document");
            doc.paragraph(section, "one");
            let mut bindings = Bindings::default();
            bindings.emitted.push((0, 0, Reference { name: "A".into(), uniform: true }));
            let mut poll = || cancel;
            let mut cx = Context::new(&mut poll);
            cx.events = if cancel { 63 } else { 200_000 };
            let result = bindings.apply(&mut doc, &content, None, &mut cx);
            if cancel { assert_eq!(result.unwrap_err().code, "CANCELLED"); }
            else { result.unwrap(); }
            assert_eq!(encode(Ok(doc)), wire(b"ZFD1", &[("one", 0, -1)]));
        }
    }

    #[test]
    fn invalid_references_and_overrides_do_not_borrow_ancestor_values() {
        let named = r##"<o:styles>
            <s:style s:name="Base" s:family="paragraph"><s:paragraph-properties f:break-before="page"/>
                <s:text-properties f:color="#000000"/></s:style>
            <s:style s:name="Off" s:parent-style-name="Base" s:family="paragraph">
                <s:paragraph-properties f:break-before="auto"/><s:text-properties f:color="#123"/></s:style>
            <s:style s:name="Cycle" s:parent-style-name="Cycle" s:family="paragraph"/>
            <s:style s:name="Missing" s:parent-style-name="Absent" s:family="paragraph"/>
            <s:style s:name="Dup" s:parent-style-name="Base" s:family="paragraph"/>
            <s:style s:name="Dup" s:parent-style-name="Base" s:family="paragraph"/>
            <s:style s:name="Conditional" s:parent-style-name="Base" s:family="paragraph"><s:map/></s:style>
            </o:styles>"##;
        for key in ["Off", "Cycle", "Missing", "Dup", "Conditional"] {
            let body = format!(r#"<t:p t:style-name="{key}">x</t:p><t:p t:style-name="Base">black</t:p>"#);
            assert_eq!(encode(Ok(read(flat(named, &body).as_bytes()))), wire(b"ZFD5", &[
                ("x", 0, -1), ("black", 1, 0),
            ]), "{key}");
        }
    }
}
