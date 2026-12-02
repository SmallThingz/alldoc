// Staged shared-worker branch. Final linkage must use the selected managed DOT backend,
// its complete archive/rescan contract and --wrap=gv_fopen; this is not a standalone fallback.
#[path="diagram_text_geometry.rs"] pub(crate) mod diagram_text_geometry;
#[path="dot_selection_receipts.rs"] mod dot_selection_receipts;
#[path="dot_census.rs"] mod dot_census;
#[path="dot_selection_svg.rs"] mod dot_selection_svg;
#[path="dot_selection_paint.rs"] mod dot_selection_paint;
#[path="dot_selection_publish.rs"] mod dot_selection_publish;
use alldoc_render::diagram_font_plan::DiagramFontPlan;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::ffi::CString;
use std::fmt::Write as _;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::os::raw::{c_char, c_int, c_void};
use std::os::unix::ffi::OsStrExt;
use std::path::Path;

const BASE_METADATA_BYTES: usize = 64 * 1024;
const FONT_USAGE_BYTES: usize = alldoc_render::diagram_font_plan::MAX_USAGE_BYTES;
const COMPLETE_METADATA_BYTES: usize = BASE_METADATA_BYTES + FONT_USAGE_BYTES;
const READER_PAINT_ENV: &str = "ALLDOC_DIAGRAM_READER_PAINT";
const READER_PAINT_SVG_BYTES: usize = 256 * 1024;
const READER_PAINT_SLOTS: usize = 192;
const STOCK_INK: &str = "#20232a";
const SVG_NAMESPACE: &str = "http://www.w3.org/2000/svg";
const XML_NAMESPACE: &str = "http://www.w3.org/XML/1998/namespace";

unsafe extern "C" {
    fn alldoc_dot_main_with_font_plan(argc: c_int, argv: *mut *mut c_char,
        plan: *const c_void) -> c_int;
}

#[derive(Clone, Copy)]
struct ReaderPaperRequest {
    paper: [u8; 3],
    ink: [u8; 3],
}

