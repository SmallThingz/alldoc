use super::*;
use wordcraft_fonts::ShapedGlyph;

/// Byte ranges index the whole label. Run selects the retained face, baseline and
/// rounded origin. Coordinates are relative to that independently painted run.
#[derive(Debug, PartialEq)]
pub(crate) struct TextHitCluster {
    pub run: usize,
    pub bytes: Range<usize>,
    pub x: f64,
    pub advance: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum TextHitOmission {
    InvalidClusters,
    ResourceLimit,
}

pub(super) fn collect_run_hits(
    text: &str,
    range: Range<usize>,
    glyphs: &[ShapedGlyph],
    scale: f64,
    run: usize,
    limit: usize,
    rows: &mut Vec<TextHitCluster>,
) -> Result<(), TextHitOmission> {
    use TextHitOmission::*;
    let input = &text[range.clone()];
    if input.is_empty() && glyphs.is_empty() {
        return Ok(());
    }
    if glyphs.first().is_none_or(|glyph| glyph.cluster != 0) {
        return Err(InvalidClusters);
    }
    let mut boundaries = input.grapheme_indices(true).map(|(at, _)| at).peekable();
    let mut start = 0;
    let mut start_units = 0i64;
    let mut units = 0i64;
    let mut previous = 0;
    let mut finish = |start: usize, end: usize, left: i64, right: i64| {
        if rows.len() >= limit {
            return Err(ResourceLimit);
        }
        let x = left as f64 * scale;
        let end_x = right as f64 * scale;
        let advance = end_x - x;
        if right < left || !x.is_finite() || !end_x.is_finite() || x + advance != end_x {
            return Err(InvalidClusters);
        }
        rows.push(TextHitCluster {
            run,
            bytes: range.start + start..range.start + end,
            x,
            advance,
        });
        Ok(())
    };
    for glyph in glyphs {
        let at = glyph.cluster;
        if at < previous || at >= input.len() || !input.is_char_boundary(at) {
            return Err(InvalidClusters);
        }
        while boundaries.peek().is_some_and(|&boundary| boundary < at) {
            boundaries.next();
        }
        // A hit boundary must be both a shaper cluster and a grapheme boundary.
        if boundaries.peek() == Some(&at) && at > start {
            finish(start, at, start_units, units)?;
            start = at;
            start_units = units;
        }
        units = units
            .checked_add(i64::from(glyph.x_advance))
            .ok_or(InvalidClusters)?;
        previous = at;
    }
    finish(start, input.len(), start_units, units)
}
