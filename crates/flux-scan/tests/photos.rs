mod support;

use flux_catalog::{photos, read};
use flux_core::LibraryKind;
use flux_scan::Priority;
use support::*;

const JPEG: &[u8] = include_bytes!("../../flux-photo/tests/rotated.jpg");
const HEIC: &[u8] = include_bytes!("../../flux-photo/tests/blue.heic");

#[test]
fn combined_walk_lists_once_indexes_both_and_handles_watcher_moves_and_removal() {
    use flux_core::api::PhotoFilter;
    use flux_scan::{ScannerOptions, StartupCatchUp};
    use mille_core::{ReadHook, ReadKind, ReadProgress};
    use std::sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    };

    struct Lists(AtomicUsize);
    impl ReadHook for Lists {
        fn before_read(&self, kind: ReadKind, _path: &std::path::Path, _: &ReadProgress) {
            if kind == ReadKind::ListDir {
                self.0.fetch_add(1, Ordering::Relaxed);
            }
        }
    }
    let Some(src) = flux_test_media::clip(flux_test_media::Clip::H264AacMp4) else {
        return;
    };
    let tmp = Scratch::new("camera-roll");
    let root = tmp.path("Phone");
    let trip = root.join("Trip");
    std::fs::create_dir_all(&trip).unwrap();
    let mut clip = std::fs::read(src).unwrap();
    let mvhd = clip.windows(4).position(|b| b == b"mvhd").unwrap();
    assert_eq!(clip[mvhd + 4], 0);
    clip[mvhd + 8..mvhd + 12].copy_from_slice(&(2_082_844_800u32 + 1_706_745_600).to_be_bytes());
    std::fs::write(trip.join("IMG_0001.MOV"), clip).unwrap();
    for i in 0..320 {
        std::fs::write(trip.join(format!("IMG_{i:04}.jpg")), JPEG).unwrap();
    }
    let cat = open_catalog(&tmp.dir);
    let (lib, rid) = add_library(&cat, "Camera", LibraryKind::PhotosVideos, &root);
    let lists = Arc::new(Lists(AtomicUsize::new(0)));
    let s = scanner_with(
        &cat,
        config(),
        ScannerOptions {
            startup: StartupCatchUp::Nothing,
            read_hook: Some(lists.clone()),
            ..Default::default()
        },
    );
    let first = scan(&s, lib);
    assert_eq!((first.added, first.media_files), (321, 321), "{first:?}");
    assert_eq!(lists.0.load(Ordering::Relaxed), 2, "one listing per directory");
    assert_eq!(snapshot(&cat, rid).len(), 1);
    let check = |total, clip: Option<&str>| {
        cat.read_blocking(|c| {
            assert_eq!(read::library(c, lib)?.unwrap().item_count, total);
            let page = photos::page(c, lib, None, None, 96)?;
            assert!(!page.photos.iter().any(|p| p.metadata_pending));
            let videos = photos::filtered_page(c, lib, None, None, 96, PhotoFilter::Videos)?;
            assert_eq!(videos.photos.first().map(|p| p.name.as_str()), clip);
            if clip.is_some() {
                let p = &page.photos[0];
                assert_eq!(p.taken, 20240201000000);
                let v = p.video.as_ref().unwrap();
                assert!(v.from_container && v.duration_ms.is_some());
                assert_eq!(videos.photos, std::slice::from_ref(p));
            }
            Ok(())
        })
        .unwrap()
    };
    check(321, Some("IMG_0001.MOV"));
    let again = scan(&s, lib);
    assert_eq!(
        (again.unchanged, again.media_files_opened, again.writer_commands),
        (321, 0, 0),
        "{again:?}"
    );
    std::fs::write(root.join("new.jpg"), JPEG).unwrap();
    assert_eq!(
        s.scan_dirs(lib, vec![root], Priority::Watcher)
            .wait()
            .unwrap()
            .added,
        1
    );
    check(322, Some("IMG_0001.MOV"));
    std::fs::rename(trip.join("IMG_0001.MOV"), trip.join("Moved.mov")).unwrap();
    std::fs::remove_file(trip.join("IMG_0001.jpg")).unwrap();
    s.scan_dirs(lib, vec![trip.clone()], Priority::Watcher)
        .wait()
        .unwrap();
    check(321, Some("Moved.mov"));
    std::fs::remove_file(trip.join("Moved.mov")).unwrap();
    s.scan_dirs(lib, vec![trip], Priority::Watcher).wait().unwrap();
    check(320, None);
}

