//! Real scanner → catalog → router, with generated images.
mod common;
use std::time::{Duration, Instant};

use axum::body::Body;
use axum::http::{Method, Request, StatusCode};
use common::*;
use flux_core::api::{Library, PhotoMonth, PhotoPage};
use flux_core::LibraryKind;
use flux_server::{api::router, build_state, Config};
use serde_json::json;
use tower::ServiceExt;

const PHOTO: &[u8] = include_bytes!("../../flux-photo/tests/rotated.jpg");

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn setup_timeline_private_renditions_and_original() {
    let dir = scratch("photos");
    let root = dir.path().join("Pictures");
    std::fs::create_dir_all(&root).unwrap();
    let path = root.join("Rio & café.jpg");
    std::fs::write(&path, PHOTO).unwrap();
    std::fs::write(root.join("bad.jpg"), b"not a photo").unwrap();
    let mut cfg = Config::for_tests(dir.path().join("data"));
    cfg.scan = true;
    cfg.watch = false;
    let (st, _) = build_state(cfg, Instant::now(), None).await.unwrap();
    let app = router(st.clone());
    let summary = flux_server::browse::summarize(&root);
    assert_eq!((summary.photos, summary.kind), (2, Some(LibraryKind::Photos)));
    let create = json!({"name":"Trips","kind":"photos","roots":[root]});
    let denied = call(
        &app,
        Method::POST,
        "/api/v1/libraries",
        None,
        &[],
        Some(create.clone()),
    )
    .await;
    assert_eq!(denied.status, StatusCode::FORBIDDEN);
    let lib: Library = post(&app, "/api/v1/libraries", create).await.json();
    let timeline = format!("/api/v1/libraries/{}/photos", lib.id);
    let mut page: PhotoPage = get(&app, &timeline).await.json();
    for _ in 0..100 {
        if !page.photos.is_empty() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
        page = get(&app, &timeline).await.json();
    }
    assert_eq!(page.photos.len(), 1);
    let photo = &page.photos[0];
    assert_eq!(photo.name, "Rio & café.jpg");
    assert_eq!(photo.taken, 20200229231415);
    let months: Vec<PhotoMonth> = get(&app, &format!("{timeline}/months")).await.json();
    assert_eq!(
        months,
        [PhotoMonth {
            month: 202002,
            count: 1
        }]
    );
    assert_eq!(
        get(&app, &format!("{timeline}?cursor=broken")).await.status,
        StatusCode::BAD_REQUEST
    );
    let base = format!("/api/v1/photos/{}", photo.id);
    let thumb = format!("{base}/thumb?v={}", photo.version);
    let (a, b) = tokio::join!(get(&app, &thumb), get(&app, &thumb));
    assert_eq!(a.status, StatusCode::OK, "{}", a.text());
    assert_eq!(a.body, b.body);
    assert_eq!(a.header("content-type").unwrap(), "image/jpeg");
    assert!(a.header("cache-control").unwrap().contains("private"));
    assert!(a.header("cache-control").unwrap().contains("immutable"));
    let decoded = image::load_from_memory(&a.body).unwrap();
    assert_eq!((decoded.width(), decoded.height()), (48, 80));
    let etag = a.header("etag").unwrap();
    let conditional = call(&app, Method::GET, &thumb, None, &[("if-none-match", &etag)], None).await;
    assert_eq!(conditional.status, StatusCode::NOT_MODIFIED);
    assert!(conditional.body.is_empty());
    assert_eq!(
        get(&app, &format!("{base}/preview?v=stale")).await.status,
        StatusCode::GONE
    );
    let original = get(&app, &format!("{base}/original")).await;
    assert!(original
        .header("content-disposition")
        .unwrap()
        .contains("Rio%20%26%20caf%C3%A9.jpg"));
    assert_eq!(&original.body[..], PHOTO);
    assert_eq!(
        original.header("cache-control").as_deref(),
        Some("private, no-store")
    );
    assert_eq!(
        original.header("cross-origin-resource-policy").as_deref(),
        Some("same-origin")
    );
    let open = || {
        let req = Request::get(format!("{base}/original"))
            .header("host", "127.0.0.1:8096")
            .body(Body::empty())
            .unwrap();
        app.clone().oneshot(req)
    };
    let mut responses = Vec::new();
    for _ in 0..16 {
        let response = open().await.unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        responses.push(response);
    }
    assert_eq!(open().await.unwrap().status(), StatusCode::SERVICE_UNAVAILABLE);
    drop(responses);
    assert_eq!(open().await.unwrap().status(), StatusCode::OK);
    #[cfg(unix)]
    {
        // The same file handle identity and timestamp outside the root
        // must still fail containment, even through a new symlink.
        let outside = dir.path().join("outside.jpg");
        std::fs::rename(&path, &outside).unwrap();
        std::os::unix::fs::symlink(&outside, &path).unwrap();
        assert_eq!(
            get(&app, &format!("{base}/original")).await.status,
            StatusCode::GONE
        );
        std::fs::remove_file(&path).unwrap();
        std::fs::rename(outside, &path).unwrap();
    }
    std::fs::write(&path, b"this replacement must never be served").unwrap();
    for variant in ["original", "preview"] {
        assert_eq!(
            get(&app, &format!("{base}/{variant}")).await.status,
            StatusCode::GONE
        );
    }
    // A cached rendition can still be viewed while media is inaccessible.
    assert_eq!(get(&app, &thumb).await.body, a.body);
    st.catalog.writer().delete_library(lib.id).await.unwrap();
    assert_eq!(get(&app, &thumb).await.status, StatusCode::NOT_FOUND);
    assert_eq!(get(&app, &timeline).await.status, StatusCode::NOT_FOUND);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn mixed_timeline_filters_dates_and_covers_and_keeps_playback_separate() {
    use flux_core::api::PhotoFolderPage;
    let Some(src) = flux_test_media::clip(flux_test_media::Clip::H264AacMp4) else {
        return;
    };
    let dir = scratch("mixed-timeline");
    let root = dir.path().join("Roll");
    let trip = root.join("Trip");
    std::fs::create_dir_all(&trip).unwrap();
    std::fs::write(root.join("Photo.jpg"), PHOTO).unwrap();
    std::fs::write(trip.join("A.jpg"), PHOTO).unwrap();
    flux_test_media::clone_file(&src, &trip.join("B.mp4")).unwrap();

    let mut cfg = Config::for_tests(dir.path().join("data"));
    cfg.scan = true;
    cfg.watch = false;
    let (st, _) = build_state(cfg, Instant::now(), None).await.unwrap();
    let app = router(st.clone());
    let lib: Library = post(
        &app,
        "/api/v1/libraries",
        json!({"name":"Family","kind":"photos_videos","roots":[root]}),
    )
    .await
    .json();
    let url = format!("/api/v1/libraries/{}/photos", lib.id);
    let all = tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            let p: PhotoPage = get(&app, &url).await.json();
            if p.photos.len() == 3 && p.photos.iter().all(|p| !p.metadata_pending) {
                break p;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    })
    .await
    .expect("initial scan did not finish");
    assert_eq!(all.photos.iter().filter(|p| p.video.is_some()).count(), 1);
    let media = format!("/api/v1/libraries/{}/media", lib.id);
    for bad in ["media=music", "sort=injected", "show=bogus", "offset=-1"] {
        assert_eq!(
            get(&app, &format!("{media}?{bad}")).await.status,
            StatusCode::BAD_REQUEST
        );
    }
    let grid: flux_core::api::MediaPage = get(&app, &format!("{media}?sort=-duration&limit=1")).await.json();
    assert_eq!(grid.total, 3);
    assert!(grid.items[0].photo.video.is_some());
    let tree: flux_core::api::MediaPage = get(&app, &format!("{media}?folder=&media=photos&sort=colour"))
        .await
        .json();
    assert_eq!(tree.total, 1);
    assert_eq!(tree.directory.unwrap().folders[0].item_count, 1);
    assert_eq!(tree.colour_pending, Some(2));
    let filtered: flux_core::api::MediaPage = get(&app, &format!("{media}?media=videos&sort=colour"))
        .await
        .json();
    assert_eq!(filtered.total, 1);
    assert!(filtered.colour_pending.is_none());
    let clips: PhotoPage = get(&app, &format!("{url}?media=videos")).await.json();
    assert_eq!(clips.photos.len(), 1);
    let clip = &clips.photos[0];
    let video = clip.video.as_ref().unwrap();
    assert!(video.duration_ms.is_some());
    assert!(get(&app, &format!("/api/v1/items/{}", video.item_id))
        .await
        .status
        .is_success());
    for endpoint in ["thumb", "preview", "original"] {
        let path = format!("/api/v1/photos/{}/{endpoint}", clip.id);
        assert_eq!(get(&app, &path).await.status, StatusCode::NOT_FOUND);
    }
    for suffix in ["", "/months", "/folders"] {
        assert_eq!(
            get(&app, &format!("{url}{suffix}?media=invalid")).await.status,
            StatusCode::BAD_REQUEST
        );
    }
    for (filter, total, groups, is_clip) in [("photos", 2, 2, false), ("videos", 1, 1, true)] {
        let page: PhotoPage = get(&app, &format!("{url}?media={filter}")).await.json();
        let months: Vec<PhotoMonth> = get(&app, &format!("{url}/months?media={filter}")).await.json();
        assert_eq!(page.photos.len() as u64, total);
        assert_eq!(months.iter().map(|m| m.count).sum::<u64>(), total);
        assert!(page.photos.iter().all(|p| p.video.is_some() == is_clip));
        let folders: PhotoFolderPage = get(&app, &format!("{url}/folders?media={filter}")).await.json();
        assert_eq!(folders.folders.len(), groups);
        assert!(folders.folders.iter().all(|g| g.cover.video.is_some() == is_clip));
        let matches: PhotoFolderPage = get(&app, &format!("{url}/folders?media={filter}&q=trip"))
            .await
            .json();
        assert_eq!(matches.folders.len(), 1);
        let g = &matches.folders[0];
        assert_eq!(g.count, 1);
        let files: PhotoPage = get(&app, &format!("{url}?folder={}&media={filter}", g.id))
            .await
            .json();
        assert_eq!(files.photos, std::slice::from_ref(&g.cover));
    }
    st.shutdown.cancel();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn enabling_photos_in_existing_videos_keeps_the_video_and_watch_history() {
    use flux_core::api::{ItemDetail, ItemSummary, Page, ScanState};

    let Some(src) = flux_test_media::clip(flux_test_media::Clip::H264AacMp4) else {
        return;
    };
    let dir = scratch("existing-videos");
    let root = dir.path().join("Phone");
    flux_test_media::clone_file(&src, &root.join("View.mp4")).unwrap();
    std::fs::write(root.join("View.jpg"), PHOTO).unwrap();
    let mut cfg = Config::for_tests(dir.path().join("data"));
    cfg.scan = true;
    cfg.watch = false;
    let (st, _) = build_state(cfg, Instant::now(), None).await.unwrap();
    let app = router(st.clone());
    let lib: Library = post(
        &app,
        "/api/v1/libraries",
        json!({
            "name":"Phone","kind":"videos","roots":[root]
        }),
    )
    .await
    .json();
    let base = format!("/api/v1/libraries/{}", lib.id);
    let wait_for_count = async |n| {
        tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                let libs: Vec<Library> = get(&app, "/api/v1/libraries").await.json();
                if libs[0].item_count == n && libs[0].scan.state != ScanState::Scanning {
                    return;
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .expect("scan did not settle");
    };
    wait_for_count(1).await;
    let videos: Page<ItemSummary> = get(&app, &format!("{base}/items")).await.json();
    let item = videos.items[0].id;
    let detail = format!("/api/v1/items/{item}");
    let mark = post(&app, &format!("{detail}/watched"), json!({"watched":true})).await;
    assert_eq!(mark.status, StatusCode::NO_CONTENT);

    let path = format!("{base}/photos-videos");
    let change = json!({"from":"videos"});
    let denied = call(&app, Method::POST, &path, None, &[], Some(change.clone())).await;
    assert_eq!(denied.status, StatusCode::FORBIDDEN);
    assert_eq!(
        post(&app, &path, json!({"from":"photos"})).await.status,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        get(&app, &format!("{base}/photos")).await.status,
        StatusCode::BAD_REQUEST
    );

    let after: Library = post(&app, &path, change).await.json();
    assert_eq!((after.id, after.kind), (lib.id, LibraryKind::PhotosVideos));
    wait_for_count(2).await;
    let page: PhotoPage = get(&app, &format!("{base}/photos")).await.json();
    assert_eq!(page.photos.len(), 2);
    assert_eq!(
        page.photos.iter().find_map(|p| p.video.as_ref()).unwrap().item_id,
        item
    );
    let watched: ItemDetail = get(&app, &detail).await.json();
    assert!(watched.summary.progress.unwrap().watched);
    st.shutdown.cancel();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn discovery_is_browsable_but_never_exposes_unchecked_files() {
    use flux_catalog::photos::{self, Stamp, Update};
    use flux_core::api::{CreateLibrary, PhotoFolderPage};
    use flux_core::file_id::mtime_ns;
    let dir = scratch("photo-discovery");
    let root = dir.path().join("Pictures");
    std::fs::create_dir_all(&root).unwrap();
    let cfg = Config::for_tests(dir.path().join("data"));
    let (st, _) = build_state(cfg, Instant::now(), None).await.unwrap();
    let app = router(st.clone());
    let w = st.catalog.writer();
    let lib = w
        .create_library(CreateLibrary {
            name: "New".into(),
            kind: LibraryKind::Photos,
            roots: vec![root.to_string_lossy().into_owned()],
        })
        .await
        .unwrap();
    let rid = st
        .catalog
        .read(flux_catalog::scan_support::list_roots)
        .await
        .unwrap()[0]
        .id;
    let mut updates = Vec::new();
    for (name, bytes) in [
        ("valid.jpg", PHOTO),
        ("invalid.jpg", &b"some private document"[..]),
    ] {
        let path = root.join(name);
        std::fs::write(&path, bytes).unwrap();
        let meta = path.metadata().unwrap();
        let stamp = mtime_ns(&meta);
        updates.push(Update {
            file: Stamp {
                rel_path: name.into(),
                size: meta.len(),
                mtime_ns: stamp,
                ino: 0,
                dev: 0,
            },
            previous: None,
            info: flux_photo::provisional(name, meta.len(), stamp),
        });
    }
    w.apply_photos(rid, updates, vec![]).await.unwrap();
    let url = format!("/api/v1/libraries/{}/photos", lib.id);
    let group: PhotoFolderPage = get(&app, &format!("{url}/folders")).await.json();
    assert_eq!(group.folders[0].count, 2);
    let fid = group.folders[0].id;
    let page: PhotoPage = get(&app, &format!("{url}?folder={fid}")).await.json();
    assert_eq!(page.photos.len(), 2);
    for photo in &page.photos {
        assert!(photo.metadata_pending);
        let base = format!("/api/v1/photos/{}", photo.id);
        let download = get(&app, &format!("{base}/original?v={}", photo.version)).await;
        if photo.name == "valid.jpg" {
            assert_eq!(download.status, StatusCode::OK);
            assert_eq!(
                &download.body[..],
                PHOTO,
                "stream from the start after header validation"
            );
        } else {
            assert_eq!(download.status, StatusCode::UNPROCESSABLE_ENTITY);
            assert!(!String::from_utf8_lossy(&download.body).contains("private document"));
        }
        for size in ["preview", "thumb"] {
            let response = get(&app, &format!("{base}/{size}")).await;
            if photo.name == "valid.jpg" {
                let image = image::load_from_memory(&response.body).unwrap();
                assert_eq!((image.width(), image.height()), (48, 80));
            } else {
                assert_eq!(response.status, StatusCode::UNPROCESSABLE_ENTITY);
            }
        }
    }
    assert_eq!(
        get(&app, &format!("{url}?folder={fid}&month=202002"))
            .await
            .status,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        get(&app, &format!("{url}/folders?cursor=oops")).await.status,
        StatusCode::BAD_REQUEST
    );
    // Simulate a completed scanner header pass. The valid row keeps its
    // identity and cache version, while the spoof disappears.
    let changes = st
        .catalog
        .read(move |c| photos::pending(c, rid, 0, 10))
        .await
        .unwrap();
    let mut updates = Vec::new();
    for (mut file, previous) in changes {
        let f = std::fs::File::open(root.join(&file.rel_path)).unwrap();
        let id = flux_core::file_id::FileId::of_file(&f).unwrap();
        (file.dev, file.ino) = (id.dev, id.ino);
        let (info, _) = flux_photo::probe(f, file.size, file.mtime_ns).unwrap();
        updates.push(Update {
            file,
            previous: Some(previous),
            info,
        });
    }
    w.apply_photos(rid, updates, vec![]).await.unwrap();
    let after: PhotoPage = get(&app, &url).await.json();
    assert_eq!(after.photos.len(), 1);
    let photo = &after.photos[0];
    assert!(!photo.metadata_pending);
    assert_eq!(photo.id, page.photos[1].id);
    assert_eq!(photo.version, page.photos[1].version);
    let response = get(&app, &format!("/api/v1/photos/{}/original", photo.id)).await;
    assert_eq!(&response.body[..], PHOTO);
    std::fs::rename(&root, dir.path().join("offline")).unwrap();
    for size in ["thumb", "preview"] {
        let response = get(&app, &format!("/api/v1/photos/{}/{size}", photo.id)).await;
        assert_eq!(
            response.status,
            StatusCode::OK,
            "a pending thumbnail was thrown away after enrichment"
        );
    }
}
