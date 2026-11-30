use super::*;
use lopdf::ObjectId;
use std::collections::HashSet;

#[derive(Default, Clone, Copy)]
struct Inherited<'a> {
    media: Option<&'a Object>,
    crop: Option<&'a Object>,
    resources: Option<&'a Object>,
    rotate: Option<&'a Object>,
}

pub(super) struct PageInputs<'a> {
    pub media: &'a Vec<Object>,
    pub resources: &'a Dictionary,
    pub contents: &'a Object,
}

// Resolve only the chosen page's ancestry. Walk Kids in order instead of using
// unvalidated subtree counts to skip past pages.
pub(super) fn select(src: &Document, index: usize) -> Option<PageInputs<'_>> {
    if index >= 2000 { return None }
    let catalog = src.get_dictionary(src.trailer.get(b"Root").ok()?.as_reference().ok()?).ok()?;
    if !named(catalog, b"Type", b"Catalog") || !only(catalog, &[b"Type", b"Pages", b"Version",
        b"Metadata", b"Outlines", b"PageLabels", b"PageMode", b"PageLayout", b"ViewerPreferences",
        b"Lang", b"StructTreeRoot", b"MarkInfo", b"Names", b"Dests"]) { return None }
    let root = catalog.get(b"Pages").ok()?.as_reference().ok()?;
    let mut stack = vec![(root, None::<ObjectId>, Inherited::default(), 0usize)];
    let mut visited = HashSet::new();
    let mut ordinal = 0;
    while let Some((id, parent, mut inherited, depth)) = stack.pop() {
        if depth > 24 || visited.len() >= 4096 || !visited.insert(id) { return None }
        let dict = src.get_dictionary(id).ok()?;
        if let Some(parent) = parent {
            if dict.get(b"Parent").ok()?.as_reference().ok()? != parent { return None }
        }
        inherited.media = dict.get(b"MediaBox").ok().or(inherited.media);
        inherited.crop = dict.get(b"CropBox").ok().or(inherited.crop);
        inherited.resources = dict.get(b"Resources").ok().or(inherited.resources);
        inherited.rotate = dict.get(b"Rotate").ok().or(inherited.rotate);
        if named(dict,b"Type",b"Pages") {
            if !only(dict,&[b"Type",b"Kids",b"Count",b"Parent",b"Rotate",b"Resources",b"MediaBox",b"CropBox"]) {return None}
            let kids = dict.get(b"Kids").ok()?.as_array().ok()?;
            if kids.len() + stack.len() > 4096 {return None}
            for kid in kids.iter().rev() {stack.push((kid.as_reference().ok()?,Some(id),inherited,depth+1));}
        } else if named(dict,b"Type",b"Page") {
            if ordinal != index {ordinal+=1;continue}
            if !only(dict,&[b"Type",b"Parent",b"Resources",b"MediaBox",b"CropBox",b"Contents",b"Rotate",
                b"StructParents",b"Tabs",b"Metadata",b"Annots",b"Trans"]) {return None}
            if let Ok(t)=dict.get(b"Trans") {
                if !src.dereference(t).ok()?.1.as_dict().ok()?.is_empty() {return None}
            }
            if let Ok(a)=dict.get(b"Annots") {
                if !src.dereference(a).ok()?.1.as_array().ok()?.is_empty() {return None}
            }
            if let Some(r)=inherited.rotate {if src.dereference(r).ok()?.1.as_i64().ok()? % 360 != 0 {return None}}
            let media=src.dereference(inherited.media?).ok()?.1.as_array().ok()?;
            if let Some(c)=inherited.crop {
                if nums::<4>(src.dereference(c).ok()?.1.as_array().ok()?)? != nums::<4>(media)? {return None}
            }
            return Some(PageInputs {media,resources:src.dereference(inherited.resources?).ok()?.1.as_dict().ok()?,
                                   contents:dict.get(b"Contents").ok()?})
        } else {return None}
    }
    None
}
