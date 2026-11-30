//! Result-owned selection geometry for verified label paint.
//! Limits mirror existing PageText/NativeDiagramOutput contracts; no new allowance.
use serde_json::{Value, json};
use std::{collections::BTreeSet, ops::Range};

pub const MAX_TEXT_UTF16: usize = 131_072;
pub const MAX_CLUSTERS: usize = 8_192;
pub const MAX_RESULT_BYTES: usize = 65_536 + 131_072;

#[derive(Clone, Debug)]
pub struct LocalCluster {
    pub bytes: Range<usize>,
    pub x: f64,
    pub advance: f64,
    pub ascent: f64,
    pub descent: f64,
    pub rtl: bool,
}

/// Maps the actual local label baseline frame to the emitted root viewBox frame.
/// Coefficients must come from emitted numeric values, including renderer rounding.
#[derive(Clone, Copy, Debug)]
pub struct PaintFrame {
    pub matrix: [f64; 6],   // SVG a,b,c,d,e,f
    pub view_box: [f64; 4], // emitted x,y,width,height
}

#[derive(Debug, PartialEq, Eq)]
pub enum GeometryError {
    InvalidCluster,
    InvalidFrame,
    Cancelled,
    MetadataLimit,
}

#[derive(Default, PartialEq, Eq)]
enum LabelOrder { #[default] Paint, Sequence, Er, State, Kanban, Pie, Gantt }

const USECASE_FRAME_LIMIT: usize = 128;

struct UsecaseSoftWraps {
    source_sha256: String,
    separators: Vec<usize>,
}

#[derive(Default)]
pub struct TextGeometry {
    text: String,
    utf16: usize,
    clusters: Vec<Value>,
    reasons: BTreeSet<&'static str>,
    labels: usize,
    usecase_wraps: Option<Box<UsecaseSoftWraps>>,
    usecase_hard_breaks: usize,
    coverage_complete: bool,
    label_order: LabelOrder,
    min_vector_gap: Option<f64>,
    view_box: Option<[f64; 4]>,
}

impl TextGeometry {
    pub fn has_usecase_multiline_owner(&self) -> bool {
        self.usecase_hard_breaks != 0 || self.usecase_wraps.is_some()
    }

    pub fn accepted_labels(&self) -> usize {
        self.labels
    }

    pub fn omit(&mut self, reason: &'static str) {
        self.reasons.insert(reason);
    }

    /// Only an emitter that accounted for every rendered label may call this.
    /// Omitted unsupported labels still keep the result partial.
    pub fn complete_label_inventory(&mut self) {
        self.coverage_complete = true;
    }

    pub fn complete_sequence_label_inventory(&mut self, expected_labels: usize) {
        if self.label_order == LabelOrder::Sequence && self.labels == expected_labels {
            self.complete_label_inventory();
        }
    }

    /// Intersect advance rectangles with each verified single-line label viewport.
    /// The caller has proved the full painted ink and every later layer independently.
    /// The emitter must have accounted for every row, its backing and its later paint.
    pub fn complete_clipped_inventory(
        &mut self,
        rows: &[(String, [f64; 4])],
        gap: f64,
        mut checkpoint: impl FnMut() -> Result<(), GeometryError>,
    ) -> Result<bool, GeometryError> {
        checkpoint()?;
        if !gap.is_finite() || gap <= 0. || !self.intersect_owned_clips(rows,&mut checkpoint)? { return Ok(false); }
        self.min_vector_gap = Some(gap);
        self.complete_label_inventory();
        Ok(true)
    }

    /// Commit all clipped advances together only after every captured label matches its own occurrence.
    pub fn intersect_owned_clips(&mut self, rows: &[(String,[f64;4])],
        mut checkpoint: impl FnMut() -> Result<(), GeometryError>) -> Result<bool,GeometryError> {
        checkpoint()?;
        if rows.is_empty() || rows.len() != self.labels || !self.reasons.is_empty()
            || self.label_order != LabelOrder::Paint {
            return Ok(false);
        }
        let mut labels = self.text.split('\n');
        let mut offset = 0usize;
        let mut changes = Vec::new();
        let mut clusters = self.clusters.iter().enumerate();
        for (expected, clip) in rows {
            checkpoint()?;
            if expected.is_empty() || labels.next() != Some(expected.as_str())
                || !clip.iter().all(|value| (0.0..=1.0).contains(value))
                || clip[0] >= clip[2] || clip[1] >= clip[3] {
                return Ok(false);
            }
            let end = offset + expected.encode_utf16().count();
            while offset < end {
                checkpoint()?;
                let Some((index, cluster)) = clusters.next() else { return Ok(false) };
                let Some(next) = cluster["end"].as_u64() else { return Ok(false) };
                if cluster["start"].as_u64() != Some(offset as u64)
                    || next <= offset as u64 || next > end as u64 { return Ok(false); }
                offset = next as usize;
                let mut rect = [0.0; 4];
                let mut changed = false;
                for (i, key) in ["left", "top", "right", "bottom"].iter().enumerate() {
                    let Some(value) = cluster[*key].as_f64() else { return Ok(false) };
                    if !value.is_finite() { return Ok(false); }
                    rect[i] = if i < 2 { value.max(clip[i]) } else { value.min(clip[i]) };
                    changed |= rect[i] != value;
                }
                if rect[0] >= rect[2] || rect[1] >= rect[3] { return Ok(false); }
                if changed { changes.push((index, rect)); }
            }
            offset += 1; // UTF-16 newline between emitted labels.
        }
        if labels.next().is_some() || clusters.next().is_some() { return Ok(false); }
        checkpoint()?;
        for (index, rect) in changes {
            for (key, value) in ["left", "top", "right", "bottom"].into_iter().zip(rect) {
                self.clusters[index][key] = json!(value);
            }
        }
        Ok(true)
    }

