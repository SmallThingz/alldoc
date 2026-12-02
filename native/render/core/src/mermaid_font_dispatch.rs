//! Explicit captured-font Mermaid worker. No baseline or heuristic retry is admitted.
use alldoc_render::{captured_merman_measurer::CapturedMermaidMeasurer,diagram_font_plan::DiagramFontPlan};
use alldoc_merman_consumer::{Failure,FailureKind,SOURCE_BYTES};
use merman::{OperationControl,SvgEnvironment};
use merman::svg::{MeasurementProfileId,TextMeasurementProfileIdentity,TextMeasurementPolicy,TextMeasurementPhase};
use merman_render::{RenderResourcePolicy,ResourceLimitId};
use serde_json::{Value,json};
use std::{fs::{File,OpenOptions},io::{Read,Write},path::Path,sync::Arc};

fn failed(message:impl Into<String>)->Failure{Failure{kind:FailureKind::Renderer,message:message.into()}}
fn write_new(path:&Path,bytes:&[u8])->Result<(),Failure>{
    let mut file=OpenOptions::new().write(true).create_new(true).open(path).map_err(|e|failed(e.to_string()))?;
    file.write_all(bytes).map_err(|e|failed(e.to_string()))
}
const MAX_METADATA_BYTES: usize = 64 * 1024 + alldoc_render::diagram_font_plan::MAX_USAGE_BYTES;

// The qualified unconfigured Sequence stylesheet bounds the ordinary stroke and
// marker paint. Check the final SVG bytes so a changed cascade stays partial.
fn qualified_sequence_stylesheet(stylesheet: &[u8]) -> bool {
    use sha2::{Digest, Sha256};
    const SHA256: [u8; 32] = [
        0xbc, 0xa9, 0xf1, 0x33, 0x5a, 0x21, 0xb7, 0x2d, 0xb2, 0xf9, 0x2f, 0xa8, 0x7c, 0x71, 0xc4, 0x5e,
        0x8e, 0x39, 0xa3, 0xe7, 0xee, 0xee, 0xa1, 0x9f, 0x53, 0xbf, 0x11, 0xb3, 0x2e, 0x11, 0xb8, 0xac,
    ];
    if stylesheet.len() != 3565 { return false; }
    let digest: [u8; 32] = Sha256::digest(stylesheet).into();
    digest == SHA256
}

// The worker has already serialized a nonempty object. Omit this optional member
// when adding it would displace geometry or exceed the existing result limit.
fn append_raster_font_proof(encoded: &mut Vec<u8>) {
    const SUFFIX: &[u8] = br#","rasterFontsUnused":true}"#;
    if encoded.len() - 1 + SUFFIX.len() <= MAX_METADATA_BYTES {
        debug_assert_eq!(encoded.last(), Some(&b'}'));
        encoded.pop();
        encoded.extend_from_slice(SUFFIX);
    }
}

