#[path = "diagram_text_geometry.rs"]
mod diagram_text_geometry;

use super::*;
use crate::diagram_glyph_layout::tests::plan;
use merman_render::environment::TextMeasurementPhase;
fn style()->TextStyle{TextStyle{font_family:Some("'Source Sans 3'".into()),font_size:20.0,font_weight:Some("400".into()),font_style:Some("normal".into())}}
fn host()->CapturedMermaidMeasurer{CapturedMermaidMeasurer::new(Arc::new(plan()),4*1024*1024)}
fn request<'a>(operation:Op,text:&'a str,style:&'a TextStyle)->HostTextMeasurementRequest<'a>{
    HostTextMeasurementRequest{operation,phase:TextMeasurementPhase::SvgBBox,text,style,max_width:None,wrap_mode:WrapMode::SvgLike}
}
fn length(host:&CapturedMermaidMeasurer,operation:Op,text:&str,style:&TextStyle)->f64{
    let HostTextMeasurement::Length(value)=host.measure(request(operation,text,style)).unwrap().unwrap() else{panic!("scalar operation")};value
}
#[test]
fn font_x_height_uses_selected_primary_face_without_recording_a_painted_label(){
    let host=host();let style=style();let control=OperationControl::new();
    let before=host.plan.checked_usage().unwrap();
    let height=host.svg_font_x_height(&style,&control).unwrap().unwrap();
    let primary=host.line("",&style,&control).unwrap();
    assert_eq!(height,primary.middle_offset().unwrap()*2.0);
    assert_eq!(host.plan.checked_usage().unwrap(),before);
    assert!(host.paint_receipts().unwrap().is_empty());
}
#[test]
fn every_public_operation_uses_the_captured_host_and_preserves_result_kind(){
    let host=host();let style=style();let before=host.plan.checked_usage().unwrap();
    let operations=[Op::Measure,Op::ComputedLength,Op::BBoxX,Op::BBoxXWithAsciiOverhang,Op::TitleBBoxX,
        Op::SimpleBBoxWidth,Op::RawBBoxWidth,Op::TspanBBoxWidth,Op::TspanBBoxHeight,Op::WrapProbeBBoxWidth,
        Op::SimpleBBoxHeight,Op::Wrapped,Op::WrappedWithRawWidth,Op::BoundingClientRectWidth,
        Op::CreateTextBBoxYOffset,Op::MermaidCalculateTextDimensions,Op::CanvasMeasureTextWidth,
        Op::CreateTextMiddleBBoxYOffset,Op::RawBBoxHeight,Op::RawBBoxYOffset,Op::RawMiddleBBoxYOffset,
        Op::RawHangingBBoxYOffset,Op::HtmlLineHeight];
    for operation in operations{
        let result=host.measure(request(operation,"Office Ag",&style)).unwrap().unwrap();
        match (operation,result){
            (Op::Measure|Op::Wrapped|Op::MermaidCalculateTextDimensions,HostTextMeasurement::Metrics(value))=>assert!(value.width>0.0&&value.height>0.0),
            (Op::WrappedWithRawWidth,HostTextMeasurement::WrappedWithRawWidth{metrics,raw_width})=>{assert!(metrics.width>0.0);assert_eq!(raw_width,None);},
            (Op::BBoxX|Op::BBoxXWithAsciiOverhang|Op::TitleBBoxX,HostTextMeasurement::HorizontalExtents{left,right})=>assert!(left>=0.0&&right>0.0),
            (_,HostTextMeasurement::Length(value))=>assert!(value.is_finite()),
            other=>panic!("wrong operation result: {other:?}"),
        }
    }
    assert_eq!(host.plan.checked_usage().unwrap(),before,"numeric probes must not claim painted fonts");
}
#[test]
fn svg_metric_box_and_empty_ink_are_distinct_from_shaped_spacing_advance(){
    let host=host();let style=style();
    assert_eq!(length(&host,Op::RawBBoxWidth,"   ",&style),0.0);
    let spaces=length(&host,Op::CanvasMeasureTextWidth,"   ",&style);assert!(spaces>0.0);
    let line=host.line("   ",&style,&OperationControl::new()).unwrap();
    assert_eq!(line.ink_bounds(),[0.0;4]);assert!(line.metric_box()[3]>line.metric_box()[1]);
    assert_eq!(spaces,line.advance());
    assert!(length(&host,Op::RawMiddleBBoxYOffset,"Ag",&style)>length(&host,Op::RawBBoxYOffset,"Ag",&style));
    assert_eq!(length(&host,Op::CreateTextBBoxYOffset,"Ag",&style)-length(&host,Op::RawBBoxYOffset,"Ag",&style),style.font_size);
}
#[test]
fn authored_font_stack_precedes_captured_fallback_and_never_synthesizes_styles(){
    let host=host();let mut style=style();style.font_family=Some("Missing Family, 'Source Sans 3'".into());
    let paint=host.line("Office",&style,&OperationControl::new()).unwrap();
    let baseline=host.line("Office",&TextStyle{font_family:Some("'Source Sans 3'".into()),..style.clone()},&OperationControl::new()).unwrap();
    assert_eq!(paint.advance(),baseline.advance());
    assert_eq!(paint.paint().glyphs.len(),baseline.paint().glyphs.len());
    let wrong=Style::parse(&TextStyle{font_style:Some("oblique 20deg".into()),..style});
    assert!(wrong.is_err());
}
#[test]
fn wrapped_metrics_use_final_rows_and_keep_html_raw_width(){
    let host=host();let style=style();let text="Office Office Office";
    let natural=length(&host,Op::CanvasMeasureTextWidth,text,&style);
    let mut request=request(Op::WrappedWithRawWidth,text,&style);request.max_width=Some(natural*0.6);request.wrap_mode=WrapMode::HtmlLike;
    let HostTextMeasurement::WrappedWithRawWidth{metrics,raw_width}=host.measure(request).unwrap().unwrap() else{panic!()};
    assert!(metrics.line_count>1);assert_eq!(metrics.height,metrics.line_count as f64*style.font_size*1.5);
    assert_eq!(raw_width,Some(natural));assert!(metrics.width<natural);
}
#[test]
fn html_tspan_probe_keeps_inner_spaces_but_root_default_removes_one_edge_space(){
    let host=host();let style=style();
    for (input,expected) in [(" A ","A"),("  A  "," A "),("A  B","A  B"),(" ","")]{
        let mut request=request(Op::TspanBBoxWidth,input,&style);request.wrap_mode=WrapMode::HtmlLike;
        let HostTextMeasurement::Length(actual)=host.measure(request).unwrap().unwrap() else{panic!()};
        let expected=host.metrics(expected,&style,&OperationControl::new(),true,false,None).unwrap().width();
        assert_eq!(actual,expected);
    }
    let root=length(&host,Op::CanvasMeasureTextWidth," A ",&style);
    assert!(root>length(&host,Op::CanvasMeasureTextWidth,"A",&style));
}
#[test]
fn final_paint_is_owned_once_and_failure_cannot_publish_probe_usage(){
    let host=host();let before=host.plan.checked_usage().unwrap();let style=style();
    let paint=host.prepare_svg_text_with_control("Office",&style,&OperationControl::new()).unwrap().unwrap();
    assert!(host.paint_receipts().is_err(),"prepared but unpainted is not a receipt");
    host.record_prepared_svg_text(&[(&paint,3.0,17.0)]).unwrap();
    assert!(Arc::ptr_eq(&host.paint_receipts().unwrap()[0].0,&paint));
    let another = host.prepare_svg_text_with_control("Next", &style, &OperationControl::new()).unwrap().unwrap();
    assert!(host.record_prepared_svg_text(&[(&another, 0.0, 0.0), (&paint, 3.0, 17.0)]).is_err());
    let state = host.retained.lock().unwrap();
    assert_eq!(state.receipts.len(), 1);
    assert!(Arc::ptr_eq(&state.receipts[0].0, &paint));
    drop(state);
    assert!(host.commit_accepted_paint(&[paint.binding_id.clone()]).is_err());
    assert_eq!(host.plan.checked_usage().unwrap(),before);
}
#[test]
fn cancelled_probe_and_unavailable_style_are_terminal_without_font_observations(){
    let host=host();let before=host.plan.checked_usage().unwrap();let mut style=style();
    let control=OperationControl::new();control.cancel();
    assert!(host.measure_with_control(request(Op::ComputedLength,"Office",&style),&control).is_err());
    style.font_style=Some("italic".into());
    assert!(host.measure(request(Op::Measure,"Office",&style)).is_err());
    assert!(host.check_failure().is_err());assert_eq!(host.plan.checked_usage().unwrap(),before);
    assert_eq!(normalize_svg_space(" A\t\n B ",false),"A B");
    assert_eq!(normalize_svg_space(" A\t\n B ",true)," A   B ");
    assert_eq!(normalize_svg_space("\u{a0}A\u{c}",false),"\u{a0}A\u{c}");
}


