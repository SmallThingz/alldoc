//! Additive positioned mixed-LTR fallback. The existing single-face path is first.
//! Context-sensitive mixed scripts await a painter with matching run/context support.
use crate::{diagram_font_plan::{DiagramFontPlan,ResolvedSpan},
    diagram_fonts::{ExactDiagramFace, MeasureError, TextMetrics, MAX_LABEL_BYTES, validate_measure_input}};
use std::{ffi::{CString,c_char}, ops::Range, panic::{AssertUnwindSafe,catch_unwind}, sync::Arc};
use unicode_segmentation::UnicodeSegmentation;

pub struct DiagramTextRun {
    pub range: Range<usize>,
    pub face: Arc<ExactDiagramFace>,
    pub x: f64,
    pub metrics: TextMetrics,
    text: CString,
}
pub struct DiagramTextLayout { pub text: String, pub runs: Vec<DiagramTextRun>, pub metrics: TextMetrics }

#[path="selected_text_hits.rs"]
pub(crate) mod selected_text_hits;
#[path="selected_text_outline.rs"]
pub(crate) mod selected_text_outline;

impl DiagramFontPlan {
    pub fn resolve_text(&self, family:&str, weight:u16, italic:bool, text:&str, size:f64)->Result<DiagramTextLayout,MeasureError> {
        self.resolve_text_observing(family, weight, italic, text, size, |_, _, _, _| {})
    }

    fn resolve_text_observing(&self, family: &str, weight: u16, italic: bool, text: &str, size: f64,
        mut observe: impl FnMut(usize, Range<usize>, &[wordcraft_fonts::ShapedGlyph], f64)) -> Result<DiagramTextLayout, MeasureError> {
        validate_measure_input(text,size)?;
        let whole = self.choose_span_with(family, weight, italic, |face| {
            let (glyphs, metrics) = face.shape_measured_text(text, size)?;
            observe(0, 0..text.len(), &glyphs, face.glyph_scale(size));
            Ok(metrics)
        });
        if let Ok(span) = &whole { self.record_spans(family, weight, italic, std::iter::once(span))?; }
        match whole {
            Ok(span)=>return Ok(DiagramTextLayout { text:text.into(),metrics:span.metrics,runs:vec![DiagramTextRun {
                range:0..text.len(),face:span.face,x:0.0,metrics:span.metrics,
                text:CString::new(text).map_err(|_|MeasureError::InvalidText)?,
            }] }),
            Err(MeasureError::MissingGlyph)=>{},
            Err(error)=>return Err(error),
        }
        let bidi=wordcraft_fonts::ResolvedBidi::new(text,false);
        if text.char_indices().any(|(index,_)|bidi.level_at(index)!=0) { return Err(MeasureError::UnsupportedMixedDirection); }
        // Current AndroidSVG drawText does not accept explicit context/direction.
        // Never split a cursive/complex word and pretend separate draws preserve it.
        if text.chars().any(|c|wordcraft_fonts::joins_cursively(c)||wordcraft_fonts::needs_layout_tables(c)) {
            return Err(MeasureError::UnsupportedMixedScript);
        }
        let mut selected:Vec<(Range<usize>,ResolvedSpan)>=Vec::new();
        for (start,unit) in text.grapheme_indices(true) {
            let span=self.choose_span(family,weight,italic,unit,size)?;
            let end=start+unit.len();
            if let Some((range,previous))=selected.last_mut() {
                if Arc::ptr_eq(&previous.face,&span.face) { range.end=end;continue; }
            }
            selected.push((start..end,span));
        }
        let mut runs=Vec::with_capacity(selected.len());
        let mut aggregate=TextMetrics::default();
        for (range,span) in &selected {
            let face=&span.face;
            let run=&text[range.clone()];
            // Merge before shaping: kerning/ligatures are shaped runs, never sums
            // of per-character widths. Full span context remains available here.
            let (glyphs, metrics) = face.shape_directional_run(run, &text[..range.start], &text[range.end..], false, size)?;
            observe(runs.len(), range.clone(), &glyphs, face.glyph_scale(size));
            let x=aggregate.advance_width;
            aggregate.advance_width+=metrics.advance_width;
            aggregate.ascent=aggregate.ascent.max(metrics.ascent);
            aggregate.descent=aggregate.descent.max(metrics.descent);
            if !aggregate.advance_width.is_finite() { return Err(MeasureError::InvalidMetrics); }
            runs.push(DiagramTextRun { range:range.clone(),face:Arc::clone(face),x,metrics,text:CString::new(run).map_err(|_|MeasureError::InvalidText)? });
        }
        aggregate.line_height=aggregate.ascent+aggregate.descent;
        if runs.is_empty()||!aggregate.line_height.is_finite() { return Err(MeasureError::InvalidMetrics); }
        self.record_spans(family,weight,italic,selected.iter().map(|(_,span)|span))?;
        Ok(DiagramTextLayout { text:text.into(),runs,metrics:aggregate })
    }
}

