//! Header-only indexing and on-demand, metadata-free renditions. Decoders
//! run synchronously on the caller's bounded pool, never on async workers.

use std::io::{self, Cursor, Read, Seek};
use std::sync::Mutex;

use exif::{In, Tag, Value};
use flux_core::PhotoInfo;
use image::{ImageFormat, ImageReader, Limits};
use time::{Date, OffsetDateTime};
use zune_heic::zune_core::{bytestream::ZCursor, options::DecoderOptions};
use zune_heic::HeifDecoder;

mod metadata;
mod render;
pub use render::{average_rgb, render, Rendition};

pub const MAX_BYTES: u64 = 96 * 1024 * 1024;
const MAX_SIDE: u32 = 32_768;
const MAX_PIXELS: u64 = 64_000_000;
const MAX_ALLOC: u64 = 256 * 1024 * 1024;

fn dimensions(w: u32, h: u32) -> Option<(u32, u32)> {
    (w > 0 && h > 0 && w <= MAX_SIDE && h <= MAX_SIDE && w as u64 * h as u64 <= MAX_PIXELS).then_some((w, h))
}

fn reader(data: &[u8], format: ImageFormat) -> ImageReader<Cursor<&[u8]>> {
    let mut limits = Limits::default();
    limits.max_image_width = Some(MAX_SIDE);
    limits.max_image_height = Some(MAX_SIDE);
    limits.max_alloc = Some(MAX_ALLOC);
    let mut reader = ImageReader::with_format(Cursor::new(data), format);
    reader.limits(limits);
    reader
}

fn heif(data: &[u8]) -> bool {
    data.get(4..8) == Some(b"ftyp")
        && matches!(
            data.get(8..12),
            Some(b"heic" | b"heix" | b"mif1" | b"hevc" | b"hevx" | b"msf1")
        )
}

fn heic_decoder(data: &[u8]) -> Option<HeifDecoder<ZCursor<&[u8]>>> {
    let opts = DecoderOptions::default()
        .set_max_width(MAX_SIDE as usize)
        .set_max_height(MAX_SIDE as usize)
        .set_hevc_max_mdat_size(data.len())
        .set_num_threads(1);
    let mut decoder = HeifDecoder::new_with_options(ZCursor::new(data), opts);
    decoder.decode_headers().ok()?;
    dimensions(decoder.width()? as u32, decoder.height()? as u32)?;
    Some(decoder)
}

fn calendar(t: OffsetDateTime) -> i64 {
    (t.year() as i64) * 10_000_000_000
        + (t.month() as i64) * 100_000_000
        + (t.day() as i64) * 1_000_000
        + (t.hour() as i64) * 10_000
        + (t.minute() as i64) * 100
        + t.second() as i64
}

fn capture_date(exif: &exif::Exif) -> Option<i64> {
    [Tag::DateTimeOriginal, Tag::DateTimeDigitized, Tag::DateTime]
        .into_iter()
        .find_map(|tag| {
            let Value::Ascii(values) = &exif.get_field(tag, In::PRIMARY)?.value else {
                return None;
            };
            let dt = exif::DateTime::from_ascii(values.first()?).ok()?;
            if dt.year < 1000 {
                return None;
            }
            let date = Date::from_calendar_date(dt.year.into(), dt.month.try_into().ok()?, dt.day).ok()?;
            // Treat the camera wall clock as a calendar, never shift the day
            // according to the server or browser timezone.
            Some(calendar(
                date.with_hms(dt.hour, dt.minute, dt.second).ok()?.assume_utc(),
            ))
        })
}

fn header(bytes: &[u8], mtime_ns: i64) -> Option<PhotoInfo> {
    let (format, (w, h), tags, oriented) = if heif(bytes) {
        let d = heic_decoder(bytes)?;
        let tags = d
            .exif_data()
            .filter(|v| v.len() <= 512 * 1024)
            .and_then(|v| exif::Reader::new().read_raw(v.clone()).ok());
        ("heic", (d.width()? as u32, d.height()? as u32), tags, true)
    } else {
        let kind = image::guess_format(bytes).ok()?;
        let format = match kind {
            ImageFormat::Jpeg => "jpeg",
            ImageFormat::Png => "png",
            ImageFormat::WebP => "webp",
            ImageFormat::Gif => "gif",
            ImageFormat::Bmp => "bmp",
            ImageFormat::Tiff => "tiff",
            _ => return None,
        };
        let size = reader(bytes, kind).into_dimensions().ok()?;
        let tags = exif::Reader::new()
            .read_from_container(&mut Cursor::new(bytes))
            .ok();
        (format, size, tags, false)
    };
    facts(format, (w, h), tags, oriented, mtime_ns)
}

