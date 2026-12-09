//! The Java result and callback belong to one database request in this window.
use super::{Editor, callbacks, close_owned, mailbox};
use crate::library::{IndexedRow, Page, PageLabel, PageQuery, Sort};
use jni::{Env, JValue, errors::Error, jni_sig, jni_str,
    objects::{JClass, JClassLoader, JObject, JString}, refs::{Global, IntoAuto, LoaderContext, Reference}, vm::JavaVM};

pub(super) fn check(env: &mut Env<'_>, loader: &JClassLoader<'_>, window: &JClass<'_>) -> Result<(), Error> {
    env.get_method_id(window, jni_str!("readLibraryPage"),
        jni_sig!("(Ljava/lang/String;Ljava/lang/String;IIILjava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/LibraryPageRead;"))?;
    let class = LoaderContext::Loader(loader).load_class(env, jni_str!("app.smallthingz.alldoc.ui.LibraryPageRead"), true)?;
    env.get_method_id(&class, jni_str!("generation"), jni_sig!("()J"))?;
    env.get_method_id(&class, jni_str!("documentId"), jni_sig!("(I)J"))?;
    env.get_method_id(&class, jni_str!("label"), jni_sig!("(I)Ljava/lang/String;"))?;
    env.get_method_id(&class, jni_str!("accessibilityName"), jni_sig!("(I)Ljava/lang/String;"))?;
    env.get_method_id(&class, jni_str!("close"), jni_sig!("()V"))?;
    env.get_method_id(window, jni_str!("selectLibraryRow"),
        jni_sig!("(Lapp/smallthingz/alldoc/ui/LibraryPageRead;JIJ)Lapp/smallthingz/alldoc/ui/IndexedLibraryInput;"))?;
    let input = LoaderContext::Loader(loader).load_class(env, jni_str!("app.smallthingz.alldoc.ui.IndexedLibraryInput"), true)?;
    env.get_method_id(&input, jni_str!("uri"), jni_sig!("()Ljava/lang/String;"))?;
    env.get_method_id(&input, jni_str!("displayName"), jni_sig!("()Ljava/lang/String;"))?;
    env.get_method_id(&input, jni_str!("openReadFd"), jni_sig!("()I"))?;
    env.get_method_id(&input, jni_str!("accepted"), jni_sig!("()V"))?;
    env.get_method_id(&input, jni_str!("close"), jni_sig!("()V"))?;
    Ok(())
}

pub(crate) struct PageRead {
    vm: JavaVM,
    binding: Global<JObject<'static>>,
    callbacks: callbacks::Callbacks,
    inbox: mailbox::Inbox<i32>,
    limit: usize,
}

impl Editor {
    pub(crate) fn library_page(&self, key: &PageQuery, notify: impl Fn() -> bool + Send + Sync + 'static)
        -> Result<Option<PageRead>, Error> {
        let Some(window) = self.0.upgrade() else { return Ok(None); };
        if !(1..=48).contains(&key.limit) || key.offset > 1_000_000 { return Ok(None); }
        let (inbox, publisher) = mailbox::Inbox::new();
        let current = publisher.clone();
        window.vm.with_local_frame(10, |env| {
            let callbacks = window.callbacks.values(env, window.vm.clone(), -1..=key.limit as i32 + 1,
                move || current.current(), move |value| publisher.publish(value, &notify))?;
            let query = env.new_string(&key.text)?;
            let sort = env.new_string(match key.sort {
                Sort::Type => "TYPE", Sort::NameAsc => "NAME_ASC", Sort::NameDesc => "NAME_DESC",
                Sort::ModifiedDesc => "MODIFIED_DESC",
            })?;
            let local = env.call_method(window.object.as_obj(), jni_str!("readLibraryPage"),
                jni_sig!("(Ljava/lang/String;Ljava/lang/String;IIILjava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/LibraryPageRead;"),
                &[JValue::Object(&query), JValue::Object(&sort), JValue::Int(i32::from(key.hidden)),
                  JValue::Int(key.offset as i32), JValue::Int(key.limit as i32), JValue::Object(callbacks.object())])?.l()?;
            if local.is_null() { return Ok(None); }
            let binding = match env.new_global_ref(&local) {
                Ok(binding) => binding,
                Err(error) => { callbacks.retire(); let _ = close_owned(env, &local); return Err(error); }
            };
            Ok(Some(PageRead { vm: window.vm.clone(), binding, callbacks, inbox, limit: key.limit }))
        })
    }
}

impl PageRead {
    pub(crate) fn take(&self) -> Option<Result<Page, ()>> {
        let count = self.inbox.take()?;
        if count < 0 { return Some(Err(())); }
        let count = count as usize;
        Some(self.vm.with_local_frame(8, |env| -> Result<_, Error> {
            let generation = env.call_method(&self.binding, jni_str!("generation"), jni_sig!("()J"), &[])?.j()?;
            let mut labels = Vec::with_capacity(count.min(self.limit));
            for index in 0..count.min(self.limit) {
                let document_id = env.call_method(&self.binding, jni_str!("documentId"), jni_sig!("(I)J"),
                    &[JValue::Int(index as i32)])?.j()?;
                let value = env.call_method(&self.binding, jni_str!("label"), jni_sig!("(I)Ljava/lang/String;"),
                    &[JValue::Int(index as i32)])?.l()?;
                let label = JString::cast_local(env, value)?.auto();
                let name = env.call_method(&self.binding, jni_str!("accessibilityName"), jni_sig!("(I)Ljava/lang/String;"),
                    &[JValue::Int(index as i32)])?.l()?;
                let name = JString::cast_local(env, name)?.auto();
                labels.push(PageLabel { document_id, caption: label.try_to_string(env)?, name: name.try_to_string(env)? });
            }
            Ok(Page { generation, labels, more: count > self.limit })
        }).map_err(|_| ()))
    }
}

impl Drop for PageRead {
    fn drop(&mut self) {
        self.inbox.retire();
        self.callbacks.retire();
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.binding.as_obj()));
    }
}


