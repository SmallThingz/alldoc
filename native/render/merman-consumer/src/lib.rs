use std::collections::{BTreeMap, HashMap, HashSet};

use merman::model::families::flowchart::{FlowEdgeMarker, FlowEdgeVisibility, FlowchartModel};
use merman::svg::{SvgOutputPolicy, SvgPipelinePreset};
use merman::{MermaidEngine, OperationControl, RenderError, Renderer,
    SourcePresentationConfig, SvgEnvironment, SvgRequest, TerminalDiagnosticClass};
use roxmltree::{Document, Node};
use serde_json::{Value, json};

include!("paint_receipts.rs");
mod usecase_selection;
mod pie_selection;
mod treemap_appearance;
mod er_selection;
mod flow_selection;
mod reader_paint;
pub use reader_paint::{ReaderPaperRequest, READER_PAINT_POLICY};
pub use flow_selection::ConfiguredFlowInventory;
mod gantt_selection;
mod flow_inline_math;
pub use flow_inline_math::{InlineMathClip, InlineMathFlowSelection, InlineMathGlyph, InlineMathReceipt, InlineMathReceipts, InlineMathRow, InlineMathScripts};
mod state_selection;
mod mindmap_frame_index;
mod kanban_selection;
pub use kanban_selection::KanbanLabelInventory;

pub const SOURCE_BYTES: usize = 65_536;
pub const SVG_UTF16_UNITS: usize = 4 * 1024 * 1024;
const DESCRIPTION_UNITS: usize = 32_768;
const MAX_SEQUENCE_SELECTION_LAYERS: usize = 128;

