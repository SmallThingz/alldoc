use super::*;
use merman::model::families::usecase::{UsecaseDiagramModel, UsecaseLabelType, UsecaseNodeKind};

type Bounds = [f64; 4];

#[derive(Clone, Copy)]
struct Row {
    frame: CapturedFrame,
    clip: Bounds,
    batch: Option<usize>,
}

// The three untransformed container groups were checked by projected_nodes_from_root.
// An operand must fit AndroidSVG float precision even when a later translation cancels it.
fn translation(node: Node<'_, '_>, coordinates: ProjectedCoordinates) -> Option<[f64; 2]> {
    node.attribute("transform")
        .map_or(Some([0., 0.]), |raw| coordinates.translation(raw))
}

fn shape_attributes(node: Node<'_, '_>) -> bool {
    let root = node.document().root_element();
    for ancestor in node.ancestors().filter(Node::is_element) {
        for a in ancestor.attributes() {
            let name = a.name();
            let common = matches!(
                name,
                "id" | "class"
                    | "role"
                    | "style"
                    | "transform"
                    | "fill"
                    | "stroke"
                    | "stroke-width"
                    | "fill-opacity"
                    | "visibility"
                    | "display"
                    | "opacity"
                    | "filter"
                    | "mask"
                    | "clip-path"
            ) || name.starts_with("data-")
                || name.starts_with("aria-");
            let geometry = ancestor == node
                && matches!(
                    name,
                    "x" | "y" | "width" | "height" | "rx" | "ry" | "cx" | "cy"
                );
            let path_data = ancestor == node
                && node.has_tag_name("path")
                && matches!(name, "d" | "stroke-dasharray");
            let viewport = ancestor == root
                && matches!(name, "width" | "height" | "viewBox" | "preserveAspectRatio");
            if a.namespace().is_some() || !(common || geometry || viewport || path_data) {
                return false;
            }
        }
    }
    true
}

// The visible group must be the very note shell whose parent ID AndroidSVG reports.
fn note_shadow_layer<'a>(
    group: Node<'a, '_>,
    strokes: &HashMap<usize, f64>,
    coordinates: ProjectedCoordinates,
    view_box: Bounds,
) -> Option<LabelPaintLayer<'a>> {
    let owner = group.parent_element()?;
    let raw = owner.attribute("data-usecase-id")?;
    let number = raw.strip_prefix("note-")?;
    let ordinal: usize = number.parse().ok()?;
    let id = owner.attribute("id")?;
    if ordinal >= MAX_CLASS_SELECTION_ROWS
        || number != ordinal.to_string()
        || id.strip_prefix("usecase-usecase-") != Some(raw)
        || owner.attribute("data-usecase-kind") != Some("note")
        || owner.attribute("data-look") != Some("neo")
        || !group.has_tag_name("g")
        || group.attributes().len() != 1
        || group.attribute("class") != Some("basic label-container outer-path")
    {
        return None;
    }
    let classes = owner.attribute("class")?;
    if !["node", "default"]
        .into_iter()
        .all(|c| classes.split_ascii_whitespace().any(|token| token == c))
    {
        return None;
    }
    let mut bounds = [
        f64::INFINITY,
        f64::INFINITY,
        f64::NEG_INFINITY,
        f64::NEG_INFINITY,
    ];
    let [x, y] = translation(owner, coordinates)?;
    let mut paths = group.children().filter(Node::is_element);
    let pair = [paths.next()?, paths.next()?];
    if paths.next().is_some() {
        return None;
    }
    for path in pair {
        if !shape_attributes(path)
            || !path.has_tag_name("path")
            || path.first_element_child().is_some()
            || path.attributes().any(|a| {
                a.namespace().is_some()
                    || !matches!(
                        a.name(),
                        "d" | "style" | "stroke" | "fill" | "stroke-width" | "stroke-dasharray"
                    )
            })
        {
            return None;
        }
        let d = path.attribute("d")?;
        if d.len() > 4096 {
            return None;
        }
        let stroke = *strokes.get(&path.range().start)?;
        let [left, top, right, bottom] = merman_render::svg::emitted_class_path_control_bounds(d)?;
        if !coordinates.contains(left, top)
            || !coordinates.contains(right, bottom)
            || !coordinates.contains(stroke, stroke)
        {
            return None;
        }
        // No custom miter limit is admitted by the effective-stroke verifier. The SVG default is four.
        let pad = 4. * stroke;
        let b = [
            x + left - pad,
            y + top - pad,
            x + right + pad,
            y + bottom + pad,
        ];
        if !coordinates.contains(b[0], b[1]) || !coordinates.contains(b[2], b[3]) {
            return None;
        }
        bounds = [
            bounds[0].min(b[0]),
            bounds[1].min(b[1]),
            bounds[2].max(b[2]),
            bounds[3].max(b[3]),
        ];
    }
    Some(LabelPaintLayer {
        bounds: Some(guarded(bounds, view_box)),
        row: None,
        shadow_owner: Some(id),
    })
}

