use crate::{bad, limit, unsupported, Context, Result};
use quick_xml::{events::{BytesStart, Event}, name::{Namespace, NamespaceResolver, QName, ResolveResult}, Reader};
use std::borrow::Cow;

pub enum Token {
    Start(String, Vec<(String, String)>),
    End(String),
    Text(String),
    Done,
}
pub fn attr<'a>(attrs: &'a [(String, String)], name: &str) -> Option<&'a str> {
    attrs
        .iter()
        .find(|(k, _)| k.rsplit(':').next() == Some(name))
        .map(|(_, v)| v.as_str())
}
fn invalid_xml_char(c: char, fb2: bool) -> bool {
    (c < ' ' && !matches!(c, '\t' | '\n' | '\r')) || (fb2 && matches!(c, '\u{fffe}' | '\u{ffff}'))
}

pub fn source(bytes: &[u8]) -> Result<Cow<'_, str>> { decoded_source(bytes, false) }

pub(crate) fn fb2_source(bytes: &[u8]) -> Result<Cow<'_, str>> { decoded_source(bytes, true) }

fn decoded_source(bytes: &[u8], fb2: bool) -> Result<Cow<'_, str>> {
    if bytes.len() > 8 * 1024 * 1024 {
        return Err(limit("Document XML part exceeds 8 MiB"));
    }
    let text = if bytes.starts_with(b"\xff\xfe") {
        Cow::Owned(crate::utf16(&bytes[2..])?)
    } else if bytes.starts_with(b"\xfe\xff") {
        if bytes.len() % 2 != 0 {
            return Err(bad("Truncated UTF-16 XML"));
        }
        Cow::Owned(String::from_utf16(
            &bytes[2..]
                .chunks_exact(2)
                .map(|b| u16::from_be_bytes([b[0], b[1]]))
                .collect::<Vec<_>>(),
        )
        .map_err(|_| bad("Invalid UTF-16 XML"))?)
    } else {
        let payload = bytes.strip_prefix(b"\xef\xbb\xbf").unwrap_or(bytes);
        Cow::Borrowed(std::str::from_utf8(payload)
            .map_err(|_| unsupported("Document XML encoding is unsupported"))?)
    };
    if fb2 && text.starts_with('\u{feff}') {
        // We already removed the physical BOM. Do not let the XML backend
        // consume another and shift the declaration's boundary.
        return Err(bad("Unexpected additional FictionBook BOM"));
    }
    if text.chars().any(|c| invalid_xml_char(c, fb2)) {
        return Err(bad(if fb2 { "Invalid FictionBook XML character" } else { "Invalid XML control character" }));
    }
    Ok(text)
}
#[derive(Clone, Copy)]
enum Fb2Encoding { Utf8, Utf16Le, Utf16Be }

impl Fb2Encoding {
    fn from_input(bytes: &[u8]) -> Self {
        match bytes {
            [0xff, 0xfe, ..] => Self::Utf16Le,
            [0xfe, 0xff, ..] => Self::Utf16Be,
            _ => Self::Utf8,
        }
    }

    fn matches(self, label: &str) -> bool {
        match self {
            Self::Utf8 => label.eq_ignore_ascii_case("utf-8"),
            Self::Utf16Le => label.eq_ignore_ascii_case("utf-16") || label.eq_ignore_ascii_case("utf-16le"),
            Self::Utf16Be => label.eq_ignore_ascii_case("utf-16") || label.eq_ignore_ascii_case("utf-16be"),
        }
    }
}

fn xml_space(c: char) -> bool { matches!(c, ' ' | '\t' | '\r' | '\n') }

fn declaration_value<'a>(s: &'a str, key: &str) -> Option<(&'a str, &'a str)> {
    let rest = s.trim_start_matches(xml_space);
    if rest.len() == s.len() { return None; }
    let value = rest.strip_prefix(key)?.trim_start_matches(xml_space)
        .strip_prefix('=')?.trim_start_matches(xml_space);
    let quote = value.chars().next().filter(|c| matches!(*c, '\'' | '"'))?;
    value[1..].split_once(quote)
}

