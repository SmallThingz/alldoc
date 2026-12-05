//! Owned by the open worker, inside its Slot lifetime. No renderer or unadmitted bitmap in replies.
use super::pdf_page::{BaseRequest, Candidate, PreparedBase, Promotion};
use smallthingz_native_ui::alldoc::pdf::{Cancellation, Error, PdfBitmap, PdfDocument, PdfService};
use std::{fs::File, marker::PhantomData, rc::Rc};

#[cfg(feature = "external-pdf-zoom")]
use super::{zoom_mount::Credit, zoom_worker::{ZoomCandidate, ZoomImage, ZoomRequest}};
#[cfg(feature = "external-pdf-zoom")]
use std::sync::Arc;

pub(super) struct Session {
    doc: Option<PdfDocument>,
    held: Option<(BaseRequest, PdfBitmap)>,
    #[cfg(feature = "external-pdf-zoom")]
    zoom_held: Option<(ZoomRequest, PdfBitmap, Arc<Credit>)>,
    #[cfg(feature = "external-pdf-zoom")]
    last_zoom: Option<u64>,
    _worker_only: PhantomData<Rc<()>>,
}

// Enforce this on the actual reply payloads, not on a stand-in for a JNI handle.
const _: fn() = || {
    fn reply<T: Send + 'static>() {}
    reply::<Candidate>();
    reply::<PreparedBase>();
    #[cfg(feature = "external-pdf-zoom")]
    {
        reply::<super::zoom_worker::ZoomWork>();
        reply::<super::zoom_worker::ZoomReply>();
    }
};

fn message(error: Error) -> &'static str {
    match error {
        Error::Cancelled => "PDF preview cancelled.",
        Error::Unavailable => "Android PDF preview is unavailable.",
        Error::ProtectedOrDenied => "The PDF is protected or read access was denied.",
        Error::NotReadOnly | Error::NotSeekable | Error::CannotIsolateOffset =>
            "PDF preview requires a complete, seekable, read-only file.",
        Error::OpenFailed => "Could not open the PDF.",
        Error::PageOutOfRange | Error::InvalidMetric => "Invalid PDF page.",
        Error::InvalidRaster => "Invalid PDF page raster.",
        Error::OutOfMemory => "Could not allocate the PDF preview.",
        Error::RenderFailed => "Could not render the PDF page.",
        Error::CloseFailed => "Could not close the PDF renderer.",
    }
}

fn check(cancel: &Cancellation) -> Result<(), &'static str> {
    if cancel.is_cancelled() { Err(message(Error::Cancelled)) } else { Ok(()) }
}

