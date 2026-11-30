//! Additive combined label ABI. Native owns routing; C owns one immutable label.
use crate::{diagram_font_plan::DiagramFontPlan, diagram_font_runs::DiagramTextLayout,
    diagram_fonts::{ExactDiagramFace, MeasureError, TextMetrics, MAX_LABEL_BYTES, validate_measure_input},
    diagram_glyph_layout::{GlyphLayoutError, PositionedLabel}};
use std::{ffi::{CString,c_char}, io::{self,Write}, panic::{AssertUnwindSafe,catch_unwind}, sync::Arc};
use wordcraft_fonts::{GlyphOutlineError,ResolvedBidi};

pub enum DiagramLabel {
    Text(Arc<DiagramTextLayout>),
    SelectedText(crate::diagram_font_runs::selected_text_outline::SelectableText),
    Paths { layout:PositionedLabel, paths:Vec<CString>, elements:usize, bytes:usize },
}
impl DiagramLabel {
    fn metrics(&self)->TextMetrics { match self {Self::Text(text)=>text.metrics,Self::SelectedText(selected)=>selected.layout.metrics,Self::Paths{layout,..}=>layout.metrics} }
    fn logical(&self)->&str { match self {Self::Text(text)=>&text.text,Self::SelectedText(selected)=>&selected.layout.text,Self::Paths{layout,..}=>&layout.logical_text} }
}
fn status(error:GlyphLayoutError)->i32 {
    match error {
        GlyphLayoutError::Measure(error)=>error as i32,
        GlyphLayoutError::Outline(GlyphOutlineError::InvalidGlyph)=>12,
        GlyphLayoutError::Outline(GlyphOutlineError::MissingOutline)=>13,
        GlyphLayoutError::Outline(GlyphOutlineError::DrawFailed)=>14,
        GlyphLayoutError::Outline(GlyphOutlineError::PathLimit)=>15,
        GlyphLayoutError::Outline(GlyphOutlineError::NonFinite)|GlyphLayoutError::InvalidGeometry=>16,
        GlyphLayoutError::Outline(GlyphOutlineError::UnsupportedPaint)=>17,
        GlyphLayoutError::Cancelled=>18,
        GlyphLayoutError::InvalidClusters=>19,
    }
}
struct PathWriter { data:Vec<u8>, room:usize }
impl Write for PathWriter {
    fn write(&mut self,bytes:&[u8])->io::Result<usize> {
        if bytes.len()>self.room { return Err(io::Error::other("SVG path budget exhausted")); }
        self.data.extend_from_slice(bytes);self.room-=bytes.len();Ok(bytes.len())
    }
    fn flush(&mut self)->io::Result<()> {Ok(())}
}
fn resolve(plan:&DiagramFontPlan,family:&str,weight:u16,italic:bool,text:&str,size:f64,default_rtl:bool,
    max_elements:usize,max_bytes:usize,selection:Option<(usize,usize)>)->Result<DiagramLabel,i32> {
    validate_measure_input(text,size).map_err(|e|e as i32)?;
    let bidi=ResolvedBidi::new(text,default_rtl);
    let outlines=text.char_indices().any(|(at,c)|bidi.level_at(at)!=0||wordcraft_fonts::joins_cursively(c)||wordcraft_fonts::needs_layout_tables(c));
    if !outlines && let Some((clusters, glyphs)) = selection {
        return plan.resolve_interactive_text(family, weight, italic, text, size, clusters, glyphs)
            .map(DiagramLabel::SelectedText).map_err(|error| error as i32);
    }
    if !outlines { return plan.resolve_text(family,weight,italic,text,size).map(|text|DiagramLabel::Text(Arc::new(text))).map_err(|e|e as i32); }
    let prepared=plan.prepare_plain_label(family,weight,italic,text,size,default_rtl,max_elements,||false).map_err(status)?;
    let result = serialize_paths(prepared.label, max_bytes)?;
    plan.record_spans(family,weight,italic,prepared.spans.iter()).map_err(|e|e as i32)?;
    Ok(result)
}

