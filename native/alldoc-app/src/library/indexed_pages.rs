//! Keep one settled database page while its adjacent read is pending. Stock owns ordering and matching.
use super::Sort;

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct PageQuery {
    pub text: String,
    pub sort: Sort,
    pub hidden: u8,
    pub offset: usize,
    pub limit: usize,
}

/// A row in the displayed catalog read, not authority to open a document.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct IndexedRow {
    pub(crate) generation: i64,
    pub(crate) index: usize,
    pub(crate) document_id: i64,
}

#[derive(Debug)]
pub(crate) struct PageLabel {
    pub document_id: i64,
    pub caption: String,
    pub name: String,
}

#[cfg(test)]
impl From<&str> for PageLabel {
    fn from(s: &str) -> Self { Self { document_id: 0, caption: s.into(), name: s.into() } }
}

#[derive(Debug)]
pub(crate) struct Page {
    pub generation: i64,
    pub labels: Vec<PageLabel>,
    pub more: bool,
}

impl Page {
    pub fn contains(&self, row: IndexedRow) -> bool {
        self.generation == row.generation &&
            self.labels.get(row.index).is_some_and(|label| label.document_id == row.document_id)
    }
}

#[derive(Debug, Default)]
pub(crate) struct IndexedPages {
    pub(super) generation: Option<i64>,
    pub rows: Option<(PageQuery, Page)>,
    pub failed: Option<PageQuery>,
}

impl IndexedPages {
    pub fn rows_for(&self, request: &PageQuery) -> Option<(&PageQuery, &Page)> {
        let (key, page) = self.rows.as_ref()?;
        let adjacent = key.limit > 0 && key.limit == request.limit && key.sort == request.sort &&
            key.hidden == request.hidden && key.text == request.text && !page.labels.is_empty() &&
            key.offset.abs_diff(request.offset) == key.limit && (request.offset < key.offset || page.more);
        (key == request || adjacent).then_some((key, page))
    }

    /// Preserve the settled rows and their original read handle only across neighboring windows.
    pub fn begin(&mut self, request: &PageQuery) -> bool {
        self.failed = None;
        if self.rows_for(request).is_some_and(|(key, _)| key != request) { return true; }
        self.rows = None;
        false
    }

    /// A successor generation may have removed or reordered every previous row.
    /// Return to its first window before displaying a nonzero offset.
    pub fn accept(&mut self, key: PageQuery, page: Result<Page, ()>) -> bool {
        let Ok(page) = page else {
            self.begin(&key);
            self.failed = Some(key);
            return true;
        };
        self.failed = None;
        let changed = self.generation.replace(page.generation) != Some(page.generation);
        if key.offset > 0 && (changed || page.labels.is_empty()) {
            self.rows = None;
            return false;
        }
        self.rows = Some((key, page));
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn adjacent_failure_never_lends_rows_to_another_window_or_query() {
        let key = PageQuery { text: "report".into(), sort: Sort::NameAsc, hidden: 4, offset: 0, limit: 2 };
        let next = PageQuery { offset: 2, ..key.clone() };
        let mut pages = IndexedPages::default();
        pages.accept(key.clone(), Ok(Page { generation: 1, labels: vec!["first".into(), "second".into()], more: true }));
        assert!(pages.begin(&next));
        pages.accept(next.clone(), Err(()));
        assert_eq!(pages.failed.as_ref(), Some(&next));
        assert_eq!(pages.rows_for(&next).unwrap().0, &key);
        for other in [
            PageQuery { text: "report 2".into(), ..next.clone() },
            PageQuery { hidden: 0, ..next.clone() },
            PageQuery { sort: Sort::NameDesc, ..next.clone() },
            PageQuery { limit: 1, ..next.clone() },
            PageQuery { offset: 4, ..next.clone() },
        ] {
            assert!(pages.rows_for(&other).is_none());
        }
        assert!(pages.begin(&next));
        assert!(pages.failed.is_none());
        assert!(!pages.accept(next.clone(), Ok(Page { generation: 2, labels: vec!["changed".into()], more: false })));
        assert!(pages.rows.is_none());
        assert!(pages.failed.is_none());
        pages.accept(key, Ok(Page { generation: 2, labels: vec!["last".into()], more: false }));
        assert!(pages.rows_for(&next).is_none());
    }

    #[test]
    fn page_after_catalog_change_restarts_at_first_row() {
        let mut pages = IndexedPages::default();
        let mut key = PageQuery { text: String::new(), sort: Sort::ModifiedDesc, hidden: 8, offset: 0, limit: 1 };
        let page = |generation, name: &str| Ok(Page { generation, labels: vec![name.into()], more: true });
        assert!(pages.accept(key.clone(), page(5, "First.rtf")));
        key.offset = 1;
        assert!(pages.accept(key.clone(), page(5, "Second.rtf")));
        assert!(!pages.accept(key.clone(), page(6, "Moved.rtf")));
        assert!(pages.rows.is_none());
        key.offset = 0;
        assert!(pages.accept(key.clone(), page(6, "Moved.rtf")));
        key.offset = 1;
        assert!(!pages.accept(key, Ok(Page { generation: 6, labels: vec![], more: false })));
    }
}
