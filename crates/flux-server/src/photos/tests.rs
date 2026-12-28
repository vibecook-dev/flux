use std::time::Instant;

use super::*;
use crate::{build_state, Config};
use flux_catalog::photos::{Stamp, Update};
use flux_core::api::CreateLibrary;
use flux_core::LibraryKind;

const JPEG: &[u8] = include_bytes!("../../../flux-photo/tests/rotated.jpg");

#[tokio::test]
async fn colour_sampling_is_deferred_and_survives_the_worker() {
    let dir = tempfile::tempdir().unwrap();
    let (st, lib, id) = setup(dir.path()).await;
    st.catalog
        .writer()
        .enable_timeline(lib, LibraryKind::Photos)
        .await
        .unwrap();
    let query = move |c: &rusqlite::Connection| {
        photos::media_page(
            c,
            lib,
            1,
            &MediaParams {
                sort: MediaSort::Colour,
                ..Default::default()
            },
        )
    };
    let task = colour_worker(st.clone());
    let page = st.catalog.read(query).await.unwrap();
    assert_eq!(page.colour_pending, Some(1));
    assert!(page.items[0].blurhash.is_none());
    st.photos.colours.request(lib).await;
    let page = tokio::time::timeout(Duration::from_secs(8), async {
        loop {
            let page = st.catalog.read(query).await.unwrap();
            if page.colour_pending == Some(0) {
                break page;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(page.items[0].photo.id, id);
    assert!(page.items[0].blurhash.is_some());
    st.shutdown.cancel();
    task.await.unwrap();
    assert_eq!(st.catalog.read(query).await.unwrap(), page);
}

async fn setup(dir: &Path) -> (Arc<AppState>, Id, Id) {
    let root = dir.join("Camera");
    std::fs::create_dir(&root).unwrap();
    let path = root.join("test.jpg");
    std::fs::write(&path, JPEG).unwrap();
    let f = File::open(&path).unwrap();
    let identity = FileId::of_file(&f).unwrap();
    let meta = f.metadata().unwrap();
    let stamp = Stamp {
        rel_path: "test.jpg".into(),
        size: meta.len(),
        mtime_ns: mtime_ns(&meta),
        dev: identity.dev,
        ino: identity.ino,
    };
    let info = flux_photo::probe(f, stamp.size, stamp.mtime_ns).unwrap().0;
    let cfg = Config::for_tests(dir.join("data"));
    let (st, _) = build_state(cfg, Instant::now(), None).await.unwrap();
    let writer = st.catalog.writer();
    let lib = writer
        .create_library(CreateLibrary {
            name: "Camera".into(),
            kind: LibraryKind::Photos,
            roots: vec![root.to_string_lossy().into_owned()],
        })
        .await
        .unwrap()
        .id;
    let root = st
        .catalog
        .read(flux_catalog::scan_support::list_roots)
        .await
        .unwrap()[0]
        .id;
    writer
        .apply_photos(
            root,
            vec![Update {
                file: stamp,
                info,
                previous: None,
            }],
            vec![],
        )
        .await
        .unwrap();
    let page = st
        .catalog
        .read(move |c| photos::page(c, lib, None, None, 1))
        .await
        .unwrap();
    (st, lib, page.photos[0].id)
}

#[tokio::test]
async fn a_queued_thumbnail_never_holds_up_its_preview() {
    let dir = tempfile::tempdir().unwrap();
    let (st, _, id) = setup(dir.path()).await;
    let store = st.photos.clone();
    let blocked = acquire(&store.tiles, store.tiles.available_permits() as u32)
        .await
        .unwrap();
    let src = st.catalog.read(move |c| photos::source(c, id)).await.unwrap();
    let task = {
        let store = store.clone();
        tokio::spawn(async move { store.render(src, Rendition::Thumb).await })
    };
    tokio::time::timeout(Duration::from_secs(5), async {
        while store.gates.iter().all(|gate| gate.try_lock().is_ok()) {
            tokio::task::yield_now().await;
        }
        let src = st.catalog.read(move |c| photos::source(c, id)).await.unwrap();
        let preview = store.render(src, Rendition::Preview).await.unwrap();
        assert!(preview.starts_with(&[0xff, 0xd8]));
    })
    .await
    .expect("preview waited for the blocked thumbnail queue");
    assert!(!task.is_finished());
    drop(blocked);
    assert!(task.await.unwrap().is_ok());
    assert_eq!(store.decodes.available_permits(), store.concurrency as usize);
    assert_eq!(store.reads.available_permits(), store.concurrency as usize);
    st.shutdown.cancel();
}

#[tokio::test]
async fn a_long_import_warms_checked_landing_photos_before_the_last_header() {
    let dir = tempfile::tempdir().unwrap();
    let (st, library_id, id) = setup(dir.path()).await;
    let worker = warm_recent(st.clone());
    let src = st.catalog.read(move |c| photos::source(c, id)).await.unwrap();
    let thumb = cache_key(&src, Rendition::Thumb);
    let mut status = flux_catalog::read::idle_status();
    status.state = ScanState::Scanning;
    status.started_at = Some(flux_catalog::now_ms());
    status.items_added = 50_000;
    status.files_total = Some(50_000);
    status.items_updated = 96;
    st.events.send(Event::ScanProgress { library_id, status });
    tokio::time::timeout(Duration::from_secs(5), async {
        while st.photos.cache.get(&thumb).is_none() {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .expect("landing page waited for the entire scan");
    st.shutdown.cancel();
    worker.await.unwrap();
}

#[tokio::test]
async fn idle_scan_warms_only_thumbnails_and_a_fresh_store_can_serve_them_offline() {
    let dir = tempfile::tempdir().unwrap();
    let (st, library_id, id) = setup(dir.path()).await;
    let worker = warm_recent(st.clone());
    let src = st.catalog.read(move |c| photos::source(c, id)).await.unwrap();
    let thumb = cache_key(&src, Rendition::Thumb);
    let preview = cache_key(&src, Rendition::Preview);
    let mut status = flux_catalog::read::idle_status();
    status.items_added = 1;
    st.events.send(Event::ScanProgress { library_id, status });
    let bytes = tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            if let Some(bytes) = st.photos.cache.get(&thumb) {
                break bytes;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .expect("no thumbnail after scan");
    assert!(st.photos.cache.get(&preview).is_none());
    st.shutdown.cancel();
    worker.await.unwrap();
    std::fs::rename(dir.path().join("Camera"), dir.path().join("offline")).unwrap();
    let cold = Arc::new(Store::new(&dir.path().join("data")));
    assert_eq!(cold.render(src, Rendition::Thumb).await.unwrap(), bytes);
}