fn shell_bounds(
    node: Node<'_, '_>,
    stroke: f64,
    coordinates: ProjectedCoordinates,
) -> Option<Bounds> {
    if node.first_element_child().is_some() {
        return None;
    }
    if !shape_attributes(node) {
        return None;
    }
    let attr = |name| node.attribute(name)?.parse::<f64>().ok();
    let (x, y, w, h) = if node.has_tag_name("rect") {
        (attr("x")?, attr("y")?, attr("width")?, attr("height")?)
    } else if node.has_tag_name("ellipse") {
        let (cx, cy) = (
            node.attribute("cx").map_or(Some(0.), |_| attr("cx"))?,
            node.attribute("cy").map_or(Some(0.), |_| attr("cy"))?,
        );
        let (rx, ry) = (attr("rx")?, attr("ry")?);
        if !coordinates.contains(cx, cy) || !coordinates.contains(rx, ry) {
            return None;
        }
        (cx - rx, cy - ry, 2. * rx, 2. * ry)
    } else {
        return None;
    };
    if w <= 0.
        || h <= 0.
        || !coordinates.contains(x, y)
        || !coordinates.contains(w, h)
        || !coordinates.contains(x + w, y + h)
        || !coordinates.contains(stroke, stroke)
    {
        return None;
    }
    let [a, b] = translation(node.parent_element()?, coordinates)?;
    let [c, d] = translation(node, coordinates)?;
    let (dx, dy) = (a + c, b + d);
    if !coordinates.contains(dx, dy) {
        return None;
    }
    let result = [
        x + dx - stroke,
        y + dy - stroke,
        x + w + dx + stroke,
        y + h + dy + stroke,
    ];
    (coordinates.contains(result[0], result[1]) && coordinates.contains(result[2], result[3]))
        .then_some(result)
}

fn guarded([l, t, r, b]: Bounds, [_, _, w, h]: Bounds) -> Bounds {
    // Use the same 1/16384-axis room as the shared captured viewport guard.
    [
        l - w / 16384.,
        t - h / 16384.,
        r + w / 16384.,
        b + h / 16384.,
    ]
}

// The receipt owns the glyphs. The visible shape group carries the emitter's raw semantic ID.
fn owned_label<'a>(model: &'a UsecaseDiagramModel, owner: Node<'_, '_>) -> Option<&'a str> {
    if !owner.has_tag_name("g") {
        return None;
    }
    let id = owner.attribute("data-usecase-id")?;
    match owner.attribute("data-usecase-kind")? {
        "note" => {
            let mut notes = model.notes.iter().filter(|note| note.id == id);
            let note = notes.next()?;
            return (notes.next().is_none() && note.label_type == UsecaseLabelType::Text)
                .then_some(note.label.as_str());
        }
        "usecase" => {}
        _ => return None,
    }
    let mut nodes = model.nodes.iter().filter(|node| node.id == id);
    let node = nodes.next()?;
    if nodes.next().is_some()
        || node.label_type != UsecaseLabelType::Text
        || !matches!(
            node.kind,
            UsecaseNodeKind::UseCaseRect | UsecaseNodeKind::UseCaseEllipse
        )
    {
        return None;
    }
    Some(node.label.as_str())
}