    /// Commit one verified Usecase occurrence. Each fragment in the private draft came from
    /// the ordinary captured-glyph observer with this occurrence's actual viewport clip.
    /// Source spans are UTF-8 byte ranges from line planning. Cluster offsets are UTF-16.
    pub fn commit_usecase_owner(&mut self, draft: &TextGeometry, logical: &str,
        spans: &[Range<usize>], source_sha256: &str,
        mut checkpoint: impl FnMut() -> Result<(), GeometryError>,
    ) -> Result<bool, GeometryError> {
        checkpoint()?;
        if spans.is_empty() || spans.len() > USECASE_FRAME_LIMIT || draft.labels != spans.len()
            || draft.clusters.is_empty() || draft.text.len() != logical.len()
            || draft.view_box.is_none() || self.view_box.is_some_and(|v| Some(v) != draft.view_box)
            || draft.usecase_wraps.is_some() || draft.label_order != LabelOrder::Paint
            || self.label_order != LabelOrder::Paint || draft.coverage_complete || self.coverage_complete
            || self.min_vector_gap.is_some() || draft.min_vector_gap.is_some()
            || !draft.reasons.is_empty() || !self.reasons.is_empty()
            || source_sha256.len() != 64 || !source_sha256.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
            || self.usecase_wraps.as_ref().is_some_and(|w| w.source_sha256 != source_sha256) {
            return Ok(false);
        }
        let existing_gaps = self.usecase_wraps.as_ref().map_or(0, |w| w.separators.len());
        let base = self.utf16 + usize::from(self.labels != 0);
        if self.labels + existing_gaps + self.usecase_hard_breaks + spans.len() > USECASE_FRAME_LIMIT
            || base + draft.utf16 > MAX_TEXT_UTF16 || self.clusters.len() + draft.clusters.len() > MAX_CLUSTERS {
            return Ok(false);
        }
        let mut pending = Vec::with_capacity(draft.clusters.len());
        let mut separators = Vec::with_capacity(spans.len() - 1);
        let mut clusters = draft.clusters.iter();
        let mut byte_end = 0;
        let mut utf16 = 0;
        let mut prior_bottom: Option<f64> = None;
        for (i, span) in spans.iter().enumerate() {
            checkpoint()?;
            if i != 0 {
                let bytes = logical.as_bytes();
                if byte_end == 0 || !matches!(bytes.get(byte_end), Some(b' ' | b'\n'))
                    || !bytes[byte_end - 1].is_ascii_graphic()
                    || !bytes.get(byte_end + 1).is_some_and(u8::is_ascii_graphic)
                    || draft.text.as_bytes().get(byte_end) != Some(&b'\n') { return Ok(false); }
                if bytes[byte_end] == b' ' { separators.push(base + utf16); }
                byte_end += 1;
                utf16 += 1;
            }
            let Some(fragment) = logical.get(span.clone()) else { return Ok(false) };
            if span.start != byte_end || fragment.is_empty() || fragment.contains(['\r', '\n'])
                || (spans.len() > 1 && fragment.contains('\u{00ad}'))
                || draft.text.get(span.clone()) != Some(fragment) { return Ok(false); }
            byte_end = span.end;
            let line_end = utf16 + fragment.encode_utf16().count();
            let mut top = 1.0_f64;
            let mut bottom = 0.0_f64;
            while utf16 < line_end {
                checkpoint()?;
                let Some(cluster) = clusters.next() else { return Ok(false) };
                let Some(end) = cluster["end"].as_u64() else { return Ok(false) };
                let [Some(l), Some(t), Some(r), Some(b)] = ["left", "top", "right", "bottom"]
                    .map(|key| cluster[key].as_f64()) else { return Ok(false) };
                if cluster["start"].as_u64() != Some(utf16 as u64) || end <= utf16 as u64 || end > line_end as u64
                    || cluster["rtl"].as_bool() != Some(false) || ![l,t,r,b].iter().all(|v| (0.0..=1.0).contains(v))
                    // The Android receiver constructs Float rectangles. A clipped sliver must remain hittable there.
                    || (l as f32) >= r as f32 || (t as f32) >= b as f32 { return Ok(false); }
                top = top.min(t);
                bottom = bottom.max(b);
                let mut placed = cluster.clone();
                placed["start"] = Value::from(base + utf16);
                utf16 = end as usize;
                placed["end"] = Value::from(base + utf16);
                pending.push(placed);
            }
            // Guard both real hit envelopes by one 1/16384 normalized-axis margin.
            if prior_bottom.is_some_and(|last| last + 1.0 / 16384.0 >= top - 1.0 / 16384.0) { return Ok(false); }
            prior_bottom = Some(bottom);
        }
        if byte_end != logical.len() || utf16 != draft.utf16 || clusters.next().is_some() { return Ok(false); }
        checkpoint()?;
        if self.labels != 0 { self.text.push('\n'); }
        self.text.push_str(logical);
        self.utf16 = base + utf16;
        self.labels += 1;
        self.usecase_hard_breaks += spans.len() - 1 - separators.len();
        self.clusters.extend(pending);
        self.view_box = draft.view_box;
        if !separators.is_empty() {
            self.usecase_wraps.get_or_insert_with(|| Box::new(UsecaseSoftWraps {
                source_sha256: source_sha256.to_owned(), separators: Vec::new(),
            })).separators.extend(separators);
        }
        Ok(true)
    }

    /// Records one verified emission in paint order. Sequence reading order is applied
    /// only after all accepted occurrences have supplied their hit rectangles.
    pub fn accept_label(
        &mut self,
        text: &str,
        local: &[LocalCluster],
        frame: PaintFrame,
        cancelled: impl FnMut() -> bool,
    ) -> Result<(), GeometryError> {
        self.accept_label_in_bounds(text, local, frame, None, cancelled)
    }

