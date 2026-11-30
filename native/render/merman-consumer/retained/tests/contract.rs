use alldoc_merman_consumer::{render, Failure, FailureKind, Layout};
use merman::OperationControl;
use roxmltree::{Document, Node};
use serde_json::{json, Value};

// These three fixtures preserve the exact trimIndent()/alternate=false strings in
// app/src/androidTest/java/app/smallthingz/alldoc/ui/NativeMarkdownDiagramTest.kt
// c6e9ded716908a9e03c71f097b59a7ec5fd5ec2f62b840b011d912b8528603b8:
// grouped: 315-320; colored: 2796-2800 (including final three spaces); sequence: 351-354.
const GROUPED: &str = include_str!("../fixtures/grouped-flow.mmd");
const COLORED: &str = include_str!("../fixtures/colored-flow.mmd");
const SEQUENCE: &str = include_str!("../fixtures/sequence.mmd");
// Retained merman a25f4e366236696bf962fcdd2ac325833ba9cdf0 authored sources:
// crates/merman-render/tests/flowchart_svg_test.rs:7522-7525, native RaTeX labels;
// crates/merman-render/tests/class_svg_test.rs:420-453, inheritance and member text.
const NATIVE_MATH: &str = include_str!("../fixtures/native-math.mmd");
const CLASS: &str = include_str!("../fixtures/class.mmd");
const MAX_SOURCE_BYTES: usize = 64 * 1024;
const MAX_SVG_UTF16: usize = 4 * 1024 * 1024;

fn rendered(source: &str) -> Layout {
    match render(source, OperationControl::new()) {
        Ok(layout) => layout,
        Err(failure) => panic!("render failed: {:?}: {}", failure.kind, failure.message),
    }
}

fn rejected(source: &str, control: OperationControl) -> Failure {
    match render(source, control) {
        Err(failure) => failure,
        Ok(layout) => panic!("expected failure, received {} UTF-16 units of SVG", layout.svg.encode_utf16().count()),
    }
}

fn checked_svg(layout: &Layout) -> Document<'_> {
    assert!(layout.width.is_finite() && layout.width > 0.0);
    assert!(layout.height.is_finite() && layout.height > 0.0);
    assert!(layout.svg.encode_utf16().count() <= MAX_SVG_UTF16);
    let document = Document::parse(&layout.svg).expect("well-formed SVG");
    let root = document.root_element();
    assert_eq!(root.tag_name().name(), "svg");
    assert_eq!(root.tag_name().namespace(), Some("http://www.w3.org/2000/svg"));
    document
}

fn contains_painted_text(document: &Document<'_>, expected: &str) -> bool {
    document.descendants().filter(|node| {
        node.is_element() && matches!(node.tag_name().name(), "text" | "foreignObject")
    }).any(|node| {
        node.descendants().filter(|child| child.is_text()).filter_map(|child| child.text())
            .collect::<String>().contains(expected)
    })
}

fn graph_node<'a>(graph: &'a Value, id: &str) -> &'a Value {
    graph["nodes"].as_array().expect("semantic nodes").iter()
        .find(|node| node["id"] == id).unwrap_or_else(|| panic!("missing semantic node {id}"))
}

fn has_resolved_marker(document: &Document<'_>, attribute: &str) -> bool {
    document.descendants().filter(|node| node.is_element()).any(|node| {
        let Some(reference) = node.attribute(attribute) else { return false; };
        let Some(target) = reference.strip_prefix("url(").and_then(|value| value.strip_suffix(')')) else { return false; };
        let Some(id) = target.trim().trim_matches(['\'', '"']).strip_prefix('#') else { return false; };
        document.descendants().any(|marker| {
            marker.is_element() && marker.tag_name().name() == "marker" && marker.attribute("id") == Some(id)
                && marker.descendants().any(|shape| shape.is_element()
                    && matches!(shape.tag_name().name(), "path" | "polygon" | "polyline"))
        })
    })
}

