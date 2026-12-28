import { memo, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { subscribeEvents, watchEventsState } from '../api/events';
import { formatClock, formatCount } from '../api/format';
import { monthLabel, photoLayout, PhotoFeed, photoUrl, takenLabel } from '../api/photo-feed';
import type { Library, Photo, PhotoFilter, PhotoFolder } from '../api/types';
import { currentLocation } from '../app/router';
import { setSpaceQuery } from '../shell/space';
import { Icon } from '../components/Icon';
import { resolveUrl } from '../config';
import { startPlay } from '../player/start';
import { PhotoViewer } from './PhotoViewer';
import { MediaPicker } from './MediaPicker';
import styles from './Photos.module.css';

// The player replaces the shell after its fade-in. Save one bounded
// window in memory for Back, scoped to the history entry that opened it.
// The shareable filter goes in the URL. Folder names and search stay local.
interface PlaybackVisit {
  key: string;
  library: number;
  media: PhotoFilter;
  month?: number;
  directory?: PhotoFolder;
  dense: boolean;
  search: string;
  active: number;
  feed: PhotoFeed;
}
let lastPlay: PlaybackVisit | undefined;

export default function Photos({
  lib,
  media,
  onCount,
}: {
  lib: Library;
  media: PhotoFilter;
  onCount: (n: number) => void;
}) {
  const [resume, forget] = useState(() =>
    lastPlay?.key === currentLocation().key && lastPlay.library === lib.id && lastPlay.media === media
      ? lastPlay
      : undefined,
  );
  useEffect(() => {
    lastPlay = undefined;
  }, []);
  const [month, setMonth] = useState(resume?.month);
  const jump = (value?: number) => {
    forget(undefined);
    setMonth(value);
  };
  const pick = (value: PhotoFilter) => {
    if (value === media) return;
    jump(undefined);
    setSpaceQuery({ media: value === 'all' ? null : value });
  };
  const [dense, setDense] = useState(resume?.dense ?? false);
  const [folders, showFolders] = useState(!!resume?.directory);
  const [directory, enter] = useState(resume?.directory);
  const [search, setSearch] = useState(resume?.search ?? '');
  const [query, filter] = useState(resume?.search ?? '');
  const folderList = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const timer = setTimeout(() => filter(search.trim()), 180);
    return () => clearTimeout(timer);
  }, [search]);

  function play(p: Photo, feed: PhotoFeed) {
    if (!p.video || !p.available) return;
    lastPlay = {
      key: currentLocation().key,
      library: lib.id,
      media,
      month,
      directory,
      dense,
      search,
      active: p.id,
      feed: feed.bookmark(),
    };
    startPlay(p.video.item_id);
  }
  const common = { lib, media, pick, jump, dense, play, toggle: () => setDense(!dense) };
  function leave() {
    const id = directory?.cover.id;
    forget(undefined);
    enter(undefined);
    requestAnimationFrame(() =>
      folderList.current?.querySelector<HTMLElement>(`[data-photo="${id}"]`)?.focus({ preventScroll: true }),
    );
  }
  return (
    <>
      <div className={styles.timeline} inert={folders} style={{ visibility: folders ? 'hidden' : 'visible' }}>
        <Timeline
          paused={folders}
          onCount={onCount}
          key={media + (month ?? 'recent')}
          {...common}
          resume={resume?.directory ? undefined : resume}
          month={month}
          onFolders={() => showFolders(true)}
        />
      </div>
      {folders && (
        <div
          className={styles.timeline}
          ref={folderList}
          inert={!!directory}
          style={{ visibility: directory ? 'hidden' : 'visible' }}
        >
          <div className={styles.tools}>
            <button className={styles.pill} type="button" onClick={() => showFolders(false)}>
              <Icon name="back" />
              Timeline
            </button>
            <label className={styles.search}>
              <Icon name="search" />
              <input
                type="search"
                placeholder="Find a folder"
                aria-label="Find a folder"
                maxLength={120}
                value={search}
                onChange={(e) => setSearch(e.target.value)}
              />
            </label>
            {lib.kind === 'photos_videos' && <MediaPicker media={media} pick={pick} />}
          </div>
          <Timeline
            paused={!!directory}
            key={media + ':' + query}
            {...common}
            dense={false}
            search={query}
            enter={enter}
          />
        </div>
      )}
      {directory && (
        <div className={styles.timeline}>
          <Timeline
            key={media + ':' + directory.id}
            {...common}
            resume={resume?.directory ? resume : undefined}
            folder={directory}
            onFolders={leave}
          />
        </div>
      )}
    </>
  );
}

