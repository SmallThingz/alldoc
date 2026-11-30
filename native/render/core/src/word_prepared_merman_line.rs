//! Offside native projector for the optional Merman final-line paint hook.
//! Not included in the current Cargo graph. Requires the ready outline V2 and
//! the narrow Word re-export of existing kurbo PathEl/Shape (no new dependency).
use crate::{diagram_font_plan::{DiagramFontPlan,ResolvedSpan}, diagram_fonts::content_sha256,
    diagram_glyph_layout::{GlyphLayoutError,PositionedCluster}};
use merman_render::text::{PreparedSvgText,PreparedSvgGlyph,SvgGlyphElement};
use std::sync::Arc;
use wordcraft_fonts::{PathEl,Shape};

pub struct WordPreparedMermaidLine {
    plan:Arc<DiagramFontPlan>,
    family:String,weight:u16,italic:bool,
    metric_box:[f64;4],
    middle_offset:Option<f64>, hanging_offset:Option<f64>,
    clusters:Vec<PositionedCluster>,
    spans:Vec<ResolvedSpan>,
    paint:Arc<PreparedSvgText>,
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diagram_glyph_layout::tests::plan;
    #[test]
    fn spacing_projection_keeps_advance_and_never_claims_visible_ink() {
        let plan=Arc::new(plan());let before=plan.checked_usage().unwrap();
        let label=WordPreparedMermaidLine::prepare(Arc::clone(&plan),"Source Sans 3",400,false," ",12.0,false,0,||false).unwrap();
        assert!(label.advance()>0.0);assert_eq!(label.ink_bounds(),[0.0;4]);
        assert!(label.paint().glyphs.iter().all(|glyph|glyph.path.is_empty()));
        assert!(Arc::ptr_eq(&label.paint(),&label.paint()));
        drop(label);assert_eq!(plan.checked_usage().unwrap(),before);
    }
    #[test]
    fn measured_projection_only_publishes_usage_after_acceptance() {
        let plan=Arc::new(plan());let before=plan.checked_usage().unwrap();
        let label=WordPreparedMermaidLine::prepare(Arc::clone(&plan),"Source Sans 3",400,false,"Office g",12.0,false,usize::MAX,||false).unwrap();
        assert!(label.paint().valid_for("Office g"));
        assert!(label.paint().glyphs.iter().any(|glyph|!glyph.path.is_empty()));
        assert_eq!(plan.checked_usage().unwrap(),before);
        let paint=label.paint();label.commit_after_accepted_svg().unwrap();
        assert_eq!(paint.logical_text,"Office g");
        assert_eq!(plan.checked_usage().unwrap()["usedAliases"].as_array().unwrap().len(),1);
    }
}
impl WordPreparedMermaidLine {
    /// Size is in the same SVG user units used by the request's TextStyle, not
    /// Android density pixels. The caller supplies its remaining operation budget.
    pub fn prepare(plan:Arc<DiagramFontPlan>,family:&str,weight:u16,italic:bool,text:&str,
        size:f64,default_rtl:bool,max_elements:usize,cancelled:impl FnMut()->bool)
        ->Result<Self,GlyphLayoutError> {
        Self::prepare_with_stack(plan,&[(family,false)],family,weight,italic,text,size,default_rtl,max_elements,cancelled)
    }
    pub fn prepare_with_stack(plan:Arc<DiagramFontPlan>,families:&[(&str,bool)],family_description:&str,
        weight:u16,italic:bool,text:&str,size:f64,default_rtl:bool,max_elements:usize,
        mut cancelled:impl FnMut()->bool)->Result<Self,GlyphLayoutError> {
        let prepared=plan.prepare_font_stack_label(families,weight,italic,true,text,size,default_rtl,max_elements,&mut cancelled)?;
        let layout=prepared.label;
        let mut glyphs=Vec::with_capacity(layout.glyphs.len());
        let mut ink:Option<[f64;4]>=None;
        for glyph in &layout.glyphs {
            if cancelled(){return Err(GlyphLayoutError::Cancelled);}
            let mut path=Vec::with_capacity(glyph.path.elements().len());
            for element in glyph.path.elements() {
                if cancelled(){return Err(GlyphLayoutError::Cancelled);}
                path.push(match *element {
                    PathEl::MoveTo(p)=>SvgGlyphElement::Move(p.x,p.y),
                    PathEl::LineTo(p)=>SvgGlyphElement::Line(p.x,p.y),
                    PathEl::QuadTo(a,b)=>SvgGlyphElement::Quad(a.x,a.y,b.x,b.y),
                    PathEl::CurveTo(a,b,c)=>SvgGlyphElement::Curve(a.x,a.y,b.x,b.y,c.x,c.y),
                    PathEl::ClosePath=>SvgGlyphElement::Close,
                });
            }
            if !path.is_empty() {
                let box_=glyph.path.bounding_box();
                let bounds=[glyph.x+box_.x0*glyph.scale,glyph.y+box_.y0*glyph.scale,
                    glyph.x+box_.x1*glyph.scale,glyph.y+box_.y1*glyph.scale];
                if !bounds.into_iter().all(f64::is_finite){return Err(GlyphLayoutError::InvalidGeometry);}
                ink=Some(match ink {None=>bounds,Some(old)=>[old[0].min(bounds[0]),old[1].min(bounds[1]),old[2].max(bounds[2]),old[3].max(bounds[3])]});
            }
            glyphs.push(PreparedSvgGlyph{x:glyph.x,y:glyph.y,scale:glyph.scale,path});
        }
        let bounds=ink.unwrap_or([0.0;4]);
        // Binding is internal evidence, never a label reconstructed from path data.
        let mut identity=Vec::new();
        identity.extend_from_slice(plan.fingerprint().as_bytes());identity.push(0);
        identity.extend_from_slice(text.as_bytes());identity.push(0);
        identity.extend_from_slice(family_description.as_bytes());identity.push(0);
        identity.extend_from_slice(&weight.to_le_bytes());identity.push(u8::from(italic));
        identity.extend_from_slice(&size.to_bits().to_le_bytes());identity.push(u8::from(default_rtl));
        for face in &layout.faces {
            identity.extend_from_slice(face.binding().alias.as_bytes());identity.push(0);
            identity.extend_from_slice(face.binding().generation.as_bytes());identity.push(0);
        }
        let primary=plan.choose_font_stack_with(families,weight,italic,true,|face|face.measure("",size))?;
        let (upem,ascent,descent,_,declared_x_height)=primary.face.declared_typography()?;
        if cancelled(){return Err(GlyphLayoutError::Cancelled);}
        let x_height=primary.face.svg_x_height(declared_x_height);
        let paint=Arc::new(PreparedSvgText {logical_text:layout.logical_text,binding_id:content_sha256(&identity),
            advance:layout.metrics.advance_width,ink_left:bounds[0],ink_top:bounds[1],ink_right:bounds[2],ink_bottom:bounds[3],
            // Explicit native line-box centering, not a claim of browser central-baseline parity.
            baseline_from_middle:(ascent-descent)*size/upem/2.0,font_ascent:Some(ascent*size/upem),
            font_x_height:x_height.map(|height|height*size/upem),glyphs});
        if !paint.valid_for(text){return Err(GlyphLayoutError::InvalidGeometry);}
        if cancelled(){return Err(GlyphLayoutError::Cancelled);}
        // Metric boxes are computed from the same positioned clusters used by paint.
        // Empty logical text has no metric box; successfully shaped spaces retain one.
        let mut metric_box:Option<[f64;4]>=None;
        for cluster in &layout.clusters {
            // SVG metric boxes use cluster advance and selected-font extents,
            // independently of glyph offsets or visible outline overhang. The
            // reference SVG policy gives a zero-advance cluster a one-unit box.
            let next=[cluster.x,-cluster.ascent,
                cluster.x+if cluster.advance>0.0{cluster.advance}else{1.0},cluster.descent];
            metric_box=Some(match metric_box{None=>next,Some(old)=>[
                old[0].min(next[0]),old[1].min(next[1]),old[2].max(next[2]),old[3].max(next[3])]});
        }
        let metric_box=metric_box.unwrap_or([0.0;4]);
        // Baseline operations are filled from actual font-instance metrics. Missing
        // x-height cannot become a guessed fraction of the em square.
        // Baseline selection belongs to the authored span's primary font, even
        // when a script run needs another captured face for glyph coverage.
        let middle_offset=x_height.map(|height|height*size/upem/2.0);
        // This is the explicit SVG hanging-baseline policy, not a glyph metric.
        let hanging_offset=Some(ascent*size/upem*0.8);
        Ok(Self {plan,family:family_description.into(),weight,italic,clusters:layout.clusters,spans:prepared.spans,paint,
            metric_box,middle_offset,hanging_offset})
    }
    /// The exact same Arc must be retained from final bounds through SVG emission.
    pub fn paint(&self)->Arc<PreparedSvgText>{Arc::clone(&self.paint)}
    pub(crate) fn positioned_clusters(&self)->&[PositionedCluster]{
        &self.clusters
    }
    pub fn advance(&self)->f64{self.paint.advance}
    pub fn ink_bounds(&self)->[f64;4]{[self.paint.ink_left,self.paint.ink_top,self.paint.ink_right,self.paint.ink_bottom]}
    pub fn metric_box(&self)->[f64;4]{self.metric_box}
    pub fn middle_offset(&self)->Option<f64>{self.middle_offset}
    pub fn hanging_offset(&self)->Option<f64>{self.hanging_offset}
    pub fn path_elements(&self)->usize{self.paint.glyphs.iter().map(|glyph|glyph.path.len()).sum()}
    /// Do not call for measurement/wrapping probes or a rejected SVG operation.
    pub fn commit_after_accepted_svg(self)->Result<(),GlyphLayoutError>{
        self.plan.record_spans(&self.family,self.weight,self.italic,self.spans.iter())?;Ok(())
    }
}
