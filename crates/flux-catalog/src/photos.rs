//! Still images have no assets, watch history or video jobs. A combined
//! library also projects each home video into this same chronological
//! index, retaining the item graph as the source of truth for playback.
use flux_core::api::{
    Id, Photo, PhotoFilter, PhotoFolder, PhotoFolderPage, PhotoMonth, PhotoPage, TimelineVideo,
};
use flux_core::{LibraryKind, PhotoInfo};
use rusqlite::{params, Connection, OptionalExtension};

use crate::{CatalogError, Request, Result, Writer};

mod browse;
mod colour;
pub use browse::media_page;
pub use colour::{colour_batch, pending_colours, video_colours_missing, ColourSample};

/// Build the same accent-folded filename key on upgrade and on a new
/// import. Run inside the transaction changing the library kind.
pub(crate) fn backfill_search(c: &Connection, library: Option<Id>) -> Result<()> {
    let mut names = c.prepare(
        "SELECT id,rel_path FROM photo WHERE media IS NOT NULL AND taken IS NOT NULL
         AND search_key IS NULL AND (?1 IS NULL OR library_id=?1) AND id>?2 ORDER BY id LIMIT 512",
    )?;
    let mut save = c.prepare("UPDATE photo SET search_key=? WHERE id=?")?;
    let mut after = 0;
    loop {
        let rows = names
            .query_map(params![library, after], |r| {
                Ok((r.get::<_, Id>(0)?, r.get::<_, String>(1)?))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        if rows.is_empty() {
            return Ok(());
        }
        for (id, path) in rows {
            let name = path.rsplit('/').next().unwrap_or_default();
            save.execute(params![crate::group::normalize_title(name), id])?;
            after = id;
        }
    }
}

#[derive(Debug)]
pub struct Stamp {
    pub rel_path: String,
    pub size: u64,
    pub mtime_ns: i64,
    pub dev: u64,
    pub ino: u64,
}

#[derive(Debug, Clone, Copy)]
pub struct Existing {
    pub id: Id,
    pub valid: bool,
    pub pending: bool,
    pub unchanged: bool,
}

/// Compare a bounded batch of directory entries in a single read snapshot.
/// Windows listings have no file ID. Keep the opened handle's identity for
/// serving, but compare just mtime and size on those listings.
pub fn compare(c: &Connection, root: Id, files: &[Stamp]) -> Result<Vec<Option<Existing>>> {
    let tx = c.unchecked_transaction()?;
    let mut q = tx.prepare_cached(
        "SELECT id, taken IS NOT NULL, size, mtime_ns, dev, ino, pending FROM photo WHERE video_item_id IS NULL AND root_id=? AND rel_path=?",
    )?;
    let mut result = Vec::with_capacity(files.len());
    for f in files {
        result.push(
            q.query_row(params![root, f.rel_path], |r| {
                Ok(Existing {
                    id: r.get(0)?,
                    valid: r.get(1)?,
                    pending: r.get(6)?,
                    unchanged: f.size == r.get::<_, i64>(2)? as u64
                        && f.mtime_ns == r.get::<_, i64>(3)?
                        && (f.ino == 0
                            || (f.dev == r.get::<_, i64>(4)? as u64 && f.ino == r.get::<_, i64>(5)? as u64)),
                })
            })
            .optional()?,
        );
    }
    Ok(result)
}

pub struct Update {
    pub file: Stamp,
    pub previous: Option<Existing>,
    pub info: Option<PhotoInfo>,
}

#[derive(Debug, Default)]
pub struct Changes {
    pub added: u64,
    pub changed: u64,
    pub enriched: u64,
    pub removed: u64,
}

/// Lexicographically sortable, case-insensitive filename with numeric runs
/// compared as integers (2 before 10). Computed once, not during each query.
fn name_key(name: &str) -> Vec<u8> {
    let lowercase = name.to_lowercase();
    let mut key = Vec::with_capacity(name.len() + 4);
    for run in lowercase
        .as_bytes()
        .chunk_by(|a, b| a.is_ascii_digit() == b.is_ascii_digit())
    {
        if run[0].is_ascii_digit() {
            let start = run.iter().position(|&b| b != b'0').unwrap_or(run.len() - 1);
            let digits = &run[start..];
            key.push(b'0');
            key.extend_from_slice(&(digits.len() as u32).to_be_bytes());
            key.extend_from_slice(digits);
        } else {
            key.extend_from_slice(run);
        }
    }
    key
}

impl Writer {
    /// Opt in to one camera roll without recreating the library, files,
    /// play history or photo IDs. Backfill and change kind atomically. A
    /// Quick scan can then discover whichever media used to be excluded.
    pub fn enable_timeline(&self, library: Id, from: LibraryKind) -> Request<flux_core::api::Library> {
        self.exec(move |c| {
            let current =
                || crate::read::library(c, library)?.ok_or_else(|| CatalogError::NotFound("library".into()));
            if !matches!(from, LibraryKind::Photos | LibraryKind::Videos) {
                return Err(CatalogError::Invalid(
                    "Expected a Photos or Videos library".into(),
                ));
            }
            let before = current()?;
            if before.kind == LibraryKind::PhotosVideos {
                return Ok(before);
            }
            if before.kind != from {
                return Err(CatalogError::Invalid(
                    "Library kind changed. Refresh the library list.".into(),
                ));
            }
            c.execute("UPDATE library SET kind='photos_videos' WHERE id=?", [library])?;
            if from == LibraryKind::Photos {
                // Counts are unchanged. Populate the partial filter indexes.
                c.execute(
                    "UPDATE photo SET media=0 WHERE library_id=? AND media IS NULL",
                    [library],
                )?;
                backfill_search(c, Some(library))?;
            } else {
                // Stream the existing items without collecting their IDs.
                project_videos(
                    c,
                    "SELECT id, library_id, duration_ms FROM item
                                    WHERE library_id=? AND parent_id IS NULL",
                    library,
                )?;
            }
            current()
        })
    }

    /// Only a photo root can receive photo rows. Old IDs are compare-and-swap
    /// guards: an overlapping scan cannot erase a newer observation.
    pub fn apply_photos(&self, root: Id, updates: Vec<Update>, missing: Vec<Id>) -> Request<Changes> {
        self.exec_quiet(move |c| apply(c, root, updates, missing))
    }
}

fn folder_id(c: &Connection, library: Id, root: Id, path: &str, dir: &str) -> Result<Id> {
    if let Some(id) = c
        .prepare_cached("SELECT id FROM photo_folder WHERE root_id=? AND rel_path=?")?
        .query_row(params![root, dir], |r| r.get(0))
        .optional()?
    {
        return Ok(id);
    }
    Ok(c.prepare_cached(
        "INSERT INTO photo_folder(library_id, root_id, rel_path, sort_key, search_key)
         VALUES(?,?,?,?,?) RETURNING id",
    )?
    .query_row(
        params![
            library,
            root,
            dir,
            name_key(dir),
            display_path(path, dir).to_lowercase()
        ],
        |r| r.get(0),
    )?)
}

fn apply(c: &Connection, root: Id, updates: Vec<Update>, missing: Vec<Id>) -> Result<Changes> {
    let (library, path, combined): (Id, String, bool) = c
        .prepare_cached(
            "SELECT l.id, r.path, l.kind='photos_videos' FROM library l JOIN root r ON l.id=r.library_id
             WHERE r.id=? AND l.kind IN ('photos','photos_videos')",
        )?
        .query_row([root], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
        .optional()?
        .ok_or_else(|| CatalogError::Invalid("Expected a photo root".into()))?;
    let mut last_folder: Option<(String, Id)> = None;
    let mut enrich = c.prepare_cached(
        "UPDATE photo SET taken=?1, embedded_time=?2, format=?3, width=?4, height=?5, orientation=?6,
                          dev=?7, ino=?8, pending=0
         WHERE id=?9 AND root_id=?10 AND pending=1 AND rel_path=?11 AND size=?12 AND mtime_ns=?13",
    )?;
    let mut remove = c.prepare_cached(
        "DELETE FROM photo WHERE id=? AND root_id=? AND video_item_id IS NULL RETURNING taken IS NOT NULL",
    )?;
    let added_at = crate::now_ms();
    let mut insert = c.prepare_cached(
        "INSERT INTO photo(library_id, root_id, rel_path, size, mtime_ns, dev, ino, taken,
                           embedded_time, format, width, height, orientation, folder_id, name_key, pending, media, added_at, search_key)
         VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(root_id, rel_path) WHERE video_item_id IS NULL DO NOTHING",
    )?;
    let mut change = Changes::default();
    for Update {
        file: f,
        previous,
        info,
    } in updates
    {
        if let Some(old) = previous {
            if let Some(facts) = info.filter(|i| old.pending && old.unchanged && !i.pending) {
                change.enriched += enrich.execute(params![
                    facts.taken,
                    facts.from_exif,
                    facts.format,
                    facts.width,
                    facts.height,
                    facts.orientation,
                    f.dev as i64,
                    f.ino as i64,
                    old.id,
                    root,
                    f.rel_path,
                    f.size as i64,
                    f.mtime_ns,
                ])? as u64;
                continue;
            }
            if !remove.exists([old.id, root])? {
                continue;
            }
        }
        let (folder, key) = if info.is_some() {
            let (dir, name) = f.rel_path.rsplit_once('/').unwrap_or(("", &f.rel_path));
            let id = if let Some((_, id)) = last_folder.as_ref().filter(|(path, _)| path == dir) {
                *id
            } else {
                let id = folder_id(c, library, root, &path, dir)?;
                last_folder = Some((dir.to_owned(), id));
                id
            };
            (Some(id), Some(name_key(name)))
        } else {
            (None, None)
        };
        let n = insert.execute(params![
            library,
            root,
            f.rel_path,
            f.size as i64,
            f.mtime_ns,
            f.dev as i64,
            f.ino as i64,
            info.map(|i| i.taken),
            info.map(|i| i.from_exif),
            info.map(|i| i.format),
            info.map(|i| i.width),
            info.map(|i| i.height),
            info.map(|i| i.orientation),
            folder,
            key,
            info.is_some_and(|i| i.pending),
            combined.then_some(0),
            added_at,
            (combined && info.is_some())
                .then(|| crate::group::normalize_title(f.rel_path.rsplit('/').next().unwrap_or_default())),
        ])?;
        if n != 0 {
            match (previous.is_some_and(|p| p.valid), info.is_some()) {
                (true, true) => change.changed += 1,
                (true, false) => change.removed += 1,
                (false, true) => change.added += 1,
                (false, false) => {}
            }
        }
    }
    for id in missing {
        if remove.query_row([id, root], |r| r.get::<_, bool>(0)).optional()? == Some(true) {
            change.removed += 1;
        }
    }
    if change.changed + change.removed > 0 {
        c.prepare_cached("DELETE FROM photo_folder WHERE library_id=? AND n=0")?
            .execute([library])?;
    }
    Ok(change)
}

/// Called inside the video writer's transaction, after it has settled
/// moves, multi-part stacks, duration and availability. Project exactly
/// one representative file per home video. An offline file stays visible.
/// Deleting an item cascades to its timeline entry.
pub(crate) fn sync_videos(c: &Connection, touched: &std::collections::BTreeSet<Id>) -> Result<()> {
    if touched.is_empty()
        || !c
            .prepare_cached("SELECT 1 FROM library WHERE kind='photos_videos' LIMIT 1")?
            .exists([])?
    {
        return Ok(());
    }
    project_videos(
        c,
        "SELECT i.id, i.library_id, i.duration_ms FROM item i JOIN library l ON l.id=i.library_id
         WHERE i.id IN (SELECT value FROM json_each(?)) AND l.kind='photos_videos'",
        serde_json::to_string(touched)?,
    )
}

fn project_videos(c: &Connection, sql: &str, parameter: impl rusqlite::ToSql) -> Result<()> {
    let mut selected = c.prepare_cached(sql)?;
    let mut file = c.prepare_cached(
        "SELECT r.id, r.path, f.rel_path, f.size, f.mtime_ns, COALESCE(a.width,0), COALESCE(a.height,0),
                CASE WHEN json_valid(m.probe) THEN json_extract(m.probe,'$.creation_time_s') END
         FROM asset a JOIN file f ON f.id=a.file_id JOIN root r ON r.id=f.root_id
         LEFT JOIN file_meta m ON m.file_id=f.id
         WHERE a.item_id=?1 AND r.library_id=?2 AND f.state<>'missing'
         ORDER BY a.part, a.id LIMIT 1",
    )?;
    let mut remove = c.prepare_cached("DELETE FROM photo WHERE video_item_id=?")?;
    let mut insert = c.prepare_cached(
        "INSERT INTO photo(library_id,root_id,rel_path,size,mtime_ns,dev,ino,folder_id,name_key,
                           taken,embedded_time,format,width,height,orientation,media,video_item_id,duration_ms,added_at,search_key)
         VALUES(?1,?2,?3,?4,?5,0,0,?6,?7,
                CAST(strftime('%Y%m%d%H%M%S',COALESCE(?8,?5/1000000000),'unixepoch') AS INTEGER),
                ?8 IS NOT NULL,?9,?10,?11,1,1,?12,?13,(SELECT added_at FROM item WHERE id=?12),?14)
         ON CONFLICT(video_item_id) WHERE video_item_id IS NOT NULL DO UPDATE SET
            root_id=excluded.root_id, rel_path=excluded.rel_path, size=excluded.size,
            mtime_ns=excluded.mtime_ns, folder_id=excluded.folder_id, name_key=excluded.name_key,
            taken=excluded.taken, embedded_time=excluded.embedded_time, format=excluded.format,
            width=excluded.width, height=excluded.height, duration_ms=excluded.duration_ms,
            search_key=excluded.search_key
         WHERE (root_id,rel_path,size,mtime_ns,taken,embedded_time,width,height,duration_ms)
            IS NOT (excluded.root_id,excluded.rel_path,excluded.size,excluded.mtime_ns,excluded.taken,
                    excluded.embedded_time,excluded.width,excluded.height,excluded.duration_ms)")?;
    let mut libs = std::collections::BTreeSet::new();
    let mut rows = selected.query([parameter])?;
    while let Some(row) = rows.next()? {
        let item = row.get::<_, Id>(0)?;
        let lib = row.get::<_, Id>(1)?;
        let duration = row.get::<_, Option<i64>>(2)?;
        libs.insert(lib);
        let mut entries = file.query([item, lib])?;
        let Some(f) = entries.next()? else {
            remove.execute([item])?;
            continue;
        };
        let root = f.get::<_, Id>(0)?;
        let path = f.get::<_, String>(1)?;
        let rel = f.get::<_, String>(2)?;
        let (dir, name) = rel.rsplit_once('/').unwrap_or(("", &rel));
        let folder = folder_id(c, lib, root, &path, dir)?;
        let format = name
            .rsplit_once('.')
            .map_or("video", |(_, ext)| ext)
            .to_ascii_lowercase();
        insert.execute(params![
            lib,
            root,
            rel,
            f.get::<_, i64>(3)?,
            f.get::<_, i64>(4)?,
            folder,
            name_key(name),
            f.get::<_, Option<i64>>(7)?,
            format,
            f.get::<_, i64>(5)?,
            f.get::<_, i64>(6)?,
            item,
            duration,
            crate::group::normalize_title(name)
        ])?;
    }
    for lib in libs {
        c.prepare_cached("DELETE FROM photo_folder WHERE library_id=? AND n=0")?
            .execute([lib])?;
    }
    Ok(())
}

/// Durable, bounded work list for header extraction. An interrupted scan
/// resumes without reopening files that already have metadata.
pub fn pending(c: &Connection, root: Id, after: Id, limit: usize) -> Result<Vec<(Stamp, Existing)>> {
    let mut q = c.prepare_cached(
        "SELECT id, rel_path, size, mtime_ns, dev, ino FROM photo
         WHERE root_id=? AND pending=1 AND id>? ORDER BY id LIMIT ?",
    )?;
    let rows = q.query_map(params![root, after, limit.clamp(1, 512) as i64], pending_row)?;
    Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
}

/// Check the initial timeline page first on a slow disk. Apply LIMIT
/// *before* filtering pending rows. Even a nearly-complete import must
/// visit at most 96 timeline entries to decide what to prioritize.
pub fn landing_pending(c: &Connection, library: Id) -> Result<Vec<(Id, Stamp, Existing)>> {
    let mut q = c.prepare_cached(
        "SELECT id, rel_path, size, mtime_ns, dev, ino, root_id FROM (
           SELECT id, rel_path, size, mtime_ns, dev, ino, root_id, pending FROM photo
           WHERE library_id=? AND taken IS NOT NULL ORDER BY taken DESC, id DESC LIMIT 96
         ) WHERE pending=1",
    )?;
    let rows = q.query_map([library], |r| {
        let (file, old) = pending_row(r)?;
        Ok((r.get(6)?, file, old))
    })?;
    Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
}

fn pending_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<(Stamp, Existing)> {
    Ok((
        Stamp {
            rel_path: r.get(1)?,
            size: r.get::<_, i64>(2)? as u64,
            mtime_ns: r.get(3)?,
            dev: r.get::<_, i64>(4)? as u64,
            ino: r.get::<_, i64>(5)? as u64,
        },
        Existing {
            id: r.get(0)?,
            valid: true,
            unchanged: true,
            pending: true,
        },
    ))
}

/// Remember the high water mark before the walk. Reconciliation never
/// touches records inserted during it.
pub fn snapshot(c: &Connection, root: Id, dir: &str) -> Result<(Id, usize)> {
    let (prefix, end) = bounds(dir);
    Ok(c.prepare_cached(
        "SELECT (SELECT COALESCE(MAX(id),0) FROM photo), count(*)
        FROM photo WHERE video_item_id IS NULL AND root_id=? AND rel_path>? AND rel_path<?",
    )?
    .query_row(params![root, prefix, end], |r| {
        Ok((r.get(0)?, r.get::<_, i64>(1)? as usize))
    })?)
}

fn bounds(dir: &str) -> (String, rusqlite::types::Value) {
    // In SQLite every TEXT key sorts below a BLOB. '0' follows '/'.
    if dir.is_empty() {
        (String::new(), Vec::<u8>::new().into())
    } else {
        (format!("{dir}/"), format!("{dir}0").into())
    }
}

pub fn known_dir(c: &Connection, root: Id, dir: &str) -> Result<bool> {
    let (prefix, end) = bounds(dir);
    Ok(c.prepare_cached(
        "SELECT 1 FROM photo WHERE video_item_id IS NULL AND root_id=? AND rel_path>? AND rel_path<? LIMIT 1",
    )?
    .exists(params![root, prefix, end])?)
}

/// Called only for an empty directory whose photos would otherwise disappear.
/// Its bare mount point can live on a different device from the missing volume.
pub fn other_device(c: &Connection, root: Id, dir: &str, dev: u64) -> Result<bool> {
    let (prefix, end) = bounds(dir);
    Ok(c.prepare_cached(
        "SELECT 1 FROM photo WHERE video_item_id IS NULL AND root_id=? AND rel_path>? AND rel_path<?
         AND dev<>0 AND dev<>? LIMIT 1",
    )?
    .exists(params![root, prefix, end, dev as i64])?)
}

/// A bounded range of paths. The root index includes the rowid, so comparing
/// a million seen IDs does not require loading the photos themselves.
pub fn paths(c: &Connection, root: Id, after: &str, dir: &str, last_id: Id) -> Result<Vec<(String, Id)>> {
    let (_, end) = bounds(dir);
    let mut q = c.prepare_cached(
        "SELECT rel_path, id FROM photo WHERE video_item_id IS NULL AND root_id=? AND rel_path>? AND rel_path<? AND id<=?
         ORDER BY rel_path LIMIT 2048",
    )?;
    let rows = q.query_map(params![root, after, end, last_id], |r| Ok((r.get(0)?, r.get(1)?)))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

// Only the wire enum selects SQL fragments. Keep a direct equality on
// media, rather than a nullable OR, so sparse filters seek into their own
// partial indexes, including a jump into a large run of identical dates.
fn predicate(filter: PhotoFilter) -> &'static str {
    match filter {
        PhotoFilter::All => "",
        PhotoFilter::Photos => " AND media=0",
        PhotoFilter::Videos => " AND media=1",
    }
}

fn tally(filter: PhotoFilter) -> &'static str {
    match filter {
        PhotoFilter::All => "n",
        PhotoFilter::Photos => "(n-videos)",
        PhotoFilter::Videos => "videos",
    }
}