interface TimelineProps {
  onCount?: (n: number) => void;
  play: (p: Photo, feed: PhotoFeed) => void;
  resume?: PlaybackVisit;
  lib: Library;
  media: PhotoFilter;
  pick: (media: PhotoFilter) => void;
  paused?: boolean;
  month?: number;
  jump: (month?: number) => void;
  dense: boolean;
  toggle: () => void;
  folder?: PhotoFolder;
  search?: string;
  enter?: (folder: PhotoFolder) => void;
  onFolders?: () => void;
}

function Timeline({
  onCount,
  play,
  resume,
  lib,
  media,
  pick,
  paused,
  month,
  jump,
  dense,
  toggle,
  folder,
  search,
  enter,
  onFolders,
}: TimelineProps) {
  const isFolders = search !== undefined;
  const combined = lib.kind === 'photos_videos';
  const noun = combined ? (media === 'all' ? 'items' : media) : 'photos';
  const [feed] = useState(
    () =>
      resume?.feed ??
      new PhotoFeed(lib.id, month, search !== undefined ? { search, media } : { folder: folder?.id, media }),
  );
  const { photos, months, newer, older, offset, failed, loading } = useSyncExternalStore(feed.subscribe, feed.snapshot);
  const grid = useRef<HTMLDivElement>(null);
  const [viewport, setViewport] = useState({ width: 0, height: 0, y: 0 });
  const [selected, select] = useState<number | null>(null);
  const [updated, setUpdated] = useState(false);
  const restore = useRef(resume?.active);
  const [focus, setFocus] = useState<number | null>(resume?.active ?? null);
  const [moving, setMoving] = useState(false);
  const frame = useRef(0);
  const idle = useRef<ReturnType<typeof setTimeout>>(undefined);
  const jumpToNewer = useRef(false);
  const revealAfterLoad = useRef<{ id: number; by: number } | null>(null);
  const last = useRef({ y: 0, time: 0 });
  const index = selected === null ? -1 : photos.findIndex((p) => p.id === selected);
  const { width, height, y } = viewport;
  const { cols, step, origin, pad, rows, gap, first, end, visible } = photoLayout(
    width || 1000,
    height,
    y,
    offset,
    photos.length,
    dense,
  );
  const at = photos[visible] ?? photos[0];
  const current = at ? Math.floor(at.taken / 1e8) : month;
  const monthOptions = useMemo(
    () =>
      months.map((m) => (
        <option key={m.month} value={m.month}>
          {monthLabel(m.month)} · {formatCount(m.count)}
        </option>
      )),
    [months],
  );
  const previous = useRef({ cols, step, origin, pad });

  useEffect(() => {
    if (onCount && loading !== 'start' && failed !== 'start') onCount(months.reduce((n, m) => n + m.count, 0));
  }, [months, loading, failed, onCount]);

  // Filtering inside a folder should not request a screen of thumbnails
  // for the timeline behind it. Keep its place if it is already loaded.
  useEffect(() => {
    if (!paused && feed.snapshot().loading === 'start') void feed.load();
  }, [feed, paused]);
  useEffect(() => feed.stop, [feed]);

  // Let the first committed batch appear during a large import. Don't move
  // someone's place or close their viewer when the next scan finishes.
  useEffect(() => {
    const refresh = () => {
      if (paused && feed.snapshot().loading === 'start') return;
      if (!paused && selected === null && !grid.current?.scrollTop && !offset) {
        void feed.load();
      } else setUpdated(true);
    };
    let artTimer: ReturnType<typeof setTimeout> | undefined;
    const off = subscribeEvents((e) => {
      if (
        e.type === 'items_changed' &&
        e.library_id === lib.id &&
        (e.updated.length || (media === 'videos' && e.added.length)) &&
        !artTimer &&
        media !== 'photos'
      ) {
        // Frame extraction can finish while the grid is already open.
        // Ignore jobs outside this small window and coalesce a busy queue.
        const changed = new Set(e.updated);
        const page = feed.snapshot();
        const newClips = media === 'videos' && e.added.length && !page.older && !search;
        if (newClips || page.photos.some((p) => p.video && changed.has(p.video.item_id))) {
          artTimer = setTimeout(() => {
            artTimer = undefined;
            refresh();
          }, 600);
        }
      }
      if (e.type === 'source_availability' && e.library_id === lib.id) refresh();
      if (e.type !== 'scan_progress' || e.library_id !== lib.id) return;
      if (feed.needsRefresh(e.status)) refresh();
    });
    let reconnecting = false;
    const unwatch = watchEventsState((state) => {
      if (state === 'reconnecting') reconnecting = true;
      if (state === 'open' && reconnecting) {
        reconnecting = false;
        refresh();
      }
    });
    return () => {
      clearTimeout(artTimer);
      off();
      unwatch();
    };
  }, [feed, lib.id, paused, offset, selected, search, media]);

  useLayoutEffect(() => {
    const el = grid.current!;
    const measure = () => {
      const width = el.clientWidth;
      const height = el.clientHeight;
      const y = el.scrollTop;
      setViewport((v) => (v.width === width && v.height === height ? v : { width, height, y }));
    };
    // A fast first page can arrive before the first observer callback.
    // Size the window now so the visible images can start immediately.
    measure();
    const resize = new ResizeObserver(measure);
    resize.observe(el);
    return () => {
      resize.disconnect();
      cancelAnimationFrame(frame.current);
      clearTimeout(idle.current);
    };
  }, []);

  // Anchor the first visible photo through page eviction and column changes.
  useLayoutEffect(() => {
    const el = grid.current!;
    const old = previous.current;
    const oldRow = el.scrollTop / old.step;
    const anchor = (old.origin + Math.floor(oldRow)) * old.cols;
    // An explicit jump should land on the newly fetched page. A scroll
    // across a page edge keeps the old anchor in place.
    const jump = jumpToNewer.current && !loading && !failed;
    if (!loading) jumpToNewer.current = false;
    const next = jump ? 0 : (Math.floor(anchor / cols) - origin + (oldRow % 1)) * step;
    previous.current = { cols, step, origin, pad };
    if (jump || Math.abs(next - el.scrollTop) > 0.5) {
      el.scrollTop = next;
      last.current.y = el.scrollTop;
      setViewport((v) => ({ ...v, y: el.scrollTop }));
    }
  }, [cols, step, origin, pad, loading, failed, photos]);

  const scroll = () => {
    if (frame.current) return;
    frame.current = requestAnimationFrame(() => {
      frame.current = 0;
      const el = grid.current;
      if (!el) return;
      const y = el.scrollTop;
      const now = performance.now();
      const dy = y - last.current.y;
      if (Math.abs(dy) > Math.max(1, now - last.current.time) * 5) setMoving(true);
      clearTimeout(idle.current);
      idle.current = setTimeout(() => setMoving(false), 110);
      last.current = { y, time: now };
      setViewport((v) => (Math.floor(y / step) === Math.floor(v.y / step) ? v : { ...v, y }));
      if (selected !== null || failed || loading) return;
      if (dy > 0 && el.scrollHeight - y - el.clientHeight < step * 4 && older) void feed.load('older');
      if (dy < 0 && y < step * 3 && newer) void feed.load('newer');
    });
  };

  useEffect(() => {
    if (
      width &&
      height &&
      !failed &&
      !loading &&
      older &&
      rows * step <= height + step &&
      !selected &&
      photos.length < 192
    )
      void feed.load('older');
  }, [feed, width, height, rows, step, older, loading, failed, selected, photos.length]);

  function reveal(i: number) {
    const el = grid.current!;
    const top = Math.floor((i + pad) / cols) * step;
    if (top < el.scrollTop || top + step > el.scrollTop + el.clientHeight) {
      el.scrollTop = Math.max(0, top - (el.clientHeight - step) / 2);
      setViewport((v) => ({ ...v, y: el.scrollTop }));
    }
    const id = photos[i].id;
    requestAnimationFrame(() => el.querySelector<HTMLElement>(`[data-photo="${id}"]`)?.focus({ preventScroll: true }));
  }

  useLayoutEffect(() => {
    if (width && height && restore.current != null) {
      const active = restore.current;
      restore.current = undefined;
      const i = photos.findIndex((p) => p.id === active);
      if (i >= 0) reveal(i);
    }
    const action = revealAfterLoad.current;
    if (!action || loading) return;
    revealAfterLoad.current = null;
    const i = photos.findIndex((p) => p.id === action.id);
    if (i >= 0 && photos[i + action.by] && grid.current?.contains(document.activeElement)) reveal(i + action.by);
  });

  async function move(by: -1 | 1) {
    const next = photos[index + by];
    if (next) return select(next.id);
    await feed.load(by > 0 ? 'older' : 'newer');
    const items = feed.snapshot().photos;
    const i = items.findIndex((p) => p.id === selected);
    if (i >= 0 && items[i + by]) select((current) => (current === selected ? items[i + by].id : current));
  }

  const reset = () => {
    setUpdated(false);
    if (month) jump();
    else {
      grid.current!.scrollTop = 0;
      previous.current.origin = 0;
      setViewport((v) => ({ ...v, y: 0 }));
      void feed.load();
    }
  };

  const active = focus && photos.slice(first, end).some((p) => p.id === focus) ? focus : at?.id;
  return (
    <>
      {isFolders && updated && (
        <button type="button" className={styles.retry} onClick={reset}>
          Refresh folders
        </button>
      )}
      {!isFolders && (
        <div className={styles.tools}>
          {folder ? (
            <>
              <button className={styles.pill} type="button" onClick={onFolders}>
                <Icon name="back" />
                Folders
              </button>
              <div className={styles.path} title={folder.path}>
                <span>{folder.path.split('/').at(-1)}</span>
                {!combined && <small>{formatCount(folder.count)}</small>}
              </div>
            </>
          ) : (
            <label className={styles.month}>
              <span>{current ? monthLabel(current) : lib.name}</span>
              {months.length > 0 && (
                <>
                  <Icon name="forward" />
                  <select
                    aria-label="Jump to month"
                    value={current ?? ''}
                    onChange={(e) => {
                      const value = Number(e.target.value);
                      if (!value) reset();
                      else if (value !== month) jump(value);
                      else {
                        grid.current!.scrollTop = 0;
                        previous.current.origin = 0;
                        void feed.load();
                      }
                    }}
                  >
                    <option value="">Most recent</option>
                    {monthOptions}
                  </select>
                </>
              )}
            </label>
          )}
          {combined && <MediaPicker media={media} pick={pick} />}
          {!folder && (
            <button className={styles.pill} aria-label={combined ? 'Search folders' : 'Browse folders'} type="button" onClick={onFolders}>
              <Icon name={combined ? 'search' : 'folder'} />
              <span>{combined ? 'Search folders' : 'Folders'}</span>
            </button>
          )}
          {updated && (
            <button type="button" className={styles.pill} onClick={reset}>
              Refresh
            </button>
          )}
          {newer && (
            <button
              type="button"
              className={styles.pill}
              disabled={!!loading}
              onClick={() => {
                jumpToNewer.current = true;
                void feed.load('newer', true);
              }}
            >
              {folder ? 'Previous' : 'Newer'}
            </button>
          )}
          <button
            type="button"
            className={styles.round}
            title={dense ? 'Larger photos' : 'Smaller photos'}
            aria-label={dense ? 'Larger photos' : 'Smaller photos'}
            onClick={toggle}
          >
            <Icon name={dense ? 'largeGrid' : 'smallGrid'} />
          </button>
        </div>
      )}
      <div
        className={styles.viewport}
        ref={grid}
        role="region"
        aria-label={isFolders ? 'Photo folders' : (folder?.path ?? lib.name) + ' ' + (combined ? 'timeline' : 'photos')}
        onScroll={scroll}
        aria-busy={!!loading}
      >
        {!photos.length && !failed && (
          <div className={styles.empty} role="status">
            <Icon name="photo" />
            {loading
              ? `Loading ${noun}…`
              : search
                ? 'No matching folders.'
                : lib.scan.state === 'scanning'
                  ? `Looking for ${noun}…`
                  : month
                    ? `No ${noun} at this date.`
                    : combined
                      ? `No ${noun} in this ${folder ? 'folder' : 'library'}.`
                      : 'No photos yet. Add images to this library’s folders.'}
            {month && !loading && (
              <button className="btn" onClick={reset}>
                Most recent
              </button>
            )}
          </div>
        )}
        {width > 0 && (
          <div
            className={styles.grid}
            style={{ height: rows * step }}
            onKeyDown={(e) => {
              const i = photos.findIndex((p) => p.id === focus);
              const by = ({ ArrowDown: cols, ArrowUp: -cols, ArrowLeft: -1, ArrowRight: 1 } as Record<string, number>)[
                e.key
              ];
              if (i < 0 || !by) return;
              e.preventDefault();
              if (photos[i + by]) reveal(i + by);
              else if (by > 0 ? older : newer) {
                revealAfterLoad.current = { id: photos[i].id, by };
                void feed.load(by > 0 ? 'older' : 'newer');
              }
            }}
          >
            {photos.slice(first, end).map((p, j) => {
              const cell = pad + first + j;
              const prior = photos[first + j - 1];
              const boundary =
                !folder && !isFolders && prior && Math.floor(prior.taken / 1e8) !== Math.floor(p.taken / 1e8);
              return (
                <button
                  type="button"
                  key={p.id}
                  data-photo={p.id}
                  data-video={p.video?.item_id}
                  tabIndex={p.id === active ? 0 : -1}
                  className={styles.tile}
                  style={{
                    width: step - gap,
                    height: step - gap,
                    transform: `translate(${(cell % cols) * step}px, ${Math.floor(cell / cols) * step}px)`,
                  }}
                  aria-label={
                    p.folder
                      ? `${p.folder.path}, ${formatCount(p.folder.count)} ${p.folder.count === 1 ? noun.slice(0, -1) : noun}`
                      : `${p.video ? (p.available ? 'Play ' : 'Offline video ') : ''}${p.name}, ${takenLabel(p.taken)}`
                  }
                  title={p.folder?.path ?? p.name}
                  onClick={() => {
                    if (p.folder) enter?.(p.folder);
                    else if (p.video && p.available) play(p, feed);
                    else select(p.id);
                  }}
                  onFocus={() => setFocus(p.id)}
                >
                  <Tile
                    key={String(p.available) + String(p.metadata_pending) + (p.video?.art_url ?? '')}
                    photo={p}
                    moving={moving}
                  />
                  {p.folder && (
                    <span className={styles.folder}>
                      <b>{p.folder.path.split('/').at(-1)}</b>
                      <small>
                        {formatCount(p.folder.count)} · {p.folder.path.split('/').slice(0, -1).join('/') || lib.name}
                      </small>
                    </span>
                  )}
                  {boundary && <span className={styles.boundary}>{monthLabel(Math.floor(p.taken / 1e8))}</span>}
                </button>
              );
            })}
          </div>
        )}
      </div>
      {failed && (
        <button className={styles.retry} onClick={() => (failed === 'start' ? reset() : void feed.load(failed))}>
          Couldn’t load {noun}. Retry
        </button>
      )}
      {index >= 0 && (
        <PhotoViewer
          photo={photos[index]}
          play={() => play(photos[index], feed)}
          canBack={index > 0 || !!newer}
          canNext={index + 1 < photos.length || !!older}
          move={(by) => void move(by)}
          failed={!!failed}
          close={() => {
            select(null);
            reveal(index);
          }}
        />
      )}
    </>
  );
}

