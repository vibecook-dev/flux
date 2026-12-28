import { resolveUrl } from '../config';
import { api, FluxApiError } from './client';
import type { Id, Photo, PhotoFilter, PhotoFolder, PhotoMonth, PhotoPage, ScanStatus } from './types';

export const PAGE_SIZE = 96;
export const MAX_PAGES = 5;
export type Direction = 'newer' | 'older';
type Request = Direction | 'start';

export function photoUrl(p: Photo, size: 'thumb' | 'preview' | 'original') {
  return resolveUrl(`/api/v1/photos/${p.id}/${size}?v=${encodeURIComponent(p.version)}`);
}

// Use a UTC formatter on the camera's wall clock, even on a client many
// time zones away. The server has already selected the time source.
const label = new Intl.DateTimeFormat(undefined, { month: 'long', year: 'numeric', timeZone: 'UTC' });
const date = new Intl.DateTimeFormat(undefined, { dateStyle: 'long', timeStyle: 'short', timeZone: 'UTC' });

export function monthLabel(month: number) {
  return label.format(Date.UTC(Math.floor(month / 100), (month % 100) - 1));
}

export function takenLabel(taken: number) {
  const s = String(taken);
  return date.format(
    Date.UTC(+s.slice(0, 4), +s.slice(4, 6) - 1, +s.slice(6, 8), +s.slice(8, 10), +s.slice(10, 12), +s.slice(12, 14)),
  );
}

export type GalleryCell = Photo & { folder?: PhotoFolder };
export type PhotoScope = { media?: PhotoFilter } & (
  { folder?: Id; search?: never } | { search: string; folder?: never }
);

export interface PhotoWindow {
  photos: GalleryCell[];
  /** Index relative to our landing page. Preserves the visible row when pages are recycled. */
  offset: number;
  months: PhotoMonth[];
  newer: string | null;
  older: string | null;
  loading: Request | null;
  failed: Request | null;
}

type Client = Pick<typeof api, 'photos' | 'photoMonths' | 'photoFolders'>;

/** Demand-paged in both directions. No timer or background walk through the library. */
export class PhotoFeed {
  private listeners = new Set<() => void>();
  private pages: PhotoPage[] = [];
  private controller?: AbortController;
  private pending?: Promise<void>;
  private state: PhotoWindow = {
    photos: [],
    offset: 0,
    months: [],
    newer: null,
    older: null,
    loading: 'start',
    failed: null,
  };
  private id: Id;
  private month?: number;
  private client: Client;
  private scope: PhotoScope;
  private scan?: { start: number | null; discovery: boolean; landing: boolean; next: number };

  constructor(id: Id, month?: number, scope: PhotoScope = {}, client: Client = api) {
    this.id = id;
    this.month = month;
    this.client = client;
    this.scope = scope;
  }

  // Scan counters include both media types. A mixed library with just
  // one clip could otherwise keep fetching the same short page every
  // 200ms during discovery and then for hours of metadata checks.
  needsRefresh(
    s: Pick<ScanStatus, 'started_at' | 'state' | 'files_total' | 'items_added' | 'items_updated' | 'items_removed'>,
  ) {
    const { photos, older, loading } = this.state;
    if (s.state !== 'scanning') {
      this.scan = undefined;
      return !!(s.items_added || s.items_removed || s.items_updated || !photos.length);
    }
    if (!this.scan || this.scan.start !== s.started_at)
      this.scan = { start: s.started_at, discovery: false, landing: false, next: 1 };
    const scan = this.scan;
    if (s.files_total !== null) {
      // The scanner validates the first screen ahead of the backlog.
      if (!scan.landing && s.items_updated && photos.some((p) => p.metadata_pending)) {
        scan.landing = scan.discovery = true;
        return true;
      }
      if (!scan.discovery && s.items_added) {
        scan.discovery = true;
        return true;
      }
      return false;
    }
    // Video insertions have explicit items_changed events. For pictures,
    // show the first batch immediately, then back off for sparse filters.
    if (loading || this.scope.media === 'videos' || older || this.scope.search || s.items_added < scan.next)
      return false;
    if (
      photos.length &&
      (this.month || this.scope.folder || this.scope.search !== undefined || photos.length >= s.items_added)
    )
      return false;
    scan.next = s.items_added * 2;
    return true;
  }

  // Keep just the last committed pages while the player replaces the
  // shell. The old view can finish a request or abort without touching
  // the one we restore. No DOM, observers or decoded images are retained.
  bookmark(): PhotoFeed {
    const copy = new PhotoFeed(this.id, this.month, this.scope, this.client);
    copy.pages = this.pages.slice();
    copy.state = { ...this.state, loading: this.pages.length ? null : 'start', failed: null };
    return copy;
  }