fn exceeds_utf16_limit(text: &str, limit: usize) -> bool {
    // Each UTF-16 unit requires at least one UTF-8 byte.
    text.len() > limit && text.encode_utf16().count() > limit
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FailureKind { Source, Renderer, Cancelled }

#[derive(Debug)]
pub struct Failure { pub kind: FailureKind, pub message: String }
impl std::fmt::Display for Failure {
    fn fmt(&self, out: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { out.write_str(&self.message) }
}
impl std::error::Error for Failure {}

#[derive(Debug)]
pub struct MindmapProof {
    pub configured: bool,
    pub viewport: KanbanLabelInventory,
    pub rows: Vec<(String, [f64; 4])>,
}

#[derive(Debug)]
pub struct Layout {
    pub svg: String,
    pub stock_treemap_leaf_strokes: bool,
    /// Unapplied SVG-bound producer plan; never evidence of changed raster paint.
    pub reader_paint: Option<Value>,
    pub width: f64,
    pub height: f64,
    pub semantic_graph: Value,
    pub raster_fonts_unused: bool,
    pub timeline_selection: Option<TimelineSelection>,
    pub mindmap_inventory: Option<MindmapProof>,
    pub sequence_reading_order: Option<Vec<usize>>,
    pub sequence_label_inventory: Option<SequenceLabelInventory>,
    pub usecase_viewport_selection: Option<UsecaseViewportSelection>,
    pub class_viewport_selection: Option<ViewportLabelSelection>,
    pub er_viewport_selection: Option<ErViewportLabelSelection>,
    pub state_viewport_selection: Option<OrderedViewportLabelSelection>,
    pub pie_inventory: Option<(Vec<usize>, f64)>,
    pub gantt_inventory: Option<(Vec<usize>, f64)>,
    pub kanban_inventory: Option<KanbanLabelInventory>,
    pub flow_viewport_inventory: Option<ViewportLabelSelection>,
    pub configured_flow: Option<flow_selection::ConfiguredFlowInventory>,
    pub inline_math_flow: Option<InlineMathFlowSelection>,
}

#[derive(Debug)]
pub struct SequenceLabelInventory {
    pub labels: usize,
    pub stylesheet: std::ops::Range<usize>,
}

#[derive(Debug)]
pub struct ViewportLabelSelection {
    pub expected_labels: usize,
    pub min_vector_gap: f64,
    pub checks: Vec<LabelShadowCheck>,
}

#[derive(Debug)]
pub struct UsecaseViewportSelection {
    pub already_clipped: bool,
    pub viewport: ViewportLabelSelection,
    pub clips: Vec<(String,[f64;4])>,
}

#[derive(Debug)]
pub struct OrderedViewportLabelSelection {
    pub proof: ViewportLabelSelection,
    pub reading_order: Vec<usize>,
}

#[derive(Debug)]
pub struct ErViewportLabelSelection {
    pub proof: ViewportLabelSelection,
    pub reading_order: Vec<usize>,
    pub complete: Option<ErCompleteLabelInventory>,
}

#[derive(Debug)]
pub struct ErCompleteLabelInventory {
    pub text: String,
    pub min_vector_gap: f64,
}

#[derive(Debug)]
pub struct LabelShadowCheck {
    pub owner: String,
    pub bounds: [f64; 4],
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TimelineSelection {
    Complete,
    MissingPaint,
    FrameFailure,
    ResourceLimit,
}

fn failed(kind: FailureKind, message: impl Into<String>) -> Failure {
    Failure { kind, message: message.into() }
}
fn checkpoint(control: &OperationControl) -> Result<(), Failure> {
    control.checkpoint().map_err(|error| failed(FailureKind::Cancelled, error.to_string()))
}
fn paint_session(control: &OperationControl) -> Result<merman_render::environment::RenderSession, Failure> {
    use merman_render::environment::{RenderEnvironment, RenderEnvironmentError};
    RenderEnvironment::deterministic().begin_session_with_control(control.clone()).map_err(|error| {
        let kind = if matches!(error, RenderEnvironmentError::Cancelled(_)) { FailureKind::Cancelled } else { FailureKind::Renderer };
        failed(kind, error.to_string())
    })
}

fn paint_error(error: merman_render::Error) -> Failure {
    let kind = if matches!(error, merman_render::Error::Cancelled(_)) { FailureKind::Cancelled } else { FailureKind::Renderer };
    failed(kind, error.to_string())
}

fn renderer_error(error: RenderError) -> Failure {
    let kind = match &error {
        RenderError::NoDiagram => FailureKind::Source,
        RenderError::Cancelled(_) => FailureKind::Cancelled,
        RenderError::Parse(value) => match value.class() {
            TerminalDiagnosticClass::Parse => FailureKind::Source,
            TerminalDiagnosticClass::Cancelled => FailureKind::Cancelled,
            _ => FailureKind::Renderer,
        },
        _ => FailureKind::Renderer,
    };
    failed(kind, error.to_string())
}

fn presentation_renderer() -> Renderer {
    let config = SourcePresentationConfig::from_value(json!({
        "startOnLoad": false, "securityLevel": "strict", "theme": "default",
        "fontFamily": "sans-serif", "maxTextSize": SOURCE_BYTES, "maxEdges": 500,
        // HTML-like labels are native preparation data only. ResvgSafe lowers
        // prepared math and ordinary labels before the strict pure-SVG admission.
        "htmlLabels": true, "flowchart": {"htmlLabels": true}, "suppressErrorRendering": true,
        "secure": ["securityLevel", "startOnLoad", "maxTextSize", "maxEdges", "htmlLabels", "suppressErrorRendering"]
    }));
    Renderer::new().with_presentation_engine(MermaidEngine::new().with_site_config(config))
}

fn svg_request(environment: Option<SvgEnvironment>) -> SvgRequest {
    SvgRequest {
        environment: environment.unwrap_or_else(|| SvgEnvironment::deterministic().with_compiled_math_renderer())
            .with_reader_node_contrast(),
        pipeline: Some(SvgOutputPolicy {
            preset: SvgPipelinePreset::ResvgSafe,
            ..SvgOutputPolicy::default()
        }.pipeline()),
        ..SvgRequest::default()
    }
}

/// One full presentation parse owns both semantic projection and the actual SVG output.
/// This consumer does not select final Android packaging or enable a browser fallback.
pub fn render(source: &str, control: OperationControl) -> Result<Layout, Failure> {
    render_with_environment(source, control, None)
}

/// Optional host measurement cohort. This rejects every actual heuristic/profile
/// result; it does not by itself certify font paint or emitter coverage.
pub fn render_with_environment(source: &str, control: OperationControl,
    environment: Option<SvgEnvironment>) -> Result<Layout, Failure> {
    render_captured(source,control,environment,None,None,None,None,None)
}

pub fn render_with_captured_fonts(source:&str,control:OperationControl,environment:SvgEnvironment,
    paint:&dyn CapturedPaintVerifier)->Result<Layout,Failure>{
    render_captured(source,control,Some(environment),Some(paint),None,None,None,None)
}
pub type SelectionObserver<'a> = dyn FnMut(&CapturedPaintReceipt, [f64; 6], [f64; 4]) -> Result<(), Failure> + 'a;
pub type ClippedSelectionObserver<'a> = dyn FnMut(&CapturedPaintReceipt, [f64; 6], [f64; 4], Option<[f64; 4]>) -> Result<(), Failure> + 'a;
/// Each part is already bound to the same unique emitted owner, physical instance and clip.
pub struct UsecasePaintOwner<'a> {
    pub text: &'a str,
    pub spans: &'a [std::ops::Range<usize>],
    pub receipts: &'a [CapturedPaintReceipt],
    pub matrix: [f64;6],
    pub view_box: [f64;4],
    pub clip: [f64;4],
    pub direct: bool,
    pub conditional: bool,
}
pub type UsecaseGroupObserver<'a> = dyn FnMut(UsecasePaintOwner<'_>)->Result<(),Failure> + 'a;
enum DirectObserver<'a,'b> { Original(&'a mut SelectionObserver<'b>), Clipped(&'a mut ClippedSelectionObserver<'b>) }

pub fn render_with_selected_captured_fonts(source:&str, control:OperationControl, environment:SvgEnvironment,
    paint:&dyn CapturedPaintVerifier, observer:&mut SelectionObserver<'_>)->Result<Layout,Failure>{
    render_captured(source, control, Some(environment), Some(paint), Some(DirectObserver::Original(observer)), None, None,None)
}

/// Collect conditional candidates before the captured-font host commits and retires
/// the same accepted lines. The app must still qualify the actual raster shadow.
pub fn render_with_viewport_selection(source: &str, control: OperationControl,
    environment: SvgEnvironment, paint: &dyn CapturedPaintVerifier,
    observer: &mut SelectionObserver<'_>, viewport_observer: &mut SelectionObserver<'_>) -> Result<Layout, Failure> {
    render_captured(source, control, Some(environment), Some(paint), Some(DirectObserver::Original(observer)), Some(viewport_observer), None,None)
}

pub fn render_with_clipped_viewport_selection(source: &str, control: OperationControl,
    environment: SvgEnvironment, paint: &dyn CapturedPaintVerifier,
    observer: &mut ClippedSelectionObserver<'_>, viewport_observer: &mut SelectionObserver<'_>,
    inline_math: Option<&std::sync::Mutex<InlineMathReceipts>>) -> Result<Layout, Failure> {
    render_captured(source, control, Some(environment), Some(paint), Some(DirectObserver::Clipped(observer)), Some(viewport_observer), inline_math,None)
}

pub fn render_with_grouped_usecase_selection(source:&str, control:OperationControl, environment:SvgEnvironment,
    paint:&dyn CapturedPaintVerifier, observer:&mut ClippedSelectionObserver<'_>, viewport:&mut SelectionObserver<'_>,
    inline_math:Option<&std::sync::Mutex<InlineMathReceipts>>, groups:&mut UsecaseGroupObserver<'_>) -> Result<Layout,Failure> {
    render_captured(source,control,Some(environment),Some(paint),Some(DirectObserver::Clipped(observer)),Some(viewport),inline_math,Some(groups))
}

/// Request an unapplied plan without changing the captured-font render operation.
pub fn render_with_reader_paper(source: &str, control: OperationControl, environment: SvgEnvironment,
    paint: &dyn CapturedPaintVerifier, reader: Option<&ReaderPaperRequest>) -> Result<Layout, Failure> {
    render_captured_with_reader_paper(source, control, Some(environment), Some(paint), None, None, None, None, reader)
}

/// The same plan contract for selected rendering; observer order and Copy offsets are unchanged.
pub fn render_with_grouped_selection_and_reader_paper(source: &str, control: OperationControl,
    environment: SvgEnvironment, paint: &dyn CapturedPaintVerifier,
    observer: &mut ClippedSelectionObserver<'_>, viewport: &mut SelectionObserver<'_>,
    inline_math: Option<&std::sync::Mutex<InlineMathReceipts>>, groups: &mut UsecaseGroupObserver<'_>,
    reader: Option<&ReaderPaperRequest>) -> Result<Layout, Failure> {
    render_captured_with_reader_paper(source, control, Some(environment), Some(paint),
        Some(DirectObserver::Clipped(observer)), Some(viewport), inline_math, Some(groups), reader)
}

fn render_captured(source:&str,control:OperationControl,environment:Option<SvgEnvironment>,
    paint:Option<&dyn CapturedPaintVerifier>, observer:Option<DirectObserver<'_, '_>>,
    viewport_observer:Option<&mut SelectionObserver<'_>>,
    inline_math:Option<&std::sync::Mutex<InlineMathReceipts>>, group_observer:Option<&mut UsecaseGroupObserver<'_>>)->Result<Layout,Failure>{
    render_captured_with_reader_paper(source,control,environment,paint,observer,viewport_observer,inline_math,group_observer,None)
}

fn render_captured_with_reader_paper(source:&str,control:OperationControl,environment:Option<SvgEnvironment>,
    paint:Option<&dyn CapturedPaintVerifier>, observer:Option<DirectObserver<'_, '_>>,
    mut viewport_observer:Option<&mut SelectionObserver<'_>>,
    inline_math:Option<&std::sync::Mutex<InlineMathReceipts>>, group_observer:Option<&mut UsecaseGroupObserver<'_>>,
    reader:Option<&ReaderPaperRequest>)->Result<Layout,Failure>{
    let require_host_measurement = environment.is_some();
    checkpoint(&control)?;
    if source.len() > SOURCE_BYTES {
        return Err(failed(FailureKind::Renderer, "Diagram source exceeds the 64 KiB reading limit."));
    }
    let artifact = presentation_renderer().prepare_presentation(source, control.clone()).map_err(renderer_error)?
        .ok_or_else(|| failed(FailureKind::Source, "No Mermaid diagram was detected."))?;
    // Only the ordinary, unconfigured sequence renderer has the layer shapes
    // checked below. Directives/front matter may change marker and stroke sizes.
    let plain_sequence = observer.is_some() && artifact.diagram_type() == "sequence"
        && source.trim_start().lines().next().is_some_and(|line| line.trim_end() == "sequenceDiagram")
        && !source.contains("%%{");
    let sequence_source = plain_sequence.then(|| artifact.prepared_source());
    let class_source = (observer.is_some() && matches!(artifact.diagram_type(), "class" | "classDiagram")
        && source.trim_start().lines().next().is_some_and(|line| line.trim_end() == "classDiagram")
        && !source.contains("%%{")).then(|| artifact.prepared_source());
    let er_source = (observer.is_some() && artifact.diagram_type() == "er"
        && source.trim_start().lines().next().is_some_and(|line| line.trim_end() == "erDiagram")
        && !source.contains("%%{")).then(|| artifact.prepared_source());
    let plain_mindmap = source.trim_start().lines().next().is_some_and(|line| line.trim_end() == "mindmap") && !source.contains("%%{");
    let mindmap_source = (viewport_observer.is_some() && artifact.diagram_type() == "mindmap" && (plain_mindmap || environment.is_some() && source.trim_start().starts_with("%%{"))).then(|| artifact.prepared_source());
    let mindmap_model = mindmap_source.as_ref().and_then(|s| s.mindmap_model());
    let state_source = (viewport_observer.is_some()
        && source.trim_start().lines().next().is_some_and(|line| matches!(line.trim_end(), "stateDiagram" | "stateDiagram-v2"))
        && !source.contains("%%{")).then(|| artifact.prepared_source());
    let state_model = state_source.as_ref().and_then(|source| source.state_model());
    let kanban_source = (observer.is_some() && artifact.diagram_type() == "kanban"
        && source.trim_start().lines().next().is_some_and(|line| line.trim_end() == "kanban")
        && !source.contains("%%{")).then(|| artifact.prepared_source());
    let kanban_model = kanban_source.as_ref().and_then(|source| source.kanban_model());
    let flow_axis = if viewport_observer.is_some() && matches!(artifact.diagram_type(), "flowchart" | "flowchart-v2")
        && !source.contains("%%{") {
        match source.trim_start().lines().next().map(str::trim_end) {
            Some("flowchart LR") => Some(0),
            Some("flowchart TB" | "flowchart TD") => Some(1),
            _ => None,
        }
    } else { None };
    let treemap_counts = if paint.is_some() && artifact.diagram_type() == "treemap"
        && matches!(source.trim_start().lines().next().map(str::trim_end), Some("treemap" | "treemap-beta"))
        && !source.contains("%%{") {
        treemap_appearance::stock_counts(&artifact.prepared_source(), &control)?
    } else { None };
    let is_timeline = artifact.diagram_type() == "timeline";
    let usecase_source = (matches!(&observer, Some(DirectObserver::Clipped(_))) && artifact.diagram_type() == "usecase")
        .then(|| artifact.prepared_source());
    let usecase_model = usecase_source.as_ref().and_then(|source| source.usecase_model());
    let gantt_source = (matches!(&observer, Some(DirectObserver::Clipped(_))) && artifact.diagram_type() == "gantt"
        && source.trim_start().lines().next().is_some_and(|line| line.trim_end() == "gantt")
        && !source.contains("%%{")).then(|| artifact.prepared_source());
    let gantt_model = gantt_source.as_ref().and_then(|source| source.gantt_model());
    let flow_source = matches!(artifact.diagram_type(), "flowchart" | "flowchart-v2" | "flowchart-elk")
        .then(|| artifact.prepared_source());
    checkpoint(&control)?;
    let configured_mindmap = (!plain_mindmap && mindmap_model.is_some_and(|m| (1..=16).contains(&m.nodes.len())))
        .then(|| Arc::new(merman_render::model::mindmap_witness::MindmapSelectionWitness::default()));
    let environment = environment.map(|env| match &configured_mindmap {
        Some(target) => env.with_mindmap_selection(Arc::clone(target)), None => env,
    });
    let pie_target = (matches!(&observer, Some(DirectObserver::Clipped(_))) && artifact.diagram_type() == "pie" && environment.is_some()
        && !source.contains("%%{"))
        .then(|| Arc::new(std::sync::OnceLock::new()));
    let environment = environment.map(|env| match &pie_target {
        Some(target) => env.with_pie_selection(Arc::clone(target)), None => env,
    });
    if group_observer.is_some() && usecase_model.is_some_and(|m|m.nodes.len().saturating_add(m.notes.len())<=MAX_USECASE_PAINT_FRAMES)
        && let Some(host)=paint { host.collect_usecase_wrap_sources(); }
    let configured_flow_request = require_host_measurement && viewport_observer.is_some() && source.trim_start().starts_with("%%{")
        && matches!(artifact.diagram_type(), "flowchart" | "flowchart-v2");
    let output = artifact.render_svg_for_reader(svg_request(environment)).map_err(renderer_error)?;
    checkpoint(&control)?;
    if require_host_measurement && output.measurement.entries().iter().any(|entry| {
        let provenance = entry.provenance();
        provenance.source != merman::svg::TextMeasurementSource::Host || provenance.fallback_reason.is_some()
    }) {
        return Err(failed(FailureKind::Renderer, "Captured-font measurement could not satisfy this diagram operation."));
    }
    let sealed_math = inline_math.is_some() && output.verified_prepared_math;
    let svg = output.svg;
    if exceeds_utf16_limit(&svg, SVG_UTF16_UNITS) {
        return Err(failed(FailureKind::Renderer, "The diagram renderer returned an oversized image."));
    }
    let svg = normalize_android_svg(svg)?;
    if exceeds_utf16_limit(&svg, SVG_UTF16_UNITS) {
        return Err(failed(FailureKind::Renderer, "The diagram renderer returned an oversized image."));
    }
    let doc = merman_render::svg::CapturedPaintDocument::parse(&svg).map_err(|_| failed(FailureKind::Renderer, "The diagram renderer returned invalid SVG."))?;
    if require_host_measurement && doc.descendants().any(|node| {
        node.is_element() && matches!(node.tag_name().name(), "text" | "tspan")
            && node.descendants().any(|part| part.is_text() && part.text().is_some_and(|text| !text.is_empty()))
    }) {
        return Err(failed(FailureKind::Renderer, "Captured-font paint is not implemented for this SVG text emitter."));
    }
    if require_host_measurement && doc.descendants().any(|node|node.attribute("data-merman-fallback-css-residual").is_some()) {
        return Err(failed(FailureKind::Renderer,"Captured-font paint cannot accept unresolved source CSS."));
    }
    let (width, height, raster_fonts_unused) = validate_svg(&doc)?;
    let receipts=match paint{Some(owner)=>owner.emitted_paint()?,None=>Vec::new()};
    let is_sequence = plain_sequence && receipts.len() < MAX_SEQUENCE_SELECTION_LAYERS;
    let mut timeline_selection = None;
    let mut sequence_reading_order = None;
    let mut sequence_label_inventory = None;
    let mut class_viewport_selection = None;
    let mut usecase_viewport_selection = None;
    let mut er_viewport_selection = None;
    let mut state_viewport_selection = None;
    let mut mindmap_inventory = None;
    let is_mindmap = raster_fonts_unused && (1..=kanban_selection::MAX_LABELS).contains(&receipts.len()) && mindmap_model.is_some_and(|m| m.nodes.len() == receipts.len());
    let pie = pie_target.as_ref().and_then(|target| target.get()).filter(|_| raster_fonts_unused);
    let mut pie_inventory = None;
    let mut gantt_inventory = None;
    let mut pie_clips = Vec::new();
    let mut kanban_inventory = None;
    let configured_model = flow_source.as_ref().filter(|prepared| configured_flow_request && raster_fonts_unused && (2..=8).contains(&receipts.len())
        && !prepared.metadata().effective_config.config_path_overrides_typed_default("themeCSS"))
        .and_then(|prepared| prepared.flowchart_model()).filter(|model| model.nodes.len() == receipts.len()
            && matches!(model.direction.as_deref(), Some("LR" | "TB" | "TD"))
            && model.tooltips.is_empty() && model.dropped_subgraph_members.is_empty()
            && model.edge_defaults.as_ref().is_none_or(|d| d.style.is_empty() && d.interpolate.is_none())
            && model.nodes.iter().all(|n| n.link.is_none() && n.link_target.is_none() && !n.have_callback));
    let configured_observer = configured_model.and_then(|_| viewport_observer.take());
    let mut configured_flow = None;
    let mut flow_viewport_inventory = None;
    let mut inline_math_flow = None;
    let is_class = class_source.is_some() && receipts.len() <= MAX_CLASS_SELECTION_ROWS;
    let is_er = raster_fonts_unused && er_source.is_some() && receipts.len() <= MAX_CLASS_SELECTION_ROWS;
    let is_state = raster_fonts_unused && state_model.is_some() && (1..=state_selection::MAX_LABELS).contains(&receipts.len());
    let is_kanban = raster_fonts_unused && kanban_model.is_some() && (1..=kanban_selection::MAX_LABELS).contains(&receipts.len());
    let is_gantt = raster_fonts_unused && gantt_model.is_some() && (1..=gantt_selection::MAX_LABELS).contains(&receipts.len());
    let is_usecase = raster_fonts_unused && usecase_model.is_some_and(|model| model.nodes.len().saturating_add(model.notes.len()) <= MAX_CLASS_SELECTION_ROWS)
        && (1..=MAX_CLASS_SELECTION_ROWS).contains(&receipts.len());
    let mut treemap_matches=HashMap::new();
    let painted_labels=if let Some(mut observer)=observer.filter(|_| pie.is_some() || flow_source.is_some() || is_timeline || is_sequence || is_class || is_er || is_state || is_kanban || is_mindmap || is_gantt || is_usecase) {
        let timeline = is_timeline;
        let mut occurrences=HashMap::new();
        let request = if configured_observer.is_some() { PaintLabels::ConfiguredFlow }
            else if flow_source.is_some() || is_gantt { PaintLabels::Semantic } else { PaintLabels::ValidateOnly };
        let (labels, no_direct_frames) = inspect_paint_occurrences(&doc, &receipts, &control, request, Some(&mut occurrences))?;
        let single_rows = if timeline {
            retain_contained_timeline_rows(&doc, &receipts, &mut occurrences, &control)?
        } else {
            true
        };
        let session = paint_session(&control)?;
        let fields:Vec<f64>=doc.root_element().attribute("viewBox").unwrap_or("")
            .split(|c:char|c.is_ascii_whitespace()||c==',').filter(|s|!s.is_empty())
            .filter_map(|s|s.parse().ok()).collect();
        if let Ok(view_box)=<[f64;4]>::try_from(fields.as_slice()) {
            let mut usecase_shells = Vec::new();
            let frames = if is_usecase {
                let notes = viewport_observer.is_some() && usecase_model.is_some_and(|model|!model.notes.is_empty());
                doc.usecase_frames(&session,&mut usecase_shells,notes)
            } else if no_direct_frames || pie.is_some() || is_mindmap || (timeline || is_sequence || is_class || is_er || is_state || is_kanban) && occurrences.is_empty() {
                Ok(Vec::new())
            } else if is_class || is_er || is_state || is_kanban {
                doc.clipped_frames(&session)
            } else {
                doc.frames(&session)
            };
            checkpoint(&control)?;
            match frames {
                Ok(mut frames) => {
                    if is_usecase {
                        if let (Some(model), DirectObserver::Clipped(observe)) = (usecase_model, &mut observer) {
                            let sources=if group_observer.is_some() { paint.map(|host|host.take_wrap_sources()).unwrap_or_default() } else {Vec::new()};
                            usecase_viewport_selection = usecase_selection::observe_with_groups(&doc, model, &frames, &usecase_shells, &receipts,
                                &occurrences, view_box, &control, *observe, viewport_observer, &sources, group_observer)?;
                        }
                        frames.clear(); // Only the explicitly clipped callbacks above are published.
                    } else if let Some(pie) = pie {
                        if let Some((order, gap, clips, certified)) = pie_selection::inventory(source, &doc, pie, &receipts, &occurrences, view_box) {
                            pie_inventory = Some((order, gap));
                            pie_clips = clips;
                            frames = certified;
                        }
                    } else if is_gantt {
                        if let Some(model) = gantt_model
                            && let Some((order,gap,certified)) = gantt_selection::inventory(&doc,model,&receipts,&frames,&occurrences,&labels,view_box,&control)? {
                            gantt_inventory = Some((order,gap));
                            frames = certified;
                        } else { frames.clear(); }
                    } else if is_class {
                        if let Some(model) = class_source.as_ref().and_then(|source| source.class_model()) {
                            let viewport = retain_class_occurrences(&doc, model, &receipts, &mut frames,
                                &occurrences, view_box, raster_fonts_unused && viewport_observer.is_some(), &control)?;
                            if let Some((proof, candidates)) = viewport
                                && let Some(observe) = viewport_observer
                            {
                                for frame in candidates {
                                    checkpoint(&control)?;
                                    let index = occurrences[&frame.group_offset];
                                    observe(&receipts[index], frame.matrix, view_box)?;
                                }
                                class_viewport_selection = Some(proof);
                            }
                        } else { frames.clear(); }
                    } else if is_er {
                        if let Some(model) = er_source.as_ref().and_then(|source| source.er_model()) {
                            let viewport = er_selection::retain_er_occurrences(&doc, model, &receipts,
                                &mut frames, &occurrences, view_box, viewport_observer.is_some(), &control)?;
                            if let Some((proof, candidates)) = viewport
                                && let Some(observe) = viewport_observer
                            {
                                for frame in candidates {
                                    checkpoint(&control)?;
                                    let index = occurrences[&frame.group_offset];
                                    observe(&receipts[index], frame.matrix, view_box)?;
                                }
                                er_viewport_selection = Some(proof);
                            }
                        } else { frames.clear(); }
                    } else if is_mindmap {
                        if let (Some(model), Some(observe)) = (mindmap_model, viewport_observer)
                            && let Some((proof, candidates)) = mindmap_frame_index::inventory(&doc, model, configured_mindmap.as_deref(), &receipts, &occurrences, view_box, &control)? {
                            for frame in candidates {
                                checkpoint(&control)?;
                                observe(&receipts[occurrences[&frame.group_offset]], frame.matrix, view_box)?;
                            }
                            mindmap_inventory = Some(proof);
                        }
                    } else if is_state {
                        let candidates = std::mem::take(&mut frames);
                        if let Some(model) = state_model
                            && let Some(observe) = viewport_observer
                            && let Some(proof) = state_selection::complete_state_inventory(
                                &doc, model, &receipts, &candidates, &occurrences, view_box, &control)? {
                            for frame in candidates {
                                checkpoint(&control)?;
                                let index = occurrences[&frame.group_offset];
                                observe(&receipts[index], frame.matrix, view_box)?;
                            }
                            state_viewport_selection = Some(proof);
                        }
                    } else if is_kanban {
                        if let Some(model) = kanban_model {
                            kanban_inventory = kanban_selection::complete_kanban_inventory(
                                &doc, model, &receipts, &frames, &occurrences, view_box, &control)?;
                        }
                        if kanban_inventory.is_none() { frames.clear(); }
                    }
                    if is_sequence {
                        let mut order = HashMap::new();
                        if let Some(model) = sequence_source.as_ref().and_then(|s| s.sequence_model())
                            .filter(|model| model.actor_order.len() <= MAX_SEQUENCE_SELECTION_LAYERS) {
                            let lanes: HashMap<_,_> = model.actor_order.iter().enumerate().map(|(i,id)| (id.as_str(),i)).collect();
                            if lanes.len() == model.actor_order.len() {
                                let [x,y,w,h] = view_box;
                                let inventory = if raster_fonts_unused && (x+w).is_finite() && (y+h).is_finite() {
                                    plain_sequence_owner_count(model).map(|owners| SequenceInventory { owners, view_box })
                                } else { None };
                                sequence_label_inventory = retain_plain_sequence_labels(&doc, &receipts, &frames,
                                    &mut occurrences, &mut order, inventory,
                                    |id| Some((*lanes.get(id)?, model.actors.get(id)?.description.as_str())),
                                    |id, from, to| {
                                        let i = id.parse::<usize>().ok()?;
                                        let msg = model.messages.get(i)?;
                                        (msg.id == id && msg.from.as_deref() == Some(from) && msg.to.as_deref() == Some(to)
                                            && msg.signal_semantics().is_some()).then(|| (i, msg.message_text()))
                                    }, &control)?;
                            } else { occurrences.clear(); }
                        } else { occurrences.clear(); }
                        // Retain the actual paint traversal until the final hit geometry can prove each inversion.
                        frames.retain(|frame| occurrences.contains_key(&frame.group_offset));
                        if frames.len() == order.len() && !frames.is_empty() {
                            let mut indices: Vec<_> = (0..frames.len()).collect();
                            indices.sort_unstable_by_key(|&i| order[&frames[i].group_offset]);
                            sequence_reading_order = Some(indices);
                        } else if !frames.is_empty() {
                            sequence_reading_order = Some(Vec::new());
                        }
                    }
                    if raster_fonts_unused && let Some(axis) = flow_axis
                        && let Some(model) = flow_source.as_ref().and_then(|source| source.flowchart_model()) {
                        flow_viewport_inventory = flow_selection::complete_flow_inventory(
                            &doc, model, &receipts, &frames, &occurrences, view_box, axis, &control)?;
                    }
                    if sealed_math && raster_fonts_unused
                        && let Some(source) = flow_source.as_ref().filter(|source| {
                            let config = &source.metadata().effective_config;
                            config.get_str("theme").is_none_or(|theme| theme == "default")
                                && config.palette_paint_authority() == merman::model::presentation::PalettePaintAuthority::PropertyInputs
                                && !config.has_theme_variable_overrides_except_site_font()
                                && config.explicit_config_paths().all(|path| {
                                    // Initialization can mirror its stock theme into the family namespace.
                                    path == "flowchart.theme" && config.get_str(path) == Some("default")
                                        || matches!(path,
                                            "flowchart.htmlLabels" | "fontFamily" | "htmlLabels" | "maxEdges" | "maxTextSize"
                                            | "secure" | "securityLevel" | "startOnLoad" | "suppressErrorRendering" | "theme"
                                            | "themeVariables.fontFamily")
                                })
                                && !config.config_path_overrides_typed_default("themeCSS")
                        })
                        && let Some(model) = source.flowchart_model()
                        && let Some(prepared) = inline_math.and_then(|receipts| receipts.lock().ok()) {
                        inline_math_flow = flow_inline_math::inventory(&doc,model,&receipts,&frames,&occurrences,&prepared,view_box,&control)?;
                    }
                    for (position,frame) in frames.into_iter().enumerate() {
                        checkpoint(&control)?;
                        if let Some(index) = occurrences.remove(&frame.group_offset) {
                            match &mut observer {
                                DirectObserver::Original(f) => f(&receipts[index], frame.matrix, view_box)?,
                                DirectObserver::Clipped(f) => f(&receipts[index], frame.matrix, view_box, pie_clips.get(position).copied())?,
                            }
                        }
                    }
                    if timeline {
                        timeline_selection = Some(if single_rows && occurrences.is_empty() {
                            TimelineSelection::Complete
                        } else {
                            TimelineSelection::MissingPaint
                        });
                    }
                }
                Err(error) if timeline => {
                    timeline_selection = Some(match error {
                        merman_render::Error::ResourceLimitExceeded(_) => TimelineSelection::ResourceLimit,
                        _ => TimelineSelection::FrameFailure,
                    });
                }
                Err(_) => {}
            }
            // Only the original cascade can certify that every referenced group lacks a direct
            // frame. The separate scene proof still has to establish each painted instance.
            if no_direct_frames && occurrences.len() == receipts.len()
                && let (Some(model), Some(observe)) = (configured_model, configured_observer) {
                let paints = match doc.configured_flow_paint(&session) {
                    Ok(paints) => paints,
                    Err(error @ merman_render::Error::Cancelled(_)) => return Err(paint_error(error)),
                    Err(_) => None,
                };
                checkpoint(&control)?;
                if let Some(paints) = paints
                    && let Some(proof) = flow_selection::configured_inventory(&doc, model, &receipts, &paints, &occurrences, view_box, &control)? {
                    for item in &paints {
                        checkpoint(&control)?;
                        observe(&receipts[occurrences[&item.frame.group_offset]], item.frame.matrix, view_box)?;
                    }
                    configured_flow = Some(proof);
                }
            }
        }
        labels
    } else if flow_source.is_some() {
        validate_captured_paint(&doc,&receipts,&control)?
    } else {
        validate_paint_occurrences(&doc,&receipts,&control,false,treemap_counts.map(|_| &mut treemap_matches))?
    };
    let stock_treemap_leaf_strokes = if let Some(counts) = treemap_counts.filter(|_| raster_fonts_unused) {
        treemap_appearance::qualifies(&doc, (width, height), counts, &receipts, &treemap_matches, &control)?
    } else { false };
    let semantic_graph = match flow_source.as_ref().map(|source| source.flowchart_model()) {
        None => unavailable("unsupported_diagram"),
        Some(None) => unavailable("invalid_graph"),
        Some(Some(model)) => project_flowchart_with_paint(model, &doc, &control, painted_labels)?,
    };
    let reader_paint = reader.map(|request| reader_paint::plan(*request, source,
        if require_host_measurement && paint.is_some() { flow_source.as_ref() } else { None },
        &svg, &doc, &receipts, &control)).transpose()?;
    checkpoint(&control)?;
    drop(doc);
    if let Some(owner)=paint{
        owner.accept_paint(&receipts.iter().map(|receipt|receipt.paint.binding_id.clone()).collect::<Vec<_>>())?;
    }
    Ok(Layout { svg, stock_treemap_leaf_strokes, reader_paint, width, height, semantic_graph, timeline_selection, sequence_reading_order,
        sequence_label_inventory, usecase_viewport_selection, class_viewport_selection, er_viewport_selection, flow_viewport_inventory, configured_flow,
        state_viewport_selection, pie_inventory, gantt_inventory, kanban_inventory, mindmap_inventory, inline_math_flow, raster_fonts_unused })
}

// The ordinary class emitter places translated node shells and dividers around
// captured labels. A foreground operation of unknown extent blocks earlier rows.
fn retain_class_occurrences(
    doc: &Document<'_>,
    model: &merman::model::families::class::ClassDiagram,
    receipts: &[CapturedPaintReceipt],
    frames: &mut Vec<merman_render::svg::CapturedPaintFrame>,
    occurrences: &HashMap<usize, usize>,
    view_box: [f64; 4],
    offer_viewport: bool,
    control: &OperationControl,
) -> Result<Option<(ViewportLabelSelection, Vec<merman_render::svg::CapturedPaintFrame>)>, Failure> {
    let input = std::mem::take(frames);
    let Some(coordinates) = ProjectedCoordinates::new(view_box) else { return Ok(None) };
    if input.is_empty() || input.len() > MAX_CLASS_SELECTION_ROWS || model.classes().len() > MAX_CLASS_SELECTION_ROWS {
        return Ok(None);
    }
    let css = [
        0xe6, 0x67, 0xcf, 0x75, 0x07, 0xa5, 0x24, 0x6b, 0x57, 0x14, 0x32, 0x33, 0x00, 0x27, 0x32, 0x51,
        0x29, 0xde, 0x8e, 0xb6, 0xa1, 0xf0, 0x21, 0xd6, 0xd1, 0x1b, 0xdf, 0xec, 0xa9, 0x37, 0xd4, 0x4b,
    ];
    let Some(nodes) = projected_label_nodes(doc, "classDiagram", 5069, css) else { return Ok(None) };
    let offer_viewport = offer_viewport && input.len() == occurrences.len() && input.len() == receipts.len();
    let Some(index) = ProjectedFrameIndex::new(doc, &input, control)? else { return Ok(None) };
    let finite_tuple = |value: &str| coordinates.translation(value);
    let mut layers = Vec::new();
    for owner in nodes.children().filter(Node::is_element) {
        checkpoint(control)?;
        if layers.len() >= MAX_CLASS_SELECTION_LAYERS {
            return Ok(None);
        }
        if !owner.has_tag_name("g")
            || owner.attribute("class") != Some("node default")
            || owner.attribute("data-look") != Some("neo")
            || owner.attribute("id").is_none()
            || owner
                .attributes()
                .any(|a| !matches!(a.name(), "class" | "id" | "data-look" | "transform"))
        {
            layers.push(LabelPaintLayer::UNKNOWN);
            continue;
        }
        let Some([dx, dy]) = owner.attribute("transform").and_then(finite_tuple) else {
            layers.push(LabelPaintLayer::UNKNOWN);
            continue;
        };
        for group in owner.children().filter(Node::is_element) {
            checkpoint(control)?;
            if layers.len() >= MAX_CLASS_SELECTION_LAYERS {
                return Ok(None);
            }
            match group.attribute("class") {
                Some("basic label-container outer-path") => layers.push(
                    offer_viewport.then(|| class_shell_layer(group, owner, [dx, dy], coordinates)).flatten()
                        .unwrap_or(LabelPaintLayer::UNKNOWN)),
                Some("divider neo-line")
                    if group.has_tag_name("g") && group.attributes().len() == 1 =>
                {
                    for path in group.children().filter(Node::is_element) {
                        if layers.len() >= MAX_CLASS_SELECTION_LAYERS {
                            return Ok(None);
                        }
                        let bounds = (|| {
                            let b = class_path_bounds(path, "none", "#9370DB", "1.3", Some("0 0"), coordinates)?;
                            // The pinned CSS fixes the Neo divider to a 1px unfiltered stroke.
                            // Only horizontal centerlines qualify, so cap/join extension is bounded.
                            (b[1] == b[3]).then_some([
                                b[0] + dx - 2.,
                                b[1] + dy - 2.,
                                b[2] + dx + 2.,
                                b[3] + dy + 2.,
                            ])
                        })();
                        layers.push(LabelPaintLayer { bounds, ..LabelPaintLayer::UNKNOWN });
                    }
                }
                Some(
                    "label-group text"
                    | "members-group text"
                    | "methods-group text"
                    | "annotation-group text",
                ) if group.has_tag_name("g")
                    && group.attributes().len() == 2
                    && group
                        .attribute("transform")
                        .and_then(finite_tuple)
                        .is_some() =>
                {
                    for label in group.children().filter(Node::is_element) {
                        let mut chain = label.children().filter(Node::is_element);
                        let row=chain.next().and_then(|wrapper| {
                            if !label.has_tag_name("g") || label.attribute("class")!=Some("label") || chain.next().is_some()
                                || label.attributes().any(|a|!matches!(a.name(),"class"|"transform"|"style"))
                                || label.attribute("style").is_some_and(|v|v!="font-weight:bolder")
                                || label.attribute("transform").is_some_and(|v| finite_tuple(v).is_none()) {return None;}
                            let instance = projected_label_instance(wrapper)?;
                            let frame = index.by_offset.get(&instance.range().start)?;
                            let receipt = receipts.get(*occurrences.get(&frame.group_offset)?)?;
                            let painted = *index.defs.get(&frame.group_offset)?;
                            let mut layer = projected_label_layer(instance, frame, receipt, painted,
                                view_box, coordinates, ProjectedLabel::Node)?;
                            if !class_occurrence_matches(model, nodes, instance, &receipt.paint.logical_text) {
                                layer.row = None;
                            }
                            Some(layer)
                        });
                        layers.push(row.unwrap_or(LabelPaintLayer::UNKNOWN));
                        if layers.len() >= MAX_CLASS_SELECTION_LAYERS {
                            return Ok(None);
                        }
                    }
                }
                _ => layers.push(LabelPaintLayer::UNKNOWN),
            }
        }
    }
    let mut accepted = HashSet::new();
    let mut later = Vec::new();
    for layer in layers.iter().rev() {
        checkpoint(control)?;
        if let Some((offset, bounds)) = layer.row
            && class_row_unobscured(bounds, &later)
        {
            accepted.insert(offset);
        }
        later.push(layer.bounds.filter(|_| layer.shadow_owner.is_none()));
    }
    frames.extend(input.iter().copied().filter(|frame| accepted.contains(&frame.occurrence_offset)));
    if !offer_viewport || accepted.is_empty() || accepted.len() == input.len() {
        return Ok(None);
    }
    let proof = label_viewport_proof(&layers, input.len(), view_box, control)?;
    Ok(proof.map(|proof| (proof, input)))
}

// Painter order in final root user space. A qualified shell has finite vector
// paint bounds plus its separately qualified, potentially wider raster shadow.
pub const MAX_USECASE_PAINT_FRAMES: usize = 128;
const MAX_CLASS_SELECTION_ROWS: usize = MAX_USECASE_PAINT_FRAMES;
const MAX_CLASS_SELECTION_LAYERS: usize = 512;
const MAX_CLASS_SHADOW_CHECKS: usize = 32;

#[derive(Clone, Copy)]
struct LabelPaintLayer<'a> {
    bounds: Option<[f64; 4]>,
    shadow_owner: Option<&'a str>,
    row: Option<(usize, [f64; 4])>,
}