#[test]
fn legacy_video_fallbacks_do_not_probe_images_or_repeat_on_rescan() {
    use flux_core::api::PhotoFilter;
    let Some(src) = flux_test_media::clip(flux_test_media::Clip::Mpeg1Mp2Ps) else {
        return;
    };
    let Some(ffprobe) = flux_test_media::ffprobe() else {
        return;
    };
    let tmp = Scratch::new("camera-mpg");
    let root = tmp.path("Camera");
    std::fs::create_dir_all(&root).unwrap();
    for name in ["Beach.mpg", "Trip.MPG"] {
        flux_test_media::clone_file(&src, &root.join(name)).unwrap();
    }
    for i in 0..120 {
        std::fs::write(root.join(format!("IMG_{i}.jpg")), JPEG).unwrap();
    }
    let cat = open_catalog(&tmp.dir);
    let (lib, _) = add_library(&cat, "Camera", LibraryKind::PhotosVideos, &root);
    let s = scanner_with(
        &cat,
        flux_scan::ScanConfig { ffprobe, ..config() },
        flux_scan::ScannerOptions {
            startup: flux_scan::StartupCatchUp::Nothing,
            ..Default::default()
        },
    );
    let first = scan(&s, lib);
    assert_eq!(
        (first.added, first.ffprobe_fallbacks, first.probe_failures),
        (122, 2, 0)
    );
    cat.read_blocking(|c| {
        let clips = photos::filtered_page(c, lib, None, None, 96, PhotoFilter::Videos)?;
        assert_eq!(clips.photos.len(), 2);
        for clip in clips.photos {
            assert_eq!(clip.format, "mpg");
            let video = clip.video.unwrap();
            assert!(video.duration_ms.unwrap() > 0);
            assert!(!video.from_container);
        }
        Ok(())
    })
    .unwrap();
    let again = scan(&s, lib);
    assert_eq!(
        (
            again.unchanged,
            again.ffprobe_fallbacks,
            again.media_files_opened,
            again.writer_commands
        ),
        (122, 0, 0, 0)
    );
}

#[test]
fn photo_walk_retries_a_transient_stall_respecting_ancestor_rules_and_preserves_unread_rows() {
    use flux_scan::{ScanConfig, ScannerOptions, StartupCatchUp};
    use mille_core::{ReadHook, ReadKind, ReadProgress};
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;
    use std::time::Duration;

    struct Stall {
        root: PathBuf,
        stall_once: AtomicBool,
        released: AtomicBool,
    }
    impl ReadHook for Stall {
        fn before_read(&self, kind: ReadKind, path: &Path, p: &ReadProgress) {
            if kind != ReadKind::ListDir || path == self.root {
                return;
            }
            if self.stall_once.swap(false, Ordering::SeqCst) {
                // First child stalls. The second is slow but making progress.
                std::thread::sleep(Duration::from_millis(350));
                self.released.store(true, Ordering::SeqCst);
            } else {
                while !self.released.load(Ordering::SeqCst) {
                    p.tick();
                    std::thread::sleep(Duration::from_millis(5));
                }
            }
        }
    }

    let tmp = Scratch::new("photos-stall");
    let root = tmp.path("Camera");
    for name in ["A", "B"] {
        std::fs::create_dir_all(root.join(name)).unwrap();
        std::fs::write(root.join(name).join("keep.jpg"), JPEG).unwrap();
        std::fs::write(root.join(name).join("skip.jpg"), JPEG).unwrap();
    }
    std::fs::write(root.join(".plexignore"), b"skip.jpg\n").unwrap();
    let cat = open_catalog(&tmp.dir);
    let (lib, _) = add_library(&cat, "Camera", LibraryKind::Photos, &root);
    let delayed = || {
        scanner_with(
            &cat,
            ScanConfig {
                slow_concurrency: 1,
                ssd_concurrency: 1,
                first_response: Duration::from_millis(150),
                stall: Duration::from_millis(150),
                ..config()
            },
            ScannerOptions {
                startup: StartupCatchUp::Nothing,
                read_hook: Some(Arc::new(Stall {
                    root: root.clone(),
                    stall_once: AtomicBool::new(true),
                    released: AtomicBool::new(false),
                })),
                ..ScannerOptions::default()
            },
        )
    };
    let first = scan(&delayed(), lib);
    assert!(first.unread_dirs.is_empty(), "{first:?}");
    assert_eq!((first.added, first.media_files), (2, 2));
    // The only child left is still stuck when the pass ends. Keep its row.
    std::fs::remove_dir_all(root.join("B")).unwrap();
    let second = scan(&delayed(), lib);
    assert_eq!((second.missing, second.unread_dirs.len()), (1, 1));
    assert_eq!(scan(&scanner(&cat), lib).unchanged, 1);
}

