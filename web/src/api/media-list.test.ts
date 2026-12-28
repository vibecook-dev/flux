import { afterEach, describe, expect, it, vi } from 'vitest';
import type { MediaQuery } from './client';
import { asTile, MEDIA_PAGE, MEDIA_WINDOW, MediaList } from './media-list';
import type { MediaEntry, MediaPage } from './types';

const query = { media: 'all', sort: 'title', show: 'all', q: '' } as const;
const size = MEDIA_PAGE;
function entry(id: number): MediaEntry {
  return {
    id, taken: 20230203150000, name: `Photo ${id}.jpg`, bytes: 100, available: true, format: 'jpeg',
    metadata_pending: false, from_exif: true, width: 2160, height: 3840, version: '1/2', added_at: 1000,
  };
}
function page({ offset, limit }: MediaQuery, total = 1_000_000): MediaPage {
  return { offset, total, items: Array.from({ length: Math.min(limit, Math.max(0, total - offset)) }, (_, i) => entry(i + 1 + offset)) };
}
function mock(total?: number) {
  return { media: vi.fn((_lib: number, q: MediaQuery, _signal?: AbortSignal) => Promise.resolve(page(q, total))) };
}
// Only mock requests and resolved promises. No network or timer needed.
async function flush() {
  for (let i = 0; i < 14; i++) await Promise.resolve();
}

describe('mixed library windows', () => {
  afterEach(() => vi.useRealTimers());

  it('keeps item IDs disjoint and points clips at artwork, never a photo endpoint', () => {
    const image = asTile(entry(8));
    const clip = asTile({ ...entry(9), video: { item_id: 8, duration_ms: 5204, art_url: '/art/3', from_container: true } });
    expect(image.id).toBe(-8);
    expect(image.poster?.url).toBe('/api/v1/photos/8/thumb?v=1%2F2');
    expect(image.year).toBe(2023);
    expect(clip.id).toBe(8);
    expect(clip.poster?.url).toBe('/art/3');
    expect(clip.duration_ms).toBe(5204);
  });

  it('jumps over a million-item list without retrieving the intervening pages', async () => {
    const client = mock();
    const list = new MediaList(1, { ...query, media: 'videos', sort: 'colour' }, client);
    list.start();
    await flush();
    expect(client.media).toHaveBeenCalledTimes(1);
    list.visit(5000 * size + 70, 5000 * size + 88);
    await flush();
    expect(client.media).toHaveBeenCalledTimes(2);
    expect(client.media.mock.calls[1][1]).toMatchObject({ offset: 5000 * size, limit: size, media: 'videos', sort: 'colour' });
    expect(list.snapshot().items[70].media.id).toBe(5000 * size + 71);
    list.stop();
  });

  it('bounds the retained rows and walks back through a partial last page in order', async () => {
    const total = 12 * size + 7;
    const list = new MediaList(5, query, mock(total));
    list.start();
    await flush();
    const walk = async (pos: number) => {
      list.visit(pos, pos + 22);
      await flush();
      const { items, offset } = list.snapshot();
      expect(items.length).toBeLessThanOrEqual(MEDIA_WINDOW);
      expect(items[pos - offset].media.id).toBe(pos + 1);
      expect(items.every((it, i) => it.media.id === i + offset + 1)).toBe(true);
    };
    for (let pos = 0; pos < total; pos += size - 20) await walk(pos);
    for (let pos = total - 1; pos >= 0; pos -= size - 20) await walk(pos);
    await walk(0);
    list.stop();
  });

  it('recovers an overlapping page during an import with one consistent read', async () => {
    const client = mock();
    const list = new MediaList(4, query, client);
    list.start();
    await flush();
    client.media.mockImplementationOnce((_lib, q) => {
      const next = page(q);
      next.items[0] = entry(size);
      return Promise.resolve(next);
    });
    list.visit(size - 10, size + 20);
    await flush();
    expect(client.media).toHaveBeenCalledTimes(3);
    expect(client.media.mock.calls[2][1]).toMatchObject({ offset: 0, limit: size * 2 });
    const items = list.snapshot().items;
    expect(new Set(items.map((i) => i.id)).size).toBe(items.length);
    expect(items[size].id).toBe(-size - 1);
    list.stop();
  });

  it('keeps a visible focus on lens changes and reuses unchanged cards on refresh', async () => {
    const client = mock();
    const list = new MediaList(4, query, client);
    list.start();
    await flush();
    list.visit(50, 80);
    expect(list.anchor(-51)).toBe(-51);
    expect(list.anchor(null)).toBe(-65);
    expect(list.anchor(-120)).toBe(-65);
    const old = list.snapshot().items;
    const updated = page(client.media.mock.calls[0][1]);
    updated.items[50].blurhash = 'new';
    client.media.mockResolvedValueOnce(updated);
    list.refresh();
    await flush();
    expect(list.snapshot().items[51]).toBe(old[51]);
    expect(list.snapshot().items[50]).not.toBe(old[50]);
    list.stop();
  });

  it('aborts stale requests, ignores late results, and handles an empty folder', async () => {
    const client = mock(0);
    let finish!: (page: MediaPage) => void;
    client.media.mockImplementationOnce(() => new Promise((resolve) => { finish = resolve; }));
    const list = new MediaList(4, { ...query, folder: '' }, client);
    list.start();
    list.stop();
    expect(client.media.mock.calls[0][2]?.aborted).toBe(true);
    list.start();
    await flush();
    finish(page(client.media.mock.calls[0][1]));
    await flush();
    expect(list.snapshot().total).toBe(0);
    expect(list.snapshot().items).toEqual([]);
    list.stop();
  });

  it('preserves the visible page while retrying a failed adjacent request', async () => {
    const client = mock();
    const list = new MediaList(1, query, client);
    list.start();
    await flush();
    client.media.mockRejectedValueOnce(new Error('offline'));
    list.visit(size - 5, size + 10);
    await flush();
    expect(list.snapshot().error).toBeInstanceOf(Error);
    expect(list.snapshot().items).toHaveLength(size);
    list.retry();
    await flush();
    expect(list.snapshot().error).toBeNull();
    expect(list.snapshot().items).toHaveLength(size * 2);
    list.stop();
  });

  it('polls only the colour count and leaves the open viewer alone until it closes', async () => {
    vi.useFakeTimers();
    const client = mock(15);
    client.media.mockImplementationOnce((_lib, q) => Promise.resolve({ ...page(q, 15), colour_pending: 12 }));
    const list = new MediaList(4, { ...query, sort: 'colour' }, client);
    list.start();
    await flush();
    const items = list.snapshot().items;
    list.hold(true);
    await vi.advanceTimersByTimeAsync(3200);
    expect(client.media.mock.calls[1][1]).toMatchObject({ limit: 1, offset: 0, media: 'photos', sort: 'colour' });
    expect(list.snapshot().items).toBe(items);
    expect(list.snapshot().changed).toBe(true);
    list.hold(false);
    await flush();
    expect(list.snapshot().changed).toBe(false);
    expect(list.snapshot().pending).toBe(0);
    list.stop();
    await vi.advanceTimersByTimeAsync(10000);
    expect(client.media).toHaveBeenCalledTimes(3);
  });
});