impl LabelPaintLayer<'_> {
    const UNKNOWN: Self = Self { bounds: None, shadow_owner: None, row: None };
}

type CapturedFrame = merman_render::svg::CapturedPaintFrame;

fn projected_label_root<'doc, 'xml>(doc: &'doc Document<'xml>, root_class: Option<&str>,
    css_len: usize, digest: [u8; 32]) -> Option<Node<'doc, 'xml>> {
    use sha2::{Digest, Sha256};
    let (root, css) = projected_styled_root(doc, root_class)?;
    (css.len() == css_len && <[u8; 32]>::from(Sha256::digest(css.as_bytes())) == digest).then_some(root)
}

fn projected_styled_root<'doc, 'xml>(doc: &'doc Document<'xml>, root_class: Option<&str>)
    -> Option<(Node<'doc,'xml>, &'doc str)> {
    projected_styled_root_with_id(doc, root_class, "merman")
}

fn projected_styled_root_with_id<'doc, 'xml>(doc: &'doc Document<'xml>, root_class: Option<&str>, id: &str)
    -> Option<(Node<'doc,'xml>, &'doc str)> {
    let root = doc.root_element();
    let mut styles = doc.descendants().filter(|n| n.has_tag_name("style"));
    let style = styles.next()?;
    let css = style.first_child().filter(Node::is_text)?.text()?;
    if style.parent_element() != Some(root) || style.attributes().len() != 0 || style.children().count() != 1
        || styles.next().is_some() {
        return None;
    }
    if root.attributes().any(|a| a.namespace().is_some() || !matches!(a.name(), "id" | "width" | "height" | "class" | "viewBox" | "role" | "aria-roledescription" | "style"))
        || root.attribute("style").is_some_and(|s| !s.strip_prefix("max-width:").and_then(|v| v.strip_suffix("px"))
            .and_then(|v| v.parse::<f64>().ok()).is_some_and(|n| n.is_finite() && n > 0.))
        || root.attribute("id") != Some(id) || root.attribute("class") != root_class {
        return None;
    }
    Some((root,css))
}

fn projected_label_nodes<'doc, 'xml>(doc: &'doc Document<'xml>, root_class: &str,
    css_len: usize, digest: [u8; 32]) -> Option<Node<'doc, 'xml>> {
    let root = projected_label_root(doc, Some(root_class), css_len, digest)?;
    projected_nodes_from_root(doc, root)
}

fn projected_nodes_from_root<'doc,'xml>(doc: &'doc Document<'xml>, root: Node<'doc,'xml>) -> Option<Node<'doc,'xml>> {
    let mut groups = doc.descendants().filter(|node| node.attribute("class") == Some("nodes"));
    let nodes = groups.next()?;
    if groups.next().is_some() { return None; }
    let layer_root = nodes.parent_element()?;
    let container = layer_root.parent_element()?;
    // Later definitions are inert. Any other later overlay has unproved extent.
    if nodes.attributes().len() != 1 || layer_root.attribute("class") != Some("root") || layer_root.attributes().len() != 1
        || container.attributes().len() != 0 || container.parent_element() != Some(root)
        || [nodes, layer_root, container].iter().any(|node| !node.has_tag_name("g") || node.next_siblings().skip(1)
            .any(|n| n.is_element() && !(n.has_tag_name("defs") && n.attributes().len() == 0))) {
        return None;
    }
    Some(nodes)
}

struct ProjectedFrameIndex<'frames, 'doc, 'xml> {
    by_offset: HashMap<usize, &'frames CapturedFrame>,
    defs: HashMap<usize, Node<'doc, 'xml>>,
}

impl<'frames, 'doc, 'xml> ProjectedFrameIndex<'frames, 'doc, 'xml> {
    fn new(doc: &'doc Document<'xml>, frames: &'frames [CapturedFrame], control: &OperationControl)
        -> Result<Option<Self>, Failure> {
        let mut by_offset = HashMap::new();
        let mut group_offsets = HashSet::new();
        for frame in frames {
            if by_offset.insert(frame.occurrence_offset, frame).is_some() || !group_offsets.insert(frame.group_offset) {
                return Ok(None);
            }
        }
        let mut defs = HashMap::new();
        let mut ids = HashSet::new();
        for node in doc.descendants().filter(Node::is_element) {
            checkpoint(control)?;
            if let Some(id) = node.attribute("id") && !ids.insert(id) { return Ok(None); }
            if node.has_attribute("data-merman-prepared-paint") { defs.insert(node.range().start, node); }
        }
        Ok(Some(Self { by_offset, defs }))
    }
}

#[derive(Clone, Copy)]
enum ProjectedLabel { Node, ErRelationship, FlowNode, ConfiguredFlowNode, StateTransition, UsecaseNode }

fn projected_label_layer<'doc>(instance: Node<'doc, '_>, frame: &CapturedFrame,
    receipt: &CapturedPaintReceipt, painted: Node<'doc, '_>, [x, y, vw, vh]: [f64; 4],
    coordinates: ProjectedCoordinates, kind: ProjectedLabel) -> Option<LabelPaintLayer<'doc>> {
    projected_label_layer_with_siblings(instance,frame,receipt,painted,[x,y,vw,vh],coordinates,kind,&[])
}