  snapshot = () => this.state;
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };

  private publish(update: Partial<PhotoWindow>) {
    this.state = { ...this.state, ...update };
    for (const listener of this.listeners) listener();
  }

  stop = () => {
    this.controller?.abort();
    this.pending = undefined;
  };

  load = (direction: Request = 'start', landOnPage = false): Promise<void> => {
    if (direction === 'start') this.stop();
    if (this.pending) return this.pending;
    const cursor = direction === 'start' ? undefined : this.state[direction];
    if (cursor === null) return Promise.resolve();
    const { signal } = (this.controller = new AbortController());
    this.publish({ loading: direction, failed: null });
    const { folder, search, media = 'all' } = this.scope;
    const q = { limit: PAGE_SIZE, cursor, folder, media, month: direction === 'start' ? this.month : undefined };
    const months =
      direction === 'start' && !folder && search === undefined
        ? this.client.photoMonths(this.id, media, signal)
        : this.state.months;
    const request =
      search === undefined
        ? this.client.photos(this.id, q, signal)
        : this.client.photoFolders(this.id, search, cursor, media, signal).then((page) => ({
            photos: page.folders.map((folder) => ({ ...folder.cover, folder })),
            newer: page.previous,
            older: page.next,
          }));
    this.pending = Promise.all([request, months]).then(
      ([result, months]) => {
        if (signal.aborted) return;
        this.pending = undefined;
        // During discovery a camera date can move a photo across a cursor
        // between two requests. Keep the on-screen copy until refresh.
        const page: PhotoPage = { ...result };
        if (direction !== 'start') {
          const present = new Set(this.state.photos.map((p) => p.id));
          page.photos = page.photos.filter((p) => !present.has(p.id));
        }
        if (direction !== 'start' && page.photos.length === 0) {
          this.publish({ [direction]: null, loading: null });
          return;
        }
        let offset = this.state.offset;
        if (direction === 'start') {
          this.pages = [page];
          offset = 0;
        } else if (direction === 'older') {
          this.pages.push(page);
          if (this.pages.length > MAX_PAGES) offset += this.pages.shift()!.photos.length;
        } else {
          this.pages.unshift(page);
          // Explicit "Newer" lands at the beginning of a fresh row.
          // Scrolling into the preceding page instead keeps the old row
          // boundaries so the visible images do not move under the pointer.
          offset = landOnPage ? 0 : offset - page.photos.length;
          if (this.pages.length > MAX_PAGES) this.pages.pop();
        }
        this.publish({
          months,
          offset,
          photos: this.pages.flatMap((p) => p.photos),
          newer: this.pages[0].newer,
          older: this.pages[this.pages.length - 1].older,
          loading: null,
        });
      },
      (error: unknown) => {
        if (signal.aborted) return;
        this.pending = undefined;
        // A removed folder or cover can invalidate a cursor. Retry from
        // the beginning instead of repeatedly submitting a stale cursor.
        const stale = error instanceof FluxApiError && error.status === 400;
        this.publish({ failed: stale ? 'start' : direction, loading: null });
      },
    );
    return this.pending;
  };
}

/** Local geometry is bounded by the page window, even beyond browser
 * scroll-height limits. Keep a partial row aligned when moving backwards. */
export function photoLayout(width: number, height: number, y: number, offset: number, count: number, dense: boolean) {
  const gap = dense ? 3 : 5;
  const min = width < 600 ? (dense ? 5 : 3) : 4;
  let cols = Math.max(min, Math.min(36, Math.floor((width + gap) / (dense ? 118 : 188))));
  // Bound mounted images even on a 4K+ display. Leave room for overscan
  // and at least one extra page beyond the viewport in a folder listing.
  const budget = dense ? 192 : 112;
  while (cols > min && cols * (Math.ceil((height * cols) / (width + gap)) + 5) > budget) cols--;
  const step = (width + gap) / cols;
  const origin = Math.floor(offset / cols);
  const pad = offset - origin * cols;
  const rows = Math.ceil((count + pad) / cols);
  const row = Math.max(0, Math.min(rows - 1, Math.floor(y / step)));
  const first = Math.max(0, (row - 2) * cols - pad);
  const end = Math.min(count, (row + Math.ceil(height / step) + 3) * cols - pad);
  return { cols, step, origin, pad, rows, gap, first, end, visible: Math.max(0, row * cols - pad) };
}
