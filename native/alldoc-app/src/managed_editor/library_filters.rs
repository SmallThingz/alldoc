//! One result mailbox for the receiving Activity's catalog preferences.
use super::{Editor, callbacks, close_owned, mailbox};
use jni::{Env, JValue, errors::Error, jni_sig, jni_str, objects::{JClass, JClassLoader, JObject},
    refs::{Global, LoaderContext}, vm::JavaVM};

pub(super) fn check(env: &mut Env<'_>, loader: &JClassLoader<'_>, window: &JClass<'_>) -> Result<(), Error> {
    env.get_method_id(window, jni_str!("observeLibraryFilters"),
        jni_sig!("(Ljava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/LibraryFilterBinding;"))?;
    let class = LoaderContext::Loader(loader).load_class(env, jni_str!("app.smallthingz.alldoc.ui.LibraryFilterBinding"), true)?;
    env.get_method_id(&class, jni_str!("store"), jni_sig!("(I)Z"))?;
    env.get_method_id(&class, jni_str!("close"), jni_sig!("()V"))?;
    Ok(())
}

pub(crate) struct LibraryFilters {
    callbacks: callbacks::Callbacks,
    inbox: mailbox::Inbox<Option<u8>>,
    vm: JavaVM,
    binding: Global<JObject<'static>>,
}

impl Editor {
    pub(crate) fn library_filters(&self, notify: impl Fn() -> bool + Send + Sync + 'static) -> Result<Option<LibraryFilters>, Error> {
        let Some(window) = self.0.upgrade() else { return Ok(None); };
        let (inbox, publisher) = mailbox::Inbox::new();
        let current = publisher.clone();
        window.vm.with_local_frame(8, |env| {
            let callbacks = window.callbacks.values(env, window.vm.clone(), -1..=15, move || current.current(),
                move |value| publisher.publish(u8::try_from(value).ok(), &notify))?;
            let local = env.call_method(window.object.as_obj(), jni_str!("observeLibraryFilters"),
                jni_sig!("(Ljava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/LibraryFilterBinding;"),
                &[JValue::Object(callbacks.object())])?.l()?;
            if local.is_null() { return Ok(None); }
            let binding = match env.new_global_ref(&local) {
                Ok(binding) => binding,
                Err(error) => { callbacks.retire(); let _ = close_owned(env, &local); return Err(error); }
            };
            Ok(Some(LibraryFilters { callbacks, inbox, vm: window.vm.clone(), binding }))
        })
    }
}

impl LibraryFilters {
    // Outer None means no result. Inner None is a real load failure.
    pub(crate) fn take(&self) -> Option<Option<u8>> { self.inbox.take() }

    pub(crate) fn store(&self, mask: u8) -> Result<bool, Error> {
        let accepted = self.vm.with_local_frame(4, |env| env.call_method(self.binding.as_obj(), jni_str!("store"),
            jni_sig!("(I)Z"), &[JValue::Int(i32::from(mask))])?.z())?;
        // Kotlin submits to the state worker. Its result can only return on a later main dispatch.
        if accepted { self.inbox.take(); }
        Ok(accepted)
    }
}

impl Drop for LibraryFilters {
    fn drop(&mut self) {
        self.inbox.retire();
        self.callbacks.retire();
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.binding.as_obj()));
    }
}
