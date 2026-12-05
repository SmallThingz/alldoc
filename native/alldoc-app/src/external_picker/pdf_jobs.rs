use super::{
    Reply, Stop,
    pdf_page::{BaseRequest, Promotion},
    pdf_session::Session,
};
use crate::platform_contract::Ticket;
use smallthingz_native_ui::alldoc::pdf::PdfService;
use std::fs::File;

/// One accepted document per route worker. Drop inside the worker's Slot lifetime.
#[derive(Default)]
pub(super) struct PdfJobs(Option<(Ticket, Session)>);

impl PdfJobs {
    pub(super) fn open(
        &mut self, file: File, ticket: Ticket, service: Option<&PdfService>, cancel: &Stop,
    ) -> Reply {
        // Neither a replay nor a foreign open may replace the live renderer.
        let result = match &self.0 {
            Some((held, _)) if *held == ticket => Err("PDF document is already open."),
            Some(_) => Err("PDF document ticket does not match."),
            None => Session::open(file, service, cancel).map(|session| {
                let count = session.count();
                self.0 = Some((ticket, session));
                count
            }),
        };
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

    pub(super) fn discard(&mut self, req: BaseRequest) -> Reply {
        if let Ok(session) = self.session(req.document) {
            session.discard(req);
        }
        // No bitmap for this request remains here. Never acknowledge another request's disposal.
        Reply::Discarded(req)
    }
}
