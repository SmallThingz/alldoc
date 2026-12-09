//! Main-thread JNI window lifetime; no editor model or input is created by binding.
//! The app state owner attaches on genuine Activity creation, after framework restoration.
use jni::{Env, JValue, jni_sig, jni_str, errors::Error,
    objects::{JClassLoader, JObject}, refs::{Global, LoaderContext}, vm::JavaVM};
use std::{marker::PhantomData, rc::{Rc, Weak}};
#[path = "draft_callbacks.rs"]
mod callbacks;
pub(crate) use callbacks::signal::DraftAvailability;
#[path = "draft_mailbox.rs"]
mod mailbox;
#[path = "mount.rs"]
mod mount;
#[path = "library_search.rs"]
mod library_search;
pub(crate) use library_search::{LibrarySearch, SearchChange};
#[path = "library_filters.rs"]
mod library_filters;
#[path = "library_page.rs"]
mod library_page;
pub(crate) use library_page::{IndexedInput, PageRead};
pub(crate) use library_filters::LibraryFilters;
#[path = "drafts.rs"]
mod drafts;
pub(crate) use drafts::{PreparedDrafts, PreparationStatus};
pub(crate) use mount::{MountedEditor, EditorMount, LeaveRequest, MountCallbacks, AdmissionFailure};

pub(super) struct Window {
    callbacks: callbacks::Class,
    mount: mount::Class,
    drafts: drafts::Class,
    vm: JavaVM,
    object: Global<JObject<'static>>,
    _main: PhantomData<Rc<()>>,
}
/// Weak UI-local access to this registration's existing Window; never rebind it.
pub(crate) struct Editor(Weak<Window>);
impl Editor {
    pub(crate) fn home_tab_height(&self, width: i32, tab: crate::library::Tab, rtl: bool) -> Option<i32> {
        use crate::library::Tab;
        let window = self.0.upgrade()?;
        let selected = match tab { Tab::Recents => 0, Tab::Library => 1, Tab::Folders => 2 };
        window.vm.with_local_frame(4, |env| {
            env.call_method(window.object.as_obj(), jni_str!("homeTabHeight"), jni_sig!("(IIZ)I"),
                &[JValue::Int(width), JValue::Int(selected), JValue::Bool(rtl.into())])?.i()
        }).ok().filter(|&height| height > 0)
    }

