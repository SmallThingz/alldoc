//! Receiving-Activity editor owner, composed with the original service registration.
//! No model, Activity or window is projected to the per-flow document worker.
use jni::{Env, objects::JObject};
mod window;
mod scene;
pub(crate) use scene::{Scene, Progress};
use window::Window;
use std::rc::Rc;
pub(crate) use window::{LibrarySearch, SearchChange, IndexedInput, PageRead, LibraryFilters, DraftAvailability, DraftWatch as DraftObservation, Editor, HomeWatch, MountedEditor, EditorMount, LeaveRequest, MountCallbacks, PreparedDrafts, PreparationStatus};

#[cfg(feature = "external-pdf-owned-input")]
type Stock = crate::external_picker::pdf_owned_input::Services;
#[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-owned-input")))]
type Stock = smallthingz_native_ui::alldoc::AndroidReaderServices;
#[cfg(not(feature = "external-pdf-reader"))]
type Stock = smallthingz_native_ui::saf::DocumentPicker;

pub(crate) enum DismissSearch { Close, Menu, Back(std::num::NonZeroU32) }

pub(crate) struct Services {
    pub(crate) stock: Stock,
    // Registration lifetime, not a process cache. Holding this does not issue a leave proof.
    _editor: Rc<Window>,
}
impl Services {
    /// A weak handle to the already-bound UI owner, for the original initializer.
    /// Obtaining it starts no model, observation, worker or editor.
    pub(crate) fn editor(&self) -> Editor { Window::editor(&self._editor) }
    /// Projection at binding only: no Window/Activity or borrowed picker may cross
    /// to a document worker, and lack of PDF support still admits other formats.
    pub(crate) fn document_resources(&self) -> crate::external_picker::resumed::Resources {
        #[cfg(feature = "external-pdf-owned-input")]
        let stock = &self.stock.stock;
        #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-owned-input")))]
        let stock = &self.stock;
        crate::external_picker::resumed::Resources {
            #[cfg(feature = "external-pdf-reader")]
            pdf: stock.pdf(),
            #[cfg(feature = "external-pdf-owned-input")]
            producer: self.stock.producer.clone(),
        }
    }
    pub(crate) fn bind(env: &mut Env<'_>, activity: &JObject<'_>) -> Result<Self, String> {
        let stock = Stock::bind(env, activity).map_err(|e| format!("reader service: {e:?}"))?;
        let editor = Window::bind(env, activity).map_err(|e| format!("editor owner: {e:?}"))?;
        Ok(Self { stock, _editor: Rc::new(editor) })
    }
}
