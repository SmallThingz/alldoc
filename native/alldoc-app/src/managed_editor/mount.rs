//! JNI handles to the original app editor; the shared frame owns the retiring guard.
use super::{Window, close_owned};
use jni::{Env, JValue, jni_sig, jni_str, errors::Error,
    objects::{JClass, JClassLoader, JObject}, refs::{Global, LoaderContext}, vm::JavaVM};
use std::{cell::Cell, marker::PhantomData, rc::{Rc, Weak}};
#[path = "leave_callbacks.rs"]
mod callbacks;
#[path = "back_callbacks.rs"]
mod back_callbacks;

/// Existing application callbacks. They must capture the real route/document,
/// settings and Back owner; this layer supplies no default approval or theme.
pub(crate) struct MountCallbacks<'a, 'local> {
    pub appearance: &'a JObject<'local>,
    pub back_owner: &'a JObject<'local>,
    pub font_document: &'a JObject<'local>,
    pub font_interaction: &'a JObject<'local>,
}
pub(super) struct Class { callbacks: callbacks::Class, back: back_callbacks::Class }
impl Class {
    pub(super) fn bind(env: &mut Env<'_>, loader: &JClassLoader<'_>, window: &JClass<'_>) -> Result<Self, Error> {
        env.get_method_id(window, jni_str!("canMount"), jni_sig!("(Landroid/widget/FrameLayout;)Z"))?;
        env.get_method_id(window, jni_str!("mountQueuedBack"), jni_sig!("(Landroid/widget/FrameLayout;Lapp/smallthingz/alldoc/ui/MarkdownEditModel;Lkotlin/jvm/functions/Function0;Ljava/util/function/LongPredicate;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function3;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$Mount;"))?;
        let mount = LoaderContext::Loader(loader).load_class(env,
            jni_str!("app.smallthingz.alldoc.ui.DocumentEditWindow$Mount"), true)?;
        env.get_method_id(&mount, jni_str!("close"), jni_sig!("()V"))?;
        env.get_method_id(&mount, jni_str!("routeIfCurrent"), jni_sig!("()Lapp/smallthingz/alldoc/ui/NativeReaderEditRoute;"))?;
        env.get_method_id(&mount, jni_str!("requestLeave"), jni_sig!("(Landroid/app/NativeActivity;Landroid/widget/FrameLayout;Ljava/util/function/BooleanSupplier;Ljava/util/function/Consumer;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$Mount$LeaveTicket;"))?;
        let ticket = LoaderContext::Loader(loader).load_class(env,
            jni_str!("app.smallthingz.alldoc.ui.DocumentEditWindow$Mount$LeaveTicket"), true)?;
        env.get_method_id(&ticket, jni_str!("start"), jni_sig!("()V"))?;
        env.get_method_id(&ticket, jni_str!("close"), jni_sig!("()V"))?;
        env.get_method_id(&ticket, jni_str!("consume"), jni_sig!("()Z"))?;
        env.get_method_id(&ticket, jni_str!("getAsBoolean"), jni_sig!("()Z"))?;
        env.get_method_id(&ticket, jni_str!("reportAdmissionFailure"), jni_sig!("(I)Z"))?;
        env.get_method_id(&mount, jni_str!("consumeBack"), jni_sig!("(J)Z"))?;
        Ok(Self { callbacks: callbacks::Class::bind(env, loader)?, back: back_callbacks::Class::bind(env, loader)? })
    }
    pub(super) fn mount_prepared(&self, window: &Rc<Window>, env: &mut Env<'_>,
        slot: &JObject<'_>, prepared: &JObject<'_>, notify: impl Fn() -> bool + Send + Sync + 'static)
        -> Result<Option<MountedEditor>, Error> {
        // Do not allocate callback owners for a not-yet-STARTED/ineligible frame.
        if !env.call_method(window.object.as_obj(), jni_str!("canMount"),
            jni_sig!("(Landroid/widget/FrameLayout;)Z"), &[JValue::Object(slot)])?.z()? { return Ok(None); }
        let (inbox, publisher) = super::mailbox::Inbox::<i64>::new();
        let current = publisher.clone();
        let back = self.back.create(env, window.vm.clone(), move || current.current(),
            move |token| publisher.publish(token, &notify))?;
        let local = env.call_method(prepared, jni_str!("mount"),
            jni_sig!("(Landroid/widget/FrameLayout;Ljava/util/function/LongPredicate;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$Mount;"),
            &[JValue::Object(slot), JValue::Object(back.object())])?.l()?;
        if local.is_null() { return Ok(None); }
        Self::retain(window, env, local, inbox, back).map(Some)
    }
    pub(super) fn mount(&self, window: &Rc<Window>, env: &mut Env<'_>, slot: &JObject<'_>,
        callbacks: MountCallbacks<'_, '_>, notify: impl Fn() -> bool + Send + Sync + 'static) -> Result<Option<MountedEditor>, Error> {
        if !env.call_method(window.object.as_obj(), jni_str!("canMount"),
            jni_sig!("(Landroid/widget/FrameLayout;)Z"), &[JValue::Object(slot)])?.z()? { return Ok(None); }
        let (inbox, publisher) = super::mailbox::Inbox::<i64>::new();
        let current = publisher.clone();
        let back = self.back.create(env, window.vm.clone(), move || current.current(),
            move |token| publisher.publish(token, &notify))?;
        let model = env.call_method(window.object.as_obj(), jni_str!("retainedEditor"),
            jni_sig!("()Lapp/smallthingz/alldoc/ui/MarkdownEditModel;"), &[])?.l()?;
        let local = env.call_method(window.object.as_obj(), jni_str!("mountQueuedBack"),
            jni_sig!("(Landroid/widget/FrameLayout;Lapp/smallthingz/alldoc/ui/MarkdownEditModel;Lkotlin/jvm/functions/Function0;Ljava/util/function/LongPredicate;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function3;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$Mount;"),
            &[JValue::Object(slot), JValue::Object(&model), JValue::Object(callbacks.appearance),
              JValue::Object(back.object()), JValue::Object(callbacks.back_owner),
              JValue::Object(callbacks.font_document), JValue::Object(callbacks.font_interaction)])?.l()?;
        if local.is_null() { return Err(Error::NullPtr("mounted document editor")); }
        Self::retain(window, env, local, inbox, back).map(Some)
    }
    fn retain(window: &Rc<Window>, env: &mut Env<'_>, local: JObject<'_>,
        inbox: super::mailbox::Inbox<i64>, back: back_callbacks::Callbacks) -> Result<MountedEditor, Error> {
        let object = match env.new_global_ref(&local) {
            Ok(object) => object,
            Err(error) => { let _ = close_owned(env, &local); return Err(error); }
        };
        Ok(MountedEditor(Rc::new(Mount { window: Rc::downgrade(window),
            vm: window.vm.clone(), object, retired: Cell::new(false), inbox, back })))
    }
}
struct Mount { window: Weak<Window>, vm: JavaVM, object: Global<JObject<'static>>, retired: Cell<bool>, inbox: super::mailbox::Inbox<i64>, back: back_callbacks::Callbacks }
impl Mount {
    fn current(&self, env: &mut Env<'_>) -> Result<bool, Error> {
        if self.retired.get() || self.window.upgrade().is_none() { return Ok(false); }
        let route = env.call_method(self.object.as_obj(), jni_str!("routeIfCurrent"),
            jni_sig!("()Lapp/smallthingz/alldoc/ui/NativeReaderEditRoute;"), &[])?.l()?;
        Ok(!route.is_null() && !self.retired.get() && self.window.upgrade().is_some())
    }
}
/// Move into the shared present_managed_document retirement closure exactly once.
/// Weak handles and pending leave requests cannot extend this mount's authority.
pub(crate) struct MountedEditor(Rc<Mount>);
impl MountedEditor {
    pub(crate) fn handle(&self) -> EditorMount { EditorMount(Rc::downgrade(&self.0)) }
}
impl Drop for MountedEditor {
    fn drop(&mut self) {
        if self.0.retired.replace(true) { return; }
        self.0.inbox.retire();
        self.0.back.retire();
        let _ = self.0.vm.with_local_frame(4, |env| close_owned(env, self.0.object.as_obj()));
    }
}
pub(crate) struct EditorMount(Weak<Mount>);
impl EditorMount {
    /// The original Shell::ready calls this on its current editor route. No
    /// receipt means no navigation; the wake alone is not a settled Back result.
    pub(crate) fn take_back(&self) -> Result<bool, Error> {
        let Some(mount) = self.0.upgrade() else { return Ok(false); };
        let Some(token) = mount.inbox.take() else { return Ok(false); };
        mount.vm.with_local_frame(4, |env| {
            if !mount.current(env)? { return Ok(false); }
            env.call_method(mount.object.as_obj(), jni_str!("consumeBack"),
                jni_sig!("(J)Z"), &[JValue::Long(token)])?.z()
        })
    }

