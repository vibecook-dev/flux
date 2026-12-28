mod common;

use common::{env, movie, seed, upsert, with_duration, Env};
use flux_catalog::{
    photos::{self, Stamp, Update},
    read,
};
use flux_core::api::PhotoFilter;
use flux_core::{LibraryKind, PhotoInfo};
use std::time::Instant;

fn photo(i: usize, taken: i64) -> Update {
    Update {
        file: Stamp {
            rel_path: format!("Family/{:04}/IMG_{i:07}.jpg", i / 1000),
            size: 3_500_000,
            mtime_ns: 1_700_000_000_000_000_000,
            dev: 1,
            ino: i as u64 + 1,
        },
        previous: None,
        info: Some(PhotoInfo {
            pending: false,
            width: 4032,
            height: 3024,
            format: "jpeg",
            orientation: 1,
            taken,
            from_exif: true,
        }),
    }
}

const DATE: i64 = 20240704130000;

#[test]
fn mixed_views_order_the_entire_result_before_windowing_and_browse_the_tree() {
    use flux_core::api::{MediaParams, MediaShow, MediaSort::*};
    let e = env(LibraryKind::PhotosVideos);
    let lib = e.lib.id;
    let mut images = Vec::new();
    for (i, name) in [
        "Trip 2/Day/café 11.jpg",
        "Trip 2/Day/Café 3.jpg",
        "Trip 10/Photo.jpg",
        "Top.jpg",
    ]
    .iter()
    .enumerate()
    {
        let mut up = photo(i, DATE + i as i64);
        up.file.rel_path = name.to_string();
        images.push(up);
    }
    let w = e.cat.writer();
    w.apply_photos(e.root, images, vec![]).wait().unwrap();
    e.apply(vec![
        upsert(
            "Trip 2/Day/B.mp4",
            movie("B", None),
            Some(with_duration(seed("h264_mkv"), Some(7_000))),
        ),
        upsert(
            "Trip 2/Day/A.mp4",
            movie("A", None),
            Some(with_duration(seed("h264_mkv"), Some(21_000))),
        ),
        upsert("Trip 2/Only clips/C.mp4", movie("C", None), None),
    ]);
    let a = e.find_top("A");
    let b = e.find_top("B");
    let user = w
        .ensure_user(flux_core::api::Identity {
            login_name: "viewer@local".into(),
            display_name: "A".into(),
            profile_pic_url: None,
            node_name: None,
            role: flux_core::api::Role::Viewer,
            tags: vec![],
        })
        .wait()
        .unwrap();
    w.set_progress(user, a.id, None, 2_000, 21_000).wait().unwrap();
    w.set_watched(user, b.id, true).wait().unwrap();
    let page = |q: MediaParams| {
        e.cat
            .read_blocking(|c| photos::media_page(c, lib, user, &q))
            .unwrap()
    };
    let names = |q: MediaParams| {
        page(q)
            .items
            .into_iter()
            .map(|i| i.photo.name)
            .collect::<Vec<_>>()
    };
    let sorted = |sort| MediaParams {
        sort,
        ..Default::default()
    };
    let tree = |d: &str| MediaParams {
        folder: Some(d.to_string()),
        ..Default::default()
    };
    let top = page(tree(""));
    let nav = top.directory.unwrap();
    assert_eq!(top.total, 1);
    assert_eq!(
        nav.folders
            .iter()
            .map(|d| (d.name.as_str(), d.item_count))
            .collect::<Vec<_>>(),
        [("Trip 2", 5), ("Trip 10", 1)]
    );
    let trip = tree(&nav.folders[0].folder);
    let family = page(MediaParams {
        media: PhotoFilter::Photos,
        ..trip.clone()
    });
    assert_eq!(family.total, 0);
    let dirs = family.directory.unwrap();
    assert_eq!(dirs.folders.len(), 1);
    assert_eq!(dirs.folders[0].item_count, 2);
    let day = tree(&dirs.folders[0].folder);
    assert_eq!(page(day.clone()).directory.unwrap().parents.len(), 2);
    assert_eq!(
        names(day.clone()),
        ["A.mp4", "B.mp4", "Café 3.jpg", "café 11.jpg"]
    );
    assert_eq!(
        names(MediaParams {
            sort: TitleDesc,
            ..day.clone()
        }),
        ["café 11.jpg", "Café 3.jpg", "B.mp4", "A.mp4"]
    );
    assert_eq!(
        names(MediaParams {
            q: "CAFE".into(),
            ..day.clone()
        }),
        ["Café 3.jpg", "café 11.jpg"]
    );
    assert_eq!(
        names(MediaParams {
            show: MediaShow::Progress,
            ..day.clone()
        }),
        ["A.mp4"]
    );
    assert_eq!(
        names(MediaParams {
            show: MediaShow::Unwatched,
            ..day.clone()
        }),
        ["A.mp4"]
    );
    assert_eq!(
        page(MediaParams {
            show: MediaShow::Progress,
            media: PhotoFilter::Photos,
            ..trip.clone()
        })
        .directory
        .unwrap()
        .folders
        .len(),
        0
    );
    assert_eq!(
        page(MediaParams {
            show: MediaShow::Progress,
            ..trip.clone()
        })
        .directory
        .unwrap()
        .folders[0]
            .item_count,
        1
    );
    assert_eq!(
        page(MediaParams {
            show: MediaShow::UltraHd,
            media: PhotoFilter::Photos,
            ..sorted(Title)
        })
        .total,
        4
    );
    assert_eq!(
        page(MediaParams {
            show: MediaShow::New,
            ..sorted(Title)
        })
        .total,
        7
    );
    assert_eq!(names(sorted(Longest))[..2], ["A.mp4", "B.mp4"]);
    assert_eq!(names(sorted(Shortest))[..2], ["B.mp4", "A.mp4"]);
    assert_eq!(names(sorted(Newest))[0], "Top.jpg");
    assert_eq!(names(sorted(Oldest)).last().unwrap(), "Top.jpg");
    assert_eq!(
        names(MediaParams {
            sort: Added,
            media: PhotoFilter::Photos,
            ..day.clone()
        })[0],
        "Café 3.jpg"
    );
    let batch = e.cat.read_blocking(|c| photos::colour_batch(c, lib, 0)).unwrap();
    assert_eq!(batch.len(), 4);
    assert_eq!(page(sorted(Colour)).colour_pending, Some(4));
    w.save_colours(
        batch
            .into_iter()
            .zip([[0, 0, 255], [240, 160, 0], [30; 3], [252; 3]])
            .map(|(p, rgb)| photos::ColourSample {
                id: p.id,
                rgb: Some(rgb),
            })
            .collect(),
    )
    .wait()
    .unwrap();
    assert_eq!(w.video_colours(lib).wait().unwrap(), 3);
    assert_eq!(w.video_colours(lib).wait().unwrap(), 0);
    assert_eq!(
        names(sorted(Colour))[..4],
        ["Café 3.jpg", "café 11.jpg", "Top.jpg", "Photo.jpg"]
    );
    assert_eq!(page(sorted(Colour)).colour_pending, Some(0));
    for sort in [Title, TitleDesc, Oldest, Newest, Added, Shortest, Longest, Colour] {
        for media in [PhotoFilter::All, PhotoFilter::Photos, PhotoFilter::Videos] {
            for folder in [None, day.folder.clone()] {
                let all = MediaParams {
                    sort,
                    media,
                    folder,
                    ..Default::default()
                };
                let ordered = names(all.clone());
                for offset in 0..=ordered.len() {
                    let p = page(MediaParams {
                        offset: offset as u32,
                        limit: Some(2),
                        ..all.clone()
                    });
                    assert_eq!(p.total as usize, ordered.len());
                    assert_eq!(
                        p.items.into_iter().map(|i| i.photo.name).collect::<Vec<_>>(),
                        ordered[offset..ordered.len().min(offset + 2)]
                    );
                }
            }
        }
    }
    assert!(e
        .cat
        .read_blocking(|c| photos::media_page(c, lib, user, &tree("999999/Day")))
        .is_err());
    assert!(e
        .cat
        .read_blocking(|c| photos::media_page(c, lib, user, &tree(&format!("{}/../Day", e.root))))
        .is_err());
}

