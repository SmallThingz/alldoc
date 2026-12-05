//! Selected FB2 body text only. Use the same bounded, namespace-aware XML
//! reader as the Office parsers; never decode binary resources or follow links.
use crate::xml::{self, Token, Xml};
use crate::{append, bad, limit, prefix, unsupported, Context, Document, Result, TextBuffer};

const NS: &str = "http://www.gribuser.ru/xml/fictionbook/2.0";
// Same input ceiling as the rollback FB2 text reader; reject rather than parse an excerpt.
const INPUT_BYTES: usize = 512 * 1024;

#[derive(Clone, Copy)]
enum Line { ScopeTitle, Heading, Subtitle, Paragraph, Cell }

#[derive(Clone, Copy)]
enum Frame { Book, Body, Section, Title(bool), Annotation, Group, Poem, Stanza, Table, Row, Block(Line), Inline, Skip }

struct Scope {
    id: usize,
    label: String,
    named: bool,
}

fn finish_block(doc: &mut Document, last: &mut (usize, Option<usize>), scopes: &mut [Scope],
                line: Line, text: &str) {
    if text.trim().is_empty() { return; }
    if doc.full() {
        doc.truncated = true;
        return;
    }
    let depth = (scopes.len() as i32).min(6);
    let scope = scopes.last_mut().expect("block outside an admitted FB2 body");
    if matches!(line, Line::ScopeTitle) && !scope.named {
        let label = prefix(text, 1024);
        doc.truncated |= label.len() < text.len();
        scope.label.clear();
        scope.label.push_str(label);
        scope.named = true;
    }
    // The reader flattens sections in vector order. After a nested section,
    // reopen the parent as a continuation rather than moving its tail ahead of the child.
    if last.0 != scope.id {
        *last = (scope.id, doc.section(&scope.label, "document"));
    }
    let (kind, level) = match line {
        Line::Paragraph => ("paragraph", 0),
        Line::Cell => ("cell", 0),
        Line::Subtitle => ("heading", (depth + 1).min(6)),
        _ => ("heading", depth),
    };
    doc.push(last.1, kind, text, -1, -1, level);
}

