//! Native, viewport-scoped view of picker-decoded values, not worksheet layout.
use super::{Label, TextPreview, reader_actions};
use crate::worksheet::{Geometry, MAX_ZOOM, MIN_ZOOM, Pose, SheetId, SheetToken, Viewport, Worksheet};
use native_ui::{IPoint, IRect, dsl::{ActionId, Content, Node}, ui};
use smallthingz_native_ui::alldoc::{
    ReaderAction, ReaderActions, ReaderPaging, ReaderPalette, ReaderSectionLayout, ReaderText,
};
use std::{fmt::{self, Write as _}, ops::Range};

const SCOPE: &str = "Decoded cell values · not workbook layout\nRow/column visibility and formatting are not applied.";
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
struct Address(u32, u32);

impl fmt::Display for Address {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        // The same address formatting as the text reader; no inferred value.
        Label::SheetCell { row: self.0, column: self.1 as u16 }.fmt(f)
    }
}

/// This is a one-line button caption, never the value sent to the field.
/// Strip formatting controls that can reorder the trusted cell address; do
/// not touch RTL letters, joining marks, combining marks, or the Copy text.
fn append_caption(label: &mut String, value: &str) {
    let mut chars = value.chars();
    for c in chars.by_ref().take(48) {
        match c {
            '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{206f}' => {}
            '\u{2028}' | '\u{2029}' => label.push(' '),
            c if c.is_control() => label.push(' '),
            c => label.push(c),
        }
    }
    if chars.next().is_some() { label.push('…'); }
}

// Bind a command to the address it described when presented, not just its caption.
#[derive(Clone, Copy, PartialEq, Eq)]
enum CellCommand { Clear(Address), First(Address) }

impl CellCommand {
    fn label(self) -> &'static str {
        match self {
            Self::Clear(_) => "Clear cell selection",
            Self::First(_) => "Select first visible cell",
        }
    }
}

struct Entry {
    address: Address,
    block: u32,
}

struct Sheet {
    entries: Range<usize>,
    rows: u32,
    columns: u32,
}

struct Visible {
    address: Address,
    action: ActionId,
    bounds: IRect,
    label: Box<str>,
}

const UP: usize = 0;
const DOWN: usize = 1;
const LEFT: usize = 2;
const RIGHT: usize = 3;
const ZOOM_OUT: usize = 4;
const ZOOM_IN: usize = 5;
const PREVIOUS_SHEET: usize = 6;
const NEXT_SHEET: usize = 7;
const MODE: usize = 8;
const CONTROL_LABELS: [&str; 6] = ["Pan up", "Pan down", "Pan left", "Pan right", "Zoom out", "Zoom in"];
// Match the directional scroll and zoom actions of the stock worksheet.
const PAGE_FRACTION: f64 = 0.8;
const ZOOM_STEP: f32 = 1.5;

#[derive(PartialEq, Eq)]
struct StatusKey {
    sheet: SheetToken,
    selected: Option<Address>,
    inline_viewport: Option<(Address, u16)>,
}

pub(super) struct Grid {
    worksheet: Worksheet,
    // Compact address -> text block index. The same owned text backs both
    // views; build once on the existing picker worker, never on pan/paint.
    entries: Box<[Entry]>,
    sheets: Box<[Sheet]>,
    controls: [ActionId; 9],
    control_mask: u16,
    showing: bool,
    pending_anchor: Option<Address>,
    status_key: Option<StatusKey>,
    status: String,
    selected_label: String,
    location_key: Option<(Address, u16)>,
    location: String,
    viewport: Option<IRect>,
    density: f64,
    visible: Vec<Visible>,
    projection: Option<(SheetToken, Pose)>,
    showing_field: Option<ActionId>,
    selection_action: Option<(CellCommand, ActionId)>,
}

impl Grid {
    pub(super) fn new(preview: &TextPreview) -> Option<Self> {
        let controls = reader_actions::<9>()?;
        let mut worksheet =
            Worksheet::for_text_sections(u64::from(controls[MODE].0), preview.sheet_starts.len())?;
        let mut entries = Vec::new();
        let mut sheets = Vec::with_capacity(preview.sheet_starts.len());
        for (sheet, &start) in preview.sheet_starts.iter().enumerate() {
            let end = preview.sheet_starts.get(sheet + 1).copied().unwrap_or(preview.blocks.len());
            let first = entries.len();
            let (mut rows, mut columns) = (1, 1);
            for (offset, block) in preview.blocks[start..end].iter().enumerate() {
                match block.kind {
                    Label::SheetCell { row, column } => {
                        let column = u32::from(column);
                        let block = u32::try_from(start + offset).ok()?;
                        entries.push(Entry { address: Address(row, column), block });
                        rows = rows.max(row + 1);
                        columns = columns.max(column + 1);
                    }
                    Label::Sheet => {}
                    // If any decoded cell lacks a confirmed address, retain
                    // the old text reader rather than misplace or discard it.
                    _ => return None,
                }
            }
            let slice = &mut entries[first..];
            slice.sort_unstable_by_key(|entry| entry.address);
            if slice.windows(2).any(|pair| pair[0].address == pair[1].address) { return None; }
            sheets.push(Sheet { entries: first..entries.len(), rows, columns });
        }
        if entries.is_empty() { return None; }
        let first = sheets.first()?;
        let token = worksheet.token();
        worksheet.install_geometry(token, Geometry::text_cells(token.sheet, first.rows, first.columns));
        Some(Self {
            worksheet, entries: entries.into_boxed_slice(), sheets: sheets.into_boxed_slice(),
            controls, control_mask: 0,
            showing: false, pending_anchor: None,
            status_key: None, status: String::new(), selected_label: String::new(),
            location_key: None, location: String::new(),
            viewport: None, density: 1.0, visible: Vec::new(), projection: None, showing_field: None, selection_action: None,
        })
    }

    pub(super) fn invalidate_layout(&mut self) {
        self.selection_action = None;
        self.control_mask = 0;
        self.viewport = None;
        self.projection = None;
        self.visible.clear();
    }

    pub(super) fn showing(&self) -> bool { self.showing }
    pub(super) fn mode_action(&self) -> ActionId { self.controls[MODE] }
    pub(super) fn sheet(&self) -> usize { usize::from(self.worksheet.token().sheet) }

    pub(super) fn toggle(&mut self, text_sheet: usize, text_cell: Option<(u32, u32)>) -> bool {
        if !self.showing {
            if !self.begin_grid_visit(text_sheet) { return false; }
            // The caller's cell came from this immutable preview and Grid::new
            // indexed every located cell. Honor the current text item even if
            // it is the fallback from a grid gap and the cursor did not move.
            self.pending_anchor = text_cell.map(|(row, column)| Address(row, column))
                .or(self.selected()).or_else(|| self.first_address());
        } else {
            if !self.renew_text_mode() { return false; }
            self.selection_action = None;
            // Retire widget-local selection when leaving the mounted grid.
            self.showing_field = None;
            self.visible.clear();
            self.projection = None;
        }
        self.showing = !self.showing;
        self.control_mask = 0;
        true
    }