#[test]
fn combined_timeline_filters_apply_before_paging_and_cover_selection() {
    let e = env(LibraryKind::PhotosVideos);
    let lib = e.lib.id;
    insert(&e, 250);
    let mut probe = with_duration(seed("h264_mkv"), Some(6500));
    probe.creation_time_s = Some(1_706_745_600);
    let name = "Family/0000/z.mov";
    e.apply(vec![
        upsert(name, movie("z", None), Some(probe)),
        upsert("Trip/clip.mp4", movie("clip", None), Some(seed("h264_mkv"))),
    ]);
    let item = e.find_top("z");
    assert_eq!(e.top().len(), 2, "images never become video items");
    let before = e
        .cat
        .read_blocking(|c| {
            use PhotoFilter::*;
            assert_eq!(read::library(c, lib)?.unwrap().item_count, 252);
            let home = read::home(c, None, 12)?;
            assert!(home.rows.is_empty() && home.recently_added.is_empty());
            assert_eq!(photos::snapshot(c, e.root, "")?.1, 250);
            assert_eq!(
                photos::months(c, lib)?
                    .iter()
                    .map(|m| (m.month, m.count))
                    .collect::<Vec<_>>(),
                [(202407, 250), (202402, 1), (202311, 1)]
            );
            assert_eq!(photos::filtered_months(c, lib, Photos)?.len(), 1);
            assert_eq!(photos::filtered_months(c, lib, Videos)?.len(), 2);
            let first = photos::filtered_page(c, lib, None, None, 1, Videos)?;
            let p = &first.photos[0];
            assert_eq!(p.taken, 20240201000000);
            let v = p.video.as_ref().unwrap();
            assert!(v.from_container);
            assert_eq!((v.item_id, v.duration_ms), (item.id, Some(6500)));
            assert!(photos::source(c, p.id).is_err());
            let next = photos::filtered_page(c, lib, first.older.as_deref(), None, 1, Videos)?;
            assert!(!next.photos[0].video.as_ref().unwrap().from_container);
            assert!(next.older.is_none());
            assert_eq!(
                photos::filtered_page(c, lib, next.newer.as_deref(), None, 1, Videos)?,
                first
            );
            let all = photos::page(c, lib, None, Some(202402), 96)?;
            assert_eq!(all.photos[0].id, p.id);
            assert!(all.newer.is_some());
            let dirs = photos::filtered_folders(c, lib, None, "", 20, Photos)?;
            assert_eq!(dirs.folders.len(), 1);
            assert!(dirs.folders[0].cover.video.is_none());
            assert_eq!(dirs.folders[0].count, 250);
            let id = dirs.folders[0].id;
            let clips = photos::filtered_folders(c, lib, None, "family", 20, Videos)?;
            assert_eq!(clips.folders.len(), 1);
            assert_eq!(clips.folders[0].cover, *p);
            assert_eq!(clips.folders[0].count, 1);
            assert_eq!(
                photos::filtered_folder_page(c, lib, id, None, 10, Videos)?.photos,
                std::slice::from_ref(p)
            );
            assert_eq!(photos::folder_page(c, lib, id, None, 2)?.photos.len(), 2);
            assert_eq!(
                c.query_row("SELECT count(*) FROM job WHERE kind='match'", [], |r| r
                    .get::<_, i64>(0))?,
                0
            );
            Ok(p.id)
        })
        .unwrap();
    let file = e.file_id(name);
    e.batch(flux_catalog::ScanBatch {
        root_id: e.root,
        missing: vec![file],
        ..Default::default()
    });
    e.cat
        .read_blocking(|c| {
            assert_eq!(read::library(c, lib)?.unwrap().item_count, 251);
            let clips = photos::filtered_page(c, lib, None, None, 100, PhotoFilter::Videos)?;
            assert_eq!(clips.photos.len(), 1);
            assert_ne!(clips.photos[0].id, before);
            assert!(
                photos::filtered_folders(c, lib, None, "family", 20, PhotoFilter::Videos)?
                    .folders
                    .is_empty()
            );
            Ok(())
        })
        .unwrap();
}

