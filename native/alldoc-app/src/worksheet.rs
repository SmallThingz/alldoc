//! Reader-side worksheet interaction. The existing Rust WorkbookReader owns import and raster;
//! this module consumes its info()/sheet() metadata and shares the app's native-ui geometry.
use crate::reader_limits::{MAX_PAGES, OUTPUT_PIXELS, REGION_MAX_SIDE};
use native_ui::{IPoint, IRect};
use serde_json::Value;

pub type SheetId = u16;

// Bounds for admitting WorkbookReader's sheet metadata, not the spreadsheet format's maxima.
// The ordinary worksheet wire test checks these against the frozen exporter.
const WIRE_MAX_ROWS: u32 = 16_384;
const WIRE_MAX_COLUMNS: u32 = 512;
const MAX_MERGES: usize = 4096;
const MAX_COPY_CELLS: u64 = 65_536;
const MAX_EXTENT: f64 = 1e9;
pub(crate) const MIN_ZOOM: f32 = 0.25;
pub(crate) const MAX_ZOOM: f32 = 32.0;

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Pose {
    pub x: f64,
    pub y: f64,
    pub zoom: f32,
}

impl Pose {
    pub const HOME: Self = Self { x: 0.0, y: 0.0, zoom: 1.0 };

    fn normalized(self) -> Self {
        Self {
            x: finite_or(self.x, 0.0).clamp(0.0, MAX_EXTENT),
            y: finite_or(self.y, 0.0).clamp(0.0, MAX_EXTENT),
            zoom: if self.zoom.is_finite() { self.zoom.clamp(MIN_ZOOM, MAX_ZOOM) } else { 1.0 },
        }
    }

    fn scale(self, density: f64) -> f64 {
        (f64::from(self.zoom) * density).clamp(0.25, 256.0)
    }
}