fn has_painted_fill(document: &Document<'_>, expected: &str) -> bool {
    document.descendants().filter(|node| node.is_element()
        && matches!(node.tag_name().name(), "rect" | "path" | "polygon" | "ellipse" | "circle" | "g"))
        .any(|node| {
            node.attribute("fill").is_some_and(|fill| fill.eq_ignore_ascii_case(expected))
                || node.attribute("style").is_some_and(|style| style.split(';').any(|declaration| {
                    declaration.split_once(':').is_some_and(|(name, value)| {
                        name.trim() == "fill" && value.trim().trim_end_matches("!important").trim().eq_ignore_ascii_case(expected)
                    })
                }))
        })
}

fn class(node: Node<'_, '_>, expected: &str) -> bool {
    node.attribute("class").is_some_and(|value| value.split_ascii_whitespace().any(|name| name == expected))
}

fn unique_node<'a, 'input>(mut nodes: impl Iterator<Item = Node<'a, 'input>>) -> Option<Node<'a, 'input>> {
    let first = nodes.next()?;
    if nodes.next().is_some() { None } else { Some(first) }
}

fn resource(node: Node<'_, '_>) -> bool {
    node.is_element() && matches!(node.tag_name().name(), "defs" | "symbol" | "clipPath" | "mask" | "marker" | "pattern")
}

fn local_use_target<'a, 'input>(node: Node<'a, 'input>, document: &'a Document<'input>) -> Option<Node<'a, 'input>> {
    let reference = node.attribute("href").or_else(|| node.attribute(("http://www.w3.org/1999/xlink", "href")))?;
    let id = reference.strip_prefix('#').filter(|id| !id.is_empty())?;
    unique_node(document.descendants().filter(|target| target.is_element() && target.attribute("id") == Some(id)))
}

fn reachable_glyph_path(node: Node<'_, '_>, document: &Document<'_>, visited: &mut Vec<roxmltree::NodeId>) -> bool {
    if resource(node) { return false; }
    if node.has_tag_name("path") {
        return node.attribute("d").is_some_and(|path| !path.trim().is_empty());
    }
    if node.has_tag_name("use") {
        let Some(target) = local_use_target(node, document) else { return false; };
        if visited.contains(&target.id()) { return false; }
        visited.push(target.id());
        let found = reachable_glyph_path(target, document, visited);
        visited.pop();
        return found;
    }
    node.children().filter(Node::is_element).any(|child| reachable_glyph_path(child, document, visited))
}

fn positive_number(value: Option<&str>) -> bool {
    value.and_then(|value| value.parse::<f64>().ok()).is_some_and(|value| value.is_finite() && value > 0.0)
}

fn finite_viewport(node: Node<'_, '_>) -> bool {
    if !positive_number(node.attribute("width")) || !positive_number(node.attribute("height")) { return false; }
    let Some(view_box) = node.attribute("viewBox") else { return false; };
    let values: Option<Vec<f64>> = view_box.split(|c: char| c == ',' || c.is_ascii_whitespace())
        .filter(|value| !value.is_empty()).map(|value| value.parse::<f64>().ok()).collect();
    values.is_some_and(|values| values.len() == 4 && values.iter().all(|value| value.is_finite())
        && values[2] > 0.0 && values[3] > 0.0)
}

fn math_label<'a, 'input>(document: &'a Document<'input>, node_label: bool) -> Option<Node<'a, 'input>> {
    if node_label {
        let node = unique_node(document.descendants().filter(|node| node.has_tag_name("g")
            && node.attribute("data-et") == Some("node") && node.attribute("data-id") == Some("A")))?;
        unique_node(node.children().filter(|child| child.has_tag_name("g") && class(*child, "label")))
    } else {
        unique_node(document.descendants().filter(|node| node.has_tag_name("g") && class(*node, "label")
            && node.attribute("data-id") == Some("L_A_B_0")
            && node.parent_element().is_some_and(|parent| class(parent, "edgeLabel"))))
    }
}

fn prepared_math_use<'a, 'input>(label: Node<'a, 'input>, occurrence: &str) -> Option<Node<'a, 'input>> {
    unique_node(label.descendants().filter(|node| node.has_tag_name("use")
        && class(*node, "merman-prepared-math-native")
        && node.attribute("data-merman-prepared-math-occurrence") == Some(occurrence)
        && !node.ancestors().take_while(|ancestor| *ancestor != label).any(resource)))
}

