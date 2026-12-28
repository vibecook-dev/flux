//! Photo scans use the shared walk, admission and priority workers. Compare
//! short batches against SQLite instead of materializing all paths, file
//! facts, sibling groups and identity maps for a million photos.
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, Read, Seek};
use std::path::Path;
use std::sync::{
    atomic::{AtomicU8, Ordering::Relaxed},
    Arc,
};
use std::time::{Duration, Instant};

use flux_catalog::photos::{self, Existing, Stamp, Update};
use flux_catalog::RootInfo;
use flux_core::api::Id;
use flux_core::file_id::{mtime_ns, FileId};
use mille_core::{
    walk_scan, DirCtx, ErrorCode, FileFilter, FxError, IgnoreMatcher, ReadBoundary, ScanEntry, ScanOptions,
    SymlinkPolicy, UnreadDirectory, Visit,
};

use crate::device::Device;
use crate::engine::Inner;
use crate::job::{lock, ErrRepr, JobShared, Progress};
use crate::paths::{decode_name, parent_rel, rel_join, rel_of};
use crate::scan_root::{ancestor_ignores, begin_bulk, Scope};
use crate::ScanMode;

/// Sparse groups of 4096 bits. Roughly 125 KiB for a million contiguous
/// IDs. No allocation proportional to the largest ID after years of churn.
#[derive(Default)]
struct Seen {
    blocks: HashMap<Id, Box<[u64; 64]>>,
    n: usize,
}

impl Seen {
    fn mark(&mut self, id: Id) {
        let words = self.blocks.entry(id >> 12).or_insert_with(|| Box::new([0; 64]));
        let word = &mut words[((id >> 6) & 63) as usize];
        let bit = 1 << (id & 63);
        self.n += usize::from(*word & bit == 0);
        *word |= bit;
    }

    fn has(&self, id: Id) -> bool {
        self.blocks
            .get(&(id >> 12))
            .is_some_and(|words| words[((id >> 6) & 63) as usize] & (1 << (id & 63)) != 0)
    }
}

struct Walk {
    inner: Arc<Inner>,
    job: Arc<JobShared>,
    device: Arc<Device>,
    root: RootInfo,
    deep: bool,
    full: bool,
    deferred: bool,
    first_batch: bool,
    last_id: Id,
    seen: Seen,
    batch: Vec<Stamp>,
    last_progress: Instant,
}

/// Keep only the sparse bitmap and a reference to the job until every
/// root of this library has been discovered. The actual queue is on disk.
pub(crate) struct Headers(Walk);

impl Headers {
    /// Across all roots, validate the provisional landing page before the
    /// general pass. Keep only this bounded set of IDs to avoid retrying a
    /// failed header immediately in the same job.
    pub(crate) fn run_all(passes: &mut [Headers]) -> Result<(), ErrRepr> {
        let Some(Headers(first)) = passes.first() else {
            return Ok(());
        };
        let recent = first
            .inner
            .catalog
            .read_blocking(|c| photos::landing_pending(c, first.root.library_id))?;
        let mut priority = HashMap::<Id, Vec<_>>::new();
        let mut attempted = HashSet::new();
        for (root, file, row) in recent {
            priority.entry(root).or_default().push((file, row));
            attempted.insert(row.id);
        }
        let mut offline = HashSet::new();
        for pass in &mut *passes {
            let root = pass.0.root.id;
            if let Some(batch) = priority.remove(&root) {
                if !pass.with_slot(|w| w.check_pending(batch))? {
                    offline.insert(root);
                }
            }
        }
        if !attempted.is_empty() {
            let first = &passes[0].0;
            first.inner.progress_event(&first.job);
        }
        for pass in passes {
            if !offline.contains(&pass.0.root.id) {
                pass.with_slot(|w| w.finish_headers(&attempted))?;
            }
        }
        Ok(())
    }

    fn with_slot<T>(&mut self, f: impl FnOnce(&mut Walk) -> Result<T, ErrRepr>) -> Result<T, ErrRepr> {
        let walk = &mut self.0;
        let device = walk.device.clone();
        // Release the discovery slot before entering here. A long header
        // pass must never hold an interactive slot needed by a watcher,
        // video scan or another library on this same disk.
        let priority = Arc::new(AtomicU8::new(crate::job::prio_u8(crate::Priority::Deep)));
        let _slot = device
            .admission
            .admit(walk.job.id, &priority, || walk.job.is_cancelled())
            .ok_or(ErrRepr::Cancelled)?;
        f(walk)
    }
}

