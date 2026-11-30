use super::{
    diagram_text_geometry::{GeometryError, TextGeometry},
    dot_selection_paint::{SVG_BYTES, prepare},
    dot_selection_receipts::Receipts,
};
use serde_json::Value;
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::Path,
};

fn read_svg(path: &Path) -> io::Result<String> {
    let mut svg = String::new();
    File::open(path)?
        .take(SVG_BYTES as u64 + 1)
        .read_to_string(&mut svg)?;
    if svg.len() > SVG_BYTES {
        return Err(io::Error::other("SVG byte limit"));
    }
    Ok(svg)
}
fn stage_svg(path: &Path, selected: &str) -> io::Result<()> {
    let staging = path.with_extension("selected.svg");
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&staging)?;
    let written = file.write_all(selected.as_bytes());
    drop(file);
    if let Err(error) = written.and_then(|()| fs::rename(&staging, path)) {
        let _ = fs::remove_file(staging);
        return Err(error);
    }
    Ok(())
}
/// This runs only after C has closed normalized SVG, metadata and all graph/font
/// scope owners. The app checks terminal exit and cancellation before publication.
pub(super) fn encode(
    path: &Path,
    receipts: &Receipts,
    result: &mut Value,
) -> Result<Vec<u8>, GeometryError> {
    let mut geometry = TextGeometry::default();
    let mut complete_gap=None;
    let selected = match read_svg(path) {
        Ok(svg) => prepare(&svg, receipts, &mut geometry,&mut complete_gap),
        Err(_) => {
            geometry.omit("svg_unavailable");
            None
        }
    };
    let encoded = geometry.attach_bounded(result)?;
    if result["textGeometry"]["status"] == "unavailable" {
        return Ok(encoded);
    }
    if let Some(svg) = selected.as_ref()
        && stage_svg(path, &svg).is_err()
    {
        let mut omitted = TextGeometry::default();
        omitted.omit("selected_svg_unavailable");
        return omitted.attach_bounded(result);
    }
    if let (Some(gap),Some(svg))=(complete_gap,selected.as_ref()) {
        if result["textGeometry"]["reasons"] == serde_json::json!(["coverage_unverified"]) {
            use sha2::{Digest,Sha256};
            use std::fmt::Write as _;
            let mut digest = String::with_capacity(64);
            for byte in Sha256::digest(svg.as_bytes()) { write!(&mut digest, "{byte:02x}").expect("writing to String"); }
            result["dotCompleteViewport"]=serde_json::json!({"version":1,"svgSha256":digest,"minVectorGap":gap});
            let next=serde_json::to_vec(result).map_err(|_|GeometryError::MetadataLimit)?;
            if next.len()<=super::diagram_text_geometry::MAX_RESULT_BYTES {return Ok(next);}
            result.as_object_mut().unwrap().remove("dotCompleteViewport");
        }
    }
    Ok(encoded)
}