/// The caller's prefix probe is only a routing hint. Validate the full XML and
/// the expanded root name, even for a stream advertised as FictionBook.
pub fn picker_text(input: &[u8], cancel: &mut dyn FnMut() -> bool) -> Result<Document> {
    let mut cx = Context::new(cancel);
    cx.check()?;
    if input.len() > INPUT_BYTES { return Err(limit("FictionBook exceeds the 512 KiB XML limit")); }
    let source = xml::fb2_source(input)?;
    let mut xml = Xml::fictionbook(&source, input);
    let mut doc = Document::new("FB2");
    let mut stack = Vec::new();
    let mut scopes = Vec::new();
    let (mut bodies, mut sections) = (0usize, 0usize);
    let mut last = (0, None);
    let mut buf = TextBuffer::default();

    loop {
        match xml.next(&mut cx)? {
            Token::Start(name, _) => {
                use Frame::*;
                // The shared token exposes the last local-name suffix. Never
                // combine that suffix with a namespace from a different prefix.
                if let Some((p, local)) = xml.start_qname().split_once(':') {
                    if !xml::xml_ncname(p) || local.is_empty() || local != name.as_str() || local.contains(':') {
                        return Err(bad("Malformed FictionBook qualified name"));
                    }
                }
                let parent = stack.last().copied();
                let frame = if parent.is_none() {
                    if name != "FictionBook" || !xml.element_in(NS) {
                        return Err(unsupported("Expected a FictionBook 2.0 root"));
                    }
                    Book
                } else if matches!(parent, Some(Skip)) {
                    Skip // exclusion is inherited even if a descendant re-enters NS
                } else if !xml.element_in(NS) {
                    doc.truncated |= !scopes.is_empty();
                    Skip
                } else {
                    match (parent, name.as_str()) {
                        (Some(Book), "body") => Body,
                        (Some(Body | Section), "section") => Section,
                        (Some(Body | Section), "title") => Title(true),
                        (Some(Group | Poem | Stanza), "title") => Title(false),
                        (Some(Section), "annotation") => Annotation,
                        (Some(Body | Section | Group), "epigraph" | "cite") |
                        (Some(Poem), "epigraph") | (Some(Annotation), "cite") => Group,
                        (Some(Section | Group | Annotation), "poem") => Poem,
                        (Some(Poem), "stanza") => Stanza,
                        (Some(Title(true)), "p") => Block(Line::ScopeTitle),
                        (Some(Title(false)), "p") => Block(Line::Heading),
                        (Some(Body | Section | Group | Annotation), "p") |
                        (Some(Poem), "date") |
                        (Some(Stanza), "v") |
                        (Some(Poem | Group), "text-author") => Block(Line::Paragraph),
                        (Some(Body | Section | Group | Annotation | Stanza), "subtitle") => Block(Line::Subtitle),
                        (Some(Section | Group | Annotation), "table") => Table,
                        (Some(Table), "tr") => Row,
                        // One selectable block per nonblank cell, never a concatenated row.
                        (Some(Row), "th" | "td") => Block(Line::Cell),
                        (Some(Block(_) | Inline), "emphasis" | "strong" | "a" | "style" |
                            "strikethrough" | "sub" | "sup" | "code") => Inline,
                        // No text, attributes (including href), CDATA or child
                        // elements of a metadata/image/binary subtree are published.
                        (_, "description" | "binary" | "image" | "empty-line") => Skip,
                        _ => {
                            doc.truncated |= !scopes.is_empty();
                            Skip
                        }
                    }
                };
                match frame {
                    Body | Section => {
                        let label = if matches!(frame, Body) {
                            bodies += 1;
                            format!("Body {bodies}")
                        } else {
                            sections += 1;
                            format!("Section {sections}")
                        };
                        scopes.push(Scope { id: bodies + sections, label, named: false });
                    }
                    Block(_) => buf.clear(),
                    _ => {}
                }
                stack.push(frame);
            }
            Token::Text(t) => {
                if matches!(stack.last(), Some(Frame::Block(_) | Frame::Inline)) {
                    append(&mut buf, &t, &mut doc.truncated);
                } else if !scopes.is_empty() && !matches!(stack.last(), Some(Frame::Skip)) {
                    // Ignore inter-element indentation, not unreported authored text
                    // in a misplaced/unsupported mixed-content structure.
                    doc.truncated |= !t.trim().is_empty();
                }
            }
            Token::End(_) => match stack.pop() {
                Some(Frame::Block(line)) => finish_block(&mut doc, &mut last, &mut scopes, line, &buf),
                Some(Frame::Body | Frame::Section) => { scopes.pop(); }
                _ => {}
            },
            Token::Done => break,
        }
    }
    cx.check()?;
    if doc.sections.is_empty() { return Err(unsupported("FictionBook has no readable body text")); }
    Ok(doc)
}

#[cfg(test)]
mod tests {
    use super::picker_text;
    use crate::Document;

    // Relative to native/documents/src/fb2.rs after insertion.
    const COASTAL: &[u8] =
        include_bytes!("../../../app/src/main/assets/examples/text/coastal-story.fb2");
    const NS: &str = "http://www.gribuser.ru/xml/fictionbook/2.0";
    const RAW_MAX: usize = 512 * 1024;

