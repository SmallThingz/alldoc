//! Picker-only saved sheet/slide visibility. This is not a layout style engine.
use crate::{bad, limit, package::Package, unsupported, xml::{self, Token, Xml}, Context, Result};
use std::collections::BTreeMap;

pub(super) const OFFICE: &str = "urn:oasis:names:tc:opendocument:xmlns:office:1.0";
const STYLE: &str = "urn:oasis:names:tc:opendocument:xmlns:style:1.0";
const TABLE: &str = "urn:oasis:names:tc:opendocument:xmlns:table:1.0";
const DRAW: &str = "urn:oasis:names:tc:opendocument:xmlns:drawing:1.0";
const PRESENTATION: &str = "urn:oasis:names:tc:opendocument:xmlns:presentation:1.0";
const STYLE_LIMIT: usize = 4096;
const NAME_LIMIT: usize = 1024;
const CHAIN_LIMIT: usize = 32;

#[derive(Clone, Copy)]
pub(super) enum Family { Sheet, Slide }

impl Family {
    pub(super) fn element(self) -> (&'static str, &'static str) {
        match self { Self::Sheet => ("table", TABLE), Self::Slide => ("page", DRAW) }
    }

    fn properties(self) -> (&'static str, &'static str, &'static str) {
        match self {
            Self::Sheet => ("table-properties", TABLE, "display"),
            Self::Slide => ("drawing-page-properties", PRESENTATION, "visibility"),
        }
    }

    fn style_family(self) -> &'static str {
        match self { Self::Sheet => "table", Self::Slide => "drawing-page" }
    }
}

#[derive(Default)]
struct Definition {
    parent: Option<String>,
    shown: Option<bool>,
    conditional: bool,
    properties_seen: bool,
}

#[derive(Clone, Copy)]
enum Group { Common, Automatic, MasterAutomatic, Masters }

pub(super) struct Styles {
    pub(super) family: Family,
    automatic: BTreeMap<String, Definition>,
    common: BTreeMap<String, Definition>,
    master_automatic: BTreeMap<String, Definition>,
    masters: BTreeMap<String, Option<String>>,
    default: Option<Definition>,
    flat: bool,
    version: Option<u8>,
    master_fallback: bool,
}

impl Styles {
    pub(super) fn load(source: &str, package: Option<&mut Package>, family: Family, cx: &mut Context) -> Result<Self> {
        let mut styles = Self { family, automatic: BTreeMap::new(), common: BTreeMap::new(),
            master_automatic: BTreeMap::new(), masters: BTreeMap::new(), default: None,
            flat: false, version: None, master_fallback: false };
        styles.read(source, false, cx)?;
        if let Some(package) = package.filter(|package| package.has("styles.xml")) {
            let bytes = package.read("styles.xml", cx)?;
            styles.read(&xml::source(&bytes)?, true, cx)?;
        }
        Ok(styles)
    }