const Tile = memo(function Tile({ photo, moving }: { photo: Photo; moving: boolean }) {
  const [loaded, setLoaded] = useState(false);
  const [failed, setFailed] = useState(false);
  const clip = photo.video;
  if (clip)
    return (
      <>
        {clip.art_url && !failed ? (
          (!moving || loaded) && (
            <img
              alt=""
              decoding="async"
              src={resolveUrl(clip.art_url + '?w=480')}
              onLoad={() => setLoaded(true)}
              onError={() => setFailed(true)}
            />
          )
        ) : (
          <span className={styles.noFrame}>
            <Icon name="film" />
            <span>{photo.name}</span>
          </span>
        )}
        <span className={styles.videoBadge}>
          <Icon name="play" />
          {!photo.available ? 'Offline' : clip.duration_ms ? formatClock(clip.duration_ms) : 'Video'}
        </span>
      </>
    );
  if (failed)
    return (
      <span className={styles.missing}>
        <Icon name="photo" />
        {photo.available ? 'Unavailable' : 'Offline'}
      </span>
    );
  return !moving || loaded ? (
    <img
      alt=""
      decoding="async"
      src={photoUrl(photo, 'thumb')}
      onLoad={() => setLoaded(true)}
      onError={() => setFailed(true)}
    />
  ) : null;
});