    fn book(children: &str) -> String {
        format!(r#"<FictionBook xmlns="{NS}">{children}</FictionBook>"#)
    }

    fn read(xml: &[u8]) -> crate::Result<Document> {
        picker_text(xml, &mut || false)
    }

    // Match the reader's section-then-block iteration, including the label
    // each block actually travels with, not just a search for expected words.
    fn items(doc: &Document) -> Vec<(&str, &str, &str)> {
        doc.sections.iter().flat_map(|s| {
            s.blocks.iter().map(move |b| (s.title.as_str(), b.kind, b.text.as_str()))
        }).collect()
    }

    #[test]
    fn coastal_story_displays_authored_titles_not_metadata_title() {
        let doc = read(COASTAL).unwrap();
        assert_eq!(doc.format, "FB2");
        assert!(!doc.truncated);
        assert_eq!(doc.sections.len(), 2);
        assert_eq!(items(&doc), [
            ("AllDoc coastal story", "heading", "AllDoc coastal story"),
            ("North cove", "heading", "North cove"),
            ("North cove", "paragraph", "The tide had left small pools between the rocks. We paused to watch the birds before walking to the lighthouse."),
        ]);
    }

    #[test]
    fn authored_annotation_poem_and_table_cells_stay_in_source_order() {
        let doc = read(include_bytes!("../fixtures/fb2-visible-source.fb2")).unwrap();
        assert!(!doc.truncated);
        assert_eq!(doc.sections.len(), 1);
        let section = &doc.sections[0];
        assert_eq!(section.title, "Harbour log");
        let actual: Vec<_> = section.blocks.iter().map(|b| (b.kind, b.text.as_str())).collect();
        assert_eq!(actual, [
            ("heading", "Harbour log"), ("paragraph", "Read the tide."),
            ("paragraph", "Mind the shoals."), ("paragraph", "The sea remembers."),
            ("paragraph", "A sailor"), ("paragraph", "First light"), ("paragraph", "Last buoy"),
            ("paragraph", "Early April"), ("cell", "Mark"), ("cell", "Depth"),
            ("cell", "Amber"), ("cell", "Nine feet"), ("paragraph", "Back ashore."),
        ]);
    }

    #[test]
    fn foreign_and_excluded_wrappers_cannot_publish_new_block_types() {
        let xml = book(concat!(
            "<body><section xmlns:x='urn:unrelated'><annotation><x:p>foreign</x:p></annotation>",
            "<poem><x:epigraph><p>rebound</p></x:epigraph><date value='not text'/></poem>",
            "<table><x:tr><td>wrong row</td></x:tr><tr><td>A<x:i><strong>secret</strong></x:i>B</td>",
            "<td/><th>C</th><x:td>D</x:td></tr></table></section></body>",
            "<binary><table><tr><td>not a cell</td></tr></table></binary>",
        ));
        let doc = read(xml.as_bytes()).unwrap();
        assert!(doc.truncated);
        assert_eq!(items(&doc), [("Section 1", "cell", "AB"), ("Section 1", "cell", "C")]);
    }

    #[test]
    fn picker_requires_xml_space_outside_but_keeps_authored_nbsp_inside() {
        let root = book("<body><section><p>A\u{a0}B</p></section></body>");
        let doc = read(format!(" \t\r\n{root}\n").as_bytes()).unwrap();
        assert_eq!(items(&doc), [("Section 1", "paragraph", "A\u{a0}B")]);
        for xml in [format!("\u{a0}{root}"), format!("{root}\u{2003}"), format!("{root}&#32;")] {
            assert_eq!(read(xml.as_bytes()).unwrap_err().code, "MALFORMED");
        }
    }

    #[test]
    fn resumed_parent_is_a_new_run_without_replaying_its_title() {
        let xml = book(concat!(
            "<body><section><title><p>Parent</p><p>Second line</p></title><p>Before</p>",
            "<section><title><p>Child</p></title><p>Inside</p></section><p>After</p></section>",
            "<section><title><p>Sibling</p></title></section></body>",
        ));
        let doc = read(xml.as_bytes()).unwrap();
        let labels: Vec<_> = doc.sections.iter().map(|s| s.title.as_str()).collect();
        assert_eq!(labels, ["Parent", "Child", "Parent", "Sibling"]);
        assert_eq!(items(&doc), [
            ("Parent", "heading", "Parent"), ("Parent", "heading", "Second line"),
            ("Parent", "paragraph", "Before"), ("Child", "heading", "Child"),
            ("Child", "paragraph", "Inside"), ("Parent", "paragraph", "After"),
            ("Sibling", "heading", "Sibling"),
        ]);
    }

    #[test]
    fn expanded_names_ancestry_and_inline_boundaries_control_publication() {
        let xml = format!(r##"<f:FictionBook xmlns:f="{NS}" xmlns:q="urn:not-fb2" xmlns:x="http://www.w3.org/1999/xlink">
            <f:description><f:title-info><f:book-title>SECRET TITLE</f:book-title>
              <f:annotation><f:p>SECRET META</f:p></f:annotation></f:title-info></f:description>
            <q:wrapper><f:body><f:section><f:p>SECRET BODY</f:p></f:section></f:body></q:wrapper>
            <f:body><f:section><f:title><f:p>North <f:emphasis>cove</f:emphasis></f:p></f:title>
              <q:wrapper><f:p>SECRET SUBTREE</f:p></q:wrapper><q:p>SECRET P</q:p>
              <f:p>sea<f:strong>bird</f:strong> &amp; <f:a x:href="#SECRET_TARGET">tide</f:a><q:emphasis>SECRET INLINE</q:emphasis><![CDATA[.]]></f:p>
            </f:section></f:body><f:binary id="SECRET_ID" content-type="image/png">U0VDUkVUIEJJTkFSWQ==</f:binary>
            </f:FictionBook>"##);
        let doc = read(xml.as_bytes()).unwrap();
        assert_eq!(doc.sections.len(), 1);
        assert_eq!(items(&doc), [
            ("North cove", "heading", "North cove"),
            ("North cove", "paragraph", "seabird & tide."),
        ]);
    }

    #[test]
    fn no_generic_text_fallback_or_metadata_only_success() {
        for xml in [
            "just plain text".to_owned(),
            "<html><body><p>HTML only</p></body></html>".to_owned(),
            "<FictionBook xmlns='urn:other'><body><section><p>No</p></section></body></FictionBook>".to_owned(),
            book("<description><title-info><book-title>Only metadata</book-title></title-info></description>"),
            book("<body><section><p> \t\n </p></section></body><binary id='x'>QUJD</binary>"),
        ] {
            assert!(read(xml.as_bytes()).is_err());
        }
    }

    #[test]
    fn malformed_prefix_chains_cannot_borrow_a_namespace_and_local_name() {
        let bad_root = format!("<f:x:FictionBook xmlns:f='{NS}'><f:body><f:p>bad</f:p></f:body></f:x:FictionBook>");
        let bad_block = book(&format!("<body xmlns:f='{NS}'><section><f:x:p>bad</f:x:p></section></body>"));
        for xml in [bad_root, bad_block] { assert!(read(xml.as_bytes()).is_err()); }
    }

    #[test]
    fn misplaced_body_text_cannot_be_silently_lost() {
        let doc = read(book("<body><section><p>kept</p>lost</section></body>").as_bytes()).unwrap();
        assert!(doc.truncated);
        assert_eq!(doc.sections[0].blocks[0].text, "kept");
    }

    #[test]
    fn malformed_skipped_subtree_and_dtd_are_not_success() {
        let xml = book("<body><section><p>Visible</p></section></body><binary id='z'>AA==</wrong>");
        assert_eq!(read(xml.as_bytes()).unwrap_err().code, "MALFORMED");
        let valid = book("<body><section><p>Visible</p></section></body>");
        assert!(read(format!("<!DOCTYPE FictionBook>{valid}").as_bytes()).is_err());
    }

    #[test]
    fn raw_byte_cap_is_inclusive_and_counts_excluded_binary() {
        let mut xml = book("<body><section><title><p>Here</p></title><p>Visible</p></section></body><binary id='b' content-type='image/png'></binary>");
        let insert = xml.find("</binary>").unwrap();
        let room = RAW_MAX - xml.len();
        // Complete base64 quartets, padded to the raw XML boundary with whitespace.
        xml.insert_str(insert, &("QUJD".repeat(room / 4) + &" ".repeat(room % 4)));
        assert_eq!(xml.len(), RAW_MAX);
        let doc = read(xml.as_bytes()).unwrap();
        assert!(!doc.truncated);
        assert_eq!(items(&doc), [("Here", "heading", "Here"), ("Here", "paragraph", "Visible")]);
        xml.push(' '); // still well-formed
        assert_eq!(read(xml.as_bytes()).unwrap_err().code, "LIMIT");
    }

    #[test]
    fn retained_block_limit_preserves_prefix_and_still_validates_tail() {
        let mut children = String::from("<body><section>");
        children.push_str(&"<p>a</p>".repeat(4095));
        children.push_str("<p>last retained</p><p>not retained</p></section></body>");
        let doc = read(book(&children).as_bytes()).unwrap();
        assert!(doc.truncated);
        let blocks: Vec<_> = doc.sections.iter().flat_map(|s| &s.blocks).collect();
        assert_eq!(blocks.len(), 4096);
        assert!(blocks[..4095].iter().all(|b| b.kind == "paragraph" && b.text == "a"));
        assert_eq!(blocks[4095].text, "last retained");
        children.push_str("<binary>AA==</wrong>");
        assert_eq!(read(book(&children).as_bytes()).unwrap_err().code, "MALFORMED");
    }

    #[test]
    fn cancellation_at_entry_and_while_parsing_propagates() {
        assert_eq!(picker_text(COASTAL, &mut || true).unwrap_err().code, "CANCELLED");
        let xml = book(&format!("<body><section>{}</section></body>", "<p>text</p>".repeat(2048)));
        let mut polls = 0;
        let result = picker_text(xml.as_bytes(), &mut || {
            polls += 1;
            polls >= 3
        });
        assert_eq!(result.unwrap_err().code, "CANCELLED");
    }
}
