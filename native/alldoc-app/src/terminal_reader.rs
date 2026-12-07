//! Terminal page rows from NativeViews' full-source wrapping engine.
use native_ui::{IRect, dsl::{ActionId, Node}, terminal::TerminalMetrics, ui};
use smallthingz_native_ui::alldoc::{ReaderAction, ReaderActions, ReaderPalette, ReaderSectionLayout, ReaderText};
use std::{cell::Cell, ops::Range};

pub(super) type FitKey = (i32, i32, u32, u32, TerminalMetrics);

/// The shared layout does not expose its body origin directly on this pin.
/// Read it through its body factory once per changed geometry, without a host mount.
pub(super) fn body_bounds(layout: &ReaderSectionLayout<'_>, back: ActionId, palette: ReaderPalette<'_>) -> IRect {
    let result = Cell::new(IRect::new(0, 0, 0, 0));
    layout.with_body_node(
        ReaderText { scope: "", status: "", body: "" },
        ReaderActions { back: ReaderAction { label: "Back to Home", action: back.0, enabled: true }, paging: None },
        palette,
        |bounds, _| {
            result.set(bounds);
            ui!(text(bounds, None, ""))
        },
        |_| (),
    );
    result.get()
}

struct Row {
    start: u32,
    end: u32,
    consumed: u32,
}

pub(super) struct Fit {
    key: FitKey,
    bounds: IRect,
    cells: IRect,
    // Reader text is immutable for the lifetime of this cache. Retain only the
    // active block's offsets; there is no copied text or per-page breaking.
    block: Option<usize>,
    rows: Vec<Row>,
    // EOF and other empty rows may repeat a byte endpoint. A successful step
    // keeps the exact ordinal, not merely a byte position.
    row_anchor: Option<usize>,
}

impl Fit {
    pub(super) fn new(key: FitKey, bounds: IRect) -> Self {
        Self { key, bounds, cells: key.4.cell_bounds(bounds), block: None, rows: Vec::new(), row_anchor: None }
    }

    pub(super) fn key(&self) -> FitKey { self.key }

    pub(super) fn reset_anchor(&mut self) { self.row_anchor = None; }

    pub(super) fn resize(&mut self, key: FitKey, bounds: IRect) {
        let cells = key.4.cell_bounds(bounds);
        if self.cells.right - self.cells.left != cells.right - cells.left || self.cells.is_empty() {
            self.block = None;
            self.reset_anchor();
        }
        (self.key, self.bounds, self.cells) = (key, bounds, cells);
    }

    fn plan(&mut self, block: usize, text: &str, byte: usize) -> Option<Range<usize>> {
        if self.cells.is_empty() { return None; }
        if self.block != Some(block) {
            self.block = Some(block);
            self.reset_anchor();
            self.rows.clear();
            let rows = self.key.4.wrapped_rows(text, self.bounds).expect("positive sampled body");
            for row in rows {
                let range = row.text_range_in(text).expect("row from active block");
                // The retained decoder bounds text to at most 512 KiB.
                self.rows.push(Row { start: range.start as u32, end: range.end as u32, consumed: row.consumed_bytes as u32 });
            }
        }
        let last = self.rows.len().checked_sub(1)?;
        let row = self.row_anchor.unwrap_or_else(|| {
            if byte == 0 { 0 } else {
                self.rows.partition_point(|r| r.consumed as usize <= byte).min(last)
            }
        });
        let height = (self.cells.bottom - self.cells.top) as usize;
        let start = row / height * height;
        Some(start..(start + height).min(self.rows.len()))
    }

    fn byte_before(&self, row: usize) -> usize {
        row.checked_sub(1).map_or(0, |prior| self.rows[prior].consumed as usize)
    }

    pub(super) fn page_info(&mut self, block: usize, text: &str, byte: usize) -> (Range<usize>, bool, bool) {
        let Some(rows) = self.plan(block, text, byte) else { return (0..text.len(), false, false); };
        (self.byte_before(rows.start)..self.byte_before(rows.end), rows.start > 0, rows.end < self.rows.len())
    }

    pub(super) fn step(&mut self, block: usize, text: &str, byte: usize, forward: bool) -> Option<usize> {
        let rows = self.plan(block, text, byte)?;
        let row = if forward {
            (rows.end < self.rows.len()).then_some(rows.end)?
        } else {
            (rows.start > 0).then_some(rows.start.saturating_sub((self.cells.bottom - self.cells.top) as usize))?
        };
        self.row_anchor = Some(row);
        Some(self.byte_before(row))
    }

    pub(super) fn nodes<'text>(&mut self, block: usize, text: &'text str, byte: usize) -> Option<Vec<Node<'text>>> {
        let rows = self.plan(block, text, byte)?;
        let width = self.bounds.right - self.bounds.left;
        let column = u16::try_from(self.cells.left).ok()?;
        Some(self.rows[rows].iter().enumerate().filter_map(|(i, row)| {
            let target = u16::try_from(self.cells.top + i as i32).ok()?;
            let y = self.key.4.cell_center(column, target)?.y - self.bounds.top;
            // Each logical strip owns exactly the intended sampled row. The
            // outer shared body frame owns clipping and the physical origin.
            let bounds = IRect::new(0, y, width, y + 1);
            Some(ui!(text(bounds, None, &text[row.start as usize..row.end as usize])))
        }).collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn trailing_empty_row_is_navigable_even_at_the_same_consumed_eof() {
        let metrics = TerminalMetrics::default();
        let rect = IRect::new(0, 0, 32, 16);
        let mut fit = Fit::new((32, 16, 1.0f32.to_bits(), 1.0f32.to_bits(), metrics), rect);
        let text = "a\r\n";
        assert_eq!(fit.page_info(0, text, 0), (0..3, false, true));
        let eof = fit.step(0, text, 0, true).unwrap();
        assert_eq!(eof, 3);
        assert_eq!(fit.page_info(0, text, eof), (3..3, true, false));
        assert_eq!(fit.step(0, text, eof, true), None);
        assert_eq!(fit.step(0, text, eof, false), Some(0));
        assert_eq!(fit.page_info(0, text, 0), (0..3, false, true));
    }
}
