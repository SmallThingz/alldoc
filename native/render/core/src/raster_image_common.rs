use kurbo::{Affine, Rect};

pub type ImageRegions = Option<Vec<[f32; 4]>>;
// Header/chunk metadata only: do not decode image pixels again. Presentation
// renders can additionally prove opacity from their existing decoded-image cache.
pub(crate) fn opaque_encoding(bytes: &[u8]) -> bool {
    if bytes.starts_with(&[0xff, 0xd8, 0xff]) { return true; }
    if bytes.get(..8) != Some(b"\x89PNG\r\n\x1a\n") || bytes.get(12..16) != Some(b"IHDR")
        || !matches!(bytes.get(25), Some(0 | 2 | 3)) { return false; }
    let mut at = 8usize;
    for _ in 0..4096 {
        let Some(header) = bytes.get(at..at.saturating_add(8)) else { return false; };
        let len = u32::from_be_bytes([header[0], header[1], header[2], header[3]]) as usize;
        let Some(end) = at.checked_add(12).and_then(|v| v.checked_add(len)).filter(|v| *v <= bytes.len()) else { return false; };
        if &header[4..8] == b"tRNS" { return false; }
        if &header[4..8] == b"IEND" { return len == 0; }
        at = end;
    }
    false
}
pub(crate) const LIMIT: usize = 64;
pub(crate) fn rectangular_transform(transform: Affine) -> bool {
    let a = transform.as_coeffs();
    a.iter().all(|v| v.is_finite())
        && ((a[1].abs() <= 1e-10 && a[2].abs() <= 1e-10)
            || (a[0].abs() <= 1e-10 && a[3].abs() <= 1e-10))
}
pub(crate) struct Regions { width: f64, height: f64, pub(crate) items: ImageRegions }
impl Regions {
    pub(crate) fn new(width: u32, height: u32) -> Self {
        Self { width: width as f64, height: height as f64, items: Some(Vec::new()) }
    }
    pub(crate) fn add(&mut self, r: Rect, transform: Affine) {
        self.add_clipped(r, transform, None);
    }
    pub(crate) fn add_clipped(&mut self, r: Rect, transform: Affine, clip: Option<Rect>) {
        if self.items.is_none() { return; }
        if !rectangular_transform(transform)
            || ![r.x0, r.y0, r.x1, r.y1].iter().all(|v| v.is_finite()) {
            self.items = None; return;
        }
        if r.width() <= 0.0 || r.height() <= 0.0 { return; }
        let mut r = transform.transform_rect_bbox(r);
        if ![r.x0, r.y0, r.x1, r.y1].iter().all(|v| v.is_finite()) { self.items = None; return; }
        if let Some(clip) = clip { r = r.intersect(clip); }
        let l = r.x0.max(0.0); let t = r.y0.max(0.0);
        let right = r.x1.min(self.width); let bottom = r.y1.min(self.height);
        if right <= l || bottom <= t { return; }
        if let Some(items) = &mut self.items {
            if items.len() == LIMIT { self.items = None; return; }
            items.push([(l / self.width) as f32, (t / self.height) as f32,
                (right / self.width) as f32, (bottom / self.height) as f32]);
        }
    }
}

