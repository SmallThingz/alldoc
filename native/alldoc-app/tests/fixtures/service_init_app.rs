// Structural app boundary doubles. Only launcher + install method are extracted
// production bodies; this does not exercise the actual Shell/editor/SDK worker.
mod native_ui {pub mod android {pub(crate) use crate::*;}}
mod smallthingz_native_ui {
 pub mod saf {pub(crate) use crate::stock::Picker as DocumentPicker;}
 pub mod alldoc {pub(crate) use crate::stock::Reader as AndroidReaderServices;}
}
mod stock {
 use super::*;
 pub struct Picker;
 impl Picker {pub fn bind(_: &mut Env<'_>,_: &JObject<'_>)->Result<Self,String>{Ok(Self)}}
 pub struct Reader;
 impl Reader {pub fn bind(_: &mut Env<'_>,_: &JObject<'_>)->Result<Self,String>{Ok(Self)}pub fn picker(&self)->&Picker{&Picker}pub fn pdf(&self)->Option<usize>{None}}
}
mod external_picker {
 use super::*;
 pub mod pdf_owned_input {
  use super::*;
  pub struct Services{pub stock:stock::Reader,pub producer:usize}
  impl Services {pub fn bind(e:&mut Env<'_>,a:&JObject<'_>)->Result<Self,String>{Ok(Self{stock:stock::Reader::bind(e,a)?,producer:1})}}
 }
 pub struct Flow;
 impl Flow {
  pub fn start(_: &stock::Picker,_:&ServiceWake,#[cfg(feature="external-pdf-reader")] _:Option<usize>,#[cfg(feature="external-pdf-owned-input")] _:usize,_:usize)->Self {panic!("initializer must not dispatch picker")}
  #[cfg(feature="external-pdf-zoom")] pub fn attach_zoom(&mut self,_:Rc<()>,_:ServiceWake){}
 }
}
mod managed_editor {
 use super::*;
 #[cfg(feature="external-pdf-owned-input")]type Stock=external_picker::pdf_owned_input::Services;
 #[cfg(all(feature="external-pdf-reader",not(feature="external-pdf-owned-input")))]type Stock=stock::Reader;
 #[cfg(not(feature="external-pdf-reader"))]type Stock=stock::Picker;
 pub struct Services {pub stock:Stock,owner:Rc<()>}
 impl Services {
  pub fn bind(e:&mut Env<'_>,a:&JObject<'_>)->Result<Self,String>{Ok(Self{stock:Stock::bind(e,a)?,owner:Rc::new(())})}
  pub fn document_resources(&self)->usize {record("app-project");73}
  pub fn editor(&self)->std::rc::Weak<()> {Rc::downgrade(&self.owner)}
 }
}
enum Route {Unmounted,External(external_picker::Flow)}
struct Shell {route:Route,editor:Option<(std::rc::Weak<()>,ServiceWake)>,zoom_gate:Rc<()>}
impl Default for Shell {fn default()->Self {Self{route:Route::Unmounted,editor:None,zoom_gate:Rc::new(())}}}
impl Shell {
 /*ACTUAL_INSTALL*/
 fn reduce(&mut self,_:AppEvent,_:impl FnOnce(usize)->Option<Route>)->AppChanges {
  #[cfg(feature="managed-document-editor")]assert!(self.editor.as_ref().unwrap().0.upgrade().is_some());
  record("app-opened");AppChanges::NONE
 }
 fn ready(&mut self)->AppChanges {record("app-ready");AppChanges::NONE}
 fn view(&self,_:Frame<'_,ActivityHost>)->Result<(),MountError>{Ok(())}
 fn view_android(&self,f:Frame<'_,ActivityHost>)->Result<(),MountError>{self.view(f)}
 fn document_visit(&self)->Option<&DocumentVisit>{None}
 fn receive_document(&mut self,_:ResumedDocumentEvent<usize>)->AppChanges{AppChanges::NONE}
}
// The legacy non-document entry is outside the extracted selected runner surface.
fn run_with_service<S,B,E,U,W,V,R>(s:S,c:Option<ActionId>,b:fn(&mut Env<'_>,&JObject<'_>)->Result<B,E>,u:U,w:W,v:V)->Result<(),LaunchError>
where S:'static,B:'static,E:'static,U:FnMut(&mut S,AppEvent,Option<ActivityActivation<'_,B,E>>)->R+'static,W:FnMut(&mut S)->AppChanges+'static,V:FnMut(&S,Frame<'_,ActivityHost>)->Result<(),MountError>+'static,R:Into<AppChanges> {
 run_with_resumed_document_flows(s,c,b,|_|(),false,|_|None,|_,_|AppChanges::NONE,u,w,v)
}
/*ACTUAL_START*/
#[test]fn extracted_app_launcher_composes_bound_services() {
 change(|c|*c=Control{mode:"ok",..Default::default()});assert_eq!(start(),Ok(()));read(|c|{
  assert_eq!(c.log.iter().filter(|e|**e=="bind").count(),1);
  assert_eq!(c.log.iter().filter(|e|**e=="register").count(),1);
  assert_eq!(c.log.iter().filter(|e|**e=="app-opened").count(),1);
  assert!(!c.active);
 });
}