#[test]
fn enabling_a_camera_roll_retains_ids_and_protects_title_libraries() {
    let e = env(LibraryKind::Photos);
    let id = e.lib.id;
    insert(&e, 206);
    let first = e
        .cat
        .read_blocking(|c| photos::page(c, id, None, None, 96))
        .unwrap();
    let w = e.cat.writer();
    assert!(w.enable_timeline(id, LibraryKind::Videos).wait().is_err());
    for _ in 0..2 {
        let lib = w.enable_timeline(id, LibraryKind::Photos).wait().unwrap();
        assert_eq!(lib.kind, LibraryKind::PhotosVideos);
        assert_eq!(lib.item_count, 206);
        e.cat
            .read_blocking(|c| {
                assert_eq!(
                    photos::filtered_page(c, id, None, None, 96, PhotoFilter::Photos)?,
                    first
                );
                assert!(photos::filtered_months(c, id, PhotoFilter::Videos)?.is_empty());
                assert_eq!(photos::filtered_months(c, id, PhotoFilter::Photos)?[0].count, 206);
                Ok(())
            })
            .unwrap();
    }
    e.apply(vec![upsert(
        "Family/0000/clip.mp4",
        movie("clip", None),
        Some(seed("h264_mkv")),
    )]);
    e.cat
        .read_blocking(|c| {
            assert_eq!(read::library(c, id)?.unwrap().item_count, 207);
            assert_eq!(
                photos::filtered_folders(c, id, None, "", 20, PhotoFilter::Videos)?.folders[0].count,
                1
            );
            assert_eq!(
                photos::filtered_folders(c, id, None, "", 20, PhotoFilter::Photos)?.folders[0].count,
                206
            );
            Ok(())
        })
        .unwrap();
    for kind in [LibraryKind::Shows, LibraryKind::Mixed, LibraryKind::Movies] {
        let t = env(kind);
        assert!(t.cat.writer().enable_timeline(t.lib.id, kind).wait().is_err());
        assert!(t
            .cat
            .writer()
            .enable_timeline(t.lib.id, LibraryKind::Videos)
            .wait()
            .is_err());
        assert_eq!(
            t.cat
                .read_blocking(|c| read::library(c, t.lib.id))
                .unwrap()
                .unwrap()
                .kind,
            kind
        );
    }
}