fn finite_or(value: f64, fallback: f64) -> f64 {
    if value.is_finite() { value } else { fallback }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CellRange {
    pub first_row: u32,
    pub first_column: u32,
    pub last_row: u32,
    pub last_column: u32,
}

impl CellRange {
    fn one(row: u32, column: u32) -> Self {
        Self { first_row: row, first_column: column, last_row: row, last_column: column }
    }

    fn valid(self, rows: u32, columns: u32) -> bool {
        self.first_row <= self.last_row && self.last_row < rows
            && self.first_column <= self.last_column && self.last_column < columns
    }

    fn union(self, other: Self) -> Self {
        Self {
            first_row: self.first_row.min(other.first_row),
            first_column: self.first_column.min(other.first_column),
            last_row: self.last_row.max(other.last_row),
            last_column: self.last_column.max(other.last_column),
        }
    }

    fn intersects(self, other: Self) -> bool {
        self.first_row <= other.last_row && other.first_row <= self.last_row
            && self.first_column <= other.last_column && other.first_column <= self.last_column
    }
}

enum Axis {
    Variable(Box<[f64]>),
    // Exact integral logical units: no row- or column-sized allocation for
    // the decoded-values view, even when the last authored cell is far away.
    Uniform { count: u32, step: u32 },
}

impl Axis {
    fn read(value: &Value, count: u32, extent: f64) -> Option<Self> {
        let values = value.as_array().filter(|a| a.len() == count as usize + 1)?;
        let mut edges = Vec::with_capacity(values.len());
        let mut last = 0.0;
        for value in values {
            let edge = value.as_f64()?;
            if !edge.is_finite() || edge < last || edge > extent {
                return None;
            }
            edges.push(edge);
            last = edge;
        }
        (edges[0] == 0.0 && last == extent).then(|| Self::Variable(edges.into_boxed_slice()))
    }

    fn count(&self) -> u32 {
        match self {
            Self::Variable(edges) => (edges.len() - 1) as u32,
            Self::Uniform { count, .. } => *count,
        }
    }

    fn end(&self) -> f64 { self.edge(self.count()) }

    fn edge(&self, index: u32) -> f64 {
        match self {
            Self::Variable(edges) => edges[index as usize],
            Self::Uniform { step, .. } => f64::from(index) * f64::from(*step),
        }
    }

    // Half-open intervals. On repeated boundaries, upper_bound skips the entire hidden run.
    fn at(&self, position: f64) -> Option<u32> {
        if !(0.0..self.end()).contains(&position) {
            return None;
        }
        Some(match self {
            Self::Variable(edges) => (edges.partition_point(|&edge| edge <= position) - 1) as u32,
            Self::Uniform { step, .. } => (position / f64::from(*step)) as u32,
        })
    }

    fn step(&self, first: u32, last: u32, direction: i8) -> u32 {
        if direction > 0 {
            self.at(self.edge(last + 1)).unwrap_or(last)
        } else if direction < 0 {
            match self {
                Self::Uniform { .. } => first.saturating_sub(1),
                Self::Variable(edges) => {
                    let boundary = self.edge(first);
                    edges.partition_point(|&edge| edge < boundary)
                        .checked_sub(1).map_or(first, |i| i as u32)
                }
            }
        } else {
            first
        }
    }

    fn visible(&self, start: f64, limit: f64, min_units: f64) -> impl Iterator<Item = Band> + '_ {
        let mut cursor = if start < limit { self.at(start) } else { None };
        std::iter::from_fn(move || {
            let index = cursor?;
            let start = self.edge(index);
            let end = self.edge(index + 1);
            let seek = end.max(start + min_units);
            let next = index + 1;
            cursor = if seek >= limit || next == self.count() {
                None
            } else if seek < self.edge(next + 1) {
                Some(next)
            } else {
                self.at(seek)
            };
            Some(Band { index, start, end })
        })
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Band {
    pub index: u32,
    /// Unclipped sheet coordinates; clip the projected header to its pane.
    pub start: f64,
    pub end: f64,
}

pub struct Geometry {
    sheet: SheetId,
    rows: Axis,
    columns: Axis,
    freeze_rows: u32,
    freeze_columns: u32,
    pub show_headings: bool,
    pub show_gridlines: bool,
    merges: Box<[CellRange]>,
    merge_order: [Box<[u16]>; 4],
    merge_bounds: Option<CellRange>,
    omitted: Option<CellRange>,
}

impl Geometry {
    /// Decode only the validated reader-side projection; do not re-open or re-interpret the workbook.
    pub fn from_sheet_metadata(value: &Value) -> Option<Self> {
        let sheet = read_sheet_id(&value["index"])?;
        let row_count = natural(&value["rowCount"]).filter(|&n| (1..=WIRE_MAX_ROWS).contains(&n))?;
        let column_count = natural(&value["columnCount"]).filter(|&n| (1..=WIRE_MAX_COLUMNS).contains(&n))?;
        let axis = |key: &str, extent_key: &str, count| {
            let extent = value[extent_key].as_f64().filter(|v| (1.0..=MAX_EXTENT).contains(v))?;
            Axis::read(&value[key], count, extent)
        };
        let rows = axis("rowEdges", "height", row_count)?;
        let columns = axis("columnEdges", "width", column_count)?;
        let freeze_rows = natural(&value["freezeRows"]).filter(|&n| n <= row_count)?;
        let freeze_columns = natural(&value["freezeColumns"]).filter(|&n| n <= column_count)?;
        let records = value["merges"].as_array().filter(|v| v.len() <= MAX_MERGES)?;
        let read_range = |v: &Value| {
            let [top, left, bottom, right] = v.as_array()?.as_slice() else { return None; };
            let range = CellRange { first_row: natural(top)?, first_column: natural(left)?,
                last_row: natural(bottom)?, last_column: natural(right)? };
            range.valid(row_count, column_count).then_some(range)
        };
        let merges: Box<[CellRange]> = records.iter().map(read_range).collect::<Option<_>>()?;
        let omitted = if value["omittedMergeBounds"].is_null() { None }
            else { Some(read_range(&value["omittedMergeBounds"])?) };
        let merge_bounds = merges.iter().copied().reduce(CellRange::union);
        let merge_order = std::array::from_fn(|side| {
            let mut order: Vec<_> = (0..merges.len() as u16).collect();
            order.sort_unstable_by_key(|&i| match side {
                0 => merges[usize::from(i)].first_row,
                1 => u32::MAX - merges[usize::from(i)].last_row,
                2 => merges[usize::from(i)].first_column,
                _ => u32::MAX - merges[usize::from(i)].last_column,
            });
            order.into_boxed_slice()
        });
        Some(Self {
            sheet, rows, columns, freeze_rows, freeze_columns, merges, merge_order, merge_bounds, omitted,
            show_headings: value["showHeadings"].as_bool().unwrap_or(true),
            show_gridlines: value["showGridlines"].as_bool().unwrap_or(true),
        })
    }

    /// Uniform geometry for the decoded-values grid. Not workbook metadata:
    /// no claim about source sizing, hidden rows/columns, freeze or merges.
    pub(crate) fn text_cells(sheet: SheetId, rows: u32, columns: u32) -> Self {
        Self {
            sheet, rows: Axis::Uniform { count: rows, step: 48 },
            columns: Axis::Uniform { count: columns, step: 128 },
            freeze_rows: 0, freeze_columns: 0, show_headings: false, show_gridlines: false,
            merges: Box::default(), merge_order: Default::default(), merge_bounds: None, omitted: None,
        }
    }

    fn valid(&self, range: CellRange) -> bool { range.valid(self.rows.count(), self.columns.count()) }

    fn cell(&self, row: u32, column: u32) -> CellRange {
        let one = CellRange::one(row, column);
        if self.merge_bounds.is_some_and(|bounds| bounds.intersects(one)) {
            // Keep workbook order for malformed overlapping merges, like the compatibility reader.
            if let Some(&range) = self.merges.iter().find(|range| range.intersects(one)) {
                return range;
            }
        }
        one
    }

    fn expand(&self, mut range: CellRange) -> CellRange {
        if !self.merge_bounds.is_some_and(|bounds| bounds.intersects(range)) {
            return range;
        }
        // Each cursor crosses a merge at most once. The fourth satisfied condition makes
        // that merge intersect the current range; expanding it only advances the boundaries.
        let mut remaining = [15u8; MAX_MERGES];
        let mut cursor = [0; 4];
        loop {
            let before = range;
            for (side, order) in self.merge_order.iter().enumerate() {
                while let Some(&i) = order.get(cursor[side]) {
                    let i = usize::from(i);
                    let other = self.merges[i];
                    if !match side {
                        0 => other.first_row <= range.last_row,
                        1 => other.last_row >= range.first_row,
                        2 => other.first_column <= range.last_column,
                        _ => other.last_column >= range.first_column,
                    } {
                        break;
                    }
                    cursor[side] += 1;
                    remaining[i] &= !(1 << side);
                    if remaining[i] == 0 {
                        range = range.union(other);
                    }
                }
            }
            if range == before {
                return range;
            }
        }
    }

    fn bounds(&self, range: CellRange) -> [f64; 4] {
        [self.columns.edge(range.first_column), self.rows.edge(range.first_row),
         self.columns.edge(range.last_column + 1), self.rows.edge(range.last_row + 1)]
    }

    pub fn can_copy(&self, range: CellRange) -> bool {
        if !self.valid(range) {
            return false;
        }
        let count = u64::from(range.last_row - range.first_row + 1)
            * u64::from(range.last_column - range.first_column + 1);
        count <= MAX_COPY_CELLS && (count == 1 || !self.omitted.is_some_and(|r| r.intersects(range)))
    }
}

fn natural(value: &Value) -> Option<u32> { u32::try_from(value.as_u64()?).ok() }

fn read_sheet_id(value: &Value) -> Option<SheetId> {
    let id = SheetId::try_from(value.as_u64()?).ok()?;
    (usize::from(id) < MAX_PAGES).then_some(id)
}

#[derive(Debug, PartialEq, Eq)]
pub struct SheetTab {
    pub id: SheetId,
    pub name: Box<str>,
}

/// One owner for a workbook and one revision for the currently selected sheet.
/// Capture this before dispatching a renderer or gesture callback.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SheetToken {
    pub document: u64,
    pub sheet: SheetId,
    revision: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Selection {
    pub anchor: CellRange,
    pub focus: CellRange,
    pub range: CellRange,
}

pub struct Worksheet {
    tabs: Box<[SheetTab]>,
    present: [u64; MAX_PAGES.div_ceil(64)],
    token: SheetToken,
    pose: Pose,
    layout: Option<(u64, Viewport)>,
    geometry: Option<Geometry>,
    selection: Option<Selection>,
}

impl Worksheet {
    /// Keep the authored display order; IDs may be sparse because hidden sheets are omitted.
    /// A saved pose applies only when its sheet still exists.
    pub fn from_workbook(document: u64, info: &Value, saved: Option<(SheetId, Pose)>) -> Option<Self> {
        let entries = info["sheets"].as_array().filter(|v| !v.is_empty() && v.len() <= MAX_PAGES)?;
        let mut tabs = Vec::with_capacity(entries.len());
        let mut present = [0; MAX_PAGES.div_ceil(64)];
        for entry in entries {
            let id = read_sheet_id(&entry["index"])?;
            let (word, mask) = presence_bit(id);
            if present[word] & mask != 0 {
                return None;
            }
            present[word] |= mask;
            tabs.push(SheetTab { id, name: entry["name"].as_str()?.into() });
        }
        let exists = |id| {
            let (word, mask) = presence_bit(id);
            present.get(word).is_some_and(|bits| bits & mask != 0)
        };
        let (sheet, pose) = saved.filter(|(id, _)| exists(*id)).map_or_else(
            || (read_sheet_id(&info["activeSheet"]).filter(|&id| exists(id)).unwrap_or(tabs[0].id), Pose::HOME),
            |(id, pose)| (id, pose.normalized()),
        );
        Some(Self { tabs: tabs.into_boxed_slice(), present, token: SheetToken { document, sheet, revision: 0 },
            pose, layout: None, geometry: None, selection: None })
    }

    /// Dense private IDs index the retained parser sections. Their authored
    /// names/ordinals already belong to the text preview, not renderer tabs.
    pub(crate) fn for_text_sections(document: u64, count: usize) -> Option<Self> {
        if !(1..=MAX_PAGES).contains(&count) { return None; }
        let mut present = [0; MAX_PAGES.div_ceil(64)];
        for id in 0..count {
            let (word, mask) = presence_bit(id as SheetId);
            present[word] |= mask;
        }
        Some(Self {
            tabs: Box::default(), present, token: SheetToken { document, sheet: 0, revision: 0 },
            pose: Pose::HOME, layout: None, geometry: None, selection: None,
        })
    }

    /// Renderer-supplied tab metadata, when supplied at construction.
    pub fn tabs(&self) -> &[SheetTab] { &self.tabs }
    pub fn token(&self) -> SheetToken { self.token }
    pub fn pose(&self) -> Pose { self.pose }
    pub fn viewport_generation(&self) -> Option<u64> { self.layout.map(|(generation, _)| generation) }
    pub fn selection(&self) -> Option<Selection> { self.selection }
    pub fn geometry(&self) -> Option<&Geometry> { self.geometry.as_ref() }

    /// False for a no-op, a hidden/index-mismatched sheet, or a retired document.
    pub fn activate_tab(&mut self, document: u64, id: SheetId) -> bool {
        let (word, mask) = presence_bit(id);
        if document != self.token.document || id == self.token.sheet
            || !self.present.get(word).is_some_and(|bits| bits & mask != 0) {
            return false;
        }
        self.token.sheet = id;
        self.token.revision = self.token.revision.wrapping_add(1);
        self.pose = Pose::HOME;
        self.geometry = None;
        self.selection = None;
        true
    }

    /// Sheet metadata is immutable for the lifetime of a token. Ignore duplicate deliveries
    /// instead of rebuilding indices or losing selection while a raster refines.
    pub fn install_geometry(&mut self, token: SheetToken, geometry: Geometry) -> bool {
        if token != self.token || geometry.sheet != token.sheet || self.geometry.is_some() {
            return false;
        }
        self.geometry = Some(geometry);
        self.clamp_to_layout();
        true
    }

    /// Install a newer layout receipt from the current document. A zero-sized layout
    /// suspends input/rendering without resetting the saved camera or retiring geometry.
    pub fn update_viewport(&mut self, document: u64, generation: u64, viewport: Viewport) -> bool {
        if document != self.token.document || self.viewport_generation().is_some_and(|old| generation <= old) {
            return false;
        }
        self.layout = Some((generation, viewport));
        self.clamp_to_layout();
        true
    }

    pub fn projection(&self) -> Option<Projection<'_>> {
        Projection::new(self.geometry.as_ref()?, self.pose, self.layout?.1)
    }

    fn clamp_to_layout(&mut self) {
        if let Some(pose) = self.projection().map(|view| view.pose) {
            self.pose = pose;
        }
    }

    fn accepts_gesture(&self, token: SheetToken, generation: u64) -> bool {
        token == self.token && self.viewport_generation() == Some(generation)
    }

    /// View-space focal point and displacement are physical pixels. An unclamped
    /// transform keeps the old sheet point under the (possibly moving) focus.
    pub fn transform(&mut self, token: SheetToken, generation: u64, focus: [f64; 2],
                     pan: [f64; 2], factor: f32) -> bool {
        if !self.accepts_gesture(token, generation) || !focus.into_iter().chain(pan).all(f64::is_finite) {
            return false;
        }
        let Some((_, viewport)) = self.layout else { return false; };
        let Some(view) = self.projection() else { return false; };
        let before = view.pose;
        let factor = if factor.is_finite() && factor > 0.0 { factor } else { 1.0 };
        let mut after = Pose { zoom: (before.zoom * factor).clamp(MIN_ZOOM, MAX_ZOOM), ..before };
        let next = after.scale(viewport.density);
        let x = focus[0] - view.origin[0];
        let y = focus[1] - view.origin[1];
        after.x += x / view.scale - (x + pan[0]) / next;
        after.y += y / view.scale - (y + pan[1]) / next;
        if !after.x.is_finite() || !after.y.is_finite() { return false; }
        // Zoom changes the logical extent visible on each screen axis.
        let size = [view.size[0] * (view.scale / next), view.size[1] * (view.scale / next)];
        let pose = clamp_pose(view.geometry, after, size);
        self.set_pose(pose)
    }

    /// Accessible activation carries the submitted cell address, not a
    /// synthesized touch point chosen from a clipped/current viewport.
    pub(crate) fn select_cell(&mut self, token: SheetToken, generation: u64, row: u32, column: u32) -> bool {
        if !self.accepts_gesture(token, generation) || self.projection().is_none() { return false; }
        let Some(geometry) = self.geometry.as_ref() else { return false; };
        let one = CellRange::one(row, column);
        if !geometry.valid(one) { return false; }
        self.select(geometry.cell(row, column), false)
    }

    /// Select and reveal an authored coordinate without enumerating skipped
    /// rows or columns. The current projection determines the smallest move.
    pub(crate) fn reveal_cell(&mut self, token: SheetToken, generation: u64, row: u32, column: u32) {
        if !self.accepts_gesture(token, generation) { return; }
        let Some(view) = self.projection() else { return; };
        let hit = CellRange::one(row, column);
        if !view.geometry.valid(hit) { return; }
        let hit = view.geometry.cell(row, column);
        let pose = view.reveal(hit, 0, 0);
        self.set_pose(pose);
        self.select(hit, false);
    }

    pub fn select_at(&mut self, token: SheetToken, generation: u64, point: IPoint, extend: bool) -> bool {
        if !self.accepts_gesture(token, generation) { return false; }
        let Some(hit) = self.projection().and_then(|view| view.cell_at(point)) else { return false; };
        self.select(hit, extend)
    }

    /// First keyboard action starts in the first visible body cell. Further actions step
    /// past a merge's far edge and skip arbitrarily long runs of hidden rows/columns.
    pub fn step_selection(&mut self, token: SheetToken, generation: u64,
                          row_delta: i8, column_delta: i8, extend: bool) -> bool {
        if !self.accepts_gesture(token, generation) { return false; }
        let Some(view) = self.projection() else { return false; };
        let geometry = view.geometry;
        let Some(current) = self.selection else {
            let Some(first) = view.cell_at_local(0.0, 0.0) else { return false; };
            return self.select(first, false);
        };
        let hit = geometry.cell(
            geometry.rows.step(current.focus.first_row, current.focus.last_row, row_delta),
            geometry.columns.step(current.focus.first_column, current.focus.last_column, column_delta),
        );
        if hit == current.focus { return false; }
        let pose = view.reveal(hit, row_delta, column_delta);
        let changed = self.select(hit, extend);
        self.set_pose(pose);
        changed
    }

    pub fn clear_selection(&mut self, token: SheetToken) -> bool {
        token == self.token && self.selection.take().is_some()
    }

    fn set_pose(&mut self, pose: Pose) -> bool {
        if self.pose == pose { return false; }
        self.pose = pose;
        true
    }

    fn select(&mut self, hit: CellRange, extend: bool) -> bool {
        let Some(geometry) = self.geometry.as_ref() else { return false; };
        let anchor = if extend { self.selection.map_or(hit, |s| s.anchor) } else { hit };
        let next = Selection { anchor, focus: hit, range: geometry.expand(anchor.union(hit)) };
        if self.selection == Some(next) { return false; }
        self.selection = Some(next);
        true
    }
}

fn presence_bit(id: SheetId) -> (usize, u64) {
    let id = usize::from(id);
    (id / 64, 1 << (id % 64))
}

#[derive(Clone, Copy)]
pub struct Viewport {
    pub body: IRect,
    pub density: f64,
    pub frozen: bool,
}

/// Hold once per paint/hit pass. Pane projection and header iteration allocate nothing.
pub struct Projection<'a> {
    geometry: &'a Geometry,
    origin: [f64; 2],
    pub pose: Pose,
    pub scale: f64,
    size: [f64; 2],
    pinned: [f64; 2],
}