fn label_has_native_math(label: Node<'_, '_>, document: &Document<'_>, occurrence: &str) -> bool {
    let Some(instance) = prepared_math_use(label, occurrence) else { return false; };
    let Some(target) = local_use_target(instance, document) else { return false; };
    if !target.has_tag_name("g") || !target.parent_element().is_some_and(|parent|
        parent.has_tag_name("defs") && parent.parent_element() == Some(document.root_element())) { return false; }
    // The terminal pipeline deliberately places native geometry in root definitions;
    // only the label's resolved instance makes that geometry part of this oracle.
    target.descendants().filter(|node| node.has_tag_name("g")
        && positive_number(node.attribute("data-merman-prepared-math-width"))
        && positive_number(node.attribute("data-merman-prepared-math-height"))
        && !node.ancestors().take_while(|ancestor| *ancestor != target).any(resource))
        .any(|projection| projection.descendants().filter(|node| node.has_tag_name("svg")
            && !node.ancestors().take_while(|ancestor| *ancestor != projection).any(resource))
            .any(|viewport| finite_viewport(viewport)
                && reachable_glyph_path(viewport, document, &mut vec![target.id()])))
}

#[test]
fn grouped_flow_keeps_labels_membership_and_directed_connection() {
    let layout = rendered(GROUPED);
    let svg = checked_svg(&layout);
    for label in ["Planning", "Draft", "Preview", "review"] {
        assert!(contains_painted_text(&svg, label), "missing painted label {label}");
    }
    assert!(has_resolved_marker(&svg, "marker-end"), "directed edge must reference a real marker");
    let graph = &layout.semantic_graph;
    assert_eq!(graph["version"], 1);
    assert_eq!(graph["status"], "available");
    let group = graph_node(graph, "G");
    assert_eq!(group["label"], "Planning");
    assert_eq!(group["kind"], "group");
    assert_eq!(group["parentId"], Value::Null);
    for (id, label) in [("A", "Draft"), ("B", "Preview")] {
        let node = graph_node(graph, id);
        assert_eq!(node["label"], label);
        assert_eq!(node["kind"], "node");
        assert_eq!(node["parentId"], "G");
    }
    let edges = graph["edges"].as_array().expect("semantic edges");
    assert_eq!(edges.len(), 1);
    let edge = &edges[0];
    assert_eq!(edge["start"], "A");
    assert_eq!(edge["end"], "B");
    assert_eq!(edge["label"], "review");
    assert_eq!(edge["startMarker"], "none");
    assert_eq!(edge["endMarker"], "point");
    assert_eq!(edge["layoutOnly"], false);
}

#[test]
fn colored_flow_keeps_authored_labels_and_node_colors() {
    assert!(COLORED.ends_with("\n%% Owned trailing spaces   "));
    let layout = rendered(COLORED);
    let svg = checked_svg(&layout);
    for label in ["Owned Alpha", "Owned Beta"] {
        assert!(contains_painted_text(&svg, label), "missing painted label {label}");
    }
    assert!(has_painted_fill(&svg, "#ff0000"));
    assert!(has_painted_fill(&svg, "#0066ff"));
    assert_eq!(layout.semantic_graph["status"], "available");
    assert_eq!(graph_node(&layout.semantic_graph, "a")["label"], "Owned Alpha");
    assert_eq!(graph_node(&layout.semantic_graph, "b")["label"], "Owned Beta");
}

#[test]
fn sequence_renders_while_semantic_description_stays_explicitly_unavailable() {
    let layout = rendered(SEQUENCE);
    let svg = checked_svg(&layout);
    for label in ["Draft", "Preview", "review"] {
        assert!(contains_painted_text(&svg, label), "missing sequence label {label}");
    }
    assert!(has_resolved_marker(&svg, "marker-end"));
    assert_eq!(layout.semantic_graph, json!({"version": 1, "status": "unavailable", "reason": "unsupported_diagram"}));
}

