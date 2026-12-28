//! Sorted windows for the normal library shell. The database, not the
//! browser, does the merge. Only IDs cross a skipped range. Fetch artwork,
//! progress and metadata for the small window that will actually be drawn.
use std::collections::HashMap;

use flux_core::api::{
    FolderEntry, FolderRef, Id, MediaDirectory, MediaEntry, MediaPage, MediaParams, MediaShow, MediaSort,
    PhotoFilter,
};
use rusqlite::{params, params_from_iter, types::Value, Connection, OptionalExtension};

use super::{bounds, colour, name_key, photo_row, tally, FIELDS, MAX_PAGE};
use crate::{group::normalize_title, read, CatalogError, Result};

struct Filter {
    sql: String,
    args: Vec<Value>,
    types: Vec<i64>,
}

impl Filter {
    fn new(q: &MediaParams, user: Id) -> Self {
        // ?1 is always the library or folder. Bind every value from the
        // request. Only constant expressions and placeholder numbers are SQL.
        let mut args = vec![Value::Null];
        let sql = match q.show {
            MediaShow::All => "",
            MediaShow::New => {
                args.push((crate::now_ms() - 14 * 86_400_000).into());
                " AND p.added_at > ?2"
            }
            MediaShow::Unwatched => {
                args.push(user.into());
                " AND NOT EXISTS(SELECT 1 FROM user_state s WHERE s.user_id=?2
                    AND s.item_id=p.video_item_id AND s.watched=1)"
            }
            MediaShow::Progress => {
                args.push(user.into());
                " AND EXISTS(SELECT 1 FROM user_state s WHERE s.user_id=?2
                    AND s.item_id=p.video_item_id AND s.watched=0 AND s.position_ms>0 AND s.duration_ms>0)"
            }
            MediaShow::UltraHd => {
                " AND ((p.media=0 AND max(p.width,p.height)>=3840)
                OR (p.media=1 AND EXISTS(SELECT 1 FROM item i,json_each(i.badges) b
                   WHERE i.id=p.video_item_id AND b.value='4K')))"
            }
            MediaShow::Hdr => {
                " AND EXISTS(SELECT 1 FROM item i,json_each(i.badges) b
                   WHERE i.id=p.video_item_id AND b.value IN ('HDR10','HDR10+','DV','HLG'))"
            }
        };
        let clips_only = matches!(
            q.show,
            MediaShow::Unwatched | MediaShow::Progress | MediaShow::Hdr
        );
        let mut types = Vec::new();
        if !clips_only && q.media != PhotoFilter::Videos {
            types.push(0);
        }
        if q.media != PhotoFilter::Photos {
            types.push(1);
        }
        Self {
            sql: sql.to_string(),
            args,
            types,
        }
    }

    fn search(&mut self, words: &[&str]) {
        for word in words {
            self.args.push((*word).to_owned().into());
            let i = self.args.len();
            self.sql.push_str(&format!(
                " AND (instr(p.search_key,?{i})>0 OR CAST(p.taken/10000000000 AS TEXT)=?{i})"
            ));
        }
    }

    fn count(&self, c: &Connection, field: &str) -> Result<u64> {
        let mut total = 0;
        for media in &self.types {
            let mut stmt = c.prepare_cached(&format!(
                "SELECT count(*) FROM photo p WHERE p.{field}=?1 AND p.media={media} AND p.taken IS NOT NULL{}",
                self.sql
            ))?;
            total += stmt.query_row(params_from_iter(&self.args), |r| r.get::<_, i64>(0))? as u64;
        }
        Ok(total)
    }

    fn ids(&self, c: &Connection, field: &str, q: &MediaParams, total: u64, limit: u32) -> Result<Vec<Id>> {
        // Dragging to the bottom of a huge wall should be as fast as
        // opening its first screen. Walk the index from the closer end.
        let before = u64::from(q.offset);
        let take = (total - before).min(u64::from(limit));
        let after = total - before - take;
        let by_length = matches!(q.sort, MediaSort::Shortest | MediaSort::Longest);
        let reverse = after < before;
        let from = |media: i64| {
            format!(
                "FROM photo p WHERE p.{field}=?1 AND p.media={media} AND p.taken IS NOT NULL{}",
                self.sql
            )
        };
        let mut sql = if by_length {
            // Known durations first in either direction, then untimed clips
            // and pictures by natural filename. Never sort a million NULLs.
            let dir = if (q.sort == MediaSort::Shortest) != reverse {
                "ASC"
            } else {
                "DESC"
            };
            let names = if reverse {
                "p.name_key DESC,p.id DESC"
            } else {
                "p.name_key,p.id"
            };
            let mut parts = Vec::new();
            if self.types.contains(&1) {
                let clips = from(1);
                parts.push(format!(
                    "SELECT id FROM (SELECT p.id {clips} AND p.duration_ms IS NOT NULL
                    ORDER BY p.duration_ms {dir},p.id {dir})"
                ));
                parts.push(format!(
                    "SELECT id FROM (SELECT p.id {clips} AND p.duration_ms IS NULL
                    ORDER BY {names})"
                ));
            }
            if self.types.contains(&0) {
                parts.push(format!(
                    "SELECT id FROM (SELECT p.id {} ORDER BY {names})",
                    from(0)
                ));
            }
            if reverse {
                parts.reverse();
            }
            parts.join(" UNION ALL ")
        } else {
            let (key, dir) = match q.sort {
                MediaSort::Title => ("name_key", "ASC"),
                MediaSort::TitleDesc => ("name_key", "DESC"),
                MediaSort::Newest => ("taken", "DESC"),
                MediaSort::Oldest => ("taken", "ASC"),
                MediaSort::Added => ("added_at", "DESC"),
                MediaSort::Colour => ("colour", "DESC"),
                _ => unreachable!(),
            };
            let dir = if reverse == (dir == "ASC") { "DESC" } else { "ASC" };
            let scans = self
                .types
                .iter()
                .map(|&m| format!("SELECT p.id AS id,p.{key} AS k {}", from(m)))
                .collect::<Vec<_>>()
                .join(" UNION ALL ");
            format!("{scans} ORDER BY k {dir},id {dir}")
        };
        sql.push_str(" LIMIT ? OFFSET ?");
        let mut args = self.args.clone();
        args.push((take as i64).into());
        args.push(((if reverse { after } else { before }) as i64).into());
        let mut stmt = c.prepare_cached(&sql)?;
        let ids = stmt.query_map(params_from_iter(&args), |r| r.get(0))?;
        let mut ids = ids.collect::<rusqlite::Result<Vec<_>>>()?;
        if reverse {
            ids.reverse();
        }
        Ok(ids)
    }
}

