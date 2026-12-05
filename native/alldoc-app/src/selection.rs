//! Platform-independent assembly of already resolved selection spans.

use std::ops::Range;
use std::sync::Arc;

pub const MAX_CHARACTERS: usize = 131_072;
pub const MAX_BOXES: usize = 32_768;
/// Largest UTF-8 buffer a page at the producer's UTF-16 cap could supply.
pub const MAX_PAGE_BYTES: usize = MAX_CHARACTERS * 3;
pub const PAGES_PER_STEP: usize = 1_024;

#[derive(Clone, Debug)]
pub struct Session(Arc<()>);

impl PartialEq for Session {
    fn eq(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.0, &other.0)
    }
}

impl Eq for Session {}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Endpoint {
    pub page: u32,
    /// Document order within this page. Use one consistent coordinate system for
    /// both endpoints, even when a platform query cannot supply a buffer offset.
    pub order: u32,
    /// Trusted UTF-16 offset in the actual page buffer, if available.
    pub offset: Option<u32>,
}

impl Endpoint {
    pub fn utf16(page: u32, offset: u32) -> Self {
        Self { page, order: offset, offset: Some(offset) }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Handle {
    Start,
    End,
}

/// The boundary endpoints belong to this page. Interior pages have neither.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PageClip {
    pub page: u32,
    pub start: Option<Endpoint>,
    pub end: Option<Endpoint>,
}

/// Normalized page-space highlight rectangle, in left/top/right/bottom order.
pub type Highlight = [f32; 4];

pub struct Span<'a> {
    pub utf16: Range<u32>,
    pub boxes: &'a [Highlight],
}

pub enum PageSlice<'a> {
    Unavailable,
    /// Positive proof of an image-only page with no authored text.
    CompleteImage,
    Page {
        text: &'a str,
        complete: bool,
        /// UTF-16 position in the continuous source.
        source_start: Option<u64>,
        selection: Option<Span<'a>>,
    },
    /// Exact selected text from a query, with geometry already resolved.
    /// Platform boundary indices are opaque and do not enter this representation.
    ExactFragment {
        text: &'a str,
        boxes: &'a [Highlight],
    },
}

/// Supplies slices from one immutable view pinned at admission. Implementations
/// must keep text and geometry stable across calls, even across step yields.
/// Cached page assembly admits complete views and authoritative exact fragments.
/// Create a fresh engine when replacing the document or its selection session.
pub trait PageSnapshot {
    fn session(&self) -> &Session;
    fn slice(&self, clip: PageClip) -> PageSlice<'_>;
}

#[derive(Debug, PartialEq)]
pub struct PageRange {
    pub page: u32,
    /// Offsets in the page buffer, or in the exact fragment when fragment_local.
    pub utf16: Range<u32>,
    pub fragment_local: bool,
    pub source_start: Option<u64>,
    pub boxes: Vec<Highlight>,
    /// Byte range of this piece within Selection::copy_text().
    pub copy_bytes: Range<usize>,
}

#[derive(Debug, PartialEq)]
pub struct Selection {
    text: String,
    ranges: Vec<PageRange>,
    moving_side: Handle,
}

impl Selection {
    pub fn copy_text(&self) -> &str {
        &self.text
    }

    pub fn page_ranges(&self) -> &[PageRange] {
        &self.ranges
    }

    pub fn range_on(&self, page: u32) -> Option<&PageRange> {
        self.ranges.binary_search_by_key(&page, |range| range.page)
            .ok()
            .map(|index| &self.ranges[index])
    }

    pub fn handle(&self, side: Handle) -> &PageRange {
        match side {
            Handle::Start => &self.ranges[0],
            Handle::End => &self.ranges[self.ranges.len() - 1],
        }
    }

    pub fn shows_handle(&self, page: u32, side: Handle) -> bool {
        self.handle(side).page == page
    }