    /// A verified complete painter may trim advance padding within an ink-free gutter.
    pub fn accept_label_in_bounds(&mut self, text: &str, local: &[LocalCluster], frame: PaintFrame,
        clip: Option<[f64;4]>, mut cancelled: impl FnMut() -> bool,
    ) -> Result<(), GeometryError> {
        if cancelled() {
            return Err(GeometryError::Cancelled);
        }
        let [a, b, c, d, e, f] = frame.matrix;
        let [vx, vy, vw, vh] = frame.view_box;
        if !frame
            .matrix
            .into_iter()
            .chain(frame.view_box)
            .all(f64::is_finite)
            || vw <= 0.0
            || vh <= 0.0
        {
            return Err(GeometryError::InvalidFrame);
        }
        if self
            .view_box
            .is_some_and(|current| current != frame.view_box)
        {
            return Err(GeometryError::InvalidFrame);
        }
        // PageText can represent rectangles, not rotated, sheared or reflected
        // hit regions. Do not substitute their larger axis-aligned enclosure.
        if b != 0.0 || c != 0.0 || a <= 0.0 || d <= 0.0 {
            self.omit("unsupported_transform");
            return Ok(());
        }
        if clip.is_some_and(|r| !r.iter().all(|x| (0.0..=1.0).contains(x)) || r[0]>=r[2] || r[1]>=r[3]) { return Err(GeometryError::InvalidFrame); }
        if text.is_empty() {
            return Ok(());
        }
        let added = text.encode_utf16().count();
        let separator = usize::from(self.labels != 0);
        if self
            .utf16
            .checked_add(separator)
            .and_then(|n| n.checked_add(added))
            .is_none_or(|n| n > MAX_TEXT_UTF16)
            || self
                .clusters
                .len()
                .checked_add(local.len())
                .is_none_or(|n| n > MAX_CLUSTERS)
        {
            self.omit("resource_limit");
            return Ok(());
        }
        let mut ordered: Vec<_> = local.iter().collect();
        ordered.sort_by_key(|cluster| (cluster.bytes.start, cluster.bytes.end));
        let mut byte_end = 0;
        let mut local_utf16 = 0;
        let mut pending = Vec::with_capacity(ordered.len());
        let mut reasons = BTreeSet::new();
        for cluster in ordered {
            if cancelled() {
                return Err(GeometryError::Cancelled);
            }
            if cluster.bytes.start != byte_end
                || cluster.bytes.end <= cluster.bytes.start
                || cluster.bytes.end > text.len()
                || !text.is_char_boundary(cluster.bytes.start)
                || !text.is_char_boundary(cluster.bytes.end)
                || ![cluster.x, cluster.advance, cluster.ascent, cluster.descent]
                    .into_iter()
                    .all(f64::is_finite)
                || cluster.advance < 0.0
                || cluster.ascent < 0.0
                || cluster.descent < 0.0
            {
                return Err(GeometryError::InvalidCluster);
            }
            let start = self.utf16 + separator + local_utf16;
            local_utf16 += text[cluster.bytes.clone()].encode_utf16().count();
            let end = self.utf16 + separator + local_utf16;
            byte_end = cluster.bytes.end;
            let rect = [
                (a * cluster.x + e - vx) / vw,
                (d * (-cluster.ascent) + f - vy) / vh,
                (a * (cluster.x + cluster.advance) + e - vx) / vw,
                (d * cluster.descent + f - vy) / vh,
            ];
            if !rect.into_iter().all(f64::is_finite) {
                return Err(GeometryError::InvalidFrame);
            }
            let rect = match clip {
                Some(c) => [rect[0].max(c[0]), rect[1].max(c[1]), rect[2].min(c[2]), rect[3].min(c[3])],
                None => rect,
            };
            if rect[2] <= rect[0] || rect[3] <= rect[1] {
                reasons.insert("zero_area_cluster");
                continue;
            }
            if rect.into_iter().any(|n| !(0.0..=1.0).contains(&n)) {
                // Clamping would invent a differently shaped hit region.
                reasons.insert("outside_viewport");
                continue;
            }
            pending.push(json!({"start":start,"end":end,"left":rect[0],"top":rect[1],
                "right":rect[2],"bottom":rect[3],"rtl":cluster.rtl}));
        }
        if byte_end != text.len() || local_utf16 != added {
            return Err(GeometryError::InvalidCluster);
        }
        if cancelled() {
            return Err(GeometryError::Cancelled);
        }
        // A partially hittable label would let a range silently copy unsupported
        // intervening characters. Keep omissions atomic at the logical label.
        if !reasons.is_empty() {
            self.reasons.extend(reasons);
            return Ok(());
        }
        if pending.is_empty() {
            self.reasons.extend(reasons);
            self.omit("no_selectable_cluster");
            return Ok(());
        }
        if separator != 0 {
            self.text.push('\n');
        }
        self.text.push_str(text);
        self.utf16 += separator + added;
        self.clusters.extend(pending);
        self.reasons.extend(reasons);
        self.labels += 1;
        self.view_box = Some(frame.view_box);
        Ok(())
    }

    /// Keep the same last-containing glyph at every direct hit, including shared Float edges.
    /// In whitespace, the reader still prefers the prior endpoint on an exact nearest-caret tie,
    /// then the earliest logical occurrence in the published order.
    /// The supplied permutation is bounded by the Sequence consumer's 128-layer admission.
    pub fn apply_sequence_order<E>(&mut self, order: &[usize], checkpoint: impl FnMut() -> Result<(), E>) -> Result<(), E> {
        if self.reorder_labels(order, checkpoint)? { self.label_order = LabelOrder::Sequence; }
        else { self.omit("sequence_order_unverified"); }
        Ok(())
    }

    pub fn apply_er_order<E>(&mut self, order: &[usize], checkpoint: impl FnMut() -> Result<(), E>) -> Result<(), E> {
        if self.reorder_labels(order, checkpoint)? { self.label_order = LabelOrder::Er; }
        Ok(())
    }

    pub fn apply_state_order<E>(&mut self, order: &[usize], checkpoint: impl FnMut() -> Result<(), E>) -> Result<(), E> {
        if self.reorder_labels(order, checkpoint)? { self.label_order = LabelOrder::State; }
        Ok(())
    }

    pub fn apply_kanban_inventory<E>(&mut self, order: &[usize], min_vector_gap: f64,
        checkpoint: impl FnMut() -> Result<(), E>) -> Result<(), E> {
        self.apply_inventory(LabelOrder::Kanban, order, min_vector_gap, checkpoint)
    }

    pub fn apply_pie_inventory<E>(&mut self, order: &[usize], min_vector_gap: f64,
        checkpoint: impl FnMut() -> Result<(), E>) -> Result<(), E> {
        self.apply_inventory(LabelOrder::Pie, order, min_vector_gap, checkpoint)
    }

    pub fn apply_gantt_inventory<E>(&mut self, order: &[usize], min_vector_gap: f64,
        checkpoint: impl FnMut() -> Result<(), E>) -> Result<(), E> {
        self.apply_inventory(LabelOrder::Gantt, order, min_vector_gap, checkpoint)
    }

