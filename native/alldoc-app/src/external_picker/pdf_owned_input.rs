//! App custody/producer adapter on the existing worker. No renderer or URI reopening.
use super::{Stop, pdf_call_scope::CallScope};
use smallthingz_native_ui::alldoc::{AndroidReaderServices, pdf::{Cancellation, Error, PdfOwnedInputLease, PdfPaperInk}};
use jni::{Env, JValue, NativeMethod, jni_str, jni_sig, errors::Error as JniError,
    objects::{JClass, JClassLoader, JObject, Reference}, refs::{Global, LoaderContext}, vm::JavaVM};
use std::{fs::File, marker::PhantomData, os::fd::{AsRawFd, FromRawFd}, rc::Rc, sync::Arc};

pub(crate) struct Services {
    pub(crate) stock: AndroidReaderServices,
    pub(crate) producer: Option<Arc<Producer>>,
}
impl Services {
    pub(crate) fn bind(env: &mut Env<'_>, activity: &JObject<'_>) -> Result<Self, smallthingz_native_ui::saf::Error> {
        let stock = AndroidReaderServices::bind(env, activity)?;
        // Missing app producer leaves the original authored PDF/SAF route intact.
        let producer = Producer::bind(env, activity).ok().map(Arc::new);
        Ok(Self { stock, producer })
    }
}

pub(crate) struct Producer {
    vm: Arc<JavaVM>,
    class: Global<JClass<'static>>,
    context: Global<JObject<'static>>,
}
impl Producer {
    fn bind(env: &mut Env<'_>, activity: &JObject<'_>) -> Result<Self, Error> {
        step(env, Error::Unavailable, |env| {
            let loader = env.call_method(activity, jni_str!("getClassLoader"), jni_sig!("()Ljava/lang/ClassLoader;"), &[])?.l()?;
            let loader = env.cast_local::<JClassLoader>(loader)?;
            let class = LoaderContext::Loader(&loader).load_class(env,
                jni_str!("app.smallthingz.alldoc.engine.ManagedPdfInput"), true)?;
            let callbacks = LoaderContext::Loader(&loader).load_class(env,
                jni_str!("app.smallthingz.alldoc.engine.ManagedPdfInputKt"), true)?;
            // Reject mismatched managed code before enabling any worker input.
            // In particular, an opener without its cleanup methods must never
            // acquire custody and fail only when it tries to retire that input.
            // Resolve against the same class object retained below; do not run
            // the worker-only factory on the Activity thread.
            env.get_static_method_id(&class, jni_str!("newEmpty"),
                jni_sig!("(Landroid/content/Context;)Lapp/smallthingz/alldoc/engine/ManagedPdfInput;"))?;
            env.get_method_id(&class, jni_str!("appearance"), jni_sig!("(J)[I"))?;
            env.get_method_id(&class, jni_str!("admit"), jni_sig!("(IJ)V"))?;
            env.get_method_id(&class, jni_str!("openOriginal"), jni_sig!("(J)I"))?;
            env.get_method_id(&class, jni_str!("preparePage"), jni_sig!("(IIIIIJ)I"))?;
            env.get_method_id(&class, jni_str!("finishCall"), jni_sig!("()V"))?;
            env.get_method_id(&class, jni_str!("close"), jni_sig!("()V"))?;
            // SAFETY: the same loader's private static native (J)Z declaration
            // matches this raw JNI ABI callback exactly; registration can fail closed.
            unsafe {
                env.register_native_methods(&callbacks, &[NativeMethod::from_raw_parts(
                    jni_str!("pdfCallCurrent"), jni_str!("(J)Z"), pdf_call_current as *mut std::ffi::c_void,
                )])?;
            }
            let context = env.call_method(activity, jni_str!("getApplicationContext"), jni_sig!("()Landroid/content/Context;"), &[])?.l()?;
            if context.is_null() { return Err(JniError::NullPtr("application context")); }
            Ok(Self { vm: Arc::new(env.get_java_vm()?), class: env.new_global_ref(&class)?, context: env.new_global_ref(&context)? })
        })
    }

    pub(super) fn lease(&self, file: File, stop: Arc<Stop>) -> Result<Lease, Error> {
        if stop.is_cancelled() { return Err(Error::Cancelled); }
        let object = worker(&self.vm, |env| step(env, Error::OpenFailed, |env| {
            let local = env.call_static_method(&*self.class, jni_str!("newEmpty"),
                jni_sig!("(Landroid/content/Context;)Lapp/smallthingz/alldoc/engine/ManagedPdfInput;"),
                &[JValue::Object(self.context.as_obj())])?.l()?;
            if local.is_null() { return Err(JniError::NullPtr("empty PDF input holder")); }
            // No FD or snapshot exists before promotion succeeds.
            env.new_global_ref(&local)
        }))?;
        Ok(Lease { vm: self.vm.clone(), object, input: Some(file), stop, _worker: PhantomData })
    }
}

pub(super) struct Lease {
    vm: Arc<JavaVM>,
    object: Global<JObject<'static>>,
    input: Option<File>,
    stop: Arc<Stop>,
    _worker: PhantomData<Rc<()>>,
}
impl Lease {
    pub(super) fn appearance(&self, cancel: &Cancellation) -> Result<Option<crate::appearance::DocumentAppearance>, Error> {
        self.call(cancel, |env, nonce| {
            let value = step(env, Error::Unavailable, |env| {
                let value = env.call_method(self.object.as_obj(), jni_str!("appearance"),
                    jni_sig!("(J)[I"), &[JValue::Long(nonce)])?.l()?;
                let value = env.cast_local::<jni::objects::JIntArray>(value)?;
                if value.len(env)? != 6 { return Ok(None); }
                let mut snapshot = [0; 6];
                value.get_region(env, 0, &mut snapshot)?;
                Ok(crate::appearance::DocumentAppearance::from_managed_reader_snapshot(&snapshot))
            })?;
            Ok(value)
        })
    }