#[test]
fn photo_diffs_are_isolated_and_warm_scans_do_no_file_io_or_writes() {
    let tmp = Scratch::new("photos");
    let root = tmp.path("Camera");
    std::fs::create_dir_all(root.join("Trip")).unwrap();
    for (name, bytes) in [
        ("a.JPG", JPEG),
        ("Trip/a.HEIC", HEIC),
        ("clip.mov", JPEG),
        (".hidden.jpg", JPEG),
        ("excluded.jpg", JPEG),
        ("broken.jpg", &b"not a photo"[..]),
        (".ignore", &b"excluded.jpg\n"[..]),
    ] {
        std::fs::write(root.join(name), bytes).unwrap();
    }
    let cat = open_catalog(&tmp.dir);
    let (lib, rid) = add_library(&cat, "Camera", LibraryKind::Photos, &root);
    let s = scanner(&cat);
    let first = scan(&s, lib);
    assert_eq!(
        (first.added, first.not_media, first.ffprobe_fallbacks),
        (2, 1, 0),
        "{first:?}"
    );
    assert!(snapshot(&cat, rid).is_empty());
    let before = writer_commands(&cat);
    let second = scan(&s, lib);
    assert_eq!(
        (second.unchanged, second.media_files_opened),
        (3, 0),
        "{second:?}"
    );
    assert_eq!(writer_commands(&cat), before);
    std::fs::write(root.join("a.JPG"), HEIC).unwrap();
    std::fs::write(root.join("Trip/second.jpeg"), JPEG).unwrap();
    std::fs::remove_file(root.join("Trip/a.HEIC")).unwrap();
    let changed = s
        .scan_dirs(lib, vec![root.join("Trip")], Priority::Watcher)
        .wait()
        .unwrap();
    assert_eq!(
        (changed.added, changed.missing, changed.media_files_opened),
        (1, 1, 1),
        "{changed:?}"
    );
    let third = scan(&s, lib);
    assert_eq!((third.changed, third.media_files_opened), (1, 1), "{third:?}");
    cat.read_blocking(|c| {
        let page = photos::page(c, lib, None, None, 10)?;
        assert_eq!(page.photos.len(), 2);
        assert_eq!(
            page.photos.iter().find(|i| i.name == "a.JPG").unwrap().format,
            "heic"
        );
        assert_eq!(read::library(c, lib)?.unwrap().item_count, 2);
        for table in ["item", "asset", "file", "job"] {
            assert_eq!(
                c.query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |r| r
                    .get::<_, i64>(0))?,
                0
            );
        }
        Ok(())
    })
    .unwrap();
    std::fs::rename(&root, tmp.path("offline")).unwrap();
    let _ = scan(&s, lib);
    let page = cat
        .read_blocking(|c| photos::page(c, lib, None, None, 10))
        .unwrap();
    assert_eq!(page.photos.len(), 2);
    assert!(page.photos.iter().all(|p| !p.available));
    let gaps = cat
        .read_blocking(|c| flux_catalog::agent_read::gaps(c, Some(lib)))
        .unwrap();
    assert_eq!(gaps[0].gaps.offline, Some(2));
    std::fs::rename(tmp.path("offline"), &root).unwrap();
    assert_eq!(scan(&s, lib).unchanged, 3);
    assert!(cat
        .read_blocking(|c| photos::page(c, lib, None, None, 10))
        .unwrap()
        .photos
        .iter()
        .all(|p| p.available));
}