fn projected_label_layer_with_siblings<'doc>(instance:Node<'doc,'_>,frame:&CapturedFrame,receipt:&CapturedPaintReceipt,
    painted:Node<'doc,'_>,[x,y,vw,vh]:[f64;4],coordinates:ProjectedCoordinates,kind:ProjectedLabel, siblings:&[usize]) -> Option<LabelPaintLayer<'doc>> {
    let viewport = painted.parent_element()?;
    let def = viewport.parent_element()?;
    let prefix = match kind { ProjectedLabel::FlowNode | ProjectedLabel::ConfiguredFlowNode => "overflow:visible;", _ => "overflow:hidden;" };
    let resets = "opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none;font-family:";
    let typography = viewport.attribute("style")?.strip_prefix(prefix)?.strip_prefix(resets)?;
    let typography_ok = match kind {
        ProjectedLabel::UsecaseNode | ProjectedLabel::ConfiguredFlowNode => typography.split_once(";font-size:").is_some_and(|(family, size)| {
            !family.is_empty() && !family.contains(';') && size.strip_suffix("px").and_then(|s| s.parse::<f64>().ok()).is_some_and(|n| n.is_finite() && n > 0.)
        }),
        ProjectedLabel::ErRelationship => typography == "sans-serif;font-size:14px",
        _ => typography == "sans-serif;font-size:16px",
    };
    if !viewport.has_tag_name("svg") || !def.has_tag_name("g")
        || instance.attribute("href")?.strip_prefix('#') != def.attribute("id")
        || (siblings.is_empty() && painted.next_sibling_element().is_some()) || def.attributes().len() != 1
        || def.children().filter(Node::is_element).count() != 1
        || def.parent_element()?.parent_element() != Some(instance.document().root_element())
        || viewport.attributes().any(|a| a.namespace().is_some() || !matches!(a.name(), "x" | "y" | "width" | "height" | "viewBox" | "preserveAspectRatio" | "style"))
        || viewport.attribute("x") != Some("0") || viewport.attribute("y") != Some("0")
        || viewport.attribute("preserveAspectRatio") != Some("none")
        || !typography_ok {
        return None;
    }
    let mut caption_backdrop = false;
    for child in viewport.children().filter(|n| n.is_element() && *n != painted) {
        // Every admitted sibling is individually matched to its bound paint and the same ordered batch by the Usecase caller.
        if siblings.binary_search(&child.range().start).is_ok() {continue;}
        if !child.has_tag_name("rect") || child.children().any(|n| n.is_element())
            || child.attributes().any(|a| a.namespace().is_some() || !matches!(a.name(), "x" | "y" | "width" | "height" | "style" | "fill")) {
            return None;
        }
        if child.attribute("style") == Some("fill:none;stroke:none;opacity:0;display:inline;transform:none") { continue; }
        // Generated edge caption boxes paint before glyphs and stay inside this exact clip.
        if !matches!(kind, ProjectedLabel::ErRelationship | ProjectedLabel::StateTransition)
            || child.attribute("fill") != Some("rgba(232,232,232, 0.8)")
            || child.attribute("style") != Some("fill:rgba(232,232,232, 0.8);fill-opacity:1;stroke:none;opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none")
            || ["x", "y", "width", "height"].into_iter().any(|n| child.attribute(n) != viewport.attribute(n)) {
            return None;
        }
        caption_backdrop = true;
    }
    if matches!(kind, ProjectedLabel::StateTransition) && !caption_backdrop { return None; }
    let w = viewport.attribute("width")?.parse::<f64>().ok()?;
    let h = viewport.attribute("height")?.parse::<f64>().ok()?;
    let v: Vec<f64> = viewport.attribute("viewBox")?.split_whitespace().map(str::parse).collect::<Result<_, _>>().ok()?;
    if v.as_slice() != [0., 0., w, h] || !(w > 0. && h > 0. && coordinates.contains(w, h)) { return None; }
    let [a, b, c, d, e, f] = frame.matrix;
    if a != 1. || d != 1. || b != 0. || c != 0. || !coordinates.contains(e, f)
        || !coordinates.contains(receipt.left, receipt.baseline)
        || receipt.paint.glyphs.iter().any(|glyph| !(1e-7 ..= 16.).contains(&glyph.scale) || !coordinates.contains(glyph.x, glyph.y))
        || !receipt.paint.every_positioned_point(|px, py| coordinates.contains(px, py)) { return None; }
    let left = receipt.left + receipt.paint.ink_left;
    let right = receipt.left + receipt.paint.ink_right;
    let top = receipt.baseline + receipt.paint.ink_top;
    let bottom = receipt.baseline + receipt.paint.ink_bottom;
    let [sx, sy] = [vw / 16_384., vh / 16_384.];
    let row = (left >= sx && top >= sy && right <= w-sx && bottom <= h-sy
        && left+e >= x+sx && top+f >= y+sy && right+e <= x+vw-sx && bottom+f <= y+vh-sy)
        .then_some((instance.range().start, [left+e, top+f, right+e, bottom+f]));
    Some(LabelPaintLayer { row, bounds: Some([e, f, e+w, f+h]), shadow_owner: None })
}

// These generated projection values are neutral in AndroidSVG. A merely
// positive opacity (or a reset that only wins with !important) is insufficient.
fn projected_label_instance<'doc, 'xml>(wrapper: Node<'doc, 'xml>) -> Option<Node<'doc, 'xml>> {
    if !wrapper.has_tag_name("g") || wrapper.attributes().len() != 4
        || wrapper.attribute("class") != Some("merman-foreignobject-fallback")
        || wrapper.attribute("data-merman-foreignobject") != Some("fallback")
        || !wrapper.has_attribute("data-merman-source-classes")
        || wrapper.attribute("style") != Some("opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:matrix(1 0 0 1 0 0)") {
        return None;
    }
    let mut children = wrapper.children().filter(Node::is_element);
    let instance = children.next()?;
    if children.next().is_some() || !instance.has_tag_name("use") || instance.attributes().len() != 4
        || instance.attribute("x") != Some("0") || instance.attribute("y") != Some("0") || !instance.has_attribute("href")
        || instance.attribute("style") != Some("opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none") {
        return None;
    }
    Some(instance)
}

#[cfg(test)]
#[test]
fn class_label_rejects_nearly_transparent_projection_and_instance() {
    let svg = r##"<g class="merman-foreignobject-fallback" data-merman-foreignobject="fallback" data-merman-source-classes="label"
        style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:matrix(1 0 0 1 0 0)">
        <use href="#label" x="0" y="0" style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none"/>
    </g>"##;
    let admitted = |value: &str| projected_label_instance(Document::parse(value).unwrap().root_element()).is_some();
    assert!(admitted(svg));
    assert!(!admitted(&svg.replacen("opacity:1;", "opacity:0.000001;", 1)));
    assert!(!admitted(&svg.replace("opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none",
        "opacity:0.000001;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none")));
}

// AndroidSVG uses f32 operands. Bound each individual input in root axis
// units before adding translations; a bounded final sum alone admits large
// cancellation. 16 axis lengths and a 1/16384 axis clip guard provide room
// for 32 float roundings at the input bound, at most half a pixel at 8192px.
#[derive(Clone, Copy)]
struct ProjectedCoordinates([f64; 2]);

impl ProjectedCoordinates {
    fn new([x, y, w, h]: [f64; 4]) -> Option<Self> {
        if ![w, h].iter().all(|n| (1. ..= 1_048_576.).contains(n)) { return None; }
        let bounds = Self([w * 16., h * 16.]);
        bounds.contains(x, y).then_some(bounds)
    }

    fn contains(self, x: f64, y: f64) -> bool {
        x.abs() <= self.0[0] && y.abs() <= self.0[1]
    }

    fn translation(self, value: &str) -> Option<[f64; 2]> {
        let value = value.strip_prefix("translate(")?.strip_suffix(')')?;
        let mut numbers = value.split(|c: char| c == ',' || c.is_ascii_whitespace()).filter(|s| !s.is_empty());
        let x = numbers.next()?.parse::<f64>().ok()?;
        let y = numbers.next()?.parse::<f64>().ok()?;
        (numbers.next().is_none() && self.contains(x, y)).then_some([x, y])
    }
}

fn class_path_bounds(path: Node<'_, '_>, fill: &str, stroke: &str, width: &str,
    dash: Option<&str>, coordinates: ProjectedCoordinates) -> Option<[f64; 4]> {
    projected_path_bounds(path, fill, stroke, width, dash, coordinates, 2048)
}

fn projected_path_bounds(path: Node<'_, '_>, fill: &str, stroke: &str, width: &str,
    dash: Option<&str>, coordinates: ProjectedCoordinates, max_path_bytes: usize) -> Option<[f64; 4]> {
    if !path.has_tag_name("path") || path.children().any(|child| child.is_element())
        || path.attributes().any(|a| a.namespace().is_some()
            || !matches!(a.name(), "d" | "fill" | "stroke" | "stroke-width" | "stroke-dasharray"))
        || path.attribute("fill") != Some(fill) || path.attribute("stroke") != Some(stroke)
        || path.attribute("stroke-width") != Some(width) || path.attribute("stroke-dasharray") != dash {
        return None;
    }
    let d = path.attribute("d")?;
    if d.len() > max_path_bytes { return None; }
    let bounds = merman_render::svg::emitted_class_path_control_bounds(d)?;
    (coordinates.contains(bounds[0], bounds[1]) && coordinates.contains(bounds[2], bounds[3])).then_some(bounds)
}

fn class_shell_layer<'doc>(group: Node<'doc, '_>, owner: Node<'doc, '_>, [dx, dy]: [f64; 2],
    coordinates: ProjectedCoordinates) -> Option<LabelPaintLayer<'doc>> {
    let id = owner.attribute("id")?;
    if !group.has_tag_name("g") || group.attributes().len() != 1
        || !id.starts_with("merman-classId-") || id.len() > 200
        || !id.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_')) {
        return None;
    }
    let mut paths = group.children().filter(Node::is_element);
    let fill = paths.next()?;
    let outline = paths.next()?;
    if paths.next().is_some() { return None; }
    let a = class_path_bounds(fill, "#ECECFF", "none", "0", None, coordinates)?;
    let b = class_path_bounds(outline, "none", "#9370DB", "1.3", Some("0 0"), coordinates)?;
    // The pinned cascade admits only a 1px stroke (fallback attribute 1.3px)
    // with default miter limit 4. Four units cover caps, joins and both paths.
    let bounds = [a[0].min(b[0]) + dx - 4., a[1].min(b[1]) + dy - 4.,
        a[2].max(b[2]) + dx + 4., a[3].max(b[3]) + dy + 4.];
    Some(LabelPaintLayer { bounds: Some(bounds), shadow_owner: Some(id), row: None })
}

fn class_vector_gap(row: [f64; 4], later: [f64; 4]) -> Option<f64> {
    if [row, later].iter().any(|r| !r.iter().all(|v| v.is_finite()) || r[0] >= r[2] || r[1] >= r[3]) {
        return None;
    }
    let gap = (row[0] - later[2]).max(later[0] - row[2])
        .max(row[1] - later[3]).max(later[1] - row[3]);
    (gap.is_finite() && gap > 0.).then_some(gap)
}

