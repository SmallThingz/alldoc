//! One captured font plan supplies both numeric probes and retained final paint.
//! Emitted glyph receipts are verified before publication.
use crate::{diagram_font_plan::DiagramFontPlan, word_prepared_merman_line::WordPreparedMermaidLine};
use merman::{OperationControl,OperationPhase};
use merman_render::{environment::{HostTextMeasurer,HostTextMeasurement,HostTextMeasurementRequest,
    HostTextMeasurementError,HostMeasurementResult,TextMeasurementOperation as Op},
    text::{TextStyle,TextMetrics,WrapMode,PreparedSvgText,try_measure_wrapped_text_with_line_metrics,
        split_html_br_lines,font_families_for_host,font_weight_for_host}};
use std::sync::{Arc,Mutex};

type Error=HostTextMeasurementError;
fn error(message:impl Into<String>)->Error{Error::new(message)}
fn check(control:&OperationControl)->Result<(),Error>{
    control.terminal_checkpoint_at(OperationPhase::Layout).map_err(|e|error(e.to_string()))
}
struct Style { families:Vec<(String,bool)>,description:String,weight:u16,italic:bool,size:f64 }
impl Style {
    fn parse(style:&TextStyle)->Result<Self,Error>{
        if !style.font_size.is_finite()||style.font_size<=0.0{return Err(error("Invalid captured font size"));}
        let description=style.font_family.as_deref().unwrap_or("sans-serif");
        let families=font_families_for_host(description).ok_or_else(||error("Unsupported CSS font family stack"))?;
        let weight=font_weight_for_host(style.font_weight.as_deref().unwrap_or("normal"),400)
            .ok_or_else(||error("Unsupported CSS font weight"))?;
        let italic=match style.font_style.as_deref().unwrap_or("normal").trim(){
            "normal"=>false,"italic"=>true,
            _=>return Err(error("Captured fonts do not synthesize oblique or unresolved font styles")),
        };
        Ok(Self{families,description:description.into(),weight,italic,size:style.font_size})
    }
}

/// Per-render state. Probe paths drop immediately; only final emitted-line candidates
/// remain owned until the consumer accepts the exact SVG and corresponding receipts.
pub struct CapturedMermaidMeasurer {
    plan:Arc<DiagramFontPlan>,
    max_path_elements:usize,
    retained:Mutex<Retained>,
}
struct Retained { elements:usize,lines:Vec<WordPreparedMermaidLine>,
    receipts:Vec<(Arc<PreparedSvgText>,f64,f64)>,failure:Option<String>,
    collect_wraps:bool, wrap_bytes:usize, wraps:Vec<alldoc_merman_consumer::WrappedPaintSource> }