#[test]
fn live_watcher_refreshes_photos_on_create_rename_rules_and_delete() {
    use std::time::Duration;
    let tmp = Scratch::new("photo-live");
    let root = tmp.path("Pictures");
    std::fs::create_dir_all(root.join("Trips")).unwrap();
    let cat = open_catalog(&tmp.dir);
    let (lib, _) = add_library(&cat, "Pictures", LibraryKind::Photos, &root);
    let s = scanner(&cat);
    scan(&s, lib);
    s.watch(lib).unwrap();
    std::thread::sleep(Duration::from_millis(300));
    let wait = |expected: Option<&str>| {
        eventually(Duration::from_secs(15), || {
            let page = cat
                .read_blocking(|c| photos::page(c, lib, None, None, 3))
                .unwrap();
            page.photos
                .iter()
                .map(|p| p.name.as_str())
                .eq(expected)
                .then_some(())
        })
        .unwrap_or_else(|| panic!("watcher did not reach {expected:?}"));
    };
    let file = root.join("Trips/one.jpg");
    let renamed = root.join("Trips/two.jpeg");
    std::fs::write(&file, JPEG).unwrap();
    wait(Some("one.jpg"));
    std::fs::rename(&file, &renamed).unwrap();
    wait(Some("two.jpeg"));
    let rules = root.join(".ignore");
    std::fs::write(&rules, "Trips/\n").unwrap();
    wait(None);
    std::fs::remove_file(rules).unwrap();
    wait(Some("two.jpeg"));
    std::fs::remove_file(renamed).unwrap();
    wait(None);
    s.unwatch(lib);
}

#[test]
fn bulk_discovery_finishes_headers_and_resumes_interrupted_imports() {
    let tmp = Scratch::new("photo-bulk");
    let root = tmp.path("Pictures");
    std::fs::create_dir_all(&root).unwrap();
    for n in 0..555 {
        std::fs::write(root.join(format!("{n}.jpg")), JPEG).unwrap();
    }
    std::fs::write(root.join("invalid.jpg"), b"not really a jpeg").unwrap();
    let cat = open_catalog(&tmp.dir);
    let (lib, rid) = add_library(&cat, "Pictures", LibraryKind::Photos, &root);
    // Simulate a shutdown between directory discovery and the first header.
    let handle = std::fs::File::open(root.join("0.jpg")).unwrap();
    let fid = flux_core::file_id::FileId::of_file(&handle).unwrap();
    let file = handle.metadata().unwrap();
    let stamp = flux_core::file_id::mtime_ns(&file);
    cat.writer()
        .apply_photos(
            rid,
            vec![photos::Update {
                file: photos::Stamp {
                    rel_path: "0.jpg".into(),
                    size: file.len(),
                    mtime_ns: stamp,
                    dev: fid.dev,
                    ino: fid.ino,
                },
                previous: None,
                info: flux_photo::provisional("0.jpg", file.len(), stamp),
            }],
            vec![],
        )
        .wait()
        .unwrap();
    let s = scanner(&cat);
    let first = scan(&s, lib);
    assert_eq!(
        (first.media_files, first.media_files_opened, first.not_media),
        (556, 556, 1)
    );
    cat.read_blocking(|c| {
        assert!(photos::pending(c, rid, 0, 100)?.is_empty());
        assert_eq!(
            photos::months(c, lib)?,
            [flux_core::api::PhotoMonth {
                month: 202002,
                count: 555
            }]
        );
        assert_eq!(photos::folders(c, lib, None, "", 10)?.folders[0].count, 555);
        assert!(photos::page(c, lib, None, None, 96)?
            .photos
            .iter()
            .all(|p| !p.metadata_pending && p.from_exif));
        Ok(())
    })
    .unwrap();
    let again = scan(&s, lib);
    assert_eq!(
        (again.unchanged, again.media_files_opened, again.writer_commands),
        (556, 0, 0)
    );
}

#[test]
fn all_photo_roots_are_listed_before_the_first_bulk_header_pass() {
    use flux_core::api::{CreateLibrary, Event};
    let tmp = Scratch::new("photo-multiple");
    let cat = open_catalog(&tmp.dir);
    let mut roots = Vec::new();
    for dir in ["one", "two"] {
        let root = tmp.path(dir);
        std::fs::create_dir_all(&root).unwrap();
        for i in 0..24 {
            std::fs::write(root.join(format!("{i}.jpg")), JPEG).unwrap();
        }
        roots.push(root.to_string_lossy().into_owned());
    }
    let lib = cat
        .writer()
        .create_library(CreateLibrary {
            name: "Camera".into(),
            kind: LibraryKind::Photos,
            roots,
        })
        .wait()
        .unwrap();
    let s = scanner(&cat);
    let mut rx = s.subscribe();
    let done = scan(&s, lib.id);
    assert_eq!((done.added, done.media_files_opened), (48, 48));
    let mut early = false;
    while let Ok(event) = rx.try_recv() {
        if let Event::ScanProgress { status, .. } = event {
            if status.files_total == Some(48) && status.items_added == 48 && status.files_probed == 0 {
                early = true;
            }
        }
    }
    assert!(early, "both folders must be browsable before reading headers");
    cat.read_blocking(|c| {
        let f = photos::folders(c, lib.id, None, "", 10)?;
        assert_eq!(f.folders.len(), 2);
        assert_eq!(photos::folders(c, lib.id, None, "ONE", 10)?.folders.len(), 1);
        Ok(())
    })
    .unwrap();
}