    fn read(&mut self, source: &str, external: bool, cx: &mut Context) -> Result<()> {
        let mut xml = Xml::namespaced(source);
        let (mut group, mut active) = (None, None::<(Group, Option<String>, Definition)>);
        let (property, flag_ns, flag) = self.family.properties();
        let mut flat = false;
        loop {
            match xml.next(cx)? {
                Token::Start(name, attrs) => match xml.depth() {
                    1 => {
                        flat = !external && name == "document";
                        if !xml.element_in(OFFICE) || !(flat || name == if external { "document-styles" } else { "document-content" }) {
                            return Err(bad("Unexpected ODF visibility style part"));
                        }
                        let version = match attribute(&xml, &attrs, OFFICE, "version")?.map(str::trim_ascii) {
                            None => None,
                            Some("1.0") => Some(0), Some("1.1") => Some(1), Some("1.2") => Some(2),
                            Some("1.3") => Some(3), Some("1.4") => Some(4),
                            _ => return Err(unsupported("Unknown OpenDocument visibility version")),
                        };
                        if external {
                            if self.version.zip(version).is_some_and(|(content, styles)| content != styles) {
                                return Err(bad("Conflicting OpenDocument content and styles versions"));
                            }
                            if self.version.is_none() && version == Some(4) && matches!(self.family, Family::Slide) {
                                return Err(unsupported("OpenDocument presentation visibility version could not be verified"));
                            }
                        } else {
                            self.flat = flat;
                            self.version = version;
                            self.master_fallback = version == Some(4) && matches!(self.family, Family::Slide);
                        }
                    }
                    2 => {
                        if !external && name == "body" && xml.element_in(OFFICE) { break; }
                        group = if xml.element_in(OFFICE) {
                            match name.as_str() {
                                "styles" if external || flat => Some(Group::Common),
                                "automatic-styles" if !external => Some(Group::Automatic),
                                "automatic-styles" if self.master_fallback => Some(Group::MasterAutomatic),
                                "master-styles" if self.master_fallback && (external || flat) => Some(Group::Masters),
                                _ => None,
                            }
                        } else { None };
                    }
                    3 => {
                        let Some(group) = group else { continue };
                        if !xml.element_in(STYLE) { continue; }
                        if matches!(group, Group::Masters) {
                            if name == "master-page" {
                                let name = check_name(attribute(&xml, &attrs, STYLE, "name")?
                                    .ok_or_else(|| bad("ODF master page has no name"))?)?;
                                let reference = reference(&xml, &attrs, DRAW, "style-name")?.map(str::to_owned);
                                if self.masters.len() == STYLE_LIMIT { return Err(limit("ODF master visibility limit exceeded")); }
                                if self.masters.insert(name.into(), reference).is_some() {
                                    return Err(bad("Duplicate ODF master page"));
                                }
                            }
                            continue;
                        }
                        if attribute(&xml, &attrs, STYLE, "family")? != Some(self.family.style_family()) {
                            continue;
                        }
                        let style_name = match name.as_str() {
                            "style" => Some(check_name(attribute(&xml, &attrs, STYLE, "name")?.ok_or_else(|| bad("ODF visibility style has no name"))?)?.to_owned()),
                            "default-style" if matches!(group, Group::Common) => None,
                            _ => continue,
                        };
                        let parent = reference(&xml, &attrs, STYLE, "parent-style-name")?.map(str::to_owned);
                        if style_name.is_none() && parent.is_some() {
                            return Err(bad("ODF default visibility style has a parent"));
                        }
                        active = Some((group, style_name, Definition { parent, ..Definition::default() }));
                    }
                    4 if xml.element_in(STYLE) => {
                        let Some((_, _, entry)) = &mut active else { continue };
                        if name == "map" { entry.conditional = true; }
                        if name != property { continue; }
                        if std::mem::replace(&mut entry.properties_seen, true) {
                            return Err(bad("Duplicate ODF visibility properties"));
                        }
                        entry.shown = match (self.family, attribute(&xml, &attrs, flag_ns, flag)?.map(str::trim_ascii)) {
                            (_, None) => None,
                            (Family::Sheet, Some("true")) | (Family::Slide, Some("visible")) => Some(true),
                            (Family::Sheet, Some("false")) | (Family::Slide, Some("hidden")) => Some(false),
                            _ => return Err(bad("Invalid ODF sheet or slide visibility value")),
                        };
                    }
                    _ => {}
                },
                Token::End(_) if xml.depth() == 2 => {
                    let Some((group, name, entry)) = active.take() else { continue };
                    if self.automatic.len() + self.common.len() + self.master_automatic.len() >= STYLE_LIMIT {
                        return Err(limit("ODF visibility style limit exceeded"));
                    }
                    let duplicate = if let Some(name) = name {
                        match group {
                            Group::Automatic => self.automatic.insert(name, entry).is_some(),
                            Group::Common => self.common.insert(name, entry).is_some(),
                            Group::MasterAutomatic => self.master_automatic.insert(name, entry).is_some(),
                            Group::Masters => unreachable!("master pages are not style definitions"),
                        }
                    } else { self.default.replace(entry).is_some() };
                    if duplicate { return Err(bad("Duplicate ODF visibility style")); }
                }
                Token::Done => break,
                _ => {}
            }
        }
        Ok(())
    }

    pub(super) fn shown(&self, attrs: &[(String, String)], xml: &Xml<'_>, cx: &mut Context) -> Result<bool> {
        let (_, ns) = self.family.element();
        let (_, flag_ns, flag) = self.family.properties();
        if attribute(xml, attrs, flag_ns, flag)?.is_some() {
            return Err(bad("ODF visibility property must be on a style"));
        }
        if let Some(name) = reference(xml, attrs, ns, "style-name")? {
            if let Some(shown) = self.resolve(name, &self.automatic, cx)? { return Ok(shown); }
        }
        if self.master_fallback {
            if let Some(master) = reference(xml, attrs, DRAW, "master-page-name")? {
                let reference = self.masters.get(master)
                    .ok_or_else(|| unsupported("ODF master page visibility could not be resolved"))?;
                if let Some(name) = reference {
                    let automatic = if self.flat { &self.automatic } else { &self.master_automatic };
                    if let Some(shown) = self.resolve(name, automatic, cx)? { return Ok(shown); }
                }
            }
        }
        if self.default.as_ref().is_some_and(|entry| entry.conditional) {
            return Err(unsupported("Conditional default ODF visibility is not supported"));
        }
        // No saved hide instruction in the resolved style chain.
        Ok(self.default.as_ref().and_then(|entry| entry.shown).unwrap_or(true))
    }

