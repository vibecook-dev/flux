//! Run with a local, non-sensitive corpus in FLUX_PHOTO_BENCH.
//! File I/O is excluded. This measures codec work on already-resident bytes
//! with no client, HTTP, cache or resize reuse between requests.

use std::time::{Duration, Instant};

use flux_photo::{probe, render, Rendition};

#[test]
#[ignore = "requires local camera samples"]
fn camera_codec_costs() {
    let dir = std::env::var_os("FLUX_PHOTO_BENCH").expect("set FLUX_PHOTO_BENCH");
    let mut samples = 0;
    for entry in std::fs::read_dir(dir).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file()
            || !flux_core::is_photo_file(&entry.file_name().to_string_lossy())
        {
            continue;
        }
        samples += 1;
        let bytes = std::fs::read(entry.path()).unwrap();
        let size = bytes.len() as u64;
        let start = Instant::now();
        let (info, read) = probe(std::io::Cursor::new(&bytes[..]), size, 0).unwrap();
        let elapsed = start.elapsed();
        let Some(info) = info else {
            eprintln!("sample {samples}: unsupported, {size} bytes, read {read}");
            continue;
        };
        eprintln!(
            "sample {samples}: {} {}x{} exif={} orientation={} {size} bytes, read {read} in {elapsed:?}",
            info.format, info.width, info.height, info.from_exif, info.orientation
        );
        for kind in [Rendition::Thumb, Rendition::Preview] {
            let mut times = [Duration::ZERO; 5];
            let mut length = 0;
            for time in &mut times {
                let start = Instant::now();
                let result = render(&bytes, info.orientation, kind)
                    .unwrap_or_else(|| panic!("sample {samples}: {kind:?} decode failed"));
                *time = start.elapsed();
                length = result.len();
            }
            times.sort();
            eprintln!("  {kind:?}: median {:?}, {length} bytes", times[2]);
        }
    }
    assert!(samples > 0);
}