fn label_viewport_proof(layers: &[LabelPaintLayer<'_>], expected_labels: usize,
    [x, y, w, h]: [f64; 4], control: &OperationControl) -> Result<Option<ViewportLabelSelection>, Failure> {
    let mut owners = HashSet::new();
    if ![x, y, w, h, x + w, y + h].iter().all(|v| v.is_finite()) || w <= 0. || h <= 0.
        || layers.iter().any(|layer| layer.bounds.is_none()
            || layer.shadow_owner.is_some_and(|owner| !owners.insert(owner))) {
        return Ok(None);
    }
    let mut labels = 0;
    let mut min_vector_gap = f64::INFINITY;
    let mut checks: Vec<LabelShadowCheck> = Vec::new();
    for (i, layer) in layers.iter().enumerate() {
        let Some((_, row)) = layer.row else { continue };
        checkpoint(control)?;
        labels += 1;
        let bounds = [(row[0]-x)/w, (row[1]-y)/h, (row[2]-x)/w, (row[3]-y)/h];
        if !bounds.iter().all(|v| (0. ..=1.).contains(v)) || bounds[0] >= bounds[2] || bounds[1] >= bounds[3] {
            return Ok(None);
        }
        for later in &layers[i+1..] {
            let Some(gap) = later.bounds.and_then(|b| class_vector_gap(row, b)) else { return Ok(None) };
            min_vector_gap = min_vector_gap.min(gap);
            if let Some(owner) = later.shadow_owner
                && !checks.iter().any(|check| check.owner == owner && check.bounds == bounds)
            {
                if checks.len() == MAX_CLASS_SHADOW_CHECKS { return Ok(None); }
                checks.push(LabelShadowCheck { owner: owner.into(), bounds });
            }
        }
    }
    Ok((labels == expected_labels && !checks.is_empty() && min_vector_gap.is_finite())
        .then_some(ViewportLabelSelection { expected_labels, min_vector_gap, checks }))
}

#[cfg(test)]
#[test]
fn class_path_rejects_large_cancelling_translations_and_control_points() {
    let coordinates = ProjectedCoordinates::new([0., 0., 100., 100.]).unwrap();
    assert!(!coordinates.contains(-10_000_000., 0.));
    let bounds = |d: &str| {
        let svg = format!(r##"<path fill="none" stroke="#9370DB" stroke-width="1.3" stroke-dasharray="0 0" d="{d}"/>"##);
        let doc = Document::parse(&svg).unwrap();
        class_path_bounds(doc.root_element(), "none", "#9370DB", "1.3", Some("0 0"), coordinates)
    };
    assert_eq!(bounds("M0 0 C4 1,8 2,12 3"), Some([0., 0., 12., 3.]));
    assert!(bounds("M0 0 C10000000 1,-10000000 2,12 3").is_none());
}

#[cfg(test)]
#[test]
fn class_viewport_uses_exact_later_owner_and_rejects_touching_or_missing_paint() {
    let label = LabelPaintLayer { bounds: Some([1., 2., 5., 6.]), row: Some((1, [2., 3., 4., 5.])), shadow_owner: None };
    let shell = LabelPaintLayer { bounds: Some([1., 8., 5., 18.]), row: None, shadow_owner: Some("merman-classId-Dog-1") };
    let prove = |paints: &[LabelPaintLayer<'_>], rows| label_viewport_proof(paints, rows,
        [0., 0., 20., 20.], &OperationControl::new()).unwrap();
    let proof = prove(&[label, shell], 1).unwrap();
    assert_eq!(proof.min_vector_gap, 3.);
    assert_eq!(proof.checks.len(), 1);
    assert_eq!(proof.checks[0].owner, "merman-classId-Dog-1");
    assert_eq!(proof.checks[0].bounds, [0.1, 0.15, 0.2, 0.25]);
    assert!(prove(&[shell, label], 1).is_none());
    assert!(prove(&[label, shell], 2).is_none());
    assert!(prove(&[label, LabelPaintLayer::UNKNOWN, shell], 1).is_none());
    assert!(prove(&[label, shell, shell], 1).is_none());
    assert!(prove(&[label, LabelPaintLayer { bounds: Some([1., 5., 5., 18.]), ..shell }], 1).is_none());
}

#[derive(Clone, Copy)]
struct SequenceInventory {
    owners: usize,
    view_box: [f64; 4],
}

fn plain_sequence_owner_count(model: &merman::model::families::sequence::SequenceDiagramModel) -> Option<usize> {
    let owners = model.actor_order.len().checked_mul(2)?.checked_add(model.messages.len())?;
    if owners == 0 || owners >= MAX_SEQUENCE_SELECTION_LAYERS || model.actor_order.len() != model.actors.len()
        || model.title.is_some() || !model.notes.is_empty() || !model.boxes.is_empty()
        || !model.created_actors.is_empty() || !model.destroyed_actors.is_empty()
        || model.actor_lifecycles.as_ref().is_some_and(|lives| lives.iter().any(|life|
            life.created_at.is_some() || life.destroyed_at.is_some()))
        || !model.actors.values().all(|actor| actor.actor_type == "participant" && actor.links.is_empty()
            && actor.properties.is_empty() && !actor.description.trim().is_empty())
        || !model.messages.iter().all(|message| message.signal_semantics().is_some() && !message.activate
            && message.central_connection == 0 && !message.message_text().trim().is_empty()
            && message.from.as_ref().zip(message.to.as_ref()).is_some_and(|(from, to)|
                from != to && model.actors.contains_key(from) && model.actors.contains_key(to)))
    {
        return None;
    }
    Some(owners)
}

// Exact neutral style left by direct text lowering on the Sequence row wrappers.
const SEQUENCE_LABEL_WRAPPER_STYLE: &str = concat!(
    "opacity:1!important;",
    "display:inline!important;",
    "visibility:inherit!important;",
    "clip-path:none!important;",
    "mask:none!important;",
    "filter:none!important;",
    "overflow:visible!important;",
    "transform:none!important;",
    "transform-origin:0 0!important;",
    "fill-opacity:1!important;"
);

// The pinned stylesheet fixes the bounds only under its expected scope and
// presentation attributes. Unknown attributes can affect inherited paint even
// on otherwise ordinary untransformed groups.
fn plain_sequence_attributes(node: Node<'_, '_>) -> bool {
    fn literal_color(color: &str) -> bool {
        color == "none" || color.strip_prefix('#').is_some_and(|hex|
            matches!(hex.len(), 3 | 6) && hex.bytes().all(|byte| byte.is_ascii_hexdigit()))
    }
    let numbered_id = |prefix| node.attribute("id").and_then(|id| id.strip_prefix(prefix))
        .is_some_and(|number| !number.is_empty() && number.bytes().all(|byte| byte.is_ascii_digit()));
    let attributes: &[&str] = match node.tag_name().name() {
        "svg" if node.attribute("id") == Some("merman") =>
            &["id", "height", "width", "viewBox", "style", "role", "aria-roledescription"],
        "defs" | "style" => &[],
        // Paint groups and their children were already checked byte for byte by
        // validate_paint_occurrences before frames entered this projection.
        "g" if node.has_attribute("data-merman-prepared-paint") => return true,
        "g" if node.attributes().len() == 0 => return true,
        "g" if node.attribute("class") == Some("actor actor-box") =>
            &["class", "x", "y", "dominant-baseline", "alignment-baseline", "style"],
        "g" if node.attribute("class") == Some("messageText") =>
            &["class", "x", "y", "dy", "text-anchor", "dominant-baseline", "alignment-baseline", "style"],
        "g" if node.attribute("data-et") == Some("participant") && node.attribute("data-type") == Some("participant")
            && numbered_id("root-") =>
            &["id", "data-et", "data-type", "data-id", "data-look"],
        "g" if node.parent_element().is_some_and(|parent| parent.attribute("class") == Some("actor actor-box")) =>
            &["x", "dy", "style"],
        "rect" => &["x", "y", "width", "height", "fill", "stroke", "name", "rx", "ry", "class", "data-look", "filter"],
        "line" if node.attribute("data-et") == Some("message") =>
            &["x1", "y1", "x2", "y2", "class", "data-et", "data-id", "data-from", "data-to", "stroke-width",
                "stroke", "style", "marker-start", "marker-end"],
        "line" if node.attribute("data-et") == Some("life-line") && numbered_id("actor") =>
            &["id", "x1", "y1", "x2", "y2", "class", "stroke-width", "stroke", "name", "data-et", "data-id"],
        _ => return false,
    };
    node.attributes().all(|attribute| attribute.namespace().is_none() && attributes.contains(&attribute.name()))
        && (!node.has_tag_name("g") || node.attribute("style").is_none_or(|style| style == SEQUENCE_LABEL_WRAPPER_STYLE))
        && ["fill", "stroke"].iter().all(|name| node.attribute(*name).is_none_or(literal_color))
}

// The existing occlusion margins assume the pinned plain Sequence stylesheet,
// two fixed arrowheads, and the zero-blur 4px Neo shadow. Only referenced
// definitions enter the proof. Unused icon symbols do not paint.
fn bounded_sequence_definitions(root: Node<'_, '_>, required: &HashSet<&str>,
    control: &OperationControl) -> Result<bool, Failure> {
    let mut found = HashSet::new();
    for defs in root.children().filter(|node| node.has_tag_name("defs")) {
        for node in defs.descendants().skip(1).filter(Node::is_element) {
            checkpoint(control)?;
            if node.has_tag_name("style") { return Ok(false); }
            let Some(id) = node.attribute("id").filter(|id| required.contains(id)) else { continue };
            if !found.insert(id) || node.parent_element() != Some(defs) { return Ok(false); }
            let Some(child) = node.first_element_child().filter(|first| Some(*first) == node.last_element_child())
            else { return Ok(false) };
            if id == "merman-drop-shadow" {
                if !node.has_tag_name("filter") || validate_zero_blur_filter(node).is_err()
                    || child.attribute("dx") != Some("4") || child.attribute("dy") != Some("4") {
                    return Ok(false);
                }
            } else {
                let (x, y, width, height, units, orient, path, attributes) = match id {
                    "merman-arrowhead" => ("7.9", "5", "12", "12", Some("userSpaceOnUse"), "auto-start-reverse",
                        "M -1 0 L 10 5 L 0 10 z", 7),
                    "merman-filled-head" => ("15.5", "7", "20", "28", None, "auto",
                        "M 18,7 L9,13 L14,7 L9,1 Z", 6),
                    _ => return Ok(false),
                };
                if !node.has_tag_name("marker") || node.attributes().len() != attributes
                    || node.attribute("refX") != Some(x) || node.attribute("refY") != Some(y)
                    || node.attribute("markerWidth") != Some(width) || node.attribute("markerHeight") != Some(height)
                    || node.attribute("markerUnits") != units || node.attribute("orient") != Some(orient)
                    || !child.has_tag_name("path") || child.attributes().len() != 1 || child.attribute("d") != Some(path)
                    || child.first_element_child().is_some() {
                    return Ok(false);
                }
            }
        }
    }
    Ok(found.len() == required.len())
}

// Sequence actors can be painted before a later note, activation, or message.
// Check the ordinary renderer’s actual root-space paint order before publishing
// its verified glyph frames. Other drawing primitives remain selectable only
// when their own emitters have been qualified.
fn retain_plain_sequence_labels<'model>(doc: &Document<'_>, receipts: &[CapturedPaintReceipt],
    frames: &[merman_render::svg::CapturedPaintFrame], occurrences: &mut HashMap<usize, usize>,
    order: &mut HashMap<usize,(u8,usize,usize)>, mut inventory: Option<SequenceInventory>,
    actor_source: impl Fn(&str) -> Option<(usize,&'model str)>,
    message_source: impl Fn(&str,&str,&str) -> Option<(usize,&'model str)>, control: &OperationControl)
    -> Result<Option<SequenceLabelInventory>, Failure> {
    fn bounds(node: Node<'_, '_>, names: [&str; 4]) -> Option<[f64; 4]> {
        let mut result = [0.0_f64; 4];
        for (value, name) in result.iter_mut().zip(names) {
            *value = node.attribute(name)?.parse().ok()?;
        }
        result.into_iter().all(f64::is_finite).then_some(result)
    }
    let root = doc.root_element();
    let captured = std::mem::take(occurrences);
    if captured.is_empty() || captured.len() != receipts.len() { inventory = None; }
    if frames.len() != captured.len() { return Ok(None); }
    let mut frame_offsets = HashSet::new();
    for frame in frames {
        checkpoint(control)?;
        if !frame_offsets.insert(frame.group_offset) || frame.occurrence_offset != frame.group_offset || !captured.contains_key(&frame.group_offset)
            || frame.matrix != [1.0, 0.0, 0.0, 1.0, 0.0, 0.0] { return Ok(None); }
    }
    let mut layers = Vec::new();
    let mut rows = HashMap::new();
    let mut seen = HashSet::new();
    let mut ambiguous = HashSet::new();
    let mut skip_until = 0;
    let mut definitions = HashSet::new();
    let mut stylesheet = None;
    for node in root.descendants().filter(Node::is_element) {
        checkpoint(control)?;
        let offset = node.range().start;
        if offset < skip_until { continue; }
        let class = node.attribute("class");
        // No quadratic work on a large drawing. Rendering itself is unaffected.
        if layers.len() >= MAX_SEQUENCE_SELECTION_LAYERS || node.has_attribute("transform") { return Ok(None); }
        if inventory.is_some() && !plain_sequence_attributes(node) {
            inventory = None;
        }
        match node.tag_name().name() {
            "defs" | "style" => {
                if node.parent_element() != Some(root)
                    || node.has_tag_name("style") && stylesheet.replace(node.range()).is_some() {
                    inventory = None;
                }
                skip_until = node.range().end;
            }
            "svg" if node == root => {
                if node.attribute("style").is_some_and(|style|
                    !style.strip_prefix("max-width:").and_then(|width| width.strip_suffix("px"))
                        .and_then(|width| width.parse::<f64>().ok()).is_some_and(|width| width.is_finite() && width > 0.0)) {
                    inventory = None;
                }
            }
            "g" if node.has_attribute("data-merman-prepared-paint") => {
                skip_until = node.range().end;
                let Some(&index) = captured.get(&offset) else { continue };
                let r = &receipts[index];
                let b = [r.left + r.paint.ink_left.min(0.0), r.baseline + r.paint.ink_top,
                    r.left + r.paint.ink_right.max(r.paint.advance), r.baseline + r.paint.ink_bottom];
                if !b.into_iter().all(f64::is_finite) { return Ok(None); }
                if let Some(SequenceInventory { view_box: [x,y,w,h], .. }) = inventory
                    && !(b[0] >= x && b[1] >= y && b[2] <= x+w && b[3] <= y+h) {
                    inventory = None;
                }
                let parent = node.parent_element().unwrap();
                let singleton = |n: Node<'_, '_>| n.first_element_child() == n.last_element_child();
                let actor = parent.parent_element()
                    .filter(|owner| owner.attribute("class") == Some("actor actor-box") && singleton(*owner)
                        && owner.next_sibling_element().is_none())
                    .and_then(|owner| owner.prev_sibling_element())
                    .filter(|rect| rect.has_tag_name("rect") && matches!(rect.attribute("class"), Some("actor actor-top" | "actor actor-bottom")))
                    .and_then(|rect| bounds(rect, ["x", "y", "width", "height"]))
                    .is_some_and(|[x, y, w, h]| b[0] >= x + 1.0 && b[1] >= y + 1.0 && b[2] <= x + w - 1.0 && b[3] <= y + h - 1.0);
                let message = parent.attribute("class") == Some("messageText") && parent.parent_element() == Some(doc.root_element())
                    && !parent.prev_sibling_element().is_some_and(|prev| prev.attribute("class") == Some("messageText"))
                    && parent.next_sibling_element().is_some_and(|line| line.has_tag_name("line") && line.attribute("data-et") == Some("message")
                        && line.attribute("y1") == line.attribute("y2"));
                layers.push((Some((offset, index, singleton(parent) && (actor || message))), b));
            }
            "g" => (),
            "rect" if matches!(class, Some("actor actor-top" | "actor actor-bottom")) => {
                let Some([x,y,w,h]) = bounds(node,["x","y","width","height"]) else { return Ok(None) };
                if w <= 0.0 || h <= 0.0 || !matches!(node.attribute("filter"), None | Some("url(#merman-drop-shadow)")) { return Ok(None); }
                if inventory.is_some() && node.has_attribute("filter") { definitions.insert("merman-drop-shadow"); }
                if let Some((lane, description)) = node.attribute("name").and_then(&actor_source) {
                    let role = if class == Some("actor actor-top") { 0 } else { 2 };
                    if !seen.insert((role,lane)) { ambiguous.insert((role,lane)); }
                    if let Some(first) = node.next_sibling_element() {
                        let verified = verified_sequence_rows(first, None, Some([x,y,w,h]), description, &captured, receipts, control)?;
                        for (row, offset) in verified.into_iter().enumerate() { rows.insert(offset,(role,lane,row)); }
                    }
                } else { inventory = None; }
                // Default actor stroke plus the built-in 4px Neo drop shadow.
                layers.push((None,[x-6.0,y-6.0,x+w+6.0,y+h+6.0]));
            }
            "line" if matches!(node.attribute("data-et"), Some("message" | "life-line")) => {
                let Some([x,y,u,v]) = bounds(node,["x1","y1","x2","y2"]) else { return Ok(None) };
                if (x != u && y != v) || node.has_attribute("filter") { return Ok(None); }
                let message = node.attribute("data-et") == Some("message");
                if inventory.is_some() {
                    let admitted = if message {
                        x != u && y == v && node.parent_element() == Some(root)
                            && matches!(class, Some("messageLine0" | "messageLine1"))
                            && node.attribute("stroke-width") == Some("2")
                            && matches!(node.attribute("style"), Some("fill:none" | "stroke-dasharray:3, 3;fill:none"))
                    } else {
                        x == u && class == Some("actor-line 200") && node.attribute("stroke-width") == Some("0.5")
                    };
                    if !admitted { inventory = None; }
                }
                if message && node.parent_element() == Some(root) && y == v
                    && let (Some(id),Some(from),Some(to)) = (node.attribute("data-id").and_then(|id| id.strip_prefix('i')),
                        node.attribute("data-from"),node.attribute("data-to"))
                    && let Some((event, description)) = message_source(id,from,to) {
                    if !seen.insert((1,event)) { ambiguous.insert((1,event)); }
                    let mut first = node;
                    let mut count = 0;
                    while let Some(prev) = first.prev_sibling_element().filter(|n| n.has_tag_name("g") && n.attribute("class") == Some("messageText")) {
                        checkpoint(control)?;
                        count += 1;
                        if count > MAX_SEQUENCE_SELECTION_LAYERS { return Ok(None); }
                        first = prev;
                    }
                    let verified = verified_sequence_rows(first, Some(node), None, description, &captured, receipts, control)?;
                    for (row, offset) in verified.into_iter().enumerate() { rows.insert(offset,(1,event,row)); }
                } else if message { inventory = None; }
                layers.push((None,[x.min(u)-2.0,y.min(v)-2.0,x.max(u)+2.0,y.max(v)+2.0]));
                // Default straight-message markers extend beyond the line ends.
                for (attribute,a,b) in [("marker-start",x,y),("marker-end",u,v)] {
                    if let Some(marker) = node.attribute(attribute) {
                        if !matches!(marker, "url(#merman-arrowhead)" | "url(#merman-filled-head)") { return Ok(None); }
                        if inventory.is_some() {
                            definitions.insert(if marker == "url(#merman-arrowhead)" { "merman-arrowhead" } else { "merman-filled-head" });
                        }
                        layers.push((None,[a-16.0,b-16.0,a+16.0,b+16.0]));
                    }
                }
            }
            _ => return Ok(None),
        }
    }
    if layers.len() > MAX_SEQUENCE_SELECTION_LAYERS { return Ok(None); }
    let mut blocked = HashSet::new();
    for (i, (label, [l,t,r,b])) in layers.iter().enumerate() {
        let Some((offset,index,previously_selectable)) = label else { continue };
        let rank = rows.get(offset).copied().filter(|(role,owner,_)| !ambiguous.contains(&(*role,*owner)));
        if rank.is_none() && !*previously_selectable { continue; }
        checkpoint(control)?;
        if layers[i+1..].iter().any(|(_, [x,y,u,v])| l < u && x < r && t < v && y < b) {
            if let Some((role,owner,_)) = rank { blocked.insert((role,owner)); }
        } else {
            occurrences.insert(*offset,*index);
            if let Some(rank) = rank { order.insert(*offset,rank); }
        }
    }
    order.retain(|_, (role,owner,_)| !blocked.contains(&(*role,*owner)));
    occurrences.retain(|offset,_| !rows.get(offset).is_some_and(|&(role,owner,_)| blocked.contains(&(role,owner))));
    if let (Some(inventory), Some(stylesheet)) = (inventory, stylesheet)
        && occurrences.len() == captured.len() && order.len() == captured.len()
        && ambiguous.is_empty() && seen.len() == inventory.owners
        && order.values().map(|&(role,owner,_)| (role,owner)).collect::<HashSet<_>>().len() == inventory.owners
        && order.values().collect::<HashSet<_>>().len() == captured.len()
        && bounded_sequence_definitions(root, &definitions, control)? {
        return Ok(Some(SequenceLabelInventory { labels: captured.len(), stylesheet }));
    }
    Ok(None)
}

/// The actor's last sibling or the signal's immediately following stroke bounds its emitted rows.
fn verified_sequence_rows<'a,'input>(first: Node<'a,'input>, stop: Option<Node<'a,'input>>, actor: Option<[f64;4]>, description: &str,
    captured: &HashMap<usize,usize>, receipts: &[CapturedPaintReceipt], control: &OperationControl)
    -> Result<Vec<usize>, Failure> {
    let mut remaining = description;
    let mut offsets = Vec::new();
    let mut previous_bottom = f64::NEG_INFINITY;
    for row in first.next_siblings().filter(Node::is_element) {
        checkpoint(control)?;
        if Some(row) == stop { break; }
        let class = if actor.is_some() { "actor actor-box" } else { "messageText" };
        if offsets.len() >= MAX_SEQUENCE_SELECTION_LAYERS || !row.has_tag_name("g") || row.attribute("class") != Some(class) {
            return Ok(Vec::new());
        }
        fn only_child<'a,'input>(node: Node<'a,'input>) -> Option<Node<'a,'input>> {
            node.first_element_child().filter(|first| Some(*first) == node.last_element_child())
        }
        let child = only_child(row).filter(|inner| inner.has_tag_name("g"));
        let Some(paint) = (if actor.is_some() { child.and_then(only_child) } else { child }) else {
            return Ok(Vec::new());
        };
        let offset = paint.range().start;
        let Some(&index) = captured.get(&offset) else { return Ok(Vec::new()) };
        let receipt = &receipts[index];
        let text = receipt.paint.logical_text.as_str();
        // Composed brackets may use explicit breaks, or replace a source space with
        // a visual wrap. Neither the separator nor a synthetic hyphen gets geometry.
        if !offsets.is_empty() {
            let Some(rest) = ["<br>", "<br/>", "<br />", " "].iter().find_map(|separator| remaining.strip_prefix(separator))
                else { return Ok(Vec::new()) };
            remaining = rest;
        }
        let Some(rest) = remaining.strip_prefix(text) else { return Ok(Vec::new()) };
        if text.is_empty() || text.contains(['\r', '\n']) { return Ok(Vec::new()); }
        remaining = rest;
        let left = receipt.left + receipt.paint.ink_left.min(0.0);
        let right = receipt.left + receipt.paint.ink_right.max(receipt.paint.advance);
        let top = receipt.baseline + receipt.paint.ink_top;
        let bottom = receipt.baseline + receipt.paint.ink_bottom;
        if ![left, right, top, bottom].into_iter().all(f64::is_finite) || top < previous_bottom ||
            actor.is_some_and(|[x,y,w,h]| left < x+1.0 || right > x+w-1.0 || top < y+1.0 || bottom > y+h-1.0) {
            return Ok(Vec::new());
        }
        previous_bottom = bottom;
        offsets.push(offset);
    }
    Ok(if remaining.is_empty() { offsets } else { Vec::new() })
}

fn retain_contained_timeline_rows(doc: &Document<'_>, receipts: &[CapturedPaintReceipt],
    occurrences: &mut HashMap<usize, usize>, control: &OperationControl) -> Result<bool, Failure> {
    let mut node_by_row = HashMap::new();
    let mut rows_by_node = HashMap::new();
    for group in doc.descendants().filter(|node| node.has_attribute("data-merman-prepared-paint")) {
        checkpoint(control)?;
        if let Some(owner) = group.ancestors().find(|node| node.attribute("class")
            .is_some_and(|classes| classes.split_ascii_whitespace().any(|class| class == "timeline-node")))
        {
            node_by_row.insert(group.range().start, (group, owner));
            *rows_by_node.entry(owner.id()).or_insert(0usize) += 1;
        }
    }
    let original = occurrences.len();
    for (offset, index) in occurrences.iter() {
        checkpoint(control)?;
        if node_by_row.get(offset).is_some_and(|&(group, owner)|
            !timeline_row_fits(group, owner, &receipts[*index]))
        {
            // A spilling row can also overpaint an earlier, otherwise contained
            // row. Decline the inventory when any owned ink can leave its node.
            occurrences.clear();
            return Ok(false);
        }
    }
    // The geometry wire separates each emission with a newline. A wrapped label
    // needs an explicit join to preserve its logical text, so omit it atomically.
    // A title is emitted after all tasks and has no Timeline row ownership.
    occurrences.retain(|offset, _| node_by_row.get(offset).is_some_and(|&(_, owner)| rows_by_node.get(&owner.id()) == Some(&1)));
    Ok(occurrences.len() == original)
}

fn timeline_row_fits(group: Node<'_, '_>, owner: Node<'_, '_>, receipt: &CapturedPaintReceipt) -> bool {
    // Standard Timeline nodes emit a local background followed by a translated
    // label group. The line at the bottom carries the emitted width and height.
    let Some(background) = owner.first_element_child().filter(|node| node.has_tag_name("g")) else { return false };
    let Some(label) = background.next_sibling_element().filter(|node| node.has_tag_name("g")) else { return false };
    if background.has_attribute("transform") || !group.ancestors().take_while(|node| *node != owner)
        .all(|node| node == label || !node.has_attribute("transform")) || !group.ancestors().any(|node| node == label) {
        return false;
    }
    let Some(line) = background.children().find(|node| node.has_tag_name("line")) else { return false };
    let Some((width, height)) = line.attribute("x2").and_then(|value| value.parse::<f64>().ok())
        .zip(line.attribute("y2").and_then(|value| value.parse::<f64>().ok())) else { return false };
    let Some((tx, ty)) = label.attribute("transform").and_then(|value| value.strip_prefix("translate("))
        .and_then(|value| value.strip_suffix(')')).and_then(|value| value.split_once(','))
        .and_then(|(x, y)| x.trim().parse::<f64>().ok().zip(y.trim().parse::<f64>().ok())) else { return false };
    let x = tx + receipt.left;
    let y = ty + receipt.baseline;
    // Single overwide words do not wrap. Reserve one local pixel and require
    // both the selectable advance and the actual outline ink inside the node.
    let left = x + receipt.paint.ink_left.min(0.0);
    let right = x + receipt.paint.ink_right.max(receipt.paint.advance);
    let top = y + receipt.paint.ink_top;
    let bottom = y + receipt.paint.ink_bottom;
    [left, right, top, bottom, width, height].into_iter().all(f64::is_finite)
        && left >= 1.0 && right <= width - 1.0 && top >= 1.0 && bottom <= height - 1.0
}

fn unavailable(reason: &str) -> Value { json!({"version":1,"status":"unavailable","reason":reason}) }

fn svg_viewport(doc: &Document<'_>) -> Result<(f64, f64), Failure> {
    let root = doc.root_element();
    if root.tag_name().name() != "svg" || root.tag_name().namespace() != Some("http://www.w3.org/2000/svg") {
        return Err(failed(FailureKind::Renderer, "The diagram renderer returned a non-SVG image."));
    }
    let fields: Vec<_> = root.attribute("viewBox").unwrap_or("")
        .split(|c: char| c.is_ascii_whitespace() || c == ',').filter(|s| !s.is_empty())
        .map(str::parse::<f64>).collect();
    if fields.len() != 4 || fields.iter().any(|n| !n.as_ref().is_ok_and(|n| n.is_finite())) {
        return Err(failed(FailureKind::Renderer, "The diagram renderer returned an invalid SVG viewport."));
    }
    let width = fields[2].as_ref().copied().unwrap();
    let height = fields[3].as_ref().copied().unwrap();
    if width <= 0.0 || height <= 0.0 {
        return Err(failed(FailureKind::Renderer, "The diagram renderer returned invalid image dimensions."));
    }
    Ok((width, height))
}

fn normalize_android_svg(svg: String) -> Result<String, Failure> {
    const XML: &str = "http://www.w3.org/XML/1998/namespace";
    let doc = Document::parse(&svg).map_err(|_| failed(FailureKind::Renderer, "The diagram renderer returned invalid SVG."))?;
    let (width, height) = svg_viewport(&doc)?;
    let root = doc.root_element();
    let mut edits: BTreeMap<(usize, usize), String> = BTreeMap::new();
    let mut set_attribute = |node: Node<'_, '_>, namespace: Option<&str>, name: &str, spelling: &str, value: &str| {
        if let Some(attribute) = node.attributes().find(|a| a.namespace() == namespace && a.name() == name) {
            let range = attribute.range();
            edits.insert((range.start, range.end), format!("{spelling}=\"{value}\""));
        } else {
            let start = node.range().start + 1;
            let length = svg.as_bytes()[start..].iter().position(|c| c.is_ascii_whitespace() || *c == b'/' || *c == b'>')
                .expect("parsed XML has a complete opening element name");
            let position = start + length;
            edits.entry((position, position)).or_default().push_str(&format!(" {spelling}=\"{value}\""));
        }
    };
    set_attribute(root, None, "width", "width", &width.to_string());
    set_attribute(root, None, "height", "height", &height.to_string());
    let mut owners = HashSet::new();
    for text in root.descendants().filter(|n| n.has_tag_name("text")) {
        if !text.descendants().any(|n| n.has_tag_name("tspan") && class(n, "text-inner-tspan")) { continue; }
        let mut owner = Some(text);
        while owner.is_some_and(|n| n.attribute("id").is_some() || n.attribute((XML, "id")).is_some()) {
            owner = owner.and_then(|n| n.parent_element());
        }
        let Some(owner) = owner.filter(|n| matches!(n.tag_name().name(), "text" | "g" | "svg")) else {
            return Err(failed(FailureKind::Renderer, "The diagram contains unsupported text spacing."));
        };
        if owners.insert(owner.range().start) {
            set_attribute(owner, Some(XML), "space", "xml:space", "preserve");
        }
    }
    drop(set_attribute);
    drop(doc);
    apply_svg_attribute_edits(svg, edits)
}

fn apply_svg_attribute_edits(mut svg: String, mut edits: BTreeMap<(usize, usize), String>) -> Result<String, Failure> {
    let mut previous_end = 0;
    let mut output_len = svg.len();
    for (&(start, end), replacement) in &edits {
        if start < previous_end { return Err(failed(FailureKind::Renderer, "The diagram contains overlapping SVG attributes.")); }
        let original = svg.get(start..end).ok_or_else(|| failed(FailureKind::Renderer, "The diagram contains an invalid SVG attribute range."))?;
        output_len = (output_len - original.len()).checked_add(replacement.len())
            .ok_or_else(|| failed(FailureKind::Renderer, "The diagram renderer returned an oversized image."))?;
        previous_end = end;
    }
    edits.retain(|&(start, end), replacement| &svg[start..end] != replacement.as_str());
    let Some((&(first, _), _)) = edits.first_key_value() else { return Ok(svg) };
    let last = edits.last_key_value().unwrap().0.1;
    let patch_len = output_len - (svg.len() - (last - first));
    // Root sizing normally changes only a few bytes. For edits scattered through the SVG,
    // write the complete output once instead of staging a second document-sized patch.
    let in_place = patch_len <= 4 * 1024;
    let (start, end, capacity) = if in_place { (first, last, patch_len) } else { (0, svg.len(), output_len) };
    let mut patch = String::with_capacity(capacity);
    let mut cursor = start;
    for ((from, to), replacement) in edits {
        patch.push_str(&svg[cursor..from]);
        patch.push_str(&replacement);
        cursor = to;
    }
    patch.push_str(&svg[cursor..end]);
    if !in_place { return Ok(patch); }
    svg.reserve_exact(output_len.saturating_sub(svg.len()));
    svg.replace_range(start..end, &patch);
    Ok(svg)
}

// This subset is paired with the downstream AndroidSVG zero-blur SourceGraphic
// compositor. It is not permission to ignore arbitrary SVG filter primitives.
fn validate_zero_blur_filter(filter: Node<'_, '_>) -> Result<(), Failure> {
    let reject = || failed(FailureKind::Renderer, "The native diagram uses an unsupported SVG filter.");
    let finite = |value: &str| value.parse::<f64>().ok().filter(|value| value.is_finite());
    for attribute in filter.attributes() {
        if attribute.namespace().is_some() { return Err(reject()); }
        match attribute.name() {
            "id" if !attribute.value().is_empty() => {},
            "filterUnits" if matches!(attribute.value(), "userSpaceOnUse" | "objectBoundingBox") => {},
            "primitiveUnits" if attribute.value() == "userSpaceOnUse" => {},
            "x" | "y" | "width" | "height" => {
                let value = attribute.value().trim().strip_suffix('%').unwrap_or(attribute.value().trim());
                let Some(value) = finite(value) else { return Err(reject()); };
                if matches!(attribute.name(), "width" | "height") && value < 0.0 { return Err(reject()); }
            },
            _ => return Err(reject()),
        }
    }
    let mut children = filter.children().filter(Node::is_element);
    let Some(shadow) = children.next() else { return Err(reject()); };
    if children.next().is_some() || shadow.tag_name().namespace() != Some("http://www.w3.org/2000/svg") ||
        shadow.tag_name().name() != "feDropShadow" || shadow.children().any(|child| child.is_element()) {
        return Err(reject());
    }
    let mut zero_deviation = false;
    for attribute in shadow.attributes() {
        if attribute.namespace().is_some() { return Err(reject()); }
        match attribute.name() {
            "dx" | "dy" if finite(attribute.value()).is_some() => {},
            "stdDeviation" => {
                let values: Vec<_> = attribute.value().split(|c: char| c.is_ascii_whitespace() || c == ',')
                    .filter(|value| !value.is_empty()).collect();
                if values.is_empty() || values.len() > 2 || values.iter().any(|value| finite(value) != Some(0.0)) {
                    return Err(reject());
                }
                zero_deviation = true;
            },
            "in" if attribute.value() == "SourceGraphic" => {},
            "flood-opacity" if finite(attribute.value()).is_some_and(|value| (0.0..=1.0).contains(&value)) => {},
            // Pinned Merman LookDefs emits #000000/#FFFFFF. Admit AndroidSVG's
            // unambiguous hex forms, not arbitrary strings that its parser rejects.
            "flood-color" if attribute.value().strip_prefix('#').is_some_and(|value|
                matches!(value.len(), 3 | 6) && value.bytes().all(|byte| byte.is_ascii_hexdigit())) => {},
            _ => return Err(reject()),
        }
    }
    if !zero_deviation { return Err(reject()); }
    Ok(())
}

fn validate_svg(doc: &Document<'_>) -> Result<(f64, f64, bool), Failure> {
    let mut raster_fonts_unused = true;
    let (width, height) = svg_viewport(doc)?;
    let root = doc.root_element();
    for node in root.descendants().filter(Node::is_element) {
        // AndroidSVG silently ignores unknown subtrees. Its recognized element set is
        // an admission boundary here, not proof of supported attributes or painted fidelity.
        if node.tag_name().namespace() != Some("http://www.w3.org/2000/svg") || !matches!(node.tag_name().name(),
            "svg" | "g" | "a" | "defs" | "use" | "path" | "rect" | "circle" | "ellipse" |
            "line" | "polyline" | "polygon" | "text" | "tspan" | "tref" | "switch" | "symbol" |
            "marker" | "linearGradient" | "radialGradient" | "stop" | "title" | "desc" |
            "clipPath" | "textPath" | "pattern" | "view" | "mask" | "style" | "solidColor" | "filter" | "feDropShadow") {
            return Err(failed(FailureKind::Renderer, format!("The native diagram uses an unsupported SVG element: {{{}}}{}.",
                node.tag_name().namespace().unwrap_or(""), node.tag_name().name())));
        }
        // Include definitions and every branch, even when currently invisible.
        if matches!(node.tag_name().name(), "text" | "tspan" | "tref" | "textPath") {
            raster_fonts_unused = false;
        }
        if node.has_tag_name("filter") { validate_zero_blur_filter(node)?; }
        if node.has_tag_name("feDropShadow") && !node.parent_element().is_some_and(|parent| parent.has_tag_name("filter")) {
            return Err(failed(FailureKind::Renderer, "The native diagram contains a detached SVG filter primitive."));
        }
        for attr in node.attributes() {
            if attr.name() == "requiredFonts" { raster_fonts_unused = false; }
            if attr.name().to_ascii_lowercase().starts_with("on") ||
                (matches!(attr.name(), "href" | "src") && !attr.value().trim().starts_with('#')) {
                return Err(failed(FailureKind::Renderer, "The diagram contains an external or active SVG reference."));
            }
        }
    }
    // The selected upstream terminal ResvgSafe pipeline owns CSS/resource sanitization.
    // Passing this check is not a claim that AndroidSVG supports every emitted element.
    Ok((width, height, raster_fonts_unused))
}

fn class(node: Node<'_, '_>, value: &str) -> bool {
    node.attribute("class").is_some_and(|classes| classes.split_ascii_whitespace().any(|c| c == value))
}
fn plain_text(node: Node<'_, '_>) -> Option<String> {
    let mut text = String::new();
    let mut units = 0;
    for part in node.descendants().filter(Node::is_text).filter_map(|n| n.text()) {
        units += part.encode_utf16().count();
        if units > DESCRIPTION_UNITS { return None; }
        text.push_str(part);
    }
    Some(text.split_whitespace().collect::<Vec<_>>().join(" "))
}
fn rendered_label_text(region:Node<'_,'_>,painted:&HashMap<usize,String>)->Option<String>{
    let mut lines = Vec::new();
    let mut units = 0;
    for text in region.descendants().filter(|n| n.has_tag_name("text")||painted.contains_key(&n.range().start)) {
        if text.ancestors().take_while(|ancestor| *ancestor != region).any(|ancestor|
            matches!(ancestor.tag_name().name(), "defs" | "symbol" | "marker" | "clipPath" | "mask" | "pattern")) { continue; }
        if let Some(logical)=painted.get(&text.range().start){
            let value=logical.split_whitespace().collect::<Vec<_>>().join(" ");
            units+=value.encode_utf16().count();if units>DESCRIPTION_UNITS{return None;}
            lines.push(value);continue;
        }
        let children: Vec<_> = text.children().filter(Node::is_element).collect();
        let direct_text = text.children().filter(Node::is_text).any(|n| n.text().is_some_and(|s| !s.trim().is_empty()));
        let fallback = class(text, "merman-foreignobject-fallback-text");
        if fallback {
            if text.descendants().filter(Node::is_element).any(|child| child != text && !child.has_tag_name("tspan")) { return None; }
        } else if !children.is_empty() && (direct_text || children.iter().any(|n| !n.has_tag_name("tspan") || !class(*n, "text-outer-tspan"))) {
            return None;
        }
        for line in if fallback || children.is_empty() { vec![text] } else { children } {
            let value = plain_text(line)?;
            units += value.encode_utf16().count();
            if units > DESCRIPTION_UNITS { return None; }
            lines.push(value);
        }
    }
    Some(lines.join("\n"))
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
enum FlowRole { Node, Cluster, EdgePath, EdgeLabel, Marker }

// ResvgSafe stores ordinary fallback text in root definitions and paints it with
// one owned local use. Resolve only that bounded form, not arbitrary SVG graphs.
struct RenderedLabels<'a, 'input> {
    ids: HashMap<&'a str, Option<Node<'a, 'input>>>,
    elements: HashMap<(FlowRole, &'a str), Option<Node<'a, 'input>>>,
    references: HashMap<String, Option<String>>,
    output_units: usize,
    painted:HashMap<usize,String>,
}
impl<'a, 'input> RenderedLabels<'a, 'input> {
    fn new(doc: &'a Document<'input>, control: &OperationControl) -> Result<Self, Failure> {
        let mut ids = HashMap::new();
        let mut elements = HashMap::new();
        for (position, node) in doc.descendants().enumerate() {
            if position % 256 == 0 { checkpoint(control)?; }
            if !node.is_element() { continue; }
            let mut record = |role, id| {
                elements.entry((role, id)).and_modify(|entry| *entry = None).or_insert(Some(node));
            };
            if let Some(id) = node.attribute("id") {
                ids.entry(id).and_modify(|entry| *entry = None).or_insert(Some(node));
                if node.has_tag_name("marker") { record(FlowRole::Marker, id); }
            }
            let Some(id) = node.attribute("data-id") else { continue; };
            if node.has_tag_name("path") && node.attribute("data-edge") == Some("true") {
                record(FlowRole::EdgePath, id);
            }
            if node.has_tag_name("g") {
                match node.attribute("data-et") {
                    Some("node") => record(FlowRole::Node, id),
                    Some("cluster") => record(FlowRole::Cluster, id),
                    _ => {}
                }
                if class(node, "label") && node.parent_element().is_some_and(|p| class(p, "edgeLabel")) {
                    record(FlowRole::EdgeLabel, id);
                }
            }
        }
        Ok(Self { ids, elements, references: HashMap::new(), output_units: 0, painted: HashMap::new() })
    }

    // Optional paths and labels can be absent. Duplicate owners are always ambiguous.
    fn element(&self, role: FlowRole, id: &str) -> Result<Option<Node<'a, 'input>>, ()> {
        match self.elements.get(&(role, id)) {
            Some(Some(node)) => Ok(Some(*node)),
            Some(None) => Err(()),
            None => Ok(None),
        }
    }

    fn label(&mut self, region: Node<'a, 'input>, required: bool) -> Option<String> {
        let uses: Vec<_> = region.descendants().filter(|node| node.has_tag_name("use")).collect();
        let value = if uses.is_empty() {
            rendered_label_text(region,&self.painted)?
        } else {
            // One reference level is deliberate: nested/cyclic or mixed text/use
            // structures remain unavailable instead of receiving guessed labels.
            if uses.len() != 1 || region.descendants().any(|node| node.has_tag_name("text")) { return None; }
            let used = uses[0];
            let owner = used.parent_element()?;
            if owner.attribute("data-merman-foreignobject") != Some("fallback") ||
                owner.children().filter(Node::is_element).count() != 1 { return None; }
            let reference = used.attribute("href").or_else(|| used.attribute(("http://www.w3.org/1999/xlink", "href")))?;
            let id = reference.strip_prefix('#')?;
            if id.is_empty() || !id.bytes().all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-' | b'.' | b':')) { return None; }
            if !self.references.contains_key(id) {
                let resolved = self.reference_text(id);
                self.references.insert(id.to_owned(), resolved);
            }
            self.references.get(id)?.clone()?
        };
        if required && value.trim().is_empty() { return None; }
        let units = value.encode_utf16().count();
        if self.output_units + units > DESCRIPTION_UNITS { return None; }
        self.output_units += units;
        Some(value)
    }

    fn reference_text(&self, id: &str) -> Option<String> {
        let target = self.ids.get(id).copied().flatten()?;
        if !target.has_tag_name("g") { return None; }
        let definitions = target.parent_element()?;
        if !definitions.has_tag_name("defs") || definitions.parent_element() != Some(target.document().root_element()) { return None; }
        if target.descendants().any(|node| node.has_tag_name("use")) { return None; }
        let viewport = unique(target.children().filter(Node::is_element))?;
        if !viewport.has_tag_name("svg") { return None; }
        for name in ["width", "height"] {
            let value = viewport.attribute(name)?.parse::<f64>().ok()?;
            if !value.is_finite() || value <= 0.0 { return None; }
        }
        rendered_label_text(target,&self.painted)
    }
}
fn unique<'a, 'input>(items: impl Iterator<Item = Node<'a, 'input>>) -> Option<Node<'a, 'input>> {
    let mut items = items;
    let value = items.next()?;
    if items.next().is_some() { None } else { Some(value) }
}
fn marker(value: FlowEdgeMarker) -> &'static str {
    match value { FlowEdgeMarker::None => "none", FlowEdgeMarker::Point => "point",
        FlowEdgeMarker::Circle => "circle", FlowEdgeMarker::Cross => "cross" }
}
fn matching_marker(labels: &RenderedLabels<'_, '_>, value: Option<&str>, expected: FlowEdgeMarker, start: bool) -> bool {
    let value = value.unwrap_or("none").trim();
    if expected == FlowEdgeMarker::None { return value == "none"; }
    let Some(id) = value.strip_prefix("url(#").and_then(|s| s.strip_suffix(')')) else { return false; };
    let Ok(Some(element)) = labels.element(FlowRole::Marker, id) else { return false; };
    if !class(element, "marker") { return false; }
    // These typed suffixes and optional margin/color variants are emitted by the pinned
    // flowchart renderer. Resolve the actual definition, not merely any url(#...) reference.
    let suffix = format!("-{}{}", marker(expected), if start { "Start" } else { "End" });
    let Some((_, variant)) = id.rsplit_once(suffix.as_str()) else { return false; };
    let variant = variant.strip_prefix("-margin").unwrap_or(variant);
    let valid_variant = variant.is_empty() || variant.strip_prefix('_').is_some_and(|color|
        color.strip_prefix("theme-").unwrap_or(color).bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_'));
    valid_variant && element.children().any(|n| n.is_element() && match expected {
        FlowEdgeMarker::Circle => n.has_tag_name("circle"),
        FlowEdgeMarker::Point | FlowEdgeMarker::Cross => n.has_tag_name("path"),
        FlowEdgeMarker::None => false,
    })
}
fn authored_text(doc: &Document<'_>, attr: &str, tag: &str) -> Result<Option<String>, ()> {
    let root = doc.root_element();
    let Some(reference) = root.attribute(attr).filter(|s| !s.trim().is_empty()) else { return Ok(None) };
    if reference.split_whitespace().count() != 1 { return Err(()); }
    let node = unique(root.children().filter(|n| n.has_tag_name(tag) && n.attribute("id") == Some(reference))).ok_or(())?;
    plain_text(node).map(Some).ok_or(())
}

fn project_flowchart(model:&FlowchartModel,doc:&Document<'_>,control:&OperationControl)->Result<Value,Failure>{
    project_flowchart_with_paint(model,doc,control,HashMap::new())
}
fn project_flowchart_with_paint(model:&FlowchartModel,doc:&Document<'_>,control:&OperationControl,
    painted:HashMap<usize,String>)->Result<Value,Failure>{
    if model.nodes.len() + model.subgraphs.len() > 256 || model.edges.len() > 500 {
        return Ok(unavailable("limit_exceeded"));
    }
    let mut rendered_labels = RenderedLabels::new(doc, control)?;
    rendered_labels.painted = painted;
    let group_ids: HashSet<_> = model.subgraphs.iter().map(|g| g.id.as_str()).collect();
    if group_ids.len() != model.subgraphs.len() { return Ok(unavailable("invalid_graph")); }
    let mut parents: HashMap<&str, &str> = HashMap::new();
    for group in &model.subgraphs {
        checkpoint(control)?;
        for member in &group.nodes {
            if member == &group.id || parents.insert(member.as_str(), &group.id).is_some() {
                return Ok(unavailable("invalid_graph"));
            }
        }
    }
    let mut nodes = Vec::new();
    let mut ids = HashSet::new();
    for (id, required, group) in model.subgraphs.iter().map(|g| (g.id.as_str(), !g.title.is_empty(), true))
        .chain(model.nodes.iter().filter(|n| !group_ids.contains(n.id.as_str()))
            .map(|n| (n.id.as_str(), n.label.as_ref().is_some_and(|l| !l.is_empty()), false))) {
        checkpoint(control)?;
        if id.is_empty() || !ids.insert(id) { return Ok(unavailable("invalid_graph")); }
        let role = if group { FlowRole::Cluster } else { FlowRole::Node };
        let Ok(Some(element)) = rendered_labels.element(role, id) else { return Ok(unavailable("label_unavailable")); };
        let region = unique(element.children().filter(|n| n.has_tag_name("g") && class(*n, if group { "cluster-label" } else { "label" })));
        let Some(label) = region.and_then(|n| rendered_labels.label(n, required)) else { return Ok(unavailable("label_unavailable")); };
        nodes.push(json!({"id":id,"label":label,"parentId":parents.get(id),"kind":if group {"group"} else {"node"}}));
    }
    if parents.keys().any(|id| !ids.contains(id)) { return Ok(unavailable("invalid_graph")); }
    for id in &ids {
        let mut current = *id;
        for depth in 0..=ids.len() {
            let Some(parent) = parents.get(current) else { break };
            if depth == ids.len() { return Ok(unavailable("invalid_graph")); }
            current = parent;
        }
    }
    let mut edges = Vec::new();
    let mut edge_ids = HashSet::new();
    for edge in &model.edges {
        checkpoint(control)?;
        if edge.id.is_empty() || !edge_ids.insert(edge.id.as_str()) || !ids.contains(edge.from.as_str()) || !ids.contains(edge.to.as_str()) {
            return Ok(unavailable("invalid_graph"));
        }
        // Keep the graph's compatibility marker semantics while matching the actual SVG.
        let (start_marker, end_marker, visibility) = edge.compatibility_endpoint_paint();
        let layout_only = visibility == FlowEdgeVisibility::Invisible;
        let Ok(path) = rendered_labels.element(FlowRole::EdgePath, &edge.id) else { return Ok(unavailable("label_unavailable")); };
        if path.is_none() && !layout_only { return Ok(unavailable("label_unavailable")); }
        if let Some(path) = path {
            for (attr, expected, start) in [("marker-start", start_marker, true), ("marker-end", end_marker, false)] {
                if !matching_marker(&rendered_labels, path.attribute(attr), expected, start) {
                    return Ok(unavailable("label_unavailable"));
                }
            }
        }
        let Ok(region) = rendered_labels.element(FlowRole::EdgeLabel, &edge.id) else { return Ok(unavailable("label_unavailable")); };
        let required = edge.label.as_ref().is_some_and(|l| !l.is_empty());
        if required && region.is_none() { return Ok(unavailable("label_unavailable")); }
        let label = if let Some(region) = region {
            let Some(label) = rendered_labels.label(region, required) else { return Ok(unavailable("label_unavailable")); };
            label
        } else { String::new() };
        edges.push(json!({"id":edge.id,"start":edge.from,"end":edge.to,"label":label,
            "startMarker":marker(start_marker),"endMarker":marker(end_marker),"layoutOnly":layout_only}));
    }
    let (Ok(title), Ok(description)) = (authored_text(doc,"aria-labelledby","title"), authored_text(doc,"aria-describedby","desc")) else {
        return Ok(unavailable("label_unavailable"));
    };
    let graph = json!({"version":1,"status":"available","title":title,"description":description,"nodes":nodes,"edges":edges});
    let mut units = 0;
    let mut values = vec![&graph];
    while let Some(value) = values.pop() {
        match value {
            Value::String(s) => units += s.encode_utf16().count(),
            Value::Array(a) => values.extend(a.iter()),
            Value::Object(o) => values.extend(o.values()),
            _ => {}
        }
        if units > DESCRIPTION_UNITS { return Ok(unavailable("limit_exceeded")); }
    }
    Ok(graph)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flow_elements_distinguish_role_absence_and_duplicate_owners() {
        let source = r#"<svg><marker id="same"/><g id="same"/><path data-edge="true" data-id="same"/>
            <g data-et="node" data-id="same"/><g data-et="cluster" data-id="same"/>
            <g class="edgeLabel"><g data-et="node" data-id="dual" class="label extra"/></g>
            <g class="label" data-id="outside"/><path data-edge="true" data-id="ambiguous"/>
            <path data-edge="true" data-id="ambiguous"/><path data-id="ignored"/></svg>"#;
        let doc = Document::parse(source).unwrap();
        let labels = RenderedLabels::new(&doc, &OperationControl::new()).unwrap();
        for role in [FlowRole::Node, FlowRole::Cluster, FlowRole::EdgePath, FlowRole::Marker] {
            assert!(labels.element(role, "same").unwrap().is_some());
        }
        assert!(labels.ids.get("same").unwrap().is_none());
        assert_eq!(labels.element(FlowRole::Node, "dual"), labels.element(FlowRole::EdgeLabel, "dual"));
        assert!(labels.element(FlowRole::EdgeLabel, "dual").unwrap().is_some());
        assert_eq!(labels.element(FlowRole::EdgeLabel, "outside"), Ok(None));
        assert_eq!(labels.element(FlowRole::EdgePath, "ambiguous"), Err(()));
        assert_eq!(labels.element(FlowRole::EdgePath, "ignored"), Ok(None));
    }

    #[test]
    fn utf16_admission_retains_exact_ascii_bmp_and_surrogate_pair_limits() {
        for value in ["", "abc", "\u{6f22}", "\u{1f4c4}", "a\u{1f4c4}\u{6f22}"] {
            for limit in 0..=value.len() + 1 {
                assert_eq!(exceeds_utf16_limit(value, limit), value.encode_utf16().count() > limit);
            }
        }
    }

    #[test]
    fn ordinary_label_references_are_owned_unique_bounded_and_reachable() {
        let target = r##"<g id="owned"><svg width="120" height="24" viewBox="0 0 120 24"><text class="merman-foreignobject-fallback-text">Owned <tspan font-weight="bold">Alpha</tspan></text></svg></g>"##;
        let unused = r##"<g id="unused"><svg width="120" height="24"><text>Never count this definition</text></svg></g>"##;
        let label = r##"<g id="label" class="label"><g data-merman-foreignobject="fallback"><use href="#owned"/></g></g>"##;
        let source = |definitions: &str, label: &str| format!(r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 200 50"><defs>{definitions}</defs>{label}</svg>"##);
        let valid = source(&format!("{target}{unused}"), label);
        let doc = Document::parse(&valid).unwrap();
        let region = doc.descendants().find(|node| node.attribute("id") == Some("label")).unwrap();
        let mut labels = RenderedLabels::new(&doc, &OperationControl::new()).unwrap();
        assert_eq!(labels.label(region, true).as_deref(), Some("Owned Alpha"));
        assert_eq!(labels.label(region, true).as_deref(), Some("Owned Alpha"));
        assert_eq!(labels.references.len(), 1, "a repeated local reference must reuse its bounded resolution");
        labels.output_units = DESCRIPTION_UNITS - 1;
        assert_eq!(labels.label(region, true), None, "repeated references must obey the total description budget");
        for (definitions, label) in [
            (unused.to_owned(), label.to_owned()),
            (format!("{target}{target}"), label.to_owned()),
            (r##"<g id="owned"><svg width="120" height="24"><use href="#owned"/></svg></g>"##.to_owned(), label.to_owned()),
            (target.to_owned(), label.replace("#owned", "https://example.invalid/owned")),
            (target.replace("width=\"120\"", "width=\"0\""), label.to_owned()),
        ] {
            let invalid = source(&definitions, &label);
            let doc = Document::parse(&invalid).unwrap();
            let region = doc.descendants().find(|node| node.attribute("id") == Some("label")).unwrap();
            assert_eq!(RenderedLabels::new(&doc, &OperationControl::new()).unwrap().label(region, true), None, "invalid reference must not borrow unrelated definition text");
        }
    }

    #[test]
    fn raster_font_proof_covers_definitions_hidden_text_and_conditional_fonts() {
        for (body, unused) in [
            (r#"<g font-family="unused"><title>label</title><path d="M0 0L1 1"/></g>"#, true),
            (r##"<defs><path id="p" d="M0 0L1 1"/></defs><use href="#p"/>"##, true),
            (r##"<defs><g id="p"><text><tspan>x</tspan></text></g></defs><use href="#p"/>"##, false),
            (r#"<g display="none"><text/></g>"#, false),
            (r##"<text><textPath href="#p">x</textPath><tref href="#p"/></text>"##, false),
            (r#"<switch><g requiredFonts="Example"><path/></g></switch>"#, false),
            (r#"<switch><g xmlns:q="urn:q" q:requiredFonts="Example"/></switch>"#, false),
        ] {
            let svg = format!(r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10">{body}</svg>"#);
            let doc = Document::parse(&svg).unwrap();
            assert_eq!(validate_svg(&doc).unwrap().2, unused, "{body}");
        }
    }

    #[test]
    fn only_the_bounded_zero_blur_shadow_subset_is_admitted() {
        let document = |body: &str| format!(r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 50"><defs>{body}</defs><rect x="1" y="1" width="10" height="10" filter="url(#shadow)"/></svg>"##);
        let supported = document(r##"<filter id="shadow" width="130%" height="130%"><feDropShadow dx="4" dy="4" stdDeviation="0" flood-opacity="0.06" flood-color="#000000"/></filter>"##);
        assert_eq!(validate_svg(&Document::parse(&supported).unwrap()).unwrap(), (100.0, 50.0, true));
        for body in [
            r##"<filter id="shadow"><feDropShadow stdDeviation="2"/></filter>"##,
            r##"<filter id="shadow"><feDropShadow/></filter>"##,
            r##"<filter id="shadow"><feGaussianBlur stdDeviation="0"/></filter>"##,
            r##"<filter id="shadow"><feDropShadow stdDeviation="0"/><feDropShadow stdDeviation="0"/></filter>"##,
            r##"<filter id="shadow"><feDropShadow stdDeviation="0" in="BackgroundImage"/></filter>"##,
            r##"<filter id="shadow"><feDropShadow stdDeviation="0" flood-color="not-a-color"/></filter>"##,
            r##"<filter id="shadow"><feDropShadow xmlns:foreign="urn:foreign" foreign:dx="4" stdDeviation="0"/></filter>"##,
            r##"<filter id="shadow"><feDropShadow stdDeviation="0"><g/></feDropShadow></filter>"##,
            r##"<feDropShadow stdDeviation="0"/>"##,
        ] {
            let source = document(body);
            assert_eq!(validate_svg(&Document::parse(&source).unwrap()).unwrap_err().kind, FailureKind::Renderer, "{body}");
        }
    }

    #[test]
    fn android_svg_normalization_keeps_styled_word_spaces_ids_and_viewport() {
        let source = r#"<svg xmlns="http://www.w3.org/2000/svg" id="diagram" width="100%" style="max-width: 400px; opacity: 0.5; color: #123456" viewBox="4 4 400 80"><g><text id="label"><tspan class="text-outer-tspan"><tspan class="text-inner-tspan">Owned</tspan><tspan class="text-inner-tspan" font-weight="bold"> Alpha</tspan></tspan></text><text xml:space="default"><tspan class="text-inner-tspan">Other</tspan></text></g></svg>"#;
        let normalized = normalize_android_svg(source.to_owned()).unwrap();
        let doc = Document::parse(&normalized).unwrap();
        let root = doc.root_element();
        assert_eq!(root.attribute("id"), Some("diagram"));
        assert_eq!(root.attribute("width"), Some("400"));
        assert_eq!(root.attribute("height"), Some("80"));
        assert_eq!(root.attribute("viewBox"), Some("4 4 400 80"));
        assert_eq!(root.attribute("style"), Some("max-width: 400px; opacity: 0.5; color: #123456"));
        let label = doc.descendants().find(|n| n.attribute("id") == Some("label")).unwrap();
        assert_eq!(label.parent_element().unwrap().attribute(("http://www.w3.org/XML/1998/namespace", "space")), Some("preserve"));
        assert!(label.attribute(("http://www.w3.org/XML/1998/namespace", "space")).is_none());
        assert_eq!(label.descendants().filter(Node::is_text).filter_map(|n| n.text()).collect::<String>(), "Owned Alpha");
        assert!(label.descendants().any(|n| n.attribute("font-weight") == Some("bold") && n.text() == Some(" Alpha")));
        let other = doc.descendants().find(|n| n.has_tag_name("text") && n.attribute("id").is_none()).unwrap();
        assert_eq!(other.attribute(("http://www.w3.org/XML/1998/namespace", "space")), Some("preserve"));
    }

    #[test]
    fn normalization_reuses_canonical_and_compact_svg_allocations() {
        let canonical = r#"<svg xmlns="http://www.w3.org/2000/svg" width="20" height="10" viewBox="0 0 20 10"><text xml:space="preserve"><tspan class="text-inner-tspan">Ω 😀</tspan></text></svg>"#;
        let mut source = String::with_capacity(1024);
        source.push_str(canonical);
        let (pointer, capacity) = (source.as_ptr(), source.capacity());
        let result = normalize_android_svg(source).unwrap();
        assert_eq!(result, canonical);
        assert_eq!((result.as_ptr(), result.capacity()), (pointer, capacity));

        let mut source = String::with_capacity(1024);
        source.push_str("<svg xmlns='http://www.w3.org/2000/svg' data-name='Ω😀' width='100%' viewBox='0 0 20 10'><g/></svg>");
        let (pointer, capacity) = (source.as_ptr(), source.capacity());
        let result = normalize_android_svg(source).unwrap();
        assert_eq!(result, "<svg height=\"10\" xmlns='http://www.w3.org/2000/svg' data-name='Ω😀' width=\"20\" viewBox='0 0 20 10'><g/></svg>");
        assert_eq!((result.as_ptr(), result.capacity()), (pointer, capacity));
    }

    #[test]
    fn distant_svg_edits_keep_untouched_bytes_and_validate_all_ranges() {
        let body = "Ω😀".repeat(2048);
        let source = format!("<svg xmlns='http://www.w3.org/2000/svg' width='100%' viewBox='0 0 20 10'><desc>{body}</desc><text><tspan class='text-inner-tspan'> B</tspan></text></svg>");
        let expected = format!("<svg height=\"10\" xmlns='http://www.w3.org/2000/svg' width=\"20\" viewBox='0 0 20 10'><desc>{body}</desc><text xml:space=\"preserve\"><tspan class='text-inner-tspan'> B</tspan></text></svg>");
        assert_eq!(normalize_android_svg(source).unwrap(), expected);
        let mut compact = expected.replacen("width=\"20\"", "width='99%'", 1);
        compact.reserve(32);
        let pointer = compact.as_ptr();
        let result = normalize_android_svg(compact).unwrap();
        assert_eq!(result, expected);
        assert_eq!(result.as_ptr(), pointer);
        assert_eq!(normalize_android_svg("<svg>".into()).unwrap_err().message, "The diagram renderer returned invalid SVG.");

        // Even a byte-identical edit must participate in overlap checking.
        let edits = BTreeMap::from([((0, 3), "abc".into()), ((2, 4), "Q".into())]);
        assert_eq!(apply_svg_attribute_edits("abcd".into(), edits).unwrap_err().message, "The diagram contains overlapping SVG attributes.");
        let edits = BTreeMap::from([((1, 2), "X".into())]);
        assert!(apply_svg_attribute_edits("Ω".into(), edits).is_err());
    }

    #[test]
    fn text_spacing_without_an_id_free_supported_owner_is_rejected() {
        let source = r#"<svg xmlns="http://www.w3.org/2000/svg" id="root" viewBox="0 0 20 20"><text id="label"><tspan class="text-inner-tspan"> A</tspan></text></svg>"#;
        assert_eq!(normalize_android_svg(source.to_owned()).unwrap_err().kind, FailureKind::Renderer);
    }

    #[test]
    fn unknown_svg_subtrees_are_renderer_failures_instead_of_silent_images() {
        let svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 20 20\"><foreignObject><text>Visible label</text></foreignObject></svg>";
        let doc = Document::parse(svg).unwrap();
        assert_eq!(validate_svg(&doc).unwrap_err().kind, FailureKind::Renderer);
    }

    #[test]
    fn selected_host_measurement_never_publishes_a_declined_or_failed_metric() {
        use merman::svg::{HostTextMeasurer,HostTextMeasurementRequest,HostMeasurementResult,
            HostTextMeasurementError,MeasurementProfileId,TextMeasurementProfileIdentity,
            TextMeasurementPolicy,TextMeasurementPhase};
        use std::sync::{Arc,atomic::{AtomicUsize,Ordering}};
        struct Host { fail:bool,calls:Arc<AtomicUsize> }
        impl HostTextMeasurer for Host {
            fn measure(&self,_:HostTextMeasurementRequest<'_>)->HostMeasurementResult {
                self.calls.fetch_add(1,Ordering::SeqCst);
                if self.fail {Err(HostTextMeasurementError::new("selected failure"))} else {Ok(None)}
            }
        }
        for fail in [false,true] {
            let calls=Arc::new(AtomicUsize::new(0));
            let identity=TextMeasurementProfileIdentity::new(MeasurementProfileId::new("owned-test").unwrap(),"1").unwrap();
            let policy=TextMeasurementPolicy::host_display(identity,Arc::new(Host{fail,calls:Arc::clone(&calls)}),TextMeasurementPhase::ALL);
            let environment=SvgEnvironment::deterministic().with_text_measurement_policy(policy);
            let error=render_with_environment("flowchart LR
A --> B",OperationControl::new(),Some(environment)).unwrap_err();
            assert!(calls.load(Ordering::SeqCst)>0);assert_eq!(error.kind,FailureKind::Renderer);
            assert!(error.message.contains("Captured-font measurement"));
        }
    }

    #[test]
    fn wrong_or_unresolved_same_svg_marker_does_not_publish_a_flow_relation() {
        let artifact = presentation_renderer().prepare_presentation("flowchart LR\nA --> B", OperationControl::new())
            .unwrap().unwrap();
        let source = artifact.prepared_source();
        let model = source.flowchart_model().unwrap();
        let Some(output) = artifact.render_svg(svg_request(None)).unwrap() else {
            panic!("real flowchart SVG required");
        };
        let doc = Document::parse(output.svg()).unwrap();
        let path = doc.descendants().find(|n| n.has_tag_name("path") && n.attribute("data-edge") == Some("true")).unwrap();
        let actual = path.attribute("marker-end").unwrap();
        let semantic = project_flowchart(model, &doc, &OperationControl::new()).unwrap();
        assert_eq!(semantic["status"], "available", "actual semantic={semantic}; actual same-artifact SVG={}", output.svg());
        let cross = doc.descendants().find(|n| n.has_tag_name("marker") && n.attribute("id").is_some_and(|id| id.ends_with("-crossEnd")))
            .unwrap().attribute("id").unwrap();
        for replacement in [format!("url(#{cross})"), "url(#missing-marker)".to_string()] {
            let changed = output.svg().replacen(&format!("marker-end=\"{actual}\""), &format!("marker-end=\"{replacement}\""), 1);
            assert_ne!(changed, output.svg());
            let changed = Document::parse(&changed).unwrap();
            assert_eq!(project_flowchart(model, &changed, &OperationControl::new()).unwrap(), unavailable("label_unavailable"));
        }
    }
}


#[cfg(test)]
mod timeline_containment_tests {
    use super::*;

    #[test]
    fn selection_declines_inventory_for_preserved_overhang_geometry() {
        // Exact box, row translation and first glyph origin from the retained
        // 60-W vertical rendering. Twelve glyphs met the opaque Event body.
        let svg = r#"<svg xmlns="http://www.w3.org/2000/svg">
            <g class="timeline-node section--1"><g><line x2="210" y2="34.92"/></g>
                <g transform="translate(105, 2.5)"><g data-merman-prepared-paint="old"/></g></g>
            <g class="timeline-node section--1"><g><line x2="310" y2="34.92"/></g>
                <g transform="translate(155, 2.5)"><g data-merman-prepared-paint="event"/></g></g>
            </svg>"#;
        // An interior ink span is enough to prove the old receipt spills;
        // the production receipt has additional outline and advance detail.
        let receipt = |left, baseline, advance| CapturedPaintReceipt {
            left, baseline, paint: Arc::new(PreparedSvgText {
                logical_text: "fixture".into(), binding_id: "fixture".into(), advance,
                ink_left: 1.0, ink_right: advance - 1.0, ink_top: -8.0, ink_bottom: 0.0,
                baseline_from_middle: 1.0, font_ascent: None, font_x_height: None, glyphs: Vec::new(),
            }),
        };
        let receipts = [receipt(-288.0, 36.4, 576.0), receipt(-20.0, 24.0, 40.0)];
        let doc = Document::parse(svg).unwrap();
        let mut rows: HashMap<_, _> = doc.descendants().filter(|node| node.has_attribute("data-merman-prepared-paint"))
            .enumerate().map(|(index, group)| (group.range().start, index)).collect();
        let control = OperationControl::new();
        assert!(!retain_contained_timeline_rows(&doc, &receipts, &mut rows, &control).unwrap());
        assert!(rows.is_empty(), "a later row cannot receive invented visibility credit");
    }
}