impl ReaderPaperRequest {
    fn parse(wire: &str) -> Option<Self> {
        fn rgb(channels: &Value) -> Option<[u8; 3]> {
            let [r, g, b] = channels.as_array()?.as_slice() else { return None };
            let byte = |value: &Value| u8::try_from(value.as_u64()?).ok();
            Some([byte(r)?, byte(g)?, byte(b)?])
        }
        // The managed launcher writes literal property names. Reject escapes and
        // duplicate keys before Value parsing can collapse an ambiguous request.
        if wire.len() > 256 || wire.contains('\\') ||
            [r#""version""#, r#""paper""#, r#""ink""#]
                .iter().any(|key| wire.matches(*key).count() != 1) { return None; }
        let value: Value = serde_json::from_str(wire).ok()?;
        let object = value.as_object()?;
        if object.len() != 3 || object.get("version")?.as_u64()? != 1 { return None; }
        Some(Self { paper: rgb(object.get("paper")?)?, ink: rgb(object.get("ink")?)? })
    }

    fn has_dark_contrast(self) -> bool {
        fn luminance(rgb: [u8; 3]) -> f64 {
            let [r, g, b] = rgb.map(|value| {
                let component = f64::from(value) / 255.0;
                if component <= 0.04045 { component / 12.92 }
                else { ((component + 0.055) / 1.055).powf(2.4) }
            });
            0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        (luminance(self.ink) + 0.05) / (luminance(self.paper) + 0.05) >= 4.5
    }
}

// Only inspect explicit fill and stroke values in the closed stock SVG shape.
// The cgraph provenance gate is separate: matching RGB alone never admits paint.
fn stock_ink_offsets(svg: &str) -> Option<Vec<usize>> {
    if svg.len() > READER_PAINT_SVG_BYTES { return None; }
    let options = roxmltree::ParsingOptions { nodes_limit: 4096, ..Default::default() };
    let document = roxmltree::Document::parse_with_options(svg, options).ok()?;
    let root = document.root_element();
    let mut top = root.children().filter(roxmltree::Node::is_element);
    let graph = top.next()?;
    if top.next().is_some() || !graph.has_tag_name((SVG_NAMESPACE, "g")) ||
        graph.attribute("class") != Some("graph") { return None; }

    let mut offsets = Vec::new();
    for node in root.descendants().filter(roxmltree::Node::is_element) {
        let tag = node.tag_name();
        if tag.namespace() != Some(SVG_NAMESPACE) { return None; }
        let name = tag.name();
        let parent = node.parent()?;
        let allowed: &[&str] = match name {
            "svg" if node == root => &["viewBox", "width", "height"],
            "g" if node == graph => &["id", "class", "transform"],
            "g" if parent == graph && matches!(node.attribute("class"), Some("node" | "edge")) => &["id", "class"],
            "title" if parent.has_tag_name((SVG_NAMESPACE, "g")) => &[],
            _ if !parent.has_tag_name((SVG_NAMESPACE, "g")) => return None,
            "ellipse" => &["cx", "cy", "rx", "ry"],
            "polygon" | "polyline" => &["points"],
            "path" => &["d", "transform", "fill-opacity"],
            "text" => &["x", "y", "text-anchor", "font-family", "font-weight",
                "font-style", "font-stretch", "font-size"],
            _ => return None,
        };
        let paints = matches!(name, "ellipse" | "polygon" | "polyline" | "path" | "text");
        if paints && (node.attribute("fill").is_none() ||
            name != "text" && node.attribute("stroke").is_none()) { return None; }
        for attr in node.attributes() {
            if attr.namespace().is_some() {
                if name == "text" && attr.namespace() == Some(XML_NAMESPACE) &&
                    attr.name() == "space" && attr.value() == "preserve" { continue; }
                return None;
            }
            if paints && matches!(attr.name(), "fill" | "stroke") {
                match attr.value() {
                    STOCK_INK => {
                        let range = attr.range_value();
                        if offsets.len() == READER_PAINT_SLOTS || svg.get(range.clone()) != Some(STOCK_INK) {
                            return None;
                        }
                        offsets.push(range.start);
                    }
                    "none" if name != "text" || attr.name() == "stroke" => {},
                    _ => return None,
                }
            } else if !allowed.contains(&attr.name()) ||
                attr.name() == "fill-opacity" && attr.value() != "1" {
                return None;
            }
        }
    }
    offsets.sort_unstable();
    (!offsets.is_empty()).then_some(offsets)
}

fn reader_paint_result(svg: &str, request: ReaderPaperRequest, stock_defaults: bool) -> Value {
    let mut digest = String::with_capacity(64);
    for byte in Sha256::digest(svg.as_bytes()) {
        write!(&mut digest, "{byte:02x}").expect("writing to String");
    }
    let mut paint = json!({
        "version": 1, "status": "original", "applied": false,
        "backend": "graphviz", "policy": "generated-stock-dot-opaque-v1",
        "paper": request.paper, "ink": request.ink, "svgSha256": digest
    });
    if stock_defaults && request.has_dark_contrast()
        && let Some(offsets) = stock_ink_offsets(svg)
    {
        paint["status"] = json!("planned");
        paint["stockInkOffsets"] = json!(offsets);
    }
    paint
}

fn attach_reader_paint(
    path: &Path, result: &mut Value, request: ReaderPaperRequest, stock_defaults: bool,
) -> Option<Vec<u8>> {
    let mut svg = String::new();
    fs::File::open(path).ok()?.take((READER_PAINT_SVG_BYTES + 1) as u64)
        .read_to_string(&mut svg).ok()?;
    if svg.len() > READER_PAINT_SVG_BYTES { return None; }
    // The existing selection owner may have replaced text with outlines.
    // Bind the plan to the exact final bytes, never to a precursor SVG.
    result["readerPaint"] = reader_paint_result(&svg, request, stock_defaults);
    let bytes = serde_json::to_vec(result).ok()?;
    (bytes.len() <= COMPLETE_METADATA_BYTES).then_some(bytes)
}

/// The common CLI calls this only for --dot; all document and Mermaid argument shapes stay unchanged.
/// The plan is borrowed by C until layout, graph and span cleanup have completed synchronously.
pub fn run_managed_dot() -> i32 {
    let args: Vec<_> = std::env::args_os().collect();
    if args.len() != 5 || args[1] != "--dot" {
        eprintln!("Expected --dot INPUT_UTF8 OUTPUT_SVG OUTPUT_JSON");
        return 2;
    }
    let result_path = Path::new(&args[4]);
    let run = || -> Result<i32, String> {
        alldoc_render::fonts::configure_worker()?;
        let plan = DiagramFontPlan::from_worker_environment()?;
        let argv: Vec<CString> = args.iter().map(|value| CString::new(value.as_bytes())
            .map_err(|_| "A diagram argument contains a NUL byte".to_string())).collect::<Result<_, _>>()?;
        let mut pointers: Vec<*mut c_char> = argv.iter().map(|value| value.as_ptr().cast_mut()).collect();
        pointers.push(std::ptr::null_mut());
        let reader_paper = std::env::var(READER_PAINT_ENV).ok().as_deref().and_then(ReaderPaperRequest::parse);
        let requested = std::env::var_os("ALLDOC_DIAGRAM_SELECTION").as_deref() == Some(std::ffi::OsStr::new("1"));
        let mut receipts = requested.then(dot_selection_receipts::Receipts::default);
        let exit = match receipts.as_mut() {
            Some(selected) => selected.run(argv.len() as c_int, pointers.as_mut_ptr(), &plan),
            None => unsafe { alldoc_dot_main_with_font_plan(argv.len() as c_int, pointers.as_mut_ptr(),
                (&plan as *const DiagramFontPlan).cast()) },
        };
        if exit != 0 { return Ok(exit); }
        // C returned success only after releasing its graph and exact face loans. Read its owned
        // terminal metadata, add observations from this same plan, then publish before process exit.
        let mut bytes = Vec::new();
        fs::File::open(result_path).map_err(|e| e.to_string())?
            .take((BASE_METADATA_BYTES + 1) as u64).read_to_end(&mut bytes).map_err(|e| e.to_string())?;
        if bytes.is_empty() || bytes.len() > BASE_METADATA_BYTES { return Err("DOT metadata exceeds its reading limit".into()); }
        let mut result: Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        let object = result.as_object_mut().ok_or("DOT metadata must be an object")?;
        if object.get("ok") != Some(&Value::Bool(true)) || object.contains_key("fontUsage") {
            return Err("DOT metadata disagrees with its successful exit".into());
        }
        let stock_defaults = object.remove("dotStockReaderPaint") == Some(Value::Bool(true));
        let usage = plan.checked_usage()?;
        if serde_json::to_vec(&usage).map_err(|e| e.to_string())?.len() > FONT_USAGE_BYTES {
            return Err("Diagram font observations exceed their reading limit".into());
        }
        object.insert("fontUsage".into(), usage);
        let mut encoded = match receipts {
            Some(receipts) => dot_selection_publish::encode(Path::new(&args[3]), &receipts, &mut result)
                .map_err(|_| "Diagram selection metadata exceeds its reading limit".to_string())?,
            None => serde_json::to_vec(&result).map_err(|e| e.to_string())?,
        };
        if let Some(request) = reader_paper
            && let Some(with_paint) = attach_reader_paint(Path::new(&args[3]), &mut result, request, stock_defaults)
        {
            encoded = with_paint;
        }
        if encoded.len() > COMPLETE_METADATA_BYTES { return Err("Diagram metadata exceeds its reading limit".into()); }
        let staging = result_path.with_extension("font-result.json");
        let mut output = OpenOptions::new().write(true).create_new(true).open(&staging).map_err(|e| e.to_string())?;
        output.write_all(&encoded).map_err(|e| e.to_string())?;
        drop(output);
        fs::rename(staging, result_path).map_err(|e| e.to_string())?;
        Ok(0)
    };
    match run() {
        Ok(exit) => exit,
        Err(error) => {
            eprintln!("{error}");
            // Before C admission the path is fresh. After its successful output, leave that exact
            // owned result intact on error; nonzero exit prevents app publication in either case.
            if let Ok(mut output) = OpenOptions::new().write(true).create_new(true).open(result_path) {
                let bounded: String = error.chars().take(4096).collect();
                let _ = write!(output, "{}", json!({"ok":false,"errorKind":"renderer","error":bounded}));
            }
            2
        }
    }
}

#[cfg(test)]
mod reader_paint_tests {
    use super::*;

    const REQUEST: &str = r#"{"version":1,"paper":[18,19,20],"ink":[238,238,238]}"#;
    const STOCK_SVG: &str = r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 54 36" width="54" height="36"><g id="graph" class="graph" transform="scale(1 1) rotate(0) translate(0 36)"><g id="node" class="node"><title>Ω #20232a</title><ellipse fill="none" stroke="#20232a" cx="27" cy="-18" rx="26" ry="17"></ellipse><text xml:space="preserve" x="27" y="-16" font-family="alldoc-font" font-size="14" fill="#20232a">Ω #20232a</text></g></g></svg>"##;

    #[test]
    fn reader_paper_request_requires_known_version_and_opaque_rgb_triplets() {
        let request = ReaderPaperRequest::parse(REQUEST).unwrap();
        assert_eq!(request.paper, [18, 19, 20]);
        assert_eq!(request.ink, [238, 238, 238]);
        for invalid in [
            r#"{"version":2,"paper":[0,0,0],"ink":[255,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0,255],"ink":[255,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0],"ink":[256,0,0]}"#,
            r#"{"version":1,"paper":[-1,0,0],"ink":[255,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0],"ink":[255,255,255],"extra":true}"#,
            r#"{"version":2,"version":1,"paper":[0,0,0],"ink":[255,255,255]}"#,
            r#"{"version":1,"paper":[0,0,0],"\u0069nk":[255,255,255]}"#,
        ] {
            assert!(ReaderPaperRequest::parse(invalid).is_none(), "{invalid}");
        }
        assert!(ReaderPaperRequest::parse(&(" ".repeat(256) + REQUEST)).is_none());
    }

    #[test]
    fn stock_plan_binds_exact_final_bytes_and_excludes_literal_label_matches() {
        let request = ReaderPaperRequest::parse(REQUEST).unwrap();
        let result = reader_paint_result(STOCK_SVG, request, true);
        assert_eq!(result["status"], "planned");
        assert_eq!(result["applied"], false);
        assert_eq!(result["svgSha256"], "9b5fa1df8e605a033bca8681df1be5378bef3f4ec4ada8b42d5806ee945178d2");
        assert_eq!(result["stockInkOffsets"], json!([
            STOCK_SVG.find("stroke=\"#20232a").unwrap() + "stroke=\"".len(),
            STOCK_SVG.find("fill=\"#20232a").unwrap() + "fill=\"".len()
        ]));
        let selected = STOCK_SVG.replace(
            r##"<text xml:space="preserve" x="27" y="-16" font-family="alldoc-font" font-size="14" fill="#20232a">Ω #20232a</text>"##,
            r##"<path fill="#20232a" fill-opacity="1" stroke="none" transform="translate(20 -18) scale(0.014)" d="M0,0L500,0L500,500Z"></path>"##,
        );
        let final_result = reader_paint_result(&selected, request, true);
        assert_eq!(final_result["status"], "planned");
        assert_ne!(final_result["svgSha256"], result["svgSha256"]);
        assert_eq!(final_result["stockInkOffsets"].as_array().unwrap().len(), 2);
    }

    #[test]
    fn authored_source_or_low_contrast_preserves_the_entire_original() {
        let request = ReaderPaperRequest::parse(REQUEST).unwrap();
        for result in [
            // Identical SVG paint values are insufficient without the pre-default cgraph proof.
            reader_paint_result(STOCK_SVG, request, false),
            reader_paint_result(STOCK_SVG, ReaderPaperRequest { ink: [33, 33, 33], ..request }, true),
        ] {
            assert_eq!(result["status"], "original");
            assert_eq!(result["applied"], false);
            assert!(result.get("stockInkOffsets").is_none());
        }
    }

    #[test]
    fn incomplete_or_unsupported_final_paint_falls_back_even_with_stock_provenance() {
        let request = ReaderPaperRequest::parse(REQUEST).unwrap();
        for svg in [
            STOCK_SVG.replace("stroke=\"#20232a\"", ""),
            STOCK_SVG.replace("class=\"node\"", "class=\"node\" style=\"color:#20232a\""),
            STOCK_SVG.replace("fill=\"none\"", "fill=\"#ffffff\""),
            STOCK_SVG.replace("fill=\"none\"", "fill=\"url(#gradient)\""),
            STOCK_SVG.replace("<title>", "<image></image><title>"),
            STOCK_SVG.replace("<title>", "<foreignObject></foreignObject><title>"),
            STOCK_SVG.replace("font-size=\"14\"", "font-size=\"14\" opacity=\"0.25\""),
            STOCK_SVG.replace("stroke=\"#20232a\"", "stroke=\"&#35;20232a\""),
        ] {
            let result = reader_paint_result(&svg, request, true);
            assert_eq!(result["status"], "original", "{svg}");
            assert!(result.get("stockInkOffsets").is_none());
        }
    }

    #[test]
    fn over_budget_inventory_has_no_partial_plan() {
        let path = r##"<path fill="#20232a" stroke="none" d="M0,0L0,1"></path>"##;
        let svg = format!(
            r#"<svg xmlns="{SVG_NAMESPACE}"><g class="graph"><g class="node">{}</g></g></svg>"#,
            path.repeat(READER_PAINT_SLOTS + 1),
        );
        assert!(stock_ink_offsets(&svg).is_none());
        assert!(stock_ink_offsets(&(" ".repeat(READER_PAINT_SVG_BYTES) + STOCK_SVG)).is_none());
    }
}
