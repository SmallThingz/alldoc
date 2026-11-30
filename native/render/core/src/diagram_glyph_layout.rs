//! Plain-label glyph paths from one captured font plan. No SVG/HTML/path-alignment
//! activation occurs here; consumers must retain logical text independently of ink.
use crate::{diagram_font_plan::{DiagramFontPlan, ResolvedSpan},
    diagram_fonts::{ExactDiagramFace, MeasureError, TextMetrics, validate_measure_input}};
use std::{collections::BTreeSet, ops::Range, sync::Arc};
use unicode_segmentation::UnicodeSegmentation;
use wordcraft_fonts::{BezPath, GlyphOutlineError, ResolvedBidi, ShapedGlyph};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GlyphLayoutError {
    Measure(MeasureError), Outline(GlyphOutlineError), Cancelled, InvalidClusters, InvalidGeometry,
}
impl From<MeasureError> for GlyphLayoutError { fn from(error: MeasureError)->Self { Self::Measure(error) } }
impl From<GlyphOutlineError> for GlyphLayoutError { fn from(error: GlyphOutlineError)->Self { Self::Outline(error) } }

/// Owned exact faces live as long as every glyph path and logical cluster in this result.
pub struct PositionedLabel {
    pub logical_text: String,
    pub faces: Vec<Arc<ExactDiagramFace>>,
    pub glyphs: Vec<PositionedGlyph>,
    /// Visual order; each range addresses the unchanged logical UTF-8 string.
    pub clusters: Vec<PositionedCluster>,
    pub metrics: TextMetrics,
}
pub struct PositionedGlyph {
    pub face: usize,
    pub gid: u32,
    pub logical_range: Range<usize>,
    /// Baseline-relative point coordinates. Path remains in y-down font units.
    pub x: f64, pub y: f64, pub scale: f64,
    pub path: BezPath,
}
pub struct PositionedCluster {
    pub logical_range: Range<usize>, pub level: u8,
    pub x: f64, pub advance: f64, pub ascent: f64, pub descent: f64,
}
struct Run { range: Range<usize>, span: ResolvedSpan, glyphs: Vec<ShapedGlyph>, scale: f64 }
struct Unit { range: Range<usize>, run: usize, glyphs: Vec<usize>, advance: f64 }
pub(crate) struct PreparedLabel { pub label: PositionedLabel, pub spans: Vec<ResolvedSpan> }

impl DiagramFontPlan {
    /// The caller supplies its remaining existing path/output budget. Cancellation is
    /// polled at run/glyph boundaries; isolated-worker termination remains authoritative.
    /// Complex words are shaped as complete script/direction runs in one admitted face.
    pub fn position_plain_label(&self, family:&str, weight:u16, italic:bool, text:&str,
        size:f64, default_rtl:bool, max_path_elements:usize, cancelled:impl FnMut()->bool)
        ->Result<PositionedLabel,GlyphLayoutError> {
        let prepared=self.prepare_plain_label(family,weight,italic,text,size,default_rtl,max_path_elements,cancelled)?;
        self.record_spans(family,weight,italic,prepared.spans.iter())?;
        Ok(prepared.label)
    }

    pub(crate) fn prepare_plain_label(&self, family:&str, weight:u16, italic:bool, text:&str,
        size:f64, default_rtl:bool, max_path_elements:usize, cancelled:impl FnMut()->bool)
        ->Result<PreparedLabel,GlyphLayoutError> {
        self.prepare_font_stack_label(&[(family,false)],weight,italic,false,text,size,default_rtl,max_path_elements,cancelled)
    }

