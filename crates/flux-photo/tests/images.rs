//! Tiny synthetic fixtures. Pillow RGB(80,48; 20,55,144), encoded with
//! pillow-heif (quality 85) or JPEG with Orientation=6, DateTime=2022:11:07
//! 02:00:01 and DateTimeOriginal=2020:02:29 23:14:15 (offset +07:00).
use flux_photo::{probe, render, Rendition, MAX_BYTES};
use image::{DynamicImage, ImageFormat};
use std::io::Cursor;

const ROTATED: &[u8] = include_bytes!("rotated.jpg");
const BLUE: &[u8] = include_bytes!("blue.heic");

#[test]
fn capture_time_orientation_and_privacy() {
    let info = probe(std::io::Cursor::new(ROTATED), ROTATED.len() as u64, 0)
        .unwrap()
        .0
        .unwrap();
    assert_eq!((info.width, info.height, info.orientation), (48, 80, 6));
    assert_eq!(info.taken, 20200229231415);
    assert!(info.from_exif);
    for size in [Rendition::Thumb, Rendition::Preview] {
        let data = render(ROTATED, info.orientation, size).unwrap();
        let img = image::load_from_memory(&data).unwrap();
        assert_eq!((img.width(), img.height()), (48, 80));
        assert!(exif::Reader::new()
            .read_from_container(&mut Cursor::new(data))
            .is_err());
    }
}

#[test]
fn heic_is_browsable_without_an_external_converter() {
    let info = probe(std::io::Cursor::new(BLUE), BLUE.len() as u64, 0)
        .unwrap()
        .0
        .unwrap();
    assert_eq!((info.format, info.width, info.height), ("heic", 80, 48));
    let bytes = render(BLUE, 1, Rendition::Preview).unwrap();
    let img = image::load_from_memory(&bytes).unwrap().to_rgb8();
    assert!(img.get_pixel(40, 24)[2] > 120);
}

#[test]
fn formats_and_utc_fallback() {
    let img = DynamicImage::new_rgb8(64, 40);
    for format in [
        ImageFormat::Jpeg,
        ImageFormat::Png,
        ImageFormat::WebP,
        ImageFormat::Gif,
        ImageFormat::Tiff,
        ImageFormat::Bmp,
    ] {
        let mut bytes = Cursor::new(Vec::new());
        img.write_to(&mut bytes, format).unwrap();
        let data = bytes.into_inner();
        let info = probe(
            std::io::Cursor::new(&data[..]),
            data.len() as u64,
            1_700_000_000_000_000_000,
        )
        .unwrap()
        .0
        .unwrap_or_else(|| panic!("{format:?}"));
        assert_eq!((info.taken, info.from_exif), (20231114221320, false));
        assert!(render(&data, 1, Rendition::Thumb).is_some(), "{format:?}");
    }
}

#[test]
fn reject_spoofs_bad_dates_and_oversized_input() {
    let data = b"<svg onload='x'/>";
    assert!(probe(std::io::Cursor::new(&data[..]), data.len() as u64, 0)
        .unwrap()
        .0
        .is_none());
    assert!(probe(std::io::Cursor::new(&[][..]), MAX_BYTES + 1, 0)
        .unwrap()
        .0
        .is_none());
    assert!(probe(std::io::Cursor::new(&data[..]), 1024, 0).is_err());
    assert!(render(b"\xff\xd8\xff", 1, Rendition::Thumb).is_none());
    let mut invalid = ROTATED.to_vec();
    let start = invalid.windows(10).position(|s| s == b"2020:02:29").unwrap();
    invalid[start + 3] = b'1';
    let info = probe(std::io::Cursor::new(&invalid[..]), invalid.len() as u64, 0)
        .unwrap()
        .0
        .unwrap();
    assert_eq!(info.taken, 20221107020001);
}

#[test]
fn jpeg_grid_decode_is_reduced_and_scan_reads_only_a_prefix() {
    let mut bytes = Cursor::new(Vec::new());
    DynamicImage::new_rgb8(2400, 1600)
        .write_to(&mut bytes, ImageFormat::Jpeg)
        .unwrap();
    let bytes = bytes.into_inner();
    let (info, n) = probe(std::io::Cursor::new(&bytes[..]), bytes.len() as u64, 0).unwrap();
    assert_eq!(info.unwrap().width, 2400);
    assert_eq!(n, 4096);
    let data = render(&bytes, 1, Rendition::Thumb).unwrap();
    let img = image::load_from_memory(&data).unwrap();
    assert_eq!((img.width(), img.height()), (384, 256));
}

#[test]
fn webp_seeks_to_late_metadata_without_reading_the_pixel_payload() {
    use image::{codecs::webp::WebPEncoder, ExtendedColorType, ImageEncoder};
    let exif = exif::Reader::new()
        .read_from_container(&mut Cursor::new(ROTATED))
        .unwrap();
    let mut data = Vec::new();
    let mut encoder = WebPEncoder::new_lossless(&mut data);
    encoder.set_exif_metadata(exif.buf().to_vec()).unwrap();
    encoder
        .write_image(&[0; 80 * 48 * 3], 80, 48, ExtendedColorType::Rgb8)
        .unwrap();
    let pos = data.windows(4).position(|s| s == b"EXIF").unwrap();
    // RIFF readers skip unknown chunks. Keep this fixture fast and
    // deterministic without compressing a large random bitmap.
    let padding = 2u32 << 20;
    let mut chunk = b"JUNK".to_vec();
    chunk.extend(padding.to_le_bytes());
    chunk.resize(padding as usize + 8, 0);
    data.splice(pos..pos, chunk);
    let new_size = (data.len() - 8) as u32;
    data[4..8].copy_from_slice(&new_size.to_le_bytes());
    let (info, bytes) = probe(Cursor::new(&data), data.len() as u64, 0).unwrap();
    let info = info.unwrap();
    assert_eq!(
        (info.width, info.height, info.orientation, info.taken),
        (48, 80, 6, 20200229231415)
    );
    assert!(bytes < 32 * 1024);
    let result = render(&data, info.orientation, Rendition::Preview).unwrap();
    assert_eq!(image::load_from_memory(&result).unwrap().width(), 48);
}

#[test]
fn common_heic_layout_does_not_require_loading_a_large_file() {
    let mut data = BLUE.to_vec();
    let padding = 2u32 << 20;
    data.extend(padding.to_be_bytes());
    data.extend(b"free");
    data.resize(BLUE.len() + padding as usize, 0);
    let (info, bytes) = probe(Cursor::new(&data), data.len() as u64, 0).unwrap();
    let info = info.unwrap();
    assert_eq!((info.format, info.width, info.height), ("heic", 80, 48));
    assert!(bytes < 32 * 1024, "{bytes}");
}

#[test]
fn transparent_pixels_are_composited_and_all_orientations_fit() {
    let mut bytes = Cursor::new(Vec::new());
    DynamicImage::new_rgba8(420, 210)
        .write_to(&mut bytes, ImageFormat::Png)
        .unwrap();
    let data = bytes.into_inner();
    for i in 1..=8 {
        let jpeg = render(&data, i, Rendition::Thumb).unwrap();
        let img = image::load_from_memory(&jpeg).unwrap().to_rgb8();
        assert_eq!(img.dimensions(), if i < 5 { (384, 192) } else { (192, 384) });
        assert!(img.get_pixel(0, 0).0.iter().all(|&v| v > 250));
    }
    assert!(render(&data, 9, Rendition::Preview).is_none());
}