/// Borrowed view; face/text remain valid while the owning TextLayout is retained.
#[derive(Clone,Copy)]
#[repr(C)]
pub struct DiagramTextRunView {
    pub face:*const ExactDiagramFace,
    pub text:*const c_char,
    pub byte_start:usize,
    pub byte_length:usize,
    pub x:f64,
    pub metrics:TextMetrics,
}

/// # Safety
/// Valid plan/input buffers and separate aligned writable outputs. On success one
/// owned Arc reference transfers to out_layout. Release after all Graphviz cleanup.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_resolve_text(
    plan:*const DiagramFontPlan,family:*const u8,family_length:usize,weight:u32,italic:u8,
    text:*const u8,text_length:usize,point_size:f64,
    out_layout:*mut *const DiagramTextLayout,out_metrics:*mut TextMetrics,
)->i32 {
    if plan.is_null()||family.is_null()||family_length>512||!(1..=1000).contains(&weight)||italic>1
        ||(text.is_null()&&text_length!=0)||text_length>MAX_LABEL_BYTES||out_layout.is_null()||out_metrics.is_null() {
        return MeasureError::InvalidArgument as i32;
    }
    let result=catch_unwind(AssertUnwindSafe(|| {
        let family=std::str::from_utf8(unsafe { std::slice::from_raw_parts(family,family_length) }).map_err(|_|MeasureError::InvalidText)?;
        let bytes=if text_length==0 { &[] } else { unsafe { std::slice::from_raw_parts(text,text_length) } };
        let text=std::str::from_utf8(bytes).map_err(|_|MeasureError::InvalidText)?;
        unsafe { &*plan }.resolve_text(family,weight as u16,italic==1,text,point_size)
    }));
    match result {
        Ok(Ok(layout))=>{
            let metrics=layout.metrics;
            let owned=Arc::new(layout);
            unsafe { out_metrics.write(metrics);out_layout.write(Arc::into_raw(owned)); } 0
        },
        Ok(Err(error))=>error as i32,
        Err(_)=>MeasureError::Panic as i32,
    }
}
/// # Safety
/// Non-null layout is a live Arc-backed layout from resolve_text. Null yields zero.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_text_run_count(layout:*const DiagramTextLayout)->usize {
    if layout.is_null() { 0 } else { unsafe { (*layout).runs.len() } }
}
/// # Safety
/// Layout is live; output is aligned/writable and separate from layout. The view's
/// face and NUL-terminated text are borrowed, not separately owned by the C caller.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_text_run_at(layout:*const DiagramTextLayout,index:usize,out:*mut DiagramTextRunView)->i32 {
    if layout.is_null()||out.is_null() { return MeasureError::InvalidArgument as i32; }
    let Some(run)=unsafe { &*layout }.runs.get(index) else { return MeasureError::InvalidArgument as i32; };
    let view=DiagramTextRunView { face:Arc::as_ptr(&run.face),text:run.text.as_ptr(),byte_start:run.range.start,
        byte_length:run.range.len(),x:run.x,metrics:run.metrics };
    unsafe { out.write(view); } 0
}
/// # Safety
/// Retain a live Arc-backed layout returned by resolve_text or borrowed from its owner.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_retain_text(layout:*const DiagramTextLayout) {
    if !layout.is_null() { unsafe { Arc::increment_strong_count(layout); } }
}
/// # Safety
/// Release exactly one owned layout reference after its final use.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_release_text(layout:*const DiagramTextLayout) {
    if !layout.is_null() { drop(unsafe { Arc::from_raw(layout) }); }
}

#[cfg(test)]
#[path="diagram_font_run_tests.rs"]
mod tests;
