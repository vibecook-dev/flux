use fast_image_resize::{FilterType, ResizeAlg, ResizeOptions, Resizer};
use image::{metadata::Orientation, DynamicImage, ImageBuffer, ImageDecoder, ImageFormat};
use jpeg_decoder::PixelFormat;
use zune_heic::zune_core::colorspace::ColorSpace;

use super::{dimensions, heic_decoder, heif, reader, MAX_ALLOC, MAX_BYTES};

/// Linear-light average, as in the DC component of video BlurHashes.
/// Orientation doesn't affect the mean. Use the smallest JPEG IDCT,
/// sample a bounded grid and never encode a derivative for a sort.
pub fn average_rgb(data: &[u8]) -> Option<[u8; 3]> {
    use image::GenericImageView;
    if data.len() as u64 > MAX_BYTES {
        return None;
    }
    let tiny = if data.starts_with(&[0xff, 0xd8]) {
        reduced_jpeg(data, 1)
    } else {
        None
    };
    let image = tiny.or_else(|| decode(data, Rendition::Thumb))?;
    let (width, height) = image.dimensions();
    dimensions(width, height)?;
    let (nx, ny) = (width.min(32), height.min(32));
    let mut sum = [0.0f64; 3];
    for iy in 0..ny {
        let y = (2 * iy + 1) * height / (2 * ny);
        for ix in 0..nx {
            let x = (2 * ix + 1) * width / (2 * nx);
            let px = image.get_pixel(x, y);
            let alpha = f64::from(px[3]) / 255.;
            for i in 0..3 {
                // Match the white matte of the display renditions.
                let s = 1. - (1. - f64::from(px[i]) / 255.) * alpha;
                sum[i] += if s <= 0.04045 {
                    s / 12.92
                } else {
                    ((s + 0.055) / 1.055).powf(2.4)
                };
            }
        }
    }
    Some(sum.map(|v| {
        let l = v / f64::from(nx * ny);
        let s = if l <= 0.0031308 {
            12.92 * l
        } else {
            1.055 * l.powf(1. / 2.4) - 0.055
        };
        (s * 255.).round() as u8
    }))
}

#[cfg(test)]
mod colour_tests {
    use super::*;

    #[test]
    fn samples_pixels_and_uses_the_same_matte_as_thumbnails() {
        for (px, target) in [([90, 180, 245, 255], [90, 180, 245]), ([255, 0, 0, 0], [255; 3])] {
            let img = DynamicImage::ImageRgba8(image::RgbaImage::from_pixel(17, 81, image::Rgba(px)));
            let mut png = std::io::Cursor::new(Vec::new());
            img.write_to(&mut png, ImageFormat::Png).unwrap();
            assert_eq!(average_rgb(png.get_ref()), Some(target));
        }
        assert!(average_rgb(include_bytes!("../tests/rotated.jpg")).is_some());
        assert!(average_rgb(b"bad").is_none());
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Rendition {
    Thumb,
    Preview,
}

impl Rendition {
    pub fn edge(self) -> u32 {
        match self {
            Self::Thumb => 384,
            Self::Preview => 2048,
        }
    }
}

fn decode(data: &[u8], size: Rendition) -> Option<DynamicImage> {
    if heif(data) {
        let mut d = heic_decoder(data)?;
        let (w, h) = (d.width()? as u32, d.height()? as u32);
        let pixels = d.decode().ok()?;
        return match d.colorspace()? {
            ColorSpace::RGB => Some(DynamicImage::ImageRgb8(ImageBuffer::from_raw(w, h, pixels)?)),
            ColorSpace::RGBA => Some(DynamicImage::ImageRgba8(ImageBuffer::from_raw(w, h, pixels)?)),
            ColorSpace::Luma => Some(DynamicImage::ImageLuma8(ImageBuffer::from_raw(w, h, pixels)?)),
            ColorSpace::LumaA => Some(DynamicImage::ImageLumaA8(ImageBuffer::from_raw(w, h, pixels)?)),
            _ => None,
        };
    }
    let kind = image::guess_format(data).ok()?;
    if kind == ImageFormat::Jpeg && size == Rendition::Thumb {
        // Fall through to the full decoder for unsupported JPEG variants.
        if let Some(reduced) = reduced_jpeg(data, size.edge()) {
            return Some(reduced);
        }
    }
    let decoder = reader(data, kind).into_decoder().ok()?;
    let (w, h) = decoder.dimensions();
    dimensions(w, h)?;
    if decoder.total_bytes() > MAX_ALLOC {
        return None;
    }
    DynamicImage::from_decoder(decoder).ok()
}

// Reduce while entropy-decoding, up to 8x on each axis. Most camera
// photos never need a full-sized RGB allocation for a grid tile.
fn reduced_jpeg(data: &[u8], edge: u32) -> Option<DynamicImage> {
    let mut d = jpeg_decoder::Decoder::new(data);
    d.set_max_decoding_buffer_size(MAX_ALLOC as usize);
    d.read_info().ok()?;
    let info = d.info()?;
    let (w, h) = dimensions(info.width.into(), info.height.into())?;
    if w.max(h) < edge * 2 || !matches!(info.pixel_format, PixelFormat::L8 | PixelFormat::RGB24) {
        return None;
    }
    let threshold = (edge * 3 / 2) as u16;
    let (w, h) = d.scale(threshold, threshold).ok()?;
    let pixels = d.decode().ok()?;
    if info.pixel_format == PixelFormat::L8 {
        Some(DynamicImage::ImageLuma8(ImageBuffer::from_raw(
            w.into(),
            h.into(),
            pixels,
        )?))
    } else {
        Some(DynamicImage::ImageRgb8(ImageBuffer::from_raw(
            w.into(),
            h.into(),
            pixels,
        )?))
    }
}

/// A static JPEG, including for animated originals. No EXIF or location
/// data is copied. Orientation is applied to the reduced raster.
pub fn render(data: &[u8], orientation: u8, size: Rendition) -> Option<Vec<u8>> {
    if data.len() as u64 > MAX_BYTES {
        return None;
    }
    let mut img = decode(data, size)?;
    let edge = size.edge();
    if img.width().max(img.height()) > edge {
        let longest = img.width().max(img.height());
        let scaled = |n: u32| ((n * edge + longest / 2) / longest).max(1);
        let mut reduced = DynamicImage::new(scaled(img.width()), scaled(img.height()), img.color());
        let options = ResizeOptions::new().resize_alg(ResizeAlg::Convolution(FilterType::Bilinear));
        Resizer::new().resize(&img, &mut reduced, &options).ok()?;
        img = reduced;
    }
    img.apply_orientation(Orientation::from_exif(orientation)?);
    if img.color().has_alpha() {
        let mut rgba = img.into_rgba8();
        for pixel in rgba.pixels_mut() {
            let a = u16::from(pixel[3]);
            for c in &mut pixel.0[..3] {
                *c = ((u16::from(*c) * a + 255 * (255 - a) + 127) / 255) as u8;
            }
        }
        img = DynamicImage::ImageRgba8(rgba);
    }
    let rgb = img.into_rgb8();
    let quality = match size {
        Rendition::Thumb => 80,
        Rendition::Preview => 89,
    };
    let mut out = Vec::new();
    jpeg_encoder::Encoder::new(&mut out, quality)
        .encode(
            &rgb,
            rgb.width() as u16,
            rgb.height() as u16,
            jpeg_encoder::ColorType::Rgb,
        )
        .ok()?;
    Some(out)
}
