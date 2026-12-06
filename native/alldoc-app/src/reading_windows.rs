//! Greedy byte windows over one immutable decoded block. Only the prefix needed
//! to reach an anchor is indexed; anchors themselves need not be scalar boundaries.
use std::{cell::{Cell, OnceCell, RefCell}, ops::Range};
use unicode_segmentation::UnicodeSegmentation;

pub(super) const WINDOW: usize = 1024;

// Keep the first cut inline. Short blocks and the first display allocate no
// index storage. Don't embed a Vec or a cursor in every retained sheet cell.
#[derive(Default)]
pub(super) struct WindowIndex {
    first: Cell<usize>,
    more: OnceCell<Box<RefCell<Vec<usize>>>>,
}

// 's' starts on a confirmed extended-grapheme boundary. The scalar covering
// the cut (or starting exactly there) is the last scalar in this probe. Its
// cluster starts at the last legal boundary <= WINDOW: later scalars cannot
// change the break *before* it. At a real break RI pairing restarts with even
// parity; neither an emoji ZWJ chain nor an unbroken Indic linker chain is cut.
fn first_end(s: &str) -> usize {
    if s.len() <= WINDOW { return s.len(); }
    let mut cut = WINDOW;
    while !s.is_char_boundary(cut) { cut -= 1; }
    let probe_end = cut + s[cut..].chars().next().unwrap().len_utf8();
    let (at, _) = s[..probe_end].grapheme_indices(true).next_back().unwrap();
    if at != 0 { at } else {
        // The first cluster alone exceeds the budget. Determine its actual
        // end once; a fixed lookahead would split valid authored text.
        s.graphemes(true).next().unwrap().len()
    }
}

impl WindowIndex {
    // The caller owns this index together with the same immutable string.
    pub(super) fn window(&self, s: &str, anchor: usize) -> Range<usize> {
        debug_assert!(anchor < s.len());
        if s.len() <= WINDOW { return 0..s.len(); }
        let first = match self.first.get() {
            0 => { let end = first_end(s); self.first.set(end); end }
            end => end,
        };
        if anchor < first { return 0..first; }
        if s.len() - first <= WINDOW { return first..s.len(); }

        let mut ends = self.more.get_or_init(Default::default).borrow_mut();
        let mut start = ends.last().copied().unwrap_or(first);
        if anchor < start {
            let i = ends.partition_point(|&end| end <= anchor);
            return ends[..i].last().copied().unwrap_or(first)..ends[i];
        }
        loop {
            let end = start + first_end(&s[start..]);
            ends.push(end);
            if anchor < end { return start..end; }
            start = end;
        }
    }

    #[cfg(test)]
    pub(super) fn progress(&self) -> Option<(usize, usize)> {
        let first = self.first.get();
        (first != 0).then(|| self.more.get().map_or((1, first), |v| {
            let ends = v.borrow();
            (1 + ends.len(), ends.last().copied().unwrap_or(first))
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Original policy: one forward iterator over the entire source.
    fn eager(s: &str) -> Vec<usize> {
        let mut ends = Vec::new();
        let mut start = 0;
        for (at, g) in s.grapheme_indices(true) {
            if at != start && at + g.len() - start > WINDOW {
                ends.push(at);
                start = at;
            }
        }
        ends.push(s.len());
        ends
    }

    #[test]
    fn exact_greedy_windows_for_interior_anchors_in_both_directions() {
        let compare = |s: String| {
            let ends = eager(&s);
            // Forward demand, and a separate cold jump to the last byte.
            for reverse in [false, true] {
                let index = WindowIndex::default();
                for n in 0..s.len() {
                    let a = if reverse { s.len() - 1 - n } else { n };
                    let i = ends.partition_point(|&end| end <= a);
                    let expected = ends[..i].last().copied().unwrap_or(0)..ends[i];
                    assert_eq!(index.window(&s, a), expected, "byte {a}");
                }
            }
        };
        for n in [WINDOW - 1, WINDOW, WINDOW + 1] { compare("a".repeat(n)); }
        for suffix in ["\r\n", " e\u{301}", "e\u{301}", "字", "👩🏽‍💻", "क्‍ष", "क़ष", "x‍💻"] {
            for pad in 0..8 {
                compare(format!("{}{suffix}{}", "a".repeat(WINDOW - pad), "b".repeat(WINDOW)));
            }
        }
        compare(format!("abcd{}z", "🇦".repeat(1703)));
        compare(format!("{}👩{}‍💻z", "a".repeat(511), "\u{301}".repeat(8192)));
    }

    #[test]
    fn cold_frontier_grows_on_demand_and_backtracking_reuses_it() {
        let s = "a".repeat(512 * WINDOW);
        let index = WindowIndex::default();
        assert_eq!(index.progress(), None);
        assert_eq!(index.window(&s, 0), 0..WINDOW);
        assert_eq!(index.progress(), Some((1, WINDOW)));
        assert!(index.more.get().is_none());
        for i in 1..8 {
            assert_eq!(index.window(&s, i * WINDOW), i * WINDOW..(i + 1) * WINDOW);
        }
        let known = index.progress();
        assert_eq!(known, Some((8, 8 * WINDOW)));
        for a in [0, 7 * WINDOW, 42, 3 * WINDOW - 1] {
            assert!(index.window(&s, a).contains(&a));
            assert_eq!(index.progress(), known);
        }
        assert_eq!(index.window(&s, s.len() - 1), s.len() - WINDOW..s.len());
        assert_eq!(index.progress(), Some((512, s.len())));
    }
}
