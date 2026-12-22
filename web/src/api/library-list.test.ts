import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ItemSummary, Page } from './types';

const libraryItems = vi.fn<(id: number, q: { cursor: string | null; limit: number }, signal?: AbortSignal) => Promise<Page<ItemSummary>>>();
vi.mock('./client', () => ({ api: { libraryItems: (...a: Parameters<typeof libraryItems>) => libraryItems(...a) } }));
vi.mock('./queries', () => ({ rememberSummaries: () => undefined }));

const { getLibraryList, getLibraryLists, holdPaging, LibraryList } = await import('./library-list');

const item = (id: number) => ({ id, title: `T${id}` }) as ItemSummary;
const flush = () => new Promise((r) => setTimeout(r, 0));

afterEach(() => {
  holdPaging(false);
  libraryItems.mockReset();
});

describe('LibraryList paging', () => {
  it('loads the first page while held, and the rest once released', async () => {
    libraryItems.mockImplementation((_id, { cursor }) => {
      if (cursor === null) return Promise.resolve({ items: [item(1)], next: 'a', total: 3 });
      if (cursor === 'a') return Promise.resolve({ items: [item(2)], next: 'b', total: 3 });
      return Promise.resolve({ items: [item(3)], next: null, total: 3 });
    });
    holdPaging(true);
    const list = new LibraryList(1, 'title');
    list.load();
    await flush();
    await flush();
    expect(list.items.map((i) => i.id)).toEqual([1]);
    expect(list.total).toBe(3);
    expect(list.done).toBe(false);
    expect(libraryItems).toHaveBeenCalledTimes(1);

    holdPaging(false);
    await flush();
    await flush();
    await flush();
    expect(list.items.map((i) => i.id)).toEqual([1, 2, 3]);
    expect(list.done).toBe(true);
  });

  it('lets a held load be abandoned without fetching more', async () => {
    libraryItems.mockImplementation((_id, { cursor }) => Promise.resolve({ items: [item(cursor === null ? 1 : 2)], next: cursor === null ? 'a' : null, total: 2 }));
    holdPaging(true);
    const list = new LibraryList(2, 'title');
    list.load();
    await flush();
    list.dispose();
    holdPaging(false);
    await flush();
    expect(libraryItems).toHaveBeenCalledTimes(1);
  });
});

describe('LibraryList cache', () => {
  it('retains all eight first pages until navigation, then trims unsubscribed lists to six', async () => {
    const signals = new Map<number, AbortSignal | undefined>();
    libraryItems.mockImplementation((id, _q, signal) => {
      signals.set(id, signal);
      return Promise.resolve({ items: [item(id)], next: null, total: 1 });
    });
    const ids = [11, 12, 13, 14, 15, 16, 17, 18];
    const group = getLibraryLists(ids, 'title');
    const offs = group.map((list) => list.subscribe(() => undefined));
    await flush();
    expect(group.map((list) => list.items[0].id)).toEqual(ids);
    expect(getLibraryLists(ids, 'title')).toEqual(group);
    expect(libraryItems).toHaveBeenCalledTimes(8);

    // The new space is acquired before React releases the old subscriptions.
    expect(getLibraryList(11, 'title')).toBe(group[0]);
    expect([...signals.values()].some((signal) => signal?.aborted)).toBe(false);
    for (const off of offs) off();
    expect([...signals.values()].filter((signal) => signal?.aborted)).toHaveLength(2);
    expect(signals.get(11)?.aborted).toBe(false);
    expect(getLibraryList(12, 'title')).not.toBe(group[1]);
    await flush();
  });

  it('keeps an old generation visible during refresh and resets it when the first fresh page arrives', async () => {
    libraryItems.mockResolvedValueOnce({ items: [item(1)], next: null, total: 1 })
      .mockResolvedValueOnce({ items: [item(2)], next: null, total: 1 });
    const list = new LibraryList(42, 'added');
    list.load();
    await flush();
    const generation = list.generation;
    list.load(true);
    expect(list.items[0].id).toBe(1);
    expect(list.generation).toBe(generation);
    await flush();
    expect(list.generation).toBeGreaterThan(generation);
    expect(list.items[0].id).toBe(2);
  });
});