    fn selected_block(&self) -> Option<usize> {
        self.selected().and_then(|address| self.entry(address))
    }

    /// A reveal can be waiting for a usable viewport; the text fallback must
    /// still return to that cell, not an old selection or the start of sheet.
    pub(super) fn text_block(&self) -> Option<usize> {
        self.pending_anchor.and_then(|address| self.entry(address)).or_else(|| self.selected_block())
    }

    fn sheet_data(&self) -> &Sheet { &self.sheets[self.sheet()] }

    fn first_address(&self) -> Option<Address> {
        self.entries[self.sheet_data().entries.clone()].first().map(|entry| entry.address)
    }

    fn value<'a>(&self, preview: &'a TextPreview, address: Address) -> Option<&'a str> {
        self.entry(address).map(|block| &*preview.blocks[block].text)
    }

    fn update_status(&mut self, preview: &TextPreview, active: Option<Address>, separate_location: bool) {
        // Selection can stay put while the camera moves. Derive the visible
        // corner from the clamped projection, not the selection or a pan request.
        let viewport = self.viewport.and_then(|b| {
            if self.sheet_data().entries.is_empty() { return None; }
            let first = self.worksheet.projection()?.cell_at(IPoint::new(b.left, b.top))?;
            Some((Address(first.first_row, first.first_column), (self.worksheet.pose().zoom * 100.0) as u16))
        });
        if self.location_key != viewport {
            self.location_key = viewport;
            self.location.clear();
            if let Some((first, percent)) = viewport {
                write!(self.location, "Viewport {first} · {percent}%").unwrap();
            }
        }
        let inline_viewport = viewport.filter(|_| !separate_location);
        let key = StatusKey { sheet: self.worksheet.token(), selected: active, inline_viewport };
        if self.status_key.as_ref() == Some(&key) { return; }
        self.status_key = Some(key);
        self.status.clear();
        let sheet = self.sheet();
        self.status.push_str(&preview.sections[sheet]);
        if preview.partial { self.status.push_str(" · partial preview"); }
        self.selected_label.clear();
        if let Some(address) = active {
            let label = address.to_string();
            self.status.push_str(" · selected ");
            self.status.push_str(&label);
            let value = self.value(preview, address);
            self.selected_label.push_str("Selected: ");
            self.selected_label.push_str(&label);
            if let Some(value) = value {
                self.selected_label.push_str(": ");
                append_caption(&mut self.selected_label, value);
            }
        }
        if inline_viewport.is_some() {
            self.status.push('\n');
            self.status.push_str(&self.location);
        }
    }

    fn entry(&self, address: Address) -> Option<usize> {
        let entries = &self.entries[self.sheet_data().entries.clone()];
        let at = entries.binary_search_by_key(&address, |entry| entry.address).ok()?;
        Some(entries[at].block as usize)
    }

    fn selected(&self) -> Option<Address> {
        let hit = self.worksheet.selection()?.focus;
        Some(Address(hit.first_row, hit.first_column))
    }

    pub(super) fn renew_text_mode(&mut self) -> bool {
        let Some([mode]) = reader_actions() else { return false; };
        self.controls[MODE] = mode;
        true
    }

    // A sheet change or reentry mounts a new grid. Reserve its whole set of
    // actions before touching the selection; ordinary redraws keep their IDs.
    fn begin_grid_visit(&mut self, next: usize) -> bool {
        let Some(data) = self.sheets.get(next) else { return false; };
        let Some(controls) = reader_actions() else { return false; };
        if next != self.sheet() {
            let id = next as SheetId;
            if !self.worksheet.activate_tab(self.worksheet.token().document, id) { return false; }
            self.worksheet.install_geometry(self.worksheet.token(), Geometry::text_cells(id, data.rows, data.columns));
            self.pending_anchor = self.first_address();
        }
        self.selection_action = None;
        self.controls = controls;
        self.control_mask = 0;
        self.visible.clear();
        self.projection = None;
        self.showing_field = None;
        true
    }

    fn bind_selection_action(&mut self, command: Option<CellCommand>) -> Option<(CellCommand, ActionId)> {
        if self.selection_action.map(|(c, _)| c) != command {
            self.selection_action = command.and_then(|c| reader_actions::<1>().map(|[id]| (c, id)));
        }
        self.selection_action
    }

    pub(super) fn activate(&mut self, action: ActionId) -> bool {
        if let Some((command, _)) = self.selection_action.filter(|&(_, id)| id == action) {
            let token = self.worksheet.token();
            let active = self.pending_anchor.or_else(|| self.selected());
            let applied = match command {
                CellCommand::Clear(address) if active == Some(address) => {
                    let pending = self.pending_anchor.take().is_some();
                    self.worksheet.clear_selection(token) || pending
                }
                CellCommand::First(address) if active.is_none()
                    && self.projection == Some((token, self.worksheet.pose()))
                    && self.visible.first().is_some_and(|cell| cell.address == address) =>
                    self.worksheet.viewport_generation().is_some_and(|generation|
                        self.worksheet.select_cell(token, generation, address.0, address.1)),
                _ => false,
            };
            if applied { self.selection_action = None; self.showing_field = None; }
            return applied;
        }
        if let Some(control) = self.controls.iter().position(|&id| id == action) {
            if self.control_mask & (1 << control) == 0 { return false; }
            return match control {
                PREVIOUS_SHEET => self.sheet().checked_sub(1).is_some_and(|next| self.begin_grid_visit(next)),
                NEXT_SHEET => self.begin_grid_visit(self.sheet() + 1),
                UP..=ZOOM_IN => self.move_view(control),
                _ => false,
            };
        }
        if self.projection != Some((self.worksheet.token(), self.worksheet.pose())) { return false; }
        let Some(cell) = self.visible.iter().find(|cell| cell.action == action) else { return false; };
        let Some(generation) = self.worksheet.viewport_generation() else { return false; };
        let Address(row, column) = cell.address;
        let prior = self.selected();
        if !self.worksheet.select_cell(self.worksheet.token(), generation, row, column) { return false; }
        if self.selected() != prior { self.selection_action = None; self.showing_field = None; }
        true
    }

    fn move_view(&mut self, control: usize) -> bool {
        let Some(viewport) = self.viewport else { return false; };
        let width = f64::from(viewport.right - viewport.left);
        let height = f64::from(viewport.bottom - viewport.top);
        let focus = [f64::from(viewport.left) + width * 0.5,
                     f64::from(viewport.top) + height * 0.5];
        let mut pan = [0.0, 0.0];
        let factor = match control {
            UP => { pan[1] = height * PAGE_FRACTION; 1.0 }
            DOWN => { pan[1] = height * -PAGE_FRACTION; 1.0 }
            LEFT => { pan[0] = width * PAGE_FRACTION; 1.0 }
            RIGHT => { pan[0] = width * -PAGE_FRACTION; 1.0 }
            ZOOM_OUT => 1.0 / ZOOM_STEP,
            ZOOM_IN => ZOOM_STEP,
            _ => return false,
        };
        let Some(generation) = self.worksheet.viewport_generation() else { return false; };
        let moved = self.worksheet.transform(self.worksheet.token(), generation, focus, pan, factor);
        if moved { self.control_mask = 0; }
        moved
    }

    fn project(&mut self, bounds: IRect, density: f64, preview: &TextPreview) {
        if self.viewport != Some(bounds) || self.density != density {
            let token = self.worksheet.token();
            let generation = self.worksheet.viewport_generation().unwrap_or(0) + 1;
            self.worksheet.update_viewport(token.document, generation,
                Viewport { body: bounds, density, frozen: false });
            self.viewport = Some(bounds);
            self.density = density;
            self.visible.clear();
            self.projection = None;
        }

        if let Some(Address(row, column)) = self.pending_anchor {
            if self.worksheet.projection().is_some() {
                self.pending_anchor = None;
                if let Some(generation) = self.worksheet.viewport_generation() {
                    self.worksheet.reveal_cell(self.worksheet.token(), generation, row, column);
                }
                // The compact body may already be displaying this anchor.
                if self.selected() != Some(Address(row, column)) { self.showing_field = None; }
            }
        }

        let key = (self.worksheet.token(), self.worksheet.pose());
        if self.projection == Some(key) { return; }
        self.projection = Some(key);
        let mut old = std::mem::take(&mut self.visible).into_iter().peekable();
        let mut next = Vec::new();
        if self.sheet_data().entries.is_empty() {
            self.visible.clear();
            return;
        }
        if let Some(view) = self.worksheet.projection() {
            if let Some(pane) = view.panes().next() {
                let columns: Vec<_> = view.visible_columns(pane, 1.0).collect();
                for row in view.visible_rows(pane, 1.0) {
                    for &column in &columns {
                        let Some([l, t, r, b]) = view.cell_pixels(pane, row, column) else { continue; };
                        let bounds = IRect::new(l.round() as i32, t.round() as i32,
                                                r.round() as i32, b.round() as i32);
                        if bounds.left >= bounds.right || bounds.top >= bounds.bottom { continue; }
                        let address = Address(row.index, column.index);
                        while old.peek().is_some_and(|cell| cell.address < address) { old.next(); }
                        if old.peek().is_some_and(|cell| cell.address == address) {
                            let mut cell = old.next().unwrap();
                            cell.bounds = bounds;
                            next.push(cell);
                        } else if let Some([action]) = reader_actions::<1>() {
                            let mut label = address.to_string();
                            if let Some(value) = self.value(preview, address) {
                                label.push_str(": ");
                                append_caption(&mut label, value);
                            }
                            next.push(Visible { address, action, bounds, label: label.into_boxed_str() });
                        }
                    }
                }
            }
        }
        self.visible = next;
    }

    // The shared layout can omit section controls when vertical space is
    // exhausted. Accept only enabled destinations in the submitted chrome.
    fn sheet_mask(root: &Node<'_>, controls: [ActionId; 2]) -> u16 {
        let Content::Frame { children } = root.content else { return 0; };
        children.iter().fold(0, |bits, child| {
            let Content::Button { action, enabled: true, .. } = child.content else { return bits; };
            if child.bounds.right <= child.bounds.left || child.bounds.bottom <= child.bounds.top { return bits; }
            controls.iter().position(|&id| id == action)
                .map_or(bits, |i| bits | (1 << (PREVIOUS_SHEET + i)))
        })
    }

    pub(super) fn with_node<R>(&mut self, width: i32, height: i32, density: f32, font: f32,
        preview: &TextPreview, back: ActionId, palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let sheet = self.sheet();
        let paging = (self.sheets.len() > 1).then_some(ReaderPaging {
            previous: ReaderAction { label: "Previous sheet", action: self.controls[PREVIOUS_SHEET].0, enabled: sheet > 0 },
            next: ReaderAction { label: "Next sheet", action: self.controls[NEXT_SHEET].0, enabled: sheet + 1 < self.sheets.len() },
        });
        let layout = ReaderSectionLayout::new(width, height, density, font, paging);
        let (w, h) = layout.body_size();
        let density = f64::from(density);
        let scaled = density * f64::from(font).max(1.0);
        // Keep the physical viewport cap proportional to the actual
        // projection scale even at pathological resource scales. Declarations
        // stay bounded by physical viewport, including at minimum zoom.
        let unit = scaled.clamp(0.25, 64.0);
        let dp = |n: f64| (unit * n).round().max(1.0) as i32;
        // Round up in physical pixels and never squeeze the stock actions.
        // Account for both rows and the narrowest of the three equal columns.
        let target = (48.0 * density).ceil().max(1.0) as i32;
        let row = (48.0 * scaled).ceil().max(1.0) as i32;
        let toolbar = row.saturating_mul(2);
        let dock = dp(64.0).min(h / 4);
        let bottom = (h - dock).min(toolbar.saturating_add(dp(960.0)));
        let usable = w / 3 >= target && w >= dp(192.0) && bottom - toolbar >= dp(36.0);
        let has_entries = !self.sheet_data().entries.is_empty();
        // Do not crowd out existing controls or the readable value on short windows.
        let space = if usable {
            h - dock - toolbar >= row.saturating_add(dp(36.0))
        } else {
            (self.pending_anchor.is_some() || self.selected().is_some())
                && h >= row.saturating_add(target.max(dp(24.0)))
        };
        let command_height = if has_entries && w >= target && space { row } else { 0 };
        let content_h = h - command_height;
        let bottom = (content_h - dock).min(toolbar.saturating_add(dp(960.0)));
        // A separate line keeps the camera readable even with a long sheet
        // title. On short windows retain the existing controls and cell band.
        let separate_location = usable && bottom - toolbar >= dp(36.0) + dp(28.0);
        let grid_top = if separate_location { toolbar + dp(28.0) } else { toolbar };
        let rect = if usable { IRect::new(0, grid_top, w.min(dp(1536.0)), bottom) }
            else { IRect::new(0, 0, 0, 0) };
        self.project(rect, unit, preview);

        // A pending text-to-grid reveal identifies a decoded cell even when
        // the window cannot project the grid. Reading it must not move the camera.
        let active = self.pending_anchor.or_else(|| self.selected());
        let selected_value = active.and_then(|address| self.value(preview, address));
        let command = if command_height > 0 {
            active.map(CellCommand::Clear).or_else(|| self.visible.first().map(|c| CellCommand::First(c.address)))
        } else { None };
        let command_node = self.bind_selection_action(command).map(|(c, id)|
            ui!(button(IRect::new(0, content_h, w, h), None, c.label(), id, true)));
        let fits_value = w >= target && content_h >= target.max(dp(24.0));
        if !(usable || fits_value) || !selected_value.is_some_and(|value| !value.is_empty()) {
            self.showing_field = None;
        } else if self.showing_field.is_none() {
            self.showing_field = reader_actions::<1>().map(|[id]| id);
        }
        self.update_status(preview, active, separate_location);
        let section_ids = [self.controls[PREVIOUS_SHEET], self.controls[NEXT_SHEET]];

        let text = ReaderText { scope: SCOPE, status: &self.status, body: "" };
        let reader_actions = ReaderActions {
            back: ReaderAction { label: "Back to Home", action: back.0, enabled: true },
            paging: None,
        };
        #[cfg(target_os = "android")]
        let declaration = self.showing_field.zip(selected_value.filter(|s| !s.is_empty())).map(|(action, value)| {
            use native_ui::dsl::{TextField, TextFieldDeclaration};
            TextFieldDeclaration { action, field: TextField { read_only: true, ..TextField::new(value, "Selected cell value") } }
        });
        let value_node = |bounds| {
            #[cfg(target_os = "android")]
            if let Some(declaration) = declaration.as_ref() {
                return Node::selectable_text(bounds, None, declaration);
            }
            ui!(text(bounds, None, selected_value.unwrap_or("")))
        };
        if !usable || !has_entries {
            let live = &mut self.control_mask;
            if let Some(button) = command_node {
                let field = IRect::new(0, 0, w, content_h);
                let value = if selected_value.is_some_and(|s| !s.is_empty()) { value_node(field) }
                    else { ui!(text(field, None, "No decoded value at this address.")) };
                let children = [value, button];
                return layout.with_body_node(text, reader_actions, palette,
                    |bounds, _| ui!(frame(bounds, None, &children)), |root| {
                        *live = Self::sheet_mask(root, section_ids);
                        submit(root)
                    });
            }
            if fits_value && selected_value.is_some_and(|value| !value.is_empty()) {
                return layout.with_body_node(text, reader_actions, palette,
                    |bounds, _| value_node(bounds), |root| {
                        *live = Self::sheet_mask(root, section_ids);
                        submit(root)
                    });
            }
            let message = if !has_entries { "No decoded cell values on this sheet." }
                else if fits_value && active.is_some() { "No decoded value at this address." }
                else { "Not enough room for the grid. Open Text preview." };
            return layout.with_node(ReaderText { body: message, ..text }, reader_actions, palette, |root| {
                *live = Self::sheet_mask(root, section_ids);
                submit(root)
            });
        }

        let pan = self.worksheet.projection().map_or([false; 4], |view| view.pan_availability());
        let zoom = self.worksheet.pose().zoom;
        let enabled = [pan[0], pan[1], pan[2], pan[3], zoom > MIN_ZOOM, zoom < MAX_ZOOM];
        let mut children = Vec::with_capacity(self.visible.len() + 8 + usize::from(separate_location) + usize::from(command_node.is_some()));
        for (i, label) in CONTROL_LABELS.into_iter().enumerate() {
            let col = (i % 3) as i32;
            let top = (i / 3) as i32 * row;
            let left = (i64::from(w) * i64::from(col) / 3) as i32;
            let right = (i64::from(w) * i64::from(col + 1) / 3) as i32;
            children.push(ui!(button(IRect::new(left, top, right, top + row), None, label,
                self.controls[i], enabled[i])));
        }
        if separate_location {
            children.push(ui!(text(IRect::new(0, toolbar, w, grid_top), None, &self.location)));
        }
        for cell in &self.visible {
            let label = if Some(cell.address) == active { &*self.selected_label } else { &*cell.label };
            children.push(ui!(button(cell.bounds, None, label, cell.action, true)));
        }
        let field = IRect::new(0, content_h - dock + dock / 3, w, content_h);
        let hint = IRect::new(0, content_h - dock, w, field.top);
        let message = match (active, selected_value) {
            (None, _) => "Choose a cell to read its value.",
            (Some(_), None | Some("")) => "No decoded value at this address.",
            (Some(_), Some(_)) if cfg!(target_os = "android") && self.showing_field.is_some() =>
                "Select value text to copy.",
            _ => "Selected value",
        };
        children.push(ui!(text(hint, None, message)));
        if selected_value.is_some() { children.push(value_node(field)); }
        let live = &mut self.control_mask;
        children.extend(command_node);
        let body_mask = enabled.into_iter().enumerate().fold(0, |bits, (i, on)| bits | ((on as u16) << i));
        layout.with_body_node(text, reader_actions, palette,
            |bounds, _| ui!(frame(bounds, None, &children)), |root| {
                *live = body_mask | Self::sheet_mask(root, section_ids);
                submit(root)
            })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{Route, Shell, document, reading_scene::Reader};
    use native_ui::{app::{AppEvent, WindowMetrics}, dsl::Content};

    fn mount(bytes: &[u8]) -> Shell {
        let doc = document::read_external(bytes, &mut || false).unwrap();
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        shell.route = Route::Reader(Reader::from_picked(doc));
        shell
    }

    fn find_button(node: &Node<'_>, wanted: &str, origin: [i32; 2]) -> Option<(ActionId, IRect, bool)> {
        let b = node.bounds;
        let [x, y] = [origin[0] + b.left, origin[1] + b.top];
        match node.content {
            Content::Button { label, action, enabled, .. } if label == wanted =>
                Some((action, IRect::new(x, y, origin[0] + b.right, origin[1] + b.bottom), enabled)),
            Content::Frame { children } => children.iter().find_map(|child| find_button(child, wanted, [x, y])),
            _ => None,
        }
    }

    fn button(shell: &Shell, label: &str) -> Option<(ActionId, IRect, bool)> {
        shell.with_node(ReaderPalette::Inherit, |root| find_button(root, label, [0, 0])).flatten()
    }

    fn press(shell: &mut Shell, label: &str) {
        let (action, _, enabled) = button(shell, label).expect(label);
        assert!(enabled && !shell.update(AppEvent::Action(action)).is_empty(), "{label}");
    }

    fn for_nodes(node: &Node<'_>, visit: &mut impl FnMut(&Node<'_>)) {
        visit(node);
        if let Content::Frame { children } = node.content {
            for child in children { for_nodes(child, visit); }
        }
    }

    fn selected(shell: &Shell, expected: &str) {
        shell.with_node(ReaderPalette::Inherit, |root| {
            let mut found = 0;
            for_nodes(root, &mut |node| match node.content {
                #[cfg(target_os = "android")]
                Content::SelectableText { field, .. } => {
                    assert!(field.field.read_only && field.field.enabled);
                    assert_eq!(field.field.accessible_name, "Selected cell value");
                    assert_eq!(field.field.value, expected);
                    found += 1;
                }
                #[cfg(not(target_os = "android"))]
                Content::Text { text } if text == expected => found += 1,
                _ => {}
            });
            assert_eq!(found, 1);
        }).unwrap();
    }

    #[test]
    fn toolbar_keeps_physical_targets_or_shows_the_compact_text_fallback() {
        use native_ui::app::WindowConfiguration;
        let mut shell = mount(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.ods"));
        press(&mut shell, "Worksheet grid");
        let check_targets = |shell: &Shell, min_width: i32, min_height: i32| {
            let (_, first, _) = button(shell, "Pan up").expect("first toolbar action");
            let (_, last, enabled) = button(shell, "Zoom in").expect("last toolbar action");
            assert!(enabled && first.right <= last.left && first.bottom <= last.top);
            for b in [first, last] {
                assert!(b.right - b.left >= min_width && b.bottom - b.top >= min_height, "{b:?}");
            }
        };
        check_targets(&shell, 48, 48);

        shell.update(AppEvent::Resized(WindowMetrics::new(950, 1100)));
        shell.update(AppEvent::WindowConfiguration(WindowConfiguration::new(1.3, 1.4, None)));
        check_targets(&shell, 63, 88); // fractional density rounds upward
        shell.update(AppEvent::Resized(WindowMetrics::new(350, 1100)));
        assert!(button(&shell, "Pan up").is_none() && button(&shell, "Zoom in").is_none());

        // This real shared body would admit the old squeezed rows (h/4) but
        // cannot fit two full-size rows, the value dock and a visible cell band.
        shell.update(AppEvent::WindowConfiguration(None));
        let short = (320..490).find(|&h| {
            let (_, body_h) = ReaderSectionLayout::new(640, h - 48, 1.0, 1.0, None).body_size();
            (146..=160).contains(&body_h)
        }).expect("short landscape in the shared reader");
        let short = u32::try_from(short).expect("positive landscape test height");
        shell.update(AppEvent::Resized(WindowMetrics::new(640, short)));
        assert!(button(&shell, "Pan up").is_none() && button(&shell, "Zoom in").is_none());
        let (_, fallback, enabled) = button(&shell, "Text preview").expect("real fallback action");
        assert!(enabled && fallback.right - fallback.left >= 48 && fallback.bottom - fallback.top >= 48);

        // Ample height alone does not make three undersized columns usable.
        shell.update(AppEvent::Resized(WindowMetrics::new(142, 640)));
        assert!(button(&shell, "Pan up").is_none() && button(&shell, "Zoom in").is_none());
        press(&mut shell, "Text preview");
        assert!(button(&shell, "Worksheet grid").is_some());
        assert!(button(&shell, "Next text").is_some());
    }

    #[test]
    fn picked_xlsx_and_ods_grid_runs_through_shell_geometry_and_text_fallback() {
        let fixtures: &[&[u8]] = &[
            include_bytes!("../../../app/src/main/assets/examples/office/office-guide.xlsx"),
            include_bytes!("../../../app/src/main/assets/examples/office/office-guide.ods"),
        ];
        for bytes in fixtures {
            let mut shell = mount(bytes);
            assert!(button(&shell, "Pan right").is_none()); // text is the default
            press(&mut shell, "Worksheet grid");
            let (a1_action, a1, _) = button(&shell, "Selected: Cell A1: AllDoc reading plan").unwrap();
            let (b2_action, b2, _) = button(&shell, "Cell B2: 15").unwrap();
            assert!(a1.right <= b2.left && a1.bottom <= b2.top, "{a1:?} {b2:?}");
            press(&mut shell, "Cell B2: 15");
            selected(&shell, "15");
            press(&mut shell, "Pan right");
            assert!(shell.update(AppEvent::Action(a1_action)).is_empty()); // old frame, before repaint
            let (after_action, panned, _) = button(&shell, "Selected: Cell B2: 15").unwrap();
            assert_eq!(after_action, b2_action); // kept the overlapping cell owner
            assert!(panned.left < b2.left && panned.top == b2.top);
            press(&mut shell, "Zoom in");
            let (after_action, zoomed, _) = button(&shell, "Selected: Cell B2: 15").unwrap();
            assert_eq!(after_action, b2_action);
            assert!(zoomed.bottom - zoomed.top > panned.bottom - panned.top);
            selected(&shell, "15");

            shell.update(AppEvent::Resized(WindowMetrics::new(500, 760)));
            assert!(shell.update(AppEvent::Action(b2_action)).is_empty()); // before new layout
            let (resized, _, _) = button(&shell, "Selected: Cell B2: 15").unwrap();
            assert_ne!(b2_action, resized);
            selected(&shell, "15");

            let (old_mode, _, _) = button(&shell, "Text preview").unwrap();
            press(&mut shell, "Text preview");
            assert!(shell.update(AppEvent::Action(old_mode)).is_empty());
            assert!(button(&shell, "Worksheet grid").is_some());
            assert!(button(&shell, "Pan right").is_none());
            shell.with_node(ReaderPalette::Inherit, |root| {
                let mut address = false;
                for_nodes(root, &mut |node| {
                    if let Content::Text { text } = node.content {
                        address |= text.contains("Cell B2") && text.contains("Reading plan");
                    }
                });
                assert!(address);
            }).unwrap();
            press(&mut shell, "Worksheet grid");
            selected(&shell, "15");
        }
    }

    #[test]
    fn same_xlsx_cell_keeps_its_text_page_across_grid_but_not_its_field_owner() {
        fn body(shell: &Shell, expected: &str, authored: bool) -> Option<ActionId> {
            shell.with_node(ReaderPalette::Inherit, |root| {
                let Content::Frame { children: outer } = root.content else { panic!("missing mode frame") };
                let Content::Frame { children } = outer[1].content else { panic!("missing reader") };
                let body = &children[3];
                assert!(body.bounds.right > body.bounds.left && body.bounds.bottom > body.bounds.top);
                assert_eq!(crate::reading_scene::test_body_value(body, authored), expected);
                match body.content {
                    #[cfg(target_os = "android")]
                    Content::SelectableText { field, .. } => Some(field.action),
                    _ => None,
                }
            }).unwrap()
        }

        let mut shell = mount(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.xlsx"));
        shell.update(AppEvent::Resized(WindowMetrics::new(360, 360)));
        let _ = body(&shell, "AllDoc ", true);
        press(&mut shell, "Next text");
        let before = body(&shell, "reading plan", true);
        press(&mut shell, "Worksheet grid");
        selected(&shell, "AllDoc reading plan"); // compact body, not the paginated text fragment
        press(&mut shell, "Text preview");
        let after = body(&shell, "reading plan", true);
        assert_eq!(before != after, cfg!(target_os = "android"));

        // At a roomy, fixed viewport select a different authored cell.
        shell.update(AppEvent::Resized(WindowMetrics::new(360, 640)));
        press(&mut shell, "Worksheet grid");
        press(&mut shell, "Cell A2: Field guide");
        selected(&shell, "Field guide");
        press(&mut shell, "Text preview");
        let _ = body(&shell, "Field guide", true);
        // Reveal which anchor was retained: byte 7 from A1 would show "guide".
        shell.update(AppEvent::Resized(WindowMetrics::new(224, 360)));
        let _ = body(&shell, "Field ", true);
    }

    mod fixture_zip {
        include!("../../documents/test_support/stored_zip.rs");
    }

    fn sparse_ods() -> Vec<u8> {
        const CONTENT: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
 xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
 xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" office:version="1.3">
 <office:body><office:spreadsheet><table:table table:name="Far apart">
  <table:table-row table:number-rows-repeated="1000000"/>
  <table:table-row><table:table-cell/><table:table-cell><text:p>תא&#x202e;א&#x202c;&#x2028;مرحبا&#x2067;&#x2069;&#x2029;סוף</text:p></table:table-cell></table:table-row>
  <table:table-row table:number-rows-repeated="48574"/>
  <table:table-row><table:table-cell table:number-columns-repeated="2"/><table:table-cell><text:p>Last sounded depth</text:p></table:table-cell></table:table-row>
 </table:table><table:table table:name="Other anchor">
  <table:table-row table:number-rows-repeated="900000"/>
  <table:table-row><table:table-cell table:number-columns-repeated="4"/><table:table-cell><text:p>Second sheet far cell</text:p></table:table-cell></table:table-row>
 </table:table></office:spreadsheet></office:body>
</office:document-content>"#;
        const MANIFEST: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<manifest:manifest xmlns:manifest="urn:oasis:names:tc:opendocument:xmlns:manifest:1.0" manifest:version="1.3">
 <manifest:file-entry manifest:full-path="/" manifest:media-type="application/vnd.oasis.opendocument.spreadsheet"/>
 <manifest:file-entry manifest:full-path="content.xml" manifest:media-type="text/xml"/>
</manifest:manifest>"#;
        fixture_zip::stored_test_package(&[
            ("mimetype", "application/vnd.oasis.opendocument.spreadsheet"),
            ("content.xml", CONTENT),
            ("META-INF/manifest.xml", MANIFEST),
        ])
    }

    #[test]
    fn worksheet_visit_rejects_old_grid_controls_on_the_next_sheet_and_on_reentry() {
        let mut shell = mount(&sparse_ods());
        press(&mut shell, "Worksheet grid");
        let id = |shell: &Shell, label| button(shell, label).unwrap().0;
        let zoom = id(&shell, "Zoom in");
        let text = id(&shell, "Text preview");
        press(&mut shell, "Next sheet");
        let far = "Selected: Cell E900001: Second sheet far cell";
        let current = button(&shell, far).unwrap(); // the new controls have actually been presented
        let current_zoom = id(&shell, "Zoom in");
        assert!(shell.update(AppEvent::Action(zoom)).is_empty(), "retired zoom changed the next sheet");
        assert!(shell.update(AppEvent::Action(text)).is_empty(), "retired mode left the next sheet");
        assert_eq!(button(&shell, far).unwrap(), current);
        assert_eq!(id(&shell, "Zoom in"), current_zoom);
        press(&mut shell, "Zoom in");
        // The selected cell is at the edge of a sparse sheet; its clipped
        // rectangle need not grow. Check the applied camera and decoded value.
        let Route::Reader(reader) = &shell.route else { panic!("lost worksheet") };
        assert!(reader.grid.as_ref().unwrap().borrow().worksheet.pose().zoom > 1.0);
        selected(&shell, "Second sheet far cell");
        let live_zoom = id(&shell, "Zoom in");
        press(&mut shell, "Text preview");
        press(&mut shell, "Worksheet grid");
        let restored = button(&shell, far).unwrap().1;
        assert!(shell.update(AppEvent::Action(live_zoom)).is_empty(), "closed grid zoomed the reopened grid");
        assert_eq!(button(&shell, far).unwrap().1, restored);
        press(&mut shell, "Previous sheet");
        assert!(button(&shell, "Selected: Cell B1000001: תאא مرحبا סוף").is_some());
    }

    #[test]
    fn worksheet_visit_retires_text_and_mode_actions_at_each_sheet_boundary() {
        let mut shell = mount(&sparse_ods());
        let id = |shell: &Shell, label| button(shell, label).unwrap().0;
        let old_grid = id(&shell, "Worksheet grid");
        let old_next = id(&shell, "Next text");
        let old_sheet = id(&shell, "Next sheet");
        press(&mut shell, "Next sheet");
        assert!(shell.update(AppEvent::Action(old_grid)).is_empty(), "old sheet opened the new grid");
        press(&mut shell, "Previous sheet");
        assert!(shell.update(AppEvent::Action(old_next)).is_empty(), "old text advanced the returned sheet");
        assert!(shell.update(AppEvent::Action(old_sheet)).is_empty());
        let sheet = id(&shell, "Next sheet");
        let enter = id(&shell, "Worksheet grid");
        press(&mut shell, "Next text"); // second authored cell, same sheet
        assert_eq!(sheet, id(&shell, "Next sheet"));
        assert_eq!(enter, id(&shell, "Worksheet grid"));
        press(&mut shell, "Next text"); // first authored cell on Other anchor
        assert!(shell.update(AppEvent::Action(enter)).is_empty(), "cross-sheet text paging kept the old mode");
        let prev = id(&shell, "Previous sheet");
        press(&mut shell, "Worksheet grid");
        selected(&shell, "Second sheet far cell");
        press(&mut shell, "Text preview");
        assert!(shell.update(AppEvent::Action(prev)).is_empty(), "a prior text view switched sheets");
        press(&mut shell, "Previous sheet");
    }

    #[test]
    fn worksheet_camera_uses_stock_page_and_zoom_actions_and_reports_the_visible_corner() {
        let mut shell = mount(include_bytes!("../../documents/fixtures/repeated-cells.ods"));
        let pose = |shell: &Shell| {
            let Route::Reader(reader) = &shell.route else { panic!("lost worksheet") };
            let grid = reader.grid.as_ref().unwrap().borrow();
            (grid.worksheet.pose(), grid.viewport.unwrap())
        };
        let status = |shell: &Shell| shell.with_node(ReaderPalette::Inherit, |root| {
            let mut labels = Vec::new();
            for_nodes(root, &mut |node| {
                if let Content::Text { text } = node.content {
                    if text.starts_with("Sheet 1:") || text.starts_with("Viewport ") { labels.push(text.to_owned()); }
                }
            });
            labels.join("\n")
        }).unwrap();
        press(&mut shell, "Worksheet grid");
        let _ = button(&shell, "Zoom in").unwrap(); // submit the initial viewport
        let (_, body) = pose(&shell);
        let width = f64::from(body.right - body.left);
        press(&mut shell, "Zoom in");
        let (zoomed, _) = pose(&shell);
        assert_eq!(zoomed.zoom, 1.5, "stock zoom step");
        assert!((zoomed.x - width / 6.0).abs() < 1e-6, "zoom lost its center");
        assert!(status(&shell).contains("Viewport Cell A1 · 150%"));
        press(&mut shell, "Pan right");
        let (right, _) = pose(&shell);
        assert!((right.x - zoomed.x - width * 0.8 / 1.5).abs() < 1e-6, "stock page step");
        let text = status(&shell);
        assert!(text.contains("Viewport Cell B1 · 150%") && text.contains("selected Cell A1"), "{text}");
        press(&mut shell, "Pan left");
        assert!(status(&shell).contains("Viewport Cell A1 · 150%"));
        shell.update(AppEvent::Resized(WindowMetrics::new(140, 760)));
        assert!(!status(&shell).contains("Viewport"), "compact value is not a painted grid");
        selected(&shell, "Value");
    }

    #[test]
    fn worksheet_camera_reaches_both_stock_zoom_limits_without_losing_the_selection() {
        let mut shell = mount(&sparse_ods());
        press(&mut shell, "Worksheet grid");
        for (label, limit) in [("Zoom out", 0.25), ("Zoom in", 32.0)] {
            for _ in 0..16 {
                if !button(&shell, label).unwrap().2 { break; }
                press(&mut shell, label);
            }
            let (disabled, _, enabled) = button(&shell, label).unwrap();
            assert!(!enabled && shell.update(AppEvent::Action(disabled)).is_empty());
            let Route::Reader(reader) = &shell.route else { panic!("lost worksheet") };
            let grid = reader.grid.as_ref().unwrap().borrow();
            assert_eq!(grid.worksheet.pose().zoom, limit, "stock zoom endpoint");
            assert!(grid.selected() == Some(Address(1_000_000, 1)));
        }
    }

    #[test]
    fn minimum_zoom_projects_only_the_viewport_on_a_maximum_extent_sheet() {
        use crate::reading_scene::{BlockText, ExternalTextKind, TextBlock};
        let preview = TextPreview {
            sections: vec!["Wide".into()], sheet_starts: vec![0], source_blocks: 1, partial: false,
            family: ExternalTextKind::Sheet, blocks: vec![TextBlock { section: 0,
                kind: Label::SheetCell { row: 1_048_575, column: 16_383 }, text: BlockText::new("End".into()) }],
        };
        let mut grid = Grid::new(&preview).unwrap();
        assert!(grid.toggle(0, None));
        let draw = |grid: &mut Grid| grid.with_node(4096, 4096, 1.0, 1.0, &preview,
            ActionId(1), ReaderPalette::Inherit, |_| ());
        draw(&mut grid);
        while grid.worksheet.pose().zoom > 0.25 {
            assert!(grid.activate(grid.controls[ZOOM_OUT]));
            draw(&mut grid);
        }
        // The shared reader body is at most 640dp wide. The projected band
        // is at most 960dp high. At 25%, a cell is 32 by 12dp, plus a
        // possible clipped band on each axis.
        assert!(!grid.visible.is_empty() && grid.visible.len() <= 21 * 81);
        assert!(grid.selected() == Some(Address(1_048_575, 16_383)));
    }

    #[test]
    fn selection_commands_follow_the_displayed_cells_not_a_previous_control() {
        let mut shell = mount(include_bytes!("../../documents/fixtures/repeated-cells.ods"));
        press(&mut shell, "Worksheet grid");
        let clear_a = button(&shell, "Clear cell selection").expect("no worksheet Clear action").0;
        press(&mut shell, "Cell B1: Value");
        let clear_b = button(&shell, "Clear cell selection").unwrap().0;
        assert_ne!(clear_a, clear_b, "same text is not the same selection");
        assert!(shell.update(AppEvent::Action(clear_a)).is_empty());
        selected(&shell, "Value");
        press(&mut shell, "Clear cell selection");
        let first = button(&shell, "Select first visible cell").unwrap().0;
        assert!(shell.update(AppEvent::Action(clear_b)).is_empty());
        press(&mut shell, "Pan right");
        let new_first = button(&shell, "Select first visible cell").unwrap().0;
        assert_ne!(first, new_first);
        assert!(shell.update(AppEvent::Action(first)).is_empty());
        let (corner, pose) = {
            let Route::Reader(reader) = &shell.route else { panic!("lost reader") };
            let grid = reader.grid.as_ref().unwrap().borrow();
            assert!(grid.selected().is_none() && grid.showing_field.is_none());
            (grid.visible[0].address, grid.worksheet.pose())
        };
        assert!(corner.1 > 0);
        press(&mut shell, "Select first visible cell");
        assert!(button(&shell, &format!("Selected: {corner}: Value")).is_some());
        let Route::Reader(reader) = &shell.route else { panic!("lost reader") };
        assert_eq!(reader.grid.as_ref().unwrap().borrow().worksheet.pose(), pose);
        selected(&shell, "Value");
        press(&mut shell, "Next sheet");
        assert!(button(&shell, "Select first visible cell").is_none());
        assert!(button(&shell, "Clear cell selection").is_none());
        assert!(shell.update(AppEvent::Action(new_first)).is_empty());
    }

    #[test]
    fn selection_commands_clear_a_pending_compact_anchor_without_selecting_an_invisible_cell() {
        let mut shell = mount(&sparse_ods());
        shell.update(AppEvent::Resized(WindowMetrics::new(140, 760)));
        press(&mut shell, "Worksheet grid");
        let old = button(&shell, "Clear cell selection").expect("no compact Clear action").0;
        press(&mut shell, "Clear cell selection");
        assert!(!button(&shell, "Select first visible cell").is_some_and(|(_, _, enabled)| enabled));
        shell.update(AppEvent::Resized(WindowMetrics::new(360, 760)));
        let first = button(&shell, "Select first visible cell").unwrap();
        assert!(first.2 && shell.update(AppEvent::Action(old)).is_empty());
        press(&mut shell, "Select first visible cell");
        // The deferred, distant authored cell must not become selected on resize.
        assert!(button(&shell, "Selected: Cell A1").is_some());
        let clear = button(&shell, "Clear cell selection").unwrap().0;
        press(&mut shell, "Text preview");
        press(&mut shell, "Worksheet grid");
        assert!(shell.update(AppEvent::Action(clear)).is_empty());
    }

    #[test]
    fn compact_worksheet_keeps_the_pending_value_without_fabricating_a_grid() {
        const RTL: &str = "תא\u{202e}א\u{202c}\u{2028}مرحبا\u{2067}\u{2069}\u{2029}סוף";
        let mut shell = mount(&sparse_ods());
        shell.update(AppEvent::Resized(WindowMetrics::new(140, 760)));
        press(&mut shell, "Worksheet grid");
        selected(&shell, RTL); // full value, not the sanitized button caption
        assert!(button(&shell, "Pan up").is_none());
        assert!(button(&shell, "Cell A1").is_none());
        press(&mut shell, "Next sheet");
        selected(&shell, "Second sheet far cell");
        shell.update(AppEvent::Resized(WindowMetrics::new(360, 760)));
        assert!(button(&shell, "Selected: Cell E900001: Second sheet far cell").is_some());
        // A blank cell has no authored value. Do not retain the previous one
        // or substitute the first decoded cell when the viewport narrows.
        press(&mut shell, "Cell D900001");
        shell.update(AppEvent::Resized(WindowMetrics::new(140, 760)));
        shell.with_node(ReaderPalette::Inherit, |root| {
            let mut gap = false;
            for_nodes(root, &mut |node| match node.content {
                Content::Text { text } => {
                    assert_ne!(text, "Second sheet far cell");
                    gap |= text == "No decoded value at this address.";
                }
                #[cfg(target_os = "android")]
                Content::SelectableText { .. } => panic!("a grid gap mounted a value field"),
                _ => {}
            });
            assert!(gap);
        }).unwrap();
        press(&mut shell, "Text preview");
        assert!(button(&shell, "Worksheet grid").is_some());
    }

    #[test]
    fn sparse_ods_reveals_authored_anchors_and_keeps_copy_text_exact() {
        let mut shell = mount(&sparse_ods());
        const FIRST: &str = "תא\u{202e}א\u{202c}\u{2028}مرحبا\u{2067}\u{2069}\u{2029}סוף";

        assert!(button(&shell, "Pan down").is_none());
        press(&mut shell, "Worksheet grid");
        assert!(button(&shell, "Selected: Cell B1000001: תאא مرحبا סוף").is_some());
        assert!(button(&shell, "Cell A1").is_none());
        assert!(button(&shell, "Cell C1048576: Last sounded depth").is_none());
        selected(&shell, FIRST);

        // A gap has no text block. Text fallback lands on the first authored
        // cell, and entering the grid again honors that visible text item.
        press(&mut shell, "Cell A1000001");
        assert!(button(&shell, "Selected: Cell A1000001").is_some());
        press(&mut shell, "Text preview");
        press(&mut shell, "Worksheet grid");
        selected(&shell, FIRST);

        // One real text step crosses a gap of 48,574 empty rows. Switching
        // back reveals that exact address without walking the blank extent.
        press(&mut shell, "Text preview");
        press(&mut shell, "Next text");
        shell.update(AppEvent::Resized(WindowMetrics::new(140, 640)));
        press(&mut shell, "Worksheet grid");
        assert!(button(&shell, "Pan down").is_none()); // cannot resolve reveal yet
        press(&mut shell, "Text preview");
        shell.with_node(ReaderPalette::Inherit, |root| {
            let mut current = false;
            for_nodes(root, &mut |node| {
                if let Content::Text { text } = node.content { current |= text.contains("Cell C1048576"); }
            });
            assert!(current);
        }).unwrap();
        shell.update(AppEvent::Resized(WindowMetrics::new(360, 640)));
        press(&mut shell, "Worksheet grid");
        assert!(button(&shell, "Selected: Cell C1048576: Last sounded depth").is_some());
        selected(&shell, "Last sounded depth");

        press(&mut shell, "Next sheet");
        assert!(button(&shell, "Selected: Cell E900001: Second sheet far cell").is_some());
        selected(&shell, "Second sheet far cell");

        let flat = mount(include_bytes!("../../../app/src/main/assets/examples/office/office-guide.fods"));
        assert!(button(&flat, "Worksheet grid").is_none()); // no widened format policy
    }

    #[test]
    fn repeated_ods_declares_only_a_viewport_and_one_sheet_action_reaches_partial_section() {
        let mut shell = mount(include_bytes!("../../documents/fixtures/repeated-cells.ods"));
        press(&mut shell, "Worksheet grid");
        let (old, _, _) = button(&shell, "Selected: Cell A1: Value").unwrap();
        assert!(button(&shell, "Cell FAN1: Value").is_none());
        shell.with_node(ReaderPalette::Inherit, |root| {
            let mut cells = 0;
            for_nodes(root, &mut |node| {
                if let Content::Button { label, .. } = node.content {
                    cells += label.starts_with("Cell ") as usize;
                }
            });
            assert!((2..16).contains(&cells), "{cells} visible cells");
        }).unwrap();
        let (next, _, _) = button(&shell, "Next sheet").unwrap();
        press(&mut shell, "Next sheet");
        assert!(shell.update(AppEvent::Action(next)).is_empty());
        assert!(shell.update(AppEvent::Action(old)).is_empty());
        let (disabled, _, enabled) = button(&shell, "Next sheet").unwrap();
        assert!(!enabled && disabled != next);
        shell.with_node(ReaderPalette::Inherit, |root| {
            let mut state = (false, false);
            for_nodes(root, &mut |node| {
                if let Content::Text { text } = node.content {
                    state.0 |= text.contains("After preview capacity") && text.contains("partial");
                    state.1 |= text == "No decoded cell values on this sheet.";
                }
            });
            assert_eq!(state, (true, true));
        }).unwrap();
        press(&mut shell, "Previous sheet");
        assert_ne!(button(&shell, "Selected: Cell A1: Value").unwrap().0, old);
    }
}