#[test]
fn failed_video_backfill_rolls_back_the_kind_and_all_projections() {
    let e = env(LibraryKind::Videos);
    e.apply(vec![
        upsert("a.mp4", movie("a", None), Some(seed("h264_mkv"))),
        upsert("b.mp4", movie("b", None), Some(seed("h264_mkv"))),
    ]);
    let id = e.lib.id;
    let w = e.cat.writer();
    w.exec(|c| {
        c.execute_batch(
            "CREATE TRIGGER reject_second BEFORE INSERT ON photo WHEN EXISTS (SELECT 1 FROM photo)
             BEGIN SELECT RAISE(ABORT,'backfill interrupted'); END;",
        )?;
        Ok(())
    })
    .wait()
    .unwrap();
    let error = w.enable_timeline(id, LibraryKind::Videos).wait().unwrap_err();
    assert!(error.to_string().contains("backfill interrupted"));
    w.exec(move |c| {
        let lib = read::library(c, id)?.unwrap();
        assert_eq!(lib.kind, LibraryKind::Videos);
        assert_eq!(lib.item_count, 2);
        for table in ["photo", "photo_folder", "photo_month"] {
            let n: i64 = c.query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r.get(0))?;
            assert_eq!(n, 0);
        }
        c.execute_batch("DROP TRIGGER reject_second;")?;
        Ok(())
    })
    .wait()
    .unwrap();
    assert_eq!(
        w.enable_timeline(id, LibraryKind::Videos)
            .wait()
            .unwrap()
            .item_count,
        2
    );
}

fn insert(e: &Env, n: usize) {
    for i in (0..n).step_by(500) {
        let rows = (i..n.min(i + 500)).map(|j| photo(j, DATE)).collect();
        e.cat.writer().apply_photos(e.root, rows, vec![]).wait().unwrap();
    }
}

