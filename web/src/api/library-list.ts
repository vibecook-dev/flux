/**
 * Loads a whole library through the cursor-paged items endpoint: a small first
 * page so the grid paints immediately, then large pages in the background.
 * `total` sizes the grid up front, so the scrollbar is right from the start
 * and unloaded cells render as skeletons.
 *
 * The cursor is opaque (api.rs `Page.next`), so pages load in order; random
 * access ("jump to Z") waits for the pages before it. A server-side
 * offset/letter index is listed as a proposed core change.
 */
import { useSyncExternalStore } from 'react';
import { api, type ItemsQuery } from './client';
import { rememberSummaries } from './queries';
import type { Id, ItemSummary, LibrarySort, Page } from './types';

const FIRST_PAGE = 120;
const NEXT_PAGE = 1000;

// ── holding: the library isn't on screen (an item page, a sheet, the player), so the
// large background pages wait and leave the network to what you are looking at ──
let held = false;
const waiters = new Set<() => void>();

/** Hold (or release) background paging. First pages still load, so the library is ready to show. */
export function holdPaging(on: boolean): void {
  held = on;
  if (!on) for (const w of [...waiters]) w();
}

/** Resolves when paging may go on, or the load was abandoned. */
function mayPage(signal: AbortSignal): Promise<void> {
  if (!held || signal.aborted) return Promise.resolve();
  return new Promise((resolve) => {
    const go = () => {
      waiters.delete(go);
      signal.removeEventListener('abort', go);
      resolve();
    };
    waiters.add(go);
    signal.addEventListener('abort', go, { once: true });
  });
}

export class LibraryList {
  /** The library (0 for a collection's list). */
  readonly libraryId: Id;
  /** A collection's titles instead of a library's. */
  readonly collectionId: Id | null;
  /** Unique among lists: `12` (a library), `c3` (a collection). */
  readonly key: string;
  readonly sort: LibrarySort;
  items: ItemSummary[] = [];
  total: number | null = null;
  done = false;
  error: unknown = null;
  /** Bumped on every change; the React snapshot. */
  version = 0;
  /** Bumped only when previous pages stop being a prefix (for All's merge). */
  generation = 0;
  private listeners = new Set<() => void>();
  private abort: AbortController | null = null;

  constructor(libraryId: Id, sort: LibrarySort, collectionId: Id | null = null) {
    this.libraryId = libraryId;
    this.collectionId = collectionId;
    this.key = collectionId === null ? String(libraryId) : `c${collectionId}`;
    this.sort = sort;
  }

  subscribe = (cb: () => void) => {
    this.listeners.add(cb);
    return () => {
      this.listeners.delete(cb);
      if (!requested.has(this) && lists.size > CACHE_LIMIT) trim();
    };
  };

  get subscribed(): boolean {
    return this.listeners.size > 0;
  }

  private emit() {
    this.version++;
    for (const l of this.listeners) l();
  }

  /**
   * Start (or restart) loading from the first page. With `keep`, the current
   * items stay on screen until the first fresh page replaces them (live updates).
   */
  load(keep = false): void {
    this.abort?.abort();
    const ctl = new AbortController();
    this.abort = ctl;
    if (!keep) {
      this.items = [];
      this.generation++;
    }
    this.done = false;
    this.error = null;
    this.emit();
    void this.run(ctl.signal);
  }

  private async run(signal: AbortSignal) {
    let cursor: string | null = null;
    let limit = FIRST_PAGE;
    let firstPage = true;
    try {
      do {
        if (!firstPage) await mayPage(signal);
        if (signal.aborted) return;
        const q: ItemsQuery = { cursor, limit, sort: this.sort };
        const page: Page<ItemSummary> =
          this.collectionId === null ? await api.libraryItems(this.libraryId, q, signal) : await api.collectionItems(this.collectionId, q, signal);
        if (signal.aborted) return;
        if (firstPage) this.generation++;
        this.items = firstPage ? page.items : this.items.concat(page.items);
        firstPage = false;
        this.total = page.total ?? (page.next ? null : this.items.length);
        rememberSummaries(page.items);
        cursor = page.next;
        limit = NEXT_PAGE;
        this.done = cursor === null;
        this.emit();
      } while (cursor);
    } catch (err) {
      if (signal.aborted) return;
      this.error = err;
      this.emit();
    }
  }

  dispose(): void {
    this.abort?.abort();
  }
}

const CACHE_LIMIT = 6;
const lists = new Map<string, LibraryList>();
// A render acquires all its lists before React subscribes. During a transition
// the previous space may still have subscribers, so trim again on unsubscribe.
let requested = new Set<LibraryList>();

function trim() {
  for (const [key, list] of lists) {
    if (lists.size <= CACHE_LIMIT) break;
    if (requested.has(list) || list.subscribed) continue;
    list.dispose();
    lists.delete(key);
  }
}

function cached(key: string, make: () => LibraryList): LibraryList {
  let list = lists.get(key);
  if (!list) {
    list = make();
    lists.set(key, list);
    list.load();
  }
  return list;
}

/** Keep the space together, even when All has more libraries than the back cache. */
export function getLibraryLists(ids: readonly Id[], sort: LibrarySort): LibraryList[] {
  const group = ids.map((id) => cached(`${id}|${sort}`, () => new LibraryList(id, sort)));
  requested = new Set(group);
  trim();
  return group;
}

/** Shared list per (library, sort); kept for instant back-navigation. */
export function getLibraryList(libraryId: Id, sort: LibrarySort): LibraryList {
  return getLibraryLists([libraryId], sort)[0];
}

/** Shared list per (collection, sort). */
export function getCollectionList(collectionId: Id, sort: LibrarySort): LibraryList {
  const list = cached(`c${collectionId}|${sort}`, () => new LibraryList(0, sort, collectionId));
  requested = new Set([list]);
  trim();
  return list;
}

/** Reload every cached list of a library (after `items_changed`), or of every library; collections span libraries, so theirs too. */
export function refreshLibrary(libraryId?: Id): void {
  for (const list of lists.values()) {
    if (libraryId === undefined || list.libraryId === libraryId || list.collectionId !== null) list.load(true);
  }
}

/** Reload the lists of a collection (after the collections changed), or of every collection. */
export function refreshCollections(collectionId?: Id): void {
  for (const list of lists.values()) {
    if (list.collectionId !== null && (collectionId === undefined || list.collectionId === collectionId)) list.load(true);
  }
}

export function useLibraryList(libraryId: Id, sort: LibrarySort): LibraryList {
  const list = getLibraryList(libraryId, sort);
  useSyncExternalStore(list.subscribe, () => list.version, () => list.version);
  return list;
}
