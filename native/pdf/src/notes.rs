//! Read text attached to markup annotations. Never follows actions or embedded files.
use lopdf::{Dictionary, Document};

const MAX_ENTRIES: usize = 4096;
const MAX_NODES: usize = 20_000;
const MAX_FIELD: usize = 65_536;
const MAX_NOTE: usize = 16_384;

#[derive(Debug, PartialEq)]
pub struct Entry {
    pub text: String,
    pub author: String,
    pub kind: &'static str,
    pub page: usize,
}
#[derive(Debug, Default)]
pub struct Notes {
    pub entries: Vec<Entry>,
    pub truncated: bool,
}

fn text(
    doc: &Document,
    node: &Dictionary,
    key: &[u8],
    limit: usize,
    truncated: &mut bool,
) -> Option<String> {
    let value = doc.dereference(node.get(key).ok()?).ok()?.1;
    let encoded = value.as_str().ok()?;
    if encoded.len() > MAX_FIELD {
        *truncated = true;
        return None;
    }
    let mut decoded = lopdf::decode_text_string(value).ok()?;
    let decoded = if key == b"Contents" {
        // The decoder removes only the encoded BOM. Further U+FEFF and whitespace
        // belong to the note, including HT/LF/CR in PDFDocEncoding.
        decoded.as_str()
    } else {
        // Author names are single-line labels regardless of the source encoding.
        decoded.retain(|character| !matches!(character, '\t' | '\n' | '\r'));
        decoded.trim_start_matches('\u{feff}').trim()
    };
    let mut end = decoded.len().min(limit);
    while !decoded.is_char_boundary(end) {
        end -= 1;
    }
    *truncated |= end < decoded.len();
    Some(decoded[..end].to_owned())
}

