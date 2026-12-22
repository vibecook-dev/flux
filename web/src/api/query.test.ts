import { afterEach, describe, expect, it, vi } from 'vitest';
import { invalidateChanges, invalidateItem, keys } from './queries';
import { clearQueryCache, invalidateQueries, peekQuery, prefetchQuery, setQueryData } from './query';

afterEach(clearQueryCache);

/** Probe each key with prefetch, which skips fresh entries. */
function refetched(keys: string[]): string[] {
  const load = vi.fn((key: string) => Promise.resolve(key));
  for (const key of keys) prefetchQuery(key, () => load(key));
  return load.mock.calls.map(([key]) => key);
}

describe('query invalidation', () => {
  it('refreshes both entries of one ID without staling other IDs with the same prefix', () => {
    const cached = [keys.item(1), keys.item(10), keys.item(101), keys.facts(1), keys.facts(10), keys.home];
    for (const key of cached) setQueryData(key, key);
    invalidateItem(1);
    expect(peekQuery(keys.item(1))).toBe(keys.item(1));
    expect(refetched(cached)).toEqual([keys.item(1), keys.facts(1)]);
  });

  it('refreshes the list and all historical changesets whose displayed titles or links may change', () => {
    const cached = [keys.changes, keys.changeset(7), keys.changeset(12), keys.item(7), keys.facts(7)];
    for (const key of cached) setQueryData(key, key);
    invalidateChanges();
    expect(refetched(cached)).toEqual([keys.changes, keys.changeset(7), keys.changeset(12)]);
  });

  it('can still invalidate a whole family after a bulk action', () => {
    const cached = [keys.children(1), keys.children(20), keys.item(1), keys.home];
    for (const key of cached) setQueryData(key, key);
    invalidateQueries('children:');
    expect(refetched(cached)).toEqual([keys.children(1), keys.children(20)]);
  });
});