fn label_row(
    group: Node<'_, '_>,
    text: &str,
    index: &ProjectedFrameIndex<'_, '_, '_>,
    receipts: &[CapturedPaintReceipt],
    occurrences: &HashMap<usize, usize>,
    view_box: Bounds,
    coordinates: ProjectedCoordinates,
    by_instance: &HashMap<usize, Vec<CapturedFrame>>,
    sources: &[WrappedPaintSource],
    control: &OperationControl,
) -> Option<(CapturedFrame, Bounds, Option<usize>)> {
    if !group.has_tag_name("g")
        || !matches!(
            (
                group.parent_element()?.attribute("data-usecase-kind"),
                group.attribute("class")
            ),
            (Some("usecase"), Some("label" | "label usecase-label"))
                | (Some("note"), Some("label noteLabel"))
        )
    {
        return None;
    }
    let wrapper = group.first_element_child()?;
    if wrapper.next_sibling_element().is_some() {
        return None;
    }
    let instance = projected_label_instance(wrapper)?;
    let frame = **index.by_offset.get(&instance.range().start)?;
    let [a, b] = translation(group.parent_element()?, coordinates)?;
    let [c, d] = translation(group, coordinates)?;
    if frame.matrix != [1., 0., 0., 1., a + c, b + d] {
        return None;
    }
    if let Some(parts) = by_instance.get(&frame.occurrence_offset) {
        let first = *occurrences.get(&frame.group_offset)?;
        let (ordinal, source) = sources
            .iter()
            .enumerate()
            .find(|(_, s)| s.first_receipt == first)?;
        // Plain Usecase paint interprets the authored escape as one logical LF.
        let same_owner_text = if text.contains(r"\n") {
            source.logical == text.replace(r"\n", "\n")
        } else { source.logical == text };
        if !same_owner_text || !wrap_spans_match(source, parts.len()) {
            return None;
        }
        let offsets: Vec<_> = parts.iter().map(|f| f.group_offset).collect();
        if offsets.windows(2).any(|pair| pair[0] >= pair[1]) {
            return None;
        }
        let viewport = index.defs.get(&frame.group_offset)?.parent_element()?;
        let mut children = viewport.children().filter(Node::is_element);
        let back = children.next()?;
        if !back.has_tag_name("rect")
            || back.attribute("style")
                != Some("fill:none;stroke:none;opacity:0;display:inline;transform:none")
            || !children
                .map(|child| child.range().start)
                .eq(offsets.iter().copied())
        {
            return None;
        }
        let mut previous_ink_bottom = None;
        let mut viewport_bounds = None;
        for (i, part) in parts.iter().enumerate() {
            // The caller replays the sticky terminal checkpoint immediately after this bounded scan.
            if control.checkpoint().is_err() {
                return None;
            }
            let index_in_receipts = *occurrences.get(&part.group_offset)?;
            if index_in_receipts != first.checked_add(i)? || part.matrix != frame.matrix {
                return None;
            }
            let receipt = receipts.get(index_in_receipts)?;
            if source.logical.get(source.spans[i].clone())
                != Some(receipt.paint.logical_text.as_str())
            {
                return None;
            }
            let painted = *index.defs.get(&part.group_offset)?;
            let layer = projected_label_layer_with_siblings(
                instance,
                part,
                receipt,
                painted,
                view_box,
                coordinates,
                ProjectedLabel::UsecaseNode,
                &offsets,
            )?;
            let (_, ink) = layer.row?;
            if previous_ink_bottom
                .is_some_and(|bottom| ink[1] <= bottom + 2. * view_box[3] / 16384.)
            {
                return None;
            }
            previous_ink_bottom = Some(ink[3]);
            let bounds = layer.bounds?;
            if viewport_bounds
                .replace(bounds)
                .is_some_and(|prior| prior != bounds)
            {
                return None;
            }
        }
        return Some((frame, viewport_bounds?, Some(ordinal)));
    }
    let paint = *index.defs.get(&frame.group_offset)?;
    let receipt = receipts.get(*occurrences.get(&frame.group_offset)?)?;
    if receipt.paint.logical_text != text {
        return None;
    }
    let layer = projected_label_layer(
        instance,
        &frame,
        receipt,
        paint,
        view_box,
        coordinates,
        ProjectedLabel::UsecaseNode,
    )?;
    layer.row?;
    Some((frame, layer.bounds?, None))
}

fn wrap_spans_match(source: &WrappedPaintSource, count: usize) -> bool {
    if count < 2 || source.spans.len() != count || source.logical.contains(['\r', '\u{ad}']) {
        return false;
    }
    let bytes = source.logical.as_bytes();
    let mut end = 0;
    for (i, r) in source.spans.iter().enumerate() {
        if i > 0 {
            if end == 0
                || !matches!(bytes.get(end), Some(b' ' | b'\n'))
                || !bytes[end - 1].is_ascii_graphic()
                || !bytes.get(end + 1).is_some_and(u8::is_ascii_graphic)
            {
                return false;
            }
            end += 1;
        }
        if r.start != end || r.is_empty() || source.logical.get(r.clone()).is_none_or(|row| row.contains('\n')) {
            return false;
        }
        end = r.end;
    }
    end == bytes.len()
}

fn normalized_clip(bounds: Bounds, [x, y, w, h]: Bounds) -> Option<Bounds> {
    let rect = [
        (bounds[0] - x) / w,
        (bounds[1] - y) / h,
        (bounds[2] - x) / w,
        (bounds[3] - y) / h,
    ];
    rect.into_iter().all(f64::is_finite).then_some(())?;
    let clipped = rect.map(|component| component.clamp(0., 1.));
    (clipped[0] < clipped[2] && clipped[1] < clipped[3]).then_some(clipped)
}

#[cfg(test)]
pub(super) fn observe(
    doc: &Document<'_>,
    model: &UsecaseDiagramModel,
    frames: &[CapturedFrame],
    shell_strokes: &[(usize, f64)],
    receipts: &[CapturedPaintReceipt],
    occurrences: &HashMap<usize, usize>,
    view_box: Bounds,
    control: &OperationControl,
    observer: &mut ClippedSelectionObserver<'_>,
    conditional: Option<&mut SelectionObserver<'_>>,
) -> Result<Option<UsecaseViewportSelection>, Failure> {
    observe_with_groups(
        doc,
        model,
        frames,
        shell_strokes,
        receipts,
        occurrences,
        view_box,
        control,
        observer,
        conditional,
        &[],
        None,
    )
}