impl CapturedMermaidMeasurer {
    pub fn new(plan:Arc<DiagramFontPlan>,max_path_elements:usize)->Self{
        Self{plan,max_path_elements,retained:Mutex::new(Retained{elements:0,lines:Vec::new(),receipts:Vec::new(),failure:None,collect_wraps:false,wrap_bytes:0,wraps:Vec::new()})}
    }
    fn record_placements(&self, placements: &[(&Arc<PreparedSvgText>,f64,f64)],
        wrapped:Option<(&str,&dyn Fn(usize)->(std::ops::Range<usize>,bool))>) -> Result<(),Error> {
        let mut state = self.retained.lock().unwrap_or_else(|error| error.into_inner());
        let previous = state.receipts.len();
        for &(paint, left, baseline) in placements {
            if !left.is_finite() || !baseline.is_finite()
                || !state.lines.iter().any(|line| Arc::ptr_eq(&line.paint(), paint))
                || state.receipts.iter().any(|(old, _, _)| Arc::ptr_eq(old, paint))
            {
                state.receipts.truncate(previous);
                let message = "Prepared paint was emitted without its unique owned label";
                state.failure = Some(message.into());
                return Err(error(message));
            }
            state.receipts.push((Arc::clone(paint), left, baseline));
        }
        if state.collect_wraps && state.receipts.len() <= alldoc_merman_consumer::MAX_USECASE_PAINT_FRAMES
            && let Some((source,span_at))=wrapped
            && source.len()<=alldoc_merman_consumer::SOURCE_BYTES.saturating_sub(state.wrap_bytes) {
            let mut spans=Vec::with_capacity(placements.len());
            for (i,(paint,_,_)) in placements.iter().enumerate() {
                let (range,selected_hyphen)=span_at(i);
                if selected_hyphen || source.get(range.clone())!=Some(paint.logical_text.as_str()) {return Ok(());}
                spans.push(range);
            }
            state.wrap_bytes+=source.len();
            state.wraps.push(alldoc_merman_consumer::WrappedPaintSource { first_receipt:previous,logical:source.into(),spans });
        }
        Ok(())
    }
    fn failed(&self,message:impl Into<String>)->Error{
        let message=message.into();
        let mut state=self.retained.lock().unwrap_or_else(|e|e.into_inner());
        if state.failure.is_none(){state.failure=Some(message.clone());}
        error(message)
    }
    pub fn check_failure(&self)->Result<(),Error>{
        let state=self.retained.lock().unwrap_or_else(|e|e.into_inner());
        match &state.failure{Some(message)=>Err(error(message.clone())),None=>Ok(())}
    }
    pub fn paint_receipts(&self)->Result<Vec<(Arc<PreparedSvgText>,f64,f64)>,Error>{
        self.check_failure()?;
        let state=self.retained.lock().unwrap_or_else(|e|e.into_inner());
        if state.lines.len()!=state.receipts.len(){return Err(error("A prepared font label was not emitted"));}
        Ok(state.receipts.clone())
    }
    /// The consumer passes the Arc it matched against an accepted emitted path group.
    pub fn with_emitted_clusters<T>(&self, paint:&Arc<PreparedSvgText>,
        visit:impl FnOnce(&[crate::diagram_glyph_layout::PositionedCluster])->T)->Option<T>{
        let state=self.retained.lock().unwrap_or_else(|e|e.into_inner());
        state.lines.iter().find(|line|Arc::ptr_eq(&line.paint(),paint))
            .map(|line|visit(line.positioned_clusters()))
    }
    fn line(&self,text:&str,style:&TextStyle,control:&OperationControl)->Result<WordPreparedMermaidLine,Error>{
        check(control)?;let style=Style::parse(style)?;
        let refs:Vec<_>=style.families.iter().map(|(name,generic)|(name.as_str(),*generic)).collect();
        let line=WordPreparedMermaidLine::prepare_with_stack(Arc::clone(&self.plan),&refs,&style.description,
            style.weight,style.italic,text,style.size,false,self.max_path_elements,||check(control).is_err())
            .map_err(|e|error(format!("Captured font shaping failed: {e:?}")))?;
        check(control)?;Ok(line)
    }
    fn metrics(&self,text:&str,style:&TextStyle,control:&OperationControl,preserve:bool,
        tspan_preserve:bool,baseline:Option<Op>)->Result<Probe,Error>{
        let mut normalized=normalize_svg_space(text,preserve);
        // The reference tspan probe preserves the child's spaces but leaves the
        // single-node root in Default mode, which removes one edge space each.
        if tspan_preserve{
            if normalized.starts_with(' '){normalized.remove(0);}
            if normalized.ends_with(' '){normalized.pop();}
        }
        if normalized.is_empty(){return Ok(Probe::default());}
        let line=self.line(&normalized,style,control)?;
        let [left,top,right,bottom]=line.metric_box();
        let mut offset=0.0;
        if let Some(operation)=baseline{
            offset=match operation{
                Op::CreateTextBBoxYOffset=>style.font_size,
                Op::CreateTextMiddleBBoxYOffset=>style.font_size+line.middle_offset().ok_or_else(||error("Font has no admitted middle baseline"))?,
                Op::RawMiddleBBoxYOffset=>line.middle_offset().ok_or_else(||error("Font has no admitted middle baseline"))?,
                Op::RawHangingBBoxYOffset=>line.hanging_offset().ok_or_else(||error("Font has no admitted hanging baseline"))?,
                _=>return Err(error("Invalid baseline operation")),
            };
        }
        let ink=line.ink_bounds();
        let probe=Probe{advance:line.advance(),left,right,top:top+offset,bottom:bottom+offset,
            ink_left:if ink==[0.0;4]{left}else{ink[0]},ink_right:if ink==[0.0;4]{right}else{ink[2]}};
        if !probe.valid(){return Err(error("Captured metrics are not finite"));}Ok(probe)
    }
    fn operation(&self,request:HostTextMeasurementRequest<'_>,control:&OperationControl)->Result<HostTextMeasurement,Error>{
        check(control)?;
        let style=request.style;
        if request.operation == Op::MermaidCalculateTextDimensions && style.font_size == 0.0 {
            // Stable Merman asks for dimensions even for paintless C4 rows.
            return Ok(HostTextMeasurement::Metrics(TextMetrics {
                width: 0.0,
                height: 0.0,
                line_count: 1,
            }));
        }
        Style::parse(style)?;
        let result=match request.operation{
            Op::Measure|Op::Wrapped|Op::WrappedWithRawWidth=>{
                let (mut layout,rows)=try_measure_wrapped_text_with_line_metrics(request.text,style,
                    request.max_width,request.wrap_mode,|text,style|{
                        let row=self.metrics(text,style,control,request.wrap_mode==WrapMode::HtmlLike,false,None)?;
                        Ok::<_,Error>((row.advance,row))
                    })?;
                layout.metrics.height=match request.wrap_mode{
                    WrapMode::HtmlLike=>layout.metrics.line_count as f64*style.font_size*1.5,
                    WrapMode::SvgLike|WrapMode::SvgLikeSingleRun=>{
                        let mut box_:Option<(f64,f64)>=None;
                        for (index,row) in rows.iter().enumerate(){
                            if row.height()>0.0{
                                let y=index as f64*style.font_size*1.1;
                                box_=Some(match box_{None=>(y+row.top,y+row.bottom),Some((top,bottom))=>(top.min(y+row.top),bottom.max(y+row.bottom))});
                            }
                        }
                        box_.map_or(0.0,|(top,bottom)|bottom-top)
                    }
                };
                if ![layout.metrics.width,layout.metrics.height].into_iter().all(|n|n.is_finite()&&n>=0.0)
                    ||layout.raw_width.is_some_and(|n|!n.is_finite()||n<0.0){return Err(error("Invalid wrapped font geometry"));}
                if request.operation==Op::WrappedWithRawWidth{
                    HostTextMeasurement::WrappedWithRawWidth{metrics:layout.metrics,raw_width:layout.raw_width}
                }else{HostTextMeasurement::Metrics(layout.metrics)}
            }
            operation=>{
                if operation==Op::HtmlLineHeight{
                    let empty=request.text.bytes().all(|b|matches!(b,b' '|b'\t'|b'\n'|b'\r'|0x0c));
                    return Ok(HostTextMeasurement::Length(if empty{0.0}else{style.font_size*1.5}));
                }
                let simple;
                let text=if matches!(operation,Op::SimpleBBoxWidth|Op::SimpleBBoxHeight|Op::MermaidCalculateTextDimensions){
                    simple=split_html_br_lines(request.text).join(" ");simple.as_str()
                }else{request.text};
                let baseline=matches!(operation,Op::CreateTextBBoxYOffset|Op::CreateTextMiddleBBoxYOffset
                    |Op::RawMiddleBBoxYOffset|Op::RawHangingBBoxYOffset).then_some(operation);
                let row=self.metrics(text,style,control,operation==Op::CanvasMeasureTextWidth||request.wrap_mode==WrapMode::HtmlLike,
                    matches!(operation,Op::TspanBBoxWidth|Op::TspanBBoxHeight)&&request.wrap_mode==WrapMode::HtmlLike,baseline)?;
                match operation{
                    Op::ComputedLength|Op::CanvasMeasureTextWidth=>HostTextMeasurement::Length(row.advance),
                    Op::BBoxX|Op::BBoxXWithAsciiOverhang|Op::TitleBBoxX=>{
                        let (left,right)=if operation==Op::BBoxX{(row.left,row.right)}else{(row.left.min(row.ink_left),row.right.max(row.ink_right))};
                        HostTextMeasurement::HorizontalExtents{left:(row.advance/2.0-left).max(0.0),right:(right-row.advance/2.0).max(0.0)}
                    }
                    Op::SimpleBBoxWidth|Op::RawBBoxWidth|Op::TspanBBoxWidth|Op::WrapProbeBBoxWidth|Op::BoundingClientRectWidth=>HostTextMeasurement::Length(row.width()),
                    Op::SimpleBBoxHeight|Op::RawBBoxHeight|Op::TspanBBoxHeight=>HostTextMeasurement::Length(row.height()),
                    Op::CreateTextBBoxYOffset|Op::CreateTextMiddleBBoxYOffset|Op::RawBBoxYOffset|Op::RawMiddleBBoxYOffset|Op::RawHangingBBoxYOffset=>HostTextMeasurement::Length(row.top),
                    Op::MermaidCalculateTextDimensions=>HostTextMeasurement::Metrics(TextMetrics{width:row.width(),height:row.height(),line_count:1}),
                    Op::Measure|Op::Wrapped|Op::WrappedWithRawWidth|Op::HtmlLineHeight=>unreachable!(),
                }
            }
        };
        check(control)?;Ok(result)
    }
    /// Called only after the consumer joins every retained paint binding with actual
    /// emitted paths and validates the complete output. Dropping the host publishes none.
    pub fn commit_accepted_paint(&self,accepted_bindings:&[String])->Result<(),Error>{
        self.check_failure()?;
        let mut state=self.retained.lock().unwrap_or_else(|e|e.into_inner());
        if state.lines.len()!=accepted_bindings.len()||state.lines.iter().zip(accepted_bindings).any(|(line,id)|line.paint().binding_id!=*id){
            return Err(error("Prepared font paint receipt does not match accepted SVG"));
        }
        let lines=std::mem::take(&mut state.lines);state.elements=0;drop(state);
        for line in lines{line.commit_after_accepted_svg().map_err(|e|error(format!("Could not publish captured font usage: {e:?}")))?;}
        Ok(())
    }
}
#[derive(Default)]
struct Probe{advance:f64,left:f64,right:f64,top:f64,bottom:f64,ink_left:f64,ink_right:f64}
impl Probe{
    fn width(&self)->f64{self.right-self.left}
    fn height(&self)->f64{self.bottom-self.top}
    fn valid(&self)->bool{[self.advance,self.left,self.right,self.top,self.bottom,self.ink_left,self.ink_right].into_iter().all(f64::is_finite)
        &&self.advance>=0.0&&self.width()>=0.0&&self.height()>=0.0}
}
fn normalize_svg_space(text:&str,preserve:bool)->String{
    // Exact XML/SVG normalization is joined by the finite upstream source review.
    let text=text.replace("\r\n","\n").replace('\r',"\n");
    if preserve{return text.chars().map(|c|if matches!(c,'\n'|'\t'){' '}else{c}).collect();}
    let mut out=String::new();let mut space=false;
    for c in text.chars(){
        if matches!(c,' '|'\t'|'\n'){space=!out.is_empty();}
        else{if space{out.push(' ');space=false;}out.push(c);}
    }
    out
}
impl HostTextMeasurer for CapturedMermaidMeasurer{
    fn svg_middle_anchor_bounds(&self, text: &str, style: &TextStyle, control: &OperationControl)
        -> Result<Option<[f64; 4]>, Error> {
        let normalized = normalize_svg_space(text, false);
        let line = self.line(&normalized, style, control)?;
        let Some(middle) = line.middle_offset() else { return Ok(None) };
        let [ml, mt, mr, mb] = line.metric_box();
        let [il, it, ir, ib] = line.ink_bounds();
        let advance = line.advance();
        Ok(Some([ml.min(il).min(0.0) - advance / 2.0, mt.min(it) + middle,
            mr.max(ir).max(advance) - advance / 2.0, mb.max(ib) + middle]))
    }

