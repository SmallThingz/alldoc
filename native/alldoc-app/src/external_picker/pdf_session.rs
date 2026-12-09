//! Owned by the open worker, inside its Slot lifetime. No renderer or unadmitted bitmap in replies.
use super::pdf_page::{BaseRequest, Candidate, PreparedBase, Promotion};
use smallthingz_native_ui::alldoc::pdf::{Cancellation, Error, PdfBitmap, PdfReaderDocument, PdfReaderPage, PdfService};
use std::{fs::File, marker::PhantomData, rc::Rc, sync::Arc};
use crate::reader::BaseTicket;

#[cfg(feature = "external-pdf-zoom")]
use super::{zoom_mount::Credit, zoom_worker::{ZoomCandidate, ZoomImage, ZoomRenderFailure, ZoomRequest}};

pub(super) struct Session {
    doc: Option<PdfReaderDocument>,
    cleanup: Option<PdfReaderDocument>,
    sources: [Option<(BaseTicket, PdfReaderPage)>; 2],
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

pub(super) fn message(error: Error) -> &'static str {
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

fn check(cancel: &Cancellation) -> Result<(), Error> {
    if cancel.is_cancelled() { Err(Error::Cancelled) } else { Ok(()) }
}

impl Session {
    pub(super) fn open(
        file: File, service: Option<&Arc<PdfService>>, cancel: &Cancellation,
    ) -> Result<Self, &'static str> {
        check(cancel).map_err(message)?;
        let doc = service.ok_or(message(Error::Unavailable))?.open_reader(file, cancel).map_err(message)?;
        // Transfer custody first. A failed post-open retirement must remain in
        // PdfJobs until its original worker exits, not in this local constructor.
        Ok(Self::from_opened(doc))
    }

