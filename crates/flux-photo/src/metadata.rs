//! Seek over large pixel payloads. A small in-memory prefix serves the
//! common case without extra disk requests. Metadata may live at the end
//! of WebP, TIFF or HEIF, so limiting the *position* would reject real files.
use std::io::{self, BufReader, Cursor, Read, Seek, SeekFrom};

use heifer_isobmff::boxes::Property;
use heifer_isobmff::HeifFile;
use image::{ImageDecoder, ImageFormat, ImageReader};
use image_webp::WebPDecoder;

use crate::{dimensions, facts, PhotoInfo};

const BUDGET: usize = 1024 * 1024;

pub(super) struct Metadata<'a, R> {
    input: &'a mut R,
    prefix: Cursor<&'a [u8]>,
    size: u64,
    read: usize,
    error: Option<io::Error>,
}

impl<'a, R: Read + Seek> Metadata<'a, R> {
    pub fn new(input: &'a mut R, head: &'a [u8], size: u64) -> Self {
        Self {
            input,
            prefix: Cursor::new(head),
            size,
            read: head.len(),
            error: None,
        }
    }

    // Distinguish actual disk failures (retry on the next scan) from
    // malformed headers (remember until the file changes).
    pub fn finish(self, result: Option<PhotoInfo>) -> io::Result<(Option<PhotoInfo>, usize)> {
        if let Some(e) = self.error {
            return Err(e);
        }
        Ok((result, self.read))
    }
}

impl<R: Read + Seek> Read for Metadata<'_, R> {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let pos = self.prefix.position();
        if pos < self.prefix.get_ref().len() as u64 {
            return self.prefix.read(out);
        }
        let n = out
            .len()
            .min(self.size.saturating_sub(pos) as usize)
            .min(BUDGET - self.read);
        if n == 0 {
            return Ok(0);
        }
        if let Err(e) = self
            .input
            .seek(SeekFrom::Start(pos))
            .and_then(|_| self.input.read_exact(&mut out[..n]))
        {
            self.error = Some(io::Error::from(e.kind()));
            return Err(e);
        }
        self.prefix.set_position(pos + n as u64);
        self.read += n;
        Ok(n)
    }
}

impl<R: Read + Seek> Seek for Metadata<'_, R> {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        match pos {
            SeekFrom::End(n) => {
                let pos = self
                    .size
                    .checked_add_signed(n)
                    .ok_or(io::ErrorKind::InvalidInput)?;
                self.prefix.seek(SeekFrom::Start(pos))
            }
            pos => self.prefix.seek(pos),
        }
    }
}

pub(super) fn webp<R: Read + Seek>(input: R, mtime_ns: i64) -> Option<PhotoInfo> {
    let mut decoder = WebPDecoder::new(BufReader::new(input)).ok()?;
    decoder.set_memory_limit(BUDGET / 2);
    let size = decoder.dimensions();
    let tags = decoder.exif_metadata().ok().flatten().and_then(|mut raw| {
        if raw.starts_with(b"Exif\0\0") {
            raw.drain(..6);
        }
        exif::Reader::new().read_raw(raw).ok()
    });
    facts("webp", size, tags, false, mtime_ns)
}

pub(super) fn tiff<R: Read + Seek>(input: R, mtime_ns: i64) -> Option<PhotoInfo> {
    let mut decoder = ImageReader::with_format(BufReader::new(input), ImageFormat::Tiff)
        .into_decoder()
        .ok()?;
    let (mut width, mut height) = decoder.dimensions();
    let orientation = decoder.orientation().ok()?.to_exif();
    if orientation >= 5 {
        std::mem::swap(&mut width, &mut height);
    }
    let mut info = facts("tiff", (width, height), None, false, mtime_ns)?;
    info.orientation = orientation;
    Some(info)
}

/// Images normally put ftyp + meta first. Parse the primary item's properties
/// from that prefix. For uncommon layouts fall back to the full HEIC decoder.
/// The Exif reader follows iloc offsets without reading the mdat payload.
pub(super) fn heic<R: Read + Seek>(head: &[u8], input: R, mtime_ns: i64) -> Option<PhotoInfo> {
    let file = HeifFile::parse(head).ok()?;
    let primary = file.primary_item().ok()?;
    let coded = match &primary.item_type.0 {
        b"hvc1" | b"hev1" => primary.id,
        b"grid" => *file.referenced_items(primary.id, b"dimg").first()?,
        _ => return None,
    };
    file.hevc_config(coded).ok()??;
    let (mut w, mut h) = file.image_size(primary.id).ok()??;
    dimensions(w, h)?;
    for property in file.item_properties(primary.id).ok()? {
        match property {
            Property::Rotation(turns) if turns % 2 != 0 => std::mem::swap(&mut w, &mut h),
            Property::CleanAperture { width, height, .. } => {
                w = width.0.checked_div(width.1)?.min(w);
                h = height.0.checked_div(height.1)?.min(h);
            }
            _ => {}
        }
    }
    let tags = exif::Reader::new()
        .read_from_container(&mut BufReader::new(input))
        .ok();
    facts("heic", (w, h), tags, true, mtime_ns)
}
