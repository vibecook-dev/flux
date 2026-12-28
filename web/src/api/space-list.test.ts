import { describe, expect, it } from 'vitest';
import { allLibraries, createSpaceMerge } from './space-list';
import { LIBRARY_SORTS, type ItemSummary, type Library, type LibrarySort } from './types';

const MIN = 60 * 1000;

const it0 = (id: number, title: string, year: number | null, added = 0, duration: number | null = null): ItemSummary => ({
  id,
  kind: 'movie',
  title,
  parent_title: null,
  year,
  subtitle: null,
  poster: null,
  backdrop: null,
  progress: null,
  badges: [],
  child_count: null,
  unwatched_count: null,
  available: true,
  added_at: added,
  duration_ms: duration,
});

const source = (items: ItemSummary[], done = true) => ({ items, done, generation: 0 });
const mergeSorted = (lists: ItemSummary[][], sort: LibrarySort) => createSpaceMerge(sort)(lists.map((items) => source(items)));

describe('mergeSorted', () => {
  it('merges per-library lists in the server order (articles ignored)', () => {
    const a = [it0(1, 'Alien', 1979), it0(2, 'The Matrix', 1999)];
    const b = [it0(3, 'Heat', 1995), it0(4, 'Zodiac', 2007)];
    expect(mergeSorted([a, b], 'title').map((i) => i.title)).toEqual(['Alien', 'Heat', 'The Matrix', 'Zodiac']);
  });

  it('merges by year, newest first, undated last', () => {
    const a = [it0(1, 'B', 2010), it0(2, 'C', null)];
    const b = [it0(3, 'A', 2020), it0(4, 'D', 1990)];
    expect(mergeSorted([a, b], '-year').map((i) => i.id)).toEqual([3, 1, 4, 2]);
  });

  it('merges by date added, newest first', () => {
    const a = [it0(1, 'A', 2000, 50), it0(2, 'B', 2000, 10)];
    const b = [it0(3, 'C', 2000, 40)];
    expect(mergeSorted([a, b], '-added').map((i) => i.id)).toEqual([1, 3, 2]);
  });

  it('merges by length, shortest first, unknown lengths last, ties by title', () => {
    const a = [it0(1, 'B', 2000, 0, 90 * MIN), it0(2, 'C', 2000, 0, 120 * MIN), it0(3, 'Z', 2000, 0, null)];
    const b = [it0(4, 'A', 2000, 0, 90 * MIN), it0(5, 'D', 2000, 0, null)];
    expect(mergeSorted([a, b], 'duration').map((i) => i.id)).toEqual([4, 1, 2, 5, 3]);
  });

  it('merges by length, longest first, unknown lengths still last', () => {
    const a = [it0(2, 'C', 2000, 0, 120 * MIN), it0(1, 'B', 2000, 0, 90 * MIN), it0(3, 'Z', 2000, 0, null)];
    const b = [it0(4, 'A', 2000, 0, 90 * MIN), it0(5, 'D', 2000, 0, null)];
    expect(mergeSorted([a, b], '-duration').map((i) => i.id)).toEqual([2, 4, 1, 5, 3]);
  });

  it('handles empty lists', () => {
    expect(mergeSorted([[], []], 'title')).toEqual([]);
  });
});

describe('allLibraries', () => {
  it('leaves videos libraries out of All', () => {
    const lib = (id: number, kind: Library['kind']) => ({ id, kind }) as Library;
    expect(allLibraries([lib(1, 'movies'), lib(2, 'videos'), lib(3, 'shows'), lib(4, 'photos'), lib(5, 'photos_videos')]).map((l) => l.id)).toEqual([1, 3]);
  });
});

describe('incremental merge', () => {
  it('waits for every first page and stops before an unknown head, even for ties', () => {
    const merge = createSpaceMerge('title');
    const a = source([it0(1, 'Alien', 1979)], false);
    const b = source([], false);
    expect(merge([a, b])).toEqual([]);
    b.items = [it0(2, 'Alien', 1979), it0(3, 'Zodiac', 2007)];
    const first = merge([a, b]);
    expect(first.map((i) => i.id)).toEqual([1]);
    b.done = true;
    expect(merge([a, b])).toBe(first);
    a.items = [...a.items, it0(4, 'Alien', 1979), it0(5, 'Heat', 1995)];
    expect(merge([a, b]).map((i) => i.id)).toEqual([1, 4, 2, 5]);
    a.done = true;
    const last = merge([a, b]);
    expect(last.map((i) => i.id)).toEqual([1, 4, 2, 5, 3]);
    expect(merge([a, b])).toBe(last);
    expect(first.map((i) => i.id)).toEqual([1]);
  });

  it('resets consumed positions for a refreshed page, reordered lists or a new source', () => {
    const merge = createSpaceMerge('title');
    const a = source([it0(1, 'Alien', 1979)]);
    const b = source([it0(2, 'Heat', 1995)]);
    expect(merge([a, b]).map((i) => i.id)).toEqual([1, 2]);
    a.generation++;
    a.items = [it0(3, 'Heat', 1995)];
    expect(merge([a, b]).map((i) => i.id)).toEqual([3, 2]);
    expect(merge([b, a]).map((i) => i.id)).toEqual([2, 3]);
    expect(merge([b, source([])])).toEqual(b.items);
    expect(merge([a])).toBe(a.items);
    expect(merge([])).toEqual([]);
  });

  it.each(LIBRARY_SORTS)('emits immutable prefixes of the complete %s order as pages arrive', (sort) => {
    const merge = createSpaceMerge(sort);
    const lists = [source([], false), source([], false), source([], false)];
    const ranked = Array.from({ length: 30 }, (_, i) => it0(i + 1, `Film ${100 + i}`, 1950 + i, i, i * MIN));
    const expected = sort.startsWith('-') ? ranked.reverse() : ranked;
    const pages = lists.map((_, k) => expected.filter((_, i) => i % lists.length === k));
    for (const k of [1, 2, 0, 2, 0, 1, 1, 0, 2]) {
      const list = lists[k];
      list.items = list.items.concat(pages[k].splice(0, 4));
      list.done = pages[k].length === 0;
      const visible = merge(lists);
      expect(visible).toEqual(expected.slice(0, visible.length));
    }
    expect(merge(lists)).toEqual(expected);
  });
});
