//! Producer-only reader paint plan. No SVG, geometry or selection bytes are edited here.
//! A plan is NOT applied paint: consumers must retain the entire Original result until
//! they implement this exact policy, validate its SVG binding and commit atomically.
use super::*;
use merman::model::presentation::PalettePaintAuthority;
use sha2::{Digest, Sha256};

pub const READER_PAINT_POLICY: &str = "generated-flowchart-opaque-v1";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReaderPaperRequest { paper: [u8; 3], ink: [u8; 3] }

impl ReaderPaperRequest {
    /// Opaque sRGB only. Absent, invalid, oversized or unknown requests mean Original.
    /// Duplicate keys are rejected rather than acquiring last-write paint authority.
    pub fn from_json(input: &str) -> Option<Self> {
        if input.len() > 256 { return None; }
        serde_json::from_str::<Self>(input).ok()
    }
    fn usable(self) -> bool {
        fn luminance(rgb: [u8; 3]) -> f64 {
            let linear = rgb.map(|n| {
                let v = f64::from(n) / 255.;
                if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) }
            });
            0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]
        }
        let a = luminance(self.paper); let b = luminance(self.ink);
        (a.max(b) + 0.05) / (a.min(b) + 0.05) >= 4.5
    }
}

impl<'de> serde::Deserialize<'de> for ReaderPaperRequest {
    fn deserialize<D: serde::Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        struct RequestVisitor;
        impl<'de> serde::de::Visitor<'de> for RequestVisitor {
            type Value = ReaderPaperRequest;
            fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str("version 1, opaque paper and ink RGB triples")
            }
            fn visit_map<M: serde::de::MapAccess<'de>>(self, mut map: M) -> Result<Self::Value, M::Error> {
                use serde::de::Error;
                let (mut version, mut paper, mut ink) = (None, None, None);
                while let Some(key) = map.next_key::<String>()? {
                    match key.as_str() {
                        "version" if version.is_none() => version = Some(map.next_value::<u8>()?),
                        "paper" if paper.is_none() => paper = Some(map.next_value::<[u8; 3]>()?),
                        "ink" if ink.is_none() => ink = Some(map.next_value::<[u8; 3]>()?),
                        _ => return Err(M::Error::custom("unknown or duplicate reader paint member")),
                    }
                }
                match (version, paper, ink) {
                    (Some(1), Some(paper), Some(ink)) => Ok(ReaderPaperRequest { paper, ink }),
                    _ => Err(M::Error::custom("incomplete or unsupported reader paint request")),
                }
            }
        }
        deserializer.deserialize_map(RequestVisitor)
    }
}

/// Source ownership is independent of RGB equality and precedes any SVG inspection.
fn stock_axis(raw: &str, source: &merman::PreparedSource) -> Option<usize> {
    // The reader site itself explicitly assigns flowchart.htmlLabels. Its typed ownership
    // is indistinguishable from an equal authored assignment after config merge. Admit
    // only a literal stock header without source initialization/frontmatter; do NOT
    // exempt equal-valued source configuration by comparing its resulting values.
    if !matches!(raw.trim_start().lines().next().map(str::trim_end),
        Some("flowchart LR" | "flowchart TB" | "flowchart TD")) || raw.contains("%%{") { return None; }
    let model = source.flowchart_model()?;
    let config = &source.metadata().effective_config;
    if config.palette_paint_authority() != PalettePaintAuthority::PropertyInputs
        || !config.get_str("theme").is_none_or(|s| s == "default")
        || config.has_theme_variable_overrides_except_site_font()
        || ["themeCSS", "look", "darkMode"].iter()
            .any(|p| config.config_path_overrides_typed_default(p))
        || !(2..=8).contains(&model.nodes.len()) || model.edges.len() + 1 != model.nodes.len()
        || !model.class_defs.is_empty() || !model.subgraphs.is_empty()
        || model.edge_defaults.as_ref().is_some_and(|d| !d.style.is_empty() || d.interpolate.is_some())
        || !model.dropped_subgraph_members.is_empty()
        || !model.tooltips.is_empty()
    { return None; }
    for node in &model.nodes {
        if node.is_subgraph_anchor() || !node.classes.is_empty() || !node.styles.is_empty()
            || node.img.is_some() || node.icon.is_some() || node.link.is_some()
            || node.link_target.is_some() || node.have_callback
            || node.label_type.as_deref().is_some_and(|t| t != "text")
            || node.label.as_deref().is_some_and(|s| s.contains('<') || s.contains('>') || s.contains("$$"))
        { return None; }
    }
    for edge in &model.edges {
        if !edge.classes.is_empty() || !edge.style.is_empty() || edge.label.is_some()
            || edge.interpolate.is_some() || edge.animate.is_some() || edge.animation.is_some()
            || edge.step.is_some()
        { return None; }
    }
    match model.direction.as_deref() { Some("LR") => Some(0), Some("TB" | "TD") => Some(1), _ => None }
}

