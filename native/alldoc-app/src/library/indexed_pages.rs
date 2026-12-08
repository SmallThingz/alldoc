//! Only the current bounded database window is present. Stock owns ordering and matching.
use super::Sort;

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct PageQuery {
    pub text: String,
    pub sort: Sort,
    pub hidden: u8,
    pub offset: usize,
    pub limit: usize,
}

#[derive(Debug)]
pub(crate) struct Page {
    pub generation: i64,
    pub labels: Vec<String>,
    pub more: bool,
}

#[derive(Debug, Default)]
pub(crate) struct IndexedPages {
    generation: Option<i64>,
    pub result: Option<(PageQuery, Result<Page, ()>)>,
}

impl IndexedPages {
    /// A successor generation may have removed or reordered every previous row.
    /// Return to its first window before displaying a nonzero offset.
    pub fn accept(&mut self, key: PageQuery, page: Result<Page, ()>) -> bool {
        if let Ok(page) = &page {
            let changed = self.generation.replace(page.generation) != Some(page.generation);
            if key.offset > 0 && (changed || page.labels.is_empty()) {
                self.result = None;
                return false;
            }
        }
        self.result = Some((key, page));
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn page_after_catalog_change_restarts_at_first_row() {
        let mut pages = IndexedPages::default();
        let mut key = PageQuery { text: String::new(), sort: Sort::ModifiedDesc, hidden: 8, offset: 0, limit: 1 };
        let page = |generation, name: &str| Ok(Page { generation, labels: vec![name.into()], more: true });
        assert!(pages.accept(key.clone(), page(5, "First.rtf")));
        key.offset = 1;
        assert!(pages.accept(key.clone(), page(5, "Second.rtf")));
        assert!(!pages.accept(key.clone(), page(6, "Moved.rtf")));
        assert!(pages.result.is_none());
        key.offset = 0;
        assert!(pages.accept(key.clone(), page(6, "Moved.rtf")));
        key.offset = 1;
        assert!(!pages.accept(key, Ok(Page { generation: 6, labels: vec![], more: false })));
    }
}