fn missing() -> CatalogError {
    CatalogError::NotFound("No such folder".into())
}

struct Place {
    folder_id: Option<Id>,
    count: u64,
    directory: Option<MediaDirectory>,
}

fn token(root: Id, dir: &str) -> String {
    if dir.is_empty() {
        root.to_string()
    } else {
        format!("{root}/{dir}")
    }
}

/// A path is a catalog token, never input to filesystem operations.
/// Derive each immediate child from the folder summaries, including a
/// directory that has no files of its own. Never walk the media drive.
fn directory(
    c: &Connection,
    library: Id,
    name: String,
    path: &str,
    q: &MediaParams,
    filter: &mut Filter,
    words: &[&str],
) -> Result<Place> {
    let mut roots = c.prepare_cached("SELECT id,path FROM root WHERE library_id=? ORDER BY id")?;
    let roots = roots
        .query_map([library], |r| {
            Ok((r.get::<_, Id>(0)?, read::root_name(&r.get::<_, String>(1)?)))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let single = roots.len() == 1;
    let selected = if path.is_empty() {
        single.then(|| (roots[0].0, ""))
    } else {
        let (n, dir) = path.split_once('/').unwrap_or((path, ""));
        let id: Id = n.parse().map_err(|_| missing())?;
        if !roots.iter().any(|(r, _)| *r == id)
            || (!dir.is_empty() && dir.split('/').any(|s| matches!(s, "" | "." | "..")))
        {
            return Err(missing());
        }
        Some((id, dir))
    };
    let mut place = Place {
        folder_id: None,
        count: 0,
        directory: None,
    };
    if let Some((root, dir)) = selected {
        if let Some((id, n)) = c
            .prepare_cached(&format!(
                "SELECT id,{} FROM photo_folder WHERE root_id=? AND rel_path=? AND n>0",
                tally(q.media)
            ))?
            .query_row(params![root, dir], |r| {
                Ok((r.get(0)?, r.get::<_, i64>(1)? as u64))
            })
            .optional()?
        {
            place.folder_id = Some(id);
            place.count = n;
        } else if !dir.is_empty() {
            let (lo, hi) = bounds(dir);
            if !c.prepare_cached("SELECT 1 FROM photo_folder WHERE root_id=? AND rel_path>? AND rel_path<? AND n>0 LIMIT 1")?
                .exists(params![root,lo,hi])? {
                return Err(missing());
            }
        }
    }
    if q.offset != 0 {
        return Ok(place);
    }
    let mut at = FolderRef {
        folder: String::new(),
        name,
    };
    let mut parents = Vec::new();
    let mut children: HashMap<String, FolderEntry> = HashMap::new();
    let mut entries = c.prepare_cached(&format!(
        "SELECT id,rel_path,{} FROM photo_folder WHERE root_id=? AND rel_path>=? AND rel_path<? AND {}>0",
        tally(q.media),
        tally(q.media)
    ))?;
    for (root, root_name) in roots {
        let dir = if let Some((selected, dir)) = selected {
            if selected != root {
                continue;
            }
            if !single {
                parents.push(at);
                at = FolderRef {
                    folder: token(root, ""),
                    name: root_name.clone(),
                };
            }
            let mut sofar = String::new();
            for part in dir.split('/').filter(|p| !p.is_empty()) {
                if !sofar.is_empty() {
                    sofar.push('/');
                }
                sofar.push_str(part);
                parents.push(at);
                at = FolderRef {
                    folder: token(root, &sofar),
                    name: part.to_string(),
                };
            }
            dir
        } else {
            ""
        };
        let (lo, hi) = bounds(dir);
        // In the multi-root overview include files directly within each root.
        let mut rows = entries.query(params![root, lo, hi])?;
        while let Some(row) = rows.next()? {
            let rel: String = row.get(1)?;
            if selected.is_some() && rel.is_empty() {
                continue;
            }
            let (child, name) = if selected.is_none() {
                (root.to_string(), root_name.as_str())
            } else {
                let rest = rel.get(dir.len()..).unwrap_or_default().trim_start_matches('/');
                let name = rest.split('/').next().unwrap_or_default();
                let child = if dir.is_empty() {
                    name.to_string()
                } else {
                    format!("{dir}/{name}")
                };
                (token(root, &child), name)
            };
            if !words.is_empty() {
                let folded = normalize_title(name);
                if !words.iter().all(|word| folded.contains(word)) {
                    continue;
                }
            }
            let n = if filter.sql.is_empty() {
                row.get::<_, i64>(2)? as u64
            } else {
                filter.args[0] = row.get(0)?;
                filter.count(c, "folder_id")?
            };
            if n > 0 {
                children
                    .entry(child.clone())
                    .or_insert_with(|| FolderEntry {
                        folder: child,
                        name: name.to_owned(),
                        item_count: 0,
                    })
                    .item_count += n;
            }
        }
    }
    let mut folders = children.into_values().collect::<Vec<_>>();
    folders.sort_by_cached_key(|f| (name_key(&f.name), f.folder.clone()));
    place.directory = Some(MediaDirectory { at, parents, folders });
    Ok(place)
}

pub fn media_page(c: &Connection, library: Id, user: Id, q: &MediaParams) -> Result<MediaPage> {
    if q.q.len() > 512 || q.folder.as_ref().is_some_and(|p| p.len() > 8192) {
        return Err(CatalogError::Invalid("Search or folder is too long".into()));
    }
    let tx = c.unchecked_transaction()?;
    let (name, kind) = tx
        .prepare_cached("SELECT name,kind FROM library WHERE id=?")?
        .query_row([library], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })
        .optional()?
        .ok_or_else(|| CatalogError::NotFound("No such library".into()))?;
    if kind != "photos_videos" {
        return Err(CatalogError::Invalid("Expected a Photos & Videos library".into()));
    }

    let search = normalize_title(&q.q);
    let words = search.split_whitespace().collect::<Vec<_>>();
    if words.len() > 16 {
        return Err(CatalogError::Invalid("Too many search terms".into()));
    }
    let mut filter = Filter::new(q, user);
    let (field, scope, count, directory) = if let Some(path) = &q.folder {
        let p = directory(&tx, library, name, path, q, &mut filter, &words)?;
        ("folder_id", p.folder_id, p.count, p.directory)
    } else {
        let total = tx
            .prepare_cached(&format!(
                "SELECT coalesce(sum({}),0) FROM photo_month WHERE library_id=?",
                tally(q.media)
            ))?
            .query_row([library], |r| r.get::<_, i64>(0))? as u64;
        ("library_id", Some(library), total, None)
    };
    filter.search(&words);
    filter.args[0] = scope.into();
    let total = if scope.is_none() || count == 0 || filter.types.is_empty() {
        0
    } else if filter.sql.is_empty() {
        count
    } else {
        filter.count(&tx, field)?
    };
    // Row order can change during import. Allow the client to recover
    // one entire bounded window in a single read snapshot in that case.
    let limit = q.limit.unwrap_or(96).clamp(1, 4 * MAX_PAGE as u32);
    let mut items = Vec::new();
    if u64::from(q.offset) < total {
        let ids = filter.ids(&tx, field, q, total, limit)?;
        let mut detail = tx.prepare_cached(&format!(
            "SELECT {FIELDS},p.added_at,p.colour FROM photo p JOIN root r ON r.id=p.root_id WHERE p.id=?"
        ))?;
        let mut video =
            tx.prepare_cached("SELECT badges,(SELECT blurhash FROM art WHERE id=?2) FROM item WHERE id=?1")?;
        for id in ids {
            let (photo, added_at, colour, art) = detail.query_row([id], |r| {
                Ok((photo_row(r)?, r.get(14)?, r.get(15)?, r.get::<_, Option<Id>>(13)?))
            })?;
            let (progress, badges, blurhash) = if let Some(clip) = &photo.video {
                let (json, hash): (Option<String>, Option<String>) =
                    video.query_row(params![clip.item_id, art], |r| Ok((r.get(0)?, r.get(1)?)))?;
                (
                    read::progress(&tx, user, clip.item_id)?,
                    json.and_then(|j| serde_json::from_str(&j).ok())
                        .unwrap_or_default(),
                    hash,
                )
            } else {
                (None, Vec::new(), colour::placeholder(colour))
            };
            items.push(MediaEntry {
                photo,
                added_at,
                progress,
                badges,
                blurhash,
            });
        }
    }
    let colour_pending = (q.sort == MediaSort::Colour && filter.types.contains(&0))
        .then(|| colour::pending_colours(&tx, library))
        .transpose()?;
    Ok(MediaPage {
        items,
        offset: q.offset,
        total,
        directory,
        colour_pending,
        colour_paused: false,
    })
}