pub(crate) fn scan(
    inner: &Arc<Inner>,
    job: &Arc<JobShared>,
    root: &RootInfo,
    device: &Arc<Device>,
    scope: &Scope,
    mut videos: Option<&mut crate::scan_root::Walk<'_>>,
) -> Result<(bool, Option<Box<Headers>>), ErrRepr> {
    let base = Path::new(&root.path);
    let dirs = match scope {
        Scope::Full(_) => vec![base.to_path_buf()],
        Scope::Dirs(dirs) => dirs.clone(),
    };
    let partial = matches!(scope, Scope::Dirs(_));
    let mut headers = None;
    let start = Instant::now();
    for dir in dirs {
        if job.is_cancelled() {
            return Err(ErrRepr::Cancelled);
        }
        let Some(prefix) = rel_of(base, &dir) else {
            continue;
        };
        if flux_names::is_ignored(Path::new(&prefix)) {
            continue;
        }
        // A watcher event below a symlink must not turn the linked directory
        // into a new scan root, bypassing the walk's Never policy.
        if partial && dir.ancestors().take_while(|p| *p != base).any(|p| p.is_symlink()) {
            continue;
        }
        let ignore = ancestor_ignores(base, &prefix);
        if ignore.as_ref().is_some_and(|i| i.is_ignored(&dir, true)) {
            continue;
        }
        let combined = videos.is_some();
        if let Some(v) = videos.as_deref_mut() {
            v.begin_scope(&prefix);
        }
        let opts = ScanOptions {
            parallelism: device.concurrency,
            // Mille applies both filters before it reads local ignore
            // files. Admit the rules, then prune hidden entries below.
            include_hidden: true,
            file_filter: Some(FileFilter::new(move |name| {
                name == ".ignore"
                    || name == ".plexignore"
                    || name.to_str().is_some_and(|name| {
                        flux_core::is_photo_file(name)
                            || (combined
                                && name.rsplit_once('.').is_some_and(|(_, ext)| {
                                    crate::paths::walk_extensions().any(|s| s.eq_ignore_ascii_case(ext))
                                }))
                    })
            })),
            cancel: Some(job.cancel.clone()),
            follow_symlinks: SymlinkPolicy::Never,
            ignore,
            ..ScanOptions::media()
        };
        let (last_id, previous) = inner
            .catalog
            .read_blocking(|c| photos::snapshot(c, root.id, &prefix))?;
        let mut w = Walk {
            inner: inner.clone(),
            job: job.clone(),
            device: device.clone(),
            root: root.clone(),
            deferred: false,
            full: !partial,
            first_batch: true,
            deep: matches!(scope, Scope::Full(ScanMode::Deep)),
            last_id,
            seen: Seen::default(),
            batch: Vec::new(),
            last_progress: Instant::now(),
        };
        let mut protected = HashSet::new();
        // Only keep possible bare mount points, and only while they are empty.
        // Windows directory entries do not report a device.
        let mut empty_dirs = HashMap::new();
        let mut entries = 0;
        let mut failure = None;
        let mut current = None;
        let mut parent = None;
        let mut photo_dir = false;
        let walk = list(base, &dir, &opts, &device.boundary, |attempt, d, e| {
            if failure.is_some() || job.is_cancelled() {
                return Visit::SkipChildren;
            }
            if e.is_symlink {
                return Visit::SkipChildren;
            }
            let Some(name) = decode_name(e.name) else {
                Progress::add(&job.progress.non_utf8, 1);
                return Visit::SkipChildren;
            };
            if current != Some((attempt, d.id)) {
                current = Some((attempt, d.id));
                parent = rel_of(base, d.path);
                photo_dir = false;
            }
            let Some(at) = parent.as_deref() else {
                return Visit::SkipChildren;
            };
            // An ignore rule hiding every photo is still a mounted root.
            entries += 1;
            if flux_names::is_ignored(Path::new(name)) {
                return Visit::SkipChildren;
            }
            let rel_path = rel_join(at, name);
            if previous > 0 && e.dev != 0 {
                empty_dirs.remove(at);
                if e.is_dir() && !partial {
                    empty_dirs.insert(rel_path.clone(), e.dev);
                }
            }
            if let Some(v) = videos.as_deref_mut() {
                if e.is_file() && flux_core::is_photo_file(name) {
                    if !photo_dir {
                        v.photo_directory(at);
                        photo_dir = true;
                    }
                } else {
                    let visit = v.visit(d, e);
                    if !e.is_dir() {
                        return visit;
                    }
                    if matches!(visit, Visit::SkipChildren) {
                        protected.insert(rel_path);
                        return visit;
                    }
                }
            }
            if e.is_dir() && partial && previous > 0 {
                match inner
                    .catalog
                    .read_blocking(|c| photos::known_dir(c, root.id, &rel_path))
                {
                    Ok(true) => {
                        if let Some(v) = videos.as_deref_mut() {
                            v.skip_known(&rel_path);
                        }
                        protected.insert(rel_path);
                        return Visit::SkipChildren;
                    }
                    Ok(false) => {}
                    Err(e) => {
                        failure = Some(e.into());
                        return Visit::SkipChildren;
                    }
                }
            }
            if e.is_file() {
                if e.is_dataless() {
                    protected.insert(rel_path);
                    return Visit::Continue;
                }
                w.batch.push(Stamp {
                    rel_path,
                    size: e.size,
                    mtime_ns: e.mtime_ns,
                    dev: e.dev,
                    ino: e.ino,
                });
                // Publish the first few rows immediately, then amortize commits.
                let max = if w.first_batch { 24 } else { 512 };
                if w.batch.len() >= inner.cfg.batch_rows.clamp(1, max) {
                    failure = w.flush().err();
                }
            }
            Visit::Continue
        });
        if let Some(e) = failure {
            return Err(e);
        }
        if job.is_cancelled() {
            return Err(ErrRepr::Cancelled);
        }
        match walk {
            Ok(unread) => {
                if prefix.is_empty() && entries == 0 && previous > 0 {
                    inner.root_unreachable(job, root, "empty photo root (unmounted?)");
                    return Ok((false, None));
                }
                #[cfg(unix)]
                if partial && entries == 0 && previous > 0 {
                    use std::os::unix::fs::MetadataExt;
                    // An explicitly walked directory has no parent entry.
                    if let Some(dev) = device
                        .boundary
                        .stat(&dir, false)
                        .ok()
                        .and_then(|s| s.as_stat().map(|st| st.metadata.dev()))
                    {
                        empty_dirs.insert(prefix.clone(), dev);
                    } else {
                        protected.insert(prefix.clone());
                        job.progress.dirs_unavailable.fetch_add(1, Relaxed);
                        lock(&job.progress.unread).push(dir.to_string_lossy().into_owned());
                    }
                }
                for u in unread {
                    tracing::debug!(code=?u.failure.code(), "could not list photo directory");
                    if let Some(rel) = rel_of(base, &u.path) {
                        if let Some(v) = videos.as_deref_mut() {
                            v.keep_unread(&rel);
                        } else {
                            job.progress.dirs_unavailable.fetch_add(1, Relaxed);
                            lock(&job.progress.unread).push(u.path.to_string_lossy().into_owned());
                        }
                        protected.insert(rel);
                    }
                }
            }
            Err(FxError::Cancelled) => return Err(ErrRepr::Cancelled),
            Err(e) if prefix.is_empty() => {
                inner.root_unreachable(job, root, &e.to_string());
                return Ok((false, None));
            }
            Err(e) if matches!(e.code(), ErrorCode::ENOENT | ErrorCode::ENOTDIR) => {}
            Err(_) => {
                if let Some(v) = videos.as_deref_mut() {
                    v.keep_unread(&prefix);
                } else {
                    job.progress.dirs_unavailable.fetch_add(1, Relaxed);
                    lock(&job.progress.unread).push(dir.to_string_lossy().into_owned());
                }
                continue;
            }
        }
        w.flush()?;
        if w.seen.n < previous && !protected.contains(&prefix) {
            w.reconcile(&prefix, &protected, empty_dirs)?;
        }
        if w.deferred {
            headers = Some(Box::new(Headers(w)));
        }
    }
    let p = &job.progress;
    Progress::add(&p.walk_ns, start.elapsed().as_nanos() as u64);
    inner.progress_event(job);
    Ok((true, headers))
}

