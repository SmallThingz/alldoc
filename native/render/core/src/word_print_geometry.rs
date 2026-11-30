//! Admission for the narrow opaque, untransformed Word page. No second rasterization.
//! `draws` must belong to the exact paint receipt, with no background image/watermark or
//! additional unrecorded paints. Input is rejected unless the caller proves those premises.

#[derive(Debug, Clone, Copy)]
pub struct InkRect {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}
impl InkRect {
    fn finite(self) -> bool {
        [self.left, self.top, self.right, self.bottom]
            .into_iter()
            .all(f32::is_finite)
    }
    fn overlaps(self, o: Self) -> bool {
        self.left < o.right && o.left < self.right && self.top < o.bottom && o.top < self.bottom
    }
    pub(super) fn expanded(self, x: f32, y: f32) -> Self {
        Self {
            left: self.left - x,
            top: self.top - y,
            right: self.right + x,
            bottom: self.bottom + y,
        }
    }
}

/// Rectangle from the painted glyph's actual glyph outline and actual baseline, in page
/// points. The first pass supports only upright, unhinted, unscaled static glyf outlines.
pub fn outline_bounds(
    face: &ttf_parser::Face<'_>,
    gid: u16,
    pen: [f32; 2],
    size: f32,
) -> Option<InkRect> {
    let b = face.glyph_bounding_box(ttf_parser::GlyphId(gid))?;
    let k = size / f32::from(face.units_per_em());
    let [x, y] = pen;
    let r = InkRect {
        left: x + f32::from(b.x_min) * k,
        top: y - f32::from(b.y_max) * k,
        right: x + f32::from(b.x_max) * k,
        bottom: y - f32::from(b.y_min) * k,
    };
    (r.finite() && r.left < r.right && r.top < r.bottom).then_some(r)
}

/// Spatial certificate at the final bitmap resolution. A certified region has only one
/// possible ink source over the known uniform paper. Classify *all* glyphs and all other
/// paint bounds before calling. Mark intersecting owners ambiguous, including earlier fills.
/// Work is bounded by a 4096-record cap and a comparison budget, never a partial prefix.
pub fn exclusive_ink(
    ink: &[InkRect],
    blockers: &[InkRect],
    page: [f32; 2],
    raster: [usize; 2],
    native: [usize; 2],
    check: &mut impl FnMut() -> bool,
) -> Option<Vec<bool>> {
    if ink.len().checked_add(blockers.len())? > 4096
        || !page.iter().all(|s| s.is_finite() && *s > 0.)
        || raster.contains(&0)
        || native.contains(&0)
    {
        return None;
    }
    // Native antialiasing, Android bilinear scaling and final pixel coverage can touch a
    // neighbouring pixel. Slow/downsampled paths whose real support is not known are gated
    // by the caller (initial support requires inSampleSize == 1).
    let hx = page[0] / native[0] as f32 + page[0] / raster[0] as f32;
    let hy = page[1] / native[1] as f32 + page[1] / raster[1] as f32;
    let all: Vec<_> = ink
        .iter()
        .chain(blockers)
        .map(|r| r.expanded(hx, hy))
        .collect();
    let mut unique = vec![true; ink.len()];
    let mut order: Vec<_> = (0..all.len()).collect();
    order.sort_by(|&a, &b| all[a].left.total_cmp(&all[b].left));
    let mut comparisons = 0;
    for (at, &i) in order.iter().enumerate() {
        if check() {
            return None;
        }
        let r = all[i];
        if !r.finite() {
            return None;
        }
        if i < ink.len() && (r.left < 0. || r.top < 0. || r.right > page[0] || r.bottom > page[1]) {
            unique[i] = false
        }
        for &j in &order[at + 1..] {
            if all[j].left >= r.right {
                break;
            }
            comparisons += 1;
            if comparisons > 256 * 1024 {
                return None;
            }
            if r.overlaps(all[j]) {
                if i < ink.len() {
                    unique[i] = false
                }
                if j < ink.len() {
                    unique[j] = false
                }
            }
        }
    }
    Some(unique)
}