#[test]
fn pages_are_bounded_reversible_and_stable_across_ties() {
    let e = env(LibraryKind::Photos);
    insert(&e, 520);
    let lib = e.lib.id;
    let w = e.cat.writer();
    w.apply_photos(
        e.root,
        vec![photo(600, 20230102000000), photo(601, 20250824000000)],
        vec![],
    )
    .wait()
    .unwrap();
    e.cat
        .read_blocking(|c| {
            assert_eq!(read::library(c, lib)?.unwrap().item_count, 522);
            let gaps = flux_catalog::agent_read::gaps(c, Some(lib))?;
            assert_eq!(gaps[0].items, 522);
            assert_eq!(gaps[0].gaps.offline, Some(0));
            assert_eq!(gaps[0].gaps.identity, None);
            assert_eq!(
                photos::months(c, lib)?
                    .iter()
                    .map(|m| (m.month, m.count))
                    .collect::<Vec<_>>(),
                [(202508, 1), (202407, 520), (202301, 1)]
            );
            let a = photos::page(c, lib, None, None, usize::MAX)?;
            assert_eq!(a.photos.len(), photos::MAX_PAGE);
            assert!(a.newer.is_none());
            let b = photos::page(c, lib, a.older.as_deref(), None, photos::MAX_PAGE)?;
            assert_eq!(
                photos::page(c, lib, b.newer.as_deref(), None, photos::MAX_PAGE)?,
                a
            );
            let last = photos::page(c, lib, b.older.as_deref(), None, photos::MAX_PAGE)?;
            assert!(last.older.is_none());
            let ids: std::collections::HashSet<_> = a
                .photos
                .iter()
                .chain(&b.photos)
                .chain(&last.photos)
                .map(|p| p.id)
                .collect();
            assert_eq!(ids.len(), 522);
            let jump = photos::page(c, lib, None, Some(202407), 1)?;
            assert_eq!(jump.photos, [a.photos[1].clone()]);
            assert_eq!(
                photos::page(c, lib, jump.newer.as_deref(), None, 1)?.photos,
                [a.photos[0].clone()]
            );
            assert!(photos::page(c, lib, Some("o.2"), None, 12).is_err());
            assert!(photos::page(c, lib, Some("o.1.2"), Some(202407), 12).is_err());
            assert!(photos::page(c, lib, None, Some(202413), 12).is_err());
            assert!(photos::page(c, 987, None, None, 12).is_err());
            Ok(())
        })
        .unwrap();
    w.delete_library(lib).wait().unwrap();
    e.cat
        .read_blocking(|c| {
            for table in ["photo", "photo_month", "photo_folder"] {
                assert_eq!(
                    0,
                    c.query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |r| r
                        .get::<_, i64>(0))?
                );
            }
            Ok(())
        })
        .unwrap();
}

#[test]
fn prioritizes_only_pending_headers_on_the_initial_screen() {
    let e = env(LibraryKind::Photos);
    let rows = (0..400)
        .map(|i| {
            let mut update = photo(i, if i == 0 { DATE + 1 } else { DATE });
            update.info.as_mut().unwrap().pending = i % 2 == 0;
            update
        })
        .collect();
    e.cat.writer().apply_photos(e.root, rows, vec![]).wait().unwrap();
    e.cat
        .read_blocking(|c| {
            let mut page: Vec<_> = photos::page(c, e.lib.id, None, None, 96)?
                .photos
                .into_iter()
                .filter(|p| p.metadata_pending)
                .map(|p| p.id)
                .collect();
            let mut work: Vec<_> = photos::landing_pending(c, e.lib.id)?
                .into_iter()
                .map(|(root, _, p)| {
                    assert_eq!(root, e.root);
                    p.id
                })
                .collect();
            page.sort_unstable();
            work.sort_unstable();
            assert_eq!(page, work);
            assert!(work.len() < 96);
            assert_eq!(work[0], 1);
            Ok(())
        })
        .unwrap();
}