    fn apply_inventory<E>(&mut self, label_order: LabelOrder, order: &[usize], min_vector_gap: f64,
        checkpoint: impl FnMut() -> Result<(), E>) -> Result<(), E> {
        if min_vector_gap.is_finite() && min_vector_gap > 0. && self.reasons.is_empty()
            && self.reorder_labels_checked(order, matches!(label_order, LabelOrder::Pie | LabelOrder::Gantt), checkpoint)? {
            self.label_order = label_order;
            self.min_vector_gap = Some(min_vector_gap);
            self.complete_label_inventory();
        } else {
            // A crossed fence cannot consume an optional subset in an invented order.
            *self = Self::default();
        }
        Ok(())
    }

    fn reorder_labels<E>(&mut self, order: &[usize], checkpoint: impl FnMut() -> Result<(), E>) -> Result<bool, E> {
        self.reorder_labels_checked(order, false, checkpoint)
    }

    fn reorder_labels_checked<E>(&mut self, order: &[usize], all_disjoint: bool, mut checkpoint: impl FnMut() -> Result<(), E>) -> Result<bool, E> {
        checkpoint()?;
        if order.is_empty() || order.len() != self.labels {
            return Ok(false);
        }
        let mut seen = vec![false; order.len()];
        if order.iter().any(|&i| i >= seen.len() || std::mem::replace(&mut seen[i], true)) {
            return Ok(false);
        }
        let mut rows = Vec::with_capacity(self.labels);
        let mut start = 0usize;
        let mut first = 0usize;
        for text in self.text.split('\n') {
            let end = start + text.encode_utf16().count();
            let until = self.clusters.partition_point(|c| c["end"].as_u64().unwrap() as usize <= end);
            if first == until { return Ok(false); }
            let mut bounds = [f32::INFINITY, f32::INFINITY, f32::NEG_INFINITY, f32::NEG_INFINITY];
            for cluster in &self.clusters[first..until] {
                checkpoint()?;
                // Android reads each normalized endpoint as Float before hit testing.
                bounds[0] = bounds[0].min(cluster["left"].as_f64().unwrap() as f32);
                bounds[1] = bounds[1].min(cluster["top"].as_f64().unwrap() as f32);
                bounds[2] = bounds[2].max(cluster["right"].as_f64().unwrap() as f32);
                bounds[3] = bounds[3].max(cluster["bottom"].as_f64().unwrap() as f32);
            }
            rows.push((text, start, end, first..until, bounds));
            start = end + 1;
            first = until;
        }
        if rows.len() != order.len() || first != self.clusters.len() {
            return Ok(false);
        }
        for (i, &earlier) in order.iter().enumerate() {
            checkpoint()?;
            let [l,t,r,b] = rows[earlier].4;
            for &later in &order[i+1..] {
                let [x,y,u,v] = rows[later].4;
                if (all_disjoint || earlier > later) && l <= u && x <= r && t <= v && y <= b {
                    return Ok(false);
                }
            }
        }
        let mut text = String::with_capacity(self.text.len());
        let mut moves = Vec::with_capacity(rows.len());
        let mut utf16 = 0usize;
        for &index in order {
            checkpoint()?;
            let (label, before, end, range, _) = &rows[index];
            if !text.is_empty() { text.push('\n'); utf16 += 1; }
            text.push_str(label);
            moves.push((range.clone(), *before, utf16));
            utf16 += end - before;
        }
        let mut clusters = Vec::with_capacity(self.clusters.len());
        checkpoint()?;
        // Commit the complete permutation. Every range is disjoint and every cluster is moved once.
        for (range, before, after) in moves {
            for i in range {
                let mut cluster = std::mem::take(&mut self.clusters[i]);
                for key in ["start", "end"] {
                    let local = cluster[key].as_u64().unwrap() as usize - before;
                    cluster[key] = Value::from(after + local);
                }
                clusters.push(cluster);
            }
        }
        self.text = text;
        self.clusters = clusters;
        Ok(true)
    }

    pub fn value(&self) -> Value {
        let mut reasons = self.reasons.clone();
        if !self.coverage_complete {
            reasons.insert("coverage_unverified");
        }
        if self.clusters.is_empty() {
            reasons.insert("no_supported_visible_labels");
            return unavailable(reasons);
        }
        if self.has_usecase_multiline_owner()
            && (self.coverage_complete || self.label_order != LabelOrder::Paint || self.min_vector_gap.is_some()
                || !self.reasons.is_empty() || self.labels + self.usecase_hard_breaks + self.usecase_wraps.as_ref().map_or(0, |w| w.separators.len()) > USECASE_FRAME_LIMIT) {
            reasons.insert("unsupported_label_paint");
            return unavailable(reasons);
        }
        let mut value = json!({"version":1,"status":if reasons.is_empty(){"available"}else{"partial"},
            "scope":"RENDERED_LABELS","order":match self.label_order { LabelOrder::Paint=>"PAINT_ORDER", LabelOrder::Sequence=>"SEQUENCE_ORDER", LabelOrder::Er=>"ER_ORDER", LabelOrder::State=>"STATE_ORDER", LabelOrder::Kanban=>"KANBAN_ORDER", LabelOrder::Pie=>"PIE_ORDER", LabelOrder::Gantt=>"GANTT_ORDER" },"text":self.text,
            "clusters":self.clusters,"reasons":reasons,"viewBox":self.view_box.unwrap()});
        if let Some(wraps) = &self.usecase_wraps {
            value["usecaseSoftWraps"] = json!({"version":1,"sourceSha256":wraps.source_sha256,"separators":wraps.separators});
        }
        if let Some(gap) = self.min_vector_gap { value["minVectorGap"] = json!(gap); }
        value
    }

    /// Serialize the complete result once geometry is present. Oversized optional
    /// geometry becomes explicitly unavailable; the existing total guard stays fixed.
    pub fn attach_bounded(&self, result: &mut Value) -> Result<Vec<u8>, GeometryError> {
        self.attach_with_mindmap_source(result, None)
    }

