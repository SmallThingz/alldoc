use super::{
    Reply, Stop, OpenedPdf,
    pdf_page::{BaseRequest, Promotion},
    pdf_session::Session,
};
use crate::platform_contract::Ticket;
use smallthingz_native_ui::alldoc::pdf::PdfService;
use std::{fs::File, sync::Arc};

/// One accepted document per route worker. Drop inside the worker's Slot lifetime.
#[derive(Default)]
pub(super) struct PdfJobs(Option<(Ticket, Session)>,
    #[cfg(feature = "external-pdf-owned-input")]
    Option<smallthingz_native_ui::alldoc::pdf::PdfOwnedOpenFailure>,
);

impl PdfJobs {
    pub(super) fn open(
        &mut self, file: File, ticket: Ticket, service: Option<&Arc<PdfService>>, cancel: &Arc<Stop>,
        #[cfg(feature = "external-pdf-owned-input")] producer: Option<&Arc<super::pdf_owned_input::Producer>>,
    ) -> Reply {
        // A failed cleanup belongs to this worker until exit; never replace it.
        #[cfg(feature = "external-pdf-owned-input")]
        if self.1.is_some() { return Reply::PdfOpened(ticket, Err("PDF cleanup is still unconfirmed.")); }
        #[cfg(feature = "external-pdf-owned-input")]
        if self.0.is_none() && let Some(producer) = producer {
            return self.open_owned(file, ticket, service, cancel, producer);
        }
        // Neither a replay nor a foreign open may replace the live renderer.
        let result = match &self.0 {
            Some((held, _)) if *held == ticket => Err("PDF document is already open."),
            Some(_) => Err("PDF document ticket does not match."),
            None => Session::open(file, service, cancel).and_then(|session| {
                let (_, session) = self.0.insert((ticket, session));
                session.finish_open(cancel).map(|count| OpenedPdf { count, appearance: None })
            }),
        };
        Reply::PdfOpened(ticket, result)
    }

    #[cfg(feature = "external-pdf-owned-input")]
    fn open_owned(&mut self, file: File, ticket: Ticket, service: Option<&Arc<PdfService>>,
        cancel: &Arc<Stop>, producer: &super::pdf_owned_input::Producer) -> Reply {
        use super::pdf_session::message;
        use smallthingz_native_ui::alldoc::pdf::Error;
        let result = (|| {
            if cancel.is_cancelled() { return Err(message(Error::Cancelled)); }
            let service = service.ok_or(message(Error::Unavailable))?;
            let lease = producer.lease(file, cancel.clone()).map_err(message)?;
            // Read on this original worker and carry only this ticket's settled
            // snapshot. No UI preference I/O or invented document-state lookup.
            let appearance = lease.appearance(cancel).map_err(message)?;
            match service.open_owned_reader(Box::new(lease), cancel) {
                Ok(doc) => {
                    let (_, session) = self.0.insert((ticket, Session::from_opened(doc)));
                    session.finish_open(cancel).map(|count| OpenedPdf { count, appearance })
                }
                Err(mut failure) => {
                    let error = failure.error();
                    // Exactly one explicit rollback retry. It never opens/draws.
                    if failure.cleanup_pending() { let _ = failure.close(); }
                    if failure.cleanup_pending() { self.1 = Some(failure); }
                    Err(message(error))
                }
            }
        })();
        Reply::PdfOpened(ticket, result)
    }

    fn session(&mut self, ticket: Ticket) -> Result<&mut Session, &'static str> {
        match &mut self.0 {
            Some((held, session)) if *held == ticket => Ok(session),
            _ => Err("PDF document ticket does not match."),
        }
    }

    pub(super) fn render(&mut self, req: BaseRequest, cancel: &Stop) -> Reply {
        let session = match self.session(req.document) {
            Ok(session) => session,
            Err(error) => return Reply::Rendered(req, Err(error)),
        };
        match session.render(req, cancel) {
            Err(error) if session.is_retired() => Reply::PdfRetired(req.document, error),
            result => Reply::Rendered(req, result),
        }
    }

    pub(super) fn promote(&mut self, p: Promotion, cancel: &Stop) -> Reply {
        let req = p.request();
        let session = match self.session(req.document) {
            Ok(session) => session,
            Err(error) => return Reply::Promoted(req, Err(error)),
        };
        match session.promote(p, cancel) {
            Err(error) if session.is_retired() => Reply::PdfRetired(req.document, error),
            result => Reply::Promoted(req, result),
        }
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn zoom(&mut self, work: super::zoom_worker::ZoomWork, cancel: &Stop) -> Reply {
        use super::zoom_worker::{ZoomRenderFailure, ZoomReply, ZoomWork};
        let req = match &work {
            ZoomWork::Render(req, _) | ZoomWork::Discard(req) => *req,
            ZoomWork::Promote(candidate) => candidate.request,
        };
        let document = req.source.document;
        let session = match self.session(document) {
            Ok(session) => session,
            Err(reason) => return Reply::Zoom(match work {
                ZoomWork::Render(..) => ZoomReply::Rendered(req, Err(reason.into())),
                ZoomWork::Promote(_) => ZoomReply::Promoted(req, Err(reason)),
                ZoomWork::Discard(_) => ZoomReply::Discarded(req),
            }),
        };
        let result = match work {
            ZoomWork::Render(_, credit) => ZoomReply::Rendered(req, session.render_zoom(req, credit, cancel)),
            ZoomWork::Promote(p) => ZoomReply::Promoted(req, session.promote_zoom(p, cancel)),
            ZoomWork::Discard(_) => {
                session.discard_zoom(req);
                ZoomReply::Discarded(req)
            }
        };
        if let ZoomReply::Rendered(_, Err(ZoomRenderFailure::Terminal(reason))) | ZoomReply::Promoted(_, Err(reason)) = &result
            && session.is_retired()
        {
            return Reply::PdfRetired(document, *reason);
        }
        Reply::Zoom(result)
    }

    pub(super) fn discard(&mut self, req: BaseRequest) -> Reply {
        if let Ok(session) = self.session(req.document)
            && let Err(error) = session.discard(req)
        { return Reply::PdfRetired(req.document, error); }
        // No bitmap for this request remains here. Never acknowledge another request's disposal.
        Reply::Discarded(req)
    }
}