#[derive(Clone, Copy, Debug)]
pub struct Pane {
    /// Body-local (left, top, right, bottom) in sheet units before applying scale.
    pub bounds: [f64; 4],
    /// Add to body-local units to get logical worksheet coordinates.
    pub source_offset: [f64; 2],
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct RasterRequest {
    pub sheet: SheetId,
    pub x: f64,
    pub y: f64,
    pub scale: f64,
    pub width: u32,
    pub height: u32,
}

impl<'a> Projection<'a> {
    fn new(geometry: &'a Geometry, pose: Pose, viewport: Viewport) -> Option<Self> {
        let body = viewport.body;
        let origin = [f64::from(body.left), f64::from(body.top)];
        if body.right <= body.left || body.bottom <= body.top
            || !viewport.density.is_finite() || viewport.density <= 0.0 {
            return None;
        }
        let scale = pose.scale(viewport.density);
        let size = [(f64::from(body.right) - origin[0]) / scale,
                    (f64::from(body.bottom) - origin[1]) / scale];
        let pinned = if viewport.frozen {
            [geometry.columns.edge(geometry.freeze_columns).min(size[0] * 0.5),
             geometry.rows.edge(geometry.freeze_rows).min(size[1] * 0.5)]
        } else { [0.0, 0.0] };
        let mut view = Self { geometry, origin, pose, scale, size, pinned };
        view.pose = view.clamp(pose);
        Some(view)
    }