fn qualifies(raw: &str, source: Option<&merman::PreparedSource>, doc: &merman_render::svg::CapturedPaintDocument<'_>,
    receipts: &[CapturedPaintReceipt], control: &OperationControl) -> Result<bool, Failure> {
    let Some(source) = source else { return Ok(false); };
    let Some(axis) = stock_axis(raw, source) else { return Ok(false); };
    let Some(model) = source.flowchart_model() else { return Ok(false); };
    let Some(view_box) = doc.root_element().attribute("viewBox").and_then(|raw| {
        let values: Option<Vec<f64>> = raw.split(|c: char| c == ',' || c.is_ascii_whitespace())
            .filter(|v| !v.is_empty()).map(|v| v.parse().ok()).collect();
        <[f64; 4]>::try_from(values?.as_slice()).ok()
    }) else { return Ok(false); };
    // The existing proof binds every captured glyph occurrence, stock CSS, node shell,
    // edge/marker, paint order and absence of unknown overlays. It is not a color scan.
    let mut occurrences = HashMap::new();
    validate_paint_occurrences(doc, receipts, control, true, Some(&mut occurrences))?;
    let frames = doc.frames(&paint_session(control)?).map_err(paint_error)?;
    Ok(flow_selection::complete_flow_inventory(doc, model, receipts, &frames, &occurrences,
        view_box, axis, control)?.is_some())
}

