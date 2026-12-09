//! Worker protocol for an original PDF region. Only promotion transfers pixels.
use super::{
    pdf_zoom::{ZoomPlan, ZoomPose, ZoomSource},
    zoom_mount::Credit,
};
use native_ui::{IRect, android::AndroidBitmap};
use smallthingz_native_ui::alldoc::pdf::{Error, PageMetrics, PdfBitmap, RasterPlan, RasterSize, Region};
use std::sync::Arc;

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct ZoomRequest {
    pub id: u64,
    pub source: ZoomSource,
    pub pose: ZoomPose,
    pub plan: ZoomPlan,
}

pub(super) enum ZoomWork {
    Render(ZoomRequest, Arc<Credit>),
    Promote(ZoomCandidate),
    Discard(ZoomRequest),
}

/// Only a failure of the admitted regional raster itself can be retried in place.
pub(super) enum ZoomRenderFailure {
    Retryable,
    Terminal(&'static str),
}

impl ZoomRenderFailure {
    pub(super) fn region(error: Error) -> Self {
        match error {
            Error::RenderFailed | Error::OutOfMemory => Self::Retryable,
            _ => Self::Terminal(super::pdf_session::message(error)),
        }
    }
}

impl From<&'static str> for ZoomRenderFailure {
    fn from(reason: &'static str) -> Self { Self::Terminal(reason) }
}

pub(super) enum ZoomReply {
    Rendered(ZoomRequest, Result<ZoomCandidate, ZoomRenderFailure>),
    Promoted(ZoomRequest, Result<ZoomImage, &'static str>),
    Discarded(ZoomRequest),
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct ZoomCandidate {
    pub request: ZoomRequest,
    pub bytes: u32,
}

impl ZoomCandidate {
    pub(super) fn admitted(self) -> bool {
        self.request.valid() && charge(self.request.plan.size, self.bytes)
    }
}

pub(super) struct ZoomImage {
    pub request: ZoomRequest,
    pub image: AndroidBitmap,
    pub credit: Arc<Credit>,
    pub bytes: u32,
}

fn charge(size: RasterSize, bytes: u32) -> bool {
    let minimum = u64::from(size.width()) * u64::from(size.height()) * 4;
    (minimum..=RasterSize::MAX_RETAINED_ARGB_BYTES).contains(&u64::from(bytes))
}

fn gains_samples(base: RasterSize, region: Region, dst: IRect) -> bool {
    let axis = |lo: f32, hi: f32, base: u32, out: u32, a: i32, b: i32| {
        // Count a fractional base sample as a sample. Use the same f32
        // span as RasterPlan::region and the originating zoom geometry.
        lo >= 0.0 && hi <= 1.0 && lo < hi && a >= 0
            && i64::from(b) - i64::from(a) == i64::from(out)
            && f64::from(out) > (f64::from(hi - lo) * f64::from(base)).ceil()
    };
    axis(region.left, region.right, base.width(), region.width, dst.left, dst.right)
        && axis(region.top, region.bottom, base.height(), region.height, dst.top, dst.bottom)
}

fn admitted_size(metrics: PageMetrics, base: RasterSize, region: Region, dst: IRect) -> Option<RasterSize> {
    if !gains_samples(base, region, dst) { return None; }
    // Checks edge AND area caps, and verifies the actual f32 Android transform.
    Some(RasterPlan::region(metrics, region).ok()?.size())
}

impl ZoomRequest {
    pub(super) fn valid(self) -> bool {
        let s = self.source;
        let r = self.plan.region;
        s.base.page() == s.page && s.fit.0 > 0 && s.fit.1 > 0
            && charge(s.base_size, s.base_bytes)
            && admitted_size(s.metrics, s.base_size, r, self.plan.destination) == Some(self.plan.size)
    }

    pub(super) fn candidate(self, bitmap: &PdfBitmap) -> Result<ZoomCandidate, Error> {
        let r = self.plan.region;
        let size = bitmap.size();
        let bytes = bitmap.allocation_bytes();
        // Each allocation (shown and incoming) is independently capped at MAX,
        // including Android padding. A small shown image cannot subsidize an oversized tile.
        if !self.valid() || bitmap.page_index() != self.source.page
            || bitmap.page_metrics() != self.source.metrics || bitmap.region() != Some(r)
            || size != self.plan.size || !charge(size, bytes)
        { return Err(Error::InvalidRaster); }
        Ok(ZoomCandidate { request: self, bytes })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn output_must_improve_both_original_sample_densities_without_stretch() {
        let base = RasterPlan::whole(PageMetrics::new(400, 200).unwrap(), 400).unwrap().size();
        let r = Region { left: 0.25, right: 0.75, top: 0.0, bottom: 0.5, width: 201, height: 101 };
        let dst = IRect::new(2, 3, 203, 104);
        assert!(gains_samples(base, r, dst));
        assert!(!gains_samples(base, Region { height: 100, ..r }, IRect::new(2, 3, 203, 103)));
        assert!(!gains_samples(base, Region { right: 0.751, ..r }, dst));
        assert!(!gains_samples(base, Region { width: 200, ..r }, IRect::new(2, 3, 202, 104)));
        assert!(!gains_samples(base, r, IRect::new(2, 3, 204, 104)));
        assert!(!gains_samples(base, Region { left: f32::NAN, ..r }, dst));
    }

    #[test]
    fn density_gain_does_not_override_region_edge_or_area_cap() {
        let page = PageMetrics::new(100, 100).unwrap();
        let base = RasterPlan::whole(page, 100).unwrap().size();
        let admits = |w, h| {
            let r = Region { left: 0.0, top: 0.0, right: 0.5, bottom: 0.5, width: w, height: h };
            admitted_size(page, base, r, IRect::new(0, 0, w as i32, h as i32)).is_some()
        };
        assert!(admits(4000, 2000));
        assert!(!admits(4001, 2000));
        assert!(!admits(4097, 100));
    }

    #[test]
    fn android_padding_cannot_exceed_one_bitmap_allowance() {
        let size = RasterPlan::whole(PageMetrics::new(128, 16).unwrap(), 128).unwrap().size();
        assert!(charge(size, 8192));
        assert!(!charge(size, 8191));
        assert!(!charge(size, RasterSize::MAX_RETAINED_ARGB_BYTES as u32 + 1));
    }
}
