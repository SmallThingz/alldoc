//! Main-thread JNI window lifetime; no editor model or input is created by binding.
//! The app state owner attaches on genuine Activity creation, after framework restoration.
use jni::{Env, JValue, jni_sig, jni_str, errors::Error,
    objects::{JClassLoader, JObject}, refs::{Global, LoaderContext}, vm::JavaVM};
use std::{marker::PhantomData, rc::Rc};

pub(super) struct Window {
    vm: JavaVM,
    object: Global<JObject<'static>>,
    _main: PhantomData<Rc<()>>,
}
impl Window {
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
        Ok(Self { vm, object, _main: PhantomData })
    }

    /// UI-local original Home observation. The callback objects must retain its exact
    /// ticket/visit, publish to its existing mailbox, then signal the original result wake.
    /// They confer no service activation, editor-leave proof or provider authority.
    pub(super) fn observe_drafts(&self, env: &mut Env<'_>, current: &JObject<'_>,
        publish: &JObject<'_>) -> Result<Option<DraftWatch>, Error> {
        let local = env.call_method(self.object.as_obj(), jni_str!("observeDrafts"),
            jni_sig!("(Ljava/util/function/BooleanSupplier;Ljava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow$DraftWatch;"),
            &[JValue::Object(current), JValue::Object(publish)])?.l()?;
        if local.is_null() { return Ok(None); }
        let object = match env.new_global_ref(&local) {
            Ok(object) => object,
            Err(error) => { let _ = close_owned(env, &local); return Err(error); }
        };
        Ok(Some(DraftWatch { vm: self.vm.clone(), object, _main: PhantomData }))
    }
}

/// Drop only this subscription; neither retained model nor accepted writer is retired.
/// The native caller still checks its original Home ticket/visit when consuming results.
pub(super) struct DraftWatch {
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
