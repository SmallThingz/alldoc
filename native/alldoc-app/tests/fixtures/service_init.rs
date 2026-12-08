// Host boundary doubles for extracted production launcher code. NOT an Android
// runner, ServiceWake/socket test, editor/worker test, or platform acceptance.
#![allow(dead_code, unused_imports)]
use std::{cell::{Cell, RefCell}, marker::PhantomData, rc::{Rc, Weak}};
#[derive(Default)] struct Control {
    mode: &'static str, closed: bool, exception: bool, active: bool,
    log: Vec<&'static str>, installs: usize, opened: usize, captured: usize, observed_direction: bool, activation: Option<ActionId>,
}
thread_local! { static CONTROL: RefCell<Control> = RefCell::new(Control::default()); }
fn read<T>(f: impl FnOnce(&Control)->T)->T { CONTROL.with(|c|f(&c.borrow())) }
fn change<T>(f: impl FnOnce(&mut Control) -> T) -> T { CONTROL.with(|c|f(&mut c.borrow_mut())) }
fn record(s:&'static str) { change(|c|c.log.push(s)); }
#[derive(Debug, PartialEq)] enum LaunchError { OutsideEntry, ConfigurationUnavailable, Receiver, Java }
enum Error { JavaException }
impl From<Error> for LaunchError { fn from(_:Error)->Self { Self::Java } }
struct Env<'a>(PhantomData<&'a ()>);
impl Env<'_> { fn exception_check(&self)->bool { read(|c|c.exception) } }
struct JObject<'a>(PhantomData<&'a ()>);
struct ActivityPump<E>(PhantomData<E>);
impl<E> ActivityPump<E> { fn is_closing(&self)->bool { read(|c|c.closed) } }
struct Events { pump: Weak<ActivityPump<LaunchError>> }
mod dsl { pub(crate) use super::ActionId; }
impl<E> ActivityPump<E> {
    fn take_activation(&self, id: ActionId) -> bool {
        change(|c| c.activation.take() == Some(id))
    }
}
type ActionId=u32;
#[derive(Clone,Copy)] enum AppEvent { Opened, HostLayoutDirection, Action(ActionId) }
#[derive(Clone,Copy)] struct AppChanges;
impl AppChanges { const NONE:Self=Self; }
struct ActivityHost;
struct Frame<'a,H>(PhantomData<&'a H>);
struct MountError;
struct DocumentVisit;
#[derive(Clone)] struct ServiceWake(usize);
struct Registration;
impl Registration {
 fn active(&self)->bool { read(|c|c.active) }
 fn checkpoint(&self)->usize { 73 }
 fn disposer(&self)->Box<dyn FnOnce()> { Box::new(||change(|c|c.active=false)) }
}
impl Drop for Registration { fn drop(&mut self) { record("retire");change(|c|c.active=false); } }
type WakeRegistration = Registration;
impl Registration {
    fn new(_: &Rc<Events>) -> Result<(Self, ServiceWake), ()> {
        record("register");
        if read(|c|c.mode=="registration-failure") {return Err(())}
        change(|c|c.active=c.mode!="inactive");
        Ok((Registration, ServiceWake(73)))
    }
}
enum ServiceError<E> { Bind(E), Wake(()), Retired }
struct CopyActivation<'a>(&'a Rc<Events>);
enum ActivityActivation<'a,B,E> { Copy(CopyActivation<'a>), Service(Result<(&'a B,&'a ServiceWake), &'a ServiceError<E>>) }
struct ResumedDocumentEvent<P>(PhantomData<P>);
mod documents {
 use super::*;
 // The driver substitutes the selected production alias verbatim here.
 /*INSTALL_ALIAS*/
 pub struct Binding;
 impl Binding { pub fn new(_: &mut Env<'_>,_:Rc<Events>)->Result<Rc<Self>,LaunchError> {
  record("receiver");if read(|c|c.mode=="receiver-failure") {Err(LaunchError::Receiver)} else {Ok(Rc::new(Self))}
 } }
 pub struct Dispatch<S> {pub binding:Rc<Binding>,pub retire_service:Option<Box<dyn FnOnce()>>,pub select:Rc<dyn Fn(&S)->Option<&DocumentVisit>>,pub receive:Box<dyn FnMut(&mut S,())->AppChanges>}
 pub fn resumed_event<P>(_:(),_:Option<Rc<(P,ServiceWake,usize)>>)->ResumedDocumentEvent<P> { ResumedDocumentEvent(PhantomData) }
}
struct Initialized<S> {
    state: S,
    #[cfg(feature = "android-document-ingress")]
    documents: Option<documents::Dispatch<S>>,
}
enum LaunchMode { Service{copy_action:Option<ActionId>} }
fn run_initializing_owned<const D:bool,S,U,V,R>(
 initialize:impl FnOnce(&mut Env<'_>,&JObject<'_>,&ActivityPump<LaunchError>,&Rc<Events>)->Result<Initialized<S>,LaunchError>,
 mounted:impl FnOnce(&S,&Rc<Events>),mut update:U,mut ready:impl FnMut(&mut S)->AppChanges+'static,mut view:V,_:LaunchMode,
)->Result<(),LaunchError>
where S:'static,U:FnMut(&mut S,AppEvent)->Result<R,LaunchError>+'static,V:FnMut(&S,Frame<'_,ActivityHost>)->Result<(),MountError>+'static,R:Into<AppChanges> {
 let pump = Rc::new(ActivityPump(PhantomData));
 let events = Rc::new(Events { pump: Rc::downgrade(&pump) });
 let mut app = initialize(&mut Env(PhantomData), &JObject(PhantomData), &pump, &events)?;
 mounted(&app.state,&events);record("opened");change(|c|c.opened+=1);
 change(|c| c.observed_direction = D);
 update(&mut app.state,AppEvent::Opened)?;
 if D { update(&mut app.state, AppEvent::HostLayoutDirection)?; }
 if read(|c| c.mode == "selection") {
     update(&mut app.state, AppEvent::Action(7))?;
     change(|c| c.activation = Some(7));
     update(&mut app.state, AppEvent::Action(7))?;
     update(&mut app.state, AppEvent::Action(7))?;
 }
 ready(&mut app.state);view(&app.state,Frame(PhantomData)).map_err(|_|LaunchError::Receiver)?;Ok(())
}
/*SELECTED_RUNNERS*/
#[derive(Clone)] struct Backend(Rc<usize>); // genuine !Send UI test backend
fn bind(_: &mut Env<'_>,_:&JObject<'_>)->Result<Backend,()> {
 if read(|c|c.mode=="bind-failure") {Err(())} else {Ok(Backend(Rc::new(73)))}
}
fn project(b:&Backend)->usize {
 record("project");change(|c|match c.mode {
  "project-pause"=>c.closed=true,"project-exception"=>c.exception=true,
  "project-retire"|"skipped-drop-close"|"skipped-drop-exception"=>c.active=false,_=>()
 });*b.0
}
struct Capture(Rc<()>);
impl Drop for Capture {fn drop(&mut self) { change(|c| {
 c.captured+=1;c.log.push("drop-capture");
 if c.mode=="skipped-drop-close" {c.closed=true}
 if c.mode=="skipped-drop-exception" {c.exception=true}
});}}
fn update(_: &mut (),_:AppEvent,a:Option<ActivityActivation<'_,Backend,()>>)->AppChanges {assert!(a.is_none());AppChanges::NONE}
fn ready(_: &mut ())->AppChanges {record("ready");AppChanges::NONE}
fn view(_: &(),_:Frame<'_,ActivityHost>)->Result<(),MountError> {Ok(())}
#[cfg(feature = "android-document-ingress")]
fn exercise(mode:&'static str,lane:u8)->Result<(),LaunchError> {
 change(|c|*c=Control{mode,..Default::default()});let capture=Capture(Rc::new(()));
 let install=move |_:&mut (),b:&Backend,w:&ServiceWake| {
  assert_eq!(*b.0,w.0);assert!(read(|c|c.active&&c.opened==0));record("install");change(|c|{c.installs+=1;match c.mode {"install-close"=>c.closed=true,"install-exception"=>c.exception=true,_=>()}});
  drop(capture);
 };
 let select:fn(&())->Option<&DocumentVisit>=|_|None;let receive=|_:&mut (),_:ResumedDocumentEvent<usize>|AppChanges::NONE;
 match lane {
  0=>run_with_resumed_document_flows_and_service_init((),None,bind,project,false,install,select,receive,update,ready,view),
  1=>run_with_resumed_document_flows_and_result_wake((),None,bind,project,false,move |s,w|install(s,&Backend(Rc::new(w.0)),w),select,receive,update,ready,view),
  _=>{drop(install);run_with_resumed_document_flows((),None,bind,project,false,select,receive,update,ready,view)}
 }
}
#[cfg(feature = "android-document-ingress")]
#[test] fn selected_initializer_guards_and_drop_order() {
 for lane in [0,1] {for (mode,opened,installed,error) in [
  ("ok",1,1,None),("bind-failure",1,0,None),("registration-failure",1,0,None),("inactive",1,0,None),
  ("project-retire",1,0,None),("project-pause",0,0,Some(LaunchError::OutsideEntry)),
  ("project-exception",0,0,Some(LaunchError::Java)),("install-close",0,1,Some(LaunchError::OutsideEntry)),
  ("install-exception",0,1,Some(LaunchError::Java)),("skipped-drop-close",0,0,Some(LaunchError::OutsideEntry)),
  ("skipped-drop-exception",0,0,Some(LaunchError::Java)),("receiver-failure",0,1,Some(LaunchError::Receiver)),
 ] {
  assert_eq!(exercise(mode,lane).err(),error,"{mode}, lane{lane}");read(|c| {
   assert_eq!((c.opened,c.installs,c.captured),(opened,installed,1),"{mode}, lane{lane}: {:?}",c.log);
   assert!(!c.active,"registration leaked: {mode}");
   if installed==1 {assert!(c.log.iter().position(|s|*s=="project")<c.log.iter().position(|s|*s=="install"));}
   if opened==1 {assert!(c.log.iter().position(|s|*s=="drop-capture")<c.log.iter().position(|s|*s=="opened"));}
  });
 }}
}
#[cfg(feature = "android-document-ingress")]
#[test] fn no_initializer_keeps_original_path() {assert_eq!(exercise("ok",2),Ok(()));read(|c|assert_eq!((c.opened,c.installs),(1,0)));}
/*TYPE_NEGATIVE*/
#[cfg(type_escape)] fn invalid_escape() {
 let storage=Rc::new(RefCell::new(None));
 let _=run_with_resumed_document_flows_and_service_init((),None,bind,project,false,move |_,b,_|*storage.borrow_mut()=Some(b),|_|None,|_,_:ResumedDocumentEvent<usize>|AppChanges::NONE,update,ready,view);
}
#[cfg(type_send)] fn invalid_send() {fn send<T:Send>(){} send::<Backend>();}
#[cfg(type_projection)] fn invalid_worker_projection() {
 let _=run_with_resumed_document_flows_and_service_init((),None,bind,|b|b.0.clone(),false,|_,_,_|{},|_|None,|_,_:ResumedDocumentEvent<Rc<usize>>|AppChanges::NONE,update,ready,view);
}
