//! One genuine Home request, original callbacks/mailbox/wake and retained app model.
use super::{Window, callbacks, mailbox, DraftAvailability, MountedEditor, close_owned};
use jni::{Env, JValue, errors::Error, jni_sig, jni_str,
    objects::{JClass, JClassLoader, JObject}, refs::{Global, LoaderContext}, vm::JavaVM};
use std::{marker::PhantomData, rc::{Rc, Weak}, sync::Arc};

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum PreparationStatus { Loading, Ready, Failed }
pub(super) struct Class;
impl Class {
    pub(super) fn bind(env: &mut Env<'_>, loader: &JClassLoader<'_>, window: &JClass<'_>) -> Result<Self, Error> {
        env.get_method_id(window, jni_str!("prepareDrafts"), jni_sig!("(Ljava/util/function/BooleanSupplier;Ljava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$PreparedDrafts;"))?;
        let prepared = LoaderContext::Loader(loader).load_class(env,
            jni_str!("app.smallthingz.alldoc.ui.DocumentEditWindow$PreparedDrafts"), true)?;
        env.get_method_id(&prepared, jni_str!("start"), jni_sig!("()V"))?;
        env.get_method_id(&prepared, jni_str!("close"), jni_sig!("()V"))?;
        env.get_method_id(&prepared, jni_str!("status"), jni_sig!("()I"))?;
        env.get_method_id(&prepared, jni_str!("mount"), jni_sig!("(Landroid/widget/FrameLayout;Ljava/util/function/LongPredicate;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$Mount;"))?;
        Ok(Self)
    }
    pub(super) fn prepare(&self, window: &Rc<Window>, env: &mut Env<'_>,
        notify: impl Fn() -> bool + Send + Sync + 'static) -> Result<Option<PreparedDrafts>, Error> {
        let notify: Arc<dyn Fn() -> bool + Send + Sync> = Arc::new(notify);
        let (inbox, publisher) = mailbox::Inbox::new();
        let current = publisher.clone(); let wake = notify.clone();
        let callbacks = window.callbacks.create(env, window.vm.clone(), move || current.current(),
            move |value| publisher.publish(value, || wake()))?;
        let local = env.call_method(window.object.as_obj(), jni_str!("prepareDrafts"),
            jni_sig!("(Ljava/util/function/BooleanSupplier;Ljava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$PreparedDrafts;"),
            &[JValue::Object(callbacks.object()), JValue::Object(callbacks.object())])?.l()?;
        if local.is_null() { return Ok(None); }
        let object = match env.new_global_ref(&local) {
            Ok(object) => object,
            Err(error) => { callbacks.retire(); let _ = close_owned(env, &local); return Err(error); }
        };
        let owner = PreparedDrafts { window: Rc::downgrade(window), vm: window.vm.clone(),
            object, callbacks, inbox, notify, _main: PhantomData };
        // Own cleanup before Kotlin launches or synchronously publishes a result.
        env.call_method(owner.object.as_obj(), jni_str!("start"), jni_sig!("()V"), &[])?;
        Ok(Some(owner))
    }
}
pub(crate) struct PreparedDrafts {
    window: Weak<Window>, vm: JavaVM, object: Global<JObject<'static>>,
    callbacks: callbacks::Callbacks, inbox: mailbox::Inbox,
    notify: Arc<dyn Fn() -> bool + Send + Sync>, _main: PhantomData<Rc<()>>,
}
impl PreparedDrafts {
    pub(crate) fn ready(&self) -> Result<Option<PreparationStatus>, Error> {
        let Some(value) = self.inbox.take() else { return Ok(None); };
        if self.window.upgrade().is_none() || value != DraftAvailability::Present { return Ok(Some(PreparationStatus::Failed)); }
        // A signal is not readiness: inspect the exact retained app preparation.
        self.vm.with_local_frame(4, |env| Ok(Some(match env.call_method(self.object.as_obj(),
            jni_str!("status"), jni_sig!("()I"), &[])?.i()? {
                0 => PreparationStatus::Loading, 1 => PreparationStatus::Ready, _ => PreparationStatus::Failed,
            })))
    }
    pub(crate) fn mount(&self, env: &mut Env<'_>, slot: &JObject<'_>) -> Result<Option<MountedEditor>, Error> {
        let Some(window) = self.window.upgrade() else { return Ok(None); };
        let notify = self.notify.clone();
        window.mount.mount_prepared(&window, env, slot, self.object.as_obj(), move || notify())
    }
}
impl Drop for PreparedDrafts {
    fn drop(&mut self) {
        self.inbox.retire(); self.callbacks.retire(); // late A cannot wake or mutate B
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.object.as_obj()));
    }
}