// BytesDecl::encoding() is deliberately lax about order, duplicates, and
// the physical encoding. Check the complete declaration for FB2 only.
fn fb2_declaration(decl: &str, physical: Fb2Encoding) -> Result<()> {
    let malformed = || bad("Invalid FictionBook XML declaration");
    let (version, mut rest) = declaration_value(decl.strip_prefix("xml").ok_or_else(malformed)?, "version")
        .ok_or_else(malformed)?;
    if !version.strip_prefix("1.").is_some_and(|v| !v.is_empty() && v.bytes().all(|b| b.is_ascii_digit())) {
        return Err(malformed());
    }
    if let Some((enc, next)) = declaration_value(rest, "encoding") {
        if !physical.matches(enc) { return Err(unsupported("FictionBook XML encoding does not match the input")); }
        rest = next;
    }
    if let Some((standalone, next)) = declaration_value(rest, "standalone") {
        if !matches!(standalone, "yes" | "no") { return Err(malformed()); }
        rest = next;
    }
    if !rest.trim_start_matches(xml_space).is_empty() { return Err(malformed()); }
    Ok(())
}

// XML 1.0 NCName (a namespace-aware name without a colon).
pub(crate) fn xml_ncname(s: &str) -> bool {
    let start = |c| matches!(c, 'A'..='Z' | 'a'..='z' | '_' | '\u{c0}'..='\u{d6}' |
        '\u{d8}'..='\u{f6}' | '\u{f8}'..='\u{2ff}' | '\u{370}'..='\u{37d}' |
        '\u{37f}'..='\u{1fff}' | '\u{200c}'..='\u{200d}' | '\u{2070}'..='\u{218f}' |
        '\u{2c00}'..='\u{2fef}' | '\u{3001}'..='\u{d7ff}' | '\u{f900}'..='\u{fdcf}' |
        '\u{fdf0}'..='\u{fffd}' | '\u{10000}'..='\u{effff}');
    let mut chars = s.chars();
    chars.next().is_some_and(start) && chars.all(|c| start(c)
        || matches!(c, '-' | '.' | '0'..='9' | '\u{b7}' | '\u{300}'..='\u{36f}' | '\u{203f}'..='\u{2040}'))
}