    pub fn attach_with_mindmap_source(&self, result: &mut Value, source: Option<&str>) -> Result<Vec<u8>, GeometryError> {
        let object = result.as_object_mut().ok_or(GeometryError::InvalidFrame)?;
        let mut geometry = self.value();
        if let Some(source) = source && geometry["status"] == "available" && geometry["order"] == "PAINT_ORDER" && geometry["minVectorGap"].is_number() {
            use sha2::{Digest,Sha256};
            use std::fmt::Write;
            let mut fingerprint = String::with_capacity(64);
            for byte in Sha256::digest(source.as_bytes()) {
                write!(fingerprint, "{byte:02x}").expect("writing to String cannot fail");
            }
            geometry["configuredMindmapSourceSha256"] = json!(fingerprint);
        }
        object.insert("textGeometry".into(), geometry);
        let encoded = serde_json::to_vec(result).map_err(|_| GeometryError::MetadataLimit)?;
        if encoded.len() <= MAX_RESULT_BYTES {
            return Ok(encoded);
        }
        result.as_object_mut().unwrap().insert(
            "textGeometry".into(),
            unavailable(BTreeSet::from(["resource_limit"])),
        );
        let encoded = serde_json::to_vec(result).map_err(|_| GeometryError::MetadataLimit)?;
        if encoded.len() > MAX_RESULT_BYTES {
            return Err(GeometryError::MetadataLimit);
        }
        Ok(encoded)
    }
}
fn unavailable(reasons: BTreeSet<&'static str>) -> Value {
    json!({"version":1,"status":"unavailable","scope":"RENDERED_LABELS",
        "order":"PAINT_ORDER","reasons":reasons})
}

#[cfg(test)]
mod tests {
    use super::*;
    fn frame() -> PaintFrame {
        PaintFrame {
            matrix: [1.0, 0.0, 0.0, 1.0, 10.0, 20.0],
            view_box: [0.0, 0.0, 100.0, 100.0],
        }
    }
    fn cluster(bytes: Range<usize>, x: f64, advance: f64, rtl: bool) -> LocalCluster {
        LocalCluster {
            bytes,
            x,
            advance,
            ascent: 8.0,
            descent: 2.0,
            rtl,
        }
    }
    const SOURCE_SHA: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    fn usecase_draft(fragments: &[(&str, f64)]) -> TextGeometry {
        let mut draft = TextGeometry::default();
        for &(text, y) in fragments {
            let mut paint = frame();
            paint.matrix[5] = y;
            let local: Vec<_> = text.char_indices().enumerate().map(|(i, (at, ch))|
                cluster(at..at + ch.len_utf8(), i as f64 * 4., 4., false)).collect();
            draft.accept_label_in_bounds(text, &local, paint, Some([0.11,0.1,0.90,0.7]), || false).unwrap();
        }
        draft
    }

    #[test]
    fn wrapped_usecase_appends_one_source_owner_with_the_original_clipped_hits() {
        let draft = usecase_draft(&[("Generated", 25.), ("note", 50.)]);
        let previous = usecase_draft(&[("😀", 20.)]);
        let mut geometry = TextGeometry::default();
        assert!(geometry.commit_usecase_owner(&previous, "😀", &[0..4], SOURCE_SHA, || Ok(())).unwrap());
        assert!(geometry.value().get("usecaseSoftWraps").is_none());
        assert!(geometry.commit_usecase_owner(&draft, "Generated note", &[0..9,10..14], SOURCE_SHA, || Ok(())).unwrap());
        let value = geometry.value();
        assert_eq!(geometry.accepted_labels(), 2);
        assert_eq!(value["text"], "😀\nGenerated note");
        assert_eq!(value["reasons"], json!(["coverage_unverified"]));
        assert_eq!(value["usecaseSoftWraps"], json!({"version":1,"sourceSha256":SOURCE_SHA,"separators":[12]}));
        let originals = draft.value();
        let shifted = value["clusters"].as_array().unwrap();
        assert_eq!(shifted.len(), 1 + draft.clusters.len());
        for (before, after) in originals["clusters"].as_array().unwrap().iter().zip(&shifted[1..]) {
            for k in ["left", "right", "top", "bottom", "rtl"] { assert_eq!(after[k], before[k]); }
            for k in ["start", "end"] { assert_eq!(after[k].as_u64(), before[k].as_u64().map(|v| v + 3)); }
        }
        assert_eq!(shifted[1]["left"], 0.11);
        let mut direct = TextGeometry::default();
        assert!(direct.commit_usecase_owner(&draft, "Generated note", &[0..9,10..14], SOURCE_SHA, || Ok(())).unwrap());
        assert_eq!(direct.value()["usecaseSoftWraps"]["separators"], json!([9]));
    }

    #[test]
    fn authored_break_retains_lf_and_only_soft_wrap_gets_space_metadata() {
        let mut target = TextGeometry::default();
        let draft = usecase_draft(&[("Generated,", 25.), ("note", 50.)]);
        assert!(target.commit_usecase_owner(&draft, "Generated,\nnote", &[0..10, 11..15], SOURCE_SHA, || Ok(())).unwrap());
        let first = target.value();
        assert!(target.has_usecase_multiline_owner());
        assert_eq!(first["text"], "Generated,\nnote");
        assert!(first.get("usecaseSoftWraps").is_none());
        assert_eq!(first["clusters"][9]["end"], 10);
        assert_eq!(first["clusters"][10]["start"], 11);
        assert!(target.commit_usecase_owner(&draft, "Generated, note", &[0..10, 11..15], SOURCE_SHA, || Ok(())).unwrap());
        assert_eq!(target.value()["usecaseSoftWraps"]["separators"], json!([26]));
        let mut hard_only = TextGeometry::default();
        assert!(hard_only.commit_usecase_owner(&draft, "Generated,\nnote", &[0..10, 11..15], SOURCE_SHA, || Ok(())).unwrap());
        hard_only.omit("unsupported_label_paint");
        assert_eq!(hard_only.value()["status"], "unavailable");
    }

    #[test]
    fn wrapped_usecase_preserves_punctuation_without_giving_its_space_a_hit_box() {
        let mut target = TextGeometry::default();
        let draft = usecase_draft(&[("Generated,", 25.), ("note", 50.)]);
        assert!(target.commit_usecase_owner(&draft, "Generated, note", &[0..10, 11..15], SOURCE_SHA, || Ok(())).unwrap());
        let before = target.value();
        assert_eq!(before["text"], "Generated, note");
        assert_eq!(before["usecaseSoftWraps"]["separators"], json!([10]));
        assert_eq!(before["clusters"][9]["end"], 10);
        assert_eq!(before["clusters"][10]["start"], 11);
        for right in ["\u{0308}note", "\tnote"] {
            let logical = format!("Generated, {right}");
            let draft = usecase_draft(&[("Generated,", 25.), (right, 50.)]);
            assert!(!target.commit_usecase_owner(&draft, &logical, &[0..10, 11..logical.len()], SOURCE_SHA, || Ok(())).unwrap());
            assert_eq!(target.value(), before);
        }
    }

