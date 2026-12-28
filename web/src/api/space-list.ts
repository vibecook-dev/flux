/**
 * A space's titles for the lenses: one library, or every film and show library
 * merged into "All" (videos libraries are browsed by folder, so they stay out).
 * Built on LibraryList's paged loading; the merged list keeps the server's sort
 * by merging the per-library lists with the same order.
 */
import { useMemo, useSyncExternalStore } from 'react';
import { titleSortKey } from './format';
import { getCollectionList, getLibraryLists, type LibraryList } from './library-list';
import type { ItemSummary, Library, LibrarySort } from './types';
import { hasTimeline } from './types';

/** `all`, a library id, or a collection (`c3`). */
export type SpaceId = 'all' | number | `c${number}`;

/** The collection a space is, if it is one. */
export function collectionOf(id: SpaceId): number | null {
  return typeof id === 'string' && id.startsWith('c') ? Number(id.slice(1)) || null : null;
}

export interface SpaceSnapshot {
  items: readonly ItemSummary[];
  /** Titles in the space once known (sizes skeletons while pages arrive). */
  total: number | null;
  done: boolean;
  error: unknown;
  /** Changes whenever any of the above does. */
  version: string;
  reload: () => void;
}

/** Libraries that make up "All". */
export function allLibraries(libraries: readonly Library[]): Library[] {
  return libraries.filter((l) => l.kind !== 'videos' && !hasTimeline(l.kind));
}

function compare(sort: LibrarySort): (a: ItemSummary, b: ItemSummary) => number {
  const byTitle = (a: ItemSummary, b: ItemSummary) => titleSortKey(a.title).localeCompare(titleSortKey(b.title));
  switch (sort) {
    case 'title':
      return byTitle;
    case '-title':
      return (a, b) => byTitle(b, a);
    case 'year':
      return (a, b) => (a.year ?? 9999) - (b.year ?? 9999) || byTitle(a, b);
    case '-year':
      return (a, b) => (b.year ?? -1) - (a.year ?? -1) || byTitle(a, b);
    case 'added':
      return (a, b) => a.added_at - b.added_at || byTitle(a, b);
    case '-added':
      return (a, b) => b.added_at - a.added_at || byTitle(a, b);
    case 'duration':
      return (a, b) => (a.duration_ms ?? Number.MAX_SAFE_INTEGER) - (b.duration_ms ?? Number.MAX_SAFE_INTEGER) || byTitle(a, b);
    case '-duration':
      return (a, b) => (b.duration_ms ?? -1) - (a.duration_ms ?? -1) || byTitle(a, b);
  }
}

type Source = Pick<LibraryList, 'items' | 'done' | 'generation'>;

/**
 * A stable k-way merge for one space. Stop at the first exhausted, unfinished
 * source: its next item might beat (or tie) every other head. Append only
 * settled rows, so the cursor for each library never needs to move backwards
 * until a library refresh replaces its pages.
 */
export function createSpaceMerge(sort: LibrarySort) {
  const cmp = compare(sort);
  let cursors: { list: Source; generation: number; next: number }[] = [];
  let items: readonly ItemSummary[] = [];

  return (lists: readonly Source[]): readonly ItemSummary[] => {
    if (lists.length !== cursors.length || cursors.some((c, i) => c.list !== lists[i] || c.generation !== c.list.generation)) {
      cursors = lists.map((list) => ({ list, generation: list.generation, next: 0 }));
      items = [];
    }
    if (lists.length === 1) return lists[0].items;

    const added: ItemSummary[] = [];
    merge: for (;;) {
      let best: (typeof cursors)[number] | undefined;
      for (const c of cursors) {
        const head = c.list.items[c.next];
        if (!head) {
          if (!c.list.done) break merge;
        } else if (!best || cmp(head, best.list.items[best.next]) < 0) {
          best = c;
        }
      }
      if (!best) break;
      added.push(best.list.items[best.next++]);
    }
    // Previous snapshots can still be on screen. Never mutate their array,
    // and let the lenses skip work when no additional row is ready.
    if (added.length) items = items.concat(added);
    return items;
  };
}

function snapshotOf(lists: readonly LibraryList[], merge: ReturnType<typeof createSpaceMerge>): SpaceSnapshot {
  const version = lists.map((l) => `${l.key}:${l.version}`).join(',');
  const items = merge(lists);
  const totals = lists.map((l) => l.total);
  return {
    items,
    total: totals.some((t) => t === null) ? null : totals.reduce<number>((n, t) => n + (t ?? 0), 0),
    done: lists.every((l) => l.done),
    error: lists.find((l) => l.error !== null)?.error ?? null,
    version,
    reload: () => {
      for (const l of lists) l.load();
    },
  };
}

/**
 * Subscribe to a space's titles. `libraries` is the server's list (needed for
 * "All"); while it is still loading, "All" is empty and not done.
 */
export function useSpaceList(space: SpaceId, sort: LibrarySort, libraries: readonly Library[] | undefined): SpaceSnapshot {
  const collection = collectionOf(space);
  const ids = useMemo(() => {
    // A photo library has its own bounded timeline. Never start the
    // video list's background sweep for it, even on a cold deep link.
    if (typeof space === 'number') return libraries && !hasTimeline(libraries.find((l) => l.id === space)?.kind) ? [space] : [];
    if (space !== 'all') return [];
    return libraries ? allLibraries(libraries).map((l) => l.id) : [];
  }, [space, libraries]);
  const lists = useMemo(
    () => (collection !== null ? [getCollectionList(collection, sort)] : getLibraryLists(ids, sort)),
    [collection, ids, sort],
  );
  const merge = useMemo(() => createSpaceMerge(sort), [sort]);
  const subscribe = useMemo(
    () => (cb: () => void) => {
      const offs = lists.map((l) => l.subscribe(cb));
      return () => offs.forEach((off) => off());
    },
    [lists],
  );
  const version = useSyncExternalStore(
    subscribe,
    () => lists.map((l) => l.version).join(','),
    () => lists.map((l) => l.version).join(','),
  );
  const pending = space === 'all' && libraries === undefined;
  return useMemo(() => {
    if (pending) return { items: [], total: null, done: false, error: null, version: 'pending', reload: () => undefined };
    return snapshotOf(lists, merge);
    // `version` changes whenever a list changes.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [lists, merge, version, pending]);
}
