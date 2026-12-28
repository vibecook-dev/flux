//! Disposable FIFO on the server's data drive. A separate SQLite file
//! avoids a million tiny files, catalog backups of derived data and writes
//! on hits. A small byte-bounded LRU shields hot rows from disk traffic.
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

use bytes::Bytes;
use rusqlite::{params, Connection, OptionalExtension, Result};

use crate::lru::Lru;

const PAGES: i64 = 262_144; // 1 GiB at 4096 bytes/page
const MEMORY: usize = 16 * 1024 * 1024;

pub(super) struct Cache {
    path: PathBuf,
    memory: Mutex<Lru<String, Bytes>>,
    disk: OnceLock<Option<Mutex<Connection>>>,
}

impl Cache {
    pub fn new(dir: &Path) -> Self {
        Self {
            path: dir.join("photo-cache.sqlite3"),
            memory: Mutex::new(Lru::with_budget(512, MEMORY)),
            disk: OnceLock::new(),
        }
    }

    fn disk(&self) -> Option<&Mutex<Connection>> {
        self.disk
            .get_or_init(|| match open(&self.path, PAGES) {
                Ok(c) => Some(Mutex::new(c)),
                Err(e) => {
                    tracing::warn!(error=%e,"photo cache unavailable; using memory only");
                    None
                }
            })
            .as_ref()
    }

    fn remember(&self, key: String, data: Bytes) {
        let weight = data.len();
        if weight <= MEMORY {
            self.memory
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert_weighted(key, data, weight);
        }
    }

    pub fn get(&self, key: &str) -> Option<Bytes> {
        let key = key.to_owned();
        if let Some(data) = self
            .memory
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&key)
            .cloned()
        {
            return Some(data);
        }
        let bytes = {
            let c = self.disk()?.lock().unwrap_or_else(|e| e.into_inner());
            read(&c, &key).ok()??
        };
        self.remember(key, bytes.clone());
        Some(bytes)
    }

    pub fn put(&self, key: String, data: Bytes) {
        if let Some(disk) = self.disk() {
            let c = disk.lock().unwrap_or_else(|e| e.into_inner());
            if let Err(e) = write(&c, &key, &data, PAGES) {
                tracing::debug!(error=%e,"could not cache rendered photo");
            }
        }
        self.remember(key, data);
    }
}

fn open(path: &Path, pages: i64) -> Result<Connection> {
    let c = Connection::open(path)?;
    c.execute_batch(
        "PRAGMA page_size=4096;
        PRAGMA journal_mode=WAL;
        PRAGMA synchronous=NORMAL;
        PRAGMA wal_autocheckpoint=512;
        PRAGMA journal_size_limit=4194304;
        PRAGMA cache_size=-4096;
        CREATE TABLE IF NOT EXISTS rendition (
            seq INTEGER PRIMARY KEY, key TEXT NOT NULL UNIQUE, jpeg BLOB NOT NULL
        );",
    )?;
    c.pragma_update(None, "max_page_count", pages)?;
    Ok(c)
}

fn read(c: &Connection, key: &str) -> Result<Option<Bytes>> {
    c.prepare_cached("SELECT jpeg FROM rendition WHERE key=?")?
        .query_row([key], |r| Ok(Bytes::from(r.get::<_, Vec<u8>>(0)?)))
        .optional()
}

fn write(c: &Connection, key: &str, bytes: &[u8], pages: i64) -> Result<()> {
    let need = (bytes.len() as i64).div_euclid(4096) + 8;
    if need >= pages {
        return Ok(());
    }
    let tx = c.unchecked_transaction()?;
    // Reuse free pages. Delete in small runs rather than checking the
    // length of every BLOB or rewriting hit timestamps.
    while tx.query_row(
        "SELECT page_count-freelist_count FROM pragma_page_count,pragma_freelist_count",
        [],
        |r| r.get::<_, i64>(0),
    )? + need
        > pages
    {
        if tx.execute(
            "DELETE FROM rendition WHERE seq IN (SELECT seq FROM rendition ORDER BY seq LIMIT 64)",
            [],
        )? == 0
        {
            break;
        }
    }
    tx.prepare_cached("INSERT OR IGNORE INTO rendition(key,jpeg) VALUES(?,?)")?
        .execute(params![key, bytes])?;
    tx.commit()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evicts_and_reuses_space_across_restarts() {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("cache.db");
        let c = open(&path, 128).unwrap();
        for i in 0..240 {
            write(&c, &i.to_string(), &[i; 8192], 128).unwrap();
        }
        drop(c);
        assert!(path.metadata().unwrap().len() <= 128 * 4096);
        let c = open(&path, 128).unwrap();
        assert!(read(&c, "0").unwrap().is_none());
        assert_eq!(read(&c, "239").unwrap().unwrap().as_ref(), &[239; 8192]);
    }
}