    #[test]
    fn wrapped_usecase_rejects_uncertified_gaps_overlap_and_cancellation_atomically() {
        let good = usecase_draft(&[("Go", 25.), ("Go", 50.)]);
        let overlap = usecase_draft(&[("Go", 25.), ("Go", 34.)]);
        let missing = usecase_draft(&[("Go", 25.), ("Go", 95.)]);
        let mut target = TextGeometry::default();
        assert!(target.commit_usecase_owner(&good, "Go Go", &[0..2,3..5], SOURCE_SHA, || Ok(())).unwrap());
        let before = target.value();
        for (draft, logical, spans) in [(&good,"Go\n\nGo",[0..2,4..6]), (&good,"Go Go",[0..2,0..2]),
            (&good,"Go Xo",[0..2,3..5]), (&overlap,"Go Go",[0..2,3..5]), (&missing,"Go Go",[0..2,3..5])] {
            assert!(!target.commit_usecase_owner(draft,logical,&spans,SOURCE_SHA,|| Ok(())).unwrap());
            assert_eq!(target.value(),before);
        }
        let mut count = 0;
        let result = target.commit_usecase_owner(&good, "Go Go", &[0..2,3..5], SOURCE_SHA, || {
            count += 1;
            if count == 7 { Err(GeometryError::Cancelled) } else { Ok(()) }
        });
        assert_eq!(result,Err(GeometryError::Cancelled));
        assert_eq!(target.value(),before);
        target.complete_label_inventory();
        assert_eq!(target.value()["status"], "unavailable");
    }

    #[test]
    fn wrapped_usecase_rejects_a_clipped_hit_whose_float_width_collapses() {
        let mut draft = TextGeometry::default();
        let clip = Some([0.01, 0.1, 0.500000001, 0.7]);
        for (x, y) in [(40., 25.), (0., 50.)] {
            let mut paint = frame();
            paint.matrix[5] = y;
            draft.accept_label_in_bounds("Go", &[cluster(0..2,x,4.,false)], paint, clip, || false).unwrap();
        }
        assert_eq!(draft.accepted_labels(), 2);
        let hit = &draft.clusters[0];
        let left = hit["left"].as_f64().unwrap();
        let right = hit["right"].as_f64().unwrap();
        assert!(right > left);
        assert_eq!(left as f32, right as f32);
        let mut target = TextGeometry::default();
        let before = target.value();
        assert!(!target.commit_usecase_owner(&draft, "Go Go", &[0..2,3..5], SOURCE_SHA, || Ok(())).unwrap());
        assert_eq!(target.value(), before);
    }

    #[test]
    fn wrapped_usecase_counts_all_physical_lines_before_committing_another_owner() {
        let good = usecase_draft(&[("Go",25.),("Go",50.)]);
        let mut target = TextGeometry::default();
        for i in 0..64 {
            let logical = if i % 2 == 0 { "Go Go" } else { "Go\nGo" };
            assert!(target.commit_usecase_owner(&good,logical,&[0..2,3..5],SOURCE_SHA,|| Ok(())).unwrap());
        }
        let old = target.value();
        assert!(!target.commit_usecase_owner(&good,"Go Go",&[0..2,3..5],SOURCE_SHA,|| Ok(())).unwrap());
        assert_eq!(target.value(),old);
        assert_eq!(target.accepted_labels(),64);
        assert_eq!(old["usecaseSoftWraps"]["separators"].as_array().unwrap().len(),32);
    }

    #[test]
    fn logical_utf16_keeps_indivisible_clusters_and_actual_rtl_positions() {
        let text = "A\u{1f600}\u{5d0}\u{5d1}";
        let mut page = TextGeometry::default();
        page.accept_label(
            text,
            &[
                cluster(7..9, 10.0, 5.0, true),
                cluster(5..7, 15.0, 5.0, true),
                cluster(0..1, 0.0, 5.0, false),
                cluster(1..5, 5.0, 5.0, false),
            ],
            frame(),
            || false,
        )
        .unwrap();
        let value = page.value();
        let rows = value["clusters"].as_array().unwrap();
        assert_eq!(value["text"], text);
        assert_eq!(rows[1]["start"], 1);
        assert_eq!(rows[1]["end"], 3);
        assert_eq!(rows[2]["start"], 3);
        assert_eq!(rows[3]["end"], 5);
        assert!(rows[2]["left"].as_f64().unwrap() > rows[3]["left"].as_f64().unwrap());
        assert_eq!(rows[2]["rtl"], true);
        assert_eq!(value["viewBox"], json!([0.0, 0.0, 100.0, 100.0]));
    }
    #[test]
    fn mindmap_intersects_each_hit_with_its_own_clip_transactionally() {
        let mut geometry = TextGeometry::default();
        for (text, x) in [("A", 0.), ("B", 30.)] {
            geometry.accept_label(text, &[cluster(0..1, x, 10., false)], frame(), || false).unwrap();
        }
        let rows = [("A".to_owned(), [0.10001, 0.10, 0.19999, 0.24]),
                    ("B".to_owned(), [0.40002, 0.10, 0.49998, 0.24])];
        let original = geometry.value();
        for bad in [ [(rows[1].clone()), rows[0].clone()],
                     [rows[0].clone(), ("B".into(), [0.25, 0.1, 0.3, 0.24])] ] {
            assert!(!geometry.complete_clipped_inventory(&bad, 1., || Ok(())).unwrap());
            assert_eq!(geometry.value(), original);
        }
        let mut calls = 0;
        assert_eq!(geometry.complete_clipped_inventory(&rows, 1., || {
            calls += 1;
            if calls == 6 { Err(GeometryError::Cancelled) } else { Ok(()) }
        }), Err(GeometryError::Cancelled));
        assert_eq!(geometry.value(), original);
        assert!(geometry.complete_clipped_inventory(&rows, 1., || Ok(())).unwrap());
        let wire = geometry.value();
        assert_eq!(wire["status"], "available");
        assert_eq!(wire["text"], "A\nB");
        for (i, (_, clip)) in rows.iter().enumerate() {
            let cluster = &wire["clusters"][i];
            assert_eq!(cluster["left"], json!(clip[0]));
            assert_eq!(cluster["right"], json!(clip[2]));
            assert_eq!(cluster["start"], json!(2*i));
            assert_eq!(cluster["end"], json!(2*i+1));
        }
    }

