use super::*;
use crate::diagram_glyph_layout::tests::plan;
use std::{ffi::CStr, ptr};

fn acquire(plan:&DiagramFontPlan,family:&str,text:&str,elements:usize,bytes:usize)->(*const DiagramLabel,TextMetrics) {
    let mut label=ptr::null();let mut metrics=TextMetrics::default();
    let status=unsafe {alldoc_diagram_resolve_label(plan,family.as_ptr(),family.len(),400,0,
        text.as_ptr(),text.len(),12.0,0,elements,bytes,&mut label,&mut metrics)};
    assert_eq!(status,0);assert!(!label.is_null());(label,metrics)
}

#[test]
fn native_routing_uses_paths_even_when_one_face_covers_the_rtl_label() {
    let plan=plan();let text="\u{5d0}\u{5d1}\u{5d2}";
    assert!(plan.choose_span("DejaVu Sans",400,false,text,12.0).is_ok());
    let (label,metrics)=acquire(&plan,"DejaVu Sans",text,usize::MAX,usize::MAX);
    unsafe {
        assert_eq!(alldoc_diagram_label_kind(label),2);
        assert!(alldoc_diagram_label_text(label).is_null());
        assert!(alldoc_diagram_label_glyph_count(label)>0);
        assert!(metrics.advance_width>0.0);
        alldoc_diagram_release_label(label);
    }
}

#[test]
fn serialized_path_budget_failure_keeps_outputs_and_prior_usage_unchanged() {
    let plan=plan();plan.resolve_span("Source Sans 3",400,false,"Before",12.0).unwrap();
    let before=plan.checked_usage().unwrap();let family="DejaVu Sans";let text="\u{5d0}";
    let sentinel=ptr::dangling::<DiagramLabel>();let mut out=sentinel;
    let expected=TextMetrics {advance_width:17.0,ascent:18.0,descent:19.0,line_height:20.0};
    let mut metrics=expected;
    let status=unsafe {alldoc_diagram_resolve_label(&plan,family.as_ptr(),family.len(),400,0,
        text.as_ptr(),text.len(),12.0,0,usize::MAX,0,&mut out,&mut metrics)};
    assert_eq!(status,15);assert_eq!(out,sentinel);assert_eq!(metrics,expected);
    assert_eq!(plan.checked_usage().unwrap(),before);
}

#[test]
fn owned_label_retains_paths_clusters_and_faces_after_plan_release() {
    let plan=plan();let text="\u{5d0} \u{5d1}";
    let (label,metrics)=acquire(&plan,"DejaVu Sans",text,usize::MAX,usize::MAX);
    let weak=match unsafe {&*label} {DiagramLabel::Paths {layout,..}=>Arc::downgrade(&layout.faces[0]),_=>panic!("expected paths")};
    drop(plan);
    unsafe {
        alldoc_diagram_retain_label(label);alldoc_diagram_release_label(label);
        let mut data=ptr::null();let mut length=0;
        assert_eq!(alldoc_diagram_label_logical(label,&mut data,&mut length),0);
        assert_eq!(std::slice::from_raw_parts(data,length),text.as_bytes());
        let mut total_bytes=0;let mut total_elements=0;let mut empty_paths=0;
        let mut view=DiagramGlyphView {face:ptr::null(),gid:0,byte_start:0,byte_length:0,
            x:0.0,y:0.0,scale:0.0,path_d:ptr::null(),path_bytes:0};
        for index in 0..alldoc_diagram_label_glyph_count(label) {
            assert_eq!(alldoc_diagram_label_glyph_at(label,index,&mut view),0);
            assert!(!view.face.is_null());assert!(view.gid>0);assert!(view.scale>0.0);
            assert!(text.is_char_boundary(view.byte_start));
            assert!(text.is_char_boundary(view.byte_start+view.byte_length));
            let path=CStr::from_ptr(view.path_d).to_bytes();
            assert_eq!(path.len(),view.path_bytes);assert!(path.is_ascii());
            total_bytes+=path.len()+1;
            total_elements+=path.iter().filter(|&&byte|matches!(byte,b'M'|b'L'|b'Q'|b'C'|b'Z')).count();
            if path.is_empty() {empty_paths+=1;assert_eq!(&text[view.byte_start..view.byte_start+view.byte_length]," ");}
        }
        assert_eq!(empty_paths,1);assert!(total_elements>0);
        let previous=(view.face,view.gid,view.path_d,view.path_bytes);
        assert_eq!(alldoc_diagram_label_glyph_at(label,usize::MAX,&mut view),1);
        assert_eq!((view.face,view.gid,view.path_d,view.path_bytes),previous);
        let mut elements=0;let mut bytes=0;
        assert_eq!(alldoc_diagram_label_path_usage(label,&mut elements,&mut bytes),0);
        assert_eq!((elements,bytes),(total_elements,total_bytes));
        let mut x=0.0;let mut saw_positive_space=false;
        let mut cluster=DiagramClusterView {byte_start:0,byte_length:0,level:0,x:0.0,advance:0.0,ascent:0.0,descent:0.0};
        for index in 0..alldoc_diagram_label_cluster_count(label) {
            assert_eq!(alldoc_diagram_label_cluster_at(label,index,&mut cluster),0);
            assert_eq!(cluster.x,x);x+=cluster.advance;
            assert!(cluster.ascent<=metrics.ascent&&cluster.descent<=metrics.descent);
            if &text[cluster.byte_start..cluster.byte_start+cluster.byte_length]==" " {saw_positive_space=cluster.advance>0.0;}
        }
        assert!(saw_positive_space);assert_eq!(x,metrics.advance_width);assert!(weak.upgrade().is_some());
        alldoc_diagram_release_label(label);
    }
    assert!(weak.upgrade().is_none());
}

#[test]
fn ordinary_text_borrows_the_existing_layout_without_a_path_budget() {
    let plan=plan();let (label,metrics)=acquire(&plan,"Source Sans 3","AV office",0,0);
    unsafe {
        assert_eq!(alldoc_diagram_label_kind(label),1);
        let borrowed=alldoc_diagram_label_text(label);assert!(!borrowed.is_null());
        assert_eq!((*borrowed).text,"AV office");assert_eq!((*borrowed).metrics,metrics);
        let mut elements=usize::MAX;let mut bytes=usize::MAX;
        assert_eq!(alldoc_diagram_label_path_usage(label,&mut elements,&mut bytes),0);
        assert_eq!((elements,bytes),(0,0));assert_eq!(alldoc_diagram_label_glyph_count(label),0);
        alldoc_diagram_release_label(label);
    }
}
