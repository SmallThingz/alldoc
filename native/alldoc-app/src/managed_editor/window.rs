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
        let local = env.call_static_method(&class, jni_str!("bindInCreate"),
            jni_sig!("(Landroid/app/NativeActivity;)Lapp/smallthingz/alldoc/ui/DocumentEditWindow;"),
            &[JValue::Object(activity)])?.l()?;
        if local.is_null() { return Err(Error::NullPtr("document editor window")); }
        let object = match env.new_global_ref(&local) {
            Ok(object) => object,
            Err(error) => {
                // Promotion failed before native ownership. Retire the exact local window;
                // preserve the binding failure rather than pretending an owner was installed.
                let _ = close_window(env, &local);
                return Err(error);
            }
        };
        Ok(Self { vm, object, _main: PhantomData })
    }
}
impl Drop for Window {
    fn drop(&mut self) {
        // !Send guarantees registration teardown on its original main thread. Java close
        // withdraws only that window; the platform owns model retention/final destruction.
        let _ = self.vm.with_local_frame(4, |env| -> Result<(), Error> {
            close_window(env, self.object.as_obj())
        });
    }
}

// Destruction must not erase a pending exception from the original binder/pump.
fn close_window(env: &mut Env<'_>, object: &JObject<'_>) -> Result<(), Error> {
    let previous = env.exception_occurred();
    if previous.is_some() { env.exception_clear(); }
    let result = env.call_method(object, jni_str!("close"), jni_sig!("()V"), &[]);
    if env.exception_check() { env.exception_clear(); }
    if let Some(previous) = previous { env.throw(&previous)?; }
    result.map(|_| ())
}
