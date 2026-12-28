//! Read-only timeline and image delivery. Only IDs cross the API. The
//! original is an explicit download, never the grid or preview fallback.
mod cache;
mod colour;
pub(crate) use colour::colour_worker;
#[cfg(test)]
mod tests;

use std::collections::HashMap;
use std::fs::File;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::io::{Read, Seek};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use axum::body::Body;
use axum::extract::{rejection::QueryRejection, Path as UrlPath, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use bytes::Bytes;
use flux_catalog::photos::{self, Source};
use flux_core::api::{Event, Id, PhotoFilter, PhotoFolderPage, PhotoMonth, PhotoPage, ScanState};
use flux_core::file_id::{mtime_ns, FileId};
use flux_photo::Rendition;
use futures::StreamExt;
use serde::Deserialize;
use tokio::sync::{broadcast, Mutex, OwnedSemaphorePermit, Semaphore};
use tokio::task::spawn_blocking;

use crate::error::{ApiError, ApiResult};
use crate::state::{AppState, Caller};
use flux_core::api::{MediaPage, MediaParams, MediaSort};

pub(crate) async fn browse(
    State(st): State<Arc<AppState>>,
    caller: Caller,
    UrlPath(id): UrlPath<Id>,
    query: Result<Query<MediaParams>, QueryRejection>,
) -> ApiResult<Json<MediaPage>> {
    let Query(q) = query?;
    let user = st.user_id(&caller).await?;
    if q.sort == MediaSort::Colour
        && q.media != PhotoFilter::Photos
        && st
            .catalog
            .read(move |c| photos::video_colours_missing(c, id))
            .await?
    {
        // Use the existing hashes even on servers without background jobs.
        // Yield the writer between batches on the first sort after upgrade.
        while st.catalog.writer().video_colours(id).await? == 512 {
            if st.shutdown.is_cancelled() {
                return Err(ApiError::unavailable("Server is stopping"));
            }
        }
    }
    let mut page = st
        .catalog
        .read(move |c| photos::media_page(c, id, user, &q))
        .await?;
    if page.colour_pending.is_some_and(|n| n > 0) {
        if st.cfg.jobs {
            st.photos.colours.request(id).await;
        } else {
            page.colour_paused = true;
        }
    }
    Ok(Json(page))
}

#[derive(Deserialize)]
pub(crate) struct PageQuery {
    #[serde(default)]
    media: PhotoFilter,
    cursor: Option<String>,
    month: Option<i64>,
    folder: Option<Id>,
    limit: Option<usize>,
}

pub(crate) async fn page(
    State(st): State<Arc<AppState>>,
    UrlPath(id): UrlPath<Id>,
    query: Result<Query<PageQuery>, QueryRejection>,
) -> ApiResult<Json<PhotoPage>> {
    let Query(q) = query?;
    let page = st
        .catalog
        .read(move |c| {
            let limit = q.limit.unwrap_or(96);
            match (q.folder, q.month) {
                (None, month) => photos::filtered_page(c, id, q.cursor.as_deref(), month, limit, q.media),
                (Some(folder), None) => {
                    photos::filtered_folder_page(c, id, folder, q.cursor.as_deref(), limit, q.media)
                }
                _ => Err(flux_catalog::CatalogError::Invalid(
                    "Specify a folder or a month".into(),
                )),
            }
        })
        .await?;
    Ok(Json(page))
}

#[derive(Deserialize)]
pub(crate) struct FoldersQuery {
    #[serde(default)]
    media: PhotoFilter,
    cursor: Option<String>,
    q: Option<String>,
    limit: Option<usize>,
}

pub(crate) async fn folders(
    State(st): State<Arc<AppState>>,
    UrlPath(id): UrlPath<Id>,
    query: Result<Query<FoldersQuery>, QueryRejection>,
) -> ApiResult<Json<PhotoFolderPage>> {
    let Query(q) = query?;
    Ok(Json(
        st.catalog
            .read(move |c| {
                photos::filtered_folders(
                    c,
                    id,
                    q.cursor.as_deref(),
                    q.q.as_deref().unwrap_or_default(),
                    q.limit.unwrap_or(48),
                    q.media,
                )
            })
            .await?,
    ))
}

#[derive(Deserialize)]
pub(crate) struct MonthsQuery {
    #[serde(default)]
    media: PhotoFilter,
}

pub(crate) async fn months(
    State(st): State<Arc<AppState>>,
    UrlPath(id): UrlPath<Id>,
    query: Result<Query<MonthsQuery>, QueryRejection>,
) -> ApiResult<Json<Vec<PhotoMonth>>> {
    let Query(q) = query?;
    Ok(Json(
        st.catalog
            .read(move |c| photos::filtered_months(c, id, q.media))
            .await?,
    ))
}

#[derive(Deserialize)]
pub(crate) struct Version {
    v: Option<String>,
}

pub(crate) async fn image(
    State(st): State<Arc<AppState>>,
    UrlPath((id, size)): UrlPath<(Id, String)>,
    query: Result<Query<Version>, QueryRejection>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let Query(q) = query?;
    let size = match size.as_str() {
        "thumb" => Some(Rendition::Thumb),
        "preview" => Some(Rendition::Preview),
        "original" => None,
        _ => return Err(ApiError::not_found("Unknown photo size")),
    };
    let _slot = st
        .photos
        .requests
        .try_acquire()
        .map_err(|_| ApiError::unavailable("Photo queue is full"))?;
    let src = st.catalog.read(move |c| photos::source(c, id)).await?;
    if q.v.as_ref().is_some_and(|v| v != &src.version) {
        return Err(ApiError::gone("Photo has changed"));
    }
    let Some(size) = size else {
        let permit = st
            .photos
            .downloads
            .clone()
            .try_acquire_owned()
            .map_err(|_| ApiError::unavailable("Too many photo downloads"))?;
        return original(src, permit).await;
    };
    let etag = format!("\"photo-{}-{}-{}\"", id, src.version, size.edge());
    let fresh = headers
        .get(header::IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.split(',').any(|s| s.trim() == etag || s.trim() == "*"));
    let mut response = if fresh {
        StatusCode::NOT_MODIFIED.into_response()
    } else {
        let bytes = st.photos.render(src, size).await?;
        ([(header::CONTENT_TYPE, "image/jpeg")], bytes).into_response()
    };
    let h = response.headers_mut();
    h.insert(
        header::CACHE_CONTROL,
        if q.v.is_some() {
            "private, max-age=31536000, immutable".parse().unwrap()
        } else {
            "private, no-cache".parse().unwrap()
        },
    );
    h.insert(header::ETAG, etag.parse().unwrap());
    h.insert(header::X_CONTENT_TYPE_OPTIONS, "nosniff".parse().unwrap());
    h.insert("cross-origin-resource-policy", "same-origin".parse().unwrap());
    Ok(response)
}

/// Check both containment and the handle that will actually be read. A
/// post-scan rename, symlink substitution or in-place edit fails closed.
fn open(src: &Source) -> ApiResult<File> {
    if !src.available {
        return Err(ApiError::unavailable("Photo folder is offline"));
    }
    let missing = || ApiError::gone("Photo is no longer available. Rescan the library.");
    let root = Path::new(&src.root).canonicalize().map_err(|_| missing())?;
    let path = root
        .join(&src.file.rel_path)
        .canonicalize()
        .map_err(|_| missing())?;
    if !path.starts_with(&root) {
        return Err(missing());
    }
    let file = File::open(&path).map_err(|_| missing())?;
    let meta = file.metadata().map_err(|_| missing())?;
    let id = FileId::of_file(&file).map_err(|_| missing())?;
    if !meta.is_file()
        || meta.len() != src.file.size
        || meta.len() > flux_photo::MAX_BYTES
        || mtime_ns(&meta) != src.file.mtime_ns
        || ((!src.pending || src.file.ino != 0) && (id.dev, id.ino) != (src.file.dev, src.file.ino))
    {
        return Err(missing());
    }
    Ok(file)
}

fn failed(_: tokio::task::JoinError) -> ApiError {
    ApiError::internal("Photo worker failed")
}

/// A name from discovery is not proof of image content. Use the scanner's
/// limits and format checks before decoding or handing out any original.
fn check_header(input: impl Read + Seek, src: &Source) -> ApiResult<flux_core::PhotoInfo> {
    let (info, _) = flux_photo::probe(input, src.file.size, src.file.mtime_ns)
        .map_err(|_| ApiError::unavailable("Could not read photo header"))?;
    info.ok_or_else(|| ApiError::new(StatusCode::UNPROCESSABLE_ENTITY, "Invalid photo header"))
}

async fn original(src: Source, permit: OwnedSemaphorePermit) -> ApiResult<Response> {
    let name = src.file.rel_path.rsplit('/').next().unwrap_or("photo");
    let encoded: String = name
        .bytes()
        .map(|b| {
            if b.is_ascii_alphanumeric() || b"-._~".contains(&b) {
                (b as char).to_string()
            } else {
                format!("%{b:02X}")
            }
        })
        .collect();
    let len = src.file.size;
    let (f, permit) = spawn_blocking(move || -> ApiResult<_> {
        let mut file = open(&src)?;
        if src.pending {
            // Avoid waiting behind an entire initial import. Validate and
            // stream the very same handle, without changing scanner state.
            check_header(&mut file, &src)?;
            file.rewind()
                .map_err(|_| ApiError::unavailable("Could not read original photo"))?;
        }
        Ok((file, permit))
    })
    .await
    .map_err(failed)??;
    let stream =
        tokio_util::io::ReaderStream::new(tokio::io::AsyncReadExt::take(tokio::fs::File::from_std(f), len));
    // Keep the permit for the lifetime of the file handle, even when a
    // slow client hasn't started reading the body yet.
    let body = Body::from_stream(stream.map(move |chunk| {
        let _keep_alive = &permit;
        chunk
    }));
    Ok((
        [
            (header::CONTENT_TYPE, "application/octet-stream".to_string()),
            (header::CONTENT_LENGTH, len.to_string()),
            (header::CACHE_CONTROL, "private, no-store".to_string()),
            (
                header::CONTENT_DISPOSITION,
                format!("attachment; filename*=UTF-8''{encoded}"),
            ),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff".to_string()),
            (
                header::HeaderName::from_static("cross-origin-resource-policy"),
                "same-origin".to_string(),
            ),
        ],
        body,
    )
        .into_response())
}

struct Input {
    bytes: Vec<u8>,
    orientation: u8,
    pixels: u64,
}

fn read_input(src: &Source) -> ApiResult<Input> {
    let mut f = open(src)?;
    let mut bytes = vec![0; src.file.size as usize];
    f.read_exact(&mut bytes)
        .map_err(|_| ApiError::unavailable("Could not read photo"))?;
    // A discovery row has no trusted format, dimensions or orientation.
    // Probe these bytes before admitting the decode.
    let (orientation, pixels) = if src.pending {
        let info = check_header(std::io::Cursor::new(&bytes), src)?;
        (info.orientation, u64::from(info.width) * u64::from(info.height))
    } else {
        (src.orientation, src.pixels)
    };
    Ok(Input {
        bytes,
        orientation,
        pixels,
    })
}

async fn acquire(pool: &Arc<Semaphore>, n: u32) -> ApiResult<OwnedSemaphorePermit> {
    pool.clone()
        .acquire_many_owned(n)
        .await
        .map_err(|_| ApiError::unavailable("Server is stopping"))
}

// An AUTOINCREMENT ID survives header enrichment and is retired on
// replacement. A path discriminator also protects against a new catalog
// reusing the cache directory. Never persist paths in derivative keys.
fn cache_key(src: &Source, size: Rendition) -> String {
    let mut path = DefaultHasher::new();
    (&src.root, &src.file.rel_path).hash(&mut path);
    format!("p{}-{}-{:x}-{}", src.id, src.version, path.finish(), size.edge())
}

const REQUEST_LIMIT: usize = 256;

pub(crate) struct Store {
    colours: colour::Queue,
    cache: cache::Cache,
    // Sharded single-flight locks. No per-photo state retained when idle.
    gates: Vec<Arc<Mutex<()>>>,
    tiles: Arc<Semaphore>,
    reads: Arc<Semaphore>,
    decodes: Arc<Semaphore>,
    downloads: Arc<Semaphore>,
    concurrency: u32,
    requests: Semaphore,
}

impl Store {
    pub fn new(dir: &Path) -> Self {
        let n = std::thread::available_parallelism().map_or(2, |n| n.get().clamp(1, 4));
        Self {
            colours: colour::Queue::default(),
            cache: cache::Cache::new(dir),
            gates: (0..512).map(|_| Arc::new(Mutex::new(()))).collect(),
            tiles: Arc::new(Semaphore::new(2 * n)),
            reads: Arc::new(Semaphore::new(n)),
            decodes: Arc::new(Semaphore::new(n)),
            downloads: Arc::new(Semaphore::new(16)),
            concurrency: n as u32,
            requests: Semaphore::new(REQUEST_LIMIT),
        }
    }

    async fn render(self: &Arc<Self>, src: Source, size: Rendition) -> ApiResult<Bytes> {
        let key = cache_key(&src, size);
        // A preview need not wait for its own thumbnail in a long queue.
        let shard = (src.id as usize % (self.gates.len() / 2)) * 2 + usize::from(size == Rendition::Preview);
        let gate = self.gates[shard].clone().lock_owned().await;
        let store = self.clone();
        let lookup = key.clone();
        if let Some(data) = spawn_blocking(move || store.cache.get(&lookup))
            .await
            .map_err(failed)?
        {
            return Ok(data);
        }
        // Thumbnails can saturate the machine, but only a few can queue
        // ahead of a preview. Read and decode in separate bounded stages.
        let tile = if size == Rendition::Thumb {
            Some(acquire(&self.tiles, 1).await?)
        } else {
            None
        };
        let large_file = src.file.size > 8 * 1024 * 1024;
        let read = acquire(&self.reads, if large_file { self.concurrency } else { 1 }).await?;
        let (input, read, gate, tile) =
            spawn_blocking(move || read_input(&src).map(|input| (input, read, gate, tile)))
                .await
                .map_err(failed)??;
        // Keep the I/O permit while waiting, so the backlog of compressed
        // buffers is bounded too. Large inputs and decodes run alone.
        let n = if large_file || input.pixels > 24_000_000 {
            self.concurrency
        } else if input.pixels > 16_000_000 {
            self.concurrency.div_ceil(2)
        } else {
            1
        };
        let permit = acquire(&self.decodes, n).await?;
        let held = large_file.then_some(read);
        let store = self.clone();
        spawn_blocking(move || {
            // Even a disconnected client keeps its permits until the
            // blocking work is done.
            let _guards = (permit, gate, tile, held);
            let bytes = flux_photo::render(&input.bytes, input.orientation, size)
                .ok_or_else(|| ApiError::new(StatusCode::UNPROCESSABLE_ENTITY, "Could not decode photo"))?;
            let bytes = Bytes::from(bytes);
            store.cache.put(key, bytes.clone());
            Ok(bytes)
        })
        .await
        .map_err(failed)?
    }
}

/// Warm only the landing screen. On a long first import, warm the first
/// few checked rows early, then revisit the final order when the scan ends.
pub(crate) fn warm_recent(st: Arc<AppState>) -> tokio::task::JoinHandle<()> {
    let mut rx = st.events.subscribe();
    tokio::spawn(async move {
        let mut warmed = HashMap::new();
        loop {
            let event = tokio::select! {
                _=st.shutdown.cancelled()=>return,
                ev=rx.recv()=>match ev {
                    Ok(e)=>e,
                    Err(broadcast::error::RecvError::Lagged(_))=>continue,
                    Err(broadcast::error::RecvError::Closed)=>return,
                }
            };
            let Event::ScanProgress { library_id, status } = event else {
                continue;
            };
            let limit = if status.state != ScanState::Scanning {
                warmed.remove(&library_id);
                if !matches!(status.state, ScanState::Idle | ScanState::Watching)
                    || status.items_added + status.items_updated == 0
                {
                    continue;
                }
                96
            } else if status.files_total.is_some_and(|n| n >= 2000)
                && status.items_added >= 96
                && status.items_updated > 0
                && warmed.insert(library_id, status.started_at) != Some(status.started_at)
            {
                24
            } else {
                continue;
            };
            let Ok(page) = st
                .catalog
                .read(move |c| photos::page(c, library_id, None, None, limit))
                .await
            else {
                continue;
            };
            for photo in page.photos {
                if st.shutdown.is_cancelled() || st.activity.media_idle_ms() < 5000 {
                    break;
                }
                if photo.video.is_some() || !photo.available || photo.metadata_pending {
                    continue;
                }
                if st.photos.decodes.available_permits() == 0
                    || st.photos.requests.available_permits() < REQUEST_LIMIT
                {
                    break;
                }
                if let Ok(src) = st.catalog.read(move |c| photos::source(c, photo.id)).await {
                    let _ = st.photos.render(src, Rendition::Thumb).await;
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        }
    })
}
