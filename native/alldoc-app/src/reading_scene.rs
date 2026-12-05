//! Read the bundled RTF as decoded text. These are paragraph steps, not RTF pages.
use crate::document::{self, Document};
use native_ui::dsl::{ActionId, Node};
use smallthingz_native_ui::alldoc::{
    ReaderAction, ReaderActions, ReaderLayout, ReaderPaging, ReaderPalette, ReaderText,
};

const OFFICE_GUIDE: &[u8] =
    include_bytes!("../../../app/src/main/assets/examples/office/office-guide.rtf");
const FILE_NAME: &str = "office-guide.rtf";
const PREVIOUS: ActionId = ActionId(0x2500);
const NEXT: ActionId = ActionId(0x2501);
const SCOPE: &str = "Office guide (bundled RTF)\nText only; not original layout.";
const EMPTY: &str = "This example has no readable text.";
const FAILED: &str = "Could not read this bundled example.";

pub struct Reader {
    content: Result<Document, &'static str>,
    at: usize,
    count: usize,
}

fn paragraphs(document: &Document) -> impl Iterator<Item = (&str, &str)> {
    document.sections.iter().flat_map(|section| {
        section.blocks.iter()
            .filter(|block| block.kind == "paragraph" && !block.text.is_empty())
            .map(move |block| (section.title.as_str(), block.text.as_str()))
    })
}

impl Reader {
    pub fn open_example() -> Self {
        Self::decode(OFFICE_GUIDE)
    }

    fn decode(bytes: &[u8]) -> Self {
        let content = document::load(bytes, FILE_NAME, &mut || false).map_err(|error| error.message);
        let count = content.as_ref().map_or(0, |doc| paragraphs(doc).count());
        Self { content, at: 0, count }
    }

    /// Navigate only within the reader. The app shell owns Back to Home.
    pub fn activate(&mut self, action: ActionId) -> bool {
        self.at = match action {
            PREVIOUS if self.at > 0 => self.at - 1,
            NEXT if self.at + 1 < self.count => self.at + 1,
            _ => return false,
        };
        true
    }

    pub fn with_node<R>(
        &self,
        width_px: i32,
        height_px: i32,
        density: f32,
        back: ActionId,
        palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let layout = ReaderLayout::new(width_px, height_px, density);
        let position;
        let (status, text) = match &self.content {
            Err(message) => (FAILED, *message),
            Ok(doc) => match paragraphs(doc).nth(self.at) {
                None => ("", EMPTY),
                Some((section, text)) => {
                    let section = if section.is_empty() { "Text" } else { section };
                    let partial = if doc.truncated { " (partial text)" } else { "" };
                    position = format!(
                        "{section} · Paragraph {} of {}{partial}",
                        self.at + 1,
                        self.count,
                    );
                    (position.as_str(), text)
                }
            },
        };

        let paging = (self.count > 1).then_some(ReaderPaging {
            previous: ReaderAction { label: "Previous paragraph", action: PREVIOUS.0, enabled: self.at > 0 },
            next: ReaderAction { label: "Next paragraph", action: NEXT.0, enabled: self.at + 1 < self.count },
        });
        layout.with_node(
            ReaderText { scope: SCOPE, status, body: text },
            ReaderActions {
                back: ReaderAction { label: "Back to Home", action: back.0, enabled: true },
                paging,
            },
            palette,
            submit,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use native_ui::dsl::Content;

    const BACK: ActionId = ActionId(9);
    const AUTHORED: [&str; 5] = [
        "AllDoc field guide",
        "Normal view scrolls vertically.",
        "Present view shows one page at a time.",
        "Second page",
        "Keep a notebook close and a reading list short.",
    ];

    fn scene_at(reader: &Reader, index: usize) {
        let expected_position = format!("Document · Paragraph {} of {}", index + 1, AUTHORED.len());
        reader.with_node(360, 640, 1.0, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert!(matches!(children[0].content,
                Content::Button { label: "Back to Home", action: BACK, enabled: true, .. }));
            assert!(matches!(children[1].content, Content::Text { text } if text == SCOPE));
            assert!(matches!(children[2].content,
                Content::Text { text } if text == expected_position.as_str()));
            assert!(matches!(children[3].content, Content::Text { text } if text == AUTHORED[index]));
            assert!(matches!(children[4].content,
                Content::Button { label: "Previous paragraph", action: PREVIOUS, enabled, .. }
                    if enabled == (index > 0)));
            assert!(matches!(children[5].content,
                Content::Button { label: "Next paragraph", action: NEXT, enabled, .. }
                    if enabled == (index + 1 < AUTHORED.len())));
            let body = children[3].bounds;
            assert!(body.top < body.bottom && body.bottom <= children[4].bounds.top);
            assert!(children[4].bounds.right <= children[5].bounds.left);
        });
    }

    #[test]
    fn real_example_navigates_every_exact_decoded_paragraph_in_both_directions() {
        let mut reader = Reader::open_example();
        assert!(!reader.activate(PREVIOUS));
        assert!(!reader.activate(BACK));
        for index in 0..AUTHORED.len() {
            scene_at(&reader, index);
            assert_eq!(reader.activate(NEXT), index + 1 < AUTHORED.len());
        }
        for index in (0..AUTHORED.len() - 1).rev() {
            assert!(reader.activate(PREVIOUS));
            scene_at(&reader, index);
        }
        assert!(!reader.activate(PREVIOUS));
    }

    #[test]
    fn truncated_existing_asset_keeps_back_but_does_not_offer_paging() {
        let bytes = OFFICE_GUIDE.trim_ascii_end();
        let mut reader = Reader::decode(&bytes[..bytes.len() - 1]);
        assert!(!reader.activate(NEXT));
        assert!(!reader.activate(PREVIOUS));
        reader.with_node(360, 640, 1.0, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert_eq!(children.len(), 4);
            assert!(matches!(children[0].content,
                Content::Button { action: BACK, enabled: true, .. }));
            assert!(matches!(children[2].content, Content::Text { text: FAILED }));
            assert!(matches!(children[3].content, Content::Text { text } if !text.is_empty()));
        });
    }

    #[test]
    fn metadata_only_existing_asset_has_no_text_or_paging() {
        // Keep its actual RTF header through the end of its font table.
        let header_end = OFFICE_GUIDE.windows(2).position(|pair| pair == b"}}").unwrap() + 2;
        let mut header_only = OFFICE_GUIDE[..header_end].to_vec();
        header_only.push(b'}');
        let mut reader = Reader::decode(&header_only);
        assert!(!reader.activate(NEXT));
        assert!(!reader.activate(PREVIOUS));
        reader.with_node(360, 640, 1.0, BACK, ReaderPalette::Inherit, |node| {
            let Content::Frame { children } = node.content else { panic!("reader frame"); };
            assert_eq!(children.len(), 4);
            assert!(matches!(children[3].content, Content::Text { text: EMPTY }));
        });
    }
}