    fn clamp(&self, pose: Pose) -> Pose {
        clamp_pose(self.geometry, pose, self.size)
    }

    /// Whether moving farther in each direction could reveal more geometry.
    pub(crate) fn pan_availability(&self) -> [bool; 4] {
        let max = self.clamp(Pose { x: MAX_EXTENT, y: MAX_EXTENT, ..self.pose });
        [self.pose.y > 0.0, self.pose.y < max.y, self.pose.x > 0.0, self.pose.x < max.x]
    }

    pub fn panes(&self) -> impl Iterator<Item = Pane> + use<> {
        let [fx, fy] = self.pinned;
        let [right, bottom] = self.size;
        let Pose { x, y, .. } = self.pose;
        [
            Pane { bounds: [fx, fy, right, bottom], source_offset: [x, y] },
            Pane { bounds: [fx, 0.0, right, fy], source_offset: [x, 0.0] },
            Pane { bounds: [0.0, fy, fx, bottom], source_offset: [0.0, y] },
            Pane { bounds: [0.0, 0.0, fx, fy], source_offset: [0.0, 0.0] },
        ].into_iter().filter(|p| p.bounds[0] < p.bounds[2] && p.bounds[1] < p.bounds[3])
    }

    /// Header iteration skips hidden and subpixel runs; pass the painted label's required spacing.
    pub fn visible_rows(&self, pane: Pane, min_spacing_px: f64) -> impl Iterator<Item = Band> + '_ {
        self.geometry.rows.visible(pane.source_offset[1] + pane.bounds[1], pane.source_offset[1] + pane.bounds[3],
                                   finite_or(min_spacing_px, 1.0).max(1.0) / self.scale)
    }

