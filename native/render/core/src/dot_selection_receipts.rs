//! The synchronous managed DOT emitter owns a paint occurrence until this callback
//! takes a label reference. Publication starts after the normalized SVG is closed.
use super::diagram_text_geometry::MAX_CLUSTERS;
use alldoc_render::{
    diagram_font_plan::DiagramFontPlan, diagram_fonts::TextMetrics, diagram_label_abi::*,
};
use std::{
    collections::BTreeSet,
    ffi::{CStr, c_char, c_int, c_void},
    ops::Range,
    sync::Arc,
};

#[repr(C)]
struct Observer {
    state: *mut Receipts,
    remaining_clusters: usize,
    remaining_glyphs: usize,
    resolve: unsafe extern "C" fn(
        *const DiagramFontPlan,
        *const u8,
        usize,
        u32,
        u8,
        *const u8,
        usize,
        f64,
        u8,
        usize,
        usize,
        usize,
        usize,
        *mut *const DiagramLabel,
        *mut TextMetrics,
    ) -> i32,
    usage: unsafe extern "C" fn(*const DiagramLabel, *mut usize, *mut usize) -> i32,
    occurrence: unsafe extern "C" fn(
        *mut Receipts,
        *const DiagramLabel,
        usize,
        usize,
        usize,
        f64,
        f64,
        f64,
        u8,
    ),
    element: unsafe extern "C" fn(*mut Receipts, usize, usize),
    omit: unsafe extern "C" fn(*mut Receipts, *const c_char),
}
unsafe extern "C" {
    fn alldoc_dot_main_with_selection(
        argc: c_int,
        argv: *mut *mut c_char,
        plan: *const c_void,
        observer: *mut c_void,
    ) -> c_int;
}

pub(super) struct Occurrence {
    pub label: Arc<DiagramLabel>,
    pub raw: Range<usize>,
    pub runs: usize,
    pub left: f64,
    pub baseline: f64,
    pub shaped_size: f64,
    pub openings: Vec<usize>,
}
#[derive(Default)]
pub(super) struct Receipts {
    pub occurrences: Vec<Occurrence>,
    pub reasons: BTreeSet<&'static str>,
    visited: usize,
    openings: usize,
    previous_end: usize,
    fatal: bool,
}
impl Receipts {
    pub(super) fn run(
        &mut self,
        argc: c_int,
        argv: *mut *mut c_char,
        plan: &DiagramFontPlan,
    ) -> c_int {
        let mut observer = Observer {
            state: self,
            remaining_clusters: MAX_CLUSTERS,
            remaining_glyphs: MAX_CLUSTERS,
            resolve: alldoc_diagram_resolve_selectable_label,
            usage: alldoc_diagram_selected_shape_usage,
            occurrence,
            element,
            omit,
        };
        unsafe {
            alldoc_dot_main_with_selection(
                argc,
                argv,
                (plan as *const DiagramFontPlan).cast(),
                (&mut observer as *mut Observer).cast(),
            )
        }
    }
    // No collection from a damaged correspondence. Retain ordinary DOT output.
    fn invalidate(&mut self, reason: &'static str) {
        self.fatal = true;
        self.occurrences.clear();
        self.reasons.insert(reason);
    }
    fn capture(
        &mut self,
        label: *const DiagramLabel,
        raw: Range<usize>,
        runs: usize,
        left: f64,
        baseline: f64,
        size: f64,
        plain: u8,
    ) {
        if self.fatal {
            return;
        }
        if label.is_null() || raw.end < raw.start || raw.start < self.previous_end {
            self.invalidate("stream_positions_unavailable");
            return;
        }
        self.previous_end = raw.end;
        if plain != 1 {
            self.reasons.insert("unsupported_label_kind");
            return;
        }
        if raw.is_empty() {
            self.reasons.insert("no_painted_label");
            return;
        }
        if ![left, baseline, size].iter().all(|n| n.is_finite()) || size <= 0.0 {
            self.reasons.insert("invalid_geometry");
            return;
        }
        if self.occurrences.len() >= MAX_CLUSTERS || self.occurrences.try_reserve(1).is_err() {
            self.reasons.insert("resource_limit");
            return;
        }
        // Input is a live Arc-backed owner retained by the C span for this callback.
        unsafe {
            alldoc_diagram_retain_label(label);
        }
        let owned = unsafe { Arc::from_raw(label) };
        self.occurrences.push(Occurrence {
            label: owned,
            raw,
            runs,
            left,
            baseline,
            shaped_size: size,
            openings: Vec::new(),
        });
    }
    fn mark(&mut self, raw: usize, normalized: usize) {
        if self.fatal {
            return;
        }
        while self
            .occurrences
            .get(self.visited)
            .is_some_and(|item| raw >= item.raw.end)
        {
            self.visited += 1;
        }
        let Some(item) = self.occurrences.get_mut(self.visited) else {
            return;
        };
        if !item.raw.contains(&raw) {
            return;
        }
        if item
            .openings
            .last()
            .is_some_and(|previous| *previous >= normalized)
        {
            self.invalidate("stream_positions_unavailable");
            return;
        }
        if self.openings >= MAX_CLUSTERS || item.openings.try_reserve(1).is_err() {
            self.invalidate("resource_limit");
            return;
        }
        item.openings.push(normalized);
        self.openings += 1;
    }
}
// C never holds this pointer after the synchronous return. Contain Rust unwind at
// every C entry; marking a collector invalid requires no remaining callback data.
fn guarded(state: *mut Receipts, visit: impl FnOnce(&mut Receipts)) {
    let Some(receipts) = (unsafe { state.as_mut() }) else {
        return;
    };
    if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| visit(receipts))).is_err() {
        receipts.fatal = true;
        receipts.occurrences.clear();
    }
}
unsafe extern "C" fn occurrence(
    state: *mut Receipts,
    label: *const DiagramLabel,
    first: usize,
    end: usize,
    runs: usize,
    left: f64,
    baseline: f64,
    size: f64,
    plain: u8,
) {
    guarded(state, |s| {
        s.capture(label, first..end, runs, left, baseline, size, plain)
    });
}
unsafe extern "C" fn element(state: *mut Receipts, raw: usize, normalized: usize) {
    guarded(state, |s| s.mark(raw, normalized));
}
unsafe extern "C" fn omit(state: *mut Receipts, reason: *const c_char) {
    guarded(state, |s| {
        let reason = if !reason.is_null()
            && unsafe { CStr::from_ptr(reason) }.to_bytes() == b"invalid_shape_usage"
        {
            "invalid_shape_usage"
        } else {
            "stream_positions_unavailable"
        };
        s.invalidate(reason);
    });
}