    pub fn moving_side(&self) -> Handle {
        self.moving_side
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SelectionError {
    Stale,
    WrongSession,
    Unresolved(u32),
    InvalidSpan(u32),
    InvalidGeometry(u32),
    SourceMismatch(u32),
    CharacterLimit,
    BoxLimit,
    ScanLimit,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DragToken {
    session: Session,
    generation: u64,
}

#[derive(Debug)]
struct RequestKey {
    drag: DragToken,
    generation: u64,
    release: bool,
}

pub struct MoveRequest<'a> {
    key: Option<RequestKey>,
    snapshot: &'a dyn PageSnapshot,
    anchor: Endpoint,
    first: Endpoint,
    last: Endpoint,
    forward: bool,
    next_page: u32,
    assembly: Assembly,
}

impl MoveRequest<'_> {
    /// Visits at most PAGES_PER_STEP pages and yields early after a batch of
    /// text input. Pending work can be dropped without publishing any ranges.
    /// Returns the result once. After completion further calls return None.
    pub fn step(&mut self) -> Option<ResolvedMove> {
        self.key.as_ref()?;
        let mut bytes = 0;
        for _ in 0..PAGES_PER_STEP {
            let page = self.next_page;
            let clip = PageClip {
                page,
                start: (page == self.first.page).then_some(self.first),
                end: (page == self.last.page).then_some(self.last),
            };
            match self.assembly.visit(self.snapshot.slice(clip), clip, self.anchor, self.forward) {
                Ok(scanned) => bytes += scanned,
                Err(error) => return Some(self.complete(Err(error))),
            }
            if page == self.last.page {
                let assembly = std::mem::take(&mut self.assembly);
                let side = if self.forward { Handle::End } else { Handle::Start };
                return Some(self.complete(Ok(assembly.finish(side))));
            }
            self.next_page += 1;
            if bytes >= MAX_PAGE_BYTES {
                break;
            }
        }
        None
    }

    /// Drives the same bounded steps synchronously. Call on an unfinished request.
    pub fn resolve(mut self) -> ResolvedMove {
        assert!(self.key.is_some(), "selection request already completed");
        loop {
            if let Some(resolved) = self.step() {
                return resolved;
            }
        }
    }

    fn complete(&mut self, result: Result<Selection, SelectionError>) -> ResolvedMove {
        self.assembly = Assembly::default();
        ResolvedMove { key: self.key.take().expect("unfinished selection request"), result }
    }
}

#[derive(Debug)]
pub struct ResolvedMove {
    key: RequestKey,
    result: Result<Selection, SelectionError>,
}

struct Drag {
    generation: u64,
    anchor: Endpoint,
    pending: Option<u64>,
    releasing: bool,
}

/// Owns one document session. Resolution runs outside the mutable engine borrow,
/// so a provider may reenter the reader. Commit checks ownership again afterward.
pub struct SelectionEngine {
    session: Session,
    generation: u64,
    drag: Option<Drag>,
    selection: Option<Selection>,
}

impl Default for SelectionEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl SelectionEngine {
    pub fn new() -> Self {
        Self { session: Session(Arc::new(())), generation: 0, drag: None, selection: None }
    }

    pub fn session(&self) -> &Session {
        &self.session
    }

    pub fn selection(&self) -> Option<&Selection> {
        self.selection.as_ref()
    }

    fn next_generation(&mut self) -> u64 {
        self.generation = self.generation.checked_add(1).expect("selection generation exhausted");
        self.generation
    }

    pub fn begin_drag(&mut self, anchor: Endpoint) -> DragToken {
        let generation = self.next_generation();
        self.drag = Some(Drag { generation, anchor, pending: None, releasing: false });
        DragToken { session: self.session.clone(), generation }
    }

    /// Copy is available once the active drag releases or is canceled.
    pub fn copy_text(&self) -> Option<&str> {
        if self.drag.is_some() {
            return None;
        }
        self.selection().map(Selection::copy_text)
    }