fn captured_diagram_plan(include_italic: bool) -> Arc<DiagramFontPlan> {
    use crate::diagram_fonts::content_sha256;
    use serde_json::json;
    use zfm_office_fonts::managed::{ManagedFont, Snapshot};

    let mut inputs = vec![
        (include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSans3-Regular.ttf").as_slice(), "Source Sans 3", false),
        (include_bytes!("../../vendor/wordcraft/assets/fonts/JetBrainsMono-Regular.ttf").as_slice(), "JetBrains Mono", false),
    ];
    if include_italic {
        inputs.push((include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSans3-It.ttf").as_slice(), "Source Sans 3", true));
    }
    let mut bodies = Vec::new();
    let mut faces = Vec::new();
    for (bytes, family, italic) in inputs {
        let sha = content_sha256(bytes);
        faces.push(json!({"alias":format!("alldoc-font-{sha}"),"sha256":sha,"collectionIndex":0,
            "family":family,"weight":400,"italic":italic,"axes":[],"origins":["MANAGED"]}));
        bodies.push(ManagedFont { sha256: sha, bytes: Arc::new(bytes.to_vec()) });
    }
    bodies.sort_by(|a,b| a.sha256.cmp(&b.sha256));
    let generation = content_sha256(bodies.iter().map(|f| format!("{}\n", f.sha256)).collect::<String>().as_bytes());
    let payload = serde_json::to_string(&json!({"version":1,"generation":generation,"selectionPolicy":"css-real-face-v1",
        "fallbackFamilies":["JetBrains Mono","Source Sans 3"],"familyAliases":[],"faces":faces})).unwrap();
    let wire = serde_json::to_vec(&json!({"version":1,"fingerprint":content_sha256(payload.as_bytes()),"payload":payload})).unwrap();
    Arc::new(DiagramFontPlan::from_envelope(&Snapshot { generation, fonts: bodies }, &wire).unwrap())
}

fn render_captured_diagram(
    source: &str,
    include_italic: bool,
    white_raster_background: bool,
) -> Result<(alldoc_merman_consumer::Layout, serde_json::Value), alldoc_merman_consumer::Failure> {
    use merman::SvgEnvironment;
    use merman::svg::{MeasurementProfileId, TextMeasurementPolicy, TextMeasurementProfileIdentity};

    let plan = captured_diagram_plan(include_italic);
    let host = Arc::new(CapturedMermaidMeasurer::new(Arc::clone(&plan), 4 * 1024 * 1024));
    let identity = TextMeasurementProfileIdentity::new(
        MeasurementProfileId::new("treemap-real-fonts").unwrap(), plan.fingerprint(),
    ).unwrap();
    let policy = TextMeasurementPolicy::host_display(identity, host.clone(), TextMeasurementPhase::ALL);
    let mut environment = SvgEnvironment::deterministic().with_text_measurement_policy(policy);
    if white_raster_background {
        environment = environment.with_white_raster_background();
    }
    let output = alldoc_merman_consumer::render_with_captured_fonts(source, OperationControl::new(), environment, host.as_ref())?;
    host.check_failure().unwrap();
    Ok((output, plan.checked_usage().unwrap()))
}

#[test]
fn captured_diagrams_use_real_italic_when_available_and_measure_upright_substitution() {
    let source = "treemap-beta\n\"Category A\"\n    \"Item A1\": 10\n    \"Item A2\": 20\n\"Category B\"\n    \"Item B1\": 15\n    \"Item B2\": 25\n\n";
    let cynefin = "cynefin-beta\n  title Team Practices\n  clear\n    \"Runbook\"\n  complex\n    \"Retrospective\"\n  clear --> complex : \"Probe\"\n";
    for (diagram, treemap) in [(source, true), (cynefin, false)] {
        for include_italic in [false, true] {
            let (rendered, usage) = render_captured_diagram(diagram, include_italic, false).unwrap();
            assert!(!rendered.svg.contains("<text"));
            if treemap {
                assert!(!rendered.svg.contains("text-overflow"));
                assert!(rendered.svg.contains("clip-path=\"url(#clip-section-"));
            }
            let rows = usage["observations"].as_array().unwrap();
            let italic: Vec<_> = rows.iter().filter(|row| row["requestedItalic"] == true).collect();
            assert!(!italic.is_empty());
            assert!(italic.into_iter().all(|row| {
                row["resolvedItalic"] == include_italic && row["intrinsicItalic"] == include_italic
                    && row["syntheticItalic"] == false && row["faceMatch"] == if include_italic {
                        "EXACT_ATTRIBUTES"
                    } else {
                        "DIFFERENT_REAL_SLANT"
                    }
            }));
        }
    }

    let narrow = "---\nconfig:\n  treemap:\n    nodeWidth: 8\n---\ntreemap-beta\n\"A\"\n    \"Item\": 1234567890123456\n";
    for include_italic in [false, true] {
        let error = render_captured_diagram(narrow, include_italic, false).unwrap_err();
        assert!(error.message.contains("section value cannot be proven to fit"), "{error}");
    }

    let authored = "treemap-beta\nclassDef labelOverflow text-overflow:ellipsis;\n\"Category\":::labelOverflow\n    \"Item\": 10\n";
    for include_italic in [false, true] {
        let error = render_captured_diagram(authored, include_italic, false).unwrap_err();
        assert!(error.message.contains("unresolved font or text declaration"), "{error}");
    }
}

#[test]
fn flowchart_selection_joins_real_node_and_edge_paths_without_changing_rendering() {
    use merman::svg::{MeasurementProfileId, TextMeasurementPolicy, TextMeasurementProfileIdentity};
    let source="flowchart LR\n A[Office] -->|Review| B[Ready]\n";
    let render=|selected| {
        let host=Arc::new(host());
        let profile=TextMeasurementProfileIdentity::new(MeasurementProfileId::new("selected-flow").unwrap(),
            host.plan.fingerprint()).unwrap();
        let environment=merman::SvgEnvironment::deterministic().with_text_measurement_policy(
            TextMeasurementPolicy::host_display(profile,host.clone(),TextMeasurementPhase::ALL));
        let mut labels=Vec::new();
        let layout=if selected {
            alldoc_merman_consumer::render_with_selected_captured_fonts(source,OperationControl::new(),environment,
                host.as_ref(),&mut |receipt,matrix,view_box| {
                    let text=&receipt.paint.logical_text;
                    host.with_emitted_clusters(&receipt.paint,|clusters| {
                        assert!(!clusters.is_empty());
                        assert_eq!(clusters[0].logical_range.start,0);
                        assert_eq!(clusters.last().unwrap().logical_range.end,text.len());
                        for c in clusters {
                            let x=matrix[0]*(receipt.left+c.x)+matrix[4];
                            let y=matrix[3]*receipt.baseline+matrix[5];
                            assert!((view_box[0]..=view_box[0]+view_box[2]).contains(&x));
                            assert!((view_box[1]..=view_box[1]+view_box[3]).contains(&y));
                        }
                    }).unwrap();
                    labels.push(text.clone()); Ok(())
                }).unwrap()
        }else{
            alldoc_merman_consumer::render_with_captured_fonts(source,OperationControl::new(),environment,host.as_ref()).unwrap()
        };
        (layout.svg,labels)
    };
    let (normal,_)=render(false);
    let (selected,mut labels)=render(true);
    assert_eq!(normal,selected);
    labels.sort();
    assert_eq!(labels,["Office","Ready","Review"]);
}


#[test]
fn treemap_white_raster_changes_generated_ink_only() {
    const SOURCE: &str = "treemap-beta\n\"Category A\"\n    \"Item A1\": 10\n    \"Item A2\": 20\n\"Category B\"\n    \"Item B1\": 15\n    \"Item B2\": 25\n";

    fn fills(svg: &str, class: &str, hidden_root: bool) -> Vec<bool> {
        let document = roxmltree::Document::parse(svg).unwrap();
        document.descendants()
            .filter(|node| node.attribute("class") == Some(class))
            .skip(usize::from(hidden_root))
            .map(|node| {
                let mut paths = node.descendants().filter(|path| path.has_tag_name("path"));
                let fill = paths.next().unwrap().attribute("fill").unwrap();
                assert!(paths.all(|path| path.attribute("fill") == Some(fill)));
                match fill {
                    "#ffffff" | "rgb(255, 255, 255)" => true,
                    "black" | "rgb(0, 0, 0)" | "#000000" => false,
                    _ => panic!("Unexpected generated label fill: {fill}"),
                }
            }).collect()
    }

    fn rectangles(svg: &str) -> Vec<&str> {
        let document = roxmltree::Document::parse(svg).unwrap();
        document.descendants()
            .filter(|node| node.has_tag_name("rect"))
            .map(|node| &svg[node.range()])
            .collect()
    }

    let (svg, svg_usage) = render_captured_diagram(SOURCE, true, false).unwrap();
    let (raster, raster_usage) = render_captured_diagram(SOURCE, true, true).unwrap();
    for class in ["treemapSectionLabel", "treemapSectionValue"] {
        // Sorted sections: Category B/40, then Category A/30.
        assert_eq!(fills(&svg.svg, class, true), [true, false]);
        assert_eq!(fills(&raster.svg, class, true), [false, false]);
    }
    for class in ["treemapLabel", "treemapValue"] {
        // Sorted leaves: Item B2/25, Item B1/15, Item A2/20, Item A1/10.
        assert_eq!(fills(&svg.svg, class, false), [false, true, false, false]);
        assert_eq!(fills(&raster.svg, class, false), [false; 4]);
    }
    assert_eq!(rectangles(&svg.svg), rectangles(&raster.svg));
    assert_eq!((svg.width, svg.height), (raster.width, raster.height));
    assert_eq!(svg_usage, raster_usage);

    let authored_palette = format!("---\nconfig:\n  themeVariables:\n    cScaleLabel0: '#ffffff'\n---\n{SOURCE}");
    let authored_node = SOURCE.replace("treemap-beta\n", "treemap-beta\nclassDef painted fill:#203040,color:#ffffff;\n")
        .replace("\"Category B\"", "\"Category B\":::painted");
    let authored_dark_body = format!(
        "---\nconfig:\n  themeVariables:\n    cScale0: '#101010'\n    cScalePeer0: '#101010'\n---\n{SOURCE}"
    );
    let authored_dark_nested_underlay = format!(
        "---\nconfig:\n  themeVariables:\n    treemap:\n      sectionFillColor: '#101010'\n      leafFillColor: '#101010'\n---\n{SOURCE}"
    );
    for source in [&authored_palette, &authored_node, &authored_dark_body, &authored_dark_nested_underlay] {
        let (svg, _) = render_captured_diagram(source, true, false).unwrap();
        let (raster, _) = render_captured_diagram(source, true, true).unwrap();
        assert_eq!(svg.svg, raster.svg);
    }
    let (dark, _) = render_captured_diagram(&authored_dark_body, true, true).unwrap();
    assert!(rectangles(&dark.svg).iter().any(|rect| rect.contains("#101010")));
    assert_eq!(fills(&dark.svg, "treemapSectionLabel", true)[0..1], [true]);
}

#[test]
fn c4_relation_font_sizes_preserve_paintless_and_inherited_rows() {
    fn painted_rows(size: f64) -> usize {
        let source = format!(
            "---\nconfig:\n  c4:\n    messageFontSize: {size}\n---\nC4Context\nSystem(a, \"Visible A\")\nSystem(b, \"Visible B\")\nRel(a, b, \"Calls<br/>again\", \"HTTPS\")\n"
        );
        let (rendered, _) = render_captured_diagram(&source, true, false).unwrap();
        assert!(rendered.width > 0.0 && rendered.height > 0.0);
        let document = roxmltree::Document::parse(&rendered.svg).unwrap();
        document.descendants().filter(|node| {
            node.has_attribute("data-merman-prepared-paint")
                && node.descendants().any(|child| child.has_tag_name("path"))
        }).count()
    }

    let zero = painted_rows(0.0);
    let fractional = painted_rows(0.5);
    let inherited = painted_rows(-3.0);
    assert!(zero >= 2, "positive sibling labels still paint");
    assert_eq!(fractional, zero + 3, "two message rows and the technology row paint");
    assert_eq!(inherited, fractional);
}

#[test]
fn xychart_white_raster_distinguishes_generated_lines_and_preserves_authored_paint() {
    fn render(source: &str, white: bool) -> String {
        render_captured_diagram(source, true, white).unwrap().0.svg
    }
    fn strokes(svg: &str) -> Vec<String> {
        let document = roxmltree::Document::parse(svg).unwrap();
        document
            .descendants()
            .filter(|node| {
                node.attribute("class")
                    .is_some_and(|name| name.starts_with("line-plot-"))
            })
            .map(|group| {
                group
                    .children()
                    .find(|node| node.has_tag_name("path"))
                    .unwrap()
                    .attribute("stroke")
                    .unwrap()
                    .to_owned()
            })
            .collect()
    }
    const SINGLE: &str = "xychart\n    line [+1.3, .6, 2.4, -.34]\n";
    const MULTIPLE: &str = "xychart\n  line [23, 46, 77, 34]\n  line [45, 32, 33, 12]\n";
    for (source, original, raster) in [
        (SINGLE, vec!["#ECECFF"], vec!["#0000F6"]),
        (
            MULTIPLE,
            vec!["#ECECFF", "#8493A6"],
            vec!["#0000F6", "#3F4956"],
        ),
    ] {
        assert_eq!(strokes(&render(source, false)), original);
        assert_eq!(strokes(&render(source, true)), raster);
    }
    let mixed = "xychart\n  bar [1, 2]\n  line [2, 1]\n";
    let ordinary = render(mixed, false);
    let raster = render(mixed, true);
    assert_eq!(
        raster,
        ordinary.replace("stroke=\"#8493A6\"", "stroke=\"#3F4956\"")
    );
    // The chart writer uses the series stroke for its legend marker and the series
    // point-label ink for the captured glyphs. Exercise all three terminal surfaces.
    let named =
        "xychart\n  x-axis [A]\n  y-axis 0 --> 10\n  bar Bars [4]\n  line Trend [7 \"Point\"]\n";
    for (white, stroke, point_inks) in [
        (false, "#8493A6", ["#8493a6", "rgb(132, 147, 166)"]),
        (true, "#3F4956", ["#3f4956", "rgb(63, 73, 86)"]),
    ] {
        let svg = render(named, white);
        let document = roxmltree::Document::parse(&svg).unwrap();
        let group = |class| {
            document
                .descendants()
                .find(|n| n.attribute("class") == Some(class))
                .unwrap()
        };
        let line = group("line-plot-1");
        let line_path = line.children().find(|n| n.has_tag_name("path")).unwrap();
        assert_eq!(line_path.attribute("stroke"), Some(stroke));
        let legend_line = group("markers")
            .children()
            .find(|n| n.has_tag_name("path"))
            .unwrap();
        assert_eq!(legend_line.attribute("stroke"), Some(stroke));
        let legend_bar = group("markers")
            .children()
            .find(|n| n.has_tag_name("rect"))
            .unwrap();
        assert_eq!(legend_bar.attribute("fill"), Some("#ECECFF"));
        let labels = line
            .descendants()
            .find(|n| n.attribute("class") == Some("labels"))
            .unwrap();
        let mut glyph_fills = labels
            .descendants()
            .filter(|n| n.has_tag_name("path"))
            .map(|n| n.attribute("fill").unwrap().to_ascii_lowercase())
            .peekable();
        assert!(glyph_fills.peek().is_some());
        assert!(glyph_fills.all(|fill| point_inks.contains(&fill.as_str())));
    }
    for setting in [
        "theme: dark",
        "themeVariables: { xyChart: { plotColorPalette: '#ECECFF,#8493A6,#FFC3A0,#DCDDE1,#B8E994,#D1A36F,#C3CDE6,#FFB6C1,#496078,#F8F3E3' } }",
        "themeVariables: { xyChart: { plotColorPalette: '#082733, #6dc421' } }",
        "themeVariables: { xyChart: { backgroundColor: 'white' } }",
        "themeVariables: { xyChart: { backgroundColor: '#111111' } }",
    ] {
        let source = format!("---\nconfig:\n  {setting}\n---\n{MULTIPLE}");
        assert_eq!(render(&source, false), render(&source, true), "{setting}");
    }
    let raw_css = format!("---\nconfig:\n  themeCSS: '.line-plot-0 path {{ stroke: #ECECFF; }}'\n---\n{MULTIPLE}");
    for white in [false, true] {
        let error = render_captured_diagram(&raw_css, true, white).unwrap_err();
        assert!(matches!(error.kind, alldoc_merman_consumer::FailureKind::Renderer));
        assert_eq!(error.message, "trusted theme lane `raw-theme-css` is disabled by the host");
    }
}

#[test]
fn timeline_white_raster_improves_only_generated_label_ink() {
    const ORDINARY: &str = "timeline\nsection abc-123\ntask1\ntask2\nsection abc-456\ntask3\ntask4\n";
    const FOUR_SWATCHES: &str = "timeline\nsection A\nPlan\nsection B\nCode\nsection C\nTest\nsection D\nShip : Tag\n";

    const BLUE: &str = "hsl(240, 100%, 76.2745098039%)";
    const VIOLET: &str = "hsl(270, 100%, 76.2745098039%)";

    fn node_paint(svg: &str, section: &str) -> Vec<(String, String)> {
        let document = roxmltree::Document::parse(svg).unwrap();
        document.descendants()
            .filter(|node| node.attribute("class").is_some_and(|class| {
                class.split_whitespace().any(|name| name == "timeline-node")
                    && class.split_whitespace().any(|name| name == section)
            }))
            .map(|node| {
                let paths: Vec<_> = node.descendants().filter(|path| path.has_tag_name("path")).collect();
                let backdrop = paths.first().unwrap();
                let mut colors = paths.iter().skip(1).map(|path| path.attribute("fill").unwrap());
                let ink = colors.next().unwrap();
                assert!(colors.all(|color| color == ink));
                (backdrop.attribute("d").unwrap().to_owned(), ink.to_owned())
            }).collect()
    }

    let (vector, vector_usage) = render_captured_diagram(FOUR_SWATCHES, true, false).unwrap();
    let (white, white_usage) = render_captured_diagram(FOUR_SWATCHES, true, true).unwrap();
    assert_eq!((vector.width, vector.height), (white.width, white.height));
    assert_eq!(vector_usage, white_usage);
    for (section, swatch) in [("section--1", BLUE), ("section-2", VIOLET)] {
        let ordinary = node_paint(&vector.svg, section);
        let raster = node_paint(&white.svg, section);
        assert!(ordinary.len() >= 2, "Missing painted positions for {section}");
        assert_eq!(ordinary.len(), raster.len());
        for ((ordinary_shape, ordinary_ink), (raster_shape, raster_ink)) in ordinary.iter().zip(&raster) {
            assert_eq!(ordinary_shape, raster_shape);
            assert_eq!(ordinary_ink, "#ffffff");
            assert!(matches!(raster_ink.as_str(), "black" | "#000000" | "rgb(0, 0, 0)"));
        }
        let selector = format!(".{section} path{{fill:{swatch};}}");
        assert!(vector.svg.contains(&selector) && white.svg.contains(&selector));
    }
    for section in ["section-0", "section-1"] {
        let ink = node_paint(&vector.svg, section);
        assert!(!ink.is_empty());
        assert_eq!(ink, node_paint(&white.svg, section));
    }

    let source_label = format!("---\nconfig:\n  themeVariables:\n    cScaleLabel0: '#ffffff'\n---\n{ORDINARY}");
    let source_swatch = format!("---\nconfig:\n  themeVariables:\n    cScale0: '#101010'\n---\n{ORDINARY}");
    let source_theme = format!("---\nconfig:\n  theme: dark\n---\n{ORDINARY}");
    for authored in [&source_label, &source_swatch] {
        let (before, _) = render_captured_diagram(authored, true, false).unwrap();
        let (after, _) = render_captured_diagram(authored, true, true).unwrap();
        // Slot 3 has no rendered node here. Its generated stylesheet rule is the only change.
        let vector_rule = "#merman .section-2 text{fill:#ffffff;}";
        assert_eq!(before.svg.matches(vector_rule).count(), 1);
        assert_eq!(before.svg.replace(vector_rule, "#merman .section-2 text{fill:black;}"), after.svg);
    }
    let (themed_vector, _) = render_captured_diagram(&source_theme, true, false).unwrap();
    let (themed_raster, _) = render_captured_diagram(&source_theme, true, true).unwrap();
    assert_eq!(themed_vector.svg, themed_raster.svg);
    let (dark, _) = render_captured_diagram(&source_swatch, true, true).unwrap();
    assert!(dark.svg.contains(".section--1 path{fill:#101010;}"));
    assert!(node_paint(&dark.svg, "section--1").iter().all(|(_, ink)| ink == "#ffffff"));
}

#[test]
fn timeline_four_sections_render_all_owned_labels_without_publishing_flowchart_semantics() {
    const SOURCE: &str = "timeline\nsection abc-123\ntask1\ntask2\nsection abc-456\ntask3\ntask4\nsection Third\nTask five : Event one\nsection Fourth\nTask six : Event two\n";
    let (rendered, usage) = render_captured_diagram(SOURCE, true, false).unwrap();
    assert_eq!(rendered.semantic_graph, serde_json::json!({"version":1,"status":"unavailable","reason":"unsupported_diagram"}));
    assert!(!usage["usedAliases"].as_array().unwrap().is_empty());
    let svg = roxmltree::Document::parse(&rendered.svg).unwrap();
    let nodes: Vec<_> = svg.descendants().filter(|node| node.attribute("class")
        .is_some_and(|classes| classes.split_ascii_whitespace().any(|class| class == "timeline-node"))).collect();
    assert_eq!(nodes.len(), 12, "four sections, six tasks and two events");
    for node in nodes {
        assert!(node.descendants().any(|paint| paint.has_attribute("data-merman-prepared-paint")
            && paint.children().any(|path| path.has_tag_name("path") && path.attribute("d").is_some_and(|d| !d.is_empty()))));
    }
}

#[test]
fn selected_timeline_uses_emitted_origins_in_fitted_horizontal_and_vertical_lanes() {
    use merman::svg::{MeasurementProfileId, TextMeasurementPolicy, TextMeasurementProfileIdentity};
    use self::diagram_text_geometry::{LocalCluster, PaintFrame, TextGeometry};
    const SOURCE: &str = r#"timeline
section abc-123
task1
task2
section abc-456
task3
task4
section Third
Task five : Event one
section Fourth
Task six : Event two
"#;
    let fixture = |host: Arc<CapturedMermaidMeasurer>| {
        let profile = TextMeasurementProfileIdentity::new(
            MeasurementProfileId::new("selected-timeline").unwrap(), host.plan.fingerprint()).unwrap();
        merman::SvgEnvironment::deterministic().with_text_measurement_policy(
            TextMeasurementPolicy::host_display(profile, host, TextMeasurementPhase::ALL))
    };
    let translate = |value: &str| -> [f64; 2] {
        let pair = value.strip_prefix("translate(").unwrap().split_once(')').unwrap().0;
        let values: Vec<f64> = pair.split(|ch: char| ch == ',' || ch.is_ascii_whitespace())
            .filter(|s| !s.is_empty()).map(|s| s.parse().unwrap()).collect();
        values.try_into().unwrap()
    };
    let render = |plan: fn() -> Arc<DiagramFontPlan>, source: &str, expected: &[&str], complete: bool| {
        let timeline_host = || Arc::new(CapturedMermaidMeasurer::new(plan(), 4 * 1024 * 1024));
        let ordinary_host = timeline_host();
        let ordinary = alldoc_merman_consumer::render_with_captured_fonts(source, OperationControl::new(),
            fixture(ordinary_host.clone()), ordinary_host.as_ref()).unwrap();
        let host = timeline_host();
        let mut observed = Vec::new();
        let mut geometry = TextGeometry::default();
        let doc = roxmltree::Document::parse(&ordinary.svg).unwrap();
        let selected = alldoc_merman_consumer::render_with_selected_captured_fonts(source,
            OperationControl::new(), fixture(host.clone()), host.as_ref(), &mut |receipt, matrix, view_box| {
                let text = &receipt.paint.logical_text;
                let group = doc.descendants().find(|node|
                    node.attribute("data-merman-prepared-paint") == Some(receipt.paint.binding_id.as_str())).unwrap();
                let mut offset = [0.0, 0.0];
                for ancestor in group.ancestors().filter(|node| node.is_element()) {
                    if let Some(value) = ancestor.attribute("transform") {
                        let [x, y] = translate(value);
                        offset[0] += x;
                        offset[1] += y;
                    }
                }
                let path = group.first_element_child().unwrap();
                let rendered_glyph = receipt.paint.glyphs.iter().find(|glyph| !glyph.path.is_empty()).unwrap();
                let [gx, gy] = translate(path.attribute("transform").unwrap());
                let origin = [offset[0] + gx - rendered_glyph.x, offset[1] + gy - rendered_glyph.y];
                assert_eq!(&matrix[..4], &[1.0, 0.0, 0.0, 1.0]);
                assert!((matrix[4] + receipt.left - origin[0]).abs() < 1e-8, "{text}");
                assert!((matrix[5] + receipt.baseline - origin[1]).abs() < 1e-8, "{text}");
                let rows: Vec<_> = host.with_emitted_clusters(&receipt.paint, |clusters| {
                    assert!(!clusters.is_empty());
                    clusters.iter().map(|cluster| {
                        assert_eq!(cluster.level, 0);
                        LocalCluster { bytes: cluster.logical_range.clone(), x: cluster.x,
                            advance: cluster.advance, ascent: cluster.ascent, descent: cluster.descent, rtl: false }
                    }).collect()
                }).unwrap();
                geometry.accept_label(text, &rows, PaintFrame { matrix: [1.0, 0.0, 0.0, 1.0,
                    matrix[4] + receipt.left, matrix[5] + receipt.baseline], view_box }, || false).unwrap();
                let value = geometry.value();
                let boxes = value["clusters"].as_array().unwrap();
                let first = &boxes[boxes.len() - rows.len()];
                let expected_x = (origin[0] + rows[0].x - view_box[0]) / view_box[2];
                let expected_y = (origin[1] - rows[0].ascent - view_box[1]) / view_box[3];
                assert!((first["left"].as_f64().unwrap() - expected_x).abs() < 1e-8, "{text}");
                assert!((first["top"].as_f64().unwrap() - expected_y).abs() < 1e-8, "{text}");
                observed.push(text.clone());
                Ok(())
            }).unwrap();
        assert_eq!(ordinary.svg, selected.svg);
        assert_eq!(ordinary.semantic_graph, selected.semantic_graph);
        use alldoc_merman_consumer::TimelineSelection;
        assert_eq!(selected.timeline_selection, Some(if complete {
            TimelineSelection::Complete
        } else {
            TimelineSelection::MissingPaint
        }));
        assert_eq!(observed, expected);
        selected.svg
    };
    let expected = &["abc-123", "task1", "task2", "abc-456", "task3", "task4", "Third", "Task five", "Event one", "Fourth", "Task six", "Event two"];
    render(|| captured_diagram_plan(true), SOURCE, expected, true);
    // Generic worker plan selects the pinned DejaVu Sans Regular for this label stack.
    let generic = Arc::new(plan());
    let primary = generic.choose_font_stack_with(&[("sans-serif", true)],400,false,false,|face|face.measure("",16.0)).unwrap();
    assert_eq!(primary.face.family(), "DejaVu Sans");
    assert_eq!(primary.face.declared_typography().unwrap().4, None);
    assert_eq!(primary.face.svg_x_height(None), Some(1120.0));
    render(|| Arc::new(plan()), SOURCE, expected, true);
    let identifier = "W".repeat(60);
    let horizontal = format!("timeline\nsection Test\n{identifier}\nNext\n");
    render(|| captured_diagram_plan(true), &horizontal, &["Test", identifier.as_str(), "Next"], true);
    let vertical = format!("timeline TD\nsection Test\n{identifier}: Event\nNext\n");
    let expected = ["Test", identifier.as_str(), "Event", "Next"];
    let spaced = format!("timeline TD\nsection Test\n{identifier} : Event\nNext\n");
    assert_eq!(render(|| captured_diagram_plan(true), &vertical, &expected, true), render(|| captured_diagram_plan(true), &spaced, &expected, true));
}