    pub(crate) fn prepare_font_stack_label(&self, families:&[(&str,bool)], weight:u16, italic:bool, allow_upright_fallback:bool, text:&str,
        size:f64, default_rtl:bool, max_path_elements:usize, mut cancelled:impl FnMut()->bool)
        ->Result<PreparedLabel,GlyphLayoutError> {
        validate_measure_input(text,size)?;
        if cancelled() { return Err(GlyphLayoutError::Cancelled); }
        if text.is_empty() {
            let span=self.choose_font_stack_with(families,weight,italic,allow_upright_fallback,|face|face.measure(text,size))?;
            if cancelled() { return Err(GlyphLayoutError::Cancelled); }
            let metrics=span.metrics;let face=Arc::clone(&span.face);
            return Ok(PreparedLabel { label:PositionedLabel { logical_text:String::new(),faces:vec![face],glyphs:Vec::new(),clusters:Vec::new(),metrics },spans:vec![span] });
        }
        let bidi=ResolvedBidi::new(text,default_rtl);
        let graphemes:BTreeSet<usize>=text.grapheme_indices(true).map(|(start,_)|start).chain(std::iter::once(text.len())).collect();
        let mut ranges=Vec::new();
        for script in wordcraft_fonts::shaping_script_ranges(text) {
            if !graphemes.contains(&script.start)||!graphemes.contains(&script.end) { return Err(GlyphLayoutError::InvalidClusters); }
            let mut start=script.start;let mut level=bidi.level_at(start);
            for (local,_) in text[script.clone()].char_indices().skip(1) {
                let at=script.start+local;let next=bidi.level_at(at);
                if next!=level {
                    if !graphemes.contains(&at) { return Err(GlyphLayoutError::InvalidClusters); }
                    ranges.push(start..at);start=at;level=next;
                }
            }
            ranges.push(start..script.end);
        }
        let mut runs=Vec::with_capacity(ranges.len());
        let mut metrics=TextMetrics::default();
        for range in ranges {
            if cancelled() { return Err(GlyphLayoutError::Cancelled); }
            let mut selected=None;
            let span=self.choose_font_stack_with(families,weight,italic,allow_upright_fallback,|face| {
                let (glyphs,measured)=face.shape_directional_run(&text[range.clone()],&text[..range.start],&text[range.end..],bidi.level_at(range.start)%2==1,size)?;
                selected=Some(glyphs);Ok(measured)
            })?;
            if cancelled() { return Err(GlyphLayoutError::Cancelled); }
            let glyphs=selected.ok_or(GlyphLayoutError::InvalidClusters)?;
            let scale=span.face.glyph_scale(size);
            if !scale.is_finite()||scale<=0.0 { return Err(GlyphLayoutError::InvalidGeometry); }
            metrics.ascent=metrics.ascent.max(span.metrics.ascent);
            metrics.descent=metrics.descent.max(span.metrics.descent);
            runs.push(Run { range,span,glyphs,scale });
        }
        let mut units=Vec::new();
        for (run_index,run) in runs.iter().enumerate() {
            let local=&text[run.range.clone()];
            let mut starts=BTreeSet::from([0]);
            let mut previous=0;
            for (index,glyph) in run.glyphs.iter().enumerate() {
                if glyph.cluster>=local.len()||!local.is_char_boundary(glyph.cluster)||(index>0&&glyph.cluster<previous) {
                    return Err(GlyphLayoutError::InvalidClusters);
                }
                previous=glyph.cluster;
                if graphemes.contains(&(run.range.start+glyph.cluster)) { starts.insert(glyph.cluster); }
            }
            let starts:Vec<_>=starts.into_iter().collect();
            let first=units.len();
            for (index,&start) in starts.iter().enumerate() {
                let end=starts.get(index+1).copied().unwrap_or(local.len());
                units.push(Unit { range:run.range.start+start..run.range.start+end,run:run_index,glyphs:Vec::new(),advance:0.0 });
            }
            for (glyph_index,glyph) in run.glyphs.iter().enumerate() {
                let unit=starts.partition_point(|&start|start<=glyph.cluster)-1;
                units[first+unit].glyphs.push(glyph_index);
                units[first+unit].advance+=f64::from(glyph.x_advance)*run.scale;
            }
        }
        if units.is_empty()||units[0].range.start!=0||units.last().is_none_or(|u|u.range.end!=text.len())
            ||units.windows(2).any(|pair|pair[0].range.end!=pair[1].range.start)
            ||units.iter().any(|unit|!unit.advance.is_finite()||unit.advance<0.0) { return Err(GlyphLayoutError::InvalidClusters); }
        let starts:Vec<_>=units.iter().map(|u|u.range.start).collect();
        let order=bidi.visual_order(text,0..text.len(),&starts);
        if order.len()!=units.len()||order.iter().copied().collect::<BTreeSet<_>>()!=(0..units.len()).collect::<BTreeSet<_>>() {
            return Err(GlyphLayoutError::InvalidClusters);
        }
        let mut glyphs=Vec::new();let mut clusters=Vec::with_capacity(units.len());
        let mut remaining=max_path_elements;let mut x=0.0;
        for index in order {
            let unit=&units[index];let run=&runs[unit.run];let mut pen=x;
            clusters.push(PositionedCluster { logical_range:unit.range.clone(),level:bidi.level_at(unit.range.start),
                x,advance:unit.advance,ascent:run.span.metrics.ascent,descent:run.span.metrics.descent });
            for &glyph_index in &unit.glyphs {
                if cancelled() { return Err(GlyphLayoutError::Cancelled); }
                let glyph=&run.glyphs[glyph_index];
                let path=run.span.face.checked_glyph_path(glyph.gid,remaining)?;
                remaining=remaining.checked_sub(path.elements().len()).ok_or(GlyphLayoutError::Outline(GlyphOutlineError::PathLimit))?;
                if cancelled() { return Err(GlyphLayoutError::Cancelled); }
                let at_x=pen+f64::from(glyph.x_offset)*run.scale;
                let at_y=-f64::from(glyph.y_offset)*run.scale;
                if !at_x.is_finite()||!at_y.is_finite() { return Err(GlyphLayoutError::InvalidGeometry); }
                glyphs.push(PositionedGlyph { face:unit.run,gid:glyph.gid,logical_range:unit.range.clone(),x:at_x,y:at_y,scale:run.scale,path });
                pen+=f64::from(glyph.x_advance)*run.scale;
            }
            x+=unit.advance;
            if !x.is_finite() { return Err(GlyphLayoutError::InvalidGeometry); }
        }
        metrics.advance_width=x;metrics.line_height=metrics.ascent+metrics.descent;
        if !metrics.line_height.is_finite()||metrics.line_height<=0.0 { return Err(GlyphLayoutError::InvalidGeometry); }
        if cancelled() { return Err(GlyphLayoutError::Cancelled); }
        let label=PositionedLabel { logical_text:text.into(),faces:runs.iter().map(|r|Arc::clone(&r.span.face)).collect(),glyphs,clusters,metrics };
        Ok(PreparedLabel { label,spans:runs.into_iter().map(|run|run.span).collect() })
    }
}

#[cfg(test)]
#[path="diagram_glyph_layout_tests.rs"]
pub(crate) mod tests;