pub struct Xml<'a> {
    reader: Reader<&'a [u8]>,
    stack: Vec<String>,
    roots: usize,
    pending: Option<String>,
    html_doctype: bool,
    xml_root_space: bool,
    fb2_encoding: Option<Fb2Encoding>,
    namespaces: Option<NamespaceResolver>,
    current_name: String,
}
fn text(value: impl AsRef<str>) -> Result<String> {
    Ok(value.as_ref().to_owned())
}
fn name(value: &str) -> Result<String> {
    Ok(value.rsplit(':').next().unwrap_or("").into())
}
fn unescape(s: &str, fb2: bool) -> Result<String> {
    let value =
        quick_xml::escape::unescape(s).map_err(|_| bad("Unknown or malformed XML entity"))?;
    // Quick-XML rejects zero, but numeric references can produce other XML-
    // forbidden Unicode scalars. Apply the same policy as the source check.
    if value.chars().any(|c| invalid_xml_char(c, fb2)) {
        return Err(bad("Invalid XML character reference"));
    }
    Ok(value.into_owned())
}
impl<'a> Xml<'a> {
    pub fn new(text: &'a str) -> Self {
        Self {
            reader: Reader::from_str(text),
            stack: vec![],
            roots: 0,
            pending: None,
            html_doctype: false,
            xml_root_space: false,
            fb2_encoding: None,
            namespaces: None,
            current_name: String::new(),
        }
    }
    /// Visibility readers opt in; legacy token names/attributes and other parsers stay unchanged.
    pub fn namespaced(text: &'a str) -> Self {
        let mut value = Self::new(text);
        let mut namespaces = NamespaceResolver::default();
        // Existing XML depth (64) and per-element attribute (64) caps already bound this set.
        namespaces.set_max_namespace_bindings(64 * 64);
        value.namespaces = Some(namespaces);
        value
    }
    /// The picker requires XML `S` outside the root. Keep the established
    /// tokenizer behavior for existing exports and other document decoders.
    pub(crate) fn picker_namespaced(text: &'a str) -> Self {
        let mut value = Self::namespaced(text);
        value.xml_root_space = true;
        value
    }
    pub(crate) fn fictionbook(text: &'a str, input: &[u8]) -> Self {
        let mut value = Self::picker_namespaced(text);
        value.fb2_encoding = Some(Fb2Encoding::from_input(input));
        value.reader.config_mut().check_comments = true;
        value
    }
    /// Qualified spelling of the last Start token from a namespaced reader.
    pub(crate) fn start_qname(&self) -> &str { &self.current_name }
    pub fn depth(&self) -> usize { self.stack.len() }
    /// Bound URI borrowed from the current scope; unbound/unknown is never a URI.
    pub(crate) fn element_namespace(&self) -> Option<&str> {
        match self.namespaces.as_ref()?.resolve_element(QName(&self.current_name)).0 {
            ResolveResult::Bound(uri) => Some(uri.0), _ => None,
        }
    }
    pub(crate) fn attribute_namespace(&self, key: &str) -> Option<&str> {
        match self.namespaces.as_ref()?.resolve_attribute(QName(key)).0 {
            ResolveResult::Bound(uri) => Some(uri.0), _ => None,
        }
    }
    pub fn element_in(&self, namespace: &str) -> bool {
        self.element_namespace() == Some(namespace)
    }
    pub fn attr_in<'b>(&self, attrs: &'b [(String, String)], namespace: &str, local: &str) -> Option<&'b str> {
        let resolver = self.namespaces.as_ref()?;
        attrs.iter().find_map(|(key, value)| {
            let (resolved, name) = resolver.resolve_attribute(QName(key));
            (name.as_ref() == local && matches!(resolved,
                ResolveResult::Bound(uri) if uri.0 == namespace)).then_some(value.as_str())
        })
    }
    pub fn xhtml_with_directions(text: &'a str) -> Self {
        let mut reader = Self::namespaced(text);
        reader.html_doctype = true;
        reader
    }
    pub fn xhtml_element(&self) -> bool {
        self.namespaces.as_ref().is_some_and(|resolver| match resolver.resolve_element(QName(&self.current_name)).0 {
            ResolveResult::Unbound => true,
            ResolveResult::Bound(value) => value.0 == "http://www.w3.org/1999/xhtml",
            _ => false,
        })
    }
    pub fn xhtml(text: &'a str) -> Self {
        let mut reader = Self::new(text);
        reader.html_doctype = true;
        reader
    }
    pub fn next(&mut self, cx: &mut Context) -> Result<Token> {
        if let Some(n) = self.pending.take() {
            self.stack.pop();
            if let Some(resolver) = &mut self.namespaces { resolver.pop(); }
            return Ok(Token::End(n));
        }
        let fb2 = self.fb2_encoding.is_some();
        loop {
            cx.tick()?;
            // Count the raw stream position, not just tokens returned to FB2.
            let fb2_decl_at_start = fb2 && self.reader.buffer_position() == 0;
            let event = self
                .reader
                .read_event()
                .map_err(|_| bad("Malformed document XML"))?;
            let empty = matches!(&event, Event::Empty(_));
            match event {
                Event::Start(e) | Event::Empty(e) => {
                    let n = name(e.name().as_ref())?;
                    if self.stack.len() == 64 {
                        return Err(limit("XML nesting limit exceeded"));
                    }
                    if self.stack.is_empty() {
                        self.roots += 1;
                        if self.roots != 1 {
                            return Err(bad("Multiple XML roots"));
                        }
                    }
                    let mut attrs = vec![];
                    for a in e.attributes() {
                        let a = a.map_err(|_| bad("Invalid XML attribute"))?;
                        if attrs.len() == 64 || a.value.len() > 65536 {
                            return Err(limit("XML attribute limit exceeded"));
                        }
                        attrs.push((text(a.key.as_ref())?, unescape(&text(&a.value)?, fb2)?));
                    }
                    if let Some(resolver) = &mut self.namespaces {
                        self.current_name.clear();
                        self.current_name.push_str(e.name().as_ref());
                        resolver.push(&BytesStart::new(self.current_name.as_str()))
                            .map_err(|_| bad("Invalid XML namespace scope"))?;
                        // Use the already-decoded attribute values, including character references.
                        for (key, value) in &attrs {
                            if let Some(prefix) = QName(key).as_namespace_binding() {
                                resolver.add(prefix, Namespace(value))
                                    .map_err(|_| bad("Invalid XML namespace binding"))?;
                            }
                        }
                    }
                    self.stack.push(n.clone());
                    if empty {
                        self.pending = Some(n.clone());
                    }
                    return Ok(Token::Start(n, attrs));
                }
                Event::End(e) => {
                    let n = name(e.name().as_ref())?;
                    if self.stack.pop().as_deref() != Some(&n) {
                        return Err(bad("Unbalanced XML"));
                    }
                    if let Some(resolver) = &mut self.namespaces { resolver.pop(); }
                    return Ok(Token::End(n));
                }
                Event::Text(e) => {
                    if self.xml_root_space && self.stack.is_empty()
                        && !e.as_ref().bytes().all(|b| matches!(b, b' ' | b'\t' | b'\r' | b'\n'))
                    {
                        return Err(bad("Text outside XML root"));
                    }
                    let t = unescape(&text(e.as_ref())?, fb2)?;
                    if !self.xml_root_space && self.stack.is_empty() && !t.trim().is_empty() {
                        return Err(bad("Text outside XML root"));
                    }
                    return Ok(Token::Text(t));
                }
                Event::CData(e) => {
                    if self.stack.is_empty() {
                        return Err(bad("CDATA outside XML root"));
                    }
                    return Ok(Token::Text(text(e.as_ref())?));
                }
                Event::GeneralRef(e) => {
                    let t = unescape(&format!("&{};", text(e.as_ref())?), fb2)?;
                    if self.stack.is_empty() {
                        return Err(bad("Entity outside XML root"));
                    }
                    return Ok(Token::Text(t));
                }
                Event::DocType(e) => {
                    if !(self.html_doctype
                        && self.roots == 0
                        && e.as_ref().trim().eq_ignore_ascii_case("html"))
                    {
                        return Err(unsupported("Document DTDs are unsupported"));
                    }
                }
                Event::PI(e) if fb2 => {
                    if !xml_ncname(e.target()) || e.target().eq_ignore_ascii_case("xml") {
                        return Err(bad("Invalid FictionBook processing instruction"));
                    }
                }
                Event::Decl(e) => {
                    if let Some(physical) = self.fb2_encoding {
                        if !fb2_decl_at_start { return Err(bad("Misplaced FictionBook XML declaration")); }
                        fb2_declaration(e.as_ref(), physical)?;
                    } else if let Some(encoding) = e.encoding() {
                        let encoding = encoding.map_err(|_| bad("Invalid XML encoding"))?;
                        let enc = text(&encoding)?.to_ascii_lowercase();
                        if !matches!(enc.as_str(), "utf-8" | "utf-16" | "utf-16le" | "utf-16be") {
                            return Err(unsupported("Document XML encoding is unsupported"));
                        }
                    }
                }
                Event::Eof => {
                    if !self.stack.is_empty() || self.roots != 1 {
                        return Err(bad("Truncated document XML"));
                    }
                    return Ok(Token::Done);
                }
                _ => {}
            }
        }
    }
}

