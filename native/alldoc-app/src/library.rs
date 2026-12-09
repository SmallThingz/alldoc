use crate::platform_contract::ContentUri;
use native_ui::{
    IRect,
    units::{Density, Dp, FontScaleFactory, Sp},
    dsl::{ActionId, ButtonLabelLayout, Content, FixedRow, Node, TextField, TextFieldChange, TextFieldDeclaration},
    layout::LayoutDirection,
};
#[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
use native_ui::dsl::{CheckboxChip, CheckboxChange};
use nucleo_matcher::{
    Config, Matcher, Utf32Str,
    pattern::{CaseMatching, Normalization, Pattern},
};
use smallthingz_native_ui::common_action::CommonAction;
use std::{
    cell::{Cell, Ref, RefCell},
    cmp::Ordering,
    collections::{BTreeMap, BTreeSet},
};

#[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
#[path = "library/indexed_pages.rs"]
mod indexed_pages;
#[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
pub use indexed_pages::IndexedRow;
#[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
pub(crate) use indexed_pages::{IndexedPages, Page, PageLabel, PageQuery};

#[repr(u8)]
#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub enum Category {
    Documents,
    Presentations,
    Spreadsheets,
    Books,
}

impl Category {
    const ALL: [Self; 4] = [Self::Documents, Self::Presentations, Self::Spreadsheets, Self::Books];
    const fn title(self) -> &'static str {
        match self {
            Self::Documents => "Documents",
            Self::Presentations => "Presentations",
            Self::Spreadsheets => "Spreadsheets",
            Self::Books => "Books",
        }
    }
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    const fn filter_name(self) -> &'static str {
        match self {
            Self::Documents => "Library: Documents",
            Self::Presentations => "Library: Presentations",
            Self::Spreadsheets => "Library: Spreadsheets",
            Self::Books => "Library: Books",
        }
    }
    const fn bit(self) -> u8 { 1 << self as u8 }
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum Sort {
    Type,
    NameAsc,
    NameDesc,
    #[default]
    ModifiedDesc,
}

impl Sort {
    const ALL: [Self; 4] = [Self::Type, Self::NameAsc, Self::NameDesc, Self::ModifiedDesc];
    const fn title(self) -> &'static str {
        match self {
            Self::Type => "Type",
            Self::NameAsc => "Name A–Z",
            Self::NameDesc => "Name Z–A",
            Self::ModifiedDesc => "Recently modified",
        }
    }
}

#[derive(Debug, Default)]
pub struct Query {
    text: String,
    sort: Sort,
}

#[derive(Debug)]
pub struct Location {
    pub uri: String,
    pub title: String,
    pub mime_hint: Option<String>,
    /// Unknown modification dates are zero.
    pub modified_ms: u64,
    pub revision: u64,
    /// Format-scope eligibility of this location, independent of the hidden-type preference.
    pub eligible: bool,
}

#[derive(Debug)]
pub struct IndexedDocument {
    pub id: u64,
    /// None for a candidate that has not been verified.
    pub hash: Option<String>,
    pub category: Category,
    pub canonical_uri: String,
    pub locations: Vec<Location>,
}

#[derive(Debug)]
pub struct FolderEdge {
    pub parent: String,
    pub child: String,
    /// The label belongs to this edge, not to a common child URI.
    pub label: Option<String>,
}

#[derive(Debug)]
pub struct FolderSnapshot {
    pub generation: u64,
    pub root_folder: String,
    pub previous_complete: bool,
    pub links: Vec<FolderEdge>,
    /// Complete scan's observed parent URIs for each file URI.
    pub parents_by_location: BTreeMap<String, Vec<String>>,
}

#[derive(Debug)]
pub struct Root {
    pub uri: String,
    pub title: String,
    pub accessible: bool,
    /// Live membership; an old complete scan must never resurrect pruned locations.
    pub members: BTreeSet<String>,
    pub hierarchy: Option<FolderSnapshot>,
}

#[derive(Debug, Default)]
pub struct Catalog {
    pub generation: u64,
    /// Hydrated catalog records (one per stable ID, verified aliases already merged).
    pub documents: Vec<IndexedDocument>,
    pub roots: Vec<Root>,
}

#[derive(Clone, Copy)]
struct DocumentRow<'a> {
    doc: &'a IndexedDocument,
    representative: &'a Location,
    source: &'a Location,
}

// Three dense indices keep the cached projection small even with a large catalog.
#[derive(Clone, Copy, Debug)]
struct DocumentHit {
    document: u32,
    representative: u32,
    source: u32,
}

#[derive(Clone, Copy)]
struct Scope<'a> {
    root: &'a Root,
    folder: Option<&'a str>,
}

impl Scope<'_> {
    fn contains(self, uri: &str) -> bool {
        self.root.members.contains(uri) && self.folder.is_none_or(|folder| {
            self.root.hierarchy.as_ref()
                .and_then(|snapshot| snapshot.parents_by_location.get(uri))
                .is_some_and(|parents| parents.iter().any(|parent| parent == folder))
        })
    }
}

fn nocase(a: &str, b: &str) -> Ordering {
    a.bytes().map(|byte| byte.to_ascii_lowercase())
        .cmp(b.bytes().map(|byte| byte.to_ascii_lowercase()))
}

impl Catalog {
    /// Attach a verified digest to the exact candidate that was probed. The
    /// caller must check the scan/grant token and verify the bytes before calling.
    /// A merge preserves the previously verified document ID and representative.
    pub fn resolve_candidate(&mut self, candidate: &OpenLocation, hash: &str) -> Option<u64> {
        if hash.len() != 64 || !hash.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) ||
            candidate.expected_hash.is_some() || candidate.catalog_generation > self.generation {
            return None;
        }
        let position = self.documents.iter().position(|doc|
            doc.id == candidate.id && doc.hash.is_none() && doc.locations.len() == 1 &&
            doc.locations[0].uri == candidate.uri && doc.locations[0].revision == candidate.revision &&
            doc.locations[0].eligible)?;
        let generation = self.generation.checked_add(1)?;
        let id = if let Some(existing) = self.documents.iter().position(|doc| doc.hash.as_deref() == Some(hash)) {
            let mut source = self.documents.swap_remove(position);
            let existing = if existing == self.documents.len() { position } else { existing };
            let target = &mut self.documents[existing];
            target.locations.append(&mut source.locations);
            target.id
        } else {
            let doc = &mut self.documents[position];
            doc.hash = Some(hash.into());
            doc.id
        };
        self.generation = generation;
        Some(id)
    }

    fn row(&self, hit: DocumentHit) -> DocumentRow<'_> {
        let doc = &self.documents[hit.document as usize];
        DocumentRow {
            doc,
            representative: &doc.locations[hit.representative as usize],
            source: &doc.locations[hit.source as usize],
        }
    }

    fn hits(&self, scope: Option<Scope<'_>>, query: &Query, hidden: u8) -> Vec<DocumentHit> {
        let text = search_term(&query.text);
        let mut fuzzy = (!text.is_empty()).then(|| (
            Pattern::parse(text, CaseMatching::Ignore, Normalization::Smart),
            Matcher::new(Config::DEFAULT),
            Vec::new(),
        ));
        let mut hits = Vec::new();
        for (document, doc) in self.documents.iter().enumerate() {
            if hidden & doc.category.bit() != 0 { continue; }
            let locations = || doc.locations.iter().enumerate().filter(|(_, loc)|
                loc.eligible && scope.is_none_or(|scope| scope.contains(&loc.uri)));
            let first = || locations().min_by(|(_, a), (_, b)| a.uri.cmp(&b.uri));
            let representative = if scope.is_none() {
                locations().find(|(_, loc)| loc.uri == doc.canonical_uri).or_else(first)
            } else {
                first()
            };
            let Some((representative, loc)) = representative else { continue; };
            let source = if let Some((pattern, matcher, chars)) = fuzzy.as_mut() {
                let mut matches = |loc: &Location| {
                    pattern.score(Utf32Str::new(&loc.title, chars), matcher).is_some()
                };
                if matches(loc) { representative } else {
                    let Some((alias, _)) = locations()
                        .filter(|(index, loc)| *index != representative && matches(loc))
                        .min_by(|(_, a), (_, b)| a.uri.cmp(&b.uri))
                    else { continue; };
                    alias
                }
            } else { representative };
            // The legacy catalog admits at most one million entries.
            hits.push(DocumentHit { document: document as u32, representative: representative as u32, source: source as u32 });
        }
        hits.sort_unstable_by(|&a, &b| {
            let (a, b) = (self.row(a), self.row(b));
            let id = || a.doc.id.cmp(&b.doc.id);
            let name = || nocase(&a.representative.title, &b.representative.title).then_with(id);
            match query.sort {
                Sort::Type => a.doc.category.cmp(&b.doc.category).then_with(name),
                Sort::NameAsc => name(),
                Sort::NameDesc => name().reverse(),
                Sort::ModifiedDesc => a.representative.modified_ms.cmp(&b.representative.modified_ms)
                    .then_with(id).reverse(),
            }
        });
        hits
    }

    fn root(&self, uri: &str) -> Option<&Root> {
        self.roots.iter().find(|root| root.accessible && root.uri == uri)
    }

    fn location_counts(&self) -> Vec<(&Root, usize)> {
        let mut result: Vec<_> = self.roots.iter().filter(|root| root.accessible).filter_map(|root| {
            let count = self.documents.iter().filter(|doc|
                doc.locations.iter().any(|loc| loc.eligible && root.members.contains(&loc.uri))).count();
            (count != 0).then_some((root, count))
        }).collect();
        result.sort_unstable_by(|(a, _), (b, _)| a.uri.cmp(&b.uri));
        result
    }

    fn occupied<'a>(&'a self, root: &'a Root, snapshot: &'a FolderSnapshot) -> BTreeSet<&'a str> {
        let mut incoming = BTreeMap::<&str, Vec<&str>>::new();
        for edge in &snapshot.links {
            incoming.entry(&edge.child).or_default().push(&edge.parent);
        }
        let mut occupied = BTreeSet::new();
        let mut stack = Vec::new();
        for loc in self.documents.iter().flat_map(|doc| &doc.locations) {
            if !loc.eligible || !root.members.contains(&loc.uri) { continue; }
            if let Some(parents) = snapshot.parents_by_location.get(&loc.uri) {
                for parent in parents {
                    if occupied.insert(parent.as_str()) { stack.push(parent.as_str()); }
                }
            }
        }
        // Walk actual reverse edges from live files. Cycles and shared descendants terminate.
        while let Some(child) = stack.pop() {
            for &parent in incoming.get(child).into_iter().flatten() {
                if occupied.insert(parent) { stack.push(parent); }
            }
        }
        occupied
    }

    fn children<'a>(&'a self, scope: Scope<'a>) -> Vec<&'a FolderEdge> {
        let (Some(snapshot), Some(current)) = (&scope.root.hierarchy, scope.folder) else {
            return Vec::new();
        };
        let occupied = self.occupied(scope.root, snapshot);
        let mut children: Vec<_> = snapshot.links.iter().filter(|edge|
            edge.parent == current && occupied.contains(edge.child.as_str())).collect();
        children.sort_unstable_by(|a, b|
            nocase(a.label.as_deref().unwrap_or_default(), b.label.as_deref().unwrap_or_default())
                .then_with(|| a.child.cmp(&b.child)));
        children.dedup_by(|a, b| a.child == b.child);
        children
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct OpenLocation {
    pub id: u64,
    pub catalog_generation: u64,
    pub revision: u64,
    pub expected_hash: Option<String>,
    pub uri: String,
    pub mime_hint: Option<String>,
}

/// Already admitted by the recents/history owner (format, visibility and availability).
#[derive(Debug)]
pub struct RecentRow {
    pub hash: String,
    pub title: String,
    pub opened_ms: u64,
    pub revision: u64,
    pub detail: Option<String>,
    pub dismiss_pending: bool,
}

#[derive(Debug)]
pub struct CurrentReading {
    pub hash: Option<String>,
    pub title: String,
    pub detail: Option<String>,
    pub available: bool,
    pub recent_visible: bool,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum Tab {
    #[default]
    Recents,
    Library,
    Folders,
}

impl Tab {
    const ALL: [Self; 3] = [Self::Recents, Self::Library, Self::Folders];
    const fn title(self) -> &'static str {
        match self { Self::Recents => "Recents", Self::Library => "Library", Self::Folders => "Folders" }
    }
}

/// Receipt from the history owner after it actually commits a dismissal.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RecentUndo {
    pub hash: String,
    pub revision: u64,
    pub title: String,
    pub previous_revision: u64,
}

