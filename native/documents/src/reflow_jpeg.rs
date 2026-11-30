//! Inspect JPEG frame and scan headers for bounded reflow images. Android decodes the pixels.
struct Frame<'a> {
    width: u32,
    height: u32,
    progressive: bool,
    components: &'a [u8],
}

impl<'a> Frame<'a> {
    fn read(data: &'a [u8], progressive: bool) -> Option<Self> {
        if data.len() < 6 || data[0] != 8 { return None; }
        let height = u16::from_be_bytes([data[1], data[2]]) as u32;
        let width = u16::from_be_bytes([data[3], data[4]]) as u32;
        let count = usize::from(data[5]);
        let components = &data[6..];
        if width == 0 || height == 0 || !matches!(count, 1 | 3) || components.len() != count * 3 {
            return None;
        }
        let mut blocks = 0;
        for (i, c) in components.chunks_exact(3).enumerate() {
            let (h, v) = (c[1] >> 4, c[1] & 15);
            if components[..3 * i].chunks_exact(3).any(|prev| prev[0] == c[0])
                || !(1..=4).contains(&h) || !(1..=4).contains(&v) || c[2] > 3 { return None; }
            blocks += h * v;
        }
        if blocks > 10 { return None; }
        Some(Self { width, height, progressive, components })
    }

    fn accepts_scan(&self, data: &[u8]) -> bool {
        let Some((&count, body)) = data.split_first() else { return false; };
        let count = usize::from(count);
        if count == 0 || count > self.components.len() / 3 || body.len() != 2 * count + 3 { return false; }
        let (components, spectral) = body.split_at(2 * count);
        for (i, c) in components.chunks_exact(2).enumerate() {
            if c[1] >> 4 > 3 || c[1] & 15 > 3
                || !self.components.chunks_exact(3).any(|f| f[0] == c[0])
                || components[..2 * i].chunks_exact(2).any(|prev| prev[0] == c[0]) { return false; }
        }
        if !self.progressive { return spectral == [0, 63, 0]; }
        let (start, end) = (spectral[0], spectral[1]);
        let (high, low) = (spectral[2] >> 4, spectral[2] & 15);
        let valid_band = if start == 0 { end == 0 } else { count == 1 && start <= end && end <= 63 };
        valid_band
            && low <= 13 && (high == 0 || (high <= 13 && high == low + 1))
    }
}

// Multi-scan JPEGs return to ordinary marker parsing after each entropy segment.
fn after_scan(mut data: &[u8]) -> Option<&[u8]> {
    loop {
        let marker = &data[data.iter().position(|&b| b == 0xff)?..];
        let code = marker.iter().position(|&b| b != 0xff)?;
        if !matches!(marker[code], 0 | 0xd0..=0xd7) { return Some(&marker[code - 1..]); }
        data = &marker[code + 1..];
    }
}

pub(super) fn dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    let mut rest = bytes.strip_prefix(b"\xff\xd8")?;
    let mut frame: Option<Frame<'_>> = None;
    let mut scanned = false;
    loop {
        rest = rest.strip_prefix(&[0xff])?;
        while rest.first() == Some(&0xff) { rest = &rest[1..]; }
        let (&marker, next) = rest.split_first()?;
        if marker == 0xd9 {
            let frame = frame?;
            return (scanned && next.is_empty()).then_some((frame.width, frame.height));
        }
        let length = u16::from_be_bytes(next.get(..2)?.try_into().ok()?) as usize;
        let data = next.get(2..length)?;
        rest = next.get(length..)?;
        match marker {
            0xc0 | 0xc2 if frame.is_none() => frame = Some(Frame::read(data, marker == 0xc2)?),
            0xda => {
                if !frame.as_ref()?.accepts_scan(data) { return None; }
                rest = after_scan(rest)?;
                scanned = true;
            }
            0xe0 if data.starts_with(b"JFIF\0") && data.get(5) == Some(&1) => {
                let thumb = 3 * usize::from(*data.get(12)?) * usize::from(*data.get(13)?);
                if data.len() != 14 + thumb { return None; }
            }
            // Retain APP1/APP2 bytes. Platform code interprets orientation and color profiles.
            0xe1 if data.strip_prefix(b"Exif\0\0").is_some_and(|tiff| tiff.len() >= 8 &&
                (tiff.starts_with(b"II\x2a\0") || tiff.starts_with(b"MM\0\x2a"))) => {}
            0xe2 if data.strip_prefix(b"ICC_PROFILE\0").is_some_and(|chunk| chunk.len() > 2 &&
                chunk[0] > 0 && chunk[0] <= chunk[1]) => {}
            0xdb | 0xc4 | 0xfe => {}
            0xdd if data.len() == 2 => {}
            _ => return None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::dimensions;

    #[test]
    fn standalone_profile_accepts_the_owned_checker_and_rejects_other_profiles_and_truncation() {
        let jpeg = include_bytes!("../fixtures/reflow-checker.jpg");
        assert_eq!(dimensions(jpeg), Some((16, 16)));
        for end in 0..jpeg.len() { assert_eq!(dimensions(&jpeg[..end]), None); }
        let frame = jpeg.windows(2).position(|w| w == [0xff, 0xc0]).unwrap();
        let scan = jpeg.windows(2).position(|w| w == [0xff, 0xda]).unwrap();
        for (offset, value) in [(frame + 1, 0xc2), (frame + 4, 12), (frame + 9, 4),
            (frame + 10, b'R'), (scan + 4, 1), (2 + 1, 0xe1), (4, 0xff)] {
            let mut altered = jpeg.to_vec();
            altered[offset] = value;
            assert_eq!(dimensions(&altered), None);
        }
        for extra in [&b"\xff\xe1\0\x08Exif\0\0"[..], &b"\xff\xe2\0\x06ICC!"[..]] {
            let mut tagged = jpeg.to_vec();
            tagged.splice(frame..frame, extra.iter().copied());
            assert_eq!(dimensions(&tagged), None);
        }
        let mut two_scans = jpeg.to_vec();
        two_scans.splice(jpeg.len()-2..jpeg.len()-2, [0xff, 0xda]);
        assert_eq!(dimensions(&two_scans), None);
    }

    #[test]
    fn compatible_originals_report_raw_frame_dimensions_before_platform_decode() {
        let pictures: &[(&[u8], (u32, u32))] = &[
            (include_bytes!("../fixtures/reflow-jpeg-progressive.jpg"), (16, 16)),
            (include_bytes!("../fixtures/reflow-jpeg-grayscale.jpg"), (16, 16)),
            (include_bytes!("../fixtures/reflow-jpeg-exif.jpg"), (16, 8)),
            (include_bytes!("../fixtures/reflow-jpeg-icc.jpg"), (16, 16)),
        ];
        for &(bytes, raw_size) in pictures {
            assert_eq!(dimensions(bytes), Some(raw_size));
        }
    }
}