    /// Called only after PdfJobs installs this exact session in its worker slot.
    pub(super) fn finish_open(&mut self, cancel: &Cancellation) -> Result<u32, &'static str> {
        if cancel.is_cancelled() {
            self.retire().map_err(message)?;
            return Err(message(Error::Cancelled));
        }
        Ok(self.count())
    }

    pub(super) fn from_opened(doc: PdfReaderDocument) -> Self {
        Self { doc: Some(doc), cleanup: None, sources: [None, None], held: None, _worker_only: PhantomData,
            #[cfg(feature = "external-pdf-zoom")]
            zoom_held: None,
            #[cfg(feature = "external-pdf-zoom")]
            last_zoom: None,
        }
    }

    pub(super) fn count(&self) -> u32 {
        self.doc.as_ref().map_or(0, PdfReaderDocument::page_count)
    }

    pub(super) fn is_retired(&self) -> bool { self.doc.is_none() }

    fn page_call<T>(
        &mut self, cancel: &Cancellation, call: impl FnOnce(&mut PdfReaderDocument) -> Result<T, Error>,
    ) -> Result<T, Error> {
        check(cancel)?;
        let result = call(self.doc.as_mut().ok_or(Error::Unavailable)?);
        self.after_call(result, cancel)
    }

    fn after_call<T>(&mut self, result: Result<T, Error>, cancel: &Cancellation) -> Result<T, Error> {
        // Neither a failed Page.close nor loss of the service is a page retry.
        // Close on this worker before observing a concurrent cancellation.
        match result {
            Err(error @ (Error::CloseFailed | Error::Unavailable)) => {
                let closed = self.retire();
                if matches!(error, Error::CloseFailed) || closed.is_err() {
                    Err(Error::CloseFailed)
                } else {
                    Err(error)
                }
            }
            result => {
                check(cancel)?;
                result
            }
        }
    }

    pub(super) fn render(
        &mut self, req: BaseRequest, cancel: &Cancellation,
    ) -> Result<Candidate, &'static str> {
        check(cancel).map_err(message)?;
        #[cfg(feature = "external-pdf-zoom")]
        if self.zoom_held.is_some() { return Err("PDF region is awaiting promotion or discard."); }
        if self.held.is_some() { return Err("PDF page is awaiting promotion or discard."); }
        if req.ticket.page() != req.page { return Err(message(Error::PageOutOfRange)); }
        self.keep_source(req.shown_ticket)?;
        let mut plan = None;
        // A new candidate must not retire the still-displayed or cached base.
        // Requested semantic roles use the same selected source for base/detail.
        // Ordinary/ineligible inputs retain the SDK's authored fallback.
        let (bitmap, source) = self.page_call(cancel, |doc| doc.retain_additional_base_with(req.page, req.appearance, cancel, |metrics| {
            let measured = req.plan(metrics)?;
            let width = measured.width;
            plan = Some(measured);
            Ok(width)
        })).map_err(message)?;
        // keep_source retained only the receipt for req.shown_ticket. Compare the
        // producer's actual choice (None means authored), not the requested palette.
        if let Some((_, shown)) = self.sources.iter().flatten().next()
            && shown.page_index() == req.page && !req.allows_appearance(shown.appearance(), source.appearance())
        {
            self.release_receipt(&source)?;
            return Err("The new render would change the displayed page's appearance.");
        }
        let candidate = plan.and_then(|plan| plan.candidate(&bitmap));
        let Some(candidate) = candidate else {
            self.release_receipt(&source)?;
            return Err(message(Error::InvalidRaster));
        };
        let Some(slot) = self.sources.iter_mut().find(|slot| slot.is_none()) else {
            self.release_receipt(&source)?;
            return Err("PDF source receipt capacity is unavailable.");
        };
        *slot = Some((req.ticket, source));
        self.held = Some((req, bitmap));
        Ok(candidate)
    }

    fn release_receipt(&mut self, receipt: &PdfReaderPage) -> Result<(), &'static str> {
        let result = self.doc.as_mut().ok_or(message(Error::Unavailable))?.retire_page(receipt);
        match result {
            Ok(true) => Ok(()),
            Ok(false) => {
                let _ = self.retire();
                Err("PDF source receipt no longer belongs to this reader.")
            }
            Err(error) => {
                let _ = self.retire();
                Err(message(error))
            }
        }
    }

    fn forget_source(&mut self, ticket: BaseTicket) -> Result<(), &'static str> {
        if let Some(index) = self.sources.iter().position(|slot| slot.as_ref().is_some_and(|(key, _)| *key == ticket)) {
            let (_, receipt) = self.sources[index].take().unwrap();
            self.release_receipt(&receipt)?;
        }
        Ok(())
    }

    fn keep_source(&mut self, ticket: Option<BaseTicket>) -> Result<(), &'static str> {
        // Refuse a stale/damaged mapping BEFORE retiring any successor source.
        if let Some(ticket) = ticket
            && !self.sources.iter().flatten().any(|(key, _)| *key == ticket)
        { return Err("PDF displayed source is no longer available."); }
        for index in 0..self.sources.len() {
            if self.sources[index].as_ref().is_some_and(|(key, _)| Some(*key) != ticket) {
                let (_, receipt) = self.sources[index].take().unwrap();
                self.release_receipt(&receipt)?;
            }
        }
        Ok(())
    }

    pub(super) fn discard(&mut self, req: BaseRequest) -> Result<(), &'static str> {
        // A stale discard must not retire an already-promoted/displayed receipt.
        if self.held.as_ref().is_some_and(|(held, _)| *held == req) {
            drop(self.held.take());
            self.forget_source(req.ticket)?;
        }
        Ok(())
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
        let ticket = held.0.ticket;
        let page = permit.prepare(held.0, held.1);
        // After transfer, release a late result; never recycle promoted pixels.
        let result = self.after_call(page, cancel).map_err(message);
        if result.is_err() && !self.is_retired() { self.forget_source(ticket)?; }
        result
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn render_zoom(&mut self, req: ZoomRequest, credit: Arc<Credit>, cancel: &Cancellation)
        -> Result<ZoomCandidate, ZoomRenderFailure>
    {
        check(cancel).map_err(message)?;
        if self.held.is_some() || self.zoom_held.is_some() {
            return Err("PDF raster is awaiting promotion or discard.".into());
        }
        if !credit.covers(req.id) || !req.valid() || self.last_zoom.is_some_and(|id| req.id <= id) {
            return Err(message(Error::InvalidRaster).into());
        }
        let source = self.sources.iter().flatten().find(|(ticket, _)| *ticket == req.source.base)
            .map(|(_, receipt)| receipt.clone()).ok_or("PDF base source is no longer available.")?;
        // Validate the exact receipt BEFORE pruning; a stale request cannot
        // retire a successor. The UI drops its neighbor before issuing zoom.
        self.keep_source(Some(req.source.base))?;
        // An admitted render consumes this route-local serial even on failure.
        self.last_zoom = Some(req.id);
        let bitmap = self.page_call(cancel, |doc| doc.retain_region(&source, req.plan.region, cancel))
            .map_err(ZoomRenderFailure::region)?
            .ok_or("PDF base source is no longer available.")?;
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
        let image = self.after_call(transfer(), cancel).map_err(message)?;
        Ok(ZoomImage { request, image, credit, bytes: permit.bytes })
    }

    fn retire(&mut self) -> Result<(), Error> {
        #[cfg(feature = "external-pdf-zoom")]
        drop(self.zoom_held.take());
        drop(self.held.take());
        self.sources = [None, None];
        // Only active doc is renderable. Two failed closes retain its exact
        // close-only owner until this original worker exits; no implicit retry.
        super::pdf_cleanup::retire(&mut self.doc, &mut self.cleanup, PdfReaderDocument::close)
    }
}

impl Drop for Session {
    fn drop(&mut self) { let _ = self.retire(); }
}