    fn call<T>(&self, cancel: &Cancellation, call: impl FnOnce(&mut Env<'_>, i64) -> Result<T, Error>) -> Result<T, Error> {
        if cancel.is_cancelled() || self.stop.is_cancelled() { return Err(Error::Cancelled); }
        let stop = self.stop.clone();
        let scope = CallScope::enter(move || !stop.is_cancelled()).ok_or_else(||
            if self.stop.is_cancelled() { Error::Cancelled } else { Error::Unavailable })?;
        let result = worker(&self.vm, |env| {
            let result = call(env, scope.nonce());
            // Every outcome ends its borrowed-FD handoff. Cleanup failure is
            // terminal, not a recoverable page candidate failure.
            step(env, Error::CloseFailed, |env| env.call_method(self.object.as_obj(),
                jni_str!("finishCall"), jni_sig!("()V"), &[]).map(|_| ()))?;
            result
        });
        if matches!(result, Err(Error::CloseFailed)) { return result; }
        if cancel.is_cancelled() || self.stop.is_cancelled() { return Err(Error::Cancelled); }
        result
    }

    fn take_fd(&self, raw: i32) -> Result<File, Error> {
        if raw < 0 { return Err(Error::OpenFailed); }
        // Borrowed from the holder, which retains it across every failed handoff.
        // SAFETY: fcntl duplicates a live borrowed descriptor; it never takes ownership of raw.
        let duplicate = unsafe { libc::fcntl(raw, libc::F_DUPFD_CLOEXEC, 0) };
        if duplicate < 0 { return Err(Error::OpenFailed); }
        // SAFETY: this is the new descriptor returned by F_DUPFD_CLOEXEC, owned here once.
        let file = unsafe { File::from_raw_fd(duplicate) };
        Ok(file)
    }
}
impl PdfOwnedInputLease for Lease {
    fn open_original(&mut self, cancel: &Cancellation) -> Result<File, Error> {
        let file = self.input.take().ok_or(Error::Unavailable)?;
        self.call(cancel, |env, nonce| {
            step(env, Error::OpenFailed, |env| env.call_method(self.object.as_obj(), jni_str!("admit"),
                jni_sig!("(IJ)V"), &[JValue::Int(file.as_raw_fd()), JValue::Long(nonce)]).map(|_| ()))?;
            let raw = step(env, Error::OpenFailed, |env| env.call_method(self.object.as_obj(),
                jni_str!("openOriginal"), jni_sig!("(J)I"), &[JValue::Long(nonce)])?.i())?;
            self.take_fd(raw)
        })
    }
    fn prepare_page(&mut self, original: &File, page: u32, appearance: PdfPaperInk, cancel: &Cancellation) -> Result<Option<File>, Error> {
        let page = i32::try_from(page).map_err(|_| Error::PageOutOfRange)?;
        let rgb = |v: [u8; 3]| (i32::from(v[0]) << 16) | (i32::from(v[1]) << 8) | i32::from(v[2]);
        self.call(cancel, |env, nonce| {
            let raw = step(env, Error::RenderFailed, |env| env.call_method(self.object.as_obj(),
                jni_str!("preparePage"), jni_sig!("(IIIIIJ)I"), &[JValue::Int(original.as_raw_fd()),
                JValue::Int(page), JValue::Int(rgb(appearance.paper())), JValue::Int(rgb(appearance.ink())),
                JValue::Int(i32::from(appearance.roughness())), JValue::Long(nonce)])?.i())?;
            if raw == -1 { Ok(None) } else { self.take_fd(raw).map(Some) }
        })
    }
    fn close(&mut self) -> Result<(), Error> {
        self.input = None;
        // Cleanup must run even after this job's cancellation. Failed close retains the holder.
        worker(&self.vm, |env| step(env, Error::CloseFailed, |env| env.call_method(self.object.as_obj(),
            jni_str!("close"), jni_sig!("()V"), &[]).map(|_| ())))
    }
}

fn worker<T>(vm: &JavaVM, work: impl FnOnce(&mut Env<'_>) -> Result<T, Error>) -> Result<T, Error> {
    vm.attach_current_thread(|env| {
        if env.exception_check() { return Ok(Err(Error::Unavailable)); }
        env.with_local_frame(16, |env| Ok::<_, JniError>(work(env)))
    }).map_err(|_| Error::Unavailable)?
}
fn step<'a, T>(env: &mut Env<'a>, failure: Error, call: impl FnOnce(&mut Env<'a>) -> Result<T, JniError>) -> Result<T, Error> {
    if env.exception_check() { return Err(Error::Unavailable); }
    let result = call(env);
    if env.exception_check() { env.exception_clear(); Err(failure) } else { result.map_err(|_| failure) }
}

// The private Kotlin callback borrows only a currently installed, same-thread nonce.
extern "system" fn pdf_call_current(
    _env: *mut jni::sys::JNIEnv, _class: jni::sys::jclass, nonce: jni::sys::jlong,
) -> jni::sys::jboolean {
    std::panic::catch_unwind(|| super::pdf_call_scope::current(nonce)).unwrap_or(false).into()
}