pub(super) fn plan(request: ReaderPaperRequest, raw: &str, source: Option<&merman::PreparedSource>,
    svg: &str, doc: &merman_render::svg::CapturedPaintDocument<'_>, receipts: &[CapturedPaintReceipt],
    control: &OperationControl) -> Result<Value, Failure> {
    checkpoint(control)?;
    let planned = if !request.usable() { false } else {
        match qualifies(raw, source, doc, receipts, control) {
            Ok(value) => value,
            Err(error) if error.kind == FailureKind::Cancelled => return Err(error),
            Err(_) => false, // A missing certificate never destroys the original result.
        }
    };
    let mut digest = Sha256::new();
    for chunk in svg.as_bytes().chunks(SOURCE_BYTES) { checkpoint(control)?; digest.update(chunk); }
    let svg_sha256: String = digest.finalize().iter().map(|b| format!("{b:02x}")).collect();
    Ok(json!({"version":1,"status":if planned {"planned"} else {"original"},"applied":false,
        "backend":"mermaid","policy":READER_PAINT_POLICY,"paper":request.paper,"ink":request.ink,
        "svgSha256":svg_sha256}))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn request() -> ReaderPaperRequest {
        ReaderPaperRequest::from_json(r#"{"version":1,"paper":[16,16,16],"ink":[240,240,240]}"#).unwrap()
    }
    fn prepared(source: &str) -> merman::PreparedSource {
        presentation_renderer().prepare_presentation(source, OperationControl::new()).unwrap().unwrap().prepared_source()
    }
    #[test]
    fn request_is_versioned_opaque_bounded_and_unambiguous() {
        assert!(request().usable());
        for bad in [
            r#"{"version":2,"paper":[0,0,0],"ink":[255,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0,255],"ink":[255,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0],"ink":[256,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0],"ink":[255,255,255],"theme":"default"}"#,
            r#"{"version":1,"version":1,"paper":[0,0,0],"ink":[255,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0]}"#,
        ] { assert!(ReaderPaperRequest::from_json(bad).is_none(), "{bad}"); }
        assert!(ReaderPaperRequest::from_json(&" ".repeat(257)).is_none());
        assert!(!ReaderPaperRequest { paper:[128;3], ink:[128;3] }.usable());
    }
    #[test]
    fn real_start_review_fixture_accepts_parser_owned_empty_edge_defaults() {
        // Exact source from the failed Android native-contract assertion. The parser
        // always publishes Some(defaults); its empty container is not authored paint.
        let raw = "flowchart LR\nA[Start] --> B[Review]\n";
        let source = prepared(raw);
        let defaults = source.flowchart_model().unwrap().edge_defaults.as_ref().unwrap();
        assert!(defaults.style.is_empty());
        assert!(defaults.interpolate.is_none());
        assert_eq!(stock_axis(raw, &source), Some(0));
    }

    #[test]
    fn authored_default_edge_style_still_declines_even_when_equal_to_stock() {
        for style in ["stroke:#333", "stroke:#20d060"] {
            let raw = format!("flowchart LR\nA[Start] --> B[Review]\nlinkStyle default {style}\n");
            let source = prepared(&raw);
            let defaults = source.flowchart_model().unwrap().edge_defaults.as_ref().unwrap();
            assert!(defaults.style.iter().any(|item| item == style));
            assert!(defaults.interpolate.is_none());
            assert_eq!(stock_axis(&raw, &source), None, "{style}");
        }
    }

    #[test]
    fn authored_default_edge_interpolation_still_declines_without_paint_style() {
        let raw = "flowchart LR\nA[Start] --> B[Review]\nlinkStyle default interpolate basis\n";
        let source = prepared(raw);
        let defaults = source.flowchart_model().unwrap().edge_defaults.as_ref().unwrap();
        assert!(defaults.style.is_empty());
        assert_eq!(defaults.interpolate.as_deref(), Some("basis"));
        assert_eq!(stock_axis(raw, &source), None);
    }

    #[test]
    fn typed_author_paints_remain_authored_even_when_they_equal_stock_rgb() {
        let stock = "flowchart LR\nA[Owned] --> B[Owned]\n";
        assert_eq!(stock_axis(stock, &prepared(stock)), Some(0));
        for suffix in ["style A fill:#ECECFF\n", "style A color:#333\n",
            "classDef mine fill:#ECECFF\nclass A mine\n", "linkStyle 0 stroke:#333\n"] {
            assert_eq!(stock_axis(&format!("{stock}{suffix}"), &prepared(&format!("{stock}{suffix}"))), None, "{suffix}");
        }
        for config in [r#"{"theme":"default"}"#, r#"{"theme":"dark"}"#,
            r##"{"themeVariables":{"primaryColor":"#ECECFF"}}"##,
            r#"{"flowchart":{"htmlLabels":true}}"#] {
            let source = format!("%%{{init: {config}}}%%\n{stock}");
            assert_eq!(stock_axis(&source, &prepared(&source)), None, "{config}");
        }
    }
    #[test]
    fn unsupported_families_layouts_and_math_do_not_acquire_paint_authority() {
        for source in ["flowchart RL\nA --> B", "flowchart LR\nA",
            "flowchart LR\nA[\"$$x^2$$\"] --> B",
            "flowchart LR\nA -->|caption| B", "flowchart LR\nsubgraph G\nA --> B\nend",
            "sequenceDiagram\nA->>B: Hello"] {
            assert_eq!(stock_axis(source, &prepared(source)), None, "{source}");
        }
    }
    #[test]
    fn missing_captured_certificate_is_whole_original_and_hash_bound() {
        let source = "flowchart LR\nA[Owned] --> B[Owned]";
        let layout = render(source, OperationControl::new()).unwrap();
        let before = layout.svg.clone();
        let doc = merman_render::svg::CapturedPaintDocument::parse(&layout.svg).unwrap();
        let proof = plan(request(), source, Some(&prepared(source)), &layout.svg, &doc, &[], &OperationControl::new()).unwrap();
        assert_eq!(proof["status"], "original"); assert_eq!(proof["applied"], false);
        let hash: String = Sha256::digest(before.as_bytes()).iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(proof["svgSha256"], hash); assert_eq!(layout.svg, before);
        assert!(layout.reader_paint.is_none()); // Existing, unrequested API is unchanged.
    }

    #[test]
    fn unqualified_request_keeps_original_render_dimensions_and_semantics() {
        let source = "flowchart LR\nA[Draft] --> B[Review]";
        let original = render(source, OperationControl::new()).unwrap();
        let requested = render_captured_with_reader_paper(source, OperationControl::new(),
            None, None, None, None, None, None, Some(&request())).unwrap();
        assert_eq!(requested.svg, original.svg);
        assert_eq!((requested.width, requested.height), (original.width, original.height));
        assert_eq!(requested.semantic_graph, original.semantic_graph);
        assert_eq!(requested.raster_fonts_unused, original.raster_fonts_unused);
        assert_eq!(requested.reader_paint.as_ref().unwrap()["status"], "original");
        assert_eq!(requested.reader_paint.as_ref().unwrap()["applied"], false);
    }

    #[test]
    fn complete_stock_scene_is_planned_but_not_applied_and_any_unproved_paint_falls_back() {
        use super::super::paint_receipt_tests::{group, receipt};
        let control = OperationControl::new();
        let source = prepared("flowchart LR\nA[Owned] --> B[Owned]");
        let model = source.flowchart_model().unwrap();
        // Take CSS from the real ordinary emitter, then use the existing exact captured
        // glyph fixture. This exercises the real receipt/frame/stock-inventory chain;
        // it does not fabricate a successful inventory or mock a qualifier boolean.
        let ordinary = render("flowchart LR\nA[Owned] --> B[Owned]", control.clone()).unwrap();
        let original_doc = Document::parse(&ordinary.svg).unwrap();
        let css = original_doc.descendants().find(|n| n.has_tag_name("style")).unwrap().text().unwrap();
        let marker_id = "merman-merman-flowchart-document_flowchart-v2-pointEnd-margin";
        let marker = format!(r#"<marker id="{marker_id}" class="marker flowchart-v2" viewBox="0 0 11.5 14" refX="11.5" refY="7" markerUnits="userSpaceOnUse" markerWidth="10.5" markerHeight="14" orient="auto"><path d="M 0 0 L 11.5 7 L 0 14 z" class="arrowMarkerPath" style="stroke-width:0;stroke-dasharray:1, 0"/></marker>"#);
        let edge = format!(r#"<path class="edge-thickness-normal edge-pattern-solid edge-thickness-normal edge-pattern-solid flowchart-link" data-edge="true" data-et="edge" data-id="{}" data-look="neo" style="stroke-dasharray:5 1;stroke-dashoffset:0" marker-end="url(#{marker_id})" d="M36 20L59 20"/>"#, model.edges[0].id);
        let owner = |index, id, x| format!(r##"<g class="node default" id="merman-merman-flowchart-document-node-{index}" data-id="{id}" data-et="node" data-look="neo" transform="translate({x},20)"><rect class="basic label-container" x="-16" y="-12" width="32" height="24"/><g class="label" transform="translate(-10,-6)"><g class="merman-foreignobject-fallback" data-merman-foreignobject="fallback" data-merman-source-classes="label" style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:matrix(1 0 0 1 0 0)"><use href="#label{index}" x="0" y="0" style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none"/></g></g></g>"##);
        let defs = |index| format!(r#"<defs><g id="label{index}"><svg x="0" y="0" width="20" height="12" viewBox="0 0 20 12" preserveAspectRatio="none" style="overflow:visible;opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none;font-family:sans-serif;font-size:14px"><rect x="0" y="0" width="20" height="12" style="fill:none;stroke:none;opacity:0;display:inline;transform:none"/>{}</svg></g></defs>"#, group());
        let svg = format!(r#"<svg xmlns="http://www.w3.org/2000/svg" id="merman" class="flowchart" viewBox="0 0 100 50"><style>{css}</style><g>{marker}<g class="root"><g class="clusters"/><g class="edges edgePaths">{edge}</g><g class="edgeLabels"/><g class="nodes">{}{}</g></g></g>{}{}</svg>"#, owner(0,"A",20), owner(1,"B",75), defs(0), defs(1));
        let run = |bytes: &str, n: usize| {
            let doc = merman_render::svg::CapturedPaintDocument::parse(bytes).unwrap();
            let receipts: Vec<_> = (0..n).map(|_| receipt()).collect();
            plan(request(), "flowchart LR\nA[Owned] --> B[Owned]", Some(&source), bytes, &doc, &receipts, &control).unwrap()
        };
        let before = svg.clone();
        let proof = run(&svg, 2);
        assert_eq!(proof["status"], "planned", "{proof}");
        assert_eq!(proof["applied"], false);
        assert_eq!(proof["policy"], READER_PAINT_POLICY);
        assert_eq!(svg, before);
        assert_eq!(run(&svg, 1)["status"], "original");
        let doc = merman_render::svg::CapturedPaintDocument::parse(&svg).unwrap();
        let receipts = [receipt(), receipt()];
        let same = ReaderPaperRequest { paper:[128;3], ink:[128;3] };
        assert_eq!(plan(same, "flowchart LR\nA[Owned] --> B[Owned]", Some(&source),
            &svg, &doc, &receipts, &control).unwrap()["status"], "original");
        let authored = "flowchart LR\nA[Owned] --> B[Owned]\nstyle A fill:#ECECFF";
        assert_eq!(plan(request(), authored, Some(&prepared(authored)),
            &svg, &doc, &receipts, &control).unwrap()["status"], "original");
        for changed in [
            svg.replace("</svg></g></defs></svg>", "</svg></g></defs><rect width='100' height='50'/></svg>"),
            svg.replace("href=\"#label1\"", "href=\"#label0\""),
            svg.replace("<style>", "<style>/* unqualified */"),
            svg.replace("data-id=\"B\"", "data-id=\"A\""),
        ] {
            assert_ne!(changed, svg);
            let fallback = run(&changed, 2);
            assert_eq!(fallback["status"], "original");
            assert_eq!(fallback["applied"], false);
            assert_ne!(fallback["svgSha256"], proof["svgSha256"]);
        }
    }
}