pub(super) fn observe_with_groups(
    doc: &Document<'_>,
    model: &UsecaseDiagramModel,
    frames: &[CapturedFrame],
    shell_strokes: &[(usize, f64)],
    receipts: &[CapturedPaintReceipt],
    occurrences: &HashMap<usize, usize>,
    view_box: Bounds,
    control: &OperationControl,
    observer: &mut ClippedSelectionObserver<'_>,
    conditional: Option<&mut SelectionObserver<'_>>,
    sources: &[WrappedPaintSource],
    group_observer: Option<&mut UsecaseGroupObserver<'_>>,
) -> Result<Option<UsecaseViewportSelection>, Failure> {
    let root = doc.root_element();
    if root.attribute("aria-roledescription") != Some("usecase")
        || root.has_attribute("transform")
        || frames.is_empty()
        || frames.len() > MAX_CLASS_SELECTION_ROWS
        || model.nodes.len().saturating_add(model.notes.len()) > MAX_CLASS_SELECTION_ROWS
    {
        return Ok(None);
    }
    let Some(nodes) = projected_nodes_from_root(doc, root) else {
        return Ok(None);
    };
    let Some(coords) = ProjectedCoordinates::new(view_box) else {
        return Ok(None);
    };
    // Only multipart Usecase graphs need a one-to-many physical occurrence index.
    // The global definition and DOM ID checks still run, including when a group is rejected.
    let mut first_frames = Vec::new();
    let mut grouped = HashMap::<usize, Vec<CapturedFrame>>::new();
    let indexed = if group_observer.is_some()
        && frames
            .windows(2)
            .any(|f| f[0].occurrence_offset == f[1].occurrence_offset)
    {
        let mut definitions = HashSet::new();
        let mut first = HashMap::new();
        for &frame in frames {
            checkpoint(control)?;
            if !definitions.insert(frame.group_offset) {
                return Ok(None);
            }
            if let Some(&previous) = first.get(&frame.occurrence_offset) {
                grouped
                    .entry(frame.occurrence_offset)
                    .or_insert_with(|| vec![previous])
                    .push(frame);
            } else {
                first.insert(frame.occurrence_offset, frame);
                first_frames.push(frame);
            }
        }
        first_frames.as_slice()
    } else {
        frames
    };
    let Some(index) = ProjectedFrameIndex::new(doc, indexed, control)? else {
        return Ok(None);
    };
    let shells: HashMap<_, _> = shell_strokes.iter().copied().collect();
    let mut layers = Vec::<(LabelPaintLayer, Option<Row>)>::new();
    let mut owners = HashSet::new();
    for owner in nodes.children().filter(Node::is_element) {
        checkpoint(control)?;
        if layers.len() >= MAX_CLASS_SELECTION_LAYERS {
            return Ok(None);
        }
        let Some(text) = owned_label(model, owner) else {
            layers.push((LabelPaintLayer::UNKNOWN, None));
            continue;
        };
        if !owners.insert(owner.attribute("data-usecase-id")) {
            return Ok(None);
        }
        let mut rows = Vec::new();
        if owner.first_element_child().is_none() {
            layers.push((LabelPaintLayer::UNKNOWN, None));
            continue;
        }
        for child in owner.children().filter(Node::is_element) {
            checkpoint(control)?;
            if layers.len() >= MAX_CLASS_SELECTION_LAYERS {
                return Ok(None);
            }
            let candidate = label_row(
                child,
                text,
                &index,
                receipts,
                occurrences,
                view_box,
                coords,
                &grouped,
                sources,
                control,
            );
            if !grouped.is_empty() {
                checkpoint(control)?;
            }
            if let Some((frame, bounds, batch)) = candidate {
                rows.push(layers.len());
                let row = normalized_clip(bounds, view_box).map(|clip| Row { frame, clip, batch });
                // The whole viewport bounds both the captured glyphs and their hit rectangles.
                let bounds = guarded(bounds, view_box);
                let paint = LabelPaintLayer {
                    bounds: Some(bounds),
                    shadow_owner: None,
                    row: row.as_ref().map(|r| (r.frame.occurrence_offset, bounds)),
                };
                layers.push((paint, row));
            } else {
                let bounds = shells
                    .get(&child.range().start)
                    .and_then(|stroke| shell_bounds(child, *stroke, coords));
                let layer = bounds
                    .map(|b| LabelPaintLayer {
                        bounds: Some(guarded(b, view_box)),
                        shadow_owner: None,
                        row: None,
                    })
                    .or_else(|| {
                        conditional
                            .as_ref()
                            .and_then(|_| note_shadow_layer(child, &shells, coords, view_box))
                    })
                    .unwrap_or(LabelPaintLayer::UNKNOWN);
                layers.push((layer, None));
            }
        }
        if rows.len() != 1 {
            for index in rows {
                layers[index].0.row = None;
                layers[index].1 = None;
            }
        }
    }
    let mut later = Vec::with_capacity(layers.len());
    let mut accepted = Vec::new();
    for &(paint, row) in layers.iter().rev() {
        let bounds = paint.bounds.filter(|_| paint.shadow_owner.is_none());
        checkpoint(control)?;
        if let (Some(b), Some(row)) = (bounds, row)
            && class_row_unobscured(b, &later)
        {
            accepted.push(row);
        }
        later.push(bounds);
    }
    let direct_count = accepted.len();
    let has_composite = layers
        .iter()
        .any(|(_, r)| r.is_some_and(|row| row.batch.is_some()));
    // Keep the existing independently verified singleton baseline available if the richer packet cannot be admitted.
    for row in accepted.iter().rev().filter(|row| row.batch.is_none()) {
        checkpoint(control)?;
        observer(
            &receipts[occurrences[&row.frame.group_offset]],
            row.frame.matrix,
            view_box,
            Some(row.clip),
        )?;
    }
    if has_composite && let Some(collect) = group_observer {
        let total = layers.iter().filter(|(_, row)| row.is_some()).count();
        let proof = if conditional.is_some() && direct_count > 0 && direct_count < total {
            let paints: Vec<_> = layers.iter().map(|(paint, _)| *paint).collect();
            label_viewport_proof(&paints, total, view_box, control)?
        } else {
            None
        };
        let direct: HashSet<_> = accepted.iter().map(|r| r.frame.occurrence_offset).collect();
        for (_, row) in layers {
            let Some(row) = row else { continue };
            checkpoint(control)?;
            let is_direct = direct.contains(&row.frame.occurrence_offset);
            if !is_direct && proof.is_none() {
                continue;
            }
            let first = occurrences[&row.frame.group_offset];
            let singleton = [0..receipts[first].paint.logical_text.len()];
            let (text, spans) = match row.batch {
                Some(index) => (
                    sources[index].logical.as_str(),
                    sources[index].spans.as_slice(),
                ),
                None => (receipts[first].paint.logical_text.as_str(), &singleton[..]),
            };
            collect(UsecasePaintOwner {
                text,
                spans,
                receipts: &receipts[first..first + spans.len()],
                matrix: row.frame.matrix,
                view_box,
                clip: row.clip,
                direct: is_direct,
                conditional: proof.is_some(),
            })?;
        }
        return Ok(proof.map(|viewport| UsecaseViewportSelection {
            viewport,
            clips: Vec::new(),
            already_clipped: true,
        }));
    }
    let Some(observe) = conditional else {
        return Ok(None);
    };
    let total = layers.iter().filter(|(_, row)| row.is_some()).count();
    if direct_count == 0 || direct_count == total {
        return Ok(None);
    }
    let paints: Vec<_> = layers.iter().map(|(paint, _)| *paint).collect();
    let Some(proof) = label_viewport_proof(&paints, total, view_box, control)? else {
        return Ok(None);
    };
    let mut clips = Vec::with_capacity(total);
    for (_, row) in layers {
        if let Some(row) = row {
            checkpoint(control)?;
            let receipt = &receipts[occurrences[&row.frame.group_offset]];
            observe(receipt, row.frame.matrix, view_box)?;
            clips.push((receipt.paint.logical_text.clone(), row.clip));
        }
    }
    Ok(Some(UsecaseViewportSelection {
        viewport: proof,
        clips,
        already_clipped: false,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use merman_render::svg::CapturedPaintDocument as Document;

    #[test]
    fn source_span_join_accepts_visible_ascii_punctuation_and_rejects_non_graphic_flanks() {
        for (left, right, expected) in [("Generated,", "note", true), ("Generated", "(note)", true),
            ("Generated", "\u{0308}note", false), ("Generated\t", "note", false)] {
            let logical = format!("{left} {right}");
            let spans = vec![0..left.len(), left.len() + 1..logical.len()];
            let owner = WrappedPaintSource { first_receipt: 0, logical, spans };
            assert_eq!(wrap_spans_match(&owner, 2), expected);
        }
    }

    #[test]
    fn equal_captions_remain_bound_to_the_emitted_raw_node_id() {
        let artifact = presentation_renderer()
            .prepare_presentation(
                "usecase-beta\nA[Same]\nB[Same]\nsystemBoundary C\nend",
                OperationControl::new(),
            )
            .unwrap()
            .unwrap();
        let prepared = artifact.prepared_source();
        let model = prepared.usecase_model().unwrap();
        let svg = Document::parse("<svg><g data-usecase-id='B' data-usecase-kind='usecase'/><g data-usecase-id='C' data-usecase-kind='usecase'/><g data-usecase-id='A' data-usecase-kind='note'/></svg>").unwrap();
        let owners: Vec<_> = svg
            .root_element()
            .children()
            .filter(Node::is_element)
            .map(|owner| owned_label(model, owner))
            .collect();
        assert_eq!(owners, [Some("Same"), None, None]);
    }

    #[test]
    fn note_identity_uses_the_resolved_note_not_its_target_or_its_caption() {
        let artifact = presentation_renderer()
            .prepare_presentation(
                "usecase-beta\nA[Shared]\nnote for A \"Shared\"",
                OperationControl::new(),
            )
            .unwrap()
            .unwrap();
        let prepared = artifact.prepared_source();
        let model = prepared.usecase_model().unwrap();
        let note = &model.notes[0];
        assert_eq!(note.label, "Shared");
        let markup = format!(
            "<svg><g data-usecase-kind='note' data-usecase-id='{}'/><g data-usecase-kind='note' data-usecase-id='A'/><g data-usecase-kind='usecase' data-usecase-id='{}'/></svg>",
            note.id, note.id
        );
        let doc = Document::parse(&markup).unwrap();
        let owners: Vec<_> = doc
            .root_element()
            .children()
            .filter(Node::is_element)
            .map(|node| owned_label(model, node))
            .collect();
        assert_eq!(owners, [Some("Shared"), None, None]);
    }

    #[test]
    fn nested_clip_intersects_fractional_root_viewport() {
        assert_eq!(
            normalized_clip([-20., 0., 20., 60.], [-10., -20., 40., 80.]),
            Some([0., 0.25, 0.75, 1.])
        );
        assert_eq!(
            normalized_clip([32., 0., 42., 60.], [-10., -20., 40., 80.]),
            None
        );
    }

    #[test]
    fn later_shell_rejects_float_cancellation_and_near_contact() {
        let viewport = [0., 0., 100., 100.];
        let coordinates = ProjectedCoordinates::new(viewport).unwrap();
        let svg = Document::parse("<svg><g transform='translate(16777217,0)'><rect x='0' y='0' width='10' height='10' transform='translate(-16777216,0)'/></g></svg>").unwrap();
        let shell = svg
            .descendants()
            .find(|node| node.has_tag_name("rect"))
            .unwrap();
        assert_eq!(shell_bounds(shell, 1., coordinates), None);
        let a = guarded([0., 0., 20., 10.], viewport);
        let adjacent = guarded([20.000001, 0., 30., 10.], viewport);
        assert!(!class_row_unobscured(a, &[Some(adjacent)]));
    }

    #[test]
    fn same_caption_rows_follow_distinct_visible_instances_and_later_paint() {
        let artifact = presentation_renderer()
            .prepare_presentation(
                "usecase-beta\nA[Owned]\nB[Owned]\nnote for A \"Owned\"",
                OperationControl::new(),
            )
            .unwrap()
            .unwrap();
        let prepared = artifact.prepared_source();
        let model = prepared.usecase_model().unwrap();
        let path = paint_receipt_tests::group();
        let viewport = "overflow:hidden;opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none;font-family:sans-serif;font-size:12px";
        let definition = |id| {
            format!(
                r#"<defs><g id="def-{id}"><svg x="0" y="0" width="16" height="12" viewBox="0 0 16 12" preserveAspectRatio="none" style="{viewport}">{path}</svg></g></defs>"#
            )
        };
        let node = |id, x, definition| {
            format!(
                r##"<g data-usecase-id="{id}" data-usecase-kind="usecase" transform="translate({x},10)"><rect x="-2" y="-2" width="20" height="16"/><g class="label"><g class="merman-foreignobject-fallback" data-merman-foreignobject="fallback" data-merman-source-classes="node label" style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:matrix(1 0 0 1 0 0)"><use x="0" y="0" href="#def-{definition}" style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none"/></g></g></g>"##
            )
        };
        let document = |x, shared| {
            format!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" aria-roledescription="usecase" viewBox="0 0 160 40"><g><g class="root"><g class="nodes">{}{}</g></g></g>{}{}</svg>"#,
                node("A", 10, "A"),
                node("B", x, if shared { "A" } else { "B" }),
                definition("A"),
                if shared {
                    String::new()
                } else {
                    definition("B")
                }
            )
        };
        let control = OperationControl::new();
        let session = paint_session(&control).unwrap();
        let with_unknown = document(100, false).replace(
            "<g data-usecase-id=\"B\"",
            "<circle cx='50' cy='25' r='12'/><g data-usecase-id=\"B\"",
        );
        let source_node = node("B", 100, "B");
        let note_body = source_node
            .replace(
                "data-usecase-id=\"B\"",
                &format!("data-usecase-id=\"{}\"", model.notes[0].id),
            )
            .replace(
                "data-usecase-kind=\"usecase\"",
                "data-usecase-kind=\"note\"",
            );
        let wrong_role = document(100, false).replace(&source_node, &note_body);
        let note = document(100, false).replace(
            &source_node,
            &note_body.replace("class=\"label\"", "class=\"label noteLabel\""),
        );
        let with_note_shadow = |x| {
            let changed = note.replace("data-usecase-kind=\"note\"", "id=\"usecase-usecase-note-0\" class=\"node default usecase-note\" data-look=\"neo\" data-usecase-kind=\"note\"")
                .replace("translate(100,10)",&format!("translate({x},10)"))
                .replace("viewBox=\"0 0 160 40\">", "viewBox=\"0 0 160 40\"><style>.usecase-note .outer-path{filter:drop-shadow(1px 2px 2px rgba(185, 185, 185, 1))}</style>");
            let body = changed.find("id=\"usecase-usecase-note-0\"").unwrap();
            let start = changed[body..].find("<rect").unwrap() + body;
            let end = changed[start..].find("/>").unwrap() + start + 2;
            let mut result = changed;
            result.replace_range(start..end,r##"<g class="basic label-container outer-path"><path d="M-70 -22 L70 -22 L70 22 L-70 22" stroke="none" stroke-width="0" fill="#fff5ad"/><path d="M-70 -22 C-21.17116473870226 -22, 27.65767052259548 -22, 70 -22 M-70 -22 C-27.499854408202395 -22, 15.000291183595209 -22, 70 -22 M70 -22 C70 -6.091441108158847, 70 9.817117783682306, 70 22 M70 -22 C70 -7.924696140359288, 70 6.150607719281425, 70 22 M70 22 C33.17848913637533 22, -3.6430217272493337 22, -70 22 M70 22 C41.46909289761027 22, 12.938185795220534 22, -70 22 M-70 22 C-70 11.412046656192047, -70 0.8240933123840932, -70 -22 M-70 22 C-70 5.818153140219351, -70 -10.363693719561297, -70 -22" stroke="#aaaa33" stroke-width="1.3" fill="none" stroke-dasharray="0 0"/></g>"##);
            result
        };
        let disjoint_shadow = with_note_shadow(130);
        let overlap_shadow = with_note_shadow(10);
        for (svg, expected) in [
            (disjoint_shadow.clone(), vec![(1, 130.)]),
            (overlap_shadow, vec![(1, 10.)]),
            (note, vec![(1, 100.)]),
            (wrong_role, vec![]),
            (document(100, false), vec![(0, 10.), (1, 100.)]),
            (document(10, false), vec![(1, 10.)]),
            (with_unknown, vec![(1, 100.)]),
        ] {
            let doc = Document::parse(&svg).unwrap();
            let mut shells = Vec::new();
            let frames = merman_render::svg::usecase_paint_candidates_for_viewport(
                &svg,
                &session,
                &mut shells,
                true,
            )
            .unwrap();
            let receipts = [
                paint_receipt_tests::receipt(),
                paint_receipt_tests::receipt(),
            ];
            let mut occurrences = HashMap::new();
            validate_paint_occurrences(&doc, &receipts, &control, false, Some(&mut occurrences))
                .unwrap();
            let mut conditional_rows = Vec::new();
            let mut observed = Vec::new();
            let proof = observe(
                &doc,
                model,
                &frames,
                &shells,
                &receipts,
                &occurrences,
                [0., 0., 160., 40.],
                &control,
                &mut |receipt, matrix, _, clip| {
                    assert_eq!(receipt.paint.logical_text, "Owned");
                    let x = matrix[4];
                    assert_eq!(clip, Some([x / 160., 0.25, (x + 16.) / 160., 0.55]));
                    let slot = receipts
                        .iter()
                        .position(|r| std::ptr::eq(receipt, r))
                        .unwrap();
                    observed.push((slot, x));
                    Ok(())
                },
                Some(&mut |receipt, matrix, _| {
                    conditional_rows.push((
                        receipts
                            .iter()
                            .position(|r| std::ptr::eq(receipt, r))
                            .unwrap(),
                        matrix[4],
                    ));
                    Ok(())
                }),
            )
            .unwrap();
            assert_eq!(observed, expected);
            if svg == disjoint_shadow {
                let proof = proof.unwrap();
                assert_eq!(conditional_rows, [(0, 10.), (1, 130.)]);
                assert_eq!(proof.viewport.expected_labels, 2);
                assert_eq!(proof.viewport.checks.len(), 1);
                assert_eq!(proof.viewport.checks[0].owner, "usecase-usecase-note-0");
                assert_eq!(proof.clips[0].1, [10. / 160., 0.25, 26. / 160., 0.55]);
                assert_eq!(proof.clips[1].1, [130. / 160., 0.25, 146. / 160., 0.55]);
            } else {
                assert!(proof.is_none());
                assert!(conditional_rows.is_empty());
            }
        }
        // Two distinct captured paint placements belong to ONE physical A instance.
        // B remains independently selectable when A's source or one of its sibling marks is unproved.
        let wrapped_source = presentation_renderer().prepare_presentation(
            "usecase-beta\nA[Go Go]\nB[Owned]", OperationControl::new()).unwrap().unwrap();
        let prepared_wrapped=wrapped_source.prepared_source();
        let wrapped_model=prepared_wrapped.usecase_model().unwrap();
        let part=|binding:&str,y:i32| {
            let mut receipt=paint_receipt_tests::receipt();
            receipt.baseline=y as f64;
            let paint=std::sync::Arc::make_mut(&mut receipt.paint);
            paint.binding_id=binding.into(); paint.logical_text="Go".into();
            let group=paint_receipt_tests::group().replace("captured-1",binding)
                .replace("translate(2 7)",&format!("translate(2 {y})"))
                .replace("matrix(1,0,0,1,2,7)",&format!("matrix(1,0,0,1,2,{y})"));
            (receipt,group)
        };
        let (one,first_paint)=part("wrapped-a-1",4);
        let (two,second_paint)=part("wrapped-a-2",10);
        let paints=[one,two,paint_receipt_tests::receipt()];
        let transparent=r#"<rect x="0" y="0" width="16" height="12" style="fill:none;stroke:none;opacity:0;display:inline;transform:none"/>"#;
        let original=document(100,false);
        let insert=|body:String|original.replacen(&paint_receipt_tests::group(),&body,1);
        let good=insert(format!("{transparent}{first_paint}{second_paint}"));
        let unexpected=insert(format!("{transparent}{first_paint}<circle r='1'/>{second_paint}"));
        let reordered=insert(format!("{transparent}{second_paint}{first_paint}"));
        for (svg,spans,expected_group) in [(&good,vec![0..2,3..5],true),(&good,vec![0..2,2..5],false),
            (&unexpected,vec![0..2,3..5],false),(&reordered,vec![0..2,3..5],false)] {
            let doc=Document::parse(svg).unwrap(); let mut shells=Vec::new();
            let frames=merman_render::svg::usecase_paint_candidates(svg,&session,&mut shells).unwrap();
            let mut occurrences=HashMap::new();
            validate_paint_occurrences(&doc,&paints,&control,false,Some(&mut occurrences)).unwrap();
            let sources=[WrappedPaintSource{first_receipt:0,logical:"Go Go".into(),spans}];
            let mut singles=Vec::new(); let mut owners=Vec::new();
            let proof=observe_with_groups(&doc,wrapped_model,&frames,&shells,&paints,&occurrences,[0.,0.,160.,40.],&control,
                &mut |receipt,_,_,_|{singles.push(receipt.paint.binding_id.clone());Ok(())},None,&sources,Some(&mut |owner| {
                    owners.push((owner.text.to_owned(),owner.receipts.iter().map(|r|r.paint.binding_id.as_str().to_owned()).collect::<Vec<_>>()));
                    assert!(owner.direct && !owner.conditional); Ok(())
                })).unwrap();
            assert!(proof.is_none()); assert_eq!(singles,["captured-1"]);
            if expected_group {
                assert_eq!(owners,[(String::from("Go Go"),vec![String::from("wrapped-a-1"),String::from("wrapped-a-2")]),
                    (String::from("Owned"),vec![String::from("captured-1")])]);
            } else {assert!(owners.is_empty());}
        }
        // The plain renderer keeps the raw escape in the model and measures two source rows.
        let hard = presentation_renderer().prepare_presentation(
            "usecase-beta\nA[Go\\nGo]\nB[Owned]", OperationControl::new()).unwrap().unwrap();
        let hard_source = hard.prepared_source();
        let hard_model = hard_source.usecase_model().unwrap();
        let hard_doc = Document::parse(&good).unwrap();
        let mut hard_shells = Vec::new();
        let frames = merman_render::svg::usecase_paint_candidates(&good, &session, &mut hard_shells).unwrap();
        let mut occurrences = HashMap::new();
        validate_paint_occurrences(&hard_doc, &paints, &control, false, Some(&mut occurrences)).unwrap();
        for (model, logical, accepted) in [(hard_model, "Go\nGo", true), (wrapped_model, "Go\nGo", false),
            (hard_model, "Go Go", false)] {
            let sources = [WrappedPaintSource { first_receipt: 0, logical: logical.into(), spans: vec![0..2, 3..5] }];
            let mut grouped = Vec::new();
            observe_with_groups(&hard_doc, model, &frames, &hard_shells, &paints, &occurrences, [0.,0.,160.,40.], &control,
                &mut |_,_,_,_| Ok(()), None, &sources, Some(&mut |owner| {
                    if owner.receipts.len() == 2 { grouped.push(owner.text.to_owned()); }
                    Ok(())
                })).unwrap();
            assert_eq!(grouped, if accepted { vec!["Go\nGo".to_owned()] } else { vec![] });
        }
        let shared = document(100, true);
        let doc = Document::parse(&shared).unwrap();
        assert!(
            merman_render::svg::usecase_paint_candidates(&shared, &session, &mut Vec::new())
                .unwrap()
                .is_empty()
        );
        assert!(
            validate_paint_occurrences(
                &doc,
                &[paint_receipt_tests::receipt()],
                &control,
                false,
                None
            )
            .is_err()
        );
    }
}