    pub fn request_move<'a>(
        &mut self, drag: &DragToken, tip: Endpoint, snapshot: &'a dyn PageSnapshot,
    ) -> Result<MoveRequest<'a>, SelectionError> {
        self.request(drag, tip, snapshot, false)
    }

    pub fn request_release<'a>(
        &mut self, drag: &DragToken, tip: Endpoint, snapshot: &'a dyn PageSnapshot,
    ) -> Result<MoveRequest<'a>, SelectionError> {
        self.request(drag, tip, snapshot, true)
    }

    fn request<'a>(
        &mut self, token: &DragToken, tip: Endpoint, snapshot: &'a dyn PageSnapshot, release: bool,
    ) -> Result<MoveRequest<'a>, SelectionError> {
        if snapshot.session() != &self.session {
            return Err(SelectionError::WrongSession);
        }
        let drag = self.drag.as_ref().filter(|drag| {
            token.session == self.session && token.generation == drag.generation && !drag.releasing
        }).ok_or(SelectionError::Stale)?;
        let anchor = drag.anchor;
        let generation = self.next_generation();
        let drag = self.drag.as_mut().expect("validated drag");
        drag.pending = Some(generation);
        drag.releasing = release;
        let forward = (anchor.page, anchor.order) <= (tip.page, tip.order);
        let (first, last) = if forward { (anchor, tip) } else { (tip, anchor) };
        Ok(MoveRequest {
            key: Some(RequestKey { drag: token.clone(), generation, release }),
            snapshot, anchor, first, last, forward, next_page: first.page, assembly: Assembly::default(),
        })
    }

    pub fn is_pending(&self, request: &MoveRequest<'_>) -> bool {
        request.key.as_ref().is_some_and(|key| self.owns(key))
    }

    fn owns(&self, key: &RequestKey) -> bool {
        key.drag.session == self.session && self.drag.as_ref().is_some_and(|drag| {
            drag.generation == key.drag.generation && drag.pending == Some(key.generation)
        })
    }

    pub fn commit(&mut self, resolved: ResolvedMove) -> Result<&Selection, SelectionError> {
        if !self.owns(&resolved.key) {
            return Err(SelectionError::Stale);
        }
        if resolved.key.release {
            self.drag = None;
        } else {
            self.drag.as_mut().expect("validated drag").pending = None;
        }
        Ok(self.selection.insert(resolved.result?))
    }

    pub fn cancel_drag(&mut self, token: &DragToken) -> bool {
        if token.session != self.session ||
            !self.drag.as_ref().is_some_and(|drag| drag.generation == token.generation)
        {
            return false;
        }
        self.drag = None;
        true
    }

    pub fn clear(&mut self) {
        self.drag = None;
        self.selection = None;
    }
}

#[derive(Default)]
struct CopyText {
    text: String,
    units: usize,
    confirmed_bytes: usize,
    previous_end: Option<u64>,
}

impl CopyText {
    fn append(&mut self, page: u32, text: &str, units: usize, start: Option<u64>, measured: bool)
        -> Result<Range<usize>, SelectionError>
    {
        if let (Some(previous), Some(start)) = (self.previous_end, start) {
            if previous != start {
                return Err(SelectionError::SourceMismatch(page));
            }
        }
        let separate = measured && !self.text.is_empty() && (start.is_none() || self.previous_end.is_none());
        let total = self.units.saturating_add(units + usize::from(separate));
        if measured && total > MAX_CHARACTERS {
            return Err(SelectionError::CharacterLimit);
        }
        let end = start.map(|start| {
            start.checked_add(units as u64).ok_or(SelectionError::SourceMismatch(page))
        }).transpose()?;
        if separate {
            self.text.push('\n');
        }
        let begin = self.text.len();
        if total <= MAX_CHARACTERS {
            self.text.push_str(text);
        }
        self.units = total;
        self.previous_end = end;
        if measured {
            self.confirmed_bytes = self.text.len();
        }
        Ok(begin..self.text.len())
    }
}

#[derive(Default)]
struct Assembly {
    copy: CopyText,
    ranges: Vec<PageRange>,
    box_count: usize,
}

