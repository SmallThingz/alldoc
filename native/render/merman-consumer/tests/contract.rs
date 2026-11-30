// Reuse the exact qualified contracts and their original relative fixture paths.
include!(concat!(env!("CARGO_MANIFEST_DIR"), "/retained/tests/contract.rs"));

#[test]
fn flowchart_graph_keeps_visible_labels_accessibility_text_and_edge_paint() {
    let layout = rendered("flowchart LR\naccTitle: Review workflow\naccDescr: Review can be sent or deferred\nA[Draft] -->|No| B[Review]\nB o--o C[Done]\nA ~~~ C\n");
    let svg = checked_svg(&layout);
    for label in ["Draft", "Review", "Done", "No"] {
        assert!(contains_painted_text(&svg, label), "missing painted label {label}");
    }
    let edge = |id: &str| {
        unique_node(svg.descendants().filter(|node| node.has_tag_name("path")
            && node.attribute("data-edge") == Some("true") && node.attribute("data-id") == Some(id)))
            .unwrap_or_else(|| panic!("missing unique path for edge {id}"))
    };
    let directed = edge("L_A_B_0");
    assert_eq!(directed.attribute("marker-start").unwrap_or("none"), "none");
    let bidirectional = edge("L_B_C_0");
    for (path, attr, suffix, tag) in [
        (directed, "marker-end", "-pointEnd", "path"),
        (bidirectional, "marker-start", "-circleStart", "circle"),
        (bidirectional, "marker-end", "-circleEnd", "circle"),
    ] {
        let id = path.attribute(attr).and_then(|value| value.strip_prefix("url(#"))
            .and_then(|value| value.strip_suffix(')')).expect("local marker reference");
        assert!(id.strip_suffix("-margin").unwrap_or(id).ends_with(suffix), "wrong marker {id}");
        let marker = unique_node(svg.descendants().filter(|node| node.attribute("id") == Some(id)))
            .expect("unique marker reference target");
        assert!(marker.has_tag_name("marker"));
        assert!(positive_number(marker.attribute("markerWidth")));
        assert!(positive_number(marker.attribute("markerHeight")));
        let head = unique_node(marker.children().filter(|node| node.has_tag_name(tag)))
            .expect("one marker head with the expected shape");
        if tag == "circle" {
            assert!(positive_number(head.attribute("r")));
        } else {
            assert!(head.attribute("d").is_some_and(|d| !d.trim().is_empty()));
        }
    }
    let graph = layout.semantic_graph;
    assert_eq!(graph["status"], "available");
    assert_eq!(graph["title"], "Review workflow");
    assert_eq!(graph["description"], "Review can be sent or deferred");
    assert_eq!(graph["edges"], json!([
        {"id":"L_A_B_0", "start":"A", "end":"B", "label":"No", "startMarker":"none", "endMarker":"point", "layoutOnly":false},
        {"id":"L_B_C_0", "start":"B", "end":"C", "label":"", "startMarker":"circle", "endMarker":"circle", "layoutOnly":false},
        {"id":"L_A_C_0", "start":"A", "end":"C", "label":"", "startMarker":"none", "endMarker":"none", "layoutOnly":true},
    ]));
}

#[test]
fn info_renders_a_matching_viewport_and_reachable_version_without_flow_semantics() {
    let layout = rendered("info\n\n");
    let svg = checked_svg(&layout);
    let root = svg.root_element();
    assert!(finite_viewport(root));
    let viewport: Vec<f64> = root.attribute("viewBox").unwrap()
        .split(|c: char| c == ',' || c.is_ascii_whitespace())
        .filter(|value| !value.is_empty())
        .map(|value| value.parse().expect("numeric viewport"))
        .collect();
    assert_eq!(viewport[2], layout.width);
    assert_eq!(viewport[3], layout.height);
    assert_eq!(root.attribute("width").unwrap().parse::<f64>().unwrap(), layout.width);
    assert_eq!(root.attribute("height").unwrap().parse::<f64>().unwrap(), layout.height);

    // The generated version may change; resource text is not a drawn instance.
    let version = unique_node(root.descendants().filter(|node| node.has_tag_name("text")
        && !node.ancestors().any(|ancestor| resource(ancestor)
            || matches!(ancestor.tag_name().name(), "title" | "desc" | "metadata")
            || ancestor.attribute("display") == Some("none")
            || matches!(ancestor.attribute("visibility"), Some("hidden" | "collapse")))
        && node.descendants().filter(Node::is_text).filter_map(|child| child.text())
            .collect::<String>().trim().strip_prefix('v')
            .is_some_and(|value| !value.trim().is_empty())))
        .expect("one reachable generated version text outside resource definitions");
    assert!(version.ancestors().any(|ancestor| ancestor == root));
    assert_eq!(layout.semantic_graph,
        json!({"version": 1, "status": "unavailable", "reason": "unsupported_diagram"}));
}