#[cfg(test)]
mod source_tests {
    use super::{source, Cow};

    #[test]
    fn utf8_source_borrows_the_original_payload_after_one_optional_bom() {
        for (input, offset, expected) in [
            ("<p>é</p>".as_bytes(), 0, "<p>é</p>"),
            ("\u{feff}\u{feff}text".as_bytes(), 3, "\u{feff}text"),
        ] {
            let Cow::Borrowed(text) = source(input).unwrap() else { panic!("UTF-8 source was copied") };
            assert_eq!(text, expected);
            assert_eq!(text.as_ptr(), input[offset..].as_ptr());
        }
    }

    #[test]
    fn utf16_source_owns_its_transcoded_text_for_both_byte_orders() {
        for input in [
            [0xff, 0xfe, 0x3d, 0xd8, 0x42, 0xde, 0xff, 0xfe],
            [0xfe, 0xff, 0xd8, 0x3d, 0xde, 0x42, 0xfe, 0xff],
        ] {
            let Cow::Owned(text) = source(&input).unwrap() else { panic!("UTF-16 must be transcoded") };
            assert_eq!(text, "\u{1f642}\u{feff}");
        }
    }

    #[test]
    fn source_keeps_the_existing_encoding_control_and_size_errors() {
        for (input, code, message) in [
            (&b"\xef\xbb\xbf\xff"[..], "UNSUPPORTED", "Document XML encoding is unsupported"),
            (&b"\xff\xfe\xff"[..], "MALFORMED", "Truncated UTF-16 text"),
            (&b"\xfe\xff\xff"[..], "MALFORMED", "Truncated UTF-16 XML"),
            (&b"\xff\xfe\x00\xd8"[..], "MALFORMED", "Malformed UTF-16 text"),
            (&b"\xfe\xff\xd8\x00"[..], "MALFORMED", "Invalid UTF-16 XML"),
            (&b"\x01"[..], "MALFORMED", "Invalid XML control character"),
            (&b"\xfe\xff\x00\x01"[..], "MALFORMED", "Invalid XML control character"),
        ] {
            let err = source(input).unwrap_err();
            assert_eq!((err.code, err.message), (code, message));
        }
        let limit = 8 * 1024 * 1024;
        let input = vec![b' '; limit + 1];
        assert_eq!(source(&input[..limit]).unwrap().len(), limit);
        let err = source(&input).unwrap_err();
        assert_eq!((err.code, err.message), ("LIMIT", "Document XML part exceeds 8 MiB"));
    }
}
