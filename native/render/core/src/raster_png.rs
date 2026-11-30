use std::io::Cursor;

// Same alpha rounding and PNG settings as the pinned WordCraft/DeckCraft encoders.
// Every caller owns its raster; consume that allocation instead of cloning it.
pub(crate) fn encode_png(width: u32, height: u32, mut pixels: Vec<u8>) -> Vec<u8> {
    for pixel in pixels.as_chunks_mut::<4>().0 {
        let alpha = u32::from(pixel[3]);
        if alpha != 0 && alpha != 255 {
            for channel in &mut pixel[..3] {
                *channel = ((u32::from(*channel) * 255 + alpha / 2) / alpha).min(255) as u8;
            }
        }
    }
    pixels.resize(width as usize * height as usize * 4, 0);
    let Some(image) = image::RgbaImage::from_raw(width, height, pixels) else { return Vec::new(); };
    let mut data = Vec::new();
    if let Err(error) = image.write_to(&mut Cursor::new(&mut data), image::ImageFormat::Png) {
        eprintln!("PNG encode: {error}");
        return Vec::new();
    }
    data
}
