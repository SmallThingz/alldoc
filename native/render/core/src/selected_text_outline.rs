//! Prepare an optional interactive outline for each original simple-LTR run.
//! Font choice and shaping have already succeeded. This stage only looks up
//! glyph outlines and uses the point positions from those same shaped glyphs.
use super::selected_text_hits::{TextHitCluster, TextHitOmission, collect_run_hits};
use super::{DiagramFontPlan, DiagramTextLayout, MeasureError, Range};
use crate::diagram_glyph_layout::{
    GlyphLayoutError, PositionedCluster, PositionedGlyph, PositionedLabel,
};
use std::sync::Arc;
use wordcraft_fonts::{GlyphOutlineError, ShapedGlyph};

struct OwnedRunShape {
    glyphs: Vec<ShapedGlyph>,
    scale: f64,
    hit_range: Range<usize>,
}

pub(crate) struct TextOutlineSource {
    hits: Vec<TextHitCluster>,
    runs: Vec<OwnedRunShape>,
    glyph_count: usize,
}

pub struct SelectableText {
    pub(crate) layout: Arc<DiagramTextLayout>,
    pub(crate) source: Result<TextOutlineSource, TextHitOmission>,
}

impl DiagramFontPlan {
    pub(crate) fn resolve_interactive_text(
        &self,
        family: &str,
        weight: u16,
        italic: bool,
        text: &str,
        size: f64,
        remaining_clusters: usize,
        remaining_glyphs: usize,
    ) -> Result<SelectableText, MeasureError> {
        let mut source = Ok(TextOutlineSource {
            hits: Vec::new(),
            runs: Vec::new(),
            glyph_count: 0,
        });
        let layout = self.resolve_text_observing(
            family,
            weight,
            italic,
            text,
            size,
            |index, range, glyphs, scale| {
                let Ok(current) = &mut source else { return };
                let Some(count) = current
                    .glyph_count
                    .checked_add(glyphs.len())
                    .filter(|n| *n <= remaining_glyphs)
                else {
                    source = Err(TextHitOmission::ResourceLimit);
                    return;
                };
                let start = current.hits.len();
                if let Err(reason) = collect_run_hits(
                    text,
                    range,
                    glyphs,
                    scale,
                    index,
                    remaining_clusters,
                    &mut current.hits,
                ) {
                    source = Err(reason);
                    return;
                }
                current.glyph_count = count;
                current.runs.push(OwnedRunShape {
                    glyphs: glyphs.to_vec(),
                    scale,
                    hit_range: start..current.hits.len(),
                });
            },
        )?;
        Ok(SelectableText {
            layout: Arc::new(layout),
            source,
        })
    }
}

impl SelectableText {
    pub(crate) fn retained_counts(&self) -> (usize, usize) {
        self.source
            .as_ref()
            .map_or((0, 0), |source| (source.hits.len(), source.glyph_count))
    }

    /// Each result has the original run's exact advance and face. Geometry
    /// stays relative to that run's emitted origin until normalizer acceptance.
    pub(crate) fn outline_runs(
        &self,
        elements_left: &mut usize,
        mut cancelled: impl FnMut() -> bool,
    ) -> Result<Vec<PositionedLabel>, GlyphLayoutError> {
        let source = self.source.as_ref().map_err(|reason| match reason {
            TextHitOmission::InvalidClusters => GlyphLayoutError::InvalidClusters,
            TextHitOmission::ResourceLimit => {
                GlyphLayoutError::Outline(GlyphOutlineError::PathLimit)
            }
        })?;
        let mut results = Vec::with_capacity(source.runs.len());
        for (run, shape) in self.layout.runs.iter().zip(&source.runs) {
            if cancelled() {
                return Err(GlyphLayoutError::Cancelled);
            }
            let text = &self.layout.text[run.range.clone()];
            let hits = &source.hits[shape.hit_range.clone()];
            let clusters: Vec<_> = hits
                .iter()
                .map(|hit| PositionedCluster {
                    logical_range: hit.bytes.start - run.range.start
                        ..hit.bytes.end - run.range.start,
                    level: 0,
                    x: hit.x,
                    advance: hit.advance,
                    ascent: run.metrics.ascent,
                    descent: run.metrics.descent,
                })
                .collect();
            let mut glyphs = Vec::with_capacity(shape.glyphs.len());
            let mut pen = 0i64;
            let mut cluster_index = 0;
            for glyph in &shape.glyphs {
                if cancelled() {
                    return Err(GlyphLayoutError::Cancelled);
                }
                while clusters
                    .get(cluster_index)
                    .is_some_and(|cluster| glyph.cluster >= cluster.logical_range.end)
                {
                    cluster_index += 1;
                }
                let cluster = clusters
                    .get(cluster_index)
                    .filter(|cluster| cluster.logical_range.contains(&glyph.cluster))
                    .ok_or(GlyphLayoutError::InvalidClusters)?;
                // The font drawer can reject a glyph after visiting internal segments.
                // Its error has no partial cost. Keep successful work charged, and
                // consume the outstanding allowance on an unmeasurable failure.
                let path = run
                    .face
                    .checked_glyph_path(glyph.gid, *elements_left)
                    .inspect_err(|_| {
                        *elements_left = 0;
                    })?;
                let Some(remaining) = elements_left.checked_sub(path.elements().len()) else {
                    *elements_left = 0;
                    return Err(GlyphLayoutError::Outline(GlyphOutlineError::PathLimit));
                };
                *elements_left = remaining;
                let x = pen
                    .checked_add(i64::from(glyph.x_offset))
                    .ok_or(GlyphLayoutError::InvalidGeometry)? as f64
                    * shape.scale;
                let y = -f64::from(glyph.y_offset) * shape.scale;
                if !x.is_finite() || !y.is_finite() {
                    return Err(GlyphLayoutError::InvalidGeometry);
                }
                glyphs.push(PositionedGlyph {
                    face: 0,
                    gid: glyph.gid,
                    logical_range: cluster.logical_range.clone(),
                    x,
                    y,
                    scale: shape.scale,
                    path,
                });
                pen = pen
                    .checked_add(i64::from(glyph.x_advance))
                    .ok_or(GlyphLayoutError::InvalidGeometry)?;
            }
            if pen as f64 * shape.scale != run.metrics.advance_width {
                return Err(GlyphLayoutError::InvalidGeometry);
            }
            results.push(PositionedLabel {
                logical_text: text.to_owned(),
                faces: vec![Arc::clone(&run.face)],
                glyphs,
                clusters,
                metrics: run.metrics,
            });
        }
        if cancelled() {
            return Err(GlyphLayoutError::Cancelled);
        }
        Ok(results)
    }
}