impl Session {
    pub(super) fn open(
        file: File, service: Option<&PdfService>, cancel: &Cancellation,
    ) -> Result<Self, &'static str> {
        check(cancel)?;
        let doc = service.ok_or(message(Error::Unavailable))?.open(file, cancel).map_err(message)?;
        let mut session = Self { doc: Some(doc), held: None, _worker_only: PhantomData,
            #[cfg(feature = "external-pdf-zoom")]
            zoom_held: None,
            #[cfg(feature = "external-pdf-zoom")]
            last_zoom: None,
        };
        if cancel.is_cancelled() {
            session.retire().map_err(message)?;
            return Err(message(Error::Cancelled));
        }
        Ok(session)
    }

    pub(super) fn count(&self) -> u32 {
        self.doc.as_ref().map_or(0, PdfDocument::page_count)
    }

    pub(super) fn is_retired(&self) -> bool { self.doc.is_none() }

    fn page_call<T>(
        &mut self, cancel: &Cancellation, call: impl FnOnce(&mut PdfDocument) -> Result<T, Error>,
    ) -> Result<T, &'static str> {
        check(cancel)?;
        let result = call(self.doc.as_mut().ok_or(message(Error::Unavailable))?);
        self.after_call(result, cancel)
    }

    fn after_call<T>(&mut self, result: Result<T, Error>, cancel: &Cancellation) -> Result<T, &'static str> {
        // Neither a failed Page.close nor loss of the service is a page retry.
        // Close on this worker before observing a concurrent cancellation.
        match result {
            Err(error @ (Error::CloseFailed | Error::Unavailable)) => {
                let closed = self.retire();
                if matches!(error, Error::CloseFailed) || closed.is_err() {
                    Err(message(Error::CloseFailed))
                } else {
                    Err(message(error))
                }
            }
            result => {
                check(cancel)?;
                result.map_err(message)
            }
        }
    }

    pub(super) fn render(
        &mut self, req: BaseRequest, cancel: &Cancellation,
    ) -> Result<Candidate, &'static str> {
        check(cancel)?;
        #[cfg(feature = "external-pdf-zoom")]
        if self.zoom_held.is_some() { return Err("PDF region is awaiting promotion or discard."); }
        if self.held.is_some() { return Err("PDF page is awaiting promotion or discard."); }
        if req.ticket.page() != req.page { return Err(message(Error::PageOutOfRange)); }
        let mut plan = None;
        let bitmap = self.page_call(cancel, |doc| doc.retain_first_with(req.page, cancel, |metrics| {
            let measured = req.plan(metrics)?;
            let width = measured.width;
            plan = Some(measured);
            Ok(width)
        }))?;
        let plan = plan.ok_or(message(Error::InvalidRaster))?;
        let candidate = plan.candidate(&bitmap).ok_or(message(Error::InvalidRaster))?;
        self.held = Some((req, bitmap));
        Ok(candidate)
    }

    pub(super) fn discard(&mut self, req: BaseRequest) {
        drop(self.held.take_if(|(held, _)| *held == req));
    }

    pub(super) fn promote(
        &mut self, permit: Promotion, cancel: &Cancellation,
    ) -> Result<PreparedBase, &'static str> {
        if cancel.is_cancelled() {
            drop(self.held.take());
            return Err(message(Error::Cancelled));
        }
        // An old acknowledgement must not consume a newer candidate.
        let held = self.held.take_if(|(req, _)| *req == permit.request())
            .ok_or("PDF page request is no longer current.")?;
        let page = permit.prepare(held.0, held.1);
        // After transfer, release a late result; never recycle promoted pixels.
        self.after_call(page, cancel)
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn render_zoom(&mut self, req: ZoomRequest, credit: Arc<Credit>, cancel: &Cancellation)
        -> Result<ZoomCandidate, &'static str>
    {
        check(cancel)?;
        if self.held.is_some() || self.zoom_held.is_some() {
            return Err("PDF raster is awaiting promotion or discard.");
        }
        if !credit.covers(req.id) || !req.valid() || self.last_zoom.is_some_and(|id| req.id <= id) {
            return Err(message(Error::InvalidRaster));
        }
        // An admitted render consumes this route-local serial even on failure.
        self.last_zoom = Some(req.id);
        let bitmap = self.page_call(cancel, |doc| doc.retain_region(req.source.page, req.plan.region, cancel))?;
        let candidate = req.candidate(&bitmap).map_err(message)?;
        self.zoom_held = Some((req, bitmap, credit));
        Ok(candidate)
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn discard_zoom(&mut self, req: ZoomRequest) {
        drop(self.zoom_held.take_if(|(held, _, _)| *held == req));
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn promote_zoom(&mut self, permit: ZoomCandidate, cancel: &Cancellation)
        -> Result<ZoomImage, &'static str>
    {
        let (request, bitmap, credit) = self.zoom_held.take_if(|(held, _, _)| *held == permit.request)
            .ok_or("PDF region request is no longer current.")?;
        // Keep the charge through disposal of the raw lease on every exit.
        let transfer = || {
            if cancel.is_cancelled() { return Err(Error::Cancelled); }
            let actual = request.candidate(&bitmap)?;
            if actual != permit { return Err(Error::InvalidRaster); }
            bitmap.into_image()
        };
        let image = self.after_call(transfer(), cancel)?;
        Ok(ZoomImage { request, image, credit, bytes: permit.bytes })
    }

    fn retire(&mut self) -> Result<(), Error> {
        #[cfg(feature = "external-pdf-zoom")]
        drop(self.zoom_held.take());
        drop(self.held.take());
        let Some(mut doc) = self.doc.take() else { return Ok(()) };
        // No destructor retry after explicit close. Keep the handle for the
        // single inline retry; repeated failure does not prove FD closure.
        super::close_pdf(|| doc.close())
    }
}

impl Drop for Session {
    fn drop(&mut self) { let _ = self.retire(); }
}
