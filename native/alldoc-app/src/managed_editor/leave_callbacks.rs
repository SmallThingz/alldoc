//! Exact Java reply through the upstream JNI field owner; no socket or Activity registry.
use jni::{Env, EnvUnowned, JValue, NativeMethod, errors::{Error, ThrowRuntimeExAndDefault},
    jni_sig, jni_str, objects::{JClass, JClassLoader, JObject},
    refs::{Global, LoaderContext}, vm::JavaVM};
use std::{marker::PhantomData, rc::Rc, sync::Arc};
#[path = "leave_signal.rs"]
mod signal;
use signal::Signal;

pub(super) struct Class { callbacks: Global<JClass<'static>>, reply: Global<JClass<'static>> }
impl Class {
    pub(super) fn bind(env: &mut Env<'_>, loader: &JClassLoader<'_>) -> Result<Self, Error> {
        let class = LoaderContext::Loader(loader).load_class(env,
            jni_str!("app.smallthingz.alldoc.ui.DocumentLeaveCallbacks"), true)?;
        env.get_method_id(&class, jni_str!("<init>"), jni_sig!("()V"))?;
        env.get_field_id(&class, jni_str!("state"), jni_sig!("J"))?;
        env.get_method_id(&class, jni_str!("current"), jni_sig!("()Z"))?;
        env.get_method_id(&class, jni_str!("complete"), jni_sig!("(Z)V"))?;
        let reply = LoaderContext::Loader(loader).load_class(env,
            jni_str!("io.smallthingz.nativeui.DocumentActivity$DecisionReply"), true)?;
        env.get_method_id(&reply, jni_str!("complete"), jni_sig!("(Z)V"))?;
        // SAFETY: exact final class and private instance methods with checked JNI ABI.
        unsafe { env.register_native_methods(&class, &[
            NativeMethod::from_raw_parts(jni_str!("current"), jni_str!("()Z"), current as *mut std::ffi::c_void),
            NativeMethod::from_raw_parts(jni_str!("complete"), jni_str!("(Z)V"), complete as *mut std::ffi::c_void),
        ])?; }
        Ok(Self { callbacks: env.new_global_ref(&class)?, reply: env.new_global_ref(&reply)? })
    }
    pub(super) fn create(&self, env: &mut Env<'_>, vm: JavaVM, reply: &JObject<'_>,
        current: impl Fn() -> bool + Send + Sync + 'static) -> Result<Option<Callbacks>, Error> {
        if reply.is_null() || !env.is_instance_of(reply, &*self.reply)? { return Ok(None); }
        let local = env.new_object(&*self.callbacks, jni_sig!("()V"), &[])?;
        let object = env.new_global_ref(&local)?;
        let state = Arc::new(State { signal: Signal::new(current), reply: env.new_global_ref(reply)? });
        let owned = Callbacks { vm, object, state, _main: PhantomData };
        // SAFETY: private zero-initialized field exclusively owned here as Arc<State>.
        unsafe { env.set_rust_field(owned.object.as_obj(), jni_str!("state"), owned.state.clone())?; }
        Ok(Some(owned))
    }
}
struct State { signal: Signal, reply: Global<JObject<'static>> }
pub(super) struct Callbacks {
    vm: JavaVM, object: Global<JObject<'static>>, state: Arc<State>, _main: PhantomData<Rc<()>>,
}
impl Callbacks {
    pub(super) fn object(&self) -> &JObject<'_> { self.object.as_obj() }
    pub(super) fn retire(&self) { self.state.signal.retire(); }
}
impl Drop for Callbacks {
    fn drop(&mut self) {
        self.retire();
        let _ = self.vm.with_local_frame(4, |env| -> Result<(), Error> {
            let previous = env.exception_occurred();
            if previous.is_some() { env.exception_clear(); }
            // SAFETY: same original guard/type; upstream take clears the field before release.
            let result = unsafe { env.take_rust_field::<_, _, Arc<State>>(self.object.as_obj(), jni_str!("state")) };
            if env.exception_check() { env.exception_clear(); }
            if let Some(previous) = previous { env.throw(&previous)?; }
            match result { Ok(_) | Err(Error::NullPtr(_)) => Ok(()), Err(error) => Err(error) }
        });
    }
}
fn snapshot(env: &Env<'_>, this: &JObject<'_>) -> Result<Option<Arc<State>>, Error> {
    // SAFETY: registered only on the checked final class, exclusively Arc<State>.
    match unsafe { env.get_rust_field::<_, _, Arc<State>>(this, jni_str!("state")) } {
        Ok(state) => Ok(Some(state.clone())), // release upstream lock before any callback
        Err(Error::NullPtr(_)) => Ok(None), Err(error) => Err(error),
    }
}
extern "system" fn current<'a>(mut env: EnvUnowned<'a>, this: JObject<'a>) -> jni::sys::jboolean {
    env.with_env(|env| -> Result<_, Error> {
        Ok(snapshot(env, &this)?.is_some_and(|state| state.signal.current()).into())
    }).resolve::<ThrowRuntimeExAndDefault>()
}
extern "system" fn complete<'a>(mut env: EnvUnowned<'a>, this: JObject<'a>, accepted: jni::sys::jboolean) {
    env.with_env(|env| -> Result<(), Error> {
        if let Some(state) = snapshot(env, &this)? {
            state.signal.answer(accepted, |value| {
                env.call_method(state.reply.as_obj(), jni_str!("complete"), jni_sig!("(Z)V"), &[JValue::Bool(value.into())])?;
                Ok::<(), Error>(())
            })?;
        }
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>();
}