pub fn read(doc: &Document) -> Notes {
    let mut result = Notes::default();
    let mut nodes = 0;
    let mut remaining = super::MAX_TEXT;
    let pages = doc.get_pages();
    result.truncated = pages.len() > super::MAX_PAGES;
    'pages: for (page, id) in pages.into_iter().take(super::MAX_PAGES) {
        let annotations = doc
            .get_dictionary(id)
            .ok()
            .and_then(|node| node.get(b"Annots").ok())
            .and_then(|value| doc.dereference(value).ok())
            .and_then(|(_, value)| value.as_array().ok());
        let Some(annotations) = annotations else {
            continue;
        };
        for annotation in annotations {
            nodes += 1;
            if nodes > MAX_NODES || result.entries.len() == MAX_ENTRIES || remaining == 0 {
                result.truncated = true;
                break 'pages;
            }
            let Some(node) = doc
                .dereference(annotation)
                .ok()
                .and_then(|(_, value)| value.as_dict().ok())
            else {
                continue;
            };
            let subtype = node
                .get(b"Subtype")
                .ok()
                .and_then(|value| doc.dereference(value).ok())
                .and_then(|(_, value)| value.as_name().ok());
            let kind = match subtype {
                Some(b"Text") => "comment",
                Some(b"FreeText") => "text",
                Some(b"Highlight") => "highlight",
                Some(b"Underline") => "underline",
                Some(b"Squiggly") => "squiggly",
                Some(b"StrikeOut") => "strikeout",
                Some(b"Stamp") => "stamp",
                Some(b"Ink") => "ink",
                Some(b"Line") => "line",
                Some(b"Square") => "rectangle",
                Some(b"Circle") => "ellipse",
                Some(b"Polygon") => "polygon",
                Some(b"PolyLine") => "polyline",
                Some(b"Caret") => "caret",
                Some(b"Redact") => "redaction",
                _ => continue,
            };
            let Some(body) = text(
                doc,
                node,
                b"Contents",
                MAX_NOTE.min(remaining),
                &mut result.truncated,
            )
            .filter(|value| !value.is_empty()) else {
                continue;
            };
            remaining -= body.len();
            let author = text(doc, node, b"T", 512.min(remaining), &mut result.truncated)
                .unwrap_or_default();
            remaining -= author.len();
            result.entries.push(Entry {
                text: body,
                author,
                kind,
                page: page.saturating_sub(1) as usize,
            });
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use lopdf::{dictionary, Object};

    fn document(annotations: Vec<Object>) -> Document {
        let mut doc = Document::with_version("1.7");
        doc.trailer.set("Root", (1, 0));
        doc.objects.insert(
            (1, 0),
            dictionary! {"Type"=>"Catalog", "Pages"=>(2,0)}.into(),
        );
        doc.objects.insert(
            (2, 0),
            dictionary! {"Type"=>"Pages", "Kids"=>vec![Object::Reference((3,0))], "Count"=>1}
                .into(),
        );
        doc.objects.insert(
            (3, 0),
            dictionary! {"Type"=>"Page", "Parent"=>(2,0), "Annots"=>annotations}.into(),
        );
        doc
    }

    #[test]
    fn preserves_markup_unicode_and_order_without_following_actions_or_attachments() {
        let note = |kind: &str, value: &str| -> Object {
            dictionary! {"Subtype"=>kind, "Contents"=>lopdf::text_string(value), "T"=>lopdf::text_string("माया")}.into()
        };
        let mut doc = document(vec![
            note("Text", "  Check 😀\nSecond line  "),
            Object::Reference((4, 0)),
            note("Popup", "Duplicate"),
            note("FileAttachment", "Private attachment"),
            note("Link", "External action"),
            note("Text", " "),
            Object::Reference((99, 0)),
        ]);
        doc.objects.insert((4, 0), note("Highlight", "Keep this"));
        let notes = read(&doc);
        assert!(!notes.truncated);
        assert_eq!(
            notes.entries,
            vec![
                Entry {
                    text: "  Check 😀\nSecond line  ".into(),
                    author: "माया".into(),
                    kind: "comment",
                    page: 0
                },
                Entry {
                    text: "Keep this".into(),
                    author: "माया".into(),
                    kind: "highlight",
                    page: 0
                },
                Entry {
                    text: " ".into(),
                    author: "माया".into(),
                    kind: "comment",
                    page: 0
                },
            ]
        );
    }

    #[test]
    fn contents_preserve_edges_and_authored_feff_after_only_the_encoding_marker() {
        let utf16 = |value: &str| -> Object {
            let bytes = [0xfe, 0xff].into_iter()
                .chain(value.encode_utf16().flat_map(u16::to_be_bytes)).collect::<Vec<_>>();
            Object::String(bytes, lopdf::StringFormat::Hexadecimal)
        };
        let utf8 = |value: &str| -> Object {
            let bytes = [0xef, 0xbb, 0xbf].into_iter()
                .chain(value.as_bytes().iter().copied()).collect::<Vec<_>>();
            Object::String(bytes, lopdf::StringFormat::Hexadecimal)
        };
        for body in ["    if flag:\n        execute()\n", "\t \r\n", "\u{feff}\u{feff}Authored\u{feff}", ""] {
            let mut encodings = vec![utf16(body), utf8(body)];
            if body.is_ascii() { encodings.push(Object::string_literal(body)); }
            for contents in encodings {
                let notes = read(&document(vec![dictionary! {
                    "Subtype"=>"Text", "Contents"=>contents, "T"=>lopdf::text_string("  Author  ")
                }.into()]));
                assert!(!notes.truncated);
                if body.is_empty() {
                    assert!(notes.entries.is_empty());
                } else {
                    assert_eq!(notes.entries, vec![Entry {
                        text: body.into(), author: "Author".into(), kind: "comment", page: 0,
                    }]);
                }
            }
        }
    }

    #[test]
    fn contents_byte_limit_counts_authored_whitespace_without_splitting_unicode() {
        for suffix in ["", " ", "\t", "\r", "\n", "😀"] {
            let body = "x".repeat(MAX_NOTE) + suffix;
            let notes = read(&document(vec![dictionary! {
                "Subtype"=>"Text", "Contents"=>lopdf::text_string(&body)
            }.into()]));
            assert_eq!(notes.entries[0].text, "x".repeat(MAX_NOTE));
            assert_eq!(notes.truncated, !suffix.is_empty());
        }
        let prefix = "x".repeat(MAX_NOTE - 1);
        let body = prefix.clone() + "😀\t";
        let notes = read(&document(vec![dictionary! {
            "Subtype"=>"Text", "Contents"=>lopdf::text_string(&body)
        }.into()]));
        assert_eq!(notes.entries[0].text, prefix);
        assert!(notes.truncated);
    }

    #[test]
    fn pdf_doc_contents_preserve_controls_without_reinterpreting_high_bytes_or_authors() {
        let ascii = " \tA\n\rB\t ";
        assert_eq!(lopdf::text_string(ascii).as_str().unwrap(), ascii.as_bytes());
        let encoded = vec![b' ', b'\t', 0x80, 0xa0, b'\n', 0xfe, 0xff, b'\r',
            0xef, 0xbb, 0xbf, b'\t', 0x00, 0x01, 0x0c, 0x7f, 0x9f, b' '];
        let note = dictionary! {
            "Subtype"=>"Text", "Contents"=>Object::string_literal(encoded),
            "T"=>Object::string_literal(b" A\tB\nC\rD ".to_vec())
        };
        let notes = read(&document(vec![note.into()]));
        assert_eq!(notes.entries, vec![Entry {
            text: " \t•€\nþÿ\rï»¿\t ".into(), author: "ABCD".into(), kind: "comment", page: 0,
        }]);
        assert!(!notes.truncated);
    }

    #[test]
    fn malformed_whole_string_bom_encodings_are_still_skipped() {
        for encoded in [vec![0xef, 0xbb, 0xbf, 0xff, b'\n'], vec![0xfe, 0xff, 0xd8, 0x00, 0x00, 0x0a]] {
            let notes = read(&document(vec![dictionary! {
                "Subtype"=>"Text", "Contents"=>Object::string_literal(encoded)
            }.into()]));
            assert!(notes.entries.is_empty());
            assert!(!notes.truncated);
        }
    }

    #[test]
    fn author_labels_drop_layout_controls_consistently_across_text_encodings() {
        let author = " A\tB\nC\rD ";
        let utf16 = [0xfe, 0xff].into_iter()
            .chain(author.encode_utf16().flat_map(u16::to_be_bytes)).collect::<Vec<_>>();
        let utf8 = [0xef, 0xbb, 0xbf].into_iter()
            .chain(author.as_bytes().iter().copied()).collect::<Vec<_>>();
        for author in [author.as_bytes().to_vec(), utf16, utf8] {
            let notes = read(&document(vec![dictionary! {
                "Subtype"=>"Text", "Contents"=>Object::string_literal("\t A\nB\r "),
                "T"=>Object::String(author, lopdf::StringFormat::Hexadecimal)
            }.into()]));
            assert_eq!(notes.entries, vec![Entry {
                text: "\t A\nB\r ".into(), author: "ABCD".into(), kind: "comment", page: 0,
            }]);
            assert!(!notes.truncated);
        }
    }

    #[test]
    fn bounds_output_on_unicode_and_marks_omission() {
        let mut doc = document(vec![
            dictionary! {"Subtype"=>"Text", "Contents"=>lopdf::text_string(&"😀".repeat(5000))}
                .into(),
        ]);
        let notes = read(&doc);
        assert!(notes.truncated);
        assert!(notes.entries[0].text.len() <= MAX_NOTE);
        assert!(notes.entries[0].text.ends_with('😀'));
        doc.get_dictionary_mut((3, 0)).unwrap().set("Annots", vec![
            dictionary! {"Subtype"=>"Text", "Contents"=>Object::string_literal("x".repeat(MAX_FIELD + 1))}.into()
        ]);
        let notes = read(&doc);
        assert!(notes.truncated);
        assert!(notes.entries.is_empty());
        let note: Object =
            dictionary! {"Subtype"=>"Text", "Contents"=>lopdf::text_string("Comment")}.into();
        let notes = read(&document(vec![note; MAX_ENTRIES + 1]));
        assert_eq!(notes.entries.len(), MAX_ENTRIES);
        assert!(notes.truncated);
        let note: Object =
            dictionary! {"Subtype"=>"Text", "Contents"=>lopdf::text_string(&"x".repeat(MAX_NOTE))}
                .into();
        let notes = read(&document(vec![note; super::super::MAX_TEXT / MAX_NOTE + 2]));
        assert_eq!(
            notes
                .entries
                .iter()
                .map(|entry| entry.text.len())
                .sum::<usize>(),
            super::super::MAX_TEXT
        );
        assert!(notes.truncated);
    }

    #[test]
    fn malformed_references_are_skipped_and_node_budget_is_bounded() {
        let mut doc = document(vec![Object::Reference((4, 0)); MAX_NODES + 1]);
        doc.objects.insert((4, 0), Object::Reference((4, 0)));
        let notes = read(&doc);
        assert!(notes.entries.is_empty());
        assert!(notes.truncated);
    }
}
