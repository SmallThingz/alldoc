use super::*;

// Restrict DCT to an 8-bit baseline, single interleaved scan. The PDF renderer
// receives the original JPEG bytes and interprets the image normally.
fn baseline_jpeg(data: &[u8], width: usize, height: usize, components: usize) -> bool {
    if !data.starts_with(&[0xff, 0xd8]) {return false}
    let mut pos=2;
    let mut frame=false;
    while data.get(pos)==Some(&0xff) {
        while data.get(pos)==Some(&0xff) {pos+=1}
        let Some(&tag)=data.get(pos) else {return false};
        pos+=1;
        let Some(h)=data.get(pos..pos+2) else {return false};
        let len=u16::from_be_bytes([h[0],h[1]]) as usize;
        if len<2 {return false}
        let Some(seg)=data.get(pos+2..pos+len) else {return false};
        pos+=len;
        match tag {
            0xc0 => {
                if frame || seg.len()!=6+3*components || seg[0]!=8 || seg[5] as usize!=components ||
                    u16::from_be_bytes([seg[1],seg[2]]) as usize!=height ||
                    u16::from_be_bytes([seg[3],seg[4]]) as usize!=width {return false}
                frame=true;
            }
            0xda => {
                if !frame || seg.len()!=4+2*components || seg[0] as usize!=components {return false}
                while pos<data.len() {
                    if data[pos]!=0xff {pos+=1;continue}
                    while data.get(pos)==Some(&0xff) {pos+=1}
                    match data.get(pos) {
                        Some(0x00 | 0xd0..=0xd7) => {pos+=1;}
                        Some(0xd9) => return pos+1==data.len(),
                        _ => return false,
                    }
                }
                return false
            }
            0xc4 | 0xdb | 0xdd | 0xe0..=0xef | 0xfe => {}
            _=>return false,
        }
    }
    false
}

pub(super) fn admit(im: &Stream, remaining: &mut usize) -> Option<()> {
    let d=&im.dict;
    if !only(d, &[b"Type",b"Subtype",b"Width",b"Height",b"ColorSpace",b"BitsPerComponent",b"Length",
                  b"Filter",b"Interpolate"]) || !named(d,b"Type",b"XObject") || !named(d,b"Subtype",b"Image")
        || d.get(b"BitsPerComponent").ok()?.as_i64().ok()?!=8 {return None}
    if let Ok(flag)=d.get(b"Interpolate") { flag.as_bool().ok()?; }
    let channels=match d.get(b"ColorSpace").ok()?.as_name().ok()? {
        b"DeviceRGB"=>3, b"DeviceGray"=>1, _=>return None,
    };
    let dim=|k:&[u8]| {
        let v=d.get(k).ok()?.as_i64().ok()?;
        (1..=4096).contains(&v).then_some(v as usize)
    };
    let (w,h)=(dim(b"Width")?,dim(b"Height")?);
    let samples=w.checked_mul(h)?.checked_mul(channels)?;
    if samples>16*1024*1024 {return None}
    *remaining=remaining.checked_sub(im.content.len())?;
    if let Ok(len)=d.get(b"Length") {if len.as_i64().ok()?!=im.content.len() as i64 {return None}}
    match d.get(b"Filter").ok() {
        None if im.content.len()==samples=>Some(()),
        Some(f) if f.as_name().ok()?==b"DCTDecode" =>
            baseline_jpeg(&im.content,w,h,channels).then_some(()),
        Some(f) if f.as_name().ok()?==b"FlateDecode" => {
            // Count decompressed samples without retaining a raster. The copy is
            // the untouched compressed stream, including for region rendering.
            let mut z=Decompress::new(true);
            let mut block=[0;8192];
            loop {
                let (before_in,before_out)=(z.total_in() as usize,z.total_out() as usize);
                let cap=block.len().min(samples-before_out+1);
                let status=z.decompress(&im.content[before_in..],&mut block[..cap],FlushDecompress::None).ok()?;
                if z.total_out() as usize>samples {return None}
                if status==Status::StreamEnd {
                    return (z.total_out() as usize==samples && z.total_in() as usize==im.content.len()).then_some(())
                }
                if before_in==z.total_in() as usize && before_out==z.total_out() as usize {return None}
            }
        }
        _=>None,
    }
}
