//! Metadata-only PDF route. Only the finished label crosses to the shell.
use native_ui::dsl::{ActionId, Node};
use smallthingz_native_ui::alldoc::{
    ReaderAction, ReaderActions, ReaderLayout, ReaderPalette, ReaderText,
    pdf::{Cancellation, Error, PageMetrics, PdfService},
};
use std::fs::File;

fn message(error: Error) -> &'static str {
    match error {
        Error::Cancelled => "Document open cancelled.",
        Error::Unavailable => "Android PDF service is unavailable.",
        Error::NotReadOnly => "PDF inspection requires a read-only file.",
        Error::NotSeekable => "PDF inspection requires a complete, seekable file.",
        Error::CannotIsolateOffset => "Could not open an independent PDF descriptor.",
        Error::ProtectedOrDenied => "The PDF is protected or access was denied.",
        Error::PageOutOfRange => "The PDF has no readable first page.",
        Error::InvalidMetric => "The first PDF page has invalid dimensions.",
        Error::OpenFailed => "Could not open the PDF.",
        Error::CloseFailed => "Could not close the PDF.",
        _ => "Could not inspect the first PDF page.",
    }
}

fn check(cancel: &Cancellation) -> Result<(), &'static str> {
    if cancel.is_cancelled() { Err(message(Error::Cancelled)) } else { Ok(()) }
}

// Synchronous on the picker worker. After open, defer all early returns until
// close has run, including cancellation and first-page inspection failures.
pub(super) fn inspect(
    file: File, service: Option<&PdfService>, cancel: &Cancellation,
) -> Result<Page, &'static str> {
    check(cancel)?;
    let service = service.ok_or_else(|| message(Error::Unavailable))?;
    let mut document = service.open(file, cancel).map_err(message)?;
    let count = document.page_count();
    let metrics = check(cancel).and_then(|()| {
        if count == 0 { return Err(message(Error::PageOutOfRange)); }
        document.page_metrics(0, cancel).map_err(message)
    });
    finish(count, metrics, cancel, || document.close())
}

fn finish(
    count: u32, metrics: Result<PageMetrics, &'static str>, cancel: &Cancellation,
    close: impl FnMut() -> Result<(), Error>,
) -> Result<Page, &'static str> {
    super::close_pdf(close).map_err(message)?;
    let metrics = metrics?; // In particular, a failed Page.close beats late cancellation.
    check(cancel)?;
    Page::new(count, metrics)
}

pub(crate) struct Page {
    status: Box<str>,
    pub(crate) home: ActionId,
    pub(crate) home_back: Option<std::num::NonZeroU32>,
}

impl Page {
    fn new(count: u32, metrics: PageMetrics) -> Result<Self, &'static str> {
        Ok(Self {
            home: super::document_home_action()?,
            status: format!("Page 1/{count}: {} × {} points", metrics.width_points(), metrics.height_points()).into_boxed_str(),
            home_back: None, // the UI accepts the worker's ticket before assigning a return destination
        })
    }

    pub(crate) fn with_node<R>(
        &self, width: i32, height: i32, density: f32,
        palette: ReaderPalette<'_>, submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        ReaderLayout::new(width, height, density).with_node(
            ReaderText {
                scope: "PDF document",
                status: &self.status,
                body: "PDF page image unavailable",
            },
            ReaderActions {
                back: ReaderAction { label: "Back to Home", action: self.home.0, enabled: true },
                paging: None,
            },
            palette,
            submit,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use native_ui::{IRect, dsl::Content};

    #[test]
    fn close_faults_beat_late_cancel_and_retry_only_the_renderer() {
        let cancel = Cancellation::default();
        cancel.cancel();
        let failed = message(Error::CloseFailed);
        for (metrics_failed, failures, expected) in [
            (true, 0, failed), (false, 1, failed), (false, 2, failed),
            (false, 0, message(Error::Cancelled)),
        ] {
            let mut calls = 0;
            let metrics = if metrics_failed { Err(failed) } else { Ok(PageMetrics::new(600, 800).unwrap()) };
            let result = finish(3, metrics, &cancel, || {
                calls += 1;
                if calls <= failures { Err(Error::CloseFailed) } else { Ok(()) }
            });
            assert_eq!(result.err(), Some(expected));
            assert_eq!(calls, if failures == 0 { 1 } else { 2 });
        }
    }

    #[test]
    fn metadata_pdf_back_is_local_even_with_the_same_page_metrics() {
        super::super::tests::check_visible_pdf_back("Back to Home", |shell| {
            let metrics = PageMetrics::new(600, 800).unwrap();
            let page = finish(3, Ok(metrics), &Cancellation::default(), || Ok(())).unwrap();
            shell.route = crate::Route::Pdf(page);
        });
    }

    #[test]
    fn first_page_metadata_uses_four_stock_nodes_at_the_supplied_density() {
        let page = Page::new(3, PageMetrics::new(600, 800).unwrap()).unwrap();
        let back = page.home;
        for (density, back_bounds) in [
            (1.0, IRect::new(16, 12, 192, 68)),
            (2.0, IRect::new(32, 24, 384, 136)),
        ] {
            page.with_node(480, 960, density, ReaderPalette::Inherit, |root| {
                assert_eq!(root.bounds, IRect::new(0, 0, 480, 960));
                let Content::Frame { children: [button, scope, status, body] } = root.content
                    else { panic!("expected four stock reader controls") };
                assert_eq!(button.bounds, back_bounds);
                assert!(matches!(button.content, Content::Button {
                    label: "Back to Home", enabled: true, action, ..
                } if action == back));
                assert!(matches!(scope.content, Content::Text { text: "PDF document" }));
                assert!(matches!(status.content, Content::Text { text: "Page 1/3: 600 × 800 points" }));
                assert!(matches!(body.content, Content::Text { text: "PDF page image unavailable" }));
            });
        }
    }
}