#[derive(Debug, Default)]
pub enum Load {
    #[default]
    Loading,
    Ready,
    Failed(String),
    Unavailable,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Refresh {
    Recents,
    Library,
    Locations,
    Folder { root: String, folder: Option<String>, generation: Option<u64>, visit: u32 },
}

impl Refresh {
    const fn slot(&self) -> usize {
        match self { Self::Recents => 0, Self::Library => 1, Self::Locations => 2, Self::Folder { .. } => 3 }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RefreshRequest {
    pub target: Refresh,
    id: u64,
}

const MAX_RECENTS: usize = 50;

/// Exact provider identifier, redacted in diagnostics; not content identity or authority.
#[derive(Clone, Eq, PartialEq)]
pub struct RecentTarget(ContentUri);

impl RecentTarget {
    pub(crate) fn uri(&self) -> &ContentUri { &self.0 }
}

impl std::fmt::Debug for RecentTarget {
    fn fmt(&self, out: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        out.write_str("RecentTarget(..)")
    }
}

#[derive(Debug)]
struct SessionRow {
    target: RecentTarget,
    revision: u64,
    number: u64,
    label: String,
}

#[derive(Debug, Default)]
struct SessionRecents {
    rows: Vec<SessionRow>,
    serial: u64,
}

impl SessionRecents {
    #[cfg(any(test, all(target_os = "android", feature = "external-document-picker")))]
    fn record(&mut self, uri: ContentUri, display_name: Option<String>, unnamed: &'static str) {
        let Some(revision) = self.serial.checked_add(1) else { return; };
        self.serial = revision;
        let mut label = display_name.unwrap_or_default();
        // Provider display names are labels only; never expose the opaque URI.
        label.retain(|ch| !ch.is_control() && !matches!(ch, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'));
        let name = label.trim();
        let title = if name.is_empty() || name.contains("content://") { unnamed.into() } else if let Some((end, _)) = name.char_indices().nth(160) {
            format!("{}…", &name[..end])
        } else { name.into() };
        let number = if let Some(old) = self.rows.iter().position(|row| row.target.uri() == &uri) {
            self.rows.remove(old).number
        } else {
            self.rows.truncate(MAX_RECENTS - 1);
            revision
        };
        self.rows.insert(0, SessionRow { target: RecentTarget(uri), revision, number, label: title });
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum HomeAction {
    SelectTab(Tab),
    OpenPicker,
    RequestAccess,
    Settings,
    OpenDrafts,
    OpenOfficeGuideExample,
    CancelResume,
    ResumeCurrent,
    OpenRecent(String),
    RepickRecent(u64),
    DismissRecent { hash: String, revision: u64 },
    UndoRecent(RecentUndo),
    OpenDocument(OpenLocation),
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    OpenIndexed(IndexedRow),
    EnterRoot(String),
    EnterChild { root: String, generation: u64, parent: String, child: String },
    FolderUp,
    EditSearch,
    CloseSearch,
    /// Clear the query from a settled empty result, without opening or focusing the editor.
    ClearResultSearch,
    SetQuery(String),
    SetSort(Sort),
    ToggleCategory(Category),
    ShowAllTypes,
    ShowFilters,
    ShowSort,
    Page(usize),
    Retry(Refresh),
}

impl HomeAction {
    fn uses_type_controls(&self) -> bool {
        matches!(self, Self::ShowFilters | Self::ShowSort | Self::SetSort(_) |
            Self::ToggleCategory(_) | Self::ShowAllTypes)
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum FilterStatus { Loading, Ready, Unavailable }

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum HomeEffect {
    OpenPicker,
    RequestAccess,
    Settings,
    OpenDrafts,
    OpenOfficeGuideExample,
    CancelResume,
    ResumeCurrent,
    OpenRecent(String),
    RepickRecent(RecentTarget),
    DismissRecent { hash: String, revision: u64 },
    UndoRecent(RecentUndo),
    OpenDocument(OpenLocation),
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    OpenIndexed(IndexedRow),
    Refresh(RefreshRequest),
    StoreHiddenTypes(u8),
    EditSearch { tab: Tab, editor: ActionId, value: String },
    ClearResultField(ActionId),
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    DismissSearchKeyboard(ActionId),
}

#[derive(Debug, Default)]
struct Trail {
    root: String,
    visited: Vec<String>,
}

#[derive(Debug, Clone, Copy)]
enum ResultCursor {
    Item(usize),
    Page(usize), // Explicit page request, pending a nonempty layout.
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum LibraryMenu { Filter, Sort }

#[derive(Debug)]
struct OpenMenu {
    kind: LibraryMenu,
    #[cfg(any(target_os = "android", test))]
    back_owner: Option<std::num::NonZeroU32>,
}

/// A retained EditText may outlive its editing visit. Only a visit owns Back.
#[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
#[derive(Default)]
pub(crate) struct SearchEditing {
    pub(crate) active: bool,
    pub(crate) back: Option<std::num::NonZeroU32>,
}

#[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
impl SearchEditing {
    // Escape and refocus may coalesce. The new visit must not inherit the old Back.
    pub(crate) fn observe(&mut self, active: bool, escaped: bool) -> bool {
        if escaped { self.set(false); }
        self.set(active) || escaped
    }

    /// A menu can also cancel a not-yet-focused editor. System Back can only
    /// end the editing visit whose callback was installed on the displayed frame.
    pub(crate) fn begin_dismissal(&mut self, back: Option<std::num::NonZeroU32>) -> bool {
        if back.is_some() && self.back != back { return false; }
        self.set(false);
        true
    }

    pub(crate) fn set(&mut self, active: bool) -> bool {
        if self.active == active { return false; }
        self.active = active;
        self.back = if active { crate::platform_contract::new_back_owner() } else { None };
        true
    }
}

#[derive(Debug)]
pub struct Home {
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    pub(crate) indexed: Option<IndexedPages>,
    filter_status: FilterStatus,
    tab: Tab,
    library: Query,
    folder: Query,
    hidden: u8,
    trail: Option<Trail>,
    folder_visit: u32,
    page: [Cell<ResultCursor>; 3],
    browse_page: [Option<ResultCursor>; 3],
    open_menu: Option<OpenMenu>,
    catalog: Catalog,
    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    display_names: Vec<(u64, String)>, // presentation only; never sort/search/source authority
    snapshot_generation: Option<u64>,
    refresh_serial: u64,
    pending_refresh: [Option<u64>; 4],
    library_load: Load,
    folders_load: Load,
    recents_load: Load,
    scoped_load: Option<(Refresh, Load)>,
    recents: Vec<RecentRow>,
    session_recents: Option<SessionRecents>,
    picker_available: bool,
    current_recent: Option<usize>, // validated against both current and the retained sorted history
    recent_undo: Option<RecentUndo>,
    current: Option<CurrentReading>,
    resume_pending: bool,
    access: bool,
    has_drafts: bool,
    revision: u64,
    next_action: Cell<u32>,
    last_scene: Cell<u32>,
    editor: ActionId,
    hits: [RefCell<Option<Vec<DocumentHit>>>; 2],
    fonts: RefCell<FontScaleFactory>,
}

impl Default for Home {
    fn default() -> Self {
        Self {
            #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
            indexed: None,
            filter_status: FilterStatus::Ready, tab: Tab::Recents, library: Query::default(), folder: Query::default(),
            hidden: 0, trail: None, folder_visit: 0, page: [const { Cell::new(ResultCursor::Item(0)) }; 3], browse_page: [None; 3], open_menu: None,
            catalog: Catalog::default(), snapshot_generation: None, refresh_serial: 0, pending_refresh: [None; 4],
            #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
            display_names: Vec::new(),
            library_load: Load::Loading, folders_load: Load::Loading,
            recents_load: Load::Loading, scoped_load: None, recents: Vec::new(), current_recent: None,
            session_recents: None, picker_available: true,
            recent_undo: None, current: None,
            resume_pending: false, access: false, has_drafts: false, revision: 0,
            next_action: Cell::new(0x4000_0000), last_scene: Cell::new(0), editor: ActionId(0x3fff_ffff),
            hits: [RefCell::new(None), RefCell::new(None)], fonts: RefCell::default(),
        }
    }
}

fn home_density(density: f32) -> f32 {
    if density.is_finite() && density > 0.0 { density.min(8.0) } else { 1.0 }
}

// Leave the touch minimum and 24dp of non-text space intact. The remaining
// budget follows Home's 16sp title / 24sp leading, not a measured Button label.
fn home_row(height: u32, density: f32, font: f32, filters: bool, fonts: &mut FontScaleFactory) -> i32 {
    let density = Density::new(home_density(density));
    let cap = (height.min(i32::MAX as u32) / if filters { 6 } else { 7 }).max(1) as i32;
    let base = density.round_dp_to_px(Dp::new(48.0)).max(1);
    if cap <= base || font <= 1.0 || !font.is_finite() { return cap.min(base); }
    let scale = fonts.for_scale(font);
    let title = scale.sp_to_px(Sp::new(16.0), density);
    let line = scale.line_height_px(Sp::new(24.0), title, density);
    ((density.dp_to_px(Dp::new(24.0)) + line).round() as i32).clamp(base, cap)
}

// row is the positive physical Home row height. A pager costs a row only
// when not all items fit on this page, including the bounded-item limit.
fn home_result_stride(content_end: i32, used: i32, row: i32, count: usize) -> usize {
    let slots = (content_end.saturating_sub(used).max(0) / row) as usize;
    if count <= slots.min(48) { count } else { slots.saturating_sub(1).min(48) }
}

// The stock Kotlin catalog trims Java whitespace and space characters.
// Rust also trims NEXT LINE, and leaves the four information separators intact.
fn search_term(text: &str) -> &str {
    text.trim_matches(|ch: char| (ch.is_whitespace() && ch != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&ch))
}

const QUERY_UNITS: usize = 128;
// A BMP scalar needs at most 3 UTF-8 bytes/unit; a supplementary scalar needs 2.
const QUERY_BYTES: usize = QUERY_UNITS * 3;

fn query_text<'a>(raw: &'a str, joined: &'a mut [u8; QUERY_BYTES]) -> &'a str {
    let (mut left, mut len, mut stripped) = (QUERY_UNITS, 0, false);
    for ch in raw.chars() {
        if matches!(ch, '\r' | '\n') {
            if !stripped {
                joined[..len].copy_from_slice(&raw.as_bytes()[..len]);
                stripped = true;
            }
            continue;
        }
        let Some(next) = left.checked_sub(ch.len_utf16()) else { break };
        if stripped { ch.encode_utf8(&mut joined[len..]); }
        len += ch.len_utf8();
        left = next;
        if left == 0 { break; }
    }
    if stripped {
        std::str::from_utf8(&joined[..len]).expect("joined complete UTF-8 scalars")
    } else {
        &raw[..len]
    }
}

impl Home {
    fn changed(&mut self) { self.revision = self.revision.wrapping_add(1); }
    fn action_id(&self) -> ActionId {
        let next = self.next_action.get();
        assert!(next < 0x8000_0000, "Home action identifier space exhausted");
        self.next_action.set(next + 1);
        ActionId(next)
    }
    fn rebind_editor(&mut self) { self.editor = self.action_id(); }

    pub(crate) fn session(picker_available: bool) -> Self {
        Self {
            session_recents: Some(SessionRecents::default()),
            picker_available,
            recents_load: Load::Ready,
            library_load: Load::Unavailable,
            folders_load: Load::Unavailable,
            ..Self::default()
        }
    }

    // Local CLI batches lend only an already-decoded next document, not picker
    // authority. Change availability after leaving Home; normal action epochs
    // still decide whether the current Home command can consume it.
    #[cfg(feature = "terminal")]
    pub(crate) fn set_local_open_available(&mut self, available: bool) {
        self.picker_available = available;
    }

    /// Called only for a completed external reader, not for a picked or opened descriptor.
    #[cfg(any(test, all(target_os = "android", feature = "external-document-picker")))]
    pub(crate) fn record_session_open(&mut self, uri: ContentUri, name: Option<String>, unnamed: &'static str) {
        if let Some(session) = &mut self.session_recents {
            session.record(uri, name, unnamed);
            self.page[Tab::Recents as usize].set(ResultCursor::Item(0));
            self.changed();
        }
    }

    pub(crate) fn clear_session_recents(&mut self) {
        if let Some(session) = &mut self.session_recents {
            session.rows.clear(); // Keep the row serial; never recycle an old action target.
            self.page[Tab::Recents as usize].set(ResultCursor::Item(0));
            self.changed();
        }
    }

    pub fn catalog(&self) -> &Catalog { &self.catalog }

    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    pub(crate) fn replace_labeled_catalog(&mut self, catalog: Catalog, names: Vec<(u64, String)>) -> bool {
        if !self.replace_catalog(catalog) { return false; }
        self.display_names = names;
        true
    }

    /// Publish a newer authoritative snapshot. Transport generation and the
    /// local row epoch differ when candidate verification happens in memory.
    pub fn replace_catalog(&mut self, mut catalog: Catalog) -> bool {
        let incoming = catalog.generation;
        if self.snapshot_generation.is_some_and(|generation| incoming <= generation) { return false; }
        let Some(epoch) = self.catalog.generation.checked_add(1) else { return false; };
        self.snapshot_generation = Some(incoming);
        catalog.generation = incoming.max(epoch);
        let had_scope = self.folder_refresh();
        self.catalog = catalog;
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        self.display_names.clear();
        self.hits.iter_mut().for_each(|hits| *hits.get_mut() = None);
        if let Some(trail) = &mut self.trail {
            if let Some(root) = self.catalog.root(&trail.root).filter(|root|
                self.catalog.documents.iter().any(|doc| doc.locations.iter().any(|loc|
                    loc.eligible && root.members.contains(&loc.uri)))) {
                match &root.hierarchy {
                    Some(snapshot) => {
                        let valid = trail.visited.first() == Some(&snapshot.root_folder) &&
                            trail.visited.windows(2).all(|pair| snapshot.links.iter().any(|edge|
                                edge.parent == pair[0] && edge.child == pair[1]));
                        if !valid { trail.visited = vec![snapshot.root_folder.clone()]; }
                        if trail.visited.len() > 1 {
                            let occupied = self.catalog.occupied(root, snapshot);
                            let keep = trail.visited[1..].iter().take_while(|uri|
                                occupied.contains(uri.as_str())).count();
                            trail.visited.truncate(keep + 1);
                        }
                    }
                    None => trail.visited.clear(),
                }
            } else {
                self.trail = None;
                self.folder.text.clear();
            }
        }
        if had_scope != self.folder_refresh() {
            self.scope_changed();
        }
        self.changed();
        true
    }

    pub fn resolve_candidate(&mut self, candidate: &OpenLocation, hash: &str) -> Option<u64> {
        let id = self.catalog.resolve_candidate(candidate, hash)?;
        self.hits.iter_mut().for_each(|hits| *hits.get_mut() = None);
        self.changed();
        Some(id)
    }

    pub fn replace_recents(&mut self, mut rows: Vec<RecentRow>, load: Load) {
        rows.sort_unstable_by(|a, b| b.opened_ms.cmp(&a.opened_ms).then_with(|| b.hash.cmp(&a.hash)));
        let mut seen = BTreeSet::new();
        self.recents = rows.into_iter()
            .filter(|row| !seen.contains(row.hash.as_str()) && seen.insert(row.hash.clone()))
            .take(MAX_RECENTS)
            .collect();
        self.index_current_recent();
        self.recents_load = load;
        self.pending_refresh[Refresh::Recents.slot()] = None;
        self.changed();
    }

    /// The history owner supplies a committed receipt, and clears it on expiry
    /// or supersession. This never mutates saved history or invents a receipt.
    pub fn set_recent_undo(&mut self, receipt: Option<RecentUndo>) {
        self.recent_undo = receipt;
        self.changed();
    }

    pub fn set_current(&mut self, current: Option<CurrentReading>, resume_pending: bool) {
        self.current = current;
        self.index_current_recent();
        self.resume_pending = resume_pending;
        self.changed();
    }

    pub fn set_access(&mut self, granted: bool) { self.access = granted; self.changed(); }
    pub fn set_has_drafts(&mut self, has_drafts: bool) { self.has_drafts = has_drafts; self.changed(); }

    // A current mounted Home watch reports availability, not an instruction to
    // open a draft. Repeated samples must retain the current scene/action epoch.
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    pub(crate) fn observe_drafts(&mut self, available: bool) -> bool {
        if self.has_drafts == available { return false; }
        self.set_has_drafts(available);
        true
    }
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    pub(crate) fn filter_status(&mut self, status: FilterStatus) {
        if self.filter_status != status {
            self.filter_status = status;
            self.open_menu = None;
            self.changed();
        }
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    pub(crate) fn hidden_types(&self) -> u8 { self.hidden }

    pub fn set_hidden_types(&mut self, mask: u8) {
        self.hidden = mask & 15;
        self.hits.iter_mut().for_each(|hits| *hits.get_mut() = None);
        for tab in [Tab::Library, Tab::Folders] {
            self.page[tab as usize].set(ResultCursor::Item(0));
            self.browse_page[tab as usize] = None;
        }
        self.changed();
    }

    /// Publish authoritative status not associated with a refresh request.
    pub fn set_load(&mut self, target: Refresh, load: Load) -> bool {
        let slot = target.slot();
        match target {
            Refresh::Recents => self.recents_load = load,
            Refresh::Library => self.library_load = load,
            Refresh::Locations => self.folders_load = load,
            scope @ Refresh::Folder { .. } if self.folder_refresh().as_ref() == Some(&scope) => {
                self.scoped_load = Some((scope, load));
            }
            Refresh::Folder { .. } => return false,
        }
        self.pending_refresh[slot] = None;
        self.changed();
        true
    }

    pub fn finish_refresh(&mut self, request: RefreshRequest, load: Load) -> bool {
        if self.pending_refresh[request.target.slot()] != Some(request.id) { return false; }
        self.set_load(request.target, load)
    }

    fn search_slot(&self) -> Option<usize> {
        match self.tab {
            Tab::Library => Some(0),
            Tab::Folders if self.scope().is_some() => Some(1),
            _ => None,
        }
    }

    // A field visit outlives same-section redraws, including after explicit Close
    // or a failed binding. Only a different scope (or returning to Home) offers it again.
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    pub(crate) fn entering_search(&self, previous: Option<&Scene>) -> Option<(Tab, ActionId, &str)> {
        let slot = self.search_slot()?;
        if previous.and_then(|s| s.search.as_ref()).is_some_and(|f| f.action == self.editor) {
            return None;
        }
        let query = if slot == 0 { &self.library } else { &self.folder };
        Some((self.tab, self.editor, &query.text))
    }

    fn visible_current(&self) -> Option<&CurrentReading> {
        self.current.as_ref().filter(|row| row.available && row.recent_visible)
    }

    fn index_current_recent(&mut self) {
        self.current_recent = self.visible_current().and_then(|current| {
            let hash = current.hash.as_deref()?;
            self.recents.iter().position(|row| row.hash == hash)
        });
    }

    fn scope(&self) -> Option<Scope<'_>> {
        let trail = self.trail.as_ref()?;
        Some(Scope { root: self.catalog.root(&trail.root)?, folder: trail.visited.last().map(String::as_str) })
    }

    pub fn folder_refresh(&self) -> Option<Refresh> {
        let scope = self.scope()?;
        Some(Refresh::Folder {
            root: scope.root.uri.clone(), folder: scope.folder.map(str::to_owned),
            generation: scope.root.hierarchy.as_ref().map(|snapshot| snapshot.generation),
            visit: self.folder_visit,
        })
    }

    fn scope_changed(&mut self) {
        if self.tab == Tab::Folders { self.open_menu = None; }
        self.folder_visit = self.folder_visit.checked_add(1).expect("folder visit identifier exhausted");
        self.scoped_load = None;
        self.pending_refresh[3] = None;
        *self.hits[1].get_mut() = None;
        self.page[Tab::Folders as usize].set(ResultCursor::Item(0));
        self.browse_page[Tab::Folders as usize] = None;
        self.rebind_editor();
    }

    fn folder_up(&mut self) -> bool {
        let Some(trail) = &mut self.trail else { return false; };
        if trail.visited.len() > 1 { trail.visited.pop(); } else {
            self.trail = None;
            self.folder.text.clear();
        }
        self.scope_changed();
        true
    }

    fn menu_is(&self, kind: LibraryMenu) -> bool {
        self.open_menu.as_ref().is_some_and(|menu| menu.kind == kind)
    }

    #[cfg(any(target_os = "android", test))]
    pub(crate) fn menu_back_owner(&self, scene: &Scene) -> Option<std::num::NonZeroU32> {
        if !self.owns(scene) { return None; }
        self.open_menu.as_ref()?.back_owner
    }

    #[cfg(any(target_os = "android", test))]
    pub(crate) fn dismiss_menu_if_current(&mut self, scene: &Scene, owner: std::num::NonZeroU32) -> bool {
        if self.menu_back_owner(scene) != Some(owner) { return false; }
        self.dismiss_menu();
        true
    }

    #[cfg(any(target_os = "android", test))]
    pub(crate) fn dismiss_menu(&mut self) {
        if self.open_menu.take().is_some() { self.changed(); }
    }

    /// Handles in-Home Back; the shell owns system Back and reader navigation.
    pub fn back(&mut self) -> bool {
        if self.open_menu.is_some() {
            self.open_menu = None;
        } else if self.tab != Tab::Folders || !self.folder_up() {
            return false;
        }
        self.changed();
        true
    }

    pub fn reduce(&mut self, action: HomeAction) -> Option<HomeEffect> {
        if self.filter_status != FilterStatus::Ready && action.uses_type_controls() { return None; }
        let index = self.tab as usize;
        let effect = match action {
            HomeAction::SelectTab(tab) => {
                if tab == self.tab {
                    self.page[index].set(ResultCursor::Item(0));
                    // Clearing a Library search must not undo an explicit return to the top.
                    if tab == Tab::Library { self.browse_page[index] = None; }
                } else {
                    self.tab = tab;
                    self.open_menu = None;
                    self.rebind_editor();
                }
                if self.resume_pending {
                    self.resume_pending = false;
                    Some(HomeEffect::CancelResume)
                } else { None }
            }
            HomeAction::OpenPicker if self.picker_available => Some(HomeEffect::OpenPicker),
            HomeAction::RequestAccess => Some(HomeEffect::RequestAccess),
            HomeAction::Settings => Some(HomeEffect::Settings),
            HomeAction::OpenDrafts if self.has_drafts => Some(HomeEffect::OpenDrafts),
            HomeAction::OpenOfficeGuideExample => Some(HomeEffect::OpenOfficeGuideExample),
            HomeAction::CancelResume if self.resume_pending => {
                self.resume_pending = false;
                Some(HomeEffect::CancelResume)
            }
            HomeAction::ResumeCurrent if self.tab == Tab::Recents && self.visible_current().is_some_and(|current|
                !self.recents.iter().any(|row| Some(&row.hash) == current.hash.as_ref() && row.dismiss_pending)) =>
                Some(HomeEffect::ResumeCurrent),
            HomeAction::OpenRecent(hash) if self.tab == Tab::Recents && self.recents.iter()
                .any(|row| row.hash == hash && !row.dismiss_pending) => Some(HomeEffect::OpenRecent(hash)),
            HomeAction::RepickRecent(revision) if self.tab == Tab::Recents && self.picker_available => {
                let row = self.session_recents.as_ref()?.rows.iter().find(|row| row.revision == revision)?;
                Some(HomeEffect::RepickRecent(row.target.clone()))
            }
            HomeAction::DismissRecent { hash, revision } if self.tab == Tab::Recents && self.recents.iter()
                .any(|row| row.hash == hash && row.revision == revision && !row.dismiss_pending) =>
                Some(HomeEffect::DismissRecent { hash, revision }),
            HomeAction::UndoRecent(receipt) if self.tab == Tab::Recents &&
                self.recent_undo.as_ref() == Some(&receipt) => {
                self.recent_undo = None;
                Some(HomeEffect::UndoRecent(receipt))
            }
            #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
            HomeAction::OpenIndexed(row) if self.tab == Tab::Library &&
                self.open_menu.is_none() && self.filter_status == FilterStatus::Ready => {
                let (shown, page) = self.indexed.as_ref()?.rows.as_ref()?;
                if !page.contains(row) { return None; }
                // Back from the reader returns to the row the user actually opened.
                self.page[Tab::Library as usize].set(ResultCursor::Item(shown.offset.checked_add(row.index)?));
                Some(HomeEffect::OpenIndexed(row))
            }
            HomeAction::OpenDocument(source) if self.filter_status != FilterStatus::Loading => {
                let scope = match self.tab {
                    Tab::Recents => return None,
                    Tab::Library => None,
                    Tab::Folders => Some(self.scope()?),
                };
                if source.catalog_generation != self.catalog.generation ||
                    !self.catalog.documents.iter().any(|doc| doc.id == source.id &&
                        doc.hash == source.expected_hash && self.hidden & doc.category.bit() == 0 &&
                        doc.locations.iter().any(|loc| loc.eligible && loc.revision == source.revision &&
                            loc.uri == source.uri && loc.mime_hint == source.mime_hint && scope.is_none_or(|scope| scope.contains(&loc.uri)))) {
                    return None;
                }
                Some(HomeEffect::OpenDocument(source))
            }
            HomeAction::EnterRoot(uri) if self.tab == Tab::Folders => {
                let root = self.catalog.root(&uri)?;
                let visited = root.hierarchy.as_ref().map(|s| vec![s.root_folder.clone()]).unwrap_or_default();
                self.trail = Some(Trail { root: uri, visited });
                self.scope_changed();
                None
            }
            HomeAction::EnterChild { root, generation, parent, child } if self.tab == Tab::Folders => {
                let scope = self.scope()?;
                if !search_term(&self.folder.text).is_empty() || scope.root.uri != root ||
                    scope.folder != Some(parent.as_str()) || scope.root.hierarchy.as_ref()?.generation != generation ||
                    !self.catalog.children(scope).iter().any(|edge| edge.child == child) { return None; }
                let trail = self.trail.as_mut()?;
                if let Some(index) = trail.visited.iter().position(|uri| uri == &child) {
                    trail.visited.truncate(index + 1);
                } else { trail.visited.push(child); }
                self.scope_changed();
                None
            }
            HomeAction::FolderUp if self.tab == Tab::Folders => {
                if !self.folder_up() { return None; }
                None
            }
            HomeAction::EditSearch => {
                let slot = self.search_slot()?;
                let query = if slot == 0 { &self.library } else { &self.folder };
                Some(HomeEffect::EditSearch { tab: self.tab, editor: self.editor, value: query.text.clone() })
            }
            HomeAction::ClearResultSearch => {
                return self.set_query("").then_some(HomeEffect::ClearResultField(self.editor));
            }
            HomeAction::SetQuery(value) => {
                self.set_query(&value);
                return None;
            }
            HomeAction::SetSort(sort) => {
                let slot = self.search_slot()?;
                let query = if slot == 0 { &mut self.library } else { &mut self.folder };
                if query.sort != sort {
                    query.sort = sort;
                    *self.hits[slot].get_mut() = None;
                    self.page[index].set(ResultCursor::Item(0));
                    self.browse_page[index] = None;
                }
                self.open_menu = None;
                None
            }
            HomeAction::ToggleCategory(category) => {
                self.set_hidden_types(self.hidden ^ category.bit());
                Some(HomeEffect::StoreHiddenTypes(self.hidden))
            }
            HomeAction::ShowAllTypes => {
                self.set_hidden_types(0);
                Some(HomeEffect::StoreHiddenTypes(0))
            }
            HomeAction::ShowFilters | HomeAction::ShowSort => {
                self.search_slot()?;
                let menu = if action == HomeAction::ShowSort { LibraryMenu::Sort } else { LibraryMenu::Filter };
                self.open_menu = (!self.menu_is(menu)).then(|| OpenMenu {
                    kind: menu,
                    #[cfg(any(target_os = "android", test))]
                    back_owner: crate::platform_contract::new_back_owner(),
                });
                #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
                let effect = self.open_menu.as_ref().map(|_| HomeEffect::DismissSearchKeyboard(self.editor));
                #[cfg(not(all(feature = "managed-document-editor", any(target_os = "android", test))))]
                let effect = None;
                effect
            }
            HomeAction::Page(page) => { self.page[index].set(ResultCursor::Page(page)); None }
            HomeAction::Retry(target) => {
                if match &target {
                    Refresh::Recents => self.session_recents.is_some(),
                    Refresh::Library => matches!(self.library_load, Load::Unavailable),
                    Refresh::Locations => matches!(self.folders_load, Load::Unavailable),
                    Refresh::Folder { .. } => false,
                } { return None; }
                let id = self.refresh_serial.checked_add(1)?;
                if !self.set_load(target.clone(), Load::Loading) { return None; }
                self.refresh_serial = id;
                self.pending_refresh[target.slot()] = Some(id);
                Some(HomeEffect::Refresh(RefreshRequest { target, id }))
            }
            _ => return None,
        };
        self.changed();
        effect
    }

    #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
    pub(crate) fn current_document_action(&self, scene: &Scene, id: u64, uri: &str) -> Option<ActionId> {
        if !self.owns(scene) { return None; }
        let index = scene.actions.iter().position(|action| matches!(action,
            HomeAction::OpenDocument(source) if source.id == id && source.uri == uri
                && source.catalog_generation == self.catalog.generation))?;
        Some(ActionId(scene.first_action.0 + index as u32))
    }

    /// View-independent IDs for mounted controls are routed only through their originating scene.
    pub fn activate(&mut self, scene: &Scene, action: ActionId) -> Option<HomeEffect> {
        self.activate_with_query(scene, action, None)
    }

    /// Process a text edit and an action delivered from the same displayed Home.
    pub(crate) fn activate_with_query(&mut self, scene: &Scene, id: ActionId,
        query: Option<(ActionId, String)>) -> Option<HomeEffect> {
        if !self.owns(scene) { return None; }
        let offered = id.0.checked_sub(scene.first_action.0).and_then(|i| scene.actions.get(i as usize));
        #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
        if matches!(offered, Some(HomeAction::ToggleCategory(_))) { return None; }
        if let Some((editor, text)) = query {
            let field = scene.search.as_ref().filter(|s| s.action == editor && self.editor == editor)?;
            let same_term = search_term(&field.value) == search_term(&text);
            // The tab bar and filter/sort controls apply to the whole section.
            // Result rows and their recovery actions belong to the previous search.
            let section_control = matches!(offered, Some(HomeAction::SelectTab(_) | HomeAction::ShowFilters |
                HomeAction::ShowSort | HomeAction::ToggleCategory(_) | HomeAction::SetSort(_)));
            if self.commit_search(editor, text) && !same_term && !section_control {
                return None;
            }
        }
        let action = offered?;
        #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
        if matches!(action, HomeAction::SelectTab(tab) if *tab == self.tab)
            && let Some(field) = &scene.search {
            // Unlike a tab switch, reselect keeps the same editor binding.
            return self.reduce(action.clone()).or(Some(HomeEffect::DismissSearchKeyboard(field.action)));
        }
        self.reduce(action.clone())
    }

    // Only the current filter declaration may commit the native checkbox's absolute value.
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    pub(crate) fn filter_change_mask(&self, scene: &Scene, change: CheckboxChange) -> Option<u8> {
        if !self.owns(scene) || !scene.type_controls_ready { return None; }
        let index = change.action.0.checked_sub(scene.first_action.0)? as usize;
        let HomeAction::ToggleCategory(category) = scene.actions.get(index)? else { return None; };
        let bit = category.bit();
        let mask = if change.checked { self.hidden & !bit } else { self.hidden | bit };
        (mask != self.hidden).then_some(mask)
    }

    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    pub(crate) fn commit_filter_change(&mut self, scene: &Scene, change: CheckboxChange,
        query: Option<(ActionId, String)>) -> Option<u8> {
        let mask = self.filter_change_mask(scene, change)?;
        if let Some((editor, text)) = query {
            if self.editor != editor || scene.search.as_ref()?.action != editor { return None; }
            self.commit_search(editor, text);
        }
        self.set_hidden_types(mask);
        Some(mask)
    }

    pub fn edit(&mut self, scene: &Scene, change: TextFieldChange<'_>) -> bool {
        if scene.search.as_ref().map(|search| search.action) != Some(change.action) {
            return false;
        }
        change.action == self.editor && self.set_query(change.value)
    }

    /// An external text input request must return its original editor binding.
    pub fn commit_search(&mut self, editor: ActionId, value: String) -> bool {
        editor == self.editor && self.set_query(&value)
    }

    fn set_query(&mut self, value: &str) -> bool {
        let Some(slot) = self.search_slot() else { return false };
        let mut joined = [0; QUERY_BYTES];
        let value = query_text(value, &mut joined);
        let query = if slot == 0 { &mut self.library } else { &mut self.folder };
        if query.text == value { return false; }
        if search_term(&query.text) != search_term(value) {
            let index = self.tab as usize;
            *self.hits[slot].get_mut() = None;
            if search_term(&query.text).is_empty() { self.browse_page[index] = Some(self.page[index].get()); }
            self.page[index].set(if search_term(value).is_empty() {
                self.browse_page[index].take().unwrap_or(ResultCursor::Item(0))
            } else { ResultCursor::Item(0) });
        }
        query.text.clear();
        query.text.reserve_exact(value.len());
        query.text.push_str(value);
        self.changed();
        true
    }

    pub(crate) fn owns(&self, scene: &Scene) -> bool {
        scene.revision == self.revision && scene.first_action.0 == self.last_scene.get()
    }

    fn recent_items<'a>(&'a self, out: &mut Vec<Item<'a>>, cancel: &'static str) {
        if let Some(session) = &self.session_recents {
            out.push(Item::Text("Documents opened this session"));
            if session.rows.is_empty() {
                out.push(Item::Text("No documents opened this session."));
                if !self.picker_available { out.push(Item::Text("Document picking is unavailable.")); }
            } else {
                out.push(Item::SessionRows(&session.rows));
            }
            return;
        }

        let current = self.visible_current();
        let (before, saved, after) = match self.current_recent {
            Some(index) => (&self.recents[..index], Some(&self.recents[index]), &self.recents[index + 1..]),
            None => (self.recents.as_slice(), None, &[][..]),
        };
        out.push(Item::Text(if current.is_some() { "Continue reading" } else { "Recent documents" }));
        if self.resume_pending {
            out.push(Item::Text("Checking last document"));
            out.push(Item::Action(cancel, HomeAction::CancelResume));
        } else if matches!(self.recents_load, Load::Loading) && current.is_none() && self.recents.is_empty() {
            out.push(Item::Text("Loading recents"));
        }
        if let Some(current) = current {
            out.push(Item::Current(current, saved));
            if !before.is_empty() || !after.is_empty() {
                out.push(Item::Text("Recent documents"));
            }
        }
        for rows in [before, after] {
            if !rows.is_empty() { out.push(Item::Recents(rows)); }
        }
        if !self.resume_pending {
            match &self.recents_load {
                Load::Failed(detail) => {
                    out.push(Item::Text("Recent documents couldn't be loaded."));
                    if !detail.is_empty() { out.push(Item::Text(detail)); }
                    out.push(Item::Action("Retry recent documents", HomeAction::Retry(Refresh::Recents)));
                }
                Load::Ready if current.is_none() && self.recents.is_empty() => {
                    out.push(Item::Text("No recent documents"));
                    out.push(Item::Action("Open a document", HomeAction::OpenPicker));
                }
                _ => {}
            }
        }
    }

    fn document_items<'a>(&'a self, out: &mut Vec<Item<'a>>, scope: Option<Scope<'a>>, query: &Query) {
        let target = self.folder_refresh().filter(|_| scope.is_some()).unwrap_or(Refresh::Library);
        let load = if scope.is_some() {
            self.scoped_load.as_ref().map_or(&self.library_load, |(_, load)| load)
        } else { &self.library_load };
        match load {
            Load::Unavailable => out.push(Item::Text("Library browsing is unavailable.")),
            Load::Loading => out.push(Item::Text("Loading documents")),
            Load::Failed(detail) => {
                out.push(Item::Text(if scope.is_some() { "Folder documents could not be loaded" }
                    else { "Library documents could not be loaded" }));
                if !detail.is_empty() { out.push(Item::Text(detail)); }
                out.push(Item::Action(if scope.is_some() { "Retry folder documents" }
                    else { "Retry library results" }, HomeAction::Retry(target)));
            }
            Load::Ready => {}
        }
        if self.filter_status == FilterStatus::Loading {
            if matches!(load, Load::Ready) { out.push(Item::Text("Loading documents")); }
            return;
        }
        let cache = &self.hits[scope.is_some() as usize];
        if cache.borrow().is_none() {
            *cache.borrow_mut() = Some(self.catalog.hits(scope, query, self.hidden));
        }
        let rows = Ref::map(cache.borrow(), |cache| cache.as_deref().unwrap_or_default());
        if !rows.is_empty() {
            out.push(Item::Documents(rows));
        } else if matches!(load, Load::Ready) {
            if !search_term(&query.text).is_empty() || self.hidden != 0 {
                out.push(Item::Text(if scope.is_some() { "No matching documents" } else { "No matches" }));
                if !search_term(&query.text).is_empty() {
                    out.push(Item::Action("Clear search", HomeAction::ClearResultSearch));
                }
                if self.hidden != 0 { out.push(Item::Action("Show all types", HomeAction::ShowAllTypes)); }
            } else if let Some(scope) = scope {
                out.push(Item::Text(if scope.folder.is_some() { "No indexed documents in this folder" }
                    else { "No indexed documents in this location" }));
            } else if self.access {
                out.push(Item::Text("No documents found"));
                out.push(Item::Action("Open a document", HomeAction::OpenPicker));
            } else {
                out.push(Item::Text("Browse your documents"));
                out.push(Item::Action("Allow document access", HomeAction::RequestAccess));
            }
        }
    }

    fn folder_items<'a>(&'a self, out: &mut Vec<Item<'a>>) {
        if let Some(scope) = self.scope() {
            let snapshot = scope.root.hierarchy.as_ref();
            let parent_edge = self.trail.as_ref().and_then(|trail| {
                let [.., parent, child] = trail.visited.as_slice() else { return None; };
                snapshot?.links.iter().find(|edge| &edge.parent == parent && &edge.child == child)
            });
            out.push(Item::Text(parent_edge.map_or(scope.root.title.as_str(), edge_title)));
            match snapshot {
                Some(snapshot) if snapshot.previous_complete =>
                    out.push(Item::Text("Showing previously indexed folders")),
                None => {
                    out.push(Item::Text("Folders are not indexed yet"));
                    out.push(Item::Text("Documents from this location remain available."));
                    out.push(Item::Action("Refresh indexed locations", HomeAction::Retry(Refresh::Locations)));
                }
                _ => {}
            }
            if search_term(&self.folder.text).is_empty() {
                if let Some(snapshot) = snapshot {
                    out.extend(self.catalog.children(scope).into_iter().map(|edge|
                        Item::Child { edge, root: &scope.root.uri, generation: snapshot.generation }));
                }
            }
            out.push(Item::Text("Documents"));
            self.document_items(out, Some(scope), &self.folder);
        } else {
            out.push(Item::Text("Folders"));
            let locations = self.catalog.location_counts();
            let empty = locations.is_empty();
            out.extend(locations.into_iter().map(|(root, count)| Item::Root(root, count)));
            match &self.folders_load {
                Load::Unavailable => out.push(Item::Text("Folder browsing is unavailable.")),
                Load::Loading => out.push(Item::Text("Loading locations")),
                Load::Failed(detail) => {
                    out.push(Item::Text("Some locations could not be loaded"));
                    if !detail.is_empty() { out.push(Item::Text(detail)); }
                    out.push(Item::Action("Retry locations", HomeAction::Retry(Refresh::Locations)));
                }
                Load::Ready if empty => {
                    out.push(Item::Text("No indexed locations"));
                    out.push(Item::Text("No accessible scan locations are currently available."));
                    out.push(if self.access { Item::Action("Refresh indexed locations", HomeAction::Retry(Refresh::Locations)) }
                        else { Item::Action("Allow document access", HomeAction::RequestAccess) });
                }
                Load::Ready => {}
            }
        }
    }

    pub fn scene(&self, width_px: u32, height_px: u32, density: f32, catalogs: &[&str]) -> Scene {
        self.window_scene(width_px, height_px, density, 1.0, LayoutDirection::LeftToRight, catalogs)
    }

    pub(crate) fn row_height(&self, height: u32, density: f32, font: f32) -> i32 {
        home_row(height, density, font, self.open_menu.is_some(), &mut self.fonts.borrow_mut())
    }

    pub(crate) fn window_scene(&self, width_px: u32, height_px: u32, density: f32, font: f32,
        direction: LayoutDirection, catalogs: &[&str]) -> Scene {
        self.window_scene_with_search(width_px, height_px, density, font, direction, catalogs, None)
    }

    pub(crate) fn window_scene_with_search(&self, width_px: u32, height_px: u32, density: f32, font: f32,
        direction: LayoutDirection, catalogs: &[&str], active_search: Option<ActionId>) -> Scene {
        self.measured_window_scene(width_px, height_px, density, font, direction, catalogs, active_search, |_, _| None, |_, _, _| None)
    }

    pub(crate) fn measured_window_scene(&self, width_px: u32, height_px: u32, density: f32, font: f32,
        direction: LayoutDirection, catalogs: &[&str], active_search: Option<ActionId>,
        measure_tabs: impl FnOnce(i32, Tab) -> Option<i32>, measure_search: impl FnOnce(ActionId, i32, i32) -> Option<i32>) -> Scene {
        let width = width_px.min(i32::MAX as u32) as i32;
        let height = height_px.min(i32::MAX as u32) as i32;
        let row = self.row_height(height_px, density, font);
        let slots = if self.open_menu.is_some() { 6 } else { 7 };
        // Keep the flat fallback for a root too small to give each fixed slot
        // even one pixel. Never infer IME, direction or bar insets from size.
        let dock = (width >= 3 && height >= slots).then(|| {
            let px = |n: f32| (n * home_density(density)).round() as i32;
            let side = px(14.0).min((width - 3 * px(48.0)).max(0) / 2);
            let measured = measure_tabs(width - 2 * side, self.tab).filter(|&v| v > 0);
            // Stock reserves the measured navigation plus margins before upper chrome.
            // On a tiny host protect one pixel for every fixed control and one
            // reachable content target when possible. Keep legacy geometry without a sample.
            let (bottom, gap, tab_height) = if let Some(natural) = measured {
                let keep = (slots - 1).max(px(48.0).min(height / 2));
                let tab = natural.min(height - keep);
                let spare = height - keep - tab;
                let bottom = px(8.0).min(spare);
                (bottom, px(4.0).min(spare - bottom), tab)
            } else {
                let spare = height - slots * row;
                let bottom = px(8.0).min(spare);
                (bottom, px(4.0).min(spare - bottom), row)
            };
            let y = height - bottom - tab_height;
            (IRect::new(side, y, width - side, height - bottom), y - gap)
        });
        let content_end = dock.map_or(height, |(_, end)| end);
        let row = if dock.is_some() { row.min(content_end / (slots - 1)) } else { row };
        let mut scene = Scene {
            #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
            page_query: None,
            type_controls_ready: self.filter_status == FilterStatus::Ready,
            bounds: IRect::new(0, 0, width, height), direction, dock, pager: None,
            #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
            paging_retry: None,
            #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
            row_names: Vec::new(),
            #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
            filter_chips: Vec::new(),
            #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
            polite_status: None,
            first_action: ActionId(self.next_action.get()), revision: self.revision,
            actions: Vec::new(), parts: Vec::new(), search: None,
        };

        // On short windows prefer reachable controls to clipping; the sort/type
        // panel replaces the results instead of consuming their viewport.
        let horizontal = (12.0 * home_density(density)).round().max(1.0) as i32;
        let horizontal = horizontal.min(width / 12);
        let right = width - horizontal;
        let bounds = |top: i32| IRect::new(horizontal, top, right, (top + row).min(content_end));
        let tabs = dock.map_or(bounds(0), |(r, _)| IRect::new(0, 0, r.right - r.left, r.bottom - r.top));
        let tab_width = tabs.right - tabs.left;
        let min_target = (48.0 * home_density(density)).round() as i32;
        let gap = if dock.is_some() {
            // Stock Home uses 4dp between choices. Preserve the targets when a
            // narrow fixed host cannot scroll to the tab bar's natural width.
            ((4.0 * home_density(density)).round() as i32).min((tab_width - 3 * min_target).max(0) / 2)
        } else { 0 };
        let usable = tab_width - 2 * gap;
        let mut cells = FixedRow::new(tabs, gap, direction);
        for (index, tab) in Tab::ALL.into_iter().enumerate() {
            let cell = cells.place(usable / 3 + i32::from((index as i32) < usable % 3));
            let bounds = IRect::new(tabs.left + cell.left, tabs.top, tabs.left + cell.right, tabs.bottom);
            let label = if self.tab == tab { format!("{} (selected)", tab.title()) } else { tab.title().into() };
            scene.button(bounds, label, HomeAction::SelectTab(tab));
        }
        let mut top = if dock.is_some() { 0 } else { row };
        if self.open_menu.is_none() {
            if self.picker_available {
                scene.buttons(bounds(top), [
                    ("Open a document".into(), HomeAction::OpenPicker),
                    ("Settings".into(), HomeAction::Settings),
                ]);
            } else {
                scene.button(bounds(top), "Settings".into(), HomeAction::Settings);
            }
            top += row;
            if self.tab == Tab::Folders {
                if let Some(trail) = &self.trail {
                    let label = if trail.visited.len() > 1 { "Back to parent folder" } else { "Back to locations" };
                    scene.button(bounds(top), label.into(), HomeAction::FolderUp);
                    top += row;
                }
            }
            if self.tab == Tab::Recents && self.session_recents.is_none() {
                if let Some(receipt) = &self.recent_undo {
                    scene.button(bounds(top), format!("Undo removal of {}", receipt.title), HomeAction::UndoRecent(receipt.clone()));
                    top += row;
                }
            }
        }
        if let Some(query) = match self.tab {
            Tab::Library => Some(&self.library),
            Tab::Folders if self.scope().is_some() => Some(&self.folder),
            _ => None,
        } {
            let mut area = bounds(top);
            let width = area.right - area.left;
            let has_query = !query.text.is_empty();
            let editing = active_search == Some(self.editor);
            let has_trailing = has_query || editing;
            let action_width = width / if has_trailing { 4 } else { 3 };
            let clear_width = if has_trailing { action_width } else { 0 };
            let search_width = width - clear_width - 2 * action_width;
            // Use the actual field height only for its own mounted visit. Never consume
            // space reserved for the dock, remaining menu choices or navigable results.
            if dock.is_some() && search_width > 0 {
                let spare = (content_end - (slots - 1) * row).max(0);
                let below = if self.menu_is(LibraryMenu::Filter) { Category::ALL.len() as i32 }
                    else if self.menu_is(LibraryMenu::Sort) { Sort::ALL.len() as i32 } else { 2 };
                let limit = (content_end - top - below.saturating_mul(row)).max(row).min(row + spare);
                if let Some(natural) = measure_search(self.editor, search_width, limit) {
                    area.bottom = top + natural.clamp(row, limit);
                }
            }
            let [search_bounds, clear_bounds, filter_bounds, sort_bounds] =
                scene.row(area, [search_width, clear_width, action_width, action_width]);
            let button = scene.button(search_bounds,
                if query.text.is_empty() { "Find documents".into() } else { format!("Find: {}", query.text) },
                HomeAction::EditSearch);
            scene.search = Some(Search { button, action: self.editor, value: query.text.clone(), bounds: search_bounds });
            if has_query {
                scene.button(clear_bounds, "Clear search".into(), HomeAction::SetQuery(String::new()));
            } else if editing {
                scene.button(clear_bounds, "Close search".into(), HomeAction::CloseSearch);
            }
            let filter_action = if self.menu_is(LibraryMenu::Filter) { "Done with filters" } else { "Filter documents" };
            let filter_label = if self.hidden == 0 {
                filter_action.into()
            } else {
                let total = Category::ALL.len();
                let included = total - self.hidden.count_ones() as usize;
                format!("{filter_action} · {included}/{total}")
            };
            scene.button(filter_bounds, filter_label, HomeAction::ShowFilters);
            scene.button(sort_bounds, if self.menu_is(LibraryMenu::Sort) {
                "Done sorting".into()
            } else {
                format!("Sort documents · {}", query.sort.title())
            }, HomeAction::ShowSort);
            top = area.bottom;
            if self.menu_is(LibraryMenu::Sort) {
                for sort in Sort::ALL {
                    let label = if sort == query.sort { format!("{} (selected)", sort.title()) } else { sort.title().into() };
                    scene.button(bounds(top), label, HomeAction::SetSort(sort));
                    top += row;
                }
            } else if self.menu_is(LibraryMenu::Filter) {
                for category in Category::ALL {
                    let included = self.hidden & category.bit() == 0;
                    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
                    scene.filter_chip(bounds(top), category, included);
                    #[cfg(not(all(feature = "managed-document-editor", any(target_os = "android", test))))]
                    {
                        let verb = if included { "Hide" } else { "Show" };
                        scene.button(bounds(top), format!("{verb} {}", category.title()), HomeAction::ToggleCategory(category));
                    }
                    top += row;
                }
            }
        }
        #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
        if let Some(indexed) = &self.indexed && self.tab == Tab::Library && self.open_menu.is_none() {
            self.project_indexed_page(indexed, &mut scene, top, content_end, row, (density, font), bounds);
            self.last_scene.set(scene.first_action.0);
            self.next_action.set(scene.first_action.0 + scene.actions.len() as u32);
            return scene;
        }
        let mut items = Vec::new();
        if self.filter_status == FilterStatus::Unavailable && self.tab != Tab::Recents {
            items.push(Item::Text("Library settings are unavailable."));
        }
        match self.tab {
            _ if self.open_menu.is_some() => {}
            Tab::Recents => {
                self.recent_items(&mut items, CommonAction::Cancel.label(catalogs));
                if self.has_drafts { items.insert(0, Item::Action("Resume Markdown drafts", HomeAction::OpenDrafts)); }
                // The bundled reader example is a real route, separate from indexed/history rows.
                items.insert(0, Item::Action("Open Office guide example", HomeAction::OpenOfficeGuideExample));
            }
            Tab::Library => self.document_items(&mut items, None, &self.library),
            Tab::Folders => self.folder_items(&mut items),
        }
        let count: usize = items.iter().map(Item::len).sum();
        let per_page = home_result_stride(content_end, top, row, count);
        if per_page > 0 && count > 0 {
            let last_page = (count - 1) / per_page;
            // Resolve a requested page at its actual capacity. Keep its item
            // offset in the tab owner, including while another route is shown.
            let cursor = &self.page[self.tab as usize];
            let page = match cursor.get() {
                ResultCursor::Item(i) => (i / per_page).min(last_page),
                ResultCursor::Page(p) => {
                    let page = p.min(last_page);
                    cursor.set(ResultCursor::Item(page * per_page));
                    page
                }
            };
            let mut skip = page * per_page;
            let mut remaining = per_page;
            for item in items {
                let len = item.len();
                if skip >= len {
                    skip -= len;
                    continue;
                }
                let visible = remaining.min(len - skip);
                match item {
                    Item::Documents(hits) => {
                        for &hit in &hits[skip..skip + visible] {
                            self.project_document(&mut scene, bounds(top), self.catalog.row(hit));
                            top += row;
                        }
                    }
                    Item::SessionRows(rows) => {
                        for recent in &rows[skip..skip + visible] {
                            scene.button(bounds(top), format!("Recent {} · Select again: {}", recent.number, recent.label),
                                HomeAction::RepickRecent(recent.revision));
                            top += row;
                        }
                    }
                    Item::Recents(rows) => {
                        for recent in &rows[skip..skip + visible] {
                            project_recent(&mut scene, bounds(top),
                                &recent.title, recent.detail.as_deref(),
                                HomeAction::OpenRecent(recent.hash.clone()), Some(recent));
                            top += row;
                        }
                    }
                    item => {
                        self.project(&mut scene, bounds(top), item);
                        top += row;
                    }
                }
                skip = 0;
                remaining -= visible;
                if remaining == 0 { break; }
            }
            if last_page > 0 {
                scene.result_pager(bounds(top), page, page < last_page);
            }
        }
        self.last_scene.set(scene.first_action.0);
        self.next_action.set(scene.first_action.0 + scene.actions.len() as u32);
        scene
    }

    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    fn project_indexed_page(&self, indexed: &IndexedPages, scene: &mut Scene, mut top: i32,
        end: i32, row: i32, scale: (f32, f32), bounds: impl Fn(i32) -> IRect) {
        if end.saturating_sub(top) < row { return; }
        if self.filter_status != FilterStatus::Ready {
            scene.text(bounds(top), if self.filter_status == FilterStatus::Loading {
                "Loading documents"
            } else { "Library settings are unavailable." }.into());
            return;
        }
        let slots = (end.saturating_sub(top) / row) as usize;
        if slots < 2 {
            scene.text(bounds(top), "More space is needed to browse documents.".into());
            return;
        }
        // Stock compact Library uses a 96dp minimum card, a 16dp item decoration,
        // and separately rounded collection (10dp) and item (6dp) side insets.
        // Keep the pager/retry action reachable even below the stock minimum.
        let (density, font) = scale;
        let density = Density::new(home_density(density));
        let px = |dp| density.round_dp_to_px(Dp::new(dp));
        let budget = end - top - row;
        let card = px(96.0).max(row).min(budget);
        let gap = px(16.0);
        let width = scene.bounds.right;
        let (padding, item_inset) = (px(10.0), px(6.0));
        let side = (padding + item_inset).min((width - px(48.0)).max(0) / 2);
        // Use the stock compactRowColumns threshold: reserve the cover and
        // padding, then room for fourteen title ems at the actual font scale.
        let font = if font.is_finite() && font > 0.0 { font } else { 1.0 };
        let title = self.fonts.borrow_mut().for_scale(font).sp_to_px(Sp::new(16.0), density);
        let minimum = px(320.0).max(px(96.0).saturating_add((14.0 * title).round() as i32)).max(1);
        let span = (width - 2 * padding).max(0) / 2;
        let paired = span - 2 * item_inset >= minimum;
        let columns = if paired { 2 } else { 1 };
        let visible_rows = 1 + (budget - card) / (card + gap);
        let limit = ((visible_rows.min(48) as usize) * columns).min(48);
        let cursor = &self.page[Tab::Library as usize];
        let page = match cursor.get() {
            ResultCursor::Page(page) => {
                cursor.set(ResultCursor::Item(page.saturating_mul(limit)));
                page
            }
            ResultCursor::Item(offset) => offset / limit,
        };
        let offset = page.saturating_mul(limit);
        let key = PageQuery { text: search_term(&self.library.text).to_owned(), sort: self.library.sort,
            hidden: self.hidden, offset, limit };
        let failed = indexed.failed.as_ref() == Some(&key);
        match indexed.rows_for(&key) {
            None if failed => {
                #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
                { scene.polite_status = Some(scene.parts.len()); }
                scene.text(bounds(top), "Library results couldn't be updated.".into());
                scene.retry_page_button(bounds(top + row), "Retry library results");
            }
            None => scene.text(bounds(top), "Loading documents".into()),
            Some((shown, result)) => {
                if result.labels.is_empty() {
                    let search = !key.text.is_empty();
                    let types = key.hidden != 0;
                    scene.text(bounds(top), if search || types { "No matches" } else { "No documents found" }.into());
                    if search || types {
                        top += row;
                        if slots >= 3 {
                            scene.text(bounds(top), if search { "Try another name or clear your search." }
                                else { "Choose more document types to see your files." }.into());
                            top += row;
                        }
                        let clear = ("Clear search".into(), HomeAction::ClearResultSearch);
                        let all = ("Show all types".into(), HomeAction::ShowAllTypes);
                        if search && types {
                            scene.buttons(bounds(top), [clear, all]);
                        } else {
                            let (label, action) = if search { clear } else { all };
                            scene.button(bounds(top), label, action);
                        }
                    }
                }
                let leading_retry = failed && key.offset < shown.offset;
                let first_row = top;
                if leading_retry { top += row; }
                for (index, label) in result.labels.iter().enumerate() {
                    if index != 0 && index % columns == 0 { top += card + gap; }
                    let (left, right) = if paired {
                        let middle = padding + span;
                        let left_column = (index % columns == 0) == (scene.direction == LayoutDirection::LeftToRight);
                        let (start, end) = if left_column { (padding, middle) } else { (middle, width - padding) };
                        (start + item_inset, end - item_inset)
                    } else { (side, width - side) };
                    let rect = IRect::new(left, top, right, top + card);
                    let row = IndexedRow { generation: result.generation, index, document_id: label.document_id };
                    let slot = scene.button(rect, label.caption.clone(), HomeAction::OpenIndexed(row));
                    #[cfg(feature = "managed-document-editor")]
                    scene.row_names.push((slot, label.name.clone()));
                    #[cfg(not(feature = "managed-document-editor"))]
                    let _ = slot;
                }
                if !result.labels.is_empty() {
                    top += card;
                    if !leading_retry { top += gap.min((end - row - top).max(0)); }
                }
                if shown != &key {
                    let forward = key.offset > shown.offset;
                    scene.pending_page(bounds(if leading_retry { first_row } else { top }), shown.offset / limit, result.more, forward, failed);
                } else if page > 0 || result.more {
                    scene.result_pager(bounds(top), page, result.more);
                }
            }
        }
        scene.page_query = Some(key);
    }

    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    pub(crate) fn finish_indexed_page(&mut self, key: PageQuery, result: Result<Page, ()>) {
        if let Some(indexed) = &mut self.indexed {
            let library = Tab::Library as usize;
            let reordered = result.as_ref().is_ok_and(|page| indexed.generation.is_some_and(|prior| prior != page.generation));
            if reordered { self.browse_page[library] = None; }
            if !indexed.accept(key, result) || reordered { self.page[library].set(ResultCursor::Item(0)); }
            self.changed();
        }
    }

    fn project_document(&self, scene: &mut Scene, rect: IRect, row: DocumentRow<'_>) {
        let title = &row.representative.title;
        #[cfg(all(feature = "desktop-qt", target_os = "linux"))]
        let title = self.display_names.iter().find(|(id, _)| *id == row.doc.id).map_or(title, |(_, name)| name);
        let mut label = format!("{} · {}", title, row.doc.category.title());
        if row.source.title != row.representative.title {
            use std::fmt::Write;
            let _ = write!(label, " · Matched: {}", row.source.title);
        }
        scene.button(rect, label, HomeAction::OpenDocument(OpenLocation {
            id: row.doc.id, catalog_generation: self.catalog.generation,
            revision: row.source.revision, expected_hash: row.doc.hash.clone(), uri: row.source.uri.clone(),
            mime_hint: row.source.mime_hint.clone(),
        }));
    }

    fn project(&self, scene: &mut Scene, rect: IRect, item: Item<'_>) {
        match item {
            Item::Text(label) => scene.text(rect, label.into()),
            Item::Action(label, action) => { scene.button(rect, label.into(), action); }
            Item::Documents(_) | Item::Recents(_) | Item::SessionRows(_) => unreachable!("row windows are projected by the pager"),
            Item::Current(current, saved) => project_recent(scene, rect,
                &current.title, current.detail.as_deref(), HomeAction::ResumeCurrent, saved),
            Item::Root(root, count) => {
                scene.button(rect, format!("{} · {count} {}", root.title,
                    if count == 1 { "document" } else { "documents" }), HomeAction::EnterRoot(root.uri.clone()));
            }
            Item::Child { edge, root, generation } => {
                scene.button(rect, format!("Open folder {}", edge_title(edge)), HomeAction::EnterChild {
                    root: root.into(), generation, parent: edge.parent.clone(), child: edge.child.clone(),
                });
            }
        }
    }
}

fn edge_title(edge: &FolderEdge) -> &str {
    edge.label.as_deref().filter(|label| !label.trim().is_empty()).unwrap_or(&edge.child)
}

enum Item<'a> {
    Text(&'a str),
    Action(&'static str, HomeAction),
    Documents(Ref<'a, [DocumentHit]>),
    Current(&'a CurrentReading, Option<&'a RecentRow>),
    Recents(&'a [RecentRow]),
    SessionRows(&'a [SessionRow]),
    Root(&'a Root, usize),
    Child { edge: &'a FolderEdge, root: &'a str, generation: u64 },
}

impl Item<'_> {
    fn len(&self) -> usize {
        match self {
            Self::Documents(rows) => rows.len(),
            Self::Recents(rows) => rows.len(),
            Self::SessionRows(rows) => rows.len(),
            _ => 1,
        }
    }
}

fn project_recent(scene: &mut Scene, rect: IRect, title: &str, detail: Option<&str>, open: HomeAction, saved: Option<&RecentRow>) {
    let title = if detail.is_some_and(|s| !s.trim().is_empty()) {
        format!("{title} · {}", detail.unwrap_or_default())
    } else { title.into() };
    if saved.is_some_and(|row| row.dismiss_pending) {
        scene.text(rect, format!("{title} · Removing from recents"));
    } else if let Some(saved) = saved {
        let w = rect.right - rect.left;
        let [open_bounds, remove_bounds] = scene.split(rect, w - w / 4);
        scene.button(open_bounds, title, open);
        scene.button(remove_bounds,
            format!("Remove {} from recents", saved.title), HomeAction::DismissRecent {
                hash: saved.hash.clone(), revision: saved.revision,
            });
    } else {
        scene.button(rect, title, open);
    }
}

struct Part {
    label: String,
    bounds: IRect,
    action: Option<ActionId>,
}

struct Search {
    button: usize,
    bounds: IRect,
    action: ActionId,
    value: String,
}

pub struct Scene {
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    pub(crate) page_query: Option<PageQuery>,
    type_controls_ready: bool,
    bounds: IRect,
    direction: LayoutDirection,
    dock: Option<(IRect, i32)>, // dock bounds and disjoint upper content end
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    paging_retry: Option<(usize, native_ui::dsl::ControlPresentation<'static>)>,
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    polite_status: Option<usize>,
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    row_names: Vec<(usize, String)>,
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    filter_chips: Vec<(usize, CheckboxChip<'static>)>,
    pager: Option<(IRect, bool, bool)>, // row and occupied Previous/Next slots
    first_action: ActionId,
    revision: u64,
    parts: Vec<Part>,
    actions: Vec<HomeAction>,
    search: Option<Search>,
}

impl Scene {
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    pub(crate) fn search_bounds(&self, editor: ActionId) -> Option<IRect> {
        let search = self.search.as_ref().filter(|s| s.action == editor)?;
        let r = search.bounds;
        (r.left < r.right && r.top < r.bottom).then_some(r)
    }

    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    pub(crate) fn search_control(&self, action: ActionId) -> Option<(ActionId, &HomeAction)> {
        let id = self.search.as_ref()?.action;
        let index = action.0.checked_sub(self.first_action.0)?;
        Some((id, self.actions.get(index as usize)?))
    }

    /// The trailing button is bound to the displayed edit, unlike section-wide Sort or Filter.
    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    pub(crate) fn superseded_search_header(&self, editor: ActionId, action: ActionId, edit_replaced: bool) -> bool {
        if !edit_replaced { return false; }
        self.search_control(action).is_some_and(|(owner, command)| owner == editor && match command {
            HomeAction::CloseSearch => true,
            HomeAction::SetQuery(value) => value.is_empty(),
            _ => false,
        })
    }

    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    fn retry_page_button(&mut self, bounds: IRect, name: &'static str) {
        let slot = self.button(bounds, name.into(), HomeAction::Retry(Refresh::Library));
        #[cfg(feature = "managed-document-editor")]
        {
            let id = self.parts[slot].action.expect("paging retry button");
            let button = native_ui::dsl::ControlPresentation::named_button("Retry", name, id, true)
                .expect("static paging retry caption and accessible name");
            self.paging_retry = Some((slot, button));
        }
        #[cfg(not(feature = "managed-document-editor"))]
        let _ = slot;
    }

    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    fn pending_page(&mut self, bounds: IRect, shown: usize, more: bool, forward: bool, failed: bool) {
        let next_page = shown.checked_add(1).filter(|_| more);
        let previous = if forward { shown > 0 } else { failed };
        let next = forward || next_page.is_some();
        if !previous && !next { return; }
        self.pager = Some((bounds, previous, next));
        let local = IRect::new(0, 0, bounds.right - bounds.left, bounds.bottom - bounds.top);
        let [leading, trailing] = if previous && next { self.split(local, local.right / 2) } else { [local, local] };
        // Keep the original two leaf slots even when the row moves above the documents.
        if forward {
            if previous { self.button(leading, "Previous results".into(), HomeAction::Page(shown - 1)); }
            if failed {
                self.retry_page_button(trailing, "Retry loading more documents");
            } else {
                self.text(trailing, "Loading more documents".into());
            }
        } else {
            if failed { self.retry_page_button(leading, "Retry earlier documents"); }
            if let Some(page) = next_page { self.button(trailing, "Next results".into(), HomeAction::Page(page)); }
        }
    }

    fn result_pager(&mut self, paging: IRect, page: usize, more: bool) {
        let w = paging.right - paging.left;
        let h = paging.bottom - paging.top;
        self.pager = Some((paging, page > 0, more));
        // Both logical slots are placed, even when only one has an action.
        let [prev, next] = self.split(IRect::new(0, 0, w, h), w / 2);
        if page > 0 {
            self.button(prev, "Previous results".into(), HomeAction::Page(page - 1));
        }
        if more {
            self.button(next, "Next results".into(), HomeAction::Page(page + 1));
        }
    }

    #[cfg(any(feature = "terminal", feature = "desktop-qt"))]
    pub(crate) fn editor_action(&self) -> Option<ActionId> {
        self.search.as_ref().map(|search| search.action)
    }

    #[cfg(any(feature = "terminal", feature = "desktop-qt"))]
    pub(crate) fn editor_value(&self, action: ActionId) -> Option<&str> {
        self.search.as_ref().filter(|search| search.action == action).map(|search| search.value.as_str())
    }

    fn button(&mut self, bounds: IRect, label: String, action: HomeAction) -> usize {
        let id = ActionId(self.first_action.0 + self.actions.len() as u32);
        let index = self.parts.len();
        self.parts.push(Part { label, bounds, action: Some(id) });
        self.actions.push(action);
        index
    }

    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
    fn filter_chip(&mut self, bounds: IRect, category: Category, checked: bool) {
        let slot = self.button(bounds, category.title().into(), HomeAction::ToggleCategory(category));
        let action = self.parts[slot].action.expect("filter control has an action");
        self.filter_chips.push((slot, CheckboxChip {
            label: category.title(), accessible_name: Some(category.filter_name()),
            checked, enabled: self.type_controls_ready, action,
        }));
    }

    fn row<const N: usize>(&self, bounds: IRect, widths: [i32; N]) -> [IRect; N] {
        let mut row = FixedRow::new(bounds, 0, self.direction);
        widths.map(|width| {
            let child = row.place(width);
            IRect::new(bounds.left + child.left, bounds.top, bounds.left + child.right, bounds.bottom)
        })
    }

    fn split(&self, bounds: IRect, leading: i32) -> [IRect; 2] {
        self.row(bounds, [leading, bounds.right - bounds.left - leading])
    }

    fn buttons<const N: usize>(&mut self, bounds: IRect, actions: [(String, HomeAction); N]) {
        let width = i64::from(bounds.right - bounds.left);
        let x = |i: usize| (width * i as i64 / N as i64) as i32;
        let widths: [i32; N] = std::array::from_fn(|i| x(i + 1) - x(i));
        for (rect, (label, action)) in self.row(bounds, widths).into_iter().zip(actions) {
            self.button(rect, label, action);
        }
    }

    fn text(&mut self, bounds: IRect, label: String) {
        self.parts.push(Part { label, bounds, action: None });
    }

    /// Stock Android activity runner accepts the platform search request button,
    /// not an editable TextField declaration.
    pub fn with_node<T>(&self, render: impl FnOnce(&Node<'_>) -> T) -> T {
        self.render(false, None, render)
    }

    /// Hosts with a native editor callback can replace that button with the field.
    pub fn with_editable_node<T>(&self, render: impl FnOnce(&Node<'_>) -> T) -> T {
        self.render(true, None, render)
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    pub(crate) fn with_search_slot<T>(&self, editor: ActionId, render: impl FnOnce(&Node<'_>) -> T) -> T {
        self.render(false, Some(editor), render)
    }

    fn render<T>(&self, editable: bool, inline: Option<ActionId>, render: impl FnOnce(&Node<'_>) -> T) -> T {
        let search = self.search.as_ref().filter(|_| editable);
        let field = search.map(|search| TextFieldDeclaration {
            action: search.action, field: TextField::new(&search.value, "Find documents"),
        });
        #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
        let row_buttons: Vec<_> = self.row_names.iter().filter_map(|(slot, name)| {
            let part = &self.parts[*slot];
            native_ui::dsl::ControlPresentation::named_button(&part.label, name, part.action?, true)
                .map(|button| (*slot, button))
        }).collect();
        let pager_slots;
        let mut children = Vec::with_capacity(self.parts.len() + usize::from(self.pager.is_none()));
        for (index, part) in self.parts.iter().enumerate() {
            if self.search.as_ref().is_some_and(|s| inline == Some(s.action) && s.button == index) {
                children.push(native_ui::ui!(frame(part.bounds, None, &[])));
                continue;
            }
            if let (Some(search), Some(field)) = (search, &field) {
                if index == search.button {
                    children.push(Node::text_field(search.bounds, None, field));
                    continue;
                }
            }
            let content = match part.action {
                Some(action) => {
                    let item = &self.actions[(action.0 - self.first_action.0) as usize];
                    // Narrow dock slots can fit the selected state on a second line.
                    let wrap = matches!(item, HomeAction::SelectTab(_) | HomeAction::ShowFilters | HomeAction::ShowSort);
                    Content::Button {
                        label_layout: if wrap { ButtonLabelLayout::Wrap } else { ButtonLabelLayout::PlatformDefault },
                        label: &part.label, action, enabled: self.type_controls_ready || !item.uses_type_controls(),
                    }
                }
                #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                None if self.polite_status == Some(index) => Content::AndroidPoliteStatus { text: &part.label },
                None => Content::Text { text: &part.label },
            };
            children.push(Node { bounds: part.bounds, background: None, content });
        }
        #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
        if let Some((slot, button)) = &self.paging_retry {
            children[*slot].content = Content::Presented(button);
        }
        #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
        for (slot, button) in &row_buttons { children[*slot].content = Content::Presented(button); }
        #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
        for (slot, chip) in &self.filter_chips { children[*slot].content = Content::CheckboxChip { chip }; }
        // A native Button may be rebound by position. Never put a file and
        // a pager action in the same leaf slot, nor rebind Previous to Next.
        let zero = IRect::new(0, 0, 0, 0);
        let (band, prev, next) = self.pager.unwrap_or((zero, false, false));
        let empty = || native_ui::ui!(frame(zero, None, &[]));
        // Occupied pager slots are appended last, in Previous then Next order.
        let next = if next { children.pop().expect("Next result button") } else { empty() };
        let prev = if prev { children.pop().expect("Previous result button") } else { empty() };
        pager_slots = [prev, next];
        let slots: &[Node<'_>] = if self.pager.is_some() { &pager_slots } else { &[] };
        children.push(native_ui::ui!(frame(band, None, slots)));
        if let Some((dock, end)) = self.dock {
            // Preserve action and editor indices. Native declaration order is
            // content then dock; a result cannot occupy a tab's native slot.
            let (tabs, content) = children.split_at(Tab::ALL.len());
            let upper = IRect::new(0, 0, self.bounds.right, end);
            let groups = [native_ui::ui!(frame(upper, None, content)),
                native_ui::ui!(frame(dock, None, tabs))];
            return render(&native_ui::ui!(frame(self.bounds, None, &groups)));
        }
        render(&Node { bounds: self.bounds, background: None, content: Content::Frame { children: &children } })
    }
}

#[cfg(test)]
pub(crate) fn test_home_button(root: &Node<'_>, label: &str) -> Option<(IRect, ActionId)> {
    let r = root.bounds;
    if r.left >= r.right || r.top >= r.bottom { return None; }
    match root.content {
        ref button if button.button_name() == Some(label) =>
            button.button_action().and_then(|(action, enabled)| enabled.then_some((r, action))),
        Content::Frame { children } => children.iter().find_map(|n| test_home_button(n, label))
            .map(|(b, id)| (IRect::new(r.left + b.left, r.top + b.top, r.left + b.right, r.top + b.bottom), id)),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn home_row_uses_shared_title_leading_until_the_window_cap() {
        let mut fonts = FontScaleFactory::new();
        let mut row = |h, d, f, filters| home_row(h, d, f, filters, &mut fonts);
        assert_eq!([row(960, 1.0, 1.0, false), row(960, 1.0, 2.0, false),
            row(960, 1.0, 0.85, false)], [48, 66, 48]);
        assert_eq!(row(1920, 2.0, 2.0, false), 132);
        assert_eq!([row(280, 1.0, 1.0, false), row(280, 1.0, 2.0, false),
            row(280, 1.0, 2.0, true)], [40, 40, 46]);
        assert_eq!([row(342, 1.0, 2.0, false), row(343, 1.0, 2.0, false)], [48, 49]);
    }

    #[test]
    fn session_recent_rows_are_bounded_and_revisioned_by_exact_uri() {
        let mut home = Home::session(true);
        let uri = |path: &str| ContentUri::parse(&format!("content://opaque/document/{path}")).unwrap();
        let a = uri("a%2Fb");
        let b = uri("a/b");
        for target in [&a, &b] {
            home.record_session_open(target.clone(), Some("同じ.rtf".into()), "Unnamed document");
        }
        let rows = &home.session_recents.as_ref().unwrap().rows;
        let retired = rows[1].revision;
        assert_eq!(rows.len(), 2);
        assert!(rows[0].target.uri() == &b);
        let scene = home.scene(480, 920, 1.0, &[]);
        assert!(scene.parts.iter().any(|p| p.label == "Recent 1 · Select again: 同じ.rtf"));
        assert!(scene.parts.iter().any(|p| p.label == "Recent 2 · Select again: 同じ.rtf"));
        let provider_label = format!("Reference {}", a.as_str());
        home.record_session_open(a.clone(), Some(provider_label), "Unnamed document");
        assert!(home.reduce(HomeAction::RepickRecent(retired)).is_none());
        let rows = &home.session_recents.as_ref().unwrap().rows;
        assert_eq!(rows.len(), 2);
        assert!(rows[0].target.uri() == &a);
        assert_eq!(rows[0].label, "Unnamed document");
        assert_eq!((rows[0].number, rows[1].number), (1, 2)); // newest first, labels unchanged

        for i in 0..MAX_RECENTS {
            home.record_session_open(uri(&i.to_string()), Some("\n 猫.rtf \r".into()), "Unnamed document");
        }
        let rows = &home.session_recents.as_ref().unwrap().rows;
        assert_eq!(rows.len(), MAX_RECENTS);
        assert_eq!(rows[0].label, "猫.rtf");
        assert!(rows.iter().all(|row| row.target.uri() != &a && row.target.uri() != &b));
        let prior = rows[0].revision;
        home.clear_session_recents();
        home.record_session_open(a, Some("猫".repeat(161)), "Unnamed document");
        let rows = &home.session_recents.as_ref().unwrap().rows;
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].label, format!("{}…", "猫".repeat(160)));
        assert!(rows[0].revision > prior);
    }

    fn loc(uri: &str, title: &str, modified_ms: u64) -> Location {
        Location { uri: uri.into(), title: title.into(), mime_hint: None, modified_ms, revision: 9, eligible: true }
    }

    fn document(id: u64, category: Category, locations: Vec<Location>) -> IndexedDocument {
        IndexedDocument { id, category, hash: Some(format!("hash-{id}")),
            canonical_uri: locations[0].uri.clone(), locations }
    }

    fn edge(parent: &str, child: &str, label: &str) -> FolderEdge {
        FolderEdge { parent: parent.into(), child: child.into(), label: Some(label.into()) }
    }

    fn fixture() -> Catalog {
        Catalog {
            generation: 2,
            documents: vec![
                document(3, Category::Books, vec![
                    loc("outside", "Zoo.epub", 10),
                    loc("scoped-1", "Local Book.epub", 100),
                    Location { mime_hint: Some("application/epub+zip".into()), ..loc("scoped-2", "Design Guide.epub", 50) },
                ]),
                document(7, Category::Documents, vec![loc("scope-note", "a Note.rtf", 10)]),
                document(9, Category::Documents, vec![loc("scope-other", "A note.RTF", 0)]),
            ],
            roots: vec![Root {
                uri: "root-grant".into(), title: "Library drive".into(), accessible: true,
                members: ["scoped-1", "scoped-2", "scope-note"].map(String::from).into(),
                hierarchy: Some(FolderSnapshot {
                    generation: 11, root_folder: "opaque-root".into(), previous_complete: true,
                    links: vec![
                        edge("opaque-root", "opaque-child", "Reports"),
                        edge("opaque-root", "empty", "Empty"),
                        edge("opaque-child", "opaque-root", "Back above"),
                    ],
                    parents_by_location: BTreeMap::from([
                        ("scoped-1".into(), vec!["opaque-root".into()]),
                        ("scoped-2".into(), vec!["opaque-child".into()]),
                        ("scope-note".into(), vec!["opaque-child".into()]),
                        // Listed in the previous snapshot, but no longer a live member.
                        ("scope-other".into(), vec!["empty".into()]),
                    ]),
                }),
            }],
        }
    }

    #[test]
    fn indexed_documents_wait_for_saved_type_filters() {
        fn document_ids(home: &Home) -> Vec<u64> {
            let mut items = Vec::new();
            match home.tab {
                Tab::Library => home.document_items(&mut items, None, &home.library),
                Tab::Folders => home.folder_items(&mut items),
                Tab::Recents => unreachable!(),
            }
            items.iter().filter_map(|item| match item {
                Item::Documents(hits) => Some(hits.iter()),
                _ => None,
            }).flatten().map(|&hit| home.catalog.row(hit).doc.id).collect()
        }

        let mut home = Home::default();
        home.replace_catalog(fixture());
        home.set_load(Refresh::Library, Load::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        assert_eq!(document_ids(&home), [7, 3, 9]);
        let book = OpenLocation { id: 3, catalog_generation: 2, revision: 9,
            expected_hash: Some("hash-3".into()), uri: "outside".into(), mime_hint: None };
        home.filter_status(FilterStatus::Loading);
        assert!(document_ids(&home).is_empty(), "cached Library rows escaped during settings load");
        assert!(home.reduce(HomeAction::OpenDocument(book.clone())).is_none());

        home.reduce(HomeAction::SelectTab(Tab::Folders));
        home.reduce(HomeAction::EnterRoot("root-grant".into()));
        {
            let mut items = Vec::new();
            home.folder_items(&mut items);
            assert!(items.iter().any(|i| matches!(i, Item::Child { edge, .. } if edge.child == "opaque-child")));
            assert!(items.iter().any(|i| matches!(i, Item::Text("Loading documents"))));
            assert!(!items.iter().any(|i| matches!(i, Item::Documents(_))));
        }
        home.reduce(HomeAction::EnterChild { root: "root-grant".into(), generation: 11,
            parent: "opaque-root".into(), child: "opaque-child".into() });
        assert!(document_ids(&home).is_empty());
        assert!(home.hits[1].borrow().is_none());

        home.set_hidden_types(Category::Books.bit());
        home.filter_status(FilterStatus::Ready);
        assert_eq!(document_ids(&home), [7]);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        assert_eq!(document_ids(&home), [7, 9]);
        assert!(home.reduce(HomeAction::OpenDocument(book)).is_none());
        let note = OpenLocation { id: 7, catalog_generation: 2, revision: 9,
            expected_hash: Some("hash-7".into()), uri: "scope-note".into(), mime_hint: None };
        assert_eq!(home.reduce(HomeAction::OpenDocument(note.clone())), Some(HomeEffect::OpenDocument(note)));
    }

    #[test]
    fn empty_indexed_library_recovers_each_filter_without_changing_the_other() {
        for (width, height) in [(280, 480), (440, 900)] {
            for (text, hidden) in [("missing", 0), ("", Category::Books.bit()), ("missing", Category::Books.bit()), ("", 0)] {
                let mut home = Home::session(true);
                home.indexed = Some(IndexedPages::default());
                home.reduce(HomeAction::SelectTab(Tab::Library));
                home.set_hidden_types(hidden);
                home.reduce(HomeAction::SetQuery(text.into()));
                let loading = home.scene(width, height, 1.0, &[]);
                let key = loading.page_query.clone().unwrap();
                assert!(!labels(&loading).contains(&"No matches"));
                home.finish_indexed_page(key, Ok(Page { generation: 9, labels: vec![], more: false }));
                let empty = home.scene(width, height, 1.0, &[]);
                let filtered = !text.is_empty() || hidden != 0;
                let message = if filtered { "No matches" } else { "No documents found" };
                let (_, card) = empty.parts.split_at(empty.parts.iter().position(|p| p.label == message).unwrap());
                let clear = card.iter().find(|p| p.label == "Clear search").and_then(|p| p.action);
                let all = card.iter().find(|p| p.label == "Show all types").and_then(|p| p.action);
                assert_eq!(clear.is_some(), !text.is_empty());
                assert_eq!(all.is_some(), hidden != 0);
                if let Some(all) = all {
                    assert!(matches!(home.activate(&empty, all), Some(HomeEffect::StoreHiddenTypes(0))));
                    let next = home.scene(width, height, 1.0, &[]);
                    let query = next.page_query.as_ref().unwrap();
                    assert_eq!((&*query.text, query.hidden), (text, 0));
                    assert!(labels(&next).contains(&"Loading documents"));
                    assert!(home.activate(&empty, all).is_none());
                } else if let Some(clear) = clear {
                    home.activate(&empty, clear);
                    let next = home.scene(width, height, 1.0, &[]);
                    assert!(next.page_query.unwrap().text.is_empty());
                }
            }
        }
    }

    #[test]
    fn adjacent_indexed_read_keeps_displayed_rows_through_failure_and_retry() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.set_load(Refresh::Library, Load::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let first = draw(&home).page_query.unwrap();
        let rows = |label: &str, more| Ok(Page { generation: 7, labels: vec![label.into()], more });
        home.finish_indexed_page(first.clone(), rows("First.rtf", true));
        let displayed = draw(&home);
        home.activate(&displayed, control(&displayed, "Next results"));
        let loading = draw(&home);
        let next = loading.page_query.clone().unwrap();
        assert_eq!(next.offset, first.limit);
        assert!(labels(&loading).contains(&"First.rtf"));
        assert!(labels(&loading).contains(&"Loading more documents"));
        home.finish_indexed_page(next.clone(), Err(()));
        let failed = draw(&home);
        assert!(labels(&failed).contains(&"First.rtf"));
        let retry = control(&failed, "Retry loading more documents");
        assert!(matches!(home.activate(&failed, retry), Some(HomeEffect::Refresh(_))));
        assert_eq!(home.activate(&failed, retry), None);

        home.finish_indexed_page(next, rows("Second.rtf", false));
        let second = draw(&home);
        assert!(!labels(&second).contains(&"First.rtf"));
        home.activate(&second, control(&second, "Previous results"));
        let earlier = draw(&home);
        assert!(labels(&earlier).contains(&"Second.rtf"));
        home.finish_indexed_page(first, Err(()));
        let failed = draw(&home);
        assert!(labels(&failed).contains(&"Retry earlier documents"));
        home.reduce(HomeAction::SetQuery("changed".into()));
        let filtered = draw(&home);
        assert!(!labels(&filtered).contains(&"Second.rtf"));
        assert!(!labels(&filtered).contains(&"Retry earlier documents"));
    }

    #[test]
    fn result_clear_belongs_to_the_settled_query_not_the_header_or_a_later_edit() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.reduce(HomeAction::SetQuery("old".into()));

        for replacement in ["new", "new "] {
            let loading = draw(&home);
            let query = loading.page_query.unwrap();
            home.finish_indexed_page(query, Ok(Page { generation: 1, labels: Vec::new(), more: false }));
            let empty = draw(&home);
            let mut clears = empty.parts.iter().filter(|p| p.label == "Clear search")
                .map(|p| p.action.expect("a clear action"));
            let header = clears.next().unwrap();
            let card = clears.next().unwrap();
            assert!(clears.next().is_none());
            let (editor, header_action) = empty.search_control(header).unwrap();
            assert!(matches!(header_action, HomeAction::SetQuery(value) if value.is_empty()));
            assert!(matches!(empty.search_control(card), Some((id, HomeAction::ClearResultSearch)) if id == editor));
            let effect = home.activate_with_query(&empty, card, Some((editor, replacement.into())));
            if replacement == "new" {
                assert_eq!(effect, None, "the old card must not clear newer input");
                assert_eq!(home.library.text, "new");
            } else {
                assert_eq!(effect, Some(HomeEffect::ClearResultField(editor)));
                assert!(home.library.text.is_empty());
            }
            assert_eq!(home.activate(&empty, card), None, "the retired action cannot be replayed");
        }
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn initial_indexed_failure_offers_results_retry_without_a_document() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.set_load(Refresh::Library, Load::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let query = draw(&home).page_query.unwrap();
        home.finish_indexed_page(query.clone(), Err(()));
        let failed = draw(&home);
        let status = &failed.parts[failed.polite_status.expect("initial failure is a polite status")];
        assert!(status.action.is_none());
        assert_eq!(status.label, "Library results couldn't be updated.");
        let action = control(&failed, "Retry library results");
        failed.with_node(|root| {
            let Content::Frame { children: groups } = &root.content else { panic!("Home root") };
            let Content::Frame { children } = &groups[0].content else { panic!("content") };
            let retry = children.iter().find(|n| n.content.button_action() == Some((action, true))).unwrap();
            assert_eq!(retry.content.button_caption(), Some("Retry"));
            assert_eq!(retry.content.button_name(), Some("Retry library results"));
            #[cfg(target_os = "android")]
            assert_eq!(children.iter().filter(|n| matches!(n.content,
                Content::AndroidPoliteStatus { text: "Library results couldn't be updated." })).count(), 1);
            #[cfg(not(target_os = "android"))]
            assert!(children.iter().any(|n| matches!(n.content, Content::Text { text: "Library results couldn't be updated." })));
        });
        let Some(HomeEffect::Refresh(request)) = home.activate(&failed, action) else { panic!("results retry") };
        assert_eq!(request.target, Refresh::Library);
        assert!(home.finish_refresh(request, Load::Ready));
        assert!(home.activate(&failed, action).is_none());
        home.finish_indexed_page(query, Ok(Page { generation: 4, labels: vec!["Ready.rtf".into()], more: false }));
        let loaded = draw(&home);
        assert!(labels(&loaded).contains(&"Ready.rtf"));
        assert!(!labels(&loaded).contains(&"Retry library results"));
        assert!(loaded.polite_status.is_none());
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn indexed_retry_caption_and_accessible_name_match_the_stock_edge() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.set_load(Refresh::Library, Load::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let first = draw(&home).page_query.unwrap();
        let page = || Ok(Page { generation: 3, labels: vec!["Same.rtf".into()], more: true });
        home.finish_indexed_page(first.clone(), page());
        let first_rows = draw(&home);
        home.activate(&first_rows, control(&first_rows, "Next results"));
        let next = draw(&home).page_query.unwrap();
        for (request, index, name) in [(next.clone(), 1, "Retry loading more documents"),
                                      (first, 0, "Retry earlier documents")] {
            home.finish_indexed_page(request, Err(()));
            let offered = draw(&home);
            let id = control(&offered, name);
            offered.with_node(|root| {
                let Content::Frame { children: groups } = &root.content else { panic!("Home root") };
                let Content::Frame { children } = &groups[0].content else { panic!("content") };
                let Content::Frame { children: slots } = &children.last().unwrap().content else { panic!("pager") };
                let button = &slots[index].content;
                assert_eq!(button.button_caption(), Some("Retry"));
                assert_eq!(button.button_name(), Some(name));
                assert_eq!(button.button_action(), Some((id, true)));
                assert_ne!(slots[1 - index].content.button_action(), Some((id, true)));
            });
            assert!(matches!(home.activate(&offered, id), Some(HomeEffect::Refresh(_))));
            assert!(home.activate(&offered, id).is_none());
            if index == 1 {
                home.finish_indexed_page(next.clone(), page());
                let second_rows = draw(&home);
                home.activate(&second_rows, control(&second_rows, "Previous results"));
            }
        }
    }

    #[test]
    fn indexed_document_cards_follow_compact_library_spacing_without_clipping_the_pager() {
        // The landscape fixture is 421dpi; the two horizontal insets round independently.
        // The second density would produce the wrong side inset if rounded as a single 16dp.
        for (width, height, density, font, side, card, gap) in [
            (947, 632, 421.0 / 160.0, 2.0, 42, 253, 42),
            (401, 900, 1.25, 1.0, 21, 120, 20),
            (24, 28, 2.0, 2.0, 0, 12, 32),
        ] {
            for direction in [LayoutDirection::LeftToRight, LayoutDirection::RightToLeft] {
                let mut home = Home::session(true);
                home.indexed = Some(IndexedPages::default());
                home.reduce(HomeAction::SelectTab(Tab::Library));
                let draw = |h: &Home| h.window_scene(width, height, density, font, direction, &[]);
                let query = draw(&home).page_query.unwrap();
                let limit = query.limit;
                home.finish_indexed_page(query, Ok(Page {
                    generation: 5, labels: (0..limit).map(|_| "Same.pptx".into()).collect(), more: true,
                }));
                let ready = draw(&home);
                let docs: Vec<_> = ready.parts.iter().filter(|p| p.label == "Same.pptx").collect();
                assert_eq!(docs.len(), limit);
                let (pager, _, next) = ready.pager.unwrap();
                assert!(next && pager.bottom <= ready.dock.unwrap().1);
                for doc in &docs {
                    assert_eq!((doc.bounds.left, doc.bounds.right), (side, width as i32 - side));
                    assert_eq!(doc.bounds.bottom - doc.bounds.top, card);
                    assert!(doc.bounds.bottom <= pager.top);
                }
                for pair in docs.windows(2) { assert_eq!(pair[1].bounds.top - pair[0].bounds.bottom, gap); }
                assert_eq!(home.activate(&ready, docs.last().unwrap().action.unwrap()),
                    Some(HomeEffect::OpenIndexed(IndexedRow { generation: 5, index: limit - 1, document_id: 0 })));
            }
        }
    }

    #[test]
    fn compact_library_spans_follow_title_size_and_logical_reading_order() {
        // 320dp per cell, plus 2*10dp collection padding and 4*6dp decoration.
        for (width, font, two) in [(683, 1.0, false), (684, 1.0, true),
            (685, 1.0, true), (685, 2.0, false), (1401, 2.0, true)] {
            for direction in [LayoutDirection::LeftToRight, LayoutDirection::RightToLeft] {
                let mut home = Home::session(true);
                home.indexed = Some(IndexedPages::default());
                home.reduce(HomeAction::SelectTab(Tab::Library));
                let draw = |home: &Home| home.window_scene(width, 1080, 1.0, font, direction, &[]);
                let key = draw(&home).page_query.unwrap();
                assert!(key.limit >= 3);
                home.finish_indexed_page(key, Ok(Page { generation: 3, more: false,
                    labels: vec!["First".into(), "Second".into(), "Third".into()] }));
                let ready = draw(&home);
                let rect = |s| ready.parts.iter().find(|p| p.label == s).unwrap().bounds;
                let (a, b, c) = (rect("First"), rect("Second"), rect("Third"));
                if two {
                    assert_eq!((a.top, a.bottom), (b.top, b.bottom));
                    // The stock vertical grid assigns the spare pixel to the physical right
                    // column. RTL swaps the items, not the width of that column.
                    let (left, right) = if direction == LayoutDirection::LeftToRight { (a, b) } else { (b, a) };
                    let expected = match width {
                        684 => (16, 336, 348, 668),
                        685 => (16, 336, 348, 669),
                        1401 => (16, 694, 706, 1385),
                        _ => unreachable!(),
                    };
                    assert_eq!((left.left, left.right, right.left, right.right), expected,
                        "stock column edges at {width}px in {direction:?}");
                    assert_eq!((a.left - b.right).max(b.left - a.right), 12);
                    assert_eq!((c.left, c.right), (a.left, a.right));
                    assert_eq!(c.top - a.bottom, 16);
                } else {
                    assert_eq!((a.left, a.right), (b.left, b.right));
                    assert_eq!(b.top - a.bottom, 16);
                }
                assert_eq!(home.activate(&ready, control(&ready, "Second")),
                    Some(HomeEffect::OpenIndexed(IndexedRow { generation: 3, index: 1, document_id: 0 })));
            }
        }
    }

    #[test]
    fn indexed_recovery_uses_the_original_directional_pager_slots() {
        for (w, h) in [(280, 480), (440, 900)] {
            for direction in [LayoutDirection::LeftToRight, LayoutDirection::RightToLeft] {
                let mut home = Home::session(true);
                home.indexed = Some(IndexedPages::default());
                home.set_load(Refresh::Library, Load::Ready);
                home.reduce(HomeAction::SelectTab(Tab::Library));
                let draw = |home: &Home| home.window_scene(w, h, 1.0, 1.0, direction, &[]);
                let first = draw(&home).page_query.unwrap();
                let page = |name: &str| {
                    let mut labels = vec![PageLabel::from(name)];
                    labels.extend((1..first.limit).map(|i| PageLabel::from(format!("Row {i}").as_str())));
                    Ok(Page { generation: 3, labels, more: true })
                };
                home.finish_indexed_page(first.clone(), page("First.rtf"));
                let start = draw(&home);
                home.activate(&start, control(&start, "Next results"));
                let append = draw(&home);
                let next = append.page_query.clone().unwrap();
                let (after, previous, more) = append.pager.expect("append status belongs to pager");
                assert!(!previous && more);
                let row = append.parts.iter().find(|p| p.label == "First.rtf").unwrap();
                assert!(row.bounds.bottom <= after.top);
                let next_limit = next.limit;
                home.finish_indexed_page(next, page("Middle.rtf"));
                let middle = draw(&home);
                home.activate(&middle, control(&middle, "Previous results"));
                let pending = draw(&home);
                assert!(labels(&pending).contains(&"Middle.rtf"));
                assert!(!labels(&pending).contains(&"Loading earlier documents"));
                home.finish_indexed_page(first, Err(()));
                let retry = draw(&home);
                let (before, previous, more) = retry.pager.expect("prepend retry belongs to pager");
                assert!(previous && more);
                let row = retry.parts.iter().find(|p| p.label == "Middle.rtf").unwrap();
                assert!(before.bottom <= row.bounds.top);
                let slots = &retry.parts[retry.parts.len() - 2..];
                assert_eq!(slots[0].label, "Retry earlier documents");
                assert_eq!(slots[1].label, "Next results");
                assert_eq!(slots[0].bounds.left < slots[1].bounds.left,
                    direction == LayoutDirection::LeftToRight);
                let action = control(&retry, "Retry earlier documents");
                retry.with_node(|root| {
                    let Content::Frame { children: groups } = &root.content else { panic!("expected Home frame") };
                    let Content::Frame { children } = &groups[0].content else { panic!("expected content frame") };
                    let pager = children.last().unwrap();
                    let Content::Frame { children: slots } = &pager.content else { panic!("expected recovery pager frame") };
                    assert_eq!(pager.bounds, before);
                    assert_eq!(slots.len(), 2);
                    assert_eq!(slots[0].content.button_action(), Some((action, true)));
                    let (edge, _) = test_home_button(root, "Retry earlier documents").unwrap();
                    let (file, _) = test_home_button(root, "Middle.rtf").unwrap();
                    assert!(edge.bottom <= file.top);
                    let last = format!("Row {}", next_limit - 1);
                    let (last, _) = test_home_button(root, &last).unwrap();
                    assert!(last.bottom <= retry.dock.unwrap().1);
                });
                assert!(matches!(home.activate(&retry, action), Some(HomeEffect::Refresh(_))));
                assert!(home.activate(&retry, action).is_none());
            }
        }
    }

    #[test]
    fn opening_a_retained_row_returns_to_its_displayed_page() {
        for fail in [false, true] {
            let mut home = Home::session(true);
            home.indexed = Some(IndexedPages::default());
            home.reduce(HomeAction::SelectTab(Tab::Library));
            let first = draw(&home).page_query.unwrap();
            home.finish_indexed_page(first.clone(), Ok(Page {
                generation: 4, labels: vec!["Selected.rtf".into()], more: true,
            }));
            let start = draw(&home);
            home.activate(&start, control(&start, "Next results"));
            let attempted = draw(&home).page_query.unwrap();
            assert_ne!(attempted, first);
            if fail { home.finish_indexed_page(attempted, Err(())); }
            let visible = draw(&home);
            assert_eq!(home.activate(&visible, control(&visible, "Selected.rtf")),
                Some(HomeEffect::OpenIndexed(IndexedRow { generation: 4, index: 0, document_id: 0 })));
            assert_eq!(draw(&home).page_query.as_ref(), Some(&first));
        }
    }

    #[test]
    fn indexed_reader_return_keeps_the_selected_item_across_capacity_changes() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let wide = draw(&home).page_query.unwrap();
        let documents = |start: usize, count: usize| (start..start + count)
            .map(|i| PageLabel::from(format!("Document {i}").as_str())).collect::<Vec<_>>();
        let rank = wide.limit - 1;
        home.finish_indexed_page(wide.clone(), Ok(Page {
            generation: 11, labels: documents(0, wide.limit), more: true,
        }));
        let rows = draw(&home);
        let label = format!("Document {rank}");
        assert_eq!(home.activate(&rows, control(&rows, &label)),
            Some(HomeEffect::OpenIndexed(IndexedRow { generation: 11, index: rank, document_id: 0 })));
        // A same-size Home frame on Back must not erase the selected item's rank.
        assert_eq!(draw(&home).page_query.unwrap(), wide);
        let (w, h, d) = (280, 480, 1.0);
        let narrow = home.scene(w, h, d, &[]).page_query.unwrap();
        assert!(narrow.limit < wide.limit);
        assert!(narrow.offset <= rank && rank < narrow.offset + narrow.limit);
        home.finish_indexed_page(narrow.clone(), Ok(Page {
            generation: 11, labels: documents(narrow.offset, narrow.limit), more: true,
        }));
        let restored = home.scene(w, h, d, &[]);
        assert!(labels(&restored).contains(&label.as_str()));

        // A new catalog at the first window may have reordered every document.
        assert_eq!(draw(&home).page_query.unwrap(), wide);
        home.finish_indexed_page(wide.clone(), Ok(Page {
            generation: 12, labels: documents(0, wide.limit), more: true,
        }));
        assert_eq!(home.scene(w, h, d, &[]).page_query.unwrap().offset, 0);
    }

    #[test]
    fn pending_search_delivers_the_selected_tab_without_activating_a_displaced_row() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let library = draw(&home);
        let editor = library.search.as_ref().unwrap().action;
        let recents = control(&library, "Recents");
        home.activate_with_query(&library, recents, Some((editor, "report".into())));
        assert_eq!(home.tab, Tab::Recents);
        assert!(!home.commit_search(editor, "late".into()));
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let key = draw(&home).page_query.unwrap();
        assert_eq!(key.text, "report");
        home.finish_indexed_page(key, Ok(Page { generation: 41, labels: vec!["Report.docx".into()], more: false }));
        let displayed = draw(&home);
        let field = displayed.search.as_ref().unwrap().action;
        let row = control(&displayed, "Report.docx");
        assert_eq!(home.activate_with_query(&displayed, row, Some((field, "invoice".into()))), None);
        let changed = draw(&home);
        assert_eq!(changed.page_query.as_ref().unwrap().text, "invoice");
        assert!(!labels(&changed).contains(&"Report.docx"));
        assert_eq!(home.activate_with_query(&displayed, recents, Some((editor, "obsolete".into()))), None);
        assert_eq!(home.tab, Tab::Library);
        assert_eq!(draw(&home).page_query.unwrap().text, "invoice");
    }

    #[test]
    fn pending_search_rejects_retired_bindings_and_preserves_the_tab_effect() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let old = draw(&home);
        let editor = old.search.as_ref().unwrap().action;
        let current = draw(&home);
        assert_eq!(home.activate_with_query(&old, control(&old, "Recents"), Some((editor, "stale".into()))), None);
        assert!(home.library.text.is_empty());
        home.resume_pending = true;
        assert_eq!(home.activate_with_query(&current, control(&current, "Recents"), Some((editor, "fresh".into()))),
            Some(HomeEffect::CancelResume));
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let new_visit = draw(&home);
        assert_eq!(home.activate_with_query(&new_visit, control(&new_visit, "Recents"), Some((editor, "late".into()))), None);
        assert_eq!(home.library.text, "fresh");
        assert_eq!(home.tab, Tab::Library);
    }

    #[test]
    #[cfg(feature = "managed-document-editor")]
    fn managed_filter_projects_stock_checkbox_roles_names_and_state() {
        fn collect(node: &Node<'_>, out: &mut Vec<(String, String, bool, bool, ActionId)>) {
            match &node.content {
                Content::Frame { children } => { for child in *children { collect(child, out); } }
                Content::CheckboxChip { chip } => out.push((chip.label.into(),
                    chip.accessible_name.unwrap_or_default().into(), chip.checked, chip.enabled, chip.action)),
                _ => {}
            }
        }
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.set_hidden_types(0b1010);
        home.reduce(HomeAction::ShowFilters);
        let scene = draw(&home);
        let mut chips = Vec::new();
        scene.with_node(|root| collect(root, &mut chips));
        assert_eq!(chips.len(), 4, "expected four native filter checkboxes");
        for (index, (label, name, checked, enabled, action)) in chips.iter().enumerate() {
            let category = Category::ALL[index];
            assert_eq!(label, category.title());
            assert_eq!(name, &format!("Library: {label}"));
            assert_eq!(*checked, 0b1010 & category.bit() == 0);
            assert!(*enabled);
            assert_eq!(*action, control(&scene, label));
        }
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn native_filter_pair_preserves_saved_exclusions_and_the_search_visit() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.filter_status(FilterStatus::Loading);
        let pending = draw(&home);
        home.activate(&pending, control(&pending, "Filter documents"));
        assert!(!home.menu_is(LibraryMenu::Filter));
        let books = Category::Books.bit();
        home.set_hidden_types(books);
        home.filter_status(FilterStatus::Ready);
        let loaded = draw(&home);
        let editor = loaded.search.as_ref().unwrap().action;
        home.activate_with_query(&loaded, control(&loaded, "Filter documents · 3/4"),
            Some((editor, "annual report".into())));

        // Each committed event is reduced and the retained Android tree is rebound.
        // Both updates must apply to the latest mask, not to the one at menu opening.
        let first = draw(&home);
        let documents = CheckboxChange { action: control(&first, "Documents"), checked: false };
        assert_eq!(home.commit_filter_change(&first, documents, None), Some(books | Category::Documents.bit()));
        let second = draw(&home);
        let slides = CheckboxChange { action: control(&second, "Presentations"), checked: false };
        let paired = books | Category::Documents.bit() | Category::Presentations.bit();
        assert_eq!(home.commit_filter_change(&second, slides, None), Some(paired));
        let done = draw(&home);
        assert_eq!(done.search.as_ref().unwrap().action, editor);
        assert_eq!(home.library.text, "annual report");
        home.activate(&done, control(&done, "Done with filters · 1/4"));
        assert!(!home.menu_is(LibraryMenu::Filter));

        let closed = draw(&home);
        home.activate(&closed, control(&closed, "Filter documents · 1/4"));
        let reopened = draw(&home);
        assert_eq!(home.commit_filter_change(&reopened, CheckboxChange { checked: true, ..slides }, None), None);
        assert_eq!(home.hidden, paired);
        assert_eq!(reopened.search.as_ref().unwrap().action, editor);
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn header_actions_do_not_outlive_the_edit_they_display() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.filter_status(FilterStatus::Ready);
        let editor = home.editor;
        let draw = |home: &Home| home.window_scene_with_search(360, 720, 1.0, 1.0,
            LayoutDirection::LeftToRight, &[], Some(editor));
        let empty = draw(&home);
        let close = control(&empty, "Close search");
        assert!(empty.superseded_search_header(editor, close, true));
        assert!(!empty.superseded_search_header(editor, close, false));
        assert!(home.commit_search(editor, "report".into()));
        let typed = draw(&home);
        let clear = control(&typed, "Clear search");
        assert!(!typed.superseded_search_header(editor, clear, false)); // selection/focus alone
        assert!(typed.superseded_search_header(editor, clear, true)); // even report -> reports -> report
        let sort = control(&typed, "Sort documents · Recently modified");
        assert!(!typed.superseded_search_header(editor, sort, true));
        assert!(!typed.superseded_search_header(editor, close, true)); // retired scene action
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn escape_and_refocus_before_the_wake_retire_only_the_old_back_claim() {
        let mut editing = SearchEditing::default();
        assert!(editing.observe(true, false));
        let first = editing.back.unwrap();
        // Both inputs occurred in the same retained Editable before the wake ran.
        assert!(editing.observe(true, true));
        let next = editing.back.unwrap();
        assert_ne!(first, next);
        assert!(!editing.begin_dismissal(Some(first)));
        assert!(editing.active);
        assert!(!editing.observe(true, false));
        assert_eq!(editing.back, Some(next));
        assert!(editing.begin_dismissal(Some(next)));
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn a_back_claim_may_only_dismiss_its_own_search_visit() {
        let mut editing = SearchEditing::default();
        // A menu before the editor's posted focus request still cancels that request.
        assert!(editing.begin_dismissal(None));
        assert!(editing.set(true));
        let first = editing.back.unwrap();
        assert!(editing.begin_dismissal(Some(first)));
        assert!(!editing.active && editing.back.is_none());
        assert!(!editing.begin_dismissal(Some(first)));
        assert!(editing.set(true));
        let next = editing.back.unwrap();
        assert_ne!(first, next);
        assert!(!editing.begin_dismissal(Some(first)));
        assert!(editing.active && editing.back == Some(next));
        assert!(editing.begin_dismissal(Some(next)));
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn retained_search_releases_back_and_close_until_a_new_editing_visit() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.filter_status(FilterStatus::Ready);
        let editor = home.editor;
        let mut visit = SearchEditing::default();
        let render = |home: &Home, visit: &SearchEditing| home.window_scene_with_search(
            360, 720, 1.0, 1.0, LayoutDirection::LeftToRight, &[], visit.active.then_some(editor));
        assert!(visit.back.is_none());
        assert!(visit.set(true));
        let first = visit.back.unwrap();
        let editing = render(&home, &visit);
        assert!(labels(&editing).contains(&"Close search"));
        assert!(!visit.set(true)); // another query or a traversal within this editing visit
        assert_eq!(visit.back, Some(first));
        assert_eq!(home.activate(&editing, control(&editing, "Filter documents")),
            Some(HomeEffect::DismissSearchKeyboard(editor)));
        assert!(visit.set(false));
        let filter = render(&home, &visit);
        let menu = home.menu_back_owner(&filter).unwrap();
        assert_ne!(menu, first);
        assert!(filter.search_bounds(editor).is_some());
        assert!(!labels(&filter).contains(&"Close search"));
        assert!(home.dismiss_menu_if_current(&filter, menu));
        assert!(home.menu_back_owner(&render(&home, &visit)).is_none());
        assert!(visit.back.is_none());
        assert!(!visit.set(false)); // pending dirty text from before the menu
        assert!(visit.set(true));
        assert_ne!(visit.back.unwrap(), first);
        assert!(labels(&render(&home, &visit)).contains(&"Close search"));
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn opening_type_menus_releases_only_their_search_editor() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.filter_status(FilterStatus::Loading);
        let pending = draw(&home);
        assert_eq!(home.activate(&pending, control(&pending, "Filter documents")), None);
        home.filter_status(FilterStatus::Ready);
        let library = draw(&home);
        let editor = library.search.as_ref().unwrap().action;
        let filter = control(&library, "Filter documents");
        let opened = home.activate_with_query(&library, filter, Some((editor, "annual report".into())));
        assert_eq!(opened, Some(HomeEffect::DismissSearchKeyboard(editor)));
        assert_eq!(home.activate(&library, filter), None);
        let filters = draw(&home);
        let switched = home.activate(&filters, control(&filters, "Sort documents · Recently modified"));
        assert_eq!(switched, Some(HomeEffect::DismissSearchKeyboard(editor)));
        let sorts = draw(&home);
        assert_eq!(home.activate(&sorts, control(&sorts, "Done sorting")), None);
        assert_eq!(home.library.text, "annual report");
        assert_eq!(draw(&home).search.as_ref().unwrap().action, editor);
    }

    #[test]
    fn pending_search_keeps_current_filter_and_sort_commands() {
        for tab in [Tab::Library, Tab::Folders] {
            let mut home = Home::session(true);
            home.replace_catalog(fixture());
            home.reduce(HomeAction::SelectTab(tab));
            if tab == Tab::Folders { home.reduce(HomeAction::EnterRoot("root-grant".into())); }
            let before = draw(&home);
            let editor = before.search.as_ref().unwrap().action;
            home.activate_with_query(&before, control(&before, "Filter documents"), Some((editor, "a".into())));
            assert!(home.menu_is(LibraryMenu::Filter));
            let filters = draw(&home);
            let edit = || Some((editor, "ab".to_owned()));
            #[cfg(feature = "managed-document-editor")]
            {
                let action = control(&filters, "Books");
                let change = CheckboxChange { action, checked: false };
                assert_eq!(home.activate(&filters, action), None);
                assert_eq!(home.hidden, 0);
                assert_eq!(home.commit_filter_change(&filters, CheckboxChange { checked: true, ..change }, None), None);
                assert_eq!(home.commit_filter_change(&filters,
                    CheckboxChange { action: control(&filters, "Recents"), checked: false }, edit()), None);
                assert_eq!(home.commit_filter_change(&filters, change, Some((action, "wrong".into()))), None);
                assert_eq!(home.commit_filter_change(&filters, change, edit()), Some(Category::Books.bit()));
                assert_eq!(home.commit_filter_change(&filters, change, edit()), None);
                assert!(home.menu_is(LibraryMenu::Filter));
                let current = draw(&home);
                assert_eq!(home.commit_filter_change(&current, CheckboxChange { checked: true, ..change }, None), None);
                assert_eq!(home.commit_filter_change(&current,
                    CheckboxChange { action: control(&current, "Books"), checked: true }, None), Some(0));
                let current = draw(&home);
                assert_eq!(home.commit_filter_change(&current,
                    CheckboxChange { action: control(&current, "Books"), checked: false }, None), Some(Category::Books.bit()));
            }
            #[cfg(not(feature = "managed-document-editor"))]
            {
                let toggle = control(&filters, "Hide Books");
                assert_eq!(home.activate_with_query(&filters, toggle, edit()),
                    Some(HomeEffect::StoreHiddenTypes(Category::Books.bit())));
                assert_eq!(home.activate_with_query(&filters, toggle, edit()), None);
            }
            assert_eq!(if tab == Tab::Library { &home.library.text } else { &home.folder.text }, "ab");
            assert_eq!(home.hidden, Category::Books.bit());

            let updated = draw(&home);
            home.activate_with_query(&updated, control(&updated, "Sort documents · Recently modified"),
                Some((editor, "abc".into())));
            assert!(home.menu_is(LibraryMenu::Sort));
            let sorts = draw(&home);
            home.activate_with_query(&sorts, control(&sorts, "Name A–Z"), Some((editor, "abcd".into())));
            let query = if tab == Tab::Library { &home.library } else { &home.folder };
            assert_eq!((query.text.as_str(), query.sort), ("abcd", Sort::NameAsc));
            assert!(home.open_menu.is_none());
        }
    }

    #[test]
    fn pending_search_padding_preserves_a_current_indexed_row() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.reduce(HomeAction::SetQuery("report".into()));
        let key = draw(&home).page_query.unwrap();
        home.finish_indexed_page(key, Ok(Page { generation: 17, labels: vec!["Report.docx".into()], more: false }));
        let scene = draw(&home);
        let editor = scene.search.as_ref().unwrap().action;
        let row = control(&scene, "Report.docx");
        assert_eq!(home.activate_with_query(&scene, row, Some((editor, "report ".into()))),
            Some(HomeEffect::OpenIndexed(IndexedRow { generation: 17, index: 0, document_id: 0 })));
        assert_eq!(draw(&home).search.unwrap().value, "report ");
    }

    #[test]
    fn confirming_current_sort_keeps_results_and_search_return_position() {
        fn second_page(home: &mut Home) -> PageQuery {
            let first = draw(home).page_query.unwrap();
            home.finish_indexed_page(first, Ok(Page { generation: 7, labels: vec!["First".into()], more: true }));
            let shown = draw(home);
            home.activate(&shown, control(&shown, "Next results"));
            let second = draw(home).page_query.unwrap();
            assert_eq!(second.offset, second.limit);
            home.finish_indexed_page(second.clone(), Ok(Page { generation: 7, labels: vec!["Second".into()], more: false }));
            second
        }

        for change_sort in [false, true] {
            let mut home = Home::session(true);
            home.indexed = Some(IndexedPages::default());
            home.reduce(HomeAction::SelectTab(Tab::Library));
            let browse = second_page(&mut home);
            let editor = draw(&home).search.unwrap().action;
            assert!(home.commit_search(editor, "report".into()));
            let matches = second_page(&mut home);
            let listing = draw(&home);
            home.activate(&listing, control(&listing, "Sort documents · Recently modified"));
            let menu = draw(&home);
            let back = home.menu_back_owner(&menu).unwrap();
            let choice = control(&menu, if change_sort { "Name A–Z" } else { "Recently modified (selected)" });
            home.activate(&menu, choice);
            let result = draw(&home);
            assert!(!home.dismiss_menu_if_current(&result, back));
            let requested = result.page_query.as_ref().unwrap();
            if change_sort {
                assert_eq!((requested.sort, requested.offset), (Sort::NameAsc, 0));
            } else {
                assert_eq!(requested, &matches);
                assert!(labels(&result).contains(&"Second"));
            }
            assert_eq!(result.search.as_ref().unwrap().action, editor);
            home.activate(&result, control(&result, "Clear search"));
            let returned = draw(&home).page_query.unwrap();
            if change_sort {
                assert_eq!((returned.sort, returned.offset), (Sort::NameAsc, 0));
            } else {
                assert_eq!(returned, browse);
            }
        }
    }

    #[test]
    fn library_tab_action_controls_where_clearing_search_returns() {
        for reselect in [false, true] {
            let mut home = Home::session(true);
            home.indexed = Some(IndexedPages::default());
            home.reduce(HomeAction::SelectTab(Tab::Library));
            let first = draw(&home).page_query.unwrap();
            let rows = |name: &str, more| Ok(Page { generation: 7, labels: vec![name.into()], more });
            home.finish_indexed_page(first.clone(), rows("First.rtf", true));
            let scene = draw(&home);
            home.activate(&scene, control(&scene, "Next results"));
            let second = draw(&home).page_query.unwrap();
            assert_eq!(second.offset, first.limit);
            home.finish_indexed_page(second.clone(), rows("Second.rtf", false));

            // The editor and dock can deliver the first edit and tab action together.
            let scene = draw(&home);
            let editor = scene.search.as_ref().unwrap().action;
            let tab = control(&scene, if reselect { "Library (selected)" } else { "Folders" });
            home.activate_with_query(&scene, tab, Some((editor, "report".into())));
            if !reselect {
                let folders = draw(&home);
                home.activate(&folders, control(&folders, "Library"));
            }
            let search = draw(&home);
            assert_eq!(search.page_query.as_ref().unwrap().text, "report");
            home.activate(&search, control(&search, "Clear search"));
            let restored = draw(&home).page_query.unwrap();
            let (expected, label) = if reselect { (first, "First.rtf") } else { (second, "Second.rtf") };
            assert_eq!(restored, expected, "reselect={reselect}");
            home.finish_indexed_page(restored, rows(label, reselect));
            assert!(labels(&draw(&home)).contains(&label));
        }
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn reselecting_library_dismisses_only_its_current_search_keyboard() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let scene = draw(&home);
        let editor = scene.search.as_ref().unwrap().action;
        let select = control(&scene, "Library (selected)");
        let effect = home.activate_with_query(&scene, select, Some((editor, "report".into())));
        assert_eq!(effect, Some(HomeEffect::DismissSearchKeyboard(editor)));
        let current = draw(&home);
        let field = current.search.as_ref().unwrap();
        assert_eq!((field.action, field.value.as_str()), (editor, "report"));
        assert_eq!(home.activate(&scene, select), None);
        home.resume_pending = true;
        assert_eq!(home.activate(&current, control(&current, "Library (selected)")),
            Some(HomeEffect::CancelResume));
    }

    #[test]
    fn indexed_query_padding_preserves_the_active_page_and_raw_editor_value() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.reduce(HomeAction::SetQuery("report".into()));
        let key = draw(&home).page_query.unwrap();
        home.finish_indexed_page(key.clone(), Ok(Page {
            generation: 23, labels: vec!["Report.docx".into()], more: false,
        }));

        for text in ["report ", "\u{a0}report\u{a0}", "\u{1c}report\u{1f}"] {
            home.reduce(HomeAction::SetQuery(text.into()));
            let scene = draw(&home);
            assert_eq!(scene.search.as_ref().unwrap().value, text);
            assert_eq!(scene.page_query.as_ref(), Some(&key));
            let row = control(&scene, "Report.docx");
            assert_eq!(home.activate(&scene, row),
                Some(HomeEffect::OpenIndexed(IndexedRow { generation: 23, index: 0, document_id: 0 })));
        }
        home.reduce(HomeAction::SetQuery("report\u{85}".into()));
        let changed = draw(&home);
        assert_ne!(changed.page_query.as_ref(), Some(&key));
        assert!(!labels(&changed).contains(&"Report.docx"));
    }

    #[test]
    fn indexed_query_controls_belong_to_the_visible_search_activation() {
        for (width, height) in [(280, 480), (440, 900)] {
            for direction in [LayoutDirection::LeftToRight, LayoutDirection::RightToLeft] {
                let mut home = Home::session(true);
                home.reduce(HomeAction::SelectTab(Tab::Library));
                let draw = |home: &Home, field| home.window_scene_with_search(width, height, 1.0, 1.0,
                    direction, &[], field);
                let launcher = draw(&home, None);
                assert!(!labels(&launcher).contains(&"Close search"));
                let Some(HomeEffect::EditSearch { editor, .. }) =
                    home.activate(&launcher, control(&launcher, "Find documents")) else { panic!("search action"); };
                let editing = draw(&home, Some(editor));
                let close = control(&editing, "Close search");
                assert!(matches!(editing.search_control(close), Some((id, HomeAction::CloseSearch)) if id == editor));
                let bounds = editing.search_bounds(editor).unwrap();
                assert!(bounds.left >= 0 && bounds.right <= width as i32);
                assert!(home.commit_search(editor, "Report".into()));
                let typed = draw(&home, Some(editor));
                assert!(!labels(&typed).contains(&"Close search"));
                assert!(typed.search_control(close).is_none());
                assert!(matches!(typed.search_control(control(&typed, "Clear search")),
                    Some((id, HomeAction::SetQuery(value))) if id == editor && value.is_empty()));
                home.reduce(HomeAction::SelectTab(Tab::Recents));
                home.reduce(HomeAction::SelectTab(Tab::Library));
                let returned = draw(&home, Some(editor));
                assert!(returned.search_bounds(editor).is_none());
                assert!(!home.commit_search(editor, "late".into()));
                assert_eq!(returned.search.unwrap().value, "Report");
            }
        }
    }

    #[test]
    fn indexed_actions_belong_to_the_rendered_row_and_visit() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let first = draw(&home).page_query.unwrap();
        home.finish_indexed_page(first.clone(), Ok(Page {
            generation: 11, labels: [71, 82].into_iter().map(|document_id| PageLabel { document_id, caption: "Report".into(), name: "Report, Spreadsheet".into() }).collect(), more: false,
        }));
        let current = draw(&home);
        let rows: Vec<_> = current.parts.iter().filter(|p| p.label == "Report").map(|p| p.action.unwrap()).collect();
        assert_eq!(rows.len(), 2);
        #[cfg(feature = "managed-document-editor")]
        current.with_node(|root| {
            let Content::Frame { children } = root.content else { panic!("missing home frame") };
            let Content::Frame { children } = children[0].content else { panic!("missing content group") };
            let mut seen = Vec::new();
            for child in children {
                if let Content::Presented(native_ui::dsl::ControlPresentation::NamedButton(b)) = child.content
                    && b.caption() == "Report" {
                    assert_eq!(b.name(), "Report, Spreadsheet");
                    seen.push(b.action());
                }
            }
            assert_eq!(seen, rows);
        });

        assert_eq!(home.activate(&current, rows[1]), Some(HomeEffect::OpenIndexed(IndexedRow { generation: 11, index: 1, document_id: 82 })));
        assert!(home.activate(&current, rows[0]).is_none());
        home.finish_indexed_page(first, Err(()));
        let failed = draw(&home);
        assert!(home.activate(&failed, rows[1]).is_none());
        assert!(home.reduce(HomeAction::OpenIndexed(IndexedRow { generation: 11, index: 1, document_id: 82 })).is_none());
    }

    #[test]
    fn a_captured_row_cannot_select_the_same_slot_in_another_settled_page() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let first = draw(&home).page_query.unwrap();
        let page = |document_id, more| Page { generation: 27, labels: vec![PageLabel { document_id, .."Minutes".into() }], more };
        home.finish_indexed_page(first.clone(), Ok(page(71_i64, true)));
        let original = draw(&home);
        let selected = original.actions.iter().find(|a| matches!(a, HomeAction::OpenIndexed(_))).unwrap().clone();
        home.reduce(HomeAction::Page(1));
        let next = draw(&home).page_query.unwrap();
        assert_eq!(next.offset, first.limit);
        home.finish_indexed_page(next, Ok(page(92, false)));
        let current = draw(&home);
        let replacement = control(&current, "Minutes");
        // A saved adapter action is not a new scene's input. Reject it without rotating that scene.
        assert!(home.reduce(selected).is_none());
        assert!(home.owns(&current));
        assert_eq!(home.activate(&current, replacement), Some(HomeEffect::OpenIndexed(IndexedRow {
            generation: 27, index: 0, document_id: 92,
        })));
    }

    #[test]
    fn indexed_windows_follow_visible_query_sort_size_and_filter_state() {
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let first = draw(&home);
        let key = first.page_query.clone().unwrap();
        assert_eq!(key.offset, 0);
        assert!((1..=48).contains(&key.limit));
        let page = Page { labels: (0..key.limit).map(|n| PageLabel::from(format!("Report {n}").as_str())).collect(),
            generation: 8, more: true };
        home.finish_indexed_page(key.clone(), Ok(page));
        let ready = draw(&home);
        assert!(labels(&ready).contains(&"Report 0"));
        assert_eq!(ready.actions.iter().filter(|a| matches!(a, HomeAction::OpenIndexed(_))).count(), key.limit);
        let next = control(&ready, "Next results");
        home.activate(&ready, next);
        let second = draw(&home);
        assert_eq!(second.page_query.as_ref().unwrap().offset, key.limit);
        // Pending adjacent windows keep the settled rows. They are replaced only
        // when the successor page actually arrives, never by its request alone.
        assert!(labels(&second).contains(&"Report 0"));
        home.finish_indexed_page(second.page_query.clone().unwrap(), Ok(Page {
            generation: 8, labels: vec!["Second page".into()], more: false,
        }));
        let settled = draw(&home);
        assert!(labels(&settled).contains(&"Second page"));
        assert!(!labels(&settled).contains(&"Report 0"));
        assert!(home.activate(&ready, next).is_none());
        home.reduce(HomeAction::SetQuery("invoice".into()));
        home.reduce(HomeAction::SetSort(Sort::NameAsc));
        home.set_hidden_types(Category::Books.bit());
        let narrow = home.scene(280, 480, 1.0, &[]);
        let request = narrow.page_query.as_ref().unwrap();
        assert_eq!(request.offset, 0);
        assert!(request.limit < key.limit);
        assert_eq!((&*request.text, request.sort, request.hidden), ("invoice", Sort::NameAsc, Category::Books.bit()));
        home.filter_status(FilterStatus::Loading);
        assert!(draw(&home).page_query.is_none());
        home.filter_status(FilterStatus::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Recents));
        assert!(draw(&home).page_query.is_none());
    }

    fn ids(catalog: &Catalog, sort: Sort) -> Vec<u64> {
        let query = Query { sort, ..Query::default() };
        catalog.hits(None, &query, 0).into_iter().map(|hit| catalog.row(hit).doc.id).collect()
    }

    fn draw(home: &Home) -> Scene { home.scene(440, 900, 1.0, &[]) }

    fn control(scene: &Scene, label: &str) -> ActionId {
        scene.parts.iter().find(|part| part.label == label).and_then(|part| part.action).unwrap()
    }

    fn labels(scene: &Scene) -> Vec<&str> {
        scene.parts.iter().map(|part| part.label.as_str()).collect()
    }

    #[test]
    fn verifying_a_candidate_merges_its_uri_into_the_existing_stable_id() {
        let hash = "cafedead".repeat(8);
        let mut catalog = Catalog { generation: 1, documents: vec![
            IndexedDocument { hash: None, ..document(3, Category::Documents, vec![loc("alias", "B.rtf", 9)]) },
            IndexedDocument { hash: Some(hash.clone()), ..document(9, Category::Documents, vec![loc("base", "A.rtf", 1)]) },
        ], roots: vec![] };
        let candidate = OpenLocation {
            id: 3, catalog_generation: 1, revision: 9, expected_hash: None, uri: "alias".into(), mime_hint: None,
        };
        let stale = OpenLocation { revision: 8, ..candidate.clone() };
        assert_eq!(catalog.resolve_candidate(&stale, &hash), None);
        assert_eq!(catalog.resolve_candidate(&candidate, &hash), Some(9));
        assert_eq!(catalog.documents.len(), 1);
        let merged = &catalog.documents[0];
        assert_eq!(merged.canonical_uri, "base");
        assert_eq!(merged.locations[1].uri, "alias");
        assert_eq!(catalog.generation, 2);
        assert_eq!(catalog.resolve_candidate(&candidate, &hash), None);
    }

    #[test]
    fn local_digest_does_not_make_newer_transport_snapshot_look_old() {
        let mut home = Home::default();
        assert!(home.replace_catalog(Catalog { generation: 8, documents: vec![
            IndexedDocument { hash: None, ..document(2, Category::Documents, vec![loc("a", "A.rtf", 1)]) },
            IndexedDocument { hash: None, ..document(3, Category::Documents, vec![loc("b", "B.rtf", 1)]) },
        ], roots: vec![] }));
        for (id, uri, digit) in [(2, "a", "a"), (3, "b", "b")] {
            let probe = OpenLocation { id, catalog_generation: 8, revision: 9,
                expected_hash: None, uri: uri.into(), mime_hint: None };
            assert_eq!(home.resolve_candidate(&probe, &digit.repeat(64)), Some(id));
        }
        assert_eq!(home.catalog().generation, 10);
        assert!(!home.replace_catalog(Catalog { generation: 8, ..Catalog::default() }));
        assert!(home.replace_catalog(Catalog { generation: 9, ..Catalog::default() }));
        assert!(home.catalog().documents.is_empty());
        assert_eq!(home.catalog().generation, 11);
    }

    #[test]
    fn all_sorts_use_catalog_representative_and_stable_id_ties() {
        let catalog = fixture();
        assert_eq!(ids(&catalog, Sort::ModifiedDesc), [7, 3, 9]);
        assert_eq!(ids(&catalog, Sort::Type), [7, 9, 3]);
        assert_eq!(ids(&catalog, Sort::NameAsc), [7, 9, 3]);
        assert_eq!(ids(&catalog, Sort::NameDesc), [3, 9, 7]);
    }

    #[test]
    fn matching_alias_preserves_representative_order_title_and_open_identity() {
        let mut home = Home::default();
        home.replace_catalog(fixture());
        home.set_load(Refresh::Library, Load::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.reduce(HomeAction::SetQuery("dsgn gd".into()));
        let scene = draw(&home);
        let id = control(&scene, "Zoo.epub · Books · Matched: Design Guide.epub");
        assert_eq!(home.activate(&scene, id), Some(HomeEffect::OpenDocument(OpenLocation {
            id: 3, catalog_generation: 2, revision: 9, expected_hash: Some("hash-3".into()),
            uri: "scoped-2".into(), mime_hint: Some("application/epub+zip".into()),
        })));
        assert_eq!(home.activate(&scene, id), None);
    }

    #[test]
    fn scoped_search_never_returns_an_alias_from_another_folder() {
        let catalog = fixture();
        let root = &catalog.roots[0];
        let scope = Some(Scope { root, folder: Some("opaque-root") });
        let text = |name: &str| Query { text: name.into(), ..Query::default() };
        assert!(catalog.hits(scope, &text("Design"), 0).is_empty());
        assert!(catalog.hits(scope, &text("Zoo"), 0).is_empty());
        let hits = catalog.hits(scope, &text("Local"), 0);
        assert_eq!(hits.len(), 1);
        let row = catalog.row(hits[0]);
        assert_eq!(row.source.uri, "scoped-1");
        assert_eq!(row.representative.modified_ms, 100);
        assert!(catalog.hits(scope, &text("Local"), Category::Books.bit()).is_empty());
    }

    #[test]
    fn folder_counts_deduplicate_aliases_and_topology_respects_live_membership() {
        let catalog = fixture();
        let root = &catalog.roots[0];
        assert_eq!(catalog.location_counts()[0].1, 2);
        let children = catalog.children(Scope { root, folder: Some("opaque-root") });
        assert_eq!(children.len(), 1);
        assert_eq!(children[0].child, "opaque-child");
    }

    #[test]
    fn folder_cycles_truncate_visited_edges_and_obsolete_scope_results_are_rejected() {
        let mut home = Home::default();
        home.replace_catalog(fixture());
        home.reduce(HomeAction::SelectTab(Tab::Folders));
        home.reduce(HomeAction::EnterRoot("root-grant".into()));
        let first_scope = home.folder_refresh().unwrap();
        let root_scene = draw(&home);
        home.activate(&root_scene, control(&root_scene, "Open folder Reports"));
        let child_scene = draw(&home);
        assert!(labels(&child_scene).contains(&"Showing previously indexed folders"));
        home.activate(&child_scene, control(&child_scene, "Open folder Back above"));
        assert_eq!(home.trail.as_ref().unwrap().visited.as_slice(), [String::from("opaque-root")]);
        assert!(!home.set_load(first_scope, Load::Failed("old request".into())));
        assert!(home.back());
        assert!(home.scope().is_none());
    }

    #[test]
    fn ready_empty_search_error_and_loading_present_distinct_recovery() {
        let mut home = Home::default();
        home.reduce(HomeAction::SelectTab(Tab::Library));
        assert!(labels(&draw(&home)).contains(&"Loading documents"));
        home.set_load(Refresh::Library, Load::Ready);
        assert!(labels(&draw(&home)).contains(&"Allow document access"));
        home.set_access(true);
        assert!(labels(&draw(&home)).contains(&"No documents found"));
        home.reduce(HomeAction::SetQuery("absent".into()));
        assert!(labels(&draw(&home)).contains(&"Clear search"));
        home.set_load(Refresh::Library, Load::Failed("Index damaged".into()));
        let failed = draw(&home);
        assert!(!labels(&failed).contains(&"No matches"));
        assert!(matches!(home.activate(&failed, control(&failed, "Retry library results")),
            Some(HomeEffect::Refresh(RefreshRequest { target: Refresh::Library, .. }))));
        assert!(labels(&draw(&home)).contains(&"Loading documents"));
    }

    #[test]
    fn current_session_is_not_mistaken_for_most_recent_and_is_not_repeated() {
        let mut home = Home::default();
        let row = |hash: &str, title: &str, opened_ms| RecentRow {
            hash: hash.into(), title: title.into(), opened_ms, revision: 3, detail: None, dismiss_pending: false,
        };
        home.replace_recents(vec![row("01", "Current", 10), row("02", "Tie A", 20), row("03", "Tie B", 20)], Load::Ready);
        home.set_current(Some(CurrentReading {
            hash: Some("01".into()), title: "Current".into(), detail: Some("Slide 3 of 7".into()),
            available: true, recent_visible: true,
        }), false);
        let scene = draw(&home);
        let labels = labels(&scene);
        let at = |label: &str| labels.iter().position(|&s| s == label).unwrap();
        assert!(at("Continue reading") < at("Current · Slide 3 of 7"));
        assert!(at("Current · Slide 3 of 7") < at("Recent documents"));
        assert!(at("Tie B") < at("Tie A"));
        assert!(!labels.contains(&"Current"));
        assert_eq!(home.activate(&scene, control(&scene, "Remove Current from recents")),
            Some(HomeEffect::DismissRecent { hash: "01".into(), revision: 3 }));
    }

    fn history_row(id: u64, opened_ms: u64) -> RecentRow {
        RecentRow {
            hash: format!("{id:04}"), title: format!("Recent {id}"), opened_ms,
            revision: id, detail: None, dismiss_pending: false,
        }
    }

    #[test]
    fn recents_prefix_matches_eager_dedup_before_truncation() {
        let input = || (0..300).rev().flat_map(|id| {
            let newest = history_row(id, id / 3 + 100);
            let same_key = RecentRow {
                revision: id + 300, dismiss_pending: true, ..history_row(id, newest.opened_ms)
            };
            [newest, same_key, history_row(id, id / 3)]
        }).collect::<Vec<_>>();
        let mut eager = input();
        eager.sort_unstable_by(|a, b| b.opened_ms.cmp(&a.opened_ms).then_with(|| b.hash.cmp(&a.hash)));
        let mut seen = BTreeSet::new();
        eager.retain(|row| seen.insert(row.hash.clone()));
        eager.truncate(50);

        let mut home = Home::default();
        home.set_current(Some(CurrentReading {
            hash: Some("0000".into()), title: "Outside the retained history".into(), detail: None,
            available: true, recent_visible: true,
        }), false);
        home.replace_recents(input(), Load::Ready);
        let identity = |row: &RecentRow| (row.opened_ms, row.revision, row.dismiss_pending);
        for (actual, expected) in home.recents.iter().zip(&eager) {
            assert_eq!(actual.hash, expected.hash);
            assert_eq!(identity(actual), identity(expected));
        }
        assert_eq!(home.recents.len(), eager.len());
        assert_eq!(home.current_recent, None);
        let scene = draw(&home);
        assert!(labels(&scene).contains(&"Outside the retained history"));
    }

    #[test]
    fn recent_slices_preserve_eager_pages_and_action_ordinals() {
        for (featured, pending) in [(None, false), (Some(6), true), (Some(0), false)] {
            let mut home = Home::default();
            let current = |recent_visible| CurrentReading {
                hash: featured.map(|id| format!("{id:04}")), title: "Current".into(),
                detail: Some("Page 2".into()), available: featured.is_some(), recent_visible,
            };
            // Set the feature before replacing the sorted history to exercise reindexing.
            home.set_current(Some(current(true)), false);
            let rows = (0..13).map(|id| {
                let mut row = history_row(id, id);
                row.dismiss_pending = pending && featured == Some(id);
                row
            }).collect();
            home.replace_recents(rows, Load::Failed("Store unavailable".into()));

            let dismiss = |id| HomeAction::DismissRecent { hash: format!("{id:04}"), revision: id };
            let mut eager = vec![vec![HomeAction::OpenOfficeGuideExample], vec![]]; // guide, first heading
            if let Some(id) = featured {
                eager.push(if pending { vec![] } else { vec![HomeAction::ResumeCurrent, dismiss(id)] });
                eager.push(vec![]); // secondary heading when there are other rows
            }
            eager.extend((0..13).rev().filter(|id| Some(*id) != featured)
                .map(|id| vec![HomeAction::OpenRecent(format!("{id:04}")), dismiss(id)]));
            eager.extend([vec![], vec![], vec![HomeAction::Retry(Refresh::Recents)]]);
            // 360px at density 1: seven full rows, two fixed bars and one for pagination.
            let last = (eager.len() - 1) / 4;
            for requested in 0..=last + 1 {
                home.reduce(HomeAction::Page(requested));
                let scene = home.scene(360, 360, 1.0, &[]);
                let page = requested.min(last);
                let mut expected = vec![
                    HomeAction::SelectTab(Tab::Recents), HomeAction::SelectTab(Tab::Library),
                    HomeAction::SelectTab(Tab::Folders), HomeAction::OpenPicker, HomeAction::Settings,
                ];
                expected.extend(eager.iter().skip(page * 4).take(4).flatten().cloned());
                if page > 0 { expected.push(HomeAction::Page(page - 1)); }
                if page < last { expected.push(HomeAction::Page(page + 1)); }
                assert_eq!(scene.actions, expected);
                assert!(scene.parts.iter().filter_map(|part| part.action).enumerate().all(
                    |(index, action)| action.0 == scene.first_action.0 + index as u32));
                if pending && page == 0 {
                    assert!(labels(&scene).contains(&"Current · Page 2 · Removing from recents"));
                }
            }
            home.set_current(Some(current(false)), false);
            assert_eq!(home.current_recent, None);
        }
    }

    #[test]
    fn result_stride_charges_the_pager_only_for_actual_overflow() {
        // 480×720 at unit scale: actual dock leaves 660px, commands use 48.
        assert_eq!(home_result_stride(660, 48, 48, 12), 12);
        assert_eq!(home_result_stride(660, 48, 48, 13), 11);
        assert_eq!(home_result_stride(623, 48, 48, 12), 10); // one pixel short of 12 slots
        assert_eq!(home_result_stride(48, 0, 48, 1), 1);
        assert_eq!(home_result_stride(48, 0, 48, 2), 0);
        assert_eq!(home_result_stride(47, 48, 48, 1), 0);
        assert_eq!(home_result_stride(48 * 48, 0, 48, 48), 48);
        assert_eq!(home_result_stride(48 * 48, 0, 48, 49), 47);
        assert_eq!(home_result_stride(49 * 48, 0, 48, 49), 48);
    }

    #[test]
    fn ten_recents_fit_without_pager_but_eleven_page_to_the_last_real_action() {
        let mut home = Home::session(true);
        let add = |home: &mut Home, n| {
            let uri = ContentUri::parse(&format!("content://test/document/{n}")).unwrap();
            home.record_session_open(uri, Some(format!("File {n}")), "Unnamed");
        };
        let visible = |scene: &Scene, label: &str| scene.with_node(|root| test_home_button(root, label));
        for n in 1..=10 { add(&mut home, n); }
        let last = "Recent 1 · Select again: File 1";
        let exact = home.scene(480, 720, 1.0, &[]);
        let (rect, retired) = visible(&exact, last).unwrap();
        assert_eq!(rect, IRect::new(12, 576, 468, 624));
        assert!(visible(&exact, "Next results").is_none() && visible(&exact, "Previous results").is_none());

        add(&mut home, 11);
        let overflow = home.scene(480, 720, 1.0, &[]);
        assert!(visible(&overflow, last).is_none());
        assert!(home.activate(&overflow, retired).is_none() && home.owns(&overflow));
        overflow.with_node(|root| {
            let pager = upper_items(root).last().unwrap();
            let Content::Frame { children: [prev, next] } = pager.content else { panic!("direction slots") };
            assert_eq!(prev.bounds, IRect::new(0, 0, 0, 0));
            assert!(matches!(prev.content, Content::Frame { children: [] }));
            assert!(matches!(next.content, Content::Button { label: "Next results", enabled: true, .. }));
        });
        let (rect, next) = visible(&overflow, "Next results").unwrap();
        assert_eq!(rect, IRect::new(240, 576, 468, 624));
        home.activate(&overflow, next);
        let page = home.scene(480, 720, 1.0, &[]);
        assert!(visible(&page, "Previous results").is_some() && visible(&page, "Next results").is_none());
        let (_, last) = visible(&page, last).unwrap();
        assert!(matches!(home.activate(&page, last), Some(HomeEffect::RepickRecent(target))
            if target.uri() == &ContentUri::parse("content://test/document/1").unwrap()));
    }

    fn upper_items<'a>(root: &Node<'a>) -> &'a [Node<'a>] {
        let Content::Frame { children } = root.content else { panic!("missing Home frame") };
        assert_eq!(children.len(), 2);
        let Content::Frame { children } = children[0].content else { panic!("missing content group") };
        children
    }

    #[test]
    fn back_owners_follow_the_displayed_menu_across_reflow_and_replacement() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.reduce(HomeAction::SetQuery("report".into()));
        let initial = home.scene(520, 400, 1.0, &[]);
        assert!(home.menu_back_owner(&initial).is_none());
        home.reduce(HomeAction::ShowFilters);
        let old = home.scene(520, 400, 1.0, &[]);
        let filter = home.menu_back_owner(&old).unwrap();
        let reflow = home.scene(900, 700, 1.0, &[]);
        assert!(home.menu_back_owner(&old).is_none());
        assert_eq!(home.menu_back_owner(&reflow), Some(filter));
        home.reduce(HomeAction::ShowSort);
        let sort = home.scene(900, 700, 1.0, &[]);
        let second = home.menu_back_owner(&sort).unwrap();
        assert_ne!(filter, second);
        assert!(!home.dismiss_menu_if_current(&sort, filter));
        assert!(!home.dismiss_menu_if_current(&old, filter));
        assert_eq!(home.menu_back_owner(&sort), Some(second));
        assert!(home.dismiss_menu_if_current(&sort, second));
        assert!(!home.dismiss_menu_if_current(&sort, second));
        let after = home.scene(900, 700, 1.0, &[]);
        assert!(home.menu_back_owner(&after).is_none());
        assert_eq!(home.library.text, "report");
        home.reduce(HomeAction::ShowSort);
        let reopened = home.scene(900, 700, 1.0, &[]);
        assert_ne!(home.menu_back_owner(&reopened).unwrap(), second);
        home.reduce(HomeAction::SelectTab(Tab::Recents));
        assert!(home.menu_back_owner(&reopened).is_none());
    }

    #[test]
    fn platform_tab_measurement_reserves_dock_and_reflows_the_same_home() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        for (w, measure, top, bottom, end) in [(947, 173, 438, 611, 427), (948, 196, 415, 611, 404)] {
            let scene = home.measured_window_scene(w, 632, 421.0 / 160.0, 2.0,
                LayoutDirection::LeftToRight, &[], None, |inner, tab| {
                    assert_eq!((inner, tab), (w as i32 - 74, Tab::Library)); Some(measure)
                }, |_, _, _| None);
            let (dock, content_end) = scene.dock.unwrap();
            assert_eq!((dock.top, dock.bottom, content_end), (top, bottom, end));
            scene.with_node(|root| {
                let (tab, _) = test_home_button(root, "Library (selected)").unwrap();
                assert_eq!((tab.top, tab.bottom), (top, bottom));
                let (settings, _) = test_home_button(root, "Settings").unwrap();
                assert_eq!(settings.bottom - settings.top, end / 6);
            });
        }
    }

    #[test]
    fn search_measures_its_own_slot_without_displacing_menu_choices() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let editor = home.editor;
        for rtl in [LayoutDirection::LeftToRight, LayoutDirection::RightToLeft] {
            let scene = home.measured_window_scene(960, 720, 1.0, 1.0, rtl, &[], Some(editor),
                |_, _| Some(48), |id, width, _| { assert_eq!((id, width), (editor, 234)); Some(76) });
            let field = scene.search_bounds(editor).unwrap();
            assert_eq!(field.bottom - field.top, 76);
            scene.with_node(|root| {
                let (filter, _) = test_home_button(root, "Filter documents").unwrap();
                assert_eq!((field.top, field.bottom), (filter.top, filter.bottom));
            });
        }
        home.reduce(HomeAction::ShowSort);
        let scene = home.measured_window_scene(960, 720, 1.0, 1.0, LayoutDirection::LeftToRight,
            &[], None, |_, _| Some(48), |_, _, _| Some(i32::MAX));
        let end = scene.dock.unwrap().1;
        let field = scene.search_bounds(editor).unwrap();
        assert!(field.bottom + (Sort::ALL.len() as i32) * 48 <= end);
        scene.with_node(|root| {
            let (first, _) = test_home_button(root, Sort::Type.title()).unwrap();
            assert_eq!(first.top, field.bottom);
        });
    }

    #[test]
    fn search_measurement_can_drop_an_entire_wrapped_action_on_short_windows() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        // The same narrow field needs 60px alone or 120px with Find below it.
        for (height, expected) in [(400, 60), (720, 120)] {
            let scene = home.measured_window_scene(360, height, 1.0, 1.0,
                LayoutDirection::LeftToRight, &[], None, |_, _| Some(48),
                |_, width, limit| {
                    assert_eq!(width, 112);
                    Some(if limit >= 120 { 120 } else { 60 })
                });
            let field = scene.search_bounds(home.editor).unwrap();
            assert_eq!(field.bottom - field.top, expected);
            assert!(scene.dock.unwrap().1 - field.bottom >= 2 * 48);
        }
    }

    #[test]
    fn unsupported_and_oversize_tab_measurements_preserve_reachable_controls() {
        let h = Home::session(true);
        let draw = |w, ht, sample| h.measured_window_scene(w, ht, 1.0, 1.0,
            LayoutDirection::LeftToRight, &[], None, |_, _| sample, |_, _, _| None);
        assert_eq!(draw(479, 720, Some(0)).dock, draw(479, 720, None).dock);
        for height in [7, 8, 80, 720] {
            let (dock, end) = draw(320, height, Some(i32::MAX)).dock.unwrap();
            assert!(end >= 6 && end <= dock.top && dock.bottom <= height as i32 && dock.bottom > dock.top);
        }
        let tiny = h.measured_window_scene(2, 6, 1.0, 1.0, LayoutDirection::LeftToRight,
            &[], None, |_, _| panic!("no measurable dock"), |_, _, _| None);
        assert!(tiny.dock.is_none());
    }

    #[test]
    fn compact_home_tab_hit_bounds_follow_stock_gaps_and_logical_remainders() {
        use LayoutDirection::{LeftToRight, RightToLeft};
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        // Stock NativeTabBar: 14dp side margins and 4dp gaps at 421dpi;
        // NativeChoices gives spare pixels to logical-start cells, including in RTL.
        for (width, slots) in [(947, [(37,321), (332,616), (627,910)]),
                               (948, [(37,321), (332,616), (627,911)])] {
            for direction in [LeftToRight, RightToLeft] {
                let scene = home.window_scene(width, 632, 421.0 / 160.0, 2.0, direction, &[]);
                scene.with_node(|root| {
                    for ((left, right), label) in slots.into_iter().zip(["Recents", "Library (selected)", "Folders"]) {
                        let (r, _) = test_home_button(root, label).expect("visible tab");
                        let expected = if direction == RightToLeft {
                            (width as i32 - right, width as i32 - left)
                        } else { (left, right) };
                        assert_eq!((r.left, r.right), expected);
                    }
                });
            }
        }
    }

    #[test]
    fn bottom_tabs_keep_three_named_slots_below_empty_or_compact_content() {
        let mut home = Home::session(true);
        for (width, height, filters, rect, end, gap) in [
            (480, 960, false, IRect::new(14, 904, 466, 952), 900, 4),
            (160, 280, false, IRect::new(8, 240, 152, 280), 240, 0),
            (480, 240, true, IRect::new(14, 200, 466, 240), 200, 4),
        ] {
            home.reduce(HomeAction::SelectTab(if filters { Tab::Library } else { Tab::Recents }));
            if filters { home.reduce(HomeAction::ShowFilters); }
            let scene = home.scene(width, height, 1.0, &[]);
            let tab = scene.with_node(|root| {
                let Content::Frame { children } = root.content else { panic!("root") };
                assert_eq!(children[0].bounds, IRect::new(0, 0, width as i32, end));
                let (pager, upper) = upper_items(root).split_last().unwrap();
                assert_eq!(pager.bounds, IRect::new(0, 0, 0, 0));
                assert!(matches!(pager.content, Content::Frame { children: [] }));
                assert!(upper.iter().all(|n| n.bounds.top >= 0 && n.bounds.bottom <= end
                    && n.bounds.top < n.bounds.bottom));
                assert_eq!(children[1].bounds, rect);
                let Content::Frame { children: tabs } = children[1].content else { panic!("dock") };
                assert_eq!(tabs.len(), 3);
                let mut right = 0;
                for (node, dest) in tabs.iter().zip(Tab::ALL) {
                    assert_eq!((node.bounds.left, node.bounds.top, node.bounds.bottom),
                        (right + if dest == Tab::Recents { 0 } else { gap }, 0, rect.bottom - rect.top));
                    right = node.bounds.right;
                    assert!(right > node.bounds.left);
                    let Content::Button { label, action, enabled: true, .. } = node.content else { panic!("tab") };
                    assert_eq!(action, control(&scene, label));
                    assert_eq!(scene.actions[(action.0 - scene.first_action.0) as usize],
                        HomeAction::SelectTab(dest));
                    assert_eq!(label, if dest == home.tab { format!("{} (selected)", dest.title()) }
                        else { dest.title().to_owned() });
                }
                assert_eq!(right, rect.right - rect.left);
                control(&scene, "Folders")
            });
            home.activate(&scene, tab);
            assert_eq!(home.tab, Tab::Folders);
            let fresh = home.scene(width, height, 1.0, &[]);
            assert!(home.activate(&fresh, tab).is_none());
            assert!(home.owns(&fresh)); // stale tab did not mutate this visit
        }
    }

    #[test]
    fn stock_scene_guide_button_is_accessible_and_dispatches_real_route_effect() {
        let mut home = Home::default();
        let old = draw(&home);
        let scene = draw(&home);
        assert_eq!(home.activate(&old, control(&old, "Open Office guide example")), None);
        scene.with_node(|node| {
            assert!(upper_items(node).iter().any(|node| matches!(&node.content,
                Content::Button { label, enabled: true, .. } if *label == "Open Office guide example")));
        });
        assert_eq!(home.activate(&scene, control(&scene, "Open Office guide example")),
            Some(HomeEffect::OpenOfficeGuideExample));
    }

    #[test]
    fn rtl_home_mirrors_tab_and_search_rectangles_without_reordering_roles() {
        let mut home = Home::session(true);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        home.reduce(HomeAction::SetQuery("ملف 12.pdf".into()));
        let editor = home.editor;
        let button_bounds = |scene: &Scene, label| {
            scene.with_node(|root| test_home_button(root, label)).unwrap().0
        };

        let ltr = home.scene(479, 720, 1.0, &[]);
        let search = "Find: ملف 12.pdf";
        let ltr_search = button_bounds(&ltr, search);
        let rtl = home.window_scene(479, 720, 1.0, 1.0, LayoutDirection::RightToLeft, &[]);
        assert_eq!(rtl.actions, ltr.actions);
        let mirror = |r: IRect| IRect::new(479 - r.right, r.top, 479 - r.left, r.bottom);
        for label in ["Open a document", "Settings", "Recents", "Library (selected)", "Folders", search] {
            assert_eq!(button_bounds(&rtl, label), mirror(button_bounds(&ltr, label)));
        }
        rtl.with_node(|root| {
            let Content::Frame { children: [_, dock] } = root.content else { panic!("Home groups") };
            let Content::Frame { children: tabs } = dock.content else { panic!("dock") };
            for ((node, role), (label, left, right)) in tabs.iter().zip(Tab::ALL).zip([
                ("Recents", 303, 451), ("Library (selected)", 151, 299), ("Folders", 0, 147),
            ]) {
                assert_eq!(node.bounds, IRect::new(left, 0, right, 48));
                let Content::Button { label: name, action, enabled: true, .. } = node.content
                    else { panic!("tab action") };
                assert_eq!(name, label);
                assert_eq!(rtl.actions[(action.0 - rtl.first_action.0) as usize], HomeAction::SelectTab(role));
            }
        });
        rtl.with_editable_node(|root| {
            let node = upper_items(root).iter().find(|n| matches!(n.content, Content::TextField { .. })).unwrap();
            assert_eq!(node.bounds, mirror(ltr_search));
            let Content::TextField { field } = node.content else { panic!("editor") };
            assert_eq!(field.action, editor);
            assert_eq!(field.field.value, "ملف 12.pdf");
        });
        let stale = control(&ltr, "Folders");
        assert!(home.activate(&rtl, stale).is_none() && home.owns(&rtl));
        home.activate(&rtl, control(&rtl, "Folders"));
        assert_eq!(home.tab, Tab::Folders);
    }

    #[test]
    fn editor_is_present_only_for_capable_host_and_never_cuts_utf16_pair() {
        let mut home = Home::default();
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let scene = draw(&home);
        scene.with_node(|root| {
            assert!(!upper_items(root).iter().any(|node| matches!(&node.content, Content::TextField { .. })));
        });
        scene.with_editable_node(|root| {
            assert!(upper_items(root).iter().any(|node| matches!(&node.content, Content::TextField { field } if
                field.field.accessible_name == "Find documents")));
        });
        let change = format!("{}\n🚀", "x".repeat(127));
        let editor = scene.search.as_ref().unwrap().action;
        assert!(home.edit(&scene, TextFieldChange { action: editor, value: &change }));
        assert_eq!(home.library.text, "x".repeat(127));
        assert!(home.edit(&scene, TextFieldChange { action: editor, value: "settled" }));
        home.reduce(HomeAction::SelectTab(Tab::Recents));
        assert!(!home.edit(&scene, TextFieldChange { action: editor, value: "stale" }));
    }

    #[test]
    fn search_retains_only_the_admitted_utf16_prefix_of_a_large_paste() {
        let mut home = Home::default();
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let scene = draw(&home);
        let editor = scene.search.as_ref().unwrap().action;
        let prefix = "界".repeat(126);
        let expected = format!("{prefix}🚀");
        let paste = format!("{prefix}\r\n🚀{}", "z".repeat(256 * 1024));
        let change = TextFieldChange { action: editor, value: &paste };
        assert!(home.edit(&scene, change));
        assert_eq!(home.library.text, expected);
        assert!(home.library.text.capacity() < 4096, "the discarded suffix must not own the model buffer");
        let revision = home.revision;
        assert!(!home.edit(&scene, change));
        assert_eq!(home.revision, revision);

        // Owned callbacks and reducer actions obey the same scalar boundary.
        let mut owned = String::with_capacity(paste.len());
        owned.push_str(&"x".repeat(127));
        owned.push_str("\n🚀after");
        assert!(home.commit_search(editor, owned));
        assert_eq!(home.library.text, "x".repeat(127));
        assert!(home.library.text.capacity() < 4096);
        home.reduce(HomeAction::SetQuery("\ra\nb".into()));
        assert_eq!(home.library.text, "ab");
        home.reduce(HomeAction::SelectTab(Tab::Recents));
        assert!(!home.edit(&scene, change));
        assert_eq!(home.library.text, "ab");
    }

    #[test]
    fn committed_recent_undo_receipt_is_not_reusable_after_supersession() {
        let mut home = Home::default();
        let receipt = RecentUndo { hash: "hash-7".into(), revision: 9, title: "A".into(), previous_revision: 4 };
        home.set_recent_undo(Some(receipt.clone()));
        let scene = draw(&home);
        assert_eq!(home.activate(&scene, control(&scene, "Undo removal of A")),
            Some(HomeEffect::UndoRecent(receipt.clone())));
        assert_eq!(home.reduce(HomeAction::UndoRecent(receipt)), None);
    }

    #[test]
    fn pruning_last_child_document_falls_back_before_showing_stale_folder_rows() {
        let mut home = Home::default();
        home.replace_catalog(fixture());
        home.reduce(HomeAction::SelectTab(Tab::Folders));
        home.reduce(HomeAction::EnterRoot("root-grant".into()));
        let scene = draw(&home);
        home.activate(&scene, control(&scene, "Open folder Reports"));
        let mut snapshot = fixture();
        snapshot.generation += 1;
        snapshot.roots[0].members.retain(|uri| uri == "scoped-1");
        snapshot.roots[0].hierarchy.as_mut().unwrap().links.retain(|edge| edge.child != "opaque-root");
        home.replace_catalog(snapshot);
        assert_eq!(home.scope().unwrap().folder, Some("opaque-root"));
        assert!(!labels(&draw(&home)).contains(&"Open folder Reports"));
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn idle_search_is_offered_once_per_search_section_entry() {
        let mut home = Home::default();
        home.replace_catalog(fixture());
        let recents = draw(&home);
        assert_eq!(home.entering_search(None), None);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let first = home.editor;
        assert_eq!(home.entering_search(Some(&recents)), Some((Tab::Library, first, "")));
        let library = draw(&home);
        home.reduce(HomeAction::SetQuery("report".into()));
        // A redraw/reflow is not permission to recreate a closed or retired field.
        assert_eq!(home.entering_search(Some(&library)), None);
        assert_eq!(home.entering_search(None), Some((Tab::Library, first, "report")));
        home.reduce(HomeAction::SelectTab(Tab::Folders));
        assert_eq!(home.entering_search(Some(&library)), None); // unscoped folder list
        let locations = draw(&home);
        home.reduce(HomeAction::EnterRoot("root-grant".into()));
        let root = draw(&home);
        assert_eq!(home.entering_search(Some(&locations)), Some((Tab::Folders, home.editor, "")));
        let root_editor = home.editor;
        home.activate(&root, control(&root, "Open folder Reports"));
        assert_ne!(root_editor, home.editor);
        assert_eq!(home.entering_search(Some(&root)), Some((Tab::Folders, home.editor, "")));
        home.reduce(HomeAction::SelectTab(Tab::Library));
        assert_ne!(first, home.editor);
        assert_eq!(home.entering_search(Some(&root)), Some((Tab::Library, home.editor, "report")));
    }

    #[test]
    fn search_reply_for_previous_tab_cannot_edit_the_new_scope() {
        let mut home = Home::default();
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let Some(HomeEffect::EditSearch { editor, .. }) = home.reduce(HomeAction::EditSearch) else {
            panic!("missing editor effect");
        };
        home.reduce(HomeAction::SelectTab(Tab::Recents));
        home.reduce(HomeAction::SelectTab(Tab::Library));
        assert!(!home.commit_search(editor, "stale".into()));
        assert!(home.library.text.is_empty());
    }

    #[test]
    fn outstanding_refresh_can_only_finish_the_same_request() {
        let mut home = Home::default();
        let Some(HomeEffect::Refresh(prior)) = home.reduce(HomeAction::Retry(Refresh::Library)) else { panic!() };
        let Some(HomeEffect::Refresh(newer)) = home.reduce(HomeAction::Retry(Refresh::Library)) else { panic!() };
        assert!(home.finish_refresh(newer, Load::Ready));
        assert!(!home.finish_refresh(prior, Load::Failed("stale".into())));
        assert!(matches!(home.library_load, Load::Ready));
    }

    #[test]
    fn retained_folder_does_not_make_recents_searchable() {
        let mut home = Home::default();
        home.replace_catalog(fixture());
        home.reduce(HomeAction::SelectTab(Tab::Folders));
        home.reduce(HomeAction::EnterRoot("root-grant".into()));
        home.reduce(HomeAction::SelectTab(Tab::Recents));
        assert_eq!(home.reduce(HomeAction::EditSearch), None);
        home.reduce(HomeAction::SetQuery("must not land in retained folder".into()));
        home.reduce(HomeAction::SetSort(Sort::NameDesc));
        assert!(home.folder.text.is_empty());
        assert_eq!(home.folder.sort, Sort::ModifiedDesc);
    }

    #[test]
    fn paging_mounts_a_bounded_window_without_rebuilding_cached_hits() {
        let mut home = Home::default();
        let documents = (0..120).map(|id| document(id, Category::Documents, vec![
            loc(&format!("uri-{id}"), &format!("Report {id}"), id),
        ])).collect();
        home.replace_catalog(Catalog { generation: 1, documents, roots: vec![] });
        home.set_load(Refresh::Library, Load::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let first = home.scene(360, 600, 1.0, &[]);
        assert!(labels(&first).contains(&"Report 119 · Documents"));
        assert!(!labels(&first).contains(&"Report 0 · Documents"));
        let hits = home.hits[0].borrow().as_ref().unwrap().as_ptr();
        home.activate(&first, control(&first, "Next results"));
        let next = home.scene(360, 600, 1.0, &[]);
        assert!(labels(&next).contains(&"Previous results"));
        assert!(!labels(&next).contains(&"Report 119 · Documents"));
        assert_eq!(home.hits[0].borrow().as_ref().unwrap().as_ptr(), hits);
    }
}