#[test]
fn watcher_at_parent_preserves_known_subtrees_and_walks_new_ones() {
    let tmp = Scratch::new("photo-watcher");
    let root = tmp.path("Pictures");
    std::fs::create_dir_all(root.join("2024")).unwrap();
    std::fs::write(root.join("2024/one.jpg"), JPEG).unwrap();
    std::fs::write(root.join("two.jpg"), JPEG).unwrap();
    let cat = open_catalog(&tmp.dir);
    let (lib, _) = add_library(&cat, "Pictures", LibraryKind::Photos, &root);
    let s = scanner(&cat);
    assert_eq!(scan(&s, lib).added, 2);
    std::fs::create_dir_all(root.join("2025")).unwrap();
    std::fs::write(root.join("2025/three.jpg"), JPEG).unwrap();
    std::fs::remove_file(root.join("two.jpg")).unwrap();
    let change = s.scan_dirs(lib, vec![root], Priority::Watcher).wait().unwrap();
    assert_eq!(
        (change.media_files, change.added, change.missing),
        (1, 1, 1),
        "{change:?}"
    );
    assert_eq!(scan(&s, lib).unchanged, 2);
}

#[cfg(unix)]
#[test]
fn empty_photo_mounts_are_unread_but_empty_local_directories_are_deletions() {
    let tmp = Scratch::new("photos-unmounted");
    let root = tmp.path("Camera");
    for dir in ["local", "disk/one", "disk/two"] {
        std::fs::create_dir_all(root.join(dir)).unwrap();
        std::fs::write(root.join(dir).join("one.jpg"), JPEG).unwrap();
    }
    let cat = open_catalog(&tmp.dir);
    let (lib, _) = add_library(&cat, "Camera", LibraryKind::Photos, &root);
    let s = scanner(&cat);
    assert_eq!(scan(&s, lib).added, 3);
    // Simulate a volume mounted at disk, without needing mount privileges.
    cat.writer()
        .exec(|c| {
            c.execute("UPDATE photo SET dev=dev+4242 WHERE rel_path LIKE 'disk/%'", [])?;
            Ok(())
        })
        .wait()
        .unwrap();
    let disk = root.join("disk");
    let parked = tmp.path("unmounted");
    std::fs::rename(&disk, &parked).unwrap();
    std::fs::create_dir(&disk).unwrap();
    std::fs::remove_file(root.join("local/one.jpg")).unwrap();
    let changes = scan(&s, lib);
    assert_eq!(
        (changes.missing, changes.unread_dirs.len()),
        (1, 1),
        "{changes:?}"
    );
    let partial = s
        .scan_dirs(lib, vec![disk.clone()], Priority::Watcher)
        .wait()
        .unwrap();
    assert_eq!(
        (partial.missing, partial.unread_dirs.len()),
        (0, 1),
        "{partial:?}"
    );
    std::fs::remove_dir(&disk).unwrap();
    std::fs::rename(parked, disk).unwrap();
    let back = scan(&s, lib);
    assert_eq!((back.added, back.changed, back.missing), (0, 2, 0));
}

#[cfg(unix)]
#[test]
fn photo_symlinks_are_not_followed_even_in_watcher_batches() {
    let tmp = Scratch::new("photo-links");
    let root = tmp.path("Pictures");
    let other = tmp.path("private");
    std::fs::create_dir_all(&root).unwrap();
    std::fs::create_dir_all(&other).unwrap();
    std::fs::write(other.join("one.jpg"), JPEG).unwrap();
    std::os::unix::fs::symlink(other.join("one.jpg"), root.join("one.jpg")).unwrap();
    std::os::unix::fs::symlink(other, root.join("sub")).unwrap();
    let cat = open_catalog(&tmp.dir);
    let (lib, _) = add_library(&cat, "Pictures", LibraryKind::Photos, &root);
    let s = scanner(&cat);
    assert_eq!(scan(&s, lib).added, 0);
    assert_eq!(
        s.scan_dirs(lib, vec![root.join("sub")], Priority::Watcher)
            .wait()
            .unwrap()
            .added,
        0
    );
}