// Select a landscape video frame when available. CASE avoids any artwork
// lookup for photos. No joins against the rest of the playback graph.
const FIELDS: &str = "p.id,p.rel_path,p.taken,p.embedded_time,p.width,p.height,p.size,p.format,
    r.state='available',p.mtime_ns,p.pending,p.video_item_id,p.duration_ms,
    CASE WHEN p.video_item_id IS NOT NULL THEN (
        SELECT id FROM art WHERE item_id=p.video_item_id AND kind IN ('backdrop','thumb','poster')
        ORDER BY CASE kind WHEN 'backdrop' THEN 0 WHEN 'thumb' THEN 1 ELSE 2 END, pinned DESC,id DESC LIMIT 1
    ) END";

fn require_photos(c: &Connection, library: Id, filter: PhotoFilter) -> Result<PhotoFilter> {
    match c
        .prepare_cached("SELECT kind FROM library WHERE id=?")?
        .query_row([library], |r| r.get::<_, String>(0))
        .optional()?
        .as_deref()
    {
        Some("photos_videos") => Ok(filter),
        Some("photos") if filter == PhotoFilter::Videos => Ok(PhotoFilter::Videos),
        Some("photos") => Ok(PhotoFilter::All),
        Some(_) => Err(CatalogError::Invalid("Expected a photo library".into())),
        None => Err(CatalogError::NotFound("library".into())),
    }
}