fn serialize_paths(layout: PositionedLabel, max_bytes: usize) -> Result<DiagramLabel, i32> {
    let mut paths=Vec::with_capacity(layout.glyphs.len());let mut elements=0usize;let mut bytes=0usize;
    for glyph in &layout.glyphs {
        let room=max_bytes.checked_sub(bytes).and_then(|left|left.checked_sub(1)).ok_or(15)?;
        let mut writer=PathWriter {data:Vec::new(),room};
        glyph.path.write_to(&mut writer).map_err(|_|15)?;
        let path=CString::new(writer.data).map_err(|_|16)?;
        bytes=bytes.checked_add(path.as_bytes_with_nul().len()).ok_or(15)?;
        elements=elements.checked_add(glyph.path.elements().len()).ok_or(15)?;
        paths.push(path);
    }
    Ok(DiagramLabel::Paths {layout,paths,elements,bytes})
}

#[repr(C)]
#[derive(Clone,Copy)]
pub struct DiagramGlyphView {
    pub face:*const ExactDiagramFace,pub gid:u32,pub byte_start:usize,pub byte_length:usize,
    pub x:f64,pub y:f64,pub scale:f64,pub path_d:*const c_char,pub path_bytes:usize,
}
#[repr(C)]
#[derive(Clone,Copy)]
pub struct DiagramClusterView {
    pub byte_start:usize,pub byte_length:usize,pub level:u8,
    pub x:f64,pub advance:f64,pub ascent:f64,pub descent:f64,
}

/// # Safety
/// Live plan/input slices and separate aligned outputs. Success transfers one Arc
/// owner; failure leaves both outputs untouched. Budgets are remaining graph budgets.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_resolve_label(plan:*const DiagramFontPlan,family:*const u8,family_length:usize,
    weight:u32,italic:u8,text:*const u8,text_length:usize,points:f64,default_rtl:u8,
    max_path_elements:usize,max_svg_path_bytes:usize,out:*mut *const DiagramLabel,metrics:*mut TextMetrics)->i32 {
    unsafe { resolve_label_impl(plan,family,family_length,weight,italic,text,text_length,points,default_rtl,
        max_path_elements,max_svg_path_bytes,None,out,metrics) }
}

/// Same ownership contract as resolve_label. Extra capacities are remaining request-wide limits.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_resolve_selectable_label(plan:*const DiagramFontPlan,family:*const u8,family_length:usize,
    weight:u32,italic:u8,text:*const u8,text_length:usize,points:f64,default_rtl:u8,max_elements:usize,max_bytes:usize,
    remaining_clusters:usize,remaining_glyphs:usize,out:*mut *const DiagramLabel,metrics:*mut TextMetrics)->i32 {
    unsafe { resolve_label_impl(plan,family,family_length,weight,italic,text,text_length,points,default_rtl,
        max_elements,max_bytes,Some((remaining_clusters,remaining_glyphs)),out,metrics) }
}

