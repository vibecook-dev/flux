import { useEffect, useMemo, useSyncExternalStore } from 'react';
import { api, type MediaQuery } from './client';
import { subscribeEvents, watchEventsState } from './events';
import type { Id, ItemSummary, MediaEntry, MediaPage } from './types';

export const MEDIA_PAGE = 192;
export const MEDIA_WINDOW = 5 * MEDIA_PAGE;
const MARGIN = 36;
type Scope = Omit<MediaQuery, 'limit' | 'offset'>;
type Client = Pick<typeof api, 'media'>;

/** Only the lenses see this projection. Photos have a disjoint focus
 * namespace and never enter item caches, video detail or playback APIs. */
export interface MediaTile extends ItemSummary {
  media: MediaEntry;
}

export function asTile(p: MediaEntry): MediaTile {
  const url = p.video ? p.video.art_url : `/api/v1/photos/${p.id}/thumb?v=${encodeURIComponent(p.version)}`;
  return {
    media: p,
    id: p.video?.item_id ?? -p.id,
    kind: 'movie',
    title: p.name,
    year: Math.floor(p.taken / 1e10),
    subtitle: null,
    parent_title: null,
    poster: url ? {
      url, width: p.width || null, height: p.height || null,
      source: p.video ? 'frame' : 'local', blurhash: p.blurhash ?? null, attribution: null, generator: null,
    } : null,
    backdrop: null,
    badges: p.badges ?? [],
    progress: p.progress ?? null,
    added_at: p.added_at,
    duration_ms: p.video?.duration_ms ?? null,
    available: p.available,
    child_count: null,
    unwatched_count: null,
  };
}

interface WindowState {
  items: MediaTile[];
  offset: number;
  total: number | null;
  directory?: MediaPage['directory'];
  pending: number;
  paused: boolean;
  changed: boolean;
  error: unknown;
}

const EMPTY: WindowState = { items: [], offset: 0, total: null, pending: 0, paused: false, changed: false, error: null };
const nothing = () => () => {};
const empty = () => EMPTY;

/** A bounded contiguous slice shared by the lenses, folder grid and
 * viewer. Scrolling directly to a distant row costs one range request.
 * Only one request is active. Near an edge, read the adjacent page. */
export class MediaList {
  private state = EMPTY;
  private listeners = new Set<() => void>();
  private controller?: AbortController;
  private first = 0;
  private end = 1;
  private retryAt = 0;
  private retryLimit = MEDIA_PAGE;
  private refreshTimer?: ReturnType<typeof setTimeout>;
  private colourTimer?: ReturnType<typeof setTimeout>;
  private pollDelay = 3000;
  private colourRequest?: AbortController;
  private suspended = false;
  private disposed = false;
  private serial = 0;
  readonly library: Id;
  readonly query: Scope;
  private client: Client;

  constructor(library: Id, query: Scope, client: Client = api) {
    this.library = library;
    this.query = query;
    this.client = client;
  }

  snapshot = () => this.state;
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  private publish(next: Partial<WindowState>) {
    this.state = { ...this.state, ...next };
    for (const listener of this.listeners) listener();
  }

  start = () => {
    this.disposed = false;
    if (this.state.total === null) void this.read(0);
    else {
      this.fill();
      this.poll();
    }
  };

  stop = () => {
    this.disposed = true;
    this.serial++;
    this.controller?.abort();
    this.controller = undefined;
    this.colourRequest?.abort();
    clearTimeout(this.refreshTimer);
    clearTimeout(this.colourTimer);
    this.refreshTimer = this.colourTimer = undefined;
  };

  hold(value: boolean) {
    this.suspended = value;
    if (!value && this.state.changed && this.first === 0) this.refresh();
    else if (!value) this.fill();
  }