/// A busy disk can miss a few directory deadlines during a large import.
/// Give those directories one more chance after the rest of the walk.
/// A stalled kernel call remains protected by the same ReadBoundary.
/// Don't fan out retries on a disconnected share, follow a substituted
/// link or interpret a failed retry as proof the directory is empty.
fn list(
    base: &Path,
    dir: &Path,
    opts: &ScanOptions,
    reads: &ReadBoundary,
    mut visit: impl FnMut(usize, &DirCtx<'_>, &ScanEntry<'_>) -> Visit,
) -> Result<Vec<UnreadDirectory>, FxError> {
    let report = walk_scan(dir, opts, reads, |d, e| visit(0, d, e))?;
    if dir != base || report.unread.is_empty() || report.unread.len() > 16 {
        return Ok(report.unread);
    }
    // Reuse the walk's ignore rules. A second walk rooted below the
    // original root does not read the rules in its ancestors again.
    let mut local = opts.clone();
    if !report.ignore_files.is_empty() {
        let mut matcher = IgnoreMatcher::new();
        for (file, text) in report.ignore_files {
            let _ = matcher.add_from_contents(&file, &text);
        }
        local.ignore = Some(Arc::new(matcher));
    }
    let mut unread = Vec::new();
    for (i, u) in report.unread.into_iter().enumerate() {
        let path = &u.path;
        let transient = matches!(
            u.failure.code(),
            ErrorCode::ETIMEDOUT | ErrorCode::EBUSY | ErrorCode::EUNKNOWN | ErrorCode::ENOENT
        );
        // Stat the directory and its parents through the same deadline
        // boundary. lstat of a symlink is never a directory.
        if !transient
            || reads.stuck_reads() > 0
            || !path.starts_with(base)
            || !path.ancestors().take_while(|p| *p != base).all(|p| {
                reads
                    .stat(p, false)
                    .is_ok_and(|out| out.as_stat().is_some_and(|s| s.metadata.is_dir()))
            })
        {
            unread.push(u);
            continue;
        }
        match walk_scan(path, &local, reads, |d, e| visit(i + 1, d, e)) {
            Ok(recovered) => unread.extend(recovered.unread),
            Err(FxError::Cancelled) => return Err(FxError::Cancelled),
            Err(_) => unread.push(u),
        }
    }
    Ok(unread)
}