unsafe fn resolve_label_impl(plan:*const DiagramFontPlan,family:*const u8,family_length:usize,weight:u32,italic:u8,
    text:*const u8,text_length:usize,points:f64,default_rtl:u8,max_path_elements:usize,max_svg_path_bytes:usize,
    selection:Option<(usize,usize)>,out:*mut *const DiagramLabel,metrics:*mut TextMetrics)->i32 {
    if plan.is_null()||family.is_null()||family_length>512||!(1..=1000).contains(&weight)||italic>1||default_rtl>1
        ||(text.is_null()&&text_length!=0)||text_length>MAX_LABEL_BYTES||out.is_null()||metrics.is_null() {return 1;}
    let result=catch_unwind(AssertUnwindSafe(|| {
        let family=std::str::from_utf8(unsafe{std::slice::from_raw_parts(family,family_length)}).map_err(|_|4)?;
        let input=if text_length==0 {&[]} else {unsafe{std::slice::from_raw_parts(text,text_length)}};
        let text=std::str::from_utf8(input).map_err(|_|4)?;
        resolve(unsafe{&*plan},family,weight as u16,italic==1,text,points,default_rtl==1,max_path_elements,max_svg_path_bytes,selection)
    }));
    match result {
        Ok(Ok(label))=>{let measured=label.metrics();let owned=Arc::new(label);unsafe{metrics.write(measured);out.write(Arc::into_raw(owned));}0},
        Ok(Err(code))=>code,Err(_)=>MeasureError::Panic as i32,
    }
}
/// # Safety
/// Non-null label is a live Arc-backed owner. Zero means invalid, one text, two paths.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_kind(label:*const DiagramLabel)->i32 {
    if label.is_null(){return 0;}match unsafe{&*label}{DiagramLabel::Text(_)|DiagramLabel::SelectedText(_)=>1,DiagramLabel::Paths{..}=>2}
}
/// # Safety
/// Returned TextLayout is borrowed from the live label, never independently released.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_text(label:*const DiagramLabel)->*const DiagramTextLayout {
    if label.is_null(){return std::ptr::null();}match unsafe{&*label}{DiagramLabel::Text(text)=>Arc::as_ptr(text),DiagramLabel::SelectedText(selected)=>Arc::as_ptr(&selected.layout),_=>std::ptr::null()}
}
/// # Safety
/// Live label and separate writable outputs. Logical UTF8 is borrowed, not NUL terminated.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_logical(label:*const DiagramLabel,data:*mut *const u8,length:*mut usize)->i32 {
    if label.is_null()||data.is_null()||length.is_null(){return 1;}let text=unsafe{&*label}.logical();unsafe{data.write(text.as_ptr());length.write(text.len());}0
}
/// # Safety
/// Label is live. Text-kind/null owners have no path glyphs.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_glyph_count(label:*const DiagramLabel)->usize {
    if label.is_null(){return 0;}match unsafe{&*label}{DiagramLabel::Paths{layout,..}=>layout.glyphs.len(),_=>0}
}
/// # Safety
/// Live label and writable output. Face and NUL ASCII path bytes borrow the label.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_glyph_at(label:*const DiagramLabel,index:usize,out:*mut DiagramGlyphView)->i32 {
    if label.is_null()||out.is_null(){return 1;}
    let DiagramLabel::Paths{layout,paths,..}=(unsafe{&*label})else{return 1;};
    let (Some(glyph),Some(path))=(layout.glyphs.get(index),paths.get(index))else{return 1;};
    let Some(face)=layout.faces.get(glyph.face)else{return 1;};
    let view=DiagramGlyphView{face:Arc::as_ptr(face),gid:glyph.gid,byte_start:glyph.logical_range.start,byte_length:glyph.logical_range.len(),
        x:glyph.x,y:glyph.y,scale:glyph.scale,path_d:path.as_ptr(),path_bytes:path.as_bytes().len()};
    unsafe{out.write(view);}0
}
/// # Safety
/// Label is live. Text-kind/null owners have no positioned clusters.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_cluster_count(label:*const DiagramLabel)->usize {
    if label.is_null(){return 0;}match unsafe{&*label}{DiagramLabel::Paths{layout,..}=>layout.clusters.len(),_=>0}
}
/// # Safety
/// Live label and writable output. Range addresses its logical UTF8, in visual order.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_cluster_at(label:*const DiagramLabel,index:usize,out:*mut DiagramClusterView)->i32 {
    if label.is_null()||out.is_null(){return 1;}let DiagramLabel::Paths{layout,..}=(unsafe{&*label})else{return 1;};
    let Some(cluster)=layout.clusters.get(index)else{return 1;};
    unsafe{out.write(DiagramClusterView{byte_start:cluster.logical_range.start,byte_length:cluster.logical_range.len(),level:cluster.level,
        x:cluster.x,advance:cluster.advance,ascent:cluster.ascent,descent:cluster.descent});}0
}
/// # Safety
/// Live label and separate writable outputs. Debit these exact costs once from the
/// graph budget; bytes include each owned path's NUL, even for a zero-ink spacing glyph.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_label_path_usage(label:*const DiagramLabel,elements:*mut usize,bytes:*mut usize)->i32 {
    if label.is_null()||elements.is_null()||bytes.is_null(){return 1;}
    let cost=match unsafe{&*label}{DiagramLabel::Paths{elements,bytes,..}=>(*elements,*bytes),_ =>(0,0)};
    unsafe{elements.write(cost.0);bytes.write(cost.1);}0
}
/// # Safety
/// Retain one live Arc-backed label owner.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_retain_label(label:*const DiagramLabel){if !label.is_null(){unsafe{Arc::increment_strong_count(label);}}}
/// # Safety
/// Release exactly one label reference after all Graphviz accesses/cleanup complete.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_release_label(label:*const DiagramLabel){if !label.is_null(){drop(unsafe{Arc::from_raw(label)});}}