    /// Genuine Home action only. Binding does not start this one-shot preparation.
    pub(crate) fn prepare_drafts(&self, notify: impl Fn() -> bool + Send + Sync + 'static)
        -> Result<Option<PreparedDrafts>, Error> {
        let Some(window) = self.0.upgrade() else { return Ok(None); };
        window.vm.with_local_frame(8, |env| window.drafts.prepare(&window, env, notify))
    }

    /// Called only from the existing shared managed-frame callback on this UI thread.
    /// A not-yet-STARTED owner returns None; no binding or automatic polling occurs.
    pub(crate) fn mount(&self, env: &mut Env<'_>, slot: &JObject<'_>, callbacks: MountCallbacks<'_, '_>,
        notify: impl Fn() -> bool + Send + Sync + 'static)
        -> Result<Option<MountedEditor>, Error> {
        let Some(window) = self.0.upgrade() else { return Ok(None); };
        window.mount.mount(&window, env, slot, callbacks, notify)
    }

    /// One original Home visit. Shell supplies only its registration's result wake.
    /// The actual Kotlin watch supplies hydrated model values, never a fabricated sample.
    pub(crate) fn observe_home(&self, notify: impl Fn() -> bool + Send + Sync + 'static)
        -> Result<Option<HomeWatch>, Error> {
        let (inbox, publisher) = mailbox::Inbox::new();
        let current = publisher.clone();
        let watch = self.observe_drafts(move || current.current(),
            move |value| publisher.publish(value, &notify))?;
        Ok(watch.map(|watch| HomeWatch { inbox, watch }))
    }
    pub(crate) fn observe_drafts(&self,
        current: impl Fn() -> bool + Send + Sync + 'static,
        publish: impl Fn(DraftAvailability) -> bool + Send + Sync + 'static) -> Result<Option<DraftWatch>, Error> {
        let Some(window) = self.0.upgrade() else { return Ok(None) };
        window.vm.with_local_frame(8, |env| window.observe_drafts(env, current, publish))
    }
}
impl Window {
    pub(super) fn editor(this: &Rc<Self>) -> Editor { Editor(Rc::downgrade(this)) }
    pub(super) fn bind(env: &mut Env<'_>, activity: &JObject<'_>) -> Result<Self, Error> {
        let vm = env.get_java_vm()?;
        let loader = env.call_method(activity, jni_str!("getClassLoader"),
            jni_sig!("()Ljava/lang/ClassLoader;"), &[])?.l()?;
        let loader = env.cast_local::<JClassLoader>(loader)?;
        let class = LoaderContext::Loader(&loader).load_class(env,
            jni_str!("app.smallthingz.alldoc.ui.DocumentEditWindow"), true)?;
        // Validate cleanup and the real-model accessor before creating a registered owner.
        env.get_method_id(&class, jni_str!("close"), jni_sig!("()V"))?;
        env.get_method_id(&class, jni_str!("retainedEditor"),
            jni_sig!("()Lapp/smallthingz/alldoc/ui/MarkdownEditModel;"))?;
        env.get_method_id(&class, jni_str!("isReady"), jni_sig!("()Z"))?;
        env.get_method_id(&class, jni_str!("initializationFailure"), jni_sig!("()Ljava/lang/String;"))?;
        env.get_method_id(&class, jni_str!("observeDrafts"),
            jni_sig!("(Ljava/util/function/BooleanSupplier;Ljava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$DraftWatch;"))?;
        let watch = LoaderContext::Loader(&loader).load_class(env,
            jni_str!("app.smallthingz.alldoc.ui.DocumentEditWindow$DraftWatch"), true)?;
        env.get_method_id(&watch, jni_str!("close"), jni_sig!("()V"))?;
        env.get_method_id(&watch, jni_str!("isOpen"), jni_sig!("()Z"))?;
        env.get_method_id(&class, jni_str!("homeTabHeight"), jni_sig!("(IIZ)I"))?;
        library_filters::check(env, &loader, &class)?;
        library_search::check(env, &loader, &class)?;
        library_page::check(env, &loader, &class)?;
        let callbacks = callbacks::Class::bind(env, &loader)?;
        let mount = mount::Class::bind(env, &loader, &class)?;
        let drafts = drafts::Class::bind(env, &loader, &class)?;
        let local = env.call_static_method(&class, jni_str!("bindInCreate"),
            jni_sig!("(Landroid/app/NativeActivity;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow;"),
            &[JValue::Object(activity)])?.l()?;
        if local.is_null() { return Err(Error::NullPtr("document editor window")); }
        let object = match env.new_global_ref(&local) {
            Ok(object) => object,
            Err(error) => {
                // Promotion failed before native ownership. Retire the exact local window;
                // preserve the binding failure rather than pretending an owner was installed.
                let _ = close_owned(env, &local);
                return Err(error);
            }
        };
        Ok(Self { callbacks, mount, drafts, vm, object, _main: PhantomData })
    }

    /// UI-local original Home observation. The callbacks retain only the original
    /// ticket/weak mailbox/wake, not the UI owner. Publish before signaling; remove
    /// only that exact entry on failure and return false. No picker or leave authority.
    pub(super) fn observe_drafts(&self, env: &mut Env<'_>,
        current: impl Fn() -> bool + Send + Sync + 'static,
        publish: impl Fn(DraftAvailability) -> bool + Send + Sync + 'static) -> Result<Option<DraftWatch>, Error> {
        let callbacks = self.callbacks.create(env, self.vm.clone(), current, publish)?;
        let object = callbacks.object();
        let local = env.call_method(self.object.as_obj(), jni_str!("observeDrafts"),
            jni_sig!("(Ljava/util/function/BooleanSupplier;Ljava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$DraftWatch;"),
            &[JValue::Object(object), JValue::Object(object)])?.l()?;
        if local.is_null() { return Ok(None); }
        let object = match env.new_global_ref(&local) {
            Ok(object) => object,
            Err(error) => { callbacks.retire(); let _ = close_owned(env, &local); return Err(error); }
        };
        Ok(Some(DraftWatch { callbacks, vm: self.vm.clone(), object, _main: PhantomData }))
    }
}

/// Current Home result owner. Dropping it revokes publication before JNI teardown;
/// neither the observer nor a wake can retain a departed Home or the Activity.
pub(crate) struct HomeWatch { inbox: mailbox::Inbox, watch: DraftWatch }
impl HomeWatch {
    pub(crate) fn is_open(&self) -> Result<bool, Error> {
        self.watch.vm.with_local_frame(4, |env| self.watch.is_open(env))
    }
    pub(crate) fn take(&self) -> Result<Option<DraftAvailability>, Error> {
        // A failed collector must not revive an old Resume action just because
        // its previous sample was queued before retirement. Inspect only on a
        // genuine Shell update/result wake; this never schedules polling.
        if !self.is_open()? { return Ok(Some(DraftAvailability::Unavailable)); }
        Ok(self.inbox.take())
    }
}
impl Drop for HomeWatch {
    fn drop(&mut self) { self.inbox.retire(); self.watch.callbacks.retire(); }
}

/// Drop only this subscription; neither retained model nor accepted writer is retired.
/// The native caller still checks its original Home ticket/visit when consuming results.
pub(crate) struct DraftWatch {
    callbacks: callbacks::Callbacks,
    vm: JavaVM,
    object: Global<JObject<'static>>,
    _main: PhantomData<Rc<()>>,
}
impl DraftWatch {
    pub(super) fn is_open(&self, env: &mut Env<'_>) -> Result<bool, Error> {
        env.call_method(self.object.as_obj(), jni_str!("isOpen"), jni_sig!("()Z"), &[])?.z()
    }
}
impl Drop for DraftWatch {
    fn drop(&mut self) {
        self.callbacks.retire(); // invalidate before cancellation can reenter
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.object.as_obj()));
    }
}
impl Drop for Window {
    fn drop(&mut self) {
        // !Send guarantees registration teardown on its original main thread. Java close
        // withdraws only that window; the platform owns model retention/final destruction.
        let _ = self.vm.with_local_frame(4, |env| -> Result<(), Error> {
            close_owned(env, self.object.as_obj())
        });
    }
}

// Destruction must not erase a pending exception from the original binder/pump.
fn close_owned(env: &mut Env<'_>, object: &JObject<'_>) -> Result<(), Error> {
    let previous = env.exception_occurred();
    if previous.is_some() { env.exception_clear(); }
    let result = env.call_method(object, jni_str!("close"), jni_sig!("()V"), &[]);
    if env.exception_check() { env.exception_clear(); }
    if let Some(previous) = previous { env.throw(&previous)?; }
    result.map(|_| ())
}
