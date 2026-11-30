//! Direction records describe retained text. They never enter the block text itself.
use crate::{append, Context, Document, Result, TextBuffer};
use unicode_bidi::{bidi_class, BidiClass};

const LIMIT: usize = 8192;
const MAX_INLINE_DEPTH: usize = 24;
const WARNING: &str = "Some EPUB text direction could not be applied.";

#[derive(Debug, Default)]
pub struct ParagraphDirection {
    // Default/left-to-right/right-to-left/automatic separately for each line of pre.
    pub base: u8,
    pub runs: Vec<DirectionRun>,
}

#[derive(Debug, PartialEq)]
pub struct DirectionRun {
    pub start: usize,
    pub end: usize,
    // Isolate LTR/RTL, then isolate-override LTR/RTL.
    pub kind: u8,
}

#[derive(Clone, Copy)]
struct Owner {
    rtl: Option<bool>,
    line_auto: bool,
    override_text: bool,
    inline_parent: Option<usize>,
}

#[derive(Clone, Copy, Default)]
struct Frame {
    direction: Option<usize>,
    paragraph: Option<usize>,
    inline: Option<usize>,
    scan: Option<usize>,
}

struct PendingBlock {
    block: usize,
    base: Option<usize>,
    runs: Vec<(usize, usize, usize)>,
}

#[derive(Default)]
pub(crate) struct Directions {
    frames: Vec<Frame>,
    owners: Vec<Owner>,
    current: Option<usize>,
    open_runs: Vec<(usize, usize)>,
    runs: Vec<(usize, usize, usize)>,
    pending: Vec<PendingBlock>,
    units: usize,
    run_count: usize,
    omitted: bool,
    conflicting_controls: bool,
}

impl Directions {
    pub fn enter(&mut self, name: &str, dir: Option<&str>, html: bool, block: bool) {
        let mut frame = self.frames.last().copied().unwrap_or_default();
        if html && name == "textarea" {
            // Text in this element cannot determine an ancestor's auto direction.
            frame.scan = None;
        }
        let inherent_auto = html && name == "bdi";
        let explicit = html && dir.is_some_and(|value| ["ltr", "rtl", "auto"].iter()
            .any(|keyword| value.eq_ignore_ascii_case(keyword)));
        if !self.omitted && (inherent_auto || explicit) {
            if self.owners.len() == LIMIT {
                self.omitted = true;
            } else {
                let rtl = dir.and_then(|value| {
                    if value.eq_ignore_ascii_case("ltr") { Some(false) }
                    else if value.eq_ignore_ascii_case("rtl") { Some(true) }
                    else { None }
                });
                let id = self.owners.len();
                self.owners.push(Owner { rtl, line_auto: name == "pre" && rtl.is_none(),
                    override_text: name == "bdo", inline_parent: frame.inline });
                frame.direction = Some(id);
                frame.scan = Some(id);
                if !block { frame.inline = Some(id); }
            }
        }
        if block {
            frame.paragraph = frame.direction;
            frame.inline = None;
        }
        self.frames.push(frame);
    }

    pub fn exit(&mut self) { self.frames.pop(); }

    pub fn observe(&mut self, value: &str, cx: &mut Context) -> Result<()> {
        if let Some(id) = self.frames.last().and_then(|frame| frame.scan) {
            let owner = &mut self.owners[id];
            if owner.rtl.is_none() && !owner.line_auto {
                for (index, ch) in value.chars().enumerate() {
                    if index % 4096 == 0 { cx.check()?; }
                    owner.rtl = match bidi_class(ch) {
                        BidiClass::L => Some(false),
                        BidiClass::R | BidiClass::AL => Some(true),
                        _ => None,
                    };
                    if owner.rtl.is_some() { break; }
                }
            }
        }
        Ok(())
    }

    pub fn inline(&self) -> Option<usize> { self.frames.last().and_then(|frame| frame.inline) }

    pub fn append(&mut self, text: &mut TextBuffer, value: &str, truncated: &mut bool, inline: Option<usize>) {
        let before = text.len();
        append(text, value, truncated);
        if before == text.len() || self.omitted { return; }
        if self.owners.is_empty() { return; }
        // An explicit scope can start after ordinary content; use the actual retained prefix.
        if self.units == 0 && before > 0 { self.units = text[..before].encode_utf16().count(); }
        self.move_to(inline);
        self.units += text[before..].encode_utf16().count();
    }

    fn move_to(&mut self, inline: Option<usize>) {
        if inline == self.current || self.omitted { return; }
        let mut chain = Vec::new();
        let mut scope = inline;
        while let Some(id) = scope {
            if chain.len() == MAX_INLINE_DEPTH { self.omitted = true; return; }
            chain.push(id);
            scope = self.owners[id].inline_parent;
        }
        chain.reverse();
        let shared = self.open_runs.iter().zip(&chain).take_while(|((id, _), other)| id == *other).count();
        while self.open_runs.len() > shared {
            let (id, start) = self.open_runs.pop().unwrap();
            if start < self.units {
                if self.run_count == LIMIT { self.omitted = true; return; }
                self.run_count += 1;
                self.runs.push((id, start, self.units));
            }
        }
        self.open_runs.extend(chain.into_iter().skip(shared).map(|id| (id, self.units)));
        self.current = inline;
    }

    pub fn finish_block(&mut self, block: usize, paragraph: &str) {
        self.move_to(None);
        if self.omitted { return; }
        let base = self.frames.last().and_then(|frame| frame.paragraph);
        let mut runs = std::mem::take(&mut self.runs);
        // Do not let literal author controls close a synthetic markup isolate.
        if !runs.is_empty() && paragraph.chars().any(|ch|
            matches!(ch, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')) {
            self.conflicting_controls = true;
            runs.clear();
        }
        if base.is_some() || !runs.is_empty() { self.pending.push(PendingBlock { block, base, runs }); }
        self.units = 0;
    }

    pub fn finish(mut self, doc: &mut Document, section: Option<usize>) {
        if self.omitted || self.conflicting_controls { doc.warn(WARNING); }
        if self.omitted || self.pending.is_empty() { return; }
        let Some(section) = section else { return; };
        let mut directions = Vec::with_capacity(self.pending.len());
        let mut added_runs = 0;
        for pending in self.pending.drain(..) {
            let block = &doc.sections[section].blocks[pending.block];
            let end = block.text.encode_utf16().count();
            let base = pending.base.map_or(0, |id| {
                let owner = self.owners[id];
                if owner.line_auto { 3 } else if owner.rtl.unwrap_or(false) { 2 } else { 1 }
            });
            let mut runs = pending.runs;
            // Stable outer-first ranges, including identical start/end after clipping.
            runs.sort_by_key(|&(id, start, last)| (start, std::cmp::Reverse(last), id));
            let runs = runs.into_iter().filter_map(|(id, start, last)| {
                let last = last.min(end);
                let owner = self.owners[id];
                (start < last).then_some(DirectionRun { start, end: last,
                    kind: 1 + u8::from(owner.rtl.unwrap_or(false)) + 2 * u8::from(owner.override_text) })
            }).collect::<Vec<_>>();
            added_runs += runs.len();
            if doc.epub_direction_runs + added_runs > LIMIT { doc.warn(WARNING); return; }
            if base != 0 || !runs.is_empty() { directions.push((pending.block, ParagraphDirection { base, runs })); }
        }
        for (index, direction) in directions { doc.sections[section].blocks[index].direction = Some(direction); }
        doc.epub_direction_runs += added_runs;
    }
}