impl Walk {
    fn flush(&mut self) -> Result<(), ErrRepr> {
        if self.batch.is_empty() {
            return Ok(());
        }
        let p = &self.job.progress;
        let start = Instant::now();
        let batch = std::mem::take(&mut self.batch);
        let n = batch.len() as u64;
        Progress::add(&p.files_seen, n);
        Progress::add(&p.media_files, n);
        let old = self
            .inner
            .catalog
            .read_blocking(|c| photos::compare(c, self.root.id, &batch))?;
        Progress::add(&p.diff_ns, start.elapsed().as_nanos() as u64);
        // Listing and header reads are very different I/O patterns on
        // spinning disks. A bulk import should not block discovery of the
        // last directory on all preceding file reads. Small changes take
        // the one-pass path, as do scoped watcher scans.
        let stage = self.full && old.iter().filter(|prev| prev.is_none()).take(16).count() == 16;
        let mut deferred = 0;
        let mut discovered = Vec::new();
        let mut immediate = Vec::new();
        for (file, previous) in batch.into_iter().zip(old) {
            if self.job.is_cancelled() {
                return Err(ErrRepr::Cancelled);
            }
            if let Some(row) = previous {
                if row.id <= self.last_id {
                    self.seen.mark(row.id);
                }
                if row.unchanged && (!self.deep || row.valid) {
                    if row.pending && self.full {
                        deferred += 1;
                    } else {
                        // Watchers overtaking the header pass must not
                        // probe the entire pending backlog themselves.
                        Progress::add(&p.unchanged, 1);
                    }
                    continue;
                }
            } else if stage {
                let info = flux_photo::provisional(&file.rel_path, file.size, file.mtime_ns);
                deferred += u64::from(info.is_some());
                if info.is_none() {
                    Progress::add(&p.not_media, 1);
                }
                discovered.push(Update {
                    file,
                    previous: None,
                    info,
                });
                continue;
            }
            immediate.push((file, previous));
        }
        if !discovered.is_empty() {
            self.commit(discovered, Vec::new())?;
        }
        self.probe(immediate, false)?;
        self.deferred |= deferred != 0;
        Progress::add(&p.files_done, n - deferred);
        self.report();
        Ok(())
    }