    fn svg_font_x_height(&self, style: &TextStyle, control: &OperationControl) -> Result<Option<f64>, Error> {
        // An empty line selects the primary face and carries its SVG metrics.
        // The primary face may measure its x outline once. This probe records no final paint.
        self.line("", style, control).map(|line| line.paint().font_x_height)
            .map_err(|error| self.failed(error.message().to_owned()))
    }

    fn record_prepared_svg_text(&self, placements:&[(&Arc<PreparedSvgText>,f64,f64)]) -> Result<(),Error> {
        self.record_placements(placements,None)
    }
    fn record_wrapped_svg_text(&self, placements:&[(&Arc<PreparedSvgText>,f64,f64)], source:&str,
        span_at:&dyn Fn(usize)->(std::ops::Range<usize>,bool)) -> Result<(),Error> {
        self.record_placements(placements,Some((source,span_at)))
    }
    fn measure(&self,request:HostTextMeasurementRequest<'_>)->HostMeasurementResult{
        self.measure_with_control(request,&OperationControl::new())
    }
    fn measure_with_control(&self,request:HostTextMeasurementRequest<'_>,control:&OperationControl)->HostMeasurementResult{
        self.operation(request,control).map(Some).map_err(|e|self.failed(e.message().to_owned()))
    }
    fn requires_prepared_svg_text(&self)->bool{true}
    fn prepare_svg_text_with_control(&self,text:&str,style:&TextStyle,control:&OperationControl)
        ->Result<Option<Arc<PreparedSvgText>>,Error>{
        let line=self.line(text,style,control).map_err(|e|self.failed(e.message().to_owned()))?;
        let paint=line.paint();let elements=line.path_elements();
        let mut state=self.retained.lock().unwrap_or_else(|e|e.into_inner());
        let total=state.elements.checked_add(elements).filter(|n|*n<=self.max_path_elements);
        let Some(total)=total else{state.failure=Some("Captured paint exceeds the owned path budget".into());return Err(error("Captured paint exceeds the owned path budget"));};
        state.elements=total;state.lines.push(line);Ok(Some(paint))
    }
}