fn append_stock_treemap_strokes(encoded: &mut Vec<u8>, svg: &str, control: &OperationControl) -> Result<(), Failure> {
    use sha2::{Digest, Sha256};
    let mut hash = Sha256::new();
    for chunk in svg.as_bytes().chunks(SOURCE_BYTES) {
        control.checkpoint().map_err(|e| Failure { kind: FailureKind::Cancelled, message: e.to_string() })?;
        hash.update(chunk);
    }
    let proof = json!({"version":1,"svgSha256":sha256_hex(hash.finalize().into())});
    append_bounded_member(encoded, br#","stockTreemapLeafStrokes":"#, &proof);
    Ok(())
}

#[cfg(test)]
#[test]
fn treemap_strokes_bind_ordinary_and_selected_svg_independently() {
    for (base, svg, expected) in [
        (json!({"ok":true}), "<svg id=\"ordinary\"/>", "1dc4030628a0312717ca798ae0c7bd0612fcc8a58bd3a828225ef31bb80028e5"),
        (json!({"ok":true,"textGeometry":{"status":"unavailable"}}), "<svg id=\"selected\"/>", "af2e88b61c32850fa0706f9658d01b5fc738269dc67f5d346d2c9b1e9767c1ea"),
    ] {
        let mut bytes = serde_json::to_vec(&base).unwrap();
        append_stock_treemap_strokes(&mut bytes, svg, &OperationControl::new()).unwrap();
        let mut value: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(value.as_object_mut().unwrap().remove("stockTreemapLeafStrokes"), Some(json!({"version":1,"svgSha256":expected})));
        assert_eq!(value, base);
    }
}

#[cfg(test)]
mod raster_font_tests {
    use super::*;

    #[test]
    fn optional_proof_preserves_geometry_at_metadata_limit() {
        let geometry = json!({"version":1,"status":"complete"});
        let base = json!({"ok":true,"padding":"","textGeometry":geometry});
        let mut marked = base.clone();
        marked["rasterFontsUnused"] = json!(true);
        let available = MAX_METADATA_BYTES - serde_json::to_vec(&marked).unwrap().len();
        for extra in [0, 1] {
            let mut value = base.clone();
            value["padding"] = json!("x".repeat(available + extra));
            let original = serde_json::to_vec(&value).unwrap();
            let mut bytes = original.clone();
            append_raster_font_proof(&mut bytes);
            let output: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
            assert_eq!(output["textGeometry"], geometry);
            if extra == 0 {
                assert_eq!(bytes.len(), MAX_METADATA_BYTES);
                assert_eq!(output["rasterFontsUnused"], true);
            } else {
                assert_eq!(bytes, original);
            }
        }
    }
}

use crate::managed_dot::diagram_text_geometry::{TextGeometry,PaintFrame,LocalCluster,MAX_CLUSTERS,GeometryError};

fn observe_label(host: &CapturedMermaidMeasurer, geometry: &mut TextGeometry,
    receipt: &alldoc_merman_consumer::CapturedPaintReceipt, mut matrix: [f64; 6], view_box: [f64; 4],
    clip: Option<[f64; 4]>, control: &OperationControl) -> Result<(), Failure> {
    let [a,b,c,d,e,f]=matrix;
    matrix[4]=a*receipt.left+c*receipt.baseline+e;
    matrix[5]=b*receipt.left+d*receipt.baseline+f;
    let result=host.with_emitted_clusters(&receipt.paint,|clusters| {
        if clusters.len()>MAX_CLUSTERS {geometry.omit("resource_limit");return Ok(());}
        if clusters.iter().any(|cluster|cluster.level!=0){geometry.omit("unsupported_label_paint");return Ok(());}
        let rows:Vec<_>=clusters.iter().map(|cluster|LocalCluster {bytes:cluster.logical_range.clone(),
            x:cluster.x,advance:cluster.advance,ascent:cluster.ascent,descent:cluster.descent,rtl:false}).collect();
        geometry.accept_label_in_bounds(&receipt.paint.logical_text,&rows,PaintFrame{matrix,view_box},clip,||control.checkpoint().is_err())
    });
    match result {
        Some(Err(GeometryError::Cancelled))=>Err(Failure{kind:FailureKind::Cancelled,message:"Diagram selection cancelled".into()}),
        Some(Ok(()))=>Ok(()),
        _=>{geometry.omit("unsupported_label_paint");Ok(())}
    }
}

// The direct singleton result is already encoded. A larger optional owner inventory must
// fit together with the raster-font proof before replacing either its bytes or metadata.
fn try_wrapped_direct(metadata: &mut Value, encoded: &mut Vec<u8>, geometry: Value) -> bool {
    if geometry["status"] != "partial" || geometry["order"] != "PAINT_ORDER"
        || geometry["reasons"] != json!(["coverage_unverified"]) { return false; }
    let before = std::mem::replace(&mut metadata["textGeometry"], geometry);
    if let Ok(mut candidate) = serde_json::to_vec(metadata) {
        let body_bytes = candidate.len();
        append_raster_font_proof(&mut candidate);
        if candidate.len() > body_bytes {
            *encoded = candidate;
            return true;
        }
    }
    metadata["textGeometry"] = before;
    false
}

#[cfg(test)]
#[test]
fn wrapped_direct_inventory_retains_singletons_when_optional_raster_suffix_exceeds_budget() {
    let baseline = json!({"version":1,"status":"partial","order":"PAINT_ORDER","text":"Other"});
    let proposed = json!({"version":1,"status":"partial","order":"PAINT_ORDER","text":"Go Go",
        "reasons":["coverage_unverified"], "usecaseSoftWraps":{"version":1,"sourceSha256":"a".repeat(64),"separators":[2]}});
    let mut retained = json!({"textGeometry":baseline});
    let mut wire = serde_json::to_vec(&retained).unwrap();
    let original = wire.clone();
    assert!(!try_wrapped_direct(&mut retained, &mut wire, json!({"status":"unavailable"})));
    assert_eq!(wire, original);
    assert_eq!(retained["textGeometry"], baseline);
    let hard = json!({"version":1,"status":"partial","order":"PAINT_ORDER","text":"Go\nGo",
        "reasons":["coverage_unverified"]});
    for proposed in [proposed, hard] {
        let trial = json!({"pad":"","textGeometry":proposed});
        let mut trial_bytes = serde_json::to_vec(&trial).unwrap();
        append_raster_font_proof(&mut trial_bytes);
        let remaining = MAX_METADATA_BYTES - trial_bytes.len();
        for (padding, fits) in [(remaining,true),(remaining+1,false)] {
            let mut metadata = json!({"pad":"x".repeat(padding),"textGeometry":baseline});
            let mut encoded = serde_json::to_vec(&metadata).unwrap();
            let original = encoded.clone();
            assert_eq!(try_wrapped_direct(&mut metadata,&mut encoded,proposed.clone()),fits);
            if fits {
                assert_eq!(encoded.len(),MAX_METADATA_BYTES);
                let value: Value = serde_json::from_slice(&encoded).unwrap();
                assert_eq!(value["rasterFontsUnused"],true);
                assert_eq!(value["textGeometry"],proposed);
            } else {
                assert_eq!(encoded,original);
                assert_eq!(metadata["textGeometry"],baseline);
                append_raster_font_proof(&mut encoded);
                let value: Value=serde_json::from_slice(&encoded).unwrap();
                assert_eq!(value["rasterFontsUnused"],true);
                assert_eq!(value["textGeometry"],baseline);
            }
        }
    }
}

fn selection_source_sha256(source:&str)->String {
    use sha2::{Digest,Sha256};
    sha256_hex(Sha256::digest(source.as_bytes()).into())
}

fn sha256_hex(bytes: [u8; 32]) -> String {
    use std::fmt::Write;
    let mut digest=String::with_capacity(64);
    for b in bytes {write!(digest,"{b:02x}").expect("writing to String");}
    digest
}

fn append_viewport_selection(encoded: &mut Vec<u8>, proof: &alldoc_merman_consumer::ViewportLabelSelection,
    geometry: &TextGeometry, key: &[u8], order: &str, complete_when_clear: bool,
    er_inventory: Option<&alldoc_merman_consumer::ErCompleteLabelInventory>, source: Option<&str>) {
    if geometry.accepted_labels() != proof.expected_labels { return; }
    let geometry = geometry.value();
    if geometry["status"] != "partial" || geometry["order"] != order
        || geometry["reasons"] != json!(["coverage_unverified"]) { return; }
    let checks: Vec<_> = proof.checks.iter().map(|check| json!({"owner":check.owner,"bounds":check.bounds})).collect();
    let mut value = json!({"version":1,"geometry":geometry,"minVectorGap":proof.min_vector_gap,"checks":checks});
    if let Some(source) = source {
        value["sourceSha256"] = json!(selection_source_sha256(source));
    }
    if complete_when_clear { value["completeWhenClear"] = json!(true); }
    // The geometry writer already admitted every cluster atomically and applied
    // a valid permutation. Bind the complete claim to the entire typed stream.
    if let Some(inventory) = er_inventory
        && value["geometry"]["text"].as_str()==Some(inventory.text.as_str())
        && inventory.min_vector_gap.is_finite() && inventory.min_vector_gap>0. {
        value["completeWhenClear"] = json!(true);
        value["completeMinVectorGap"] = json!(inventory.min_vector_gap);
        if append_bounded_member(encoded, key, &value) { return; }
        // At the metadata limit preserve the already qualified partial sidecar.
        if let Some(fields) = value.as_object_mut() {
            fields.remove("completeWhenClear");
            fields.remove("completeMinVectorGap");
        }
    }
    append_bounded_member(encoded, key, &value);
}

#[cfg(test)]
#[test]
fn er_completion_requires_exact_geometry_and_preserves_the_partial_budget() {
    use alldoc_merman_consumer::{ErCompleteLabelInventory, LabelShadowCheck, ViewportLabelSelection};
    let mut geometry = TextGeometry::default();
    for (text, y) in [("A",10.),("r",40.),("B",70.)] {
        let cluster = LocalCluster { bytes: 0..1, x: 0., advance: 10., ascent: 2., descent: 2., rtl: false };
        let frame = PaintFrame { matrix: [1.,0.,0.,1.,10.,y], view_box: [0.,0.,100.,100.] };
        geometry.accept_label(text,&[cluster],frame,||false).unwrap();
    }
    geometry.apply_er_order(&[0,1,2], || Ok::<_,()>(())).unwrap();
    let proof = ViewportLabelSelection { expected_labels: 3, min_vector_gap: 4., checks: vec![
        LabelShadowCheck { owner: "merman-entity-B-1".into(), bounds: [0.1,0.08,0.2,0.12] },
        LabelShadowCheck { owner: "merman-entity-B-1".into(), bounds: [0.1,0.38,0.2,0.42] },
        LabelShadowCheck { owner: "merman-entity-A-0".into(), bounds: [0.1,0.38,0.2,0.42] },
    ] };
    let matches = ErCompleteLabelInventory { text: "A\nr\nB".into(), min_vector_gap: 1.5 };
    let wrong = ErCompleteLabelInventory { text: "A\nother\nB".into(), min_vector_gap: 1.5 };
    let packet = |padding: usize, complete: Option<&ErCompleteLabelInventory>| {
        let mut wire = serde_json::to_vec(&json!({"pad":"x".repeat(padding)})).unwrap();
        append_viewport_selection(&mut wire,&proof,&geometry,br#","erViewportSelection":"#,"ER_ORDER",false,complete,None);
        wire
    };
    let partial = packet(0,None);
    assert_eq!(packet(0,Some(&wrong)),partial);
    let result: Value = serde_json::from_slice(&packet(0,Some(&matches))).unwrap();
    let documented = &result["erViewportSelection"];
    assert_eq!(documented["completeWhenClear"],true);
    assert_eq!(documented["completeMinVectorGap"],1.5);
    assert_eq!(documented["geometry"]["status"],"partial");
    let padding = MAX_METADATA_BYTES-partial.len();
    assert_eq!(packet(padding,Some(&matches)),packet(padding,None));
    assert_eq!(packet(padding,None).len(),MAX_METADATA_BYTES);
}

fn append_configured_flow(encoded: &mut Vec<u8>, proof: &alldoc_merman_consumer::ConfiguredFlowInventory,
    source: &str, baseline: &Value, geometry: &mut TextGeometry, control: &OperationControl) -> Result<bool, Failure> {
    if baseline["status"] != "unavailable" || baseline["reasons"] != json!(["coverage_unverified","no_supported_visible_labels","unsupported_label_paint"]) { return Ok(false); }
    if !geometry.complete_clipped_inventory(&proof.rows, proof.min_gap, || control.checkpoint().map_err(|_| GeometryError::Cancelled))
        .map_err(|_| Failure {kind:FailureKind::Cancelled,message:"Diagram selection cancelled".into()})? { return Ok(false); }
    let geometry = geometry.value();
    if geometry["status"] != "available" || geometry["order"] != "PAINT_ORDER" { return Ok(false); }
    for cluster in geometry["clusters"].as_array().expect("available geometry contains clusters") {
        control.checkpoint().map_err(|error| Failure {kind:FailureKind::Cancelled,message:error.to_string()})?;
        let read = |k: &str| cluster[k].as_f64().map(|v| v as f32);
        if !read("left").zip(read("right")).is_some_and(|(l,r)| l < r) || !read("top").zip(read("bottom")).is_some_and(|(t,b)| t < b) {
            return Ok(false);
        }
    }
    Ok(append_bounded_member(encoded,br#","configuredFlowSelection":"#,
        &json!({"version":1,"sourceSha256":selection_source_sha256(source),"geometry":geometry})))
}

#[cfg(test)]
#[test]
fn configured_flow_member_is_complete_source_bound_budgeted_and_independent_of_baseline() {
    use alldoc_merman_consumer::ConfiguredFlowInventory;
    let source = "%%{init: {\"theme\":\"dark\"}}%%\nflowchart LR\nA --> B";
    let control = OperationControl::new();
    let mut proof = ConfiguredFlowInventory {
        rows: vec![("A".into(),[0.,0.,0.5,0.3]),("B".into(),[0.5,0.,1.,0.3])], min_gap: 3.,
    };
    let unavailable = json!({"status":"unavailable","reasons":["coverage_unverified","no_supported_visible_labels","unsupported_label_paint"]});
    let mut baseline = serde_json::to_vec(&json!({"textGeometry":unavailable,"rasterFontsUnused":true})).unwrap();
    let original = baseline.clone();
    let build = || {
        let mut g = TextGeometry::default();
        for (text,x) in [("A",10.),("B",65.)] {
            let c = LocalCluster { bytes:0..1, x:0., advance:15., ascent:2., descent:2., rtl:false };
            g.accept_label(text,&[c],PaintFrame{matrix:[1.,0.,0.,1.,x,15.],view_box:[0.,0.,100.,100.]},||false).unwrap();
        }
        g
    };
    for old in [json!({"status":"partial","reasons":["coverage_unverified"]}),
                json!({"status":"unavailable","reasons":["resource_limit"]})] {
        let mut bytes = serde_json::to_vec(&json!({"textGeometry":old})).unwrap();
        let before = bytes.clone();
        assert!(!append_configured_flow(&mut bytes,&proof,source,&old,&mut build(),&control).unwrap());
        assert_eq!(bytes,before);
    }
    assert!(append_configured_flow(&mut baseline,&proof,source,&unavailable,&mut build(),&control).unwrap());
    let decoded: Value = serde_json::from_slice(&baseline).unwrap();
    assert_eq!(decoded["textGeometry"]["status"],"unavailable");
    let section = &decoded["configuredFlowSelection"];
    assert_eq!(section["sourceSha256"],selection_source_sha256(source));
    assert_eq!(section["geometry"]["text"],"A\nB");
    assert_eq!(section["geometry"]["status"],"available");
    assert_eq!(section["geometry"]["minVectorGap"],3.);
    let mut full = serde_json::to_vec(&json!({"pad":"x".repeat(MAX_METADATA_BYTES-10)})).unwrap();
    let before = full.clone();
    assert!(!append_configured_flow(&mut full,&proof,source,&unavailable,&mut build(),&control).unwrap());
    assert_eq!(full,before);
    proof.rows[0].0 = "other".into();
    let mut retained = original.clone();
    assert!(!append_configured_flow(&mut retained,&proof,source,&unavailable,&mut build(),&control).unwrap());
    assert_eq!(retained,original);
    control.cancel();
    assert!(matches!(append_configured_flow(&mut retained,&proof,source,&unavailable,&mut build(),&control),Err(Failure{kind:FailureKind::Cancelled,..})));
}

fn append_flow_inventory(encoded: &mut Vec<u8>, proof: &alldoc_merman_consumer::ViewportLabelSelection,
    geometry: &serde_json::Value, accepted_labels: usize) {
    // attach_bounded may already have discarded an oversized baseline.
    if accepted_labels != proof.expected_labels || geometry["status"] != "partial"
        || geometry["order"] != "PAINT_ORDER" || geometry["reasons"] != json!(["coverage_unverified"]) { return; }
    let checks: Vec<_> = proof.checks.iter().map(|check| json!({"owner":check.owner,"bounds":check.bounds})).collect();
    let value = json!({"version":1,"minVectorGap":proof.min_vector_gap,"checks":checks});
    append_bounded_member(encoded, br#","flowViewportInventory":"#, &value);
}

fn append_owner_viewport(encoded: &mut Vec<u8>, proof: &alldoc_merman_consumer::KanbanLabelInventory,
    geometry: &serde_json::Value, key: &[u8], order: &str) {
    if proof.clips.len() != proof.order.len() || proof.clips.is_empty()
        || proof.paint_gap <= proof.min_vector_gap
        || geometry["status"] != "available" || geometry["order"] != order { return; }
    let checks: Vec<_> = proof.clips.iter().map(|check| json!({
        "owner":check.owner, "origin":check.origin, "bounds":check.bounds
    })).collect();
    let value = json!({"version":1,"minVectorGap":proof.paint_gap,"checks":checks});
    append_bounded_member(encoded, key, &value);
}

fn flow_math_section(proof: &alldoc_merman_consumer::InlineMathFlowSelection,
    baseline: &Value, accepted_plain: usize, source: &str) -> Option<Value> {
    use alldoc_merman_consumer::InlineMathRow;
    use sha2::{Digest,Sha256};
    if accepted_plain != proof.plain_count || proof.rows.len() != proof.viewport.expected_labels
        || baseline["order"] != "PAINT_ORDER" || baseline["status"] != "partial"
        || baseline["reasons"] != json!(["coverage_unverified"])
        || baseline["viewBox"] != json!(proof.view_box) { return None; }
    let plain = baseline["text"].as_str()?;
    let measured = baseline["clusters"].as_array()?;
    let mut plain_cursor = 0usize;
    let spans: Vec<_> = plain.split('\n').map(|part| {
        let first = plain_cursor;
        let last = first + part.encode_utf16().count();
        plain_cursor = last + 1;
        (part,first,last)
    }).collect();
    if spans.len() != accepted_plain { return None; }
    let [x,y,w,h] = proof.view_box;
    let mut text = String::new();
    let mut offset = 0;
    let mut clusters = Vec::new();
    let mut math_spans = Vec::new();
    for row in &proof.rows {
        if !text.is_empty() { text.push('\n'); offset += 1; }
        let first = offset;
        match row {
            InlineMathRow::Plain(index, expected) => {
                let &(part,start,end) = spans.get(*index)?;
                if part != expected { return None; }
                let mut cursor = start;
                for glyph in measured {
                    let a = usize::try_from(glyph["start"].as_u64()?).ok()?;
                    let b = usize::try_from(glyph["end"].as_u64()?).ok()?;
                    if b <= start || a >= end { continue; }
                    if cursor != a || b <= a || b > end { return None; }
                    let mut copy = glyph.clone();
                    copy["start"] = json!(offset+a-start);
                    copy["end"] = json!(offset+b-start);
                    clusters.push(copy);
                    cursor = b;
                }
                if cursor != end { return None; }
                text.push_str(part);
                offset += end - start;
            }
            InlineMathRow::Formula(formula) => {
                let groups: Vec<_> = formula.scripts.iter().map(|script| json!({"kind":"scripts", "start":script.start,
                    "baseEnd":script.base_end, "lowerEnd":script.lower_end, "end":script.end})).collect();
                let mut cursor = 0;
                for atom in &formula.glyphs {
                    if atom.start != cursor || atom.end <= atom.start { return None; }
                    let [l,t,r,b] = atom.bounds;
                    clusters.push(json!({"start":offset+atom.start, "end":offset+atom.end, "rtl":false,
                        "left":(l-x)/w,"top":(t-y)/h,"right":(r-x)/w,"bottom":(b-y)/h}));
                    cursor = atom.end;
                }
                if cursor == 0 || cursor != formula.text.encode_utf16().count() { return None; }
                text.push_str(&formula.text);
                offset += cursor;
                math_spans.push(json!({"start":first,"end":offset,"mathGroups":groups,"mathBreaks":formula.breaks}));
            }
        }
    }
    if clusters.len() > MAX_CLUSTERS || math_spans.is_empty() || math_spans.len() != proof.clips.len() { return None; }
    let checks: Vec<_> = proof.viewport.checks.iter().map(|c| json!({"owner":c.owner,"bounds":c.bounds})).collect();
    let clips: Vec<_> = proof.clips.iter().map(|c| json!({"owner":c.owner,"origin":c.origin,"bounds":c.bounds,"localBounds":c.local_bounds})).collect();
    let source_sha256: String = Sha256::digest(source.as_bytes()).iter().map(|byte| format!("{byte:02x}")).collect();
    Some(json!({"version":1,"completeWhenClear":true,"sourceSha256":source_sha256,
        "minVectorGap":proof.viewport.min_vector_gap,"checks":checks,"clips":clips,
        "geometry":{"version":1,"status":"partial","scope":"RENDERED_LABELS","order":"FLOW_MATH_ORDER",
            "reasons":["coverage_unverified"],"viewBox":proof.view_box,"text":text,"clusters":clusters,"mathSpans":math_spans}}))
}

fn append_bounded_member(encoded: &mut Vec<u8>, key: &[u8], value: &serde_json::Value) -> bool {
    let Ok(extra) = serde_json::to_vec(value) else { return false };
    if encoded.len() + key.len() + extra.len() > MAX_METADATA_BYTES { return false; }
    debug_assert_eq!(encoded.last(), Some(&b'}'));
    encoded.pop();
    encoded.extend_from_slice(key);
    encoded.extend_from_slice(&extra);
    encoded.push(b'}');
    true
}

#[cfg(test)]
#[test]
fn mixed_flow_receipt_preserves_two_formula_spans_and_requires_complete_plain_paint() {
    use alldoc_merman_consumer::{InlineMathFlowSelection,InlineMathGlyph,InlineMathReceipt,InlineMathRow,InlineMathScripts,ViewportLabelSelection};
    let formula = |occurrence: &str| InlineMathRow::Formula(InlineMathReceipt {
        occurrence:occurrence.into(),view_box:[0.,0.,1.,1.],body_digest:[0;32],text:"x2".into(),breaks:Vec::new(),
        glyphs:vec![InlineMathGlyph{start:0,end:1,bounds:[2.,2.,4.,6.],interior:[2.5,3.,3.,4.]},
                    InlineMathGlyph{start:1,end:2,bounds:[5.,1.,6.,3.],interior:[5.2,1.5,5.8,2.]}],
        scripts:vec![InlineMathScripts{start:0,base_end:1,lower_end:1,end:2}],
    });
    let mut proof = InlineMathFlowSelection { view_box:[0.,0.,100.,100.], plain_count:1,
        viewport:ViewportLabelSelection{expected_labels:3,min_vector_gap:3.,checks:Vec::new()},
        rows:vec![formula("flowchart/node-label/0"),formula("flowchart/edge-label/0"),InlineMathRow::Plain(0,"Done".into())],
        clips:Vec::new(),
    };
    let plain = |end| json!({"order":"PAINT_ORDER","status":"partial","reasons":["coverage_unverified"],
        "viewBox":proof.view_box,"text":"Done","clusters":[{"start":0,"end":end} ]});
    let source = "flowchart LR\n";
    assert!(flow_math_section(&proof,&plain(4),1,source).is_none());
    for owner in ["merman-prepared-math-1","merman-prepared-math-0"] {
        proof.clips.push(alldoc_merman_consumer::InlineMathClip { owner:owner.into(),origin:[0.1,0.1],bounds:[0.2,0.2,0.3,0.3],local_bounds:[0.1,0.1,0.2,0.2] });
    }
    let output = flow_math_section(&proof,&plain(4),1,source).unwrap();
    let geometry = &output["geometry"];
    assert_eq!(output["sourceSha256"],"0388d4f73d3ef2992a8ab9ea5acea6194aabde83d6b9653d67023b00fadefdcd");
    assert_eq!(geometry["text"],"x2\nx2\nDone");
    let script = json!({"kind":"scripts","start":0,"baseEnd":1,"lowerEnd":1,"end":2});
    assert_eq!(geometry["mathSpans"],json!([
        {"start":0,"end":2,"mathGroups":[script.clone()],"mathBreaks":[]},
        {"start":3,"end":5,"mathGroups":[script],"mathBreaks":[]}
    ]));
    assert_eq!(geometry["clusters"][4]["start"],6);
    assert_eq!(geometry["clusters"][4]["end"],10);
    assert!(flow_math_section(&proof,&plain(3),1,source).is_none());
    assert!(flow_math_section(&proof,&plain(4),0,source).is_none());
}

pub fn run()->i32{
    let args:Vec<_>=std::env::args_os().collect();
    if args.len()!=5||args[1]!="--mermaid-with-font-plan"{return 2;}
    let svg_path=Path::new(&args[3]);let result_path=Path::new(&args[4]);
    if svg_path.exists()||result_path.exists(){eprintln!("Native diagram output already exists");return 2;}
    let result=(||->Result<_,Failure>{
        for name in ["ALLDOC_FONT_MANIFEST","ALLDOC_FONT_GENERATION","ALLDOC_DIAGRAM_FONT_PLAN"]{
            if std::env::var_os(name).is_none(){return Err(failed("Captured-font Mermaid requires an immutable font plan"));}
        }
        alldoc_render::fonts::configure_worker().map_err(failed)?;
        let plan=Arc::new(DiagramFontPlan::from_worker_environment().map_err(failed)?);
        let mut source=Vec::new();
        File::open(&args[2]).and_then(|file|file.take((SOURCE_BYTES+1) as u64).read_to_end(&mut source)).map_err(|e|failed(e.to_string()))?;
        if source.len()>SOURCE_BYTES{return Err(failed("Diagram source exceeds the 64 KiB reading limit"));}
        let source=std::str::from_utf8(&source).map_err(|_|failed("Diagram source is not valid UTF-8"))?;
        // One command byte per path element makes the existing SVG byte limit a
        // conservative element allowance. The renderer still enforces full output bytes.
        let path_budget=RenderResourcePolicy::default().value(ResourceLimitId::MaxSvgBytes)
            .ok_or_else(||failed("Captured-font paint requires the normal SVG output budget"))?;
        let host=Arc::new(CapturedMermaidMeasurer::new(Arc::clone(&plan),path_budget));
        let identity=TextMeasurementProfileIdentity::new(MeasurementProfileId::new("alldoc-word-captured-fonts")
            .map_err(|e|failed(e.to_string()))?,format!("1:{}",plan.fingerprint())).map_err(|e|failed(e.to_string()))?;
        let policy=TextMeasurementPolicy::host_display(identity,host.clone(),TextMeasurementPhase::ALL);
        let mut environment=SvgEnvironment::deterministic().with_compiled_math_renderer().with_text_measurement_policy(policy);
        let white = std::env::var_os("ALLDOC_DIAGRAM_WHITE_RASTER").as_deref()==Some(std::ffi::OsStr::new("1"));
        if white {
            environment=environment.with_white_raster_background();
        }
        // Producer-only optional request. Unsupported input keeps the entire original output.
        // The reader must not darken the canvas merely because a plan is returned.
        let reader_paper = std::env::var("ALLDOC_DIAGRAM_READER_PAINT").ok()
            .and_then(|raw| alldoc_merman_consumer::ReaderPaperRequest::from_json(&raw));
        let selected=std::env::var_os("ALLDOC_DIAGRAM_SELECTION").as_deref()==Some(std::ffi::OsStr::new("1"));
        let control=OperationControl::new();
        let mut geometry=TextGeometry::default();
        let mut viewport_geometry=TextGeometry::default();
        let mut wrapped_outputs:Option<(TextGeometry,TextGeometry)>=None;
        let mut wrapped_source_hash=None;
        let mut wrapped_singletons_fit=true;
        let mut configured_mindmap_source = None;
        let layout=if selected {
            let inline_math = white.then(|| Arc::new(std::sync::Mutex::new(alldoc_merman_consumer::InlineMathReceipts::new(crate::markdown_math::MAX_SELECTION_WORK))));
            if let Some(receipts) = inline_math.as_ref() {
                let receipts = Arc::clone(receipts);
                let probe_control = control.clone();
                environment = environment.with_prepared_math_selection_observer(Arc::new(move |owner, source_bytes, ast, layout, display, svg| {
                    if (owner.starts_with("flowchart/node-label/") || owner.starts_with("flowchart/edge-label/"))
                        && probe_control.checkpoint().is_ok() && let Ok(mut receipts) = receipts.lock() {
                        receipts.observe(|work| crate::markdown_math::observe_inline_formula(
                            owner,source_bytes,ast,layout,display,svg,work,&probe_control));
                    }
                }));
            }
            let mut observe = |receipt: &alldoc_merman_consumer::CapturedPaintReceipt, matrix, view_box, clip|
                observe_label(&host, &mut geometry, receipt, matrix, view_box, clip, &control);
            let mut observe_viewport = |receipt: &alldoc_merman_consumer::CapturedPaintReceipt, matrix, view_box|
                observe_label(&host, &mut viewport_geometry, receipt, matrix, view_box, None, &control);
            let mut observe_owner=|owner:alldoc_merman_consumer::UsecasePaintOwner<'_>| {
                let (direct,conditional)=wrapped_outputs.get_or_insert_with(Default::default);
                let digest=wrapped_source_hash.get_or_insert_with(||selection_source_sha256(source));
                let mut draft=TextGeometry::default();
                for receipt in owner.receipts {
                    observe_label(&host,&mut draft,receipt,owner.matrix,owner.view_box,Some(owner.clip),&control)?;
                }
                let mut append=|target:&mut TextGeometry| target.commit_usecase_owner(&draft,owner.text,owner.spans,digest,
                    ||control.checkpoint().map_err(|_|GeometryError::Cancelled)).map_err(|_|Failure {
                        kind:FailureKind::Cancelled,message:"Diagram selection cancelled".into()});
                if owner.direct && !append(direct)? && owner.receipts.len()==1 {wrapped_singletons_fit=false;}
                if owner.conditional {append(conditional)?;}
                Ok(())
            };
            let layout = alldoc_merman_consumer::render_with_grouped_selection_and_reader_paper(source, control.clone(),
                environment, host.as_ref(), &mut observe, &mut observe_viewport, inline_math.as_deref(), &mut observe_owner, reader_paper.as_ref())?;
            if let Some(proof) = &layout.mindmap_inventory
                && viewport_geometry.complete_clipped_inventory(&proof.rows, proof.viewport.min_vector_gap, || control.checkpoint().map_err(|_| GeometryError::Cancelled))
                    .map_err(|_| Failure{kind:FailureKind::Cancelled,message:"Diagram selection cancelled".into()})? {
                geometry = std::mem::take(&mut viewport_geometry);
                configured_mindmap_source = proof.configured.then_some(source);
            }
            if let Some(order) = &layout.sequence_reading_order {
                geometry.apply_sequence_order(order, || control.checkpoint()).map_err(|error| Failure {
                    kind: FailureKind::Cancelled, message: error.to_string(),
                })?;
            }
            if let Some(proof) = &layout.er_viewport_selection {
                viewport_geometry.apply_er_order(&proof.reading_order, || control.checkpoint()).map_err(|error| Failure {
                    kind: FailureKind::Cancelled, message: error.to_string(),
                })?;
            }
            if let Some(proof) = &layout.state_viewport_selection {
                viewport_geometry.apply_state_order(&proof.reading_order, || control.checkpoint()).map_err(|error| Failure {
                    kind: FailureKind::Cancelled, message: error.to_string(),
                })?;
            }
            if let Some((order, gap)) = &layout.gantt_inventory {
                if white {
                    geometry.apply_gantt_inventory(order, *gap, || control.checkpoint()).map_err(|error| Failure {
                        kind: FailureKind::Cancelled, message: error.to_string(),
                    })?;
                } else {
                    // The verified axis and section ink requires the reader's opaque white backdrop.
                    geometry = TextGeometry::default();
                }
            }
            if let Some((order, gap)) = &layout.pie_inventory {
                geometry.apply_pie_inventory(order, *gap, || control.checkpoint()).map_err(|error| Failure {
                    kind: FailureKind::Cancelled, message: error.to_string(),
                })?;
            }
            if let Some(proof) = &layout.kanban_inventory {
                geometry.apply_kanban_inventory(&proof.order, proof.min_vector_gap, || control.checkpoint()).map_err(|error| Failure {
                    kind: FailureKind::Cancelled, message: error.to_string(),
                })?;
            }
            layout
        }else{alldoc_merman_consumer::render_with_reader_paper(source,control.clone(),environment,host.as_ref(),reader_paper.as_ref())?};
        host.check_failure().map_err(|e|failed(e.message()))?;
        let usage=plan.checked_usage().map_err(failed)?;
        let mut metadata=json!({"ok":true,"width":layout.width,"height":layout.height,
            "semanticGraph":layout.semantic_graph,"fontUsage":usage});
        if configured_mindmap_source.is_some() && layout.raster_fonts_unused { metadata["rasterFontsUnused"] = json!(true); }
        let mut encoded=if selected {
            use alldoc_merman_consumer::TimelineSelection;
            match layout.timeline_selection {
                Some(TimelineSelection::Complete) => geometry.complete_label_inventory(),
                Some(TimelineSelection::MissingPaint) => geometry.omit("unsupported_or_unverified_label"),
                Some(TimelineSelection::FrameFailure) => geometry.omit("unsupported_label_paint"),
                Some(TimelineSelection::ResourceLimit) => geometry.omit("resource_limit"),
                None => {}
            }
            if let Some(proof) = &layout.sequence_label_inventory
                && layout.svg.as_bytes().get(proof.stylesheet.clone()).is_some_and(qualified_sequence_stylesheet) {
                geometry.complete_sequence_label_inventory(proof.labels);
            }
            if geometry.accepted_labels()==0 {geometry.omit("unsupported_label_paint");}
            geometry.attach_with_mindmap_source(&mut metadata, configured_mindmap_source).map_err(|_|failed("Diagram selection metadata exceeds its reading limit"))?
        }else{serde_json::to_vec(&metadata).map_err(|e|failed(e.to_string()))?};
        let mut wrapped_font_proof=false;
        if let Some((direct,conditional))=wrapped_outputs {
            viewport_geometry=conditional;
            if wrapped_singletons_fit && direct.has_usecase_multiline_owner() && direct.accepted_labels()>=geometry.accepted_labels() {
                if try_wrapped_direct(&mut metadata,&mut encoded,direct.value()) {
                    geometry=direct;
                    wrapped_font_proof=true;
                }
            }
        }
        if encoded.len()>MAX_METADATA_BYTES{
            return Err(failed("Diagram metadata exceeds its reading limit"));
        }
        if layout.raster_fonts_unused {
            if configured_mindmap_source.is_none() && !wrapped_font_proof { append_raster_font_proof(&mut encoded); }
            if let Some(proof) = &layout.kanban_inventory {
                append_owner_viewport(&mut encoded, proof, &metadata["textGeometry"], br#","kanbanViewportSelection":"#, "KANBAN_ORDER");
            }
            if let Some(proof) = &layout.mindmap_inventory {
                append_owner_viewport(&mut encoded, &proof.viewport, &metadata["textGeometry"], br#","mindmapViewportSelection":"#, "PAINT_ORDER");
            }
            if let Some(proof) = &layout.configured_flow {
                append_configured_flow(&mut encoded, proof, source, &metadata["textGeometry"], &mut viewport_geometry, &control)?;
            }
            if let Some(proof) = &layout.flow_viewport_inventory {
                append_flow_inventory(&mut encoded, proof, &metadata["textGeometry"], geometry.accepted_labels());
            }
            if let Some(proof) = &layout.inline_math_flow
                && let Some(section) = flow_math_section(proof,&metadata["textGeometry"],geometry.accepted_labels(),source) {
                append_bounded_member(&mut encoded, br#","flowMathViewportSelection":"#, &section);
            }
            if let Some(proof) = &layout.usecase_viewport_selection
                && geometry.accepted_labels()>0 && metadata["textGeometry"]["reasons"]==json!(["coverage_unverified"]) {
                if proof.already_clipped || viewport_geometry.intersect_owned_clips(&proof.clips,||control.checkpoint().map_err(|_|GeometryError::Cancelled))
                    .map_err(|_|Failure {kind:FailureKind::Cancelled,message:"Diagram selection cancelled".into()})? {
                    append_viewport_selection(&mut encoded,&proof.viewport,&viewport_geometry,br#","usecaseViewportSelection":"#,"PAINT_ORDER",false,None,Some(source));
                }
            }
            if let Some(proof) = &layout.class_viewport_selection {
                append_viewport_selection(&mut encoded, proof, &viewport_geometry,
                    br#","classViewportSelection":"#, "PAINT_ORDER", false, None,None);
            }
            if let Some(proof) = &layout.er_viewport_selection {
                append_viewport_selection(&mut encoded, &proof.proof, &viewport_geometry,
                    br#","erViewportSelection":"#, "ER_ORDER", false, if white { proof.complete.as_ref() } else { None },None);
            }
            if let Some(proof) = &layout.state_viewport_selection {
                append_viewport_selection(&mut encoded, &proof.proof, &viewport_geometry,
                    br#","stateViewportSelection":"#, "STATE_ORDER", true, None,None);
            }
        }
        if white && layout.stock_treemap_leaf_strokes {
            append_stock_treemap_strokes(&mut encoded, &layout.svg, &control)?;
        }
        // Optional plan may be omitted at the existing metadata limit. Never displace
        // geometry or other certificates; absence requires full Original fallback.
        if let Some(proof) = &layout.reader_paint {
            append_bounded_member(&mut encoded, br#","readerPaint":"#, proof);
        }
        Ok((layout.svg,encoded))
    })();
    match result{
        Ok((svg,encoded))=>match write_new(svg_path,svg.as_bytes()).and_then(|_|write_new(result_path,&encoded)){
            Ok(())=>0,Err(error)=>{eprintln!("{error}");2}
        },
        Err(error)=>{
            let is_source=error.kind==FailureKind::Source;
            let message:String=error.message.chars().take(2048).collect();
            let metadata=json!({"ok":false,"errorKind":if is_source{"source"}else{"renderer"},"error":message});
            if let Err(error)=write_new(result_path,metadata.to_string().as_bytes()){eprintln!("{error}");}
            if is_source{1}else{2}
        }
    }
}

#[cfg(test)]
#[test]
fn reader_plan_cannot_displace_existing_copy_geometry_at_metadata_limit() {
    let proof = json!({"version":1,"status":"original","applied":false});
    let mut full = vec![b' '; MAX_METADATA_BYTES - 2];
    full.insert(0, b'{'); full.push(b'}');
    let before = full.clone();
    assert!(!append_bounded_member(&mut full, br#","readerPaint":"#, &proof));
    assert_eq!(full, before);
    let geometry = json!({"version":1,"status":"partial","text":"A😀B","clusters":[{"start":1,"end":3}]});
    let mut ordinary = serde_json::to_vec(&json!({"textGeometry":geometry})).unwrap();
    assert!(append_bounded_member(&mut ordinary, br#","readerPaint":"#, &proof));
    let decoded: Value = serde_json::from_slice(&ordinary).unwrap();
    assert_eq!(decoded["textGeometry"], geometry);
    assert_eq!(decoded["readerPaint"], proof);
}