    pub fn visible_columns(&self, pane: Pane, min_spacing_px: f64) -> impl Iterator<Item = Band> + '_ {
        self.geometry.columns.visible(pane.source_offset[0] + pane.bounds[0], pane.source_offset[0] + pane.bounds[2],
                                      finite_or(min_spacing_px, 1.0).max(1.0) / self.scale)
    }

    pub fn cell_at(&self, point: IPoint) -> Option<CellRange> {
        let x = (f64::from(point.x) - self.origin[0]) / self.scale;
        let y = (f64::from(point.y) - self.origin[1]) / self.scale;
        self.cell_at_local(x, y)
    }

    fn cell_at_local(&self, x: f64, y: f64) -> Option<CellRange> {
        if !(0.0..self.size[0]).contains(&x) || !(0.0..self.size[1]).contains(&y) { return None; }
        let col = self.geometry.columns.at(x + if x < self.pinned[0] { 0.0 } else { self.pose.x })?;
        let row = self.geometry.rows.at(y + if y < self.pinned[1] { 0.0 } else { self.pose.y })?;
        Some(self.geometry.cell(row, col))
    }

    /// Clip an intersecting band's cell in each pane before declaring a node.
    pub(crate) fn cell_pixels(&self, pane: Pane, row: Band, column: Band) -> Option<[f64; 4]> {
        self.clip_pixels(pane, [column.start, row.start, column.end, row.end])
    }

    /// Clip the logical selection separately in each pane. Coordinates are physical pixels.
    pub fn selection_pixels(&self, pane: Pane, range: CellRange) -> Option<[f64; 4]> {
        if !self.geometry.valid(range) { return None; }
        self.clip_pixels(pane, self.geometry.bounds(range))
    }

    fn clip_pixels(&self, pane: Pane, [x0, y0, x1, y1]: [f64; 4]) -> Option<[f64; 4]> {
        let [x, y] = pane.source_offset;
        let [l, t, r, b] = pane.bounds;
        let [l, t, r, b] = [(x0 - x).max(l), (y0 - y).max(t), (x1 - x).min(r), (y1 - y).min(b)];
        (l < r && t < b).then(|| [self.origin[0] + l * self.scale, self.origin[1] + t * self.scale,
                                   self.origin[0] + r * self.scale, self.origin[1] + b * self.scale])
    }

    /// All nonempty panes share one sampling scale and one combined pixel budget.
    /// Tag asynchronous results with the sheet token and the requested projection/palette.
    pub fn raster_requests(&self) -> impl Iterator<Item = (Pane, RasterRequest)> + '_ {
        let scale = self.raster_scale();
        self.panes().filter_map(move |pane| self.raster_request_at(pane, scale?).map(|request| (pane, request)))
    }

    fn raster_scale(&self) -> Option<f64> {
        let [fx, fy] = self.pinned;
        let w = self.size[0].min(self.geometry.columns.end() - self.pose.x).max(fx);
        let h = self.size[1].min(self.geometry.rows.end() - self.pose.y).max(fy);
        let axis_pixels = |fixed: f64, all: f64, scale: f64| {
            [(fixed * scale).ceil() as u64, ((all - fixed) * scale).ceil() as u64]
        };
        let fits = |scale| {
            let [left, right] = axis_pixels(fx, w, scale);
            let [top, bottom] = axis_pixels(fy, h, scale);
            left.max(right).max(top).max(bottom) <= u64::from(REGION_MAX_SIDE)
                && (left + right) * (top + bottom) <= OUTPUT_PIXELS
        };
        if fits(self.scale) { return Some(self.scale); }
        // The side cap belongs to each request; charge the sum of their rounded areas.
        // Two ceil operations per axis can add <2 pixels to dimensions of at most
        // 2*REGION_MAX_SIDE. Leave that area out of the analytic fit, then check exactly.
        let max_piece = fx.max(w - fx).max(fy).max(h - fy);
        let side = f64::from(REGION_MAX_SIDE - 1);
        let area = (OUTPUT_PIXELS - 8 * u64::from(REGION_MAX_SIDE) - 4) as f64;
        let scale = self.scale.min(side / max_piece).min((area / (w * h)).sqrt()).max(0.0625);
        fits(scale).then_some(scale)
    }

    fn raster_request_at(&self, pane: Pane, scale: f64) -> Option<RasterRequest> {
        let [l, t, r, b] = pane.bounds;
        let [ox, oy] = pane.source_offset;
        let x = ox + l;
        let y = oy + t;
        let w = r.min(self.geometry.columns.end() - ox) - l;
        let h = b.min(self.geometry.rows.end() - oy) - t;
        if w <= 0.0 || h <= 0.0 { return None; }
        Some(RasterRequest { sheet: self.geometry.sheet, x, y, scale,
            width: (w * scale).ceil() as u32, height: (h * scale).ceil() as u32 })
    }

    fn reveal(&self, range: CellRange, row_delta: i8, column_delta: i8) -> Pose {
        let [l, t, r, b] = self.geometry.bounds(range);
        self.clamp(Pose {
            x: reveal_axis(self.pose.x, self.size[0], self.pinned[0], l, r, column_delta),
            y: reveal_axis(self.pose.y, self.size[1], self.pinned[1], t, b, row_delta),
            ..self.pose
        })
    }
}