    #[test]
    fn sequence_order_preserves_direct_hits_when_reindexing() {
        fn page(delta: f64) -> TextGeometry {
            let mut result = TextGeometry::default();
            for (label,x) in [("B",delta), ("🚀",0.0)] {
                result.accept_label(label,&[cluster(0..label.len(),x,5.0,false)],frame(),||false).unwrap();
            }
            result
        }
        let mut ordered = page(6.0);
        ordered.apply_sequence_order(&[1,0], || Ok::<_, GeometryError>(())).unwrap();
        let result = ordered.value();
        assert_eq!(result["order"],"SEQUENCE_ORDER");
        assert_eq!(result["text"],"🚀\nB");
        assert_eq!(result["clusters"][0]["end"],2);
        assert_eq!(result["clusters"][1]["start"],3);
        assert_eq!(result["clusters"][1]["left"],0.16);
        let mut er = page(6.0);
        er.apply_er_order(&[1,0], || Ok::<_, GeometryError>(())).unwrap();
        assert_eq!(er.value()["order"], "ER_ORDER");
        assert_eq!(er.value()["text"], result["text"]);
        assert_eq!(er.value()["clusters"], result["clusters"]);
        let mut touching_er = page(5.0 + 1e-9);
        let before = touching_er.value();
        touching_er.apply_er_order(&[1,0], || Ok::<_, GeometryError>(())).unwrap();
        assert_eq!(touching_er.value(), before);
        for distance in [4.0,5.0,5.0 + 1e-9] {
            let mut touching = page(distance);
            assert_eq!(touching.accepted_labels(), 2);
            touching.complete_sequence_label_inventory(2);
            let before = touching.value();
            assert_eq!(before["reasons"], json!(["coverage_unverified"]));
            touching.apply_sequence_order(&[1,0], || Ok::<_, GeometryError>(())).unwrap();
            touching.complete_sequence_label_inventory(2);
            let fallback = touching.value();
            assert_eq!(fallback["status"], "partial");
            assert_eq!(fallback["reasons"], json!(["coverage_unverified", "sequence_order_unverified"]));
            assert_eq!(fallback["order"],"PAINT_ORDER");
            assert_eq!(fallback["text"],before["text"]);
            assert_eq!(fallback["clusters"],before["clusters"]);
            touching.apply_sequence_order(&[0,1], || Ok::<_, GeometryError>(())).unwrap();
            assert_eq!(touching.value()["order"],"SEQUENCE_ORDER");
        }
        for invalid in [&[0][..], &[0,0], &[0,2]] {
            let mut incomplete = page(6.0);
            incomplete.apply_sequence_order(invalid, || Ok::<_, GeometryError>(())).unwrap();
            assert_eq!(incomplete.value()["order"],"PAINT_ORDER");
        }
        // Exercise every cancellation point, including after planning the last row.
        let checks = std::cell::Cell::new(0);
        page(6.0).apply_sequence_order(&[1,0],|| { checks.set(checks.get()+1); Ok::<_, GeometryError>(()) }).unwrap();
        assert!(checks.get() > 1);
        for cancel_at in 1..=checks.get() {
            let mut interrupted = page(6.0);
            let before = interrupted.value();
            let count = std::cell::Cell::new(0);
            let result = interrupted.apply_sequence_order(&[1,0],|| {
                count.set(count.get()+1);
                if count.get() == cancel_at { Err(GeometryError::Cancelled) } else { Ok(()) }
            });
            assert_eq!(result, Err(GeometryError::Cancelled));
            assert_eq!(interrupted.value(), before);
            interrupted.apply_sequence_order(&[1,0], || Ok::<_, GeometryError>(())).unwrap();
            assert_eq!(interrupted.value(), ordered.value());
        }
        ordered.complete_sequence_label_inventory(3);
        assert_eq!(ordered.value()["status"], "partial");
        ordered.complete_sequence_label_inventory(2);
        assert_eq!(ordered.value()["status"], "available");
    }

    #[test]
    fn preserves_ink_inside_root_and_separates_legend_advance_padding() {
        let mut page = TextGeometry::default();
        let width = 552.8;
        let h = 450.;
        for (name,x,y,ascent,descent,top,bottom) in [
            ("50%",70.,245.,17.34,5.1,0.,h), ("50%",345.,245.,17.34,5.1,0.,h),
            ("Title",30.,25.,25.5,7.5,0.,h),
            ("Dogs",462.,206.,17.34,5.1,0.,211.6), ("Cats",462.,228.,17.34,5.1,212.8,h),
        ] {
            let mut c = cluster(0..name.len(),0.,20.,false);
            c.ascent = ascent; c.descent = descent;
            let f = PaintFrame {matrix:[1.,0.,0.,1.,x,y],view_box:[0.,0.,width,h]};
            page.accept_label_in_bounds(name,&[c],f,Some([0.,top/h,1.,bottom/h]),||false).unwrap();
        }
        page.apply_pie_inventory(&[2,0,1,3,4], 2.42, || Ok::<_,GeometryError>(())).unwrap();
        let v = page.value();
        assert_eq!(v["status"], "available");
        assert_eq!(v["order"], "PIE_ORDER");
        assert_eq!(v["text"], "Title\n50%\n50%\nDogs\nCats");
        assert_eq!(v["clusters"][0]["top"], 0.0);
        assert!(v["clusters"][3]["bottom"].as_f64().unwrap() < v["clusters"][4]["top"].as_f64().unwrap());
    }

    #[test]
    fn pie_rejects_ambiguous_legend_hits_even_when_relative_order_is_unchanged() {
        let mut page = TextGeometry::default();
        for (name,x) in [("50%",0.),("50%",10.),("Title",20.),("A",30.),("B",32.)] {
            page.accept_label(name,&[cluster(0..name.len(),x,5.,false)],frame(),||false).unwrap();
        }
        page.apply_pie_inventory(&[2,0,1,3,4], 2.5, || Ok::<_,GeometryError>(())).unwrap();
        assert_eq!(page.value()["status"], "unavailable");
    }

