//! Opt-in end-to-end check on a read-only local library. No listener,
//! outbound services, watch, or original download. The catalog and
//! derivatives live in a fresh temporary directory. Report totals only.
//! Set FLUX_PHOTO_EXPECT_VIDEOS to exercise both filters on a camera roll.
//! FLUX_PHOTO_ADD_CLIP=1 adds a generated video in its own temporary root
//! for a mixed timeline. FLUX_PHOTO_EXPECT still counts only still images.
mod common;

use std::collections::{BTreeMap, HashSet};
use std::io::Read;
use std::path::Path;
use std::time::{Duration, Instant};

use common::{get, scratch};
use flux_core::api::{CreateLibrary, Photo, PhotoFolderPage, PhotoMonth, PhotoPage};
use flux_core::LibraryKind;
use flux_scan::{Priority, ScanConfig, ScanMode, Scanner, ScannerOptions, StartupCatchUp};
use flux_server::{api::router, build_state, Config};

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "set FLUX_PHOTO_LIBRARY to a local, stable folder"]
async fn real_photo_library() {
    let root = std::env::var("FLUX_PHOTO_LIBRARY").expect("set FLUX_PHOTO_LIBRARY");
    let expected = std::env::var("FLUX_PHOTO_EXPECT")
        .ok()
        .map(|n| n.parse::<u64>().expect("FLUX_PHOTO_EXPECT must be a count"));
    let dir = scratch("photo-library");
    let expected_videos = std::env::var("FLUX_PHOTO_EXPECT_VIDEOS").ok().map(|n| {
        n.parse::<usize>()
            .expect("FLUX_PHOTO_EXPECT_VIDEOS must be a count")
    });
    let add_clip = std::env::var("FLUX_PHOTO_ADD_CLIP").as_deref() == Ok("1");
    let mixed = expected_videos.is_some() || add_clip;
    let mut roots = vec![root.clone()];
    if add_clip {
        let synthetic = dir.path().join("generated");
        let clip = flux_test_media::clip(flux_test_media::Clip::H264AacMp4)
            .expect("FFmpeg required to add a synthetic clip");
        flux_test_media::clone_file(&clip, &synthetic.join("Movie.mp4")).unwrap();
        roots.push(synthetic.to_string_lossy().into_owned());
    }
    let cfg = Config::for_tests(dir.path().join("data"));
    let (st, _) = build_state(cfg, Instant::now(), None).await.unwrap();
    let app = router(st.clone());
    let scanner = Scanner::with_options(
        st.catalog.clone(),
        ScanConfig::default(),
        ScannerOptions {
            startup: StartupCatchUp::Nothing,
            ..ScannerOptions::default()
        },
    );
    let lib = st
        .catalog
        .writer()
        .create_library(CreateLibrary {
            name: "Photos".into(),
            kind: if mixed {
                LibraryKind::PhotosVideos
            } else {
                LibraryKind::Photos
            },
            roots,
        })
        .await
        .unwrap()
        .id;
    let url = format!("/api/v1/libraries/{lib}/photos");
    for phase in ["import", "rescan"] {
        let start = Instant::now();
        let scan = scanner.scan_library(lib, ScanMode::Quick, Priority::Interactive);
        let done = scan.finished();
        tokio::pin!(done);
        let mut first = false;
        let mut discovered = false;
        let mut checked = false;
        let mut report = Instant::now();
        loop {
            tokio::select! {
                summary = &mut done => {
                    let s = summary.expect("scan");
                    println!(
                        "{phase} {} ms, {} candidates, {} unchanged, {} opened, {} bytes read, \
                         {} added, {} rejected, {} I/O errors, {} unread dirs, {} writes, \
                         {} ms diff, {} ms apply",
                        s.total_ms, s.media_files, s.unchanged, s.media_files_opened,
                        s.stages.read_bytes, s.added, s.not_media, s.probe_failures,
                        s.unread_dirs.len(), s.writer_commands, s.diff_ms, s.apply_ms,
                    );
                    // Program streams and other legacy clips use the normal
                    // FFprobe fallback. Still images must never go through it.
                    let videos = if mixed {
                        st.catalog.read(|c| {
                            let count: i64 = c.query_row("SELECT count(*) FROM file", [], |r| r.get(0))?;
                            Ok(count as u64)
                        }).await.unwrap()
                    } else {
                        0
                    };
                    println!("{phase}: {} FFprobe fallbacks, {videos} video files", s.ffprobe_fallbacks);
                    assert!(s.ffprobe_fallbacks <= videos);
                    assert!(s.unavailable_roots.is_empty());
                    assert_eq!(s.probe_failures, 0, "cannot read all photo headers");
                    assert!(s.unread_dirs.is_empty(), "incomplete directory walk");
                    if phase == "rescan" {
                        assert_eq!(s.ffprobe_fallbacks, 0);
                        assert_eq!((s.media_files_opened, s.writer_commands), (0, 0), "expected a stable library");
                    }
                    break;
                }
                _ = tokio::time::sleep(Duration::from_millis(if first || phase == "rescan" { 1000 } else { 100 })) => {
                    let status = scanner.status(lib);
                    if !first && phase == "import" {
                        let page: PhotoPage = serde_json::from_slice(&get(&app, &url).await.body).unwrap();
                        if let Some(photo) = page.photos.iter().find(|p| p.video.is_none()) {
                            println!("First nonempty page by {:?} (100 ms polling)", start.elapsed());
                            first = true;
                            let time = Instant::now();
                            let path = format!("/api/v1/photos/{}/thumb?v={}", photo.id, photo.version);
                            let thumb = get(&app, &path).await;
                            println!("First thumbnail by {:?}, service {:?}, pending {}, status {}",
                                start.elapsed(), time.elapsed(), photo.metadata_pending, thumb.status);
                            assert!(thumb.status.is_success(), "first thumbnail failed");
                        }
                    }
                    if phase == "import" && !discovered && status.files_total.is_some_and(|n| n > 0) {
                        discovered = true;
                        let response = get(&app, &format!("{url}/folders")).await;
                        let folders: PhotoFolderPage = serde_json::from_slice(&response.body).unwrap();
                        println!("Discovery complete by {:?}, {} candidates, {} covers on first page (1 s polling)",
                            start.elapsed(), status.files_total.unwrap(), folders.folders.len());
                    }
                    if phase == "import" && discovered && !checked && status.items_updated >= 96 {
                        checked = true;
                        let page: PhotoPage = serde_json::from_slice(&get(&app, &url).await.body).unwrap();
                        let ready = page.photos.iter().filter(|p| !p.metadata_pending).count();
                        println!("First 96 metadata updates by {:?}, {ready}/{} currently on first page checked (1 s polling)",
                            start.elapsed(), page.photos.len());
                    }
                    if report.elapsed() > Duration::from_secs(15) {
                        println!("{phase} {:?}, {} seen, {} probed", start.elapsed(), status.files_seen, status.files_probed);
                        report = Instant::now();
                    }
                }
            }
        }
    }
    let size = std::fs::metadata(st.catalog.path()).unwrap().len();
    let invalid = st
        .catalog
        .read(|c| {
            let mut q = c.prepare("SELECT rel_path FROM photo WHERE taken IS NULL LIMIT 1000")?;
            let rows = q.query_map([], |r| r.get::<_, String>(0))?;
            Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
        })
        .await
        .unwrap();
    if !invalid.is_empty() {
        let base = Path::new(&root).canonicalize().unwrap();
        let mut signatures = BTreeMap::new();
        for rel in invalid {
            let kind = base
                .join(rel)
                .canonicalize()
                .ok()
                .filter(|p| p.starts_with(&base))
                .and_then(|p| std::fs::File::open(p).ok())
                .and_then(|mut f| {
                    let mut head = [0u8; 32];
                    let n = f.read(&mut head).ok()?;
                    image::guess_format(&head[..n]).ok()
                });
            *signatures.entry(format!("{kind:?}")).or_insert(0usize) += 1;
        }
        println!("Rejected signatures (up to 1,000) {signatures:?}");
    }
    let months: Vec<PhotoMonth> =
        serde_json::from_slice(&get(&app, &format!("{url}/months")).await.body).unwrap();
    let total: u64 = months.iter().map(|m| m.count).sum();
    println!("{total} entries, {} months, {size} catalog bytes", months.len());
    assert!(total > 0);
    let mut filtered_videos = HashSet::new();
    let mut filtered_photos = HashSet::new();
    if mixed {
        for media in ["photos", "videos"] {
            let groups: Vec<PhotoMonth> =
                serde_json::from_slice(&get(&app, &format!("{url}/months?media={media}")).await.body)
                    .unwrap();
            let expected_count = groups.iter().map(|m| m.count).sum::<u64>();
            let mut cursor = String::new();
            let mut count = 0;
            let mut durations = vec![];
            loop {
                let target = format!("{url}?media={media}{cursor}");
                let start = Instant::now();
                let response = get(&app, &target).await;
                durations.push(start.elapsed());
                let page: PhotoPage = serde_json::from_slice(&response.body).unwrap();
                for p in page.photos {
                    assert_eq!(p.video.is_some(), media == "videos");
                    if p.video.is_some() {
                        assert!(filtered_videos.insert(p.id));
                    } else {
                        assert!(filtered_photos.insert(p.id));
                    }
                    count += 1;
                }
                if let Some(c) = page.older {
                    cursor = format!("&cursor={c}");
                } else {
                    break;
                }
            }
            assert_eq!(count, expected_count);
            durations.sort();
            println!(
                "{media} filter: {count} entries, {} pages, median {:?}, p95 {:?}",
                durations.len(),
                durations[durations.len() / 2],
                durations[durations.len() * 95 / 100]
            );
        }
        if let Some(expected) = expected_videos {
            assert_eq!(filtered_videos.len(), expected + usize::from(add_clip));
        } else {
            assert!(!filtered_videos.is_empty());
        }
        let mut cursor = String::new();
        let mut videos = HashSet::new();
        loop {
            let groups: PhotoFolderPage = serde_json::from_slice(
                &get(&app, &format!("{url}/folders?media=videos{cursor}"))
                    .await
                    .body,
            )
            .unwrap();
            for f in groups.folders {
                assert!(f.cover.video.is_some());
                let mut c = String::new();
                loop {
                    let path = format!("{url}?media=videos&folder={}{c}", f.id);
                    let page: PhotoPage = serde_json::from_slice(&get(&app, &path).await.body).unwrap();
                    for p in page.photos {
                        assert!(p.video.is_some() && videos.insert(p.id));
                    }
                    if let Some(next) = page.older {
                        c = format!("&cursor={next}");
                    } else {
                        break;
                    }
                }
            }
            if let Some(next) = groups.next {
                cursor = format!("&cursor={next}");
            } else {
                break;
            }
        }
        assert_eq!(filtered_videos, videos);
        // Compare the new ranged views against the independent, cursor-
        // paged timeline without logging a single filename or image.
        let browser = format!("/api/v1/libraries/{lib}/media");
        for (media, expected) in [
            ("all", total),
            ("photos", filtered_photos.len() as u64),
            ("videos", filtered_videos.len() as u64),
        ] {
            let tree: flux_core::api::MediaPage =
                serde_json::from_slice(&get(&app, &format!("{browser}?media={media}&folder=")).await.body)
                    .unwrap();
            let folders = tree.directory.unwrap().folders;
            assert_eq!(
                tree.total + folders.iter().map(|f| f.item_count).sum::<u64>(),
                expected
            );
            for sort in [
                "title",
                "-title",
                "-year",
                "year",
                "-added",
                "-duration",
                "duration",
                "colour",
            ] {
                let mut times = Vec::new();
                for offset in [0, expected / 2, expected.saturating_sub(96)] {
                    let path = format!("{browser}?media={media}&sort={sort}&offset={offset}");
                    let start = Instant::now();
                    let response = get(&app, &path).await;
                    times.push(start.elapsed());
                    let page: flux_core::api::MediaPage = serde_json::from_slice(&response.body).unwrap();
                    assert_eq!(page.total, expected);
                    assert_eq!(page.items.len() as u64, (expected - offset).min(96));
                    assert!(page.items.iter().all(|e| {
                        if e.photo.video.is_some() {
                            media != "photos" && filtered_videos.contains(&e.photo.id)
                        } else {
                            media != "videos" && filtered_photos.contains(&e.photo.id)
                        }
                    }));
                }
                println!("Browser {media} {sort} first, middle, last: {times:?}");
            }
        }
        let mut seen = HashSet::new();
        for offset in (0..total).step_by(240) {
            let page: flux_core::api::MediaPage = serde_json::from_slice(
                &get(&app, &format!("{browser}?sort=title&offset={offset}&limit=240"))
                    .await
                    .body,
            )
            .unwrap();
            for entry in page.items {
                assert!(seen.insert(entry.photo.id));
            }
        }
        assert_eq!(seen.len() as u64, total);
        println!("Wall: {} unique entries in filename order", seen.len());
    }
    if let Some(expected) = expected {
        assert_eq!(
            total - filtered_videos.len() as u64,
            expected,
            "unexpected number of visible photos"
        );
    }
    let mut queries = vec![
        ("Month list", format!("{url}/months")),
        (
            "Mid-calendar jump",
            format!("{url}?month={}", months[months.len() / 2].month),
        ),
        ("Folder list", format!("{url}/folders")),
        (
            "Folder search, full negative",
            format!("{url}/folders?q=flux-benchmark-absent"),
        ),
    ];
    if mixed {
        queries.push(("Videos", format!("{url}?media=videos")));
        queries.push(("Video folders", format!("{url}/folders?media=videos")));
    }
    for (label, query) in queries {
        let mut times = Vec::new();
        for _ in 0..50 {
            let now = Instant::now();
            assert!(get(&app, &query).await.status.is_success());
            times.push(now.elapsed());
        }
        times.sort();
        println!("{label} median {:?}, p95 {:?}", times[25], times[47]);
    }
    let mut seen = HashSet::new();
    let mut cursor = None;
    let mut counts = BTreeMap::new();
    let mut samples: BTreeMap<String, Vec<Photo>> = BTreeMap::new();
    let mut newest = Vec::new();
    let mut times = Vec::new();
    let mut exif = 0;
    let mut prev = (i64::MAX, i64::MAX);
    loop {
        let query = match cursor {
            Some(c) => format!("{url}?cursor={c}"),
            None => url.clone(),
        };
        let start = Instant::now();
        let response = get(&app, &query).await;
        times.push(start.elapsed());
        let page: PhotoPage = serde_json::from_slice(&response.body).unwrap();
        assert!(page.photos.len() <= 96);
        for p in page.photos {
            assert!(p.available && !p.metadata_pending && seen.insert(p.id));
            assert!((p.taken, p.id) < prev);
            prev = (p.taken, p.id);
            *counts.entry(p.format.clone()).or_insert(0_u64) += 1;
            if p.video.is_some() {
                assert!(filtered_videos.remove(&p.id));
                continue;
            }
            if mixed {
                assert!(filtered_photos.remove(&p.id));
            }
            exif += u64::from(p.from_exif);
            if newest.len() < 48 {
                newest.push(p.clone());
            }
            let sample = samples.entry(p.format.clone()).or_default();
            if sample.len() < 10 {
                sample.push(p);
            }
        }
        cursor = page.older;
        if cursor.is_none() {
            break;
        }
    }
    times.sort();
    println!(
        "Timeline: {} pages, median {:?}, p95 {:?}, formats {counts:?}, {exif} camera dates",
        times.len(),
        times[times.len() / 2],
        times[times.len() * 95 / 100]
    );
    assert_eq!(seen.len() as u64, total);
    assert!(filtered_videos.is_empty());
    assert!(filtered_photos.is_empty());
    let mut folders = 0;
    let mut via_folders = 0;
    let mut next = String::new();
    loop {
        let page: PhotoFolderPage =
            serde_json::from_slice(&get(&app, &format!("{url}/folders{next}")).await.body).unwrap();
        for f in page.folders {
            folders += 1;
            via_folders += f.count;
            assert!(seen.contains(&f.cover.id));
            let mut cursor = String::new();
            let mut n = 0;
            loop {
                let path = format!("{url}?folder={}&limit=240{cursor}", f.id);
                let group: PhotoPage = serde_json::from_slice(&get(&app, &path).await.body).unwrap();
                if n == 0 {
                    assert_eq!(group.photos[0].id, f.cover.id);
                }
                for p in group.photos {
                    assert!(seen.remove(&p.id));
                    n += 1;
                }
                if let Some(c) = group.older {
                    cursor = format!("&cursor={c}");
                } else {
                    break;
                }
            }
            assert_eq!(n, f.count);
        }
        if let Some(c) = page.next {
            next = format!("?cursor={c}");
        } else {
            break;
        }
    }
    println!("{folders} folders, {via_folders} entries reached through folders");
    assert_eq!(total, via_folders);
    assert!(seen.is_empty());
    let mut failed = 0;
    for kind in ["thumb", "thumb", "preview"] {
        let photos = if kind == "thumb" {
            newest.clone()
        } else {
            samples.values().flatten().cloned().collect()
        };
        let mut jobs = tokio::task::JoinSet::new();
        let start = Instant::now();
        for photo in photos {
            let r = app.clone();
            jobs.spawn(async move {
                let path = format!("/api/v1/photos/{}/{kind}?v={}", photo.id, photo.version);
                let result = get(&r, &path).await;
                (result.status, result.body)
            });
        }
        let mut images = Vec::new();
        let mut first = None;
        while let Some(result) = jobs.join_next().await {
            let (status, bytes) = result.unwrap();
            if status.is_success() {
                first.get_or_insert_with(|| start.elapsed());
                images.push(bytes);
            } else {
                failed += 1;
            }
        }
        println!(
            "{kind}: {} images in {:?}, first {first:?}, {} bytes",
            images.len(),
            start.elapsed(),
            images.iter().map(|b| b.len()).sum::<usize>()
        );
        for data in images {
            let img = image::load_from_memory(&data).unwrap();
            assert!(img.width().max(img.height()) <= if kind == "thumb" { 384 } else { 2048 });
        }
    }
    scanner.shutdown(Duration::from_secs(5));
    st.shutdown.cancel();
    assert_eq!(failed, 0);
}