  // Changes during a large import coalesce. Keep a reader's place and
  // never replace the contents of an open viewer underneath them.
  changed = () => {
    if (this.disposed || this.refreshTimer) return;
    this.refreshTimer = setTimeout(() => {
      this.refreshTimer = undefined;
      if (this.first || this.suspended || this.controller) this.publish({ changed: true });
      else this.refresh();
    }, 600);
  };

  refresh = () => {
    if (this.suspended) return this.publish({ changed: true });
    void this.read(Math.floor(this.first / MEDIA_PAGE) * MEDIA_PAGE, true);
  };

  retry = () => { void this.read(this.retryAt, this.retryLimit > MEDIA_PAGE, this.retryLimit); };

  /** An exclusive [first,end) in global result coordinates. */
  visit = (first: number, end: number) => {
    if (this.suspended) return;
    this.seek(first, end);
  };

  seek = (first: number, end = first + 1) => {
    this.first = Math.max(0, first);
    this.end = Math.max(this.first + 1, end);
    this.fill();
  };

  // A touch scroll has no hovered tile. Use the centre of the viewport,
  // not the start of a prefetched page, when switching to another lens.
  anchor = (focus: Id | null) => {
    const { offset, items } = this.state;
    const index = items.findIndex((i) => i.id === focus);
    if (index >= 0 && offset + index >= this.first && offset + index < this.end) return focus;
    const middle = Math.floor((this.first + this.end - 1) / 2);
    return items[Math.max(0, Math.min(items.length - 1, middle - offset))]?.id ?? null;
  };

  private fill() {
    const { offset, items, total, error } = this.state;
    if (this.disposed || this.controller || total === null || !total || error) return;
    const stop = offset + items.length;
    const first = Math.min(this.first, total - 1);
    const end = Math.min(this.end, first + MEDIA_WINDOW - 2 * MEDIA_PAGE, total);
    if (first >= stop || end <= offset) {
      void this.read(Math.floor(first / MEDIA_PAGE) * MEDIA_PAGE);
    } else if (first - MARGIN < offset && offset > 0) {
      void this.read(Math.max(0, offset - MEDIA_PAGE));
    } else if (end + MARGIN > stop && stop < total) {
      void this.read(stop);
    }
  }

  private async read(offset: number, replace = false, limit = MEDIA_PAGE) {
    if (this.disposed) return;
    const serial = ++this.serial;
    this.controller?.abort();
    const ctl = this.controller = new AbortController();
    this.retryAt = offset;
    this.retryLimit = limit;
    try {
      const page = await this.client.media(this.library, { ...this.query, offset, limit }, ctl.signal);
      if (serial !== this.serial || ctl.signal.aborted) return;
      const prev = this.state;
      // Preserve DOM tiles and decoded images during repeated scan events.
      // Most rows of a refreshed window are exactly the ones on screen.
      let items = page.items.map((entry, i) => {
        const old = prev.items[offset + i - prev.offset];
        return old?.media.id === entry.id && JSON.stringify(old.media) === JSON.stringify(entry) ? old : asTile(entry);
      });
      let start = offset;
      if (!items.length && offset < page.total) throw new Error('Empty media window');
      if (!replace && items.length && prev.items.length &&
          (offset === prev.offset + prev.items.length || offset + items.length === prev.offset)) {
        // Imports or colour sampling can move the page boundary between
        // requests. Two inconsistent pages could otherwise oscillate forever
        // at that boundary. Recover the entire viewport in one snapshot.
        const known = new Set(prev.items.map((it) => it.id));
        if (prev.total !== page.total || items.some((it) => known.has(it.id))) {
          if (this.suspended && this.first >= prev.offset && this.end <= prev.offset + prev.items.length) {
            this.controller = undefined;
            this.publish({ changed: true });
            return;
          }
          const first = Math.min(this.first, page.total - 1);
          const from = Math.floor(Math.max(0, first - MARGIN) / MEDIA_PAGE) * MEDIA_PAGE;
          const needed = Math.min(MEDIA_WINDOW, Math.ceil((this.end + MARGIN - from) / MEDIA_PAGE) * MEDIA_PAGE);
          return void this.read(from, true, needed);
        }
        if (offset === prev.offset + prev.items.length) {
          items = prev.items.concat(items);
          start = prev.offset;
          if (items.length > MEDIA_WINDOW) {
            items = items.slice(MEDIA_PAGE);
            start += MEDIA_PAGE;
          }
        } else {
          items = items.concat(prev.items).slice(0, MEDIA_WINDOW);
        }
      }
      this.controller = undefined;
      this.publish({
        items, offset: start, total: page.total,
        directory: page.directory ?? prev.directory, pending: page.colour_pending ?? 0,
        paused: !!page.colour_paused, changed: replace ? false : prev.changed, error: null,
      });
      this.poll();
      this.fill();
    } catch (error) {
      if (serial !== this.serial || ctl.signal.aborted) return;
      this.controller = undefined;
      this.publish({ error });
    }
  }