pub struct SelectionOutlineRuns(Vec<Arc<DiagramLabel>>);

/// Count retained optional shapes once per live layout. The caller owns the shared quota.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_selected_shape_usage(label:*const DiagramLabel,clusters:*mut usize,glyphs:*mut usize)->i32 {
    if label.is_null() || clusters.is_null() || glyphs.is_null() { return 1; }
    let counts = match unsafe { &*label } { DiagramLabel::SelectedText(text) => text.retained_counts(), _ => (0, 0) };
    unsafe { clusters.write(counts.0); glyphs.write(counts.1); } 0
}

/// Called on an eligible interactive draw after mandatory layout. The optional output
/// transfers only when every captured run, path and its serialization succeeded.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_selected_outlines(label:*const DiagramLabel,remaining_elements:*mut usize,max_bytes:usize,
    out:*mut *mut SelectionOutlineRuns)->i32 {
    if label.is_null() || remaining_elements.is_null() || out.is_null() { return 1; }
    let mut allowance=unsafe { remaining_elements.read() };
    let result=catch_unwind(AssertUnwindSafe(|| {
        let DiagramLabel::SelectedText(source) = (unsafe { &*label }) else { return Err(17); };
        let runs=source.outline_runs(&mut allowance, ||false).map_err(status)?;
        let mut remaining=max_bytes;
        let mut prepared=Vec::with_capacity(runs.len());
        for run in runs {
            let label=serialize_paths(run,remaining)?;
            let DiagramLabel::Paths{bytes,..}=&label else { return Err(16); };
            remaining=remaining.checked_sub(*bytes).ok_or(15)?;
            prepared.push(Arc::new(label));
        }
        Ok(SelectionOutlineRuns(prepared))
    }));
    // Element work is consumed independently of preparation and publication success.
    // An unwind leaves the cost of the current draw unknown.
    unsafe { remaining_elements.write(if result.is_err() { 0 } else { allowance }) };
    match result { Ok(Ok(owned))=>{unsafe{out.write(Box::into_raw(Box::new(owned)))};0},
        Ok(Err(code))=>code,Err(_)=>MeasureError::Panic as i32 }
}

/// Borrowed PATHS label in original TEXT run order, valid until runs are released.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_selected_outline_at(runs:*const SelectionOutlineRuns,index:usize)->*const DiagramLabel {
    if runs.is_null(){return std::ptr::null();}
    unsafe { &*runs }.0.get(index).map_or(std::ptr::null(),Arc::as_ptr)
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_release_selected_outlines(runs:*mut SelectionOutlineRuns){
    if !runs.is_null(){drop(unsafe{Box::from_raw(runs)});}
}

#[cfg(test)]
#[path="diagram_label_abi_tests.rs"]
mod tests;