impl alldoc_merman_consumer::CapturedPaintVerifier for CapturedMermaidMeasurer {
    fn collect_usecase_wrap_sources(&self) {
        self.retained.lock().unwrap_or_else(|e|e.into_inner()).collect_wraps=true;
    }
    fn take_wrap_sources(&self)->Vec<alldoc_merman_consumer::WrappedPaintSource> {
        std::mem::take(&mut self.retained.lock().unwrap_or_else(|e|e.into_inner()).wraps)
    }
    fn emitted_paint(&self)->Result<Vec<alldoc_merman_consumer::CapturedPaintReceipt>,alldoc_merman_consumer::Failure>{
        self.paint_receipts().map(|values|values.into_iter().map(|(paint,left,baseline)|
            alldoc_merman_consumer::CapturedPaintReceipt{paint,left,baseline}).collect())
            .map_err(|error|alldoc_merman_consumer::Failure{kind:alldoc_merman_consumer::FailureKind::Renderer,message:error.message().into()})
    }
    fn accept_paint(&self,bindings:&[String])->Result<(),alldoc_merman_consumer::Failure>{
        self.commit_accepted_paint(bindings).map_err(|error|alldoc_merman_consumer::Failure{
            kind:alldoc_merman_consumer::FailureKind::Renderer,message:error.message().into()})
    }
}

#[cfg(test)]
#[path="captured_merman_measurer_tests.rs"]
mod tests;