  // A colour job can outlive this page. Check its small counter without
  // fetching any more thumbnails or interrupting the current position.
  private poll() {
    if (!this.state.pending || this.state.paused || this.colourTimer || this.disposed) return;
    this.colourTimer = setTimeout(async () => {
      const ctl = this.colourRequest = new AbortController();
      try {
        if (!this.state.pending || this.state.paused) return;
        const page = await this.client.media(this.library, {
          sort: 'colour', media: 'photos', show: 'all', q: '', offset: 0, limit: 1,
        }, ctl.signal);
        if (ctl.signal.aborted) return;
        const n = page.colour_pending ?? 0;
        // Offline disks and active playback can pause sampling for a while.
        this.pollDelay = n === this.state.pending ? Math.min(30000, this.pollDelay * 2) : 3000;
        if (page.colour_paused) this.publish({ pending: n, paused: true });
        else if (n !== this.state.pending) {
          if (!this.first && !this.suspended && !this.controller && (!n || !this.state.items.some((it) => !it.media.video && it.media.blurhash))) {
            this.refresh();
          } else this.publish({ pending: n, changed: true });
        }
      } catch {
        // A temporary outage must not cover the grid with an error.
        this.pollDelay = Math.min(30000, this.pollDelay * 2);
      } finally {
        if (!ctl.signal.aborted) {
          this.colourTimer = undefined;
          this.poll();
        }
      }
    }, this.pollDelay);
  }
}

export function useMediaList(id: Id | undefined, query: Scope, resume?: MediaList) {
  const { folder, media, sort, show, q } = query;
  const list = useMemo(
    () => {
      if (id === undefined) return;
      const prior = resume?.query;
      if (resume?.library === id && prior && prior.folder === folder && prior.show === show &&
          prior.media === media && prior.sort === sort && prior.q === q) return resume;
      return new MediaList(id, { folder, media, sort, show, q });
    },
    [id, folder, media, sort, show, q, resume],
  );
  const state = useSyncExternalStore(list?.subscribe ?? nothing, list?.snapshot ?? empty);
  useEffect(() => {
    if (!list) return;
    list.start();
    const off = subscribeEvents((e) => {
      if (!('library_id' in e) || e.library_id !== id) return;
      if (e.type === 'source_availability') list.changed();
      if (e.type === 'scan_progress' && (e.status.state !== 'scanning' || !list.snapshot().total)) list.changed();
      if (e.type === 'items_changed') {
        const updated = new Set(e.updated);
        if (e.added.length || e.removed.length || list.snapshot().items.some((i) => updated.has(i.id))) list.changed();
      }
    });
    let reconnecting = false;
    const watch = watchEventsState((s) => {
      if (s === 'reconnecting') reconnecting = true;
      if (s === 'open' && reconnecting) {
        reconnecting = false;
        list.changed();
      }
    });
    return () => { off(); watch(); list.stop(); };
  }, [id, list]);
  return { list, state };
}