#[test]
fn class_diagram_renders_inheritance_and_member_without_fabricating_flow_semantics() {
    let layout = rendered(CLASS);
    let svg = checked_svg(&layout);
    for label in ["Animal", "Dog", "bark()"] {
        assert!(contains_painted_text(&svg, label), "missing class label {label}");
    }
    assert!(has_resolved_marker(&svg, "marker-start") || has_resolved_marker(&svg, "marker-end"));
    assert_eq!(layout.semantic_graph, json!({"version": 1, "status": "unavailable", "reason": "unsupported_diagram"}));
}

#[test]
fn math_in_node_and_edge_labels_contains_native_glyph_paths() {
    let layout = rendered(NATIVE_MATH);
    let svg = checked_svg(&layout);
    for (node_label, occurrence) in [(true, "flowchart/node-label/0"), (false, "flowchart/edge-label/0")] {
        let label = math_label(&svg, node_label).expect("unique fixture label scope");
        assert!(label_has_native_math(label, &svg, occurrence), "missing resolved native math in {occurrence}");
        let instance = prepared_math_use(label, occurrence).expect("drawn math instance");
        let range = instance.range();
        let instance_xml = &layout.svg[range.clone()];
        let href = instance.attribute("href").expect("local native projection reference");
        let missing = "#missing-native-math-oracle-target";
        assert!(!layout.svg.contains(missing));
        let broken_instance = instance_xml.replacen(href, missing, 1);
        let broken = format!("{}{}{}", &layout.svg[..range.start], broken_instance, &layout.svg[range.end..]);
        let broken_svg = Document::parse(&broken).expect("well-formed broken-reference control");
        assert!(!label_has_native_math(math_label(&broken_svg, node_label).unwrap(), &broken_svg, occurrence),
            "unrelated glyph definitions cannot rescue a broken label reference");
        let unused = format!("{}{}", &layout.svg[..range.start], &layout.svg[range.end..]);
        let unused_svg = Document::parse(&unused).expect("well-formed unused-definition control");
        assert!(!label_has_native_math(math_label(&unused_svg, node_label).unwrap(), &unused_svg, occurrence),
            "unused definitions and the other label's glyphs are not this label's math");
    }
    assert!(!layout.svg.contains("$$x^2$$"), "literal math source must not substitute for glyph rendering");
    assert!(contains_painted_text(&svg, "Done"));
}

#[test]
fn malformed_and_undetected_sources_remain_source_failures() {
    for source in ["flowchart LR\nA[unfinished", "not a mermaid diagram"] {
        let failure = rejected(source, OperationControl::new());
        assert_eq!(failure.kind, FailureKind::Source);
        assert!(!failure.message.trim().is_empty());
    }
}

#[test]
fn precancelled_control_is_terminal_and_a_fresh_operation_still_renders() {
    let control = OperationControl::new();
    control.cancel();
    assert!(control.is_cancelled());
    let failure = rejected(GROUPED, control.clone());
    assert_eq!(failure.kind, FailureKind::Cancelled);
    let repeated = rejected(GROUPED, control);
    assert_eq!(repeated.kind, FailureKind::Cancelled);
    checked_svg(&rendered(GROUPED));
}

#[test]
fn source_limit_counts_utf8_bytes_and_rejects_excess_without_layout() {
    let mut at_limit = format!("{GROUPED}\n%%");
    at_limit.extend(std::iter::repeat_n(' ', MAX_SOURCE_BYTES - at_limit.len()));
    assert_eq!(at_limit.len(), MAX_SOURCE_BYTES);
    checked_svg(&rendered(&at_limit));
    at_limit.push(' ');
    let failure = rejected(&at_limit, OperationControl::new());
    assert_eq!(failure.kind, FailureKind::Renderer);

    let mut unicode_excess = format!("{GROUPED}\n%%");
    while unicode_excess.len() <= MAX_SOURCE_BYTES { unicode_excess.push('\u{00e9}'); }
    assert!(unicode_excess.encode_utf16().count() < MAX_SOURCE_BYTES);
    assert!(unicode_excess.len() > MAX_SOURCE_BYTES);
    assert_eq!(rejected(&unicode_excess, OperationControl::new()).kind, FailureKind::Renderer);
}