pub(crate) fn count(c: &Connection, library: Id) -> Result<i64> {
    Ok(
        c.prepare_cached("SELECT COALESCE(SUM(n),0) FROM photo_month WHERE library_id=?")?
            .query_row([library], |r| r.get(0))?,
    )
}

pub fn months(c: &Connection, library: Id) -> Result<Vec<PhotoMonth>> {
    filtered_months(c, library, PhotoFilter::All)
}

pub fn filtered_months(c: &Connection, library: Id, filter: PhotoFilter) -> Result<Vec<PhotoMonth>> {
    let total = tally(require_photos(c, library, filter)?);
    let mut q = c.prepare_cached(&format!(
        "SELECT month, {total} FROM photo_month WHERE library_id=? AND {total}>0 ORDER BY month DESC"
    ))?;
    let rows = q.query_map([library], |r| {
        Ok(PhotoMonth {
            month: r.get(0)?,
            count: r.get::<_, i64>(1)? as u64,
        })
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

pub const MAX_PAGE: usize = 240;

/// Dates and IDs are both exclusive. A client can jump to a month and
/// continue into adjacent months without downloading an entire bucket.
pub fn page(
    c: &Connection,
    library: Id,
    cursor: Option<&str>,
    month: Option<i64>,
    limit: usize,
) -> Result<PhotoPage> {
    filtered_page(c, library, cursor, month, limit, PhotoFilter::All)
}

pub fn filtered_page(
    c: &Connection,
    library: Id,
    cursor: Option<&str>,
    month: Option<i64>,
    limit: usize,
    filter: PhotoFilter,
) -> Result<PhotoPage> {
    let invalid = || CatalogError::Invalid("Invalid photo cursor or month".into());
    let (newer, date, id) = match (cursor, month) {
        (Some(token), None) => {
            let mut parts = token.split('.');
            let direction = match parts.next() {
                Some("n") => true,
                Some("o") => false,
                _ => return Err(invalid()),
            };
            let mut num = || {
                parts
                    .next()
                    .and_then(|p| p.parse::<i64>().ok())
                    .filter(|&x| x > 0)
                    .ok_or_else(invalid)
            };
            let pair = (direction, num()?, num()?);
            if parts.next().is_some() {
                return Err(invalid());
            }
            pair
        }
        (None, Some(m)) if (100001..=999912).contains(&m) && (1..=12).contains(&(m % 100)) => {
            (false, (m + 1) * 100_000_000, 0)
        }
        (None, None) => (false, i64::MAX, i64::MAX),
        _ => return Err(invalid()),
    };
    let tx = c.unchecked_transaction()?;
    let filter = require_photos(&tx, library, filter)?;
    let media = predicate(filter);
    let limit = limit.clamp(1, MAX_PAGE);
    let (op, order) = if newer { (">", "ASC") } else { ("<", "DESC") };
    // SQLite stops the row-value seek at taken when the last key is
    // an INTEGER PRIMARY KEY (rowid). In a bulk import that can walk a
    // million ties. Seek the remainder of that second first, then issue
    // a range seek only if we still have room. Both use photo_timeline.
    let mut photos = Vec::with_capacity(limit + 1);
    for ties in [true, false] {
        if ties && cursor.is_none() {
            continue;
        }
        let predicate = if ties {
            format!("p.taken=?2 AND p.id {op} ?3")
        } else {
            format!("p.taken {op} ?2")
        };
        let mut q = tx.prepare_cached(&format!(
            "SELECT {FIELDS}
             FROM photo p JOIN root r ON r.id=p.root_id
             WHERE p.library_id=?1{media} AND {predicate}
             ORDER BY p.taken {order}, p.id {order} LIMIT ?4",
        ))?;
        let rows = q.query_map(
            params![library, date, id, (limit + 1 - photos.len()) as i64],
            photo_row,
        )?;
        for row in rows {
            photos.push(row?);
        }
        if photos.len() > limit {
            break;
        }
    }
    let more = photos.len() > limit;
    photos.truncate(limit);
    if newer {
        photos.reverse();
    }
    let mut older = None;
    let mut newer_cursor = None;
    if let (Some(first), Some(last)) = (photos.first(), photos.last()) {
        let opposite = |op: &str, p: &Photo| -> Result<bool> {
            Ok(tx
                .prepare_cached(&format!(
                    "SELECT EXISTS (SELECT 1 FROM photo WHERE library_id=?1{media} AND taken=?2 AND id {op} ?3)
                    OR EXISTS (SELECT 1 FROM photo WHERE library_id=?1{media} AND taken {op} ?2)"
                ))?
                .query_row([library, p.taken, p.id], |r| r.get(0))?)
        };
        if if newer { opposite("<", last)? } else { more } {
            older = Some(format!("o.{}.{}", last.taken, last.id));
        }
        if if newer {
            more
        } else {
            (cursor.is_some() || month.is_some()) && opposite(">", first)?
        } {
            newer_cursor = Some(format!("n.{}.{}", first.taken, first.id));
        }
    }
    Ok(PhotoPage {
        photos,
        older,
        newer: newer_cursor,
    })
}

fn photo_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Photo> {
    let path: String = r.get(1)?;
    let bytes: i64 = r.get(6)?;
    let item = r.get::<_, Option<Id>>(11)?;
    let embedded: bool = r.get(3)?;
    let video = if let Some(item_id) = item {
        Some(TimelineVideo {
            item_id,
            duration_ms: r.get::<_, Option<i64>>(12)?.map(|v| v.max(0) as u64),
            art_url: r.get::<_, Option<Id>>(13)?.map(|id| format!("/api/v1/art/{id}")),
            from_container: embedded,
        })
    } else {
        None
    };
    Ok(Photo {
        id: r.get(0)?,
        video,
        name: path.rsplit('/').next().unwrap_or_default().to_owned(),
        taken: r.get(2)?,
        from_exif: item.is_none() && embedded,
        metadata_pending: r.get(10)?,
        width: r.get(4)?,
        height: r.get(5)?,
        bytes: bytes as u64,
        format: r.get(7)?,
        available: r.get(8)?,
        version: version(r.get(9)?, bytes),
    })
}

fn folder_cursor_error() -> CatalogError {
    CatalogError::Invalid("Invalid photo folder cursor".into())
}

fn display_path(root: &str, path: &str) -> String {
    let name = std::path::Path::new(root)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("Photos");
    if path.is_empty() {
        name.to_owned()
    } else {
        format!("{name}/{path}")
    }
}

/// One entry per directory with direct photos. Search these summaries only.
/// The correlated subquery is a single seek per cover.
pub fn folders(
    c: &Connection,
    library: Id,
    cursor: Option<&str>,
    search: &str,
    limit: usize,
) -> Result<PhotoFolderPage> {
    filtered_folders(c, library, cursor, search, limit, PhotoFilter::All)
}

pub fn filtered_folders(
    c: &Connection,
    library: Id,
    cursor: Option<&str>,
    search: &str,
    limit: usize,
    filter: PhotoFilter,
) -> Result<PhotoFolderPage> {
    if search.len() > 512 {
        return Err(CatalogError::Invalid("Folder query is too long".into()));
    }
    let tx = c.unchecked_transaction()?;
    let filter = require_photos(&tx, library, filter)?;
    let media = predicate(filter);
    let limit = limit.clamp(1, MAX_PAGE);
    let total = tally(filter);
    let (back, key, after): (bool, Vec<u8>, Id) = if let Some(cursor) = cursor {
        let (direction, value) = cursor.split_once('.').ok_or_else(folder_cursor_error)?;
        let back = match direction {
            "f" => false,
            "b" => true,
            _ => return Err(folder_cursor_error()),
        };
        let id: Id = value.parse().map_err(|_| folder_cursor_error())?;
        let key = tx
            .prepare_cached("SELECT sort_key FROM photo_folder WHERE library_id=? AND id=?")?
            .query_row([library, id], |r| r.get(0))
            .optional()?
            .ok_or_else(folder_cursor_error)?;
        (back, key, id)
    } else {
        (false, vec![], 0)
    };
    let (op, order) = if back { ("<", "DESC") } else { (">", "ASC") };
    let mut stmt = tx.prepare_cached(&format!(
        "SELECT {FIELDS}, f.id, f.rel_path, {total}, r.path
         FROM photo_folder f JOIN root r ON r.id=f.root_id
         JOIN photo p ON p.id=(SELECT id FROM photo WHERE folder_id=f.id{media} ORDER BY name_key,id LIMIT 1)
         WHERE f.library_id=?1 AND {total}>0 AND (f.sort_key,f.id) {op} (?2,?3)
               AND (?4='' OR instr(f.search_key,?4)>0)
         ORDER BY f.sort_key {order},f.id {order} LIMIT ?5",
    ))?;
    let mut folders = stmt
        .query_map(
            params![
                library,
                key,
                after,
                search.trim().to_lowercase(),
                (limit + 1) as i64
            ],
            |r| {
                let path: String = r.get(15)?;
                let root: String = r.get(17)?;
                Ok(PhotoFolder {
                    id: r.get(14)?,
                    path: display_path(&root, &path),
                    count: r.get::<_, i64>(16)? as u64,
                    cover: photo_row(r)?,
                })
            },
        )?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let more = folders.len() > limit;
    folders.truncate(limit);
    if back {
        folders.reverse();
    }
    let next = folders
        .last()
        .filter(|_| back || more)
        .map(|f| format!("f.{}", f.id));
    let previous = folders
        .first()
        .filter(|_| if back { more } else { cursor.is_some() })
        .map(|f| format!("b.{}", f.id));
    Ok(PhotoFolderPage {
        folders,
        next,
        previous,
    })
}

/// Natural filename order in either direction, including a single flat
/// directory containing a whole library. Cursors are scoped to the folder.
pub fn folder_page(
    c: &Connection,
    library: Id,
    folder: Id,
    cursor: Option<&str>,
    limit: usize,
) -> Result<PhotoPage> {
    filtered_folder_page(c, library, folder, cursor, limit, PhotoFilter::All)
}

pub fn filtered_folder_page(
    c: &Connection,
    library: Id,
    folder: Id,
    cursor: Option<&str>,
    limit: usize,
    filter: PhotoFilter,
) -> Result<PhotoPage> {
    let tx = c.unchecked_transaction()?;
    let filter = require_photos(&tx, library, filter)?;
    let media = predicate(filter);
    let limit = limit.clamp(1, MAX_PAGE);
    if !tx
        .prepare_cached("SELECT 1 FROM photo_folder WHERE id=? AND library_id=?")?
        .exists([folder, library])?
    {
        return Err(CatalogError::NotFound("photo folder".into()));
    }
    let (back, key, after): (bool, Vec<u8>, Id) = if let Some(cursor) = cursor {
        let (dir, id) = cursor.split_once('.').ok_or_else(folder_cursor_error)?;
        let id: Id = id.parse().map_err(|_| folder_cursor_error())?;
        let back = match dir {
            "prev" => true,
            "next" => false,
            _ => return Err(folder_cursor_error()),
        };
        let key = tx
            .prepare_cached(&format!(
                "SELECT name_key FROM photo WHERE id=? AND folder_id=?{media}"
            ))?
            .query_row([id, folder], |r| r.get(0))
            .optional()?
            .ok_or_else(folder_cursor_error)?;
        (back, key, id)
    } else {
        (false, vec![], 0)
    };
    let (op, order) = if back { ("<", "DESC") } else { (">", "ASC") };
    let mut stmt = tx.prepare_cached(&format!(
        "SELECT {FIELDS}
         FROM photo p JOIN root r ON r.id=p.root_id
         WHERE p.folder_id=?1{media} AND (p.name_key,p.id) {op} (?2,?3)
         ORDER BY p.name_key {order},p.id {order} LIMIT ?4"
    ))?;
    let mut photos = stmt
        .query_map(params![folder, key, after, (limit + 1) as i64], photo_row)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let more = photos.len() > limit;
    photos.truncate(limit);
    if back {
        photos.reverse();
    }
    let older = photos
        .last()
        .filter(|_| back || more)
        .map(|p| format!("next.{}", p.id));
    let newer = photos
        .first()
        .filter(|_| if back { more } else { cursor.is_some() })
        .map(|p| format!("prev.{}", p.id));
    Ok(PhotoPage { photos, older, newer })
}

fn version(mtime_ns: i64, bytes: i64) -> String {
    format!("1-{mtime_ns:x}-{bytes:x}")
}

/// Private serving data. API clients supply only the numeric ID.
pub struct Source {
    pub id: Id,
    pub root: String,
    pub file: Stamp,
    pub orientation: u8,
    pub pixels: u64,
    pub pending: bool,
    pub available: bool,
    pub version: String,
}

pub fn source(c: &Connection, id: Id) -> Result<Source> {
    let mut stmt = c.prepare_cached(
        "SELECT r.path, p.rel_path, p.size, p.mtime_ns, p.dev, p.ino,
                p.orientation, r.state='available', p.width*p.height, p.pending
         FROM photo p JOIN root r ON r.id=p.root_id
         WHERE p.id=? AND p.video_item_id IS NULL AND p.taken IS NOT NULL",
    )?;
    stmt.query_row([id], |r| {
        let size: i64 = r.get(2)?;
        let mtime_ns = r.get(3)?;
        Ok(Source {
            id,
            root: r.get(0)?,
            file: Stamp {
                rel_path: r.get(1)?,
                size: size as u64,
                mtime_ns,
                dev: r.get::<_, i64>(4)? as u64,
                ino: r.get::<_, i64>(5)? as u64,
            },
            orientation: r.get(6)?,
            available: r.get(7)?,
            version: version(mtime_ns, size),
            pixels: r.get::<_, i64>(8)? as u64,
            pending: r.get(9)?,
        })
    })
    .optional()?
    .ok_or_else(|| CatalogError::NotFound("photo".into()))
}