fn clamp_pose(geometry: &Geometry, pose: Pose, size: [f64; 2]) -> Pose {
    Pose {
        x: pose.x.clamp(0.0, (geometry.columns.end() - size[0]).max(0.0)),
        y: pose.y.clamp(0.0, (geometry.rows.end() - size[1]).max(0.0)),
        ..pose
    }
}

fn reveal_axis(camera: f64, viewport: f64, pinned: f64, start: f64, end: f64, direction: i8) -> f64 {
    if end <= pinned { return camera; }
    let current = camera + pinned;
    let runway = viewport - pinned;
    let start = start.max(pinned);
    if start >= current && end <= current + runway { return camera; }
    let target = if end - start <= runway {
        if start < current { start } else { end - runway }
    } else if direction < 0 {
        start
    } else if direction > 0 || end <= current {
        end - runway
    } else if start >= current + runway {
        start
    } else {
        current
    };
    target - pinned
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn info() -> Value {
        json!({"activeSheet":9,"sheets":[{"index":9,"name":"Current"},{"index":2,"name":"Summary"}]})
    }

    fn metadata(sheet: SheetId) -> Value {
        json!({
            "index":sheet,"rowCount":8,"columnCount":6,"width":160,"height":160,
            "rowEdges":[0,0,8,8,8,25,48,100,160],"columnEdges":[0,5,5,20,55,100,160],
            "freezeRows":2,"freezeColumns":1,"merges":[],"omittedMergeBounds":null
        })
    }

    fn ready(pose: Pose) -> Worksheet {
        let mut worksheet = Worksheet::from_workbook(7, &info(), Some((9, pose))).unwrap();
        let token = worksheet.token();
        assert!(worksheet.install_geometry(token, Geometry::from_sheet_metadata(&metadata(9)).unwrap()));
        assert!(worksheet.update_viewport(7, 1, viewport(false)));
        worksheet
    }

    fn viewport(frozen: bool) -> Viewport {
        Viewport { body: IRect::new(100, 200, 140, 240), density: 1.0, frozen }
    }

    #[test]
    fn hidden_runs_use_half_open_edges_and_header_iteration_skips_subpixels() {
        let g = Geometry::from_sheet_metadata(&metadata(9)).unwrap();
        assert_eq!(g.rows.at(0.0), Some(1));
        assert_eq!(g.rows.at(8.0), Some(4));
        assert_eq!(g.rows.at(160.0), None);
        assert_eq!(g.rows.at(f64::NAN), None);
        assert_eq!(g.rows.step(1, 1, 1), 4);
        assert_eq!(g.rows.step(4, 4, -1), 1);
        assert_eq!(g.rows.visible(0.0, 25.0, 0.0).map(|b| b.index).collect::<Vec<_>>(), [1, 4]);
        assert_eq!(g.rows.visible(0.0, 48.0, 30.0).map(|b| b.index).collect::<Vec<_>>(), [1, 5]);

        let mut edges = vec![0.0; WIRE_MAX_ROWS as usize + 1];
        edges[WIRE_MAX_ROWS as usize] = 28.0;
        let hidden = Axis::Variable(edges.into_boxed_slice());
        assert_eq!(hidden.visible(0.0, 1.0, 0.0).next().unwrap().index, WIRE_MAX_ROWS - 1);
    }

    #[test]
    fn pan_and_zoom_anchor_to_the_physical_focus_until_a_sheet_edge() {
        let mut sheet = ready(Pose { x: 20.0, y: 30.0, zoom: 1.0 });
        let token = sheet.token();
        assert!(sheet.transform(token, 1, [115.0, 213.0], [3.0, -1.0], 2.0));
        assert_eq!(sheet.pose(), Pose { x: 26.0, y: 37.0, zoom: 2.0 });
        assert!(!sheet.transform(token, 1, [f64::NAN, 213.0], [0.0; 2], 2.0));

        let mut edge = ready(Pose { x: 120.0, y: 120.0, zoom: 1.0 });
        assert!(edge.transform(edge.token(), 1, [100.0, 200.0], [0.0; 2], 0.5));
        assert_eq!(edge.pose(), Pose { x: 80.0, y: 80.0, zoom: 0.5 });
        let hidden = Viewport { body: IRect::new(0, 0, 0, 0), ..viewport(false) };
        assert!(edge.update_viewport(7, 2, hidden));
        assert!(!edge.update_viewport(7, 1, viewport(false)));
        assert!(edge.projection().is_none());
        assert_eq!(edge.pose().x, 80.0);
    }

    #[test]
    fn frozen_pane_hit_clip_and_raster_share_a_boundary() {
        let mut worksheet = ready(Pose { x: 35.0, y: 30.0, zoom: 1.0 });
        assert!(worksheet.update_viewport(7, 2, viewport(true)));
        let p = worksheet.projection().unwrap();
        let [body, _, _, corner]: [Pane; 4] = p.panes().collect::<Vec<_>>().try_into().unwrap();
        assert_eq!(p.cell_at(IPoint::new(104, 207)), Some(CellRange::one(1, 0)));
        assert_eq!(p.cell_at(IPoint::new(105, 208)), Some(CellRange::one(5, 3)));
        assert_eq!(p.cell_at(IPoint::new(140, 239)), None);
        assert_eq!(p.visible_columns(body, 12.0).next().unwrap().index, 3);
        assert_eq!(p.raster_requests().next().map(|(_, request)| request),
            Some(RasterRequest { sheet: 9, x: 40.0, y: 38.0, scale: 1.0, width: 35, height: 32 }));
        assert_eq!(p.selection_pixels(corner, CellRange::one(1, 0)), Some([100.0, 200.0, 105.0, 208.0]));
        assert_eq!(p.selection_pixels(body, CellRange::one(1, 0)), None);
        assert!(worksheet.step_selection(worksheet.token(), 2, 0, 1, false));
        assert_eq!(worksheet.selection().unwrap().focus, CellRange::one(1, 0));
    }

    #[test]
    fn merged_selection_closes_over_transitive_intersections_and_checks_copy_limits() {
        let mut v = metadata(9);
        v["merges"] = json!([[2,2,4,2],[4,0,5,1]]);
        v["omittedMergeBounds"] = json!([6,0,7,5]);
        let g = Geometry::from_sheet_metadata(&v).unwrap();
        assert_eq!(g.cell(4, 2), CellRange { first_row: 2, first_column: 2, last_row: 4, last_column: 2 });
        let selected = CellRange { first_row: 1, first_column: 0, last_row: 2, last_column: 2 };
        assert_eq!(g.expand(selected), CellRange { last_row: 5, ..selected });
        assert!(g.can_copy(CellRange::one(7, 5)));
        assert!(!g.can_copy(CellRange { last_row: 6, ..selected }));
    }

    #[test]
    fn tabs_preserve_owner_order_and_reject_stale_results_after_round_trip() {
        let mut worksheet = Worksheet::from_workbook(7, &info(), Some((0, Pose::HOME))).unwrap();
        assert_eq!(worksheet.tabs().iter().map(|tab| tab.id).collect::<Vec<_>>(), [9, 2]);
        assert_eq!(worksheet.token().sheet, 9);
        let first = worksheet.token();
        assert!(worksheet.install_geometry(first, Geometry::from_sheet_metadata(&metadata(9)).unwrap()));
        assert!(worksheet.update_viewport(7, 1, viewport(false)));
        assert!(worksheet.select_at(first, 1, IPoint::new(102, 202), false));
        assert!(!worksheet.activate_tab(11, 2));
        assert!(!worksheet.activate_tab(7, 9));
        assert!(worksheet.selection().is_some());
        assert!(worksheet.activate_tab(7, 2));
        assert!(worksheet.activate_tab(7, 9));
        assert_eq!(worksheet.pose(), Pose::HOME);
        assert!(worksheet.selection().is_none());
        assert!(!worksheet.install_geometry(first, Geometry::from_sheet_metadata(&metadata(9)).unwrap()));
        let current = worksheet.token();
        assert!(!worksheet.install_geometry(current, Geometry::from_sheet_metadata(&metadata(2)).unwrap()));
        assert!(worksheet.install_geometry(current, Geometry::from_sheet_metadata(&metadata(9)).unwrap()));
        assert!(worksheet.step_selection(current, 1, 0, 1, false));
        assert!(worksheet.step_selection(current, 1, 1, 1, true));
        assert_eq!(worksheet.selection().unwrap().range,
            CellRange { first_row: 1, first_column: 0, last_row: 4, last_column: 2 });
    }

    #[test]
    fn oversize_raster_is_bounded_and_covers_the_pane() {
        let g = Geometry::from_sheet_metadata(&json!({
            "index":9,"rowCount":1,"columnCount":1,"width":30000,"height":30000,
            "rowEdges":[0,30000],"columnEdges":[0,30000],"freezeRows":0,"freezeColumns":0,"merges":[]
        })).unwrap();
        let view = Projection::new(&g, Pose::HOME, Viewport {
            body: IRect::new(0, 0, 8192, 4096), density: 1.0, frozen: false,
        }).unwrap();
        let (_, request) = view.raster_requests().next().unwrap();
        assert!(request.width <= REGION_MAX_SIDE && request.height <= REGION_MAX_SIDE);
        assert!(u64::from(request.width) * u64::from(request.height) <= OUTPUT_PIXELS);
        assert!(request.scale < 1.0);
        assert!(f64::from(request.width) / request.scale >= 8192.0);
        assert!(f64::from(request.height) / request.scale >= 4096.0);
    }
    #[test]
    fn frozen_split_does_not_multiply_the_render_budget() {
        let g = Geometry::from_sheet_metadata(&json!({
            "index":9,"rowCount":2,"columnCount":2,"width":10000,"height":10000,
            "rowEdges":[0,2048,10000],"columnEdges":[0,2048,10000],
            "freezeRows":1,"freezeColumns":1,"merges":[]
        })).unwrap();
        let view = Projection::new(&g, Pose::HOME, Viewport {
            body: IRect::new(0, 0, 4096, 4096), density: 1.0, frozen: true,
        }).unwrap();
        let scale = view.raster_scale().unwrap();
        let requests: Vec<_> = view.raster_requests().collect();
        assert_eq!(requests.len(), 4);
        assert!(requests.iter().all(|(pane, request)| {
            let [left, top, right, bottom] = pane.bounds;
            request.scale == scale && f64::from(request.width) / scale >= right - left
                && f64::from(request.height) / scale >= bottom - top
        }));
        let pixels: u64 = requests.iter().map(|(_, r)| u64::from(r.width) * u64::from(r.height)).sum();
        assert!(pixels <= OUTPUT_PIXELS && pixels > OUTPUT_PIXELS / 2);
    }

    #[test]
    fn old_layout_cannot_clamp_pan_or_select_on_the_same_sheet() {
        let mut sheet = ready(Pose { x: 120.0, y: 120.0, zoom: 1.0 });
        let token = sheet.token();
        let small = Viewport { body: IRect::new(100, 200, 120, 220), ..viewport(false) };
        assert!(sheet.update_viewport(7, 2, small));
        assert!(!sheet.update_viewport(7, 1, viewport(false)));
        assert!(!sheet.update_viewport(8, 3, viewport(false)));
        assert!(!sheet.transform(token, 1, [110.0, 210.0], [25.0, 0.0], 2.0));
        assert!(!sheet.select_at(token, 1, IPoint::new(101, 201), false));
        assert!(sheet.select_at(token, 2, IPoint::new(101, 201), false));
        assert_eq!(sheet.pose(), Pose { x: 120.0, y: 120.0, zoom: 1.0 });
    }

    #[test]
    fn exact_minimum_scale_and_per_pane_side_limits_remain_admissible() {
        let g = Geometry::from_sheet_metadata(&json!({
            "index":9,"rowCount":1,"columnCount":2,"width":140000,"height":30000,
            "rowEdges":[0,30000],"columnEdges":[0,40000,140000],
            "freezeRows":0,"freezeColumns":1,"merges":[]
        })).unwrap();
        let pose = Pose { zoom: 0.25, ..Pose::HOME };
        let one = Projection::new(&g, pose, Viewport {
            body: IRect::new(0, 0, 16384, 4096), density: 1.0, frozen: false,
        }).unwrap();
        let (_, exact) = one.raster_requests().next().unwrap();
        assert_eq!((exact.width, exact.height, exact.scale), (4096, 1024, 0.0625));

        let split = Projection::new(&g, pose, Viewport {
            body: IRect::new(0, 0, 20000, 400), density: 1.0, frozen: true,
        }).unwrap();
        let requests: Vec<_> = split.raster_requests().map(|(_, request)| request).collect();
        assert_eq!(requests.len(), 2);
        assert!(requests.iter().all(|r| r.width <= REGION_MAX_SIDE && r.height <= REGION_MAX_SIDE));
        assert!(requests.iter().map(|r| r.width).sum::<u32>() > REGION_MAX_SIDE);
    }

}