fn facts(
    format: &'static str,
    (w, h): (u32, u32),
    tags: Option<exif::Exif>,
    oriented: bool,
    mtime_ns: i64,
) -> Option<PhotoInfo> {
    let (mut width, mut height) = dimensions(w, h)?;
    let orientation = tags
        .as_ref()
        .filter(|_| !oriented)
        .and_then(|e| e.get_field(Tag::Orientation, In::PRIMARY))
        .and_then(|f| f.value.get_uint(0))
        .filter(|v| (1..=8).contains(v))
        .unwrap_or(1) as u8;
    if orientation >= 5 {
        std::mem::swap(&mut width, &mut height);
    }
    let date = tags.as_ref().and_then(capture_date);
    let taken = date.unwrap_or_else(|| {
        calendar(
            OffsetDateTime::from_unix_timestamp_nanos(mtime_ns.into()).unwrap_or(OffsetDateTime::UNIX_EPOCH),
        )
    });
    Some(PhotoInfo {
        pending: false,
        format,
        width,
        height,
        orientation,
        taken,
        from_exif: date.is_some(),
    })
}

/// A provisional row makes large imports browsable at directory-listing
/// speed. Only metadata-checked images are eligible for original downloads.
pub fn provisional(name: &str, size: u64, mtime_ns: i64) -> Option<PhotoInfo> {
    if size == 0 || size > MAX_BYTES || !flux_core::is_photo_file(name) {
        return None;
    }
    let ext = name.rsplit_once('.')?.1;
    let format = match ext.to_ascii_lowercase().as_str() {
        "jpg" | "jpeg" | "jpe" | "jfif" => "jpeg",
        "png" => "png",
        "bmp" => "bmp",
        "webp" => "webp",
        "tif" | "tiff" => "tiff",
        "heic" | "heif" => "heic",
        "gif" => "gif",
        _ => return None,
    };
    let stamp =
        OffsetDateTime::from_unix_timestamp_nanos(mtime_ns.into()).unwrap_or(OffsetDateTime::UNIX_EPOCH);
    Some(PhotoInfo {
        pending: true,
        format,
        width: 0,
        height: 0,
        orientation: 1,
        taken: calendar(stamp),
        from_exif: false,
    })
}

/// Probe from an already open file, distinguishing transient I/O failures
/// from rejected input. No pixel decompression takes place during a scan.
pub fn probe(
    mut input: impl Read + Seek,
    size: u64,
    mtime_ns: i64,
) -> io::Result<(Option<PhotoInfo>, usize)> {
    if size == 0 || size > MAX_BYTES {
        return Ok((None, 0));
    }
    // A single 4 KiB read covers ordinary JPEG and PNG headers. Grow
    // progressively for cameras with long EXIF blocks or ICC profiles.
    let mut buf = vec![0; size.min(4096) as usize];
    input.read_exact(&mut buf)?;
    let heic = heif(&buf);
    let format = image::guess_format(&buf).ok();
    if format == Some(ImageFormat::WebP) {
        let mut r = metadata::Metadata::new(&mut input, &buf, size);
        let info = metadata::webp(&mut r, mtime_ns);
        return r.finish(info);
    }
    for limit in [4096, 64 * 1024, 512 * 1024] {
        let start = buf.len();
        if start < limit {
            buf.resize((size as usize).min(limit), 0);
            input.read_exact(&mut buf[start..])?;
        }
        if buf.len() == size as usize {
            return Ok((header(&buf, mtime_ns), buf.len()));
        }
        if heic {
            let mut r = metadata::Metadata::new(&mut input, &buf, size);
            let info = metadata::heic(&buf, &mut r, mtime_ns);
            let result = r.finish(info)?;
            if result.0.is_some() {
                return Ok(result);
            }
            input.seek(io::SeekFrom::Start(buf.len() as u64))?;
        } else {
            let info = header(&buf, mtime_ns);
            if info.is_some() || format.is_none() {
                return Ok((info, buf.len()));
            }
            if format == Some(ImageFormat::Tiff) {
                let mut r = metadata::Metadata::new(&mut input, &buf, size);
                let info = metadata::tiff(&mut r, mtime_ns);
                return r.finish(info);
            }
        }
    }
    if heic {
        // Full-container fallback (e.g. meta comes after mdat). Never
        // multiply its large compressed buffers by the scanner pool size.
        static LARGE: Mutex<()> = Mutex::new(());
        let _slot = LARGE.lock().unwrap_or_else(|e| e.into_inner());
        let start = buf.len();
        buf.resize(size as usize, 0);
        input.read_exact(&mut buf[start..])?;
        return Ok((header(&buf, mtime_ns), buf.len()));
    }
    Ok((None, buf.len()))
}
