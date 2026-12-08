//! Use the upstream JNI Rust-field owner, not an Activity cache or raw-pointer registry.
use jni::{Env, EnvUnowned, NativeMethod, errors::{Error, ThrowRuntimeExAndDefault},
    jni_sig, jni_str, objects::{JClass, JClassLoader, JObject},
    refs::{Global, LoaderContext}, vm::JavaVM};
use std::{marker::PhantomData, rc::Rc, sync::Arc};
#[path = "draft_signal.rs"]
pub(super) mod signal;
use signal::{DraftAvailability, Signals};

pub(super) struct Class(Global<JClass<'static>>);
impl Class {
    pub(super) fn bind(env: &mut Env<'_>, loader: &JClassLoader<'_>) -> Result<Self, Error> {
        let class = LoaderContext::Loader(loader).load_class(env,
            jni_str!("app.smallthingz.alldoc.ui.DocumentDraftCallbacks"), true)?;
        env.get_method_id(&class, jni_str!("<init>"), jni_sig!("()V"))?;
        env.get_field_id(&class, jni_str!("state"), jni_sig!("J"))?;
        env.get_method_id(&class, jni_str!("current"), jni_sig!("()Z"))?;
        env.get_method_id(&class, jni_str!("publish"), jni_sig!("(I)Z"))?;
        // SAFETY: exact final class, private instance methods with the checked JNI ABI.
        unsafe { env.register_native_methods(&class, &[
            NativeMethod::from_raw_parts(jni_str!("current"), jni_str!("()Z"), current as *mut std::ffi::c_void),
            NativeMethod::from_raw_parts(jni_str!("publish"), jni_str!("(I)Z"), publish as *mut std::ffi::c_void),
        ])?; }
        Ok(Self(env.new_global_ref(&class)?))
    }
    pub(super) fn create(&self, env: &mut Env<'_>, vm: JavaVM,
        current: impl Fn() -> bool + Send + Sync + 'static,
        publish: impl Fn(DraftAvailability) -> bool + Send + Sync + 'static) -> Result<Callbacks, Error> {
        self.create_with(env, vm, Signals::new(current, publish))
    }
    pub(super) fn values(&self, env: &mut Env<'_>, vm: JavaVM, values: std::ops::RangeInclusive<i32>,
        current: impl Fn() -> bool + Send + Sync + 'static,
        publish: impl Fn(i32) -> bool + Send + Sync + 'static) -> Result<Callbacks, Error> {
        self.create_with(env, vm, Signals::for_values(values, current, publish))
    }
    fn create_with(&self, env: &mut Env<'_>, vm: JavaVM, signals: Signals) -> Result<Callbacks, Error> {
        let local = env.new_object(&*self.0, jni_sig!("()V"), &[])?;
        let object = env.new_global_ref(&local)?; // no native field exists if promotion fails
        let signals = Arc::new(signals);
        let owned = Callbacks { vm, object, signals, _main: PhantomData };
        // SAFETY: checked private long, initially zero, exclusively managed as Arc<Signals>.
        // The guard already owns failure cleanup; no lock survives a callback or retirement.
        unsafe { env.set_rust_field(owned.object.as_obj(), jni_str!("state"), owned.signals.clone())?; }
        Ok(owned)
    }
}

pub(super) struct Callbacks {
    vm: JavaVM,
    object: Global<JObject<'static>>,
    signals: Arc<Signals>,
    _main: PhantomData<Rc<()>>,
}
impl Callbacks {
    pub(super) fn object(&self) -> &JObject<'_> { self.object.as_obj() }
    pub(super) fn current(&self) -> bool { self.signals.current() }
    pub(super) fn retire(&self) { self.signals.retire(); }
}
impl Drop for Callbacks {
    fn drop(&mut self) {
        self.retire();
        let _ = self.vm.with_local_frame(4, |env| -> Result<(), Error> {
            let previous = env.exception_occurred();
            if previous.is_some() { env.exception_clear(); }
            // SAFETY: same checked private field, only set by this owner as Arc<Signals>.
            // JNI's take clears the field. Stale Java references then return false.
            let result = unsafe { env.take_rust_field::<_, _, Arc<Signals>>(self.object.as_obj(), jni_str!("state")) };
            if env.exception_check() { env.exception_clear(); }
            if let Some(previous) = previous { env.throw(&previous)?; }
            match result { Ok(_) | Err(Error::NullPtr(_)) => Ok(()), Err(error) => Err(error) }
        });
    }
}

fn snapshot(env: &Env<'_>, this: &JObject<'_>) -> Result<Option<Arc<Signals>>, Error> {
    // SAFETY: only registered on the exact final class above; its private long is
    // exclusively populated by the original guard, never copied or set by Java.
    let value = unsafe { env.get_rust_field::<_, _, Arc<Signals>>(this, jni_str!("state")) };
    match value {
        Ok(value) => Ok(Some(value.clone())), // drop upstream lock before any app callback
        Err(Error::NullPtr(_)) => Ok(None),
        Err(error) => Err(error),
    }
}
extern "system" fn current<'a>(mut env: EnvUnowned<'a>, this: JObject<'a>) -> jni::sys::jboolean {
    env.with_env(|env| -> Result<_, Error> {
        Ok(snapshot(env, &this)?.is_some_and(|s| s.current()).into())
    }).resolve::<ThrowRuntimeExAndDefault>()
}
extern "system" fn publish<'a>(mut env: EnvUnowned<'a>, this: JObject<'a>, value: jni::sys::jint) -> jni::sys::jboolean {
    env.with_env(|env| -> Result<_, Error> {
        Ok(snapshot(env, &this)?.is_some_and(|s| s.publish(value)).into())
    }).resolve::<ThrowRuntimeExAndDefault>()
}