#[test]
fn photo_roots_cannot_acquire_videos() {
    let e = env(LibraryKind::Photos);
    let batch = flux_catalog::ScanBatch {
        root_id: e.root,
        upserts: vec![common::upsert("film.mkv", common::movie("Film", None), None)],
        ..Default::default()
    };
    assert!(e.cat.writer().apply(batch).wait().is_err());
    assert!(e.top().is_empty());
}

#[test]
fn video_roots_cannot_acquire_photos() {
    let e = env(LibraryKind::Mixed);
    assert!(e
        .cat
        .writer()
        .apply_photos(e.root, vec![photo(0, DATE)], vec![])
        .wait()
        .is_err());
    assert!(e
        .cat
        .read_blocking(|c| photos::page(c, e.lib.id, None, None, 12))
        .is_err());
}

#[test]
fn replacing_a_photo_moves_its_count_and_invalidates_the_old_id() {
    let e = env(LibraryKind::Photos);
    insert(&e, 1);
    let mut changed = photo(0, 19990202113000);
    let old = e
        .cat
        .read_blocking(|c| photos::compare(c, e.root, std::slice::from_ref(&changed.file)))
        .unwrap()[0]
        .unwrap();
    changed.previous = Some(old);
    let w = e.cat.writer();
    assert_eq!(
        w.apply_photos(e.root, vec![changed], vec![])
            .wait()
            .unwrap()
            .changed,
        1
    );
    assert_eq!(
        w.apply_photos(e.root, vec![], vec![old.id])
            .wait()
            .unwrap()
            .removed,
        0
    );
    e.cat
        .read_blocking(|c| {
            assert!(photos::source(c, old.id).is_err());
            let months = photos::months(c, e.lib.id)?;
            assert_eq!(months.len(), 1);
            assert_eq!(months[0].month, 199902);
            Ok(())
        })
        .unwrap();
}

#[test]
fn folders_are_searchable_natural_scoped_and_do_not_double_count_descendants() {
    let e = env(LibraryKind::Photos);
    let lib = e.lib.id;
    let files = [
        "2.jpg",
        "Trip 10/3.jpg",
        "Trip 2/10.jpg",
        "Trip 2/2.jpg",
        "Trip 2/1.jpg",
        "Trip 2/Nìght/10.jpg",
        "Trip 2/Nìght/4.jpg",
    ];
    let updates = files
        .iter()
        .enumerate()
        .map(|(n, path)| {
            let mut item = photo(n, DATE);
            item.file.rel_path = path.to_string();
            item
        })
        .collect();
    let w = e.cat.writer();
    w.apply_photos(e.root, updates, vec![]).wait().unwrap();
    let (folder, remove) = e
        .cat
        .read_blocking(|c| {
            let a = photos::folders(c, lib, None, "", 2)?;
            let b = photos::folders(c, lib, a.next.as_deref(), "", 2)?;
            assert!(b.next.is_none());
            assert!(a.previous.is_none());
            assert_eq!(photos::folders(c, lib, b.previous.as_deref(), "", 2)?, a);
            assert!(photos::folders(c, lib, Some("f.-1"), "", 2).is_err());
            assert!(photos::folders(c, lib, Some("prev.1"), "", 2).is_err());
            assert!(photos::folders(c, lib, None, &"x".repeat(513), 2).is_err());
            assert_eq!(a.folders[0].count, 1);
            let f = &a.folders[1];
            assert!(f.path.ends_with("/Trip 2"));
            assert_eq!(f.count, 3);
            assert_eq!(f.cover.name, "1.jpg");
            assert_eq!(b.folders[0].count, 2);
            assert_eq!(b.folders[1].count, 1);
            assert_eq!(
                photos::folders(c, lib, None, "nÌgHT", 96)?.folders[0].cover.name,
                "4.jpg"
            );
            let first = photos::folder_page(c, lib, f.id, None, 2)?;
            let second = photos::folder_page(c, lib, f.id, first.older.as_deref(), 2)?;
            assert_eq!(first.photos[1].name, "2.jpg");
            assert_eq!(second.photos[0].name, "10.jpg");
            assert_eq!(
                photos::folder_page(c, lib, f.id, second.newer.as_deref(), 2)?,
                first
            );
            assert!(photos::folder_page(c, lib, b.folders[0].id, first.older.as_deref(), 2).is_err());
            assert!(photos::folder_page(c, lib + 1, f.id, None, 10).is_err());
            let ids = first.photos.iter().chain(&second.photos).map(|p| p.id).collect();
            Ok((f.id, ids))
        })
        .unwrap();
    w.apply_photos(e.root, vec![], remove).wait().unwrap();
    e.cat
        .read_blocking(|c| {
            assert_eq!(photos::months(c, lib)?[0].count, 4);
            assert_eq!(photos::folders(c, lib, None, "", 20)?.folders.len(), 3);
            assert!(photos::folder_page(c, lib, folder, None, 96).is_err());
            Ok(())
        })
        .unwrap();
    w.delete_library(lib).wait().unwrap();
    e.cat
        .read_blocking(|c| {
            for table in ["photo", "photo_folder", "photo_month"] {
                assert_eq!(
                    c.query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r
                        .get::<_, i64>(0))?,
                    0
                );
            }
            Ok(())
        })
        .unwrap();
}