impl Assembly {
    fn visit(&mut self, slice: PageSlice<'_>, clip: PageClip, anchor: Endpoint, forward: bool)
        -> Result<usize, SelectionError>
    {
        let page = clip.page;
        let (value, offsets, source_start, boxes, fragment_local, bytes) = match slice {
            PageSlice::Unavailable | PageSlice::Page { complete: false, .. } => {
                return Err(SelectionError::Unresolved(page));
            }
            PageSlice::CompleteImage if page != anchor.page => return Ok(0),
            PageSlice::CompleteImage => return Err(SelectionError::Unresolved(page)),
            PageSlice::Page { text, selection: None, source_start, .. } => {
                if page == anchor.page {
                    return Err(SelectionError::Unresolved(page));
                }
                check_page_bytes(text)?;
                let units = blank_units(text).ok_or(SelectionError::Unresolved(page))?;
                if self.copy.previous_end.is_some() && source_start.is_some() {
                    self.copy.append(page, text, units, source_start, false)?;
                }
                return Ok(text.len());
            }
            PageSlice::Page { text, selection: Some(span), source_start, .. } => {
                check_page_bytes(text)?;
                let bytes = utf16_slice(text, &span.utf16).ok_or(SelectionError::InvalidSpan(page))?;
                let fixed_edge = if forward { span.utf16.start } else { span.utf16.end };
                // Moving edges may be snapped by upstream grapheme or geometry mapping.
                if (clip.start.is_none() && bytes.start != 0)
                    || (clip.end.is_none() && bytes.end != text.len())
                    || (page == anchor.page && anchor.offset.is_some_and(|offset| offset != fixed_edge))
                {
                    return Err(SelectionError::InvalidSpan(page));
                }
                let start = source_start.map(|start| {
                    start.checked_add(u64::from(span.utf16.start)).ok_or(SelectionError::SourceMismatch(page))
                }).transpose()?;
                let scanned = bytes.end;
                (&text[bytes], span.utf16, start, span.boxes, false, scanned)
            }
            PageSlice::ExactFragment { text, boxes } => {
                check_page_bytes(text)?;
                let units = text.chars().map(|scalar| scalar.len_utf16() as u32).sum();
                (text, 0..units, None, boxes, true, text.len())
            }
        };

        if value.is_empty() {
            return Err(SelectionError::InvalidSpan(page));
        }
        if boxes.is_empty() {
            return Err(SelectionError::InvalidGeometry(page));
        }
        self.box_count = self.box_count.checked_add(boxes.len()).filter(|&count| count <= MAX_BOXES)
            .ok_or(SelectionError::BoxLimit)?;
        if boxes.iter().any(|&[left, top, right, bottom]| {
            !(0.0 <= left && left < right && right <= 1.0 &&
              0.0 <= top && top < bottom && bottom <= 1.0)
        }) {
            return Err(SelectionError::InvalidGeometry(page));
        }
        let units = (offsets.end - offsets.start) as usize;
        let copy_bytes = self.copy.append(page, value, units, source_start, true)?;
        self.ranges.push(PageRange { page, utf16: offsets, fragment_local, source_start, boxes: boxes.to_vec(), copy_bytes });
        Ok(bytes)
    }

    fn finish(mut self, moving_side: Handle) -> Selection {
        self.copy.text.truncate(self.copy.confirmed_bytes);
        Selection { text: self.copy.text, ranges: self.ranges, moving_side }
    }
}

fn check_page_bytes(text: &str) -> Result<(), SelectionError> {
    if text.len() > MAX_PAGE_BYTES {
        return Err(SelectionError::ScanLimit);
    }
    Ok(())
}

fn utf16_slice(text: &str, range: &Range<u32>) -> Option<Range<usize>> {
    if range.start >= range.end {
        return None;
    }
    let mut from = None;
    let mut units = 0;
    for (byte, scalar) in text.char_indices() {
        if units == range.end {
            return Some(from?..byte);
        }
        if units == range.start {
            from = Some(byte);
        }
        units += scalar.len_utf16() as u32;
    }
    (units == range.end).then_some(())?;
    Some(from?..text.len())
}

fn blank_units(text: &str) -> Option<usize> {
    // Kotlin/JVM Char.isWhitespace unions Java's isWhitespace and isSpaceChar.
    // Every scalar in that set occupies exactly one UTF-16 unit.
    let mut units = 0;
    for scalar in text.chars() {
        if !matches!(scalar, '\u{0009}'..='\u{000d}' | '\u{001c}'..='\u{0020}' |
            '\u{00a0}' | '\u{1680}' | '\u{2000}'..='\u{200a}' |
            '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}')
        {
            return None;
        }
        units += 1;
    }
    Some(units)
}