    #[test]
    fn kanban_inventory_keeps_column_order_only_for_the_complete_disjoint_hit_map() {
        let mut page = TextGeometry::default();
        for (name, x) in [("Todo",0.),("Doing",32.),("item1",10.),("item2",42.)] {
            page.accept_label(name,&[cluster(0..name.len(), x, 5., false)],frame(),||false).unwrap();
        }
        let order = [0,2,1,3];
        page.apply_kanban_inventory(&order, 0.88, || Ok::<_, GeometryError>(())).unwrap();
        let value = page.value();
        assert_eq!(value["status"], "available");
        assert_eq!(value["order"], "KANBAN_ORDER");
        assert_eq!(value["text"], "Todo\nitem1\nDoing\nitem2");
        assert_eq!(value["minVectorGap"], 0.88);
        assert_eq!(value["clusters"][1]["start"], 5);

        let mut intersecting = TextGeometry::default();
        for name in ["a","b"] {
            intersecting.accept_label(name,&[cluster(0..name.len(), 0., 5., false)],frame(),||false).unwrap();
        }
        intersecting.apply_kanban_inventory(&[1,0], 0.88, || Ok::<_, GeometryError>(())).unwrap();
        let fallback = intersecting.value();
        assert_eq!(fallback["status"], "unavailable");
        assert_eq!(fallback["order"], "PAINT_ORDER");
        assert!(fallback.get("minVectorGap").is_none());
    }

    #[test]
    fn paint_order_separators_have_no_synthetic_box() {
        let mut page = TextGeometry::default();
        for text in ["ffi", "B"] {
            page.accept_label(
                text,
                &[cluster(0..text.len(), 0.0, 9.0, false)],
                frame(),
                || false,
            )
            .unwrap();
        }
        let value = page.value();
        assert_eq!(value["text"], "ffi\nB");
        assert_eq!(value["clusters"][0]["end"], 3);
        assert_eq!(value["clusters"][1]["start"], 4);
        assert_eq!(value["clusters"].as_array().unwrap().len(), 2);
    }
    #[test]
    fn observed_labels_do_not_imply_complete_inventory() {
        let mut page = TextGeometry::default();
        page.accept_label("A", &[cluster(0..1, 0.0, 5.0, false)], frame(), || false)
            .unwrap();
        assert_eq!(page.value()["status"], "partial");
        page.complete_label_inventory();
        assert_eq!(page.value()["status"], "available");
        page.omit("unsupported_label_kind");
        assert_eq!(page.value()["status"], "partial");
    }
    #[test]
    fn cancellation_and_invalid_ranges_never_commit_partial_labels() {
        let mut page = TextGeometry::default();
        page.accept_label(
            "Before",
            &[cluster(0..6, 0.0, 20.0, false)],
            frame(),
            || false,
        )
        .unwrap();
        let before = page.value();
        let mut calls = 0;
        assert_eq!(
            page.accept_label(
                "AB",
                &[
                    cluster(0..1, 0.0, 5.0, false),
                    cluster(1..2, 5.0, 5.0, false)
                ],
                frame(),
                || {
                    calls += 1;
                    calls == 3
                }
            ),
            Err(GeometryError::Cancelled)
        );
        assert_eq!(page.value(), before);
        let mut different = frame();
        different.view_box = [-10.0, -20.0, 200.0, 100.0];
        assert_eq!(
            page.accept_label("AB", &[cluster(0..2, 0.0, 5.0, false)], different, || false),
            Err(GeometryError::InvalidFrame)
        );
        assert_eq!(page.value(), before);
        assert_eq!(
            page.accept_label(
                "\u{1f600}",
                &[cluster(0..1, 0.0, 5.0, false)],
                frame(),
                || false
            ),
            Err(GeometryError::InvalidCluster)
        );
        assert_eq!(page.value(), before);
    }
    #[test]
    fn unsupported_transform_and_outside_cluster_are_explicitly_partial() {
        let mut page = TextGeometry::default();
        page.accept_label("A", &[cluster(0..1, 0.0, 5.0, false)], frame(), || false)
            .unwrap();
        let mut rotated = frame();
        rotated.matrix = [0.0, 1.0, -1.0, 0.0, 10.0, 20.0];
        page.accept_label("B", &[cluster(0..1, 0.0, 5.0, false)], rotated, || false)
            .unwrap();
        page.accept_label("C", &[cluster(0..1, -100.0, 5.0, false)], frame(), || false)
            .unwrap();
        let value = page.value();
        assert_eq!(value["status"], "partial");
        assert_eq!(value["text"], "A");
        assert!(
            value["reasons"]
                .as_array()
                .unwrap()
                .contains(&json!("unsupported_transform"))
        );
        assert!(
            value["reasons"]
                .as_array()
                .unwrap()
                .contains(&json!("outside_viewport"))
        );
    }
    #[test]
    fn optional_geometry_obeys_existing_total_metadata_budget() {
        let mut page = TextGeometry::default();
        page.accept_label("A", &[cluster(0..1, 0.0, 5.0, false)], frame(), || false)
            .unwrap();
        let mut output = json!({"ok":true,"payload":"x".repeat(MAX_RESULT_BYTES-230)});
        let bytes = page.attach_bounded(&mut output).unwrap();
        assert!(bytes.len() <= MAX_RESULT_BYTES);
        assert_eq!(output["textGeometry"]["status"], "unavailable");
        assert_eq!(output["textGeometry"]["reasons"], json!(["resource_limit"]));
    }
    #[test]
    fn one_unrepresentable_cluster_omits_the_whole_logical_label() {
        let mut page = TextGeometry::default();
        page.accept_label(
            "Before",
            &[cluster(0..6, 0.0, 20.0, false)],
            frame(),
            || false,
        )
        .unwrap();
        page.accept_label(
            "AB",
            &[
                cluster(0..1, 0.0, 5.0, false),
                cluster(1..2, 100.0, 5.0, false),
            ],
            frame(),
            || false,
        )
        .unwrap();
        let value = page.value();
        assert_eq!(value["text"], "Before");
        assert_eq!(value["clusters"].as_array().unwrap().len(), 1);
        assert_eq!(value["status"], "partial");
    }
}