    fn finish_headers(&mut self, attempted: &HashSet<Id>) -> Result<(), ErrRepr> {
        let mut after = 0;
        loop {
            if self.job.is_cancelled() {
                return Err(ErrRepr::Cancelled);
            }
            let batch = self
                .inner
                .catalog
                .read_blocking(|c| photos::pending(c, self.root.id, after, 96))?;
            let Some((_, last)) = batch.last() else {
                break;
            };
            after = last.id;
            let remaining = batch
                .into_iter()
                .filter(|(_, old)| !attempted.contains(&old.id))
                .collect();
            if !self.check_pending(remaining)? {
                break;
            }
        }
        Ok(())
    }

    fn check_pending(&mut self, batch: Vec<(Stamp, Existing)>) -> Result<bool, ErrRepr> {
        // Don't touch headers under unread subtrees or offline mounts.
        let jobs: Vec<_> = batch
            .into_iter()
            .filter(|(_, old)| old.id > self.last_id || self.seen.has(old.id))
            .map(|(file, old)| (file, Some(old)))
            .collect();
        let n = jobs.len();
        let failures = self.job.progress.probe_failures.load(Relaxed);
        self.probe(jobs, true)?;
        Progress::add(&self.job.progress.files_done, n as u64);
        self.report();
        if n > 0 && self.job.progress.probe_failures.load(Relaxed) - failures == n as u64 {
            // A USB drive can disappear during an hours-long import.
            // Keep pending rows and avoid hammering the missing mount.
            if let Err(reason) = self.inner.stat_root(Path::new(&self.root.path)) {
                self.root.state = flux_catalog::RootState::Available;
                self.inner.root_unreachable(&self.job, &self.root, &reason);
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn probe(&self, batch: Vec<(Stamp, Option<Existing>)>, deferred: bool) -> Result<(), ErrRepr> {
        if batch.is_empty() {
            return Ok(());
        }
        let p = &self.job.progress;
        let (tx, rx) = crossbeam_channel::bounded(batch.len());
        let submitted = batch.len();
        let base = Arc::new(Path::new(&self.root.path).to_owned());
        for (file, previous) in batch {
            if self.job.is_cancelled() {
                return Err(ErrRepr::Cancelled);
            }
            let (job, device, base, tx) = (self.job.clone(), self.device.clone(), base.clone(), tx.clone());
            let priority = if deferred {
                crate::job::prio_u8(crate::Priority::Deep)
            } else {
                job.prio()
            };
            if !self.inner.pool.submit(priority, move || {
                if job.is_cancelled() {
                    return;
                }
                let _io = device.io.acquire(priority);
                let start = Instant::now();
                let update = inspect(&base, file, previous, &job.progress);
                Progress::add(&job.progress.probe_ns, start.elapsed().as_nanos() as u64);
                let _ = tx.send(update);
            }) {
                return Err(ErrRepr::ShuttingDown);
            }
        }
        drop(tx);
        let mut updates = Vec::with_capacity(submitted);
        let mut results = 0;
        for result in rx {
            results += 1;
            match result {
                Ok(update) => updates.push(update),
                Err(e) => {
                    // Leave a known row alone. A later listing retries the
                    // changed file instead of remembering a transient error.
                    tracing::debug!(error=%e,"could not read photo header");
                    Progress::add(&p.probe_failures, 1);
                }
            }
        }
        if self.job.is_cancelled() {
            return Err(ErrRepr::Cancelled);
        }
        if results != submitted {
            return Err(ErrRepr::Other("photo probe worker failed".into()));
        }
        // Preserve a repeatable tie-break within a batch even if header reads
        // complete in a different order.
        updates.sort_unstable_by(|a, b| a.file.rel_path.cmp(&b.file.rel_path));
        if !updates.is_empty() {
            self.commit(updates, Vec::new())?;
        }
        Ok(())
    }

    fn report(&mut self) {
        if self.first_batch || self.last_progress.elapsed() >= Duration::from_millis(200) {
            self.first_batch = false;
            self.inner.progress_event(&self.job);
            self.last_progress = Instant::now();
        }
    }

    fn commit(&self, updates: Vec<Update>, missing: Vec<Id>) -> Result<(), ErrRepr> {
        if self.job.is_cancelled() {
            return Err(ErrRepr::Cancelled);
        }
        let p = &self.job.progress;
        begin_bulk(&self.inner, &self.job);
        let start = Instant::now();
        Progress::add(&p.writer_commands, 1);
        let changes = self
            .inner
            .catalog
            .writer()
            .apply_photos(self.root.id, updates, missing)
            .wait()?;
        Progress::add(&p.apply_ns, start.elapsed().as_nanos() as u64);
        Progress::add(&p.items_updated, changes.enriched);
        for (a, b, n) in [
            (&p.added, &p.items_added, changes.added),
            (&p.changed, &p.items_updated, changes.changed),
            (&p.missing, &p.items_removed, changes.removed),
        ] {
            Progress::add(a, n);
            Progress::add(b, n);
        }
        Ok(())
    }

    /// Only after a successful walk. Skip unread or already-known subtrees
    /// with a single range jump instead of paging through all their files.
    fn reconcile(
        &self,
        dir: &str,
        protected: &HashSet<String>,
        mut empty_dirs: HashMap<String, u64>,
    ) -> Result<(), ErrRepr> {
        let mut after = if dir.is_empty() {
            String::new()
        } else {
            format!("{dir}/")
        };
        loop {
            if self.job.is_cancelled() {
                return Err(ErrRepr::Cancelled);
            }
            let rows = self
                .inner
                .catalog
                .read_blocking(|c| photos::paths(c, self.root.id, &after, dir, self.last_id))?;
            if rows.is_empty() {
                break;
            }
            let mut missing = Vec::new();
            for (path, id) in rows {
                if path <= after {
                    continue;
                }
                if !self.seen.has(id) && !protected.contains(&path) {
                    let mut parent = parent_rel(&path);
                    while !parent.is_empty() && !protected.contains(parent) {
                        if let Some(dev) = empty_dirs.remove(parent) {
                            if self
                                .inner
                                .catalog
                                .read_blocking(|c| photos::other_device(c, self.root.id, parent, dev))?
                            {
                                let abs = Path::new(&self.root.path).join(parent);
                                self.job.progress.dirs_unavailable.fetch_add(1, Relaxed);
                                lock(&self.job.progress.unread).push(abs.to_string_lossy().into_owned());
                                break;
                            }
                        }
                        parent = parent_rel(parent);
                    }
                    if !parent.is_empty() {
                        after = format!("{parent}0");
                        continue;
                    }
                    missing.push(id);
                }
                after = path;
            }
            if !missing.is_empty() {
                self.commit(Vec::new(), missing)?;
            }
        }
        Ok(())
    }
}

struct CountedFile<'a>(File, &'a Progress);

impl Read for CountedFile<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.0.read(buf)?;
        Progress::add(&self.1.read_bytes, n as u64);
        Progress::add(&self.1.read_calls, 1);
        Ok(n)
    }
}

impl Seek for CountedFile<'_> {
    fn seek(&mut self, pos: io::SeekFrom) -> io::Result<u64> {
        self.0.seek(pos)
    }
}

fn inspect(base: &Path, mut file: Stamp, previous: Option<Existing>, p: &Progress) -> io::Result<Update> {
    let f = File::open(base.join(&file.rel_path))?;
    Progress::add(&p.opened, 1);
    let meta = f.metadata()?;
    let id = FileId::of_file(&f)?;
    if !meta.is_file()
        || meta.len() != file.size
        || mtime_ns(&meta) != file.mtime_ns
        || (file.ino != 0 && (file.ino != id.ino || file.dev != id.dev))
    {
        return Err(io::Error::other("photo changed during scan"));
    }
    file.ino = id.ino;
    file.dev = id.dev;
    let (info, _) = flux_photo::probe(CountedFile(f, p), file.size, file.mtime_ns)?;
    Progress::add(&p.files_probed, 1);
    if info.is_none() {
        Progress::add(&p.not_media, 1);
    }
    Ok(Update { file, previous, info })
}