/// Groups come from complete logical words in painter order. Each rect is the actual outline
/// extent of one drawn glyph. External blockers must include every other paint on the page.
/// `pixel` reads the final flattened print raster, after print settings. The caller supplies
/// the known uniform background color for this page. Cap the total sampled pixels per page.
pub fn visible_words(
    words: &[Vec<InkRect>],
    blockers: &[InkRect],
    page: [f32; 2],
    raster: [usize; 2],
    native: [usize; 2],
    paper: [u8; 3],
    mut separate_fill: impl FnMut(usize, usize, usize) -> bool,
    mut pixel: impl FnMut(usize, usize, usize, usize) -> [u8; 3],
    mut witness: impl FnMut(usize, usize, usize, usize),
    mut cancel: impl FnMut() -> bool,
) -> Option<Vec<bool>> {
    if words
        .iter()
        .try_fold(0usize, |n, w| n.checked_add(w.len()))?
        > 4096
    {
        return None;
    }
    let bounds: Vec<_> = words
        .iter()
        .map(|word| {
            let mut r = *word.first()?;
            for g in word {
                if !g.finite() {
                    return None;
                }
                r.left = r.left.min(g.left);
                r.top = r.top.min(g.top);
                r.right = r.right.max(g.right);
                r.bottom = r.bottom.max(g.bottom);
            }
            Some(r)
        })
        .collect::<Option<_>>()?;
    let mut pass = exclusive_ink(&bounds, blockers, page, raster, native, &mut cancel)?;
    let step = [page[0] / raster[0] as f32, page[1] / raster[1] as f32];
    let pad = [
        step[0] + page[0] / native[0] as f32,
        step[1] + page[1] / native[1] as f32,
    ];
    let mut budget = 2_000_000usize;
    let gray = |p: [u8; 3]| (54 * u32::from(p[0]) + 183 * u32::from(p[1]) + 19 * u32::from(p[2])) >> 8;
    let paper_gray = gray(paper);
    const STRONG: u32 = 64;
    let mut weak = Vec::new();
    for (word_index, (word, ok)) in words.iter().zip(&mut pass).enumerate() {
        if !*ok {
            continue;
        }
        // A bounding-box overlap requires an independent proof of separated fills.
        // Every glyph still needs a final ink witness outside all other padded supports.
        for (i, g) in word.iter().enumerate() {
            if cancel() { return None; }
            budget = budget.checked_sub(word.len() - i - 1)?;
            if word[i + 1..].iter().enumerate().any(|(offset, other)|
                g.overlaps(*other) && !separate_fill(word_index, i, i + offset + 1)) {
                *ok = false;
                break;
            }
        }
        if !*ok {
            continue;
        }
        let supports: Vec<_> = word.iter().map(|g| g.expanded(pad[0], pad[1])).collect();
        for (i, g) in word.iter().enumerate() {
            let mut found = false;
            'rows: for y in (g.top / step[1]).floor() as usize
                ..((g.bottom / step[1]).ceil() as usize).min(raster[1])
            {
                if cancel() {
                    return None;
                }
                for x in (g.left / step[0]).floor() as usize
                    ..((g.right / step[0]).ceil() as usize).min(raster[0])
                {
                    budget = budget.checked_sub(supports.len())?;
                    let px = (x as f32 + 0.5) * step[0];
                    let py = (y as f32 + 0.5) * step[1];
                    if supports.iter().enumerate().any(|(j, b)| {
                        j != i && px >= b.left && px <= b.right && py >= b.top && py <= b.bottom
                    }) {
                        continue;
                    }
                    let color = pixel(word_index, i, x, y);
                    if color != paper {
                        witness(word_index, i, x, y);
                        let score = gray(color).abs_diff(paper_gray);
                        if score < STRONG {
                            weak.push((word_index, i, x, y, score));
                        }
                        found = true;
                        break 'rows;
                    }
                }
            }
            if !found {
                *ok = false;
                break;
            }
        }
    }
    // Spend only the remaining comparison budget on stronger witnesses. A scarce
    // budget or a deliberately faint glyph retains its original nonpaper sample.
    let mut last_word = None;
    let mut supports = Vec::new();
    'refine: for (wi, gi, first_x, first_y, mut score) in weak {
        if !pass[wi] { continue; }
        let word = &words[wi];
        if last_word != Some(wi) {
            supports.clear();
            supports.extend(word.iter().map(|g| g.expanded(pad[0], pad[1])));
            last_word = Some(wi);
        }
        let g = word[gi];
        let left = (g.left / step[0]).floor() as usize;
        let right = ((g.right / step[0]).ceil() as usize).min(raster[0]);
        for y in first_y..((g.bottom / step[1]).ceil() as usize).min(raster[1]) {
            if cancel() { return None; }
            let start = if y == first_y { first_x + 1 } else { left };
            for x in start..right {
                let Some(rest) = budget.checked_sub(word.len()) else { break 'refine };
                budget = rest;
                let px = (x as f32 + 0.5) * step[0];
                let py = (y as f32 + 0.5) * step[1];
                if supports.iter().enumerate().any(|(j, b)| {
                    j != gi && px >= b.left && px <= b.right && py >= b.top && py <= b.bottom
                }) { continue; }
                let next = gray(pixel(wi, gi, x, y)).abs_diff(paper_gray);
                if next > score {
                    witness(wi, gi, x, y);
                    score = next;
                    if score >= STRONG { continue 'refine; }
                }
            }
        }
    }
    Some(pass)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rect(x: f32, w: f32) -> InkRect {
        InkRect {
            left: x,
            top: 10.,
            right: x + w,
            bottom: 20.,
        }
    }

    #[test]
    fn a_word_with_one_obscured_or_missing_glyph_has_no_text_layer() {
        let words = vec![vec![rect(10., 5.), rect(15.25, 4.)]];
        let raster = [1000, 1000];
        let admit = |blocks: &[InkRect], missing: bool| {
            visible_words(
                &words,
                blocks,
                [100., 100.],
                raster,
                raster,
                [255; 3],
                |_, _, _| false,
                |_, glyph, _, _| {
                    if glyph == 1 && missing {
                        [255; 3]
                    } else {
                        [0; 3]
                    }
                },
                |_, _, _, _| {},
                || false,
            )
            .unwrap()
        };
        assert_eq!(admit(&[], false), [true]);
        assert_eq!(admit(&[rect(17., 1.)], false), [false]);
        assert_eq!(admit(&[], true), [false]);
        let overprinted = vec![vec![rect(10., 5.), rect(12., 4.)]];
        assert_eq!(
            visible_words(
                &overprinted,
                &[],
                [100., 100.],
                raster,
                raster,
                [255; 3],
                |_, _, _| false,
                |_, _, _, _| [0; 3],
                |_, _, _, _| {},
                || false
            ),
            Some(vec![false])
        );
    }
    #[test]
    fn stronger_isolated_sample_survives_when_available_and_faint_ink_remains_eligible() {
        for (levels, expected) in [([254, 191, 0], 11), ([254, 253, 254], 11), ([254; 3], 10)] {
            let mut point = None;
            let admitted = visible_words(&[vec![rect(10., 3.)]], &[], [100.; 2],
                [100; 2], [100; 2], [255; 3], |_, _, _| false, |_, _, x, _| [levels[x-10]; 3],
                |_, _, x, y| point = Some((x, y)), || false);
            assert_eq!(admitted, Some(vec![true]));
            assert_eq!(point, Some((expected, 10)));
        }
    }

    #[test]
    fn separated_fills_do_not_waive_owner_or_unique_ink_requirements() {
        let pair = vec![rect(10., 5.25), rect(15., 5.25)];
        let raster = [1000; 2];
        let admit = |words: &[Vec<InkRect>], blocks: &[InkRect], separated, missing| {
            visible_words(words, blocks, [100.; 2], raster, raster, [255; 3],
                |_, _, _| separated,
                |_, glyph, _, _| if missing && glyph == 1 { [255; 3] } else { [0; 3] },
                |_, _, _, _| {}, || false).unwrap()
        };
        assert_eq!(admit(&[pair.clone()], &[], true, false), [true]);
        assert_eq!(admit(&[pair.clone()], &[], false, false), [false]);
        assert_eq!(admit(&[pair.clone()], &[], true, true), [false]);
        assert_eq!(admit(&[pair.clone()], &[rect(10.25, 3.)], true, false), [false]);
        assert_eq!(admit(&[pair.clone(), pair], &[], true, false), [false, false]);
        assert_eq!(admit(&[vec![rect(10., 5.), rect(10., 5.)]], &[], true, false), [false]);
    }

}