    fn resolve(&self, name: &str, automatic: &BTreeMap<String, Definition>, cx: &mut Context) -> Result<Option<bool>> {
            let mut entry = match (automatic.get(name), self.common.get(name)) {
                (Some(_), Some(_)) => return Err(unsupported("Ambiguous ODF visibility style reference")),
                (Some(entry), None) | (None, Some(entry)) => entry,
                _ => return Err(unsupported("ODF sheet or slide visibility style could not be resolved")),
            };
            let mut seen = [entry; CHAIN_LIMIT];
            let mut count = 0;
            loop {
                cx.tick()?;
                if seen[..count].iter().any(|previous| std::ptr::eq(*previous, entry)) {
                    return Err(bad("Cyclic ODF visibility style inheritance"));
                }
                if count == CHAIN_LIMIT { return Err(limit("ODF visibility style inheritance limit exceeded")); }
                seen[count] = entry;
                count += 1;
                if entry.conditional { return Err(unsupported("Conditional ODF visibility is not supported")); }
                if entry.shown.is_some() { return Ok(entry.shown); }
                let Some(parent) = entry.parent.as_deref() else { break };
                entry = self.common.get(parent)
                    .ok_or_else(|| unsupported("ODF parent visibility style could not be resolved"))?;
            }
            Ok(None)
    }
}

// Namespace-aware tokens are first-match only. Refuse a second spelling of a
// relevant local name rather than silently accepting an ambiguous control.
fn attribute<'a>(xml: &Xml<'_>, attrs: &'a [(String, String)], ns: &str, name: &str) -> Result<Option<&'a str>> {
    let value = xml.attr_in(attrs, ns, name);
    if value.is_some() && attrs.iter().filter(|(key, _)| !key.starts_with("xmlns:")
        && key.rsplit(':').next() == Some(name)).take(2).count() > 1
    {
        return Err(bad("Ambiguous ODF visibility attribute"));
    }
    Ok(value)
}

fn check_name(name: &str) -> Result<&str> {
    let name = name.trim_ascii();
    if name.is_empty() { return Err(bad("Empty ODF visibility style reference")); }
    if name.len() > NAME_LIMIT { return Err(limit("ODF visibility style name limit exceeded")); }
    // XML 1.0 NCName: NameStartChar / NameChar without colon.
    fn start(c: char) -> bool {
        matches!(c, 'A'..='Z' | '_' | 'a'..='z' | '\u{C0}'..='\u{D6}' | '\u{D8}'..='\u{F6}' |
            '\u{F8}'..='\u{2FF}' | '\u{370}'..='\u{37D}' | '\u{37F}'..='\u{1FFF}' |
            '\u{200C}'..='\u{200D}' | '\u{2070}'..='\u{218F}' | '\u{2C00}'..='\u{2FEF}' |
            '\u{3001}'..='\u{D7FF}' | '\u{F900}'..='\u{FDCF}' | '\u{FDF0}'..='\u{FFFD}' | '\u{10000}'..='\u{EFFFF}')
    }
    let mut chars = name.chars();
    if !chars.next().is_some_and(start) || !chars.all(|c| start(c) || matches!(c,
        '-' | '.' | '0'..='9' | '\u{B7}' | '\u{300}'..='\u{36F}' | '\u{203F}'..='\u{2040}'))
    {
        return Err(bad("Invalid OpenDocument visibility style name"));
    }
    Ok(name)
}

fn reference<'a>(xml: &Xml<'_>, attrs: &'a [(String, String)], ns: &str, name: &str) -> Result<Option<&'a str>> {
    attribute(xml, attrs, ns, name)?.map(str::trim_ascii).filter(|value| !value.is_empty())
        .map(check_name).transpose()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn style_prepass_does_not_retokenize_large_or_invalid_body() {
        let body = "<office:dont-parse-here/>".repeat(10_000);
        let source = format!(r#"<office:document-content xmlns:office="{OFFICE}"><office:body>{body}"#);
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        Styles::load(&source, None, Family::Sheet, &mut cx).unwrap();
        assert!(cx.events < 16);
    }

    #[test]
    fn mismatched_style_part_version_is_malformed() {
        let content = format!(r#"<office:document-content xmlns:office="{OFFICE}" office:version="1.3"><office:body/>"#);
        let styles = format!(r#"<office:document-styles xmlns:office="{OFFICE}" office:version="1.4"/>"#);
        let mut cancel = || false;
        let mut cx = Context::new(&mut cancel);
        let mut visibility = Styles::load(&content, None, Family::Slide, &mut cx).unwrap();
        assert_eq!(visibility.read(&styles, true, &mut cx).unwrap_err().code, "MALFORMED");
    }
}