/// Repeatable worst case: a bulk import all stamped at the exact same
/// second. Only catalog work is timed. No original files are created.
#[test]
#[ignore = "million-row release benchmark"]
fn million() {
    million_rows(LibraryKind::Photos);
}

#[test]
#[ignore = "million-row release benchmark with sparse videos"]
fn million_combined() {
    million_rows(LibraryKind::PhotosVideos);
}

fn million_rows(kind: LibraryKind) {
    let e = env(kind);
    let now = Instant::now();
    e.cat.writer().begin_bulk().wait().unwrap();
    insert(&e, 1_000_000);
    e.cat.writer().end_bulk().wait().unwrap();
    println!(
        "insert + checkpoint {:?}, {} bytes",
        now.elapsed(),
        std::fs::metadata(e.cat.path()).unwrap().len()
    );
    let lib = e.lib.id;
    e.cat
        .read_blocking(|c| {
            assert_eq!(photos::months(c, lib)?[0].count, 1_000_000);
            for (label, cursor) in [
                ("first", None),
                ("middle", Some("o.20240704130000.500001")),
                ("deep", Some("o.20240704130000.101")),
                ("reverse", Some("n.20240704130000.999900")),
            ] {
                let mut samples = Vec::new();
                for _ in 0..100 {
                    let start = Instant::now();
                    let page = photos::page(c, lib, cursor, None, 96)?;
                    samples.push(start.elapsed());
                    assert_eq!(page.photos.len(), 96);
                }
                samples.sort();
                println!(
                    "{label} page of 96: median {:?} p95 {:?}",
                    samples[49], samples[94]
                );
            }
            let mut stmt = c.prepare(
                "SELECT id FROM photo WHERE library_id=?1 AND taken=?2 AND id<?3
                 ORDER BY taken DESC,id DESC LIMIT 96",
            )?;
            let ids = stmt
                .query_map([lib, DATE, 101], |r| r.get::<_, i64>(0))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            assert_eq!(ids[0], 100);
            let steps = stmt.get_status(rusqlite::StatementStatus::VmStep);
            println!("deep seek: {steps} VM instructions");
            assert!(steps < 5000, "deep page scanned earlier ties");
            Ok(())
        })
        .unwrap();
    if kind == LibraryKind::Photos {
        let start = Instant::now();
        let converted = e.cat.writer().enable_timeline(lib, kind).wait().unwrap();
        println!(
            "enabling both types on one million existing photos: {:?}",
            start.elapsed()
        );
        assert_eq!(converted.item_count, 1_000_000);
        assert_eq!(converted.kind, LibraryKind::PhotosVideos);
    }
    e.cat
        .read_blocking(|c| {
            assert_eq!(
                photos::filtered_months(c, lib, PhotoFilter::Photos)?[0].count,
                1_000_000
            );
            assert!(photos::filtered_months(c, lib, PhotoFilter::Videos)?.is_empty());
            let mut times = Vec::new();
            for _ in 0..100 {
                let start = Instant::now();
                let page = photos::filtered_page(
                    c,
                    lib,
                    Some("o.20240704130000.101"),
                    None,
                    96,
                    PhotoFilter::Photos,
                )?;
                times.push(start.elapsed());
                assert_eq!(page.photos.len(), 96);
                assert_eq!(page.photos[0].id, 100);
            }
            times.sort();
            println!(
                "deep page with photos filter: median {:?}, p95 {:?}",
                times[49], times[94]
            );
            Ok(())
        })
        .unwrap();
    if kind == LibraryKind::PhotosVideos {
        e.apply(vec![upsert(
            "Family/0000/z.mp4",
            movie("clip", None),
            Some(seed("h264_mkv")),
        )]);
        e.cat
            .read_blocking(|c| {
                let mut times = Vec::new();
                for _ in 0..100 {
                    let start = Instant::now();
                    let p = photos::filtered_page(c, lib, None, None, 96, PhotoFilter::Videos)?;
                    times.push(start.elapsed());
                    assert_eq!(p.photos.len(), 1);
                }
                times.sort();
                let mut q = c.prepare(
                    "SELECT id FROM photo WHERE library_id=? AND media=1 AND taken<?
                 ORDER BY taken DESC,id DESC LIMIT 96",
                )?;
                let ids = q
                    .query_map([lib, i64::MAX], |r| r.get::<_, i64>(0))?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                assert_eq!(ids.len(), 1);
                let steps = q.get_status(rusqlite::StatementStatus::VmStep);
                println!(
                    "one clip behind a million photos: median {:?}, p95 {:?}, {steps} VM instructions",
                    times[49], times[94]
                );
                assert!(steps < 5000, "sparse video filter scanned photos");
                let folders = photos::filtered_folders(c, lib, None, "", 48, PhotoFilter::Videos)?;
                assert_eq!(folders.folders.len(), 1);
                assert!(folders.folders[0].cover.video.is_some());
                let mut q = c.prepare(
                    "SELECT id FROM photo_folder WHERE library_id=? AND videos>0
                     ORDER BY sort_key,id LIMIT 49",
                )?;
                let folders = q
                    .query_map([lib], |r| r.get::<_, i64>(0))?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                assert_eq!(folders.len(), 1);
                let steps = q.get_status(rusqlite::StatementStatus::VmStep);
                println!("one video folder among a thousand: {steps} VM instructions");
                use flux_core::api::{MediaParams, MediaSort::*};
                for sort in [Title, TitleDesc, Newest, Oldest, Added, Colour, Shortest, Longest] {
                    for (media, offset) in [
                        (PhotoFilter::All, 0),
                        // The centre is the longest walk from either end.
                        (PhotoFilter::All, 500_000),
                        (PhotoFilter::All, 990_000),
                        (PhotoFilter::Photos, 500_000),
                        (PhotoFilter::Videos, 0),
                    ] {
                        let q = MediaParams {
                            sort,
                            media,
                            offset,
                            ..Default::default()
                        };
                        let mut times = Vec::new();
                        for _ in 0..20 {
                            let start = Instant::now();
                            let page = photos::media_page(c, lib, 1, &q)?;
                            times.push(start.elapsed());
                            assert_eq!(page.offset, offset);
                            if media == PhotoFilter::Videos {
                                assert_eq!(page.total, 1);
                                assert_eq!(page.items.len(), 1);
                                assert!(page.items[0].photo.video.is_some());
                            } else {
                                assert_eq!(page.items.len(), 96);
                                if media == PhotoFilter::Photos {
                                    assert_eq!(page.total, 1_000_000);
                                    assert!(page.items.iter().all(|item| item.photo.video.is_none()));
                                } else {
                                    assert_eq!(page.total, 1_000_001);
                                }
                            }
                        }
                        times.sort();
                        println!(
                            "mixed {sort:?} {media:?} offset {offset}: median {:?}, p95 {:?}",
                            times[9], times[18]
                        );
                    }
                }
                assert!(steps < 500, "sparse filter scanned photo folders");
                Ok(())
            })
            .unwrap();
    }
}