    pub(crate) fn is_current(&self) -> Result<bool, Error> {
        let Some(mount) = self.0.upgrade() else { return Ok(false); };
        mount.vm.with_local_frame(4, |env| mount.current(env))
    }
    /// Invoke only inside this attempt's request_managed_leave callback. Retain
    /// the exact request before start(); true installation is never approval.
    /// The predicate must be the original attempt proof, not attachment or STARTED.
    pub(crate) fn request_leave(&self, env: &mut Env<'_>, activity: &JObject<'_>, slot: &JObject<'_>,
        reply: &JObject<'_>, current: impl Fn() -> bool + Send + Sync + 'static) -> Result<Option<LeaveRequest>, Error> {
        let Some(mount) = self.0.upgrade() else { return Ok(None); };
        let Some(window) = mount.window.upgrade() else { return Ok(None); };
        if !mount.current(env)? { return Ok(None); }
        let Some(callbacks) = window.mount.callbacks.create(env, window.vm.clone(), reply, current)? else { return Ok(None); };
        let local = env.call_method(mount.object.as_obj(), jni_str!("requestLeave"),
            jni_sig!("(Landroid/app/NativeActivity;Landroid/widget/FrameLayout;Ljava/util/function/BooleanSupplier;Ljava/util/function/Consumer;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$Mount$LeaveTicket;"),
            &[JValue::Object(activity), JValue::Object(slot), JValue::Object(callbacks.object()), JValue::Object(callbacks.object())])?.l()?;
        if local.is_null() { return Ok(None); }
        let object = match env.new_global_ref(&local) {
            Ok(object) => object,
            Err(error) => { callbacks.retire(); let _ = close_owned(env, &local); return Err(error); }
        };
        let request = LeaveRequest { mount: Rc::downgrade(&mount), vm: window.vm.clone(), object,
            callbacks, started: false, consumed: false, _main: PhantomData };
        if !mount.current(env)? { return Ok(None); } // exact request drops/rolls back on withdrawal
        Ok(Some(request))
    }
}
/// UI-local waiter only. Drop does not cancel an already accepted model write.
/// On withdrawal the Shell must also cancel_managed_leave on its original attempt;
/// this guard cannot clear a replacement attempt or synthesize a result wake.
pub(crate) struct LeaveRequest {
    mount: Weak<Mount>, vm: JavaVM, object: Global<JObject<'static>>, callbacks: callbacks::Callbacks,
    started: bool, consumed: bool, _main: PhantomData<Rc<()>>,
}
/// Closed set of app diagnostics; no URI/provider text or new UI is transported.
#[repr(i32)]
pub(crate) enum AdmissionFailure { Busy = 0, Unavailable = 1, Unsupported = 2 }
impl LeaveRequest {
    pub(crate) fn start(&mut self) -> Result<bool, Error> {
        if self.started { return Ok(false); }
        let Some(mount) = self.mount.upgrade() else { return Ok(false); };
        self.vm.with_local_frame(4, |env| {
            if !mount.current(env)? { return Ok(false); }
            self.started = true; // spent before synchronous or asynchronous completion
            env.call_method(self.object.as_obj(), jni_str!("start"), jni_sig!("()V"), &[])?;
            Ok(true) // request started, NOT approval
        })
    }
    /// Use only in the matching attempt.finish consume-current closure. Kotlin
    /// compares the settled editor/session/admission/epoch/checkpoint before taking.
    pub(crate) fn consume(&mut self) -> Result<bool, Error> {
        if !self.started || self.consumed { return Ok(false); }
        let Some(mount) = self.mount.upgrade() else { return Ok(false); };
        self.vm.with_local_frame(4, |env| {
            if !mount.current(env)? { return Ok(false); }
            let consumed = env.call_method(self.object.as_obj(), jni_str!("consume"), jni_sig!("()Z"), &[])?.z()?;
            // Do not turn an irreversible successful consume into false on a later
            // withdrawal. Original finish/proof/ticket fences must recheck it.
            self.consumed |= consumed;
            Ok(consumed)
        })
    }
    pub(crate) fn publication_current(&self) -> Result<bool, Error> {
        if !self.consumed { return Ok(false); }
        let Some(mount) = self.mount.upgrade() else { return Ok(false); };
        self.vm.with_local_frame(4, |env| Ok(mount.current(env)? &&
            env.call_method(self.object.as_obj(), jni_str!("getAsBoolean"), jni_sig!("()Z"), &[])?.z()? && mount.current(env)?))
    }
    pub(crate) fn report_admission_failure(&self, reason: AdmissionFailure) -> Result<bool, Error> {
        if !self.consumed { return Ok(false); }
        let Some(mount) = self.mount.upgrade() else { return Ok(false); };
        self.vm.with_local_frame(4, |env| {
            if !mount.current(env)? { return Ok(false); }
            env.call_method(self.object.as_obj(), jni_str!("reportAdmissionFailure"), jni_sig!("(I)Z"),
                &[JValue::Int(reason as i32)])?.z()
        })
    }
}
impl Drop for LeaveRequest {
    fn drop(&mut self) {
        self.callbacks.retire(); // late Java answers cannot outlive this exact request
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.object.as_obj()));
    }
}