/// The captured Java object contains the application, exact catalog row and cancellation signal.
pub(crate) struct IndexedInput {
    vm: JavaVM,
    binding: Global<JObject<'static>>,
    pub(crate) uri: String,
    pub(crate) name: String,
}

impl Editor {
    pub(crate) fn select_indexed(&self, page: &PageRead, row: IndexedRow)
        -> Result<Option<IndexedInput>, Error> {
        if row.index >= page.limit { return Ok(None); }
        let Some(window) = self.0.upgrade() else { return Ok(None); };
        window.vm.with_local_frame(8, |env| {
            let object = env.call_method(window.object.as_obj(), jni_str!("selectLibraryRow"),
                jni_sig!("(Lapp/smallthingz/alldoc/ui/LibraryPageRead;JIJ)Lapp/smallthingz/alldoc/ui/IndexedLibraryInput;"),
                &[JValue::Object(&page.binding), JValue::Long(row.generation),
                    JValue::Int(row.index as i32), JValue::Long(row.document_id)])?.l()?;
            if object.is_null() { return Ok(None); }
            let uri = env.call_method(&object, jni_str!("uri"), jni_sig!("()Ljava/lang/String;"), &[])?.l()?;
            let name = env.call_method(&object, jni_str!("displayName"), jni_sig!("()Ljava/lang/String;"), &[])?.l()?;
            Ok(Some(IndexedInput { vm: window.vm.clone(), binding: env.new_global_ref(&object)?,
                uri: JString::cast_local(env, uri)?.try_to_string(env)?,
                name: JString::cast_local(env, name)?.try_to_string(env)? }))
        })
    }
}

impl IndexedInput {
    pub(crate) fn open(&self) -> Result<std::fs::File, std::io::ErrorKind> {
        use std::{io::ErrorKind, os::fd::FromRawFd};
        let fd = self.vm.with_local_frame(4, |env| env.call_method(&self.binding, jni_str!("openReadFd"),
            jni_sig!("()I"), &[])?.i()).map_err(|_| ErrorKind::Other)?;
        match fd {
            -2 => Err(ErrorKind::Interrupted),
            -3 => Err(ErrorKind::PermissionDenied),
            -4 => Err(ErrorKind::NotFound),
            value if value < 0 => Err(ErrorKind::Other),
            // SAFETY: The one-shot Java method detached this read-only descriptor from its owner.
            fd => Ok(unsafe { std::fs::File::from_raw_fd(fd) }),
        }
    }
    pub(crate) fn accepted(&self) {
        let _ = self.vm.with_local_frame(4, |env| env.call_method(&self.binding, jni_str!("accepted"), jni_sig!("()V"), &[])?.v());
    }
    pub(crate) fn cancel(&self) {
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.binding.as_obj()));
    }
}
