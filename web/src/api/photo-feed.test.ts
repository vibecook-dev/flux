import { describe, expect, it, vi } from 'vitest';
import { FluxApiError } from './client';
import { MAX_PAGES, PAGE_SIZE, PhotoFeed, photoLayout, photoUrl } from './photo-feed';
import type { Photo, PhotoPage } from './types';

function page(n: number): PhotoPage {
  const photos: Photo[] = Array.from({ length: PAGE_SIZE }, (_, i) => ({
    id: 1 + n * PAGE_SIZE + i,
    taken: 20200229231415,
    available: true,
    bytes: 1049,
    from_exif: true,
    metadata_pending: false,
    name: 'photo.jpg',
    width: 24,
    height: 36,
    format: 'jpeg',
    version: '1/2',
  }));
  return { photos, older: String(n + 1), newer: n > 0 ? String(n - 1) : null };
}

describe('photo timeline', () => {
  it('keeps sparse media filters quiet throughout a large import', async () => {
    const client = {
      photoFolders: vi.fn(),
      photos: vi.fn(() => Promise.resolve({ photos: [], older: null, newer: null })),
      photoMonths: vi.fn(() => Promise.resolve([])),
    };
    const videos = new PhotoFeed(9, undefined, { media: 'videos' }, client);
    const pictures = new PhotoFeed(9, undefined, { media: 'photos' }, client);
    await Promise.all([videos.load(), pictures.load()]);
    const scan = {
      state: 'scanning' as const,
      items_added: 24,
      items_removed: 0,
      items_updated: 0,
      files_total: null,
      started_at: 100,
    };
    let reloads = 0;
    let clips = 0;
    for (let n = 24; n < 1_000_000; n += 500) {
      scan.items_added = n;
      if (videos.needsRefresh(scan)) clips++;
      if (pictures.needsRefresh(scan)) reloads++;
    }
    expect(clips).toBe(0);
    expect(reloads).toBeGreaterThan(0);
    expect(reloads).toBeLessThan(15);
    const checking = { ...scan, files_total: 1_000_000 };
    expect(videos.needsRefresh(checking)).toBe(true);
    expect(videos.needsRefresh({ ...checking, items_updated: 96 })).toBe(false);
    expect(videos.needsRefresh({ ...checking, state: 'idle' })).toBe(true);
    expect(pictures.needsRefresh({ ...scan, started_at: 101, items_added: 1 })).toBe(true);
  });

  it('refreshes provisional dates once after validating the first screen', async () => {
    const landing = page(0);
    landing.photos[0].metadata_pending = true;
    const feed = new PhotoFeed(
      1,
      undefined,
      {},
      {
        photoFolders: vi.fn(),
        photos: vi.fn(() => Promise.resolve(landing)),
        photoMonths: vi.fn(() => Promise.resolve([])),
      },
    );
    await feed.load();
    const progress = {
      state: 'scanning' as const,
      items_added: 500,
      items_removed: 0,
      items_updated: 0,
      files_total: 500,
      started_at: 50,
    };
    expect(feed.needsRefresh(progress)).toBe(true);
    expect(feed.needsRefresh(progress)).toBe(false);
    expect(feed.needsRefresh({ ...progress, items_updated: 96 })).toBe(true);
    expect(feed.needsRefresh({ ...progress, items_updated: 200 })).toBe(false);
  });

  it('keeps a sliding window, can return to the newest photo, and only fetches months once', async () => {
    const photoMonths = vi.fn(() => Promise.resolve([{ month: 202002, count: 1_000_000 }]));
    const photos = vi.fn((_id: number, q?: { cursor?: string }) => Promise.resolve(page(Number(q?.cursor ?? 0))));
    const feed = new PhotoFeed(15, 202002, {}, { photoFolders: vi.fn(), photos, photoMonths });
    await feed.load();
    expect(photos.mock.calls[0][1]).toMatchObject({ month: 202002, limit: PAGE_SIZE });
    for (let i = 0; i < 20; i++) await feed.load('older');
    const size = MAX_PAGES * PAGE_SIZE;
    expect(feed.snapshot().photos).toHaveLength(size);
    expect(feed.snapshot().offset).toBe(21 * PAGE_SIZE - size);
    for (let i = 0; i < 20; i++) await feed.load('newer');
    expect(feed.snapshot().newer).toBeNull();
    expect(feed.snapshot().offset).toBe(0);
    expect(feed.snapshot().photos.map((p) => p.id)).toEqual(Array.from({ length: size }, (_, i) => i + 1));
    expect(photoMonths).toHaveBeenCalledTimes(1);
    expect(photoUrl(feed.snapshot().photos[0], 'thumb')).toBe('/api/v1/photos/1/thumb?v=1%2F2');
  });

  it('aligns the first tile after an explicit jump without changing automatic prepend behavior', async () => {
    const photos = vi.fn((_id: number, q?: { cursor?: string }) => Promise.resolve(page(Number(q?.cursor ?? 3))));
    const feed = new PhotoFeed(
      1,
      202204,
      {},
      { photoFolders: vi.fn(), photos, photoMonths: () => Promise.resolve([]) },
    );
    await feed.load();
    await feed.load('newer');
    expect(feed.snapshot().offset).toBe(-PAGE_SIZE);
    await feed.load('newer', true);
    expect(feed.snapshot().offset).toBe(0);
    expect(feed.snapshot().photos[0].id).toBe(1 + PAGE_SIZE);
  });

  it('returns from video playback with the last complete page and its filtered cursors', async () => {
    const photos = vi.fn((_id: number, q?: { cursor?: string }) => Promise.resolve(page(Number(q?.cursor ?? 0))));
    const feed = new PhotoFeed(
      8,
      undefined,
      { media: 'videos', folder: 5 },
      { photoFolders: vi.fn(), photos, photoMonths: vi.fn() },
    );
    await feed.load();
    const pending = feed.load('older');
    const saved = feed.bookmark();
    feed.stop();
    await pending;
    expect(saved.snapshot()).toMatchObject({ loading: null, older: '1' });
    await saved.load('older');
    expect(photos.mock.calls.at(-1)?.[1]).toMatchObject({ media: 'videos', folder: 5, cursor: '1' });
    expect(saved.snapshot().photos).toHaveLength(2 * PAGE_SIZE);
    expect(feed.snapshot().photos).toHaveLength(PAGE_SIZE);
  });

  it('deduplicates scroll requests and ignores completion after a reset or unmount', async () => {
    let finish!: (result: PhotoPage) => void;
    const deferred = new Promise<PhotoPage>((resolve) => {
      finish = resolve;
    });
    const photos = vi
      .fn(() => Promise.resolve(page(0)))
      .mockResolvedValueOnce(page(0))
      .mockReturnValueOnce(deferred);
    const feed = new PhotoFeed(
      3,
      undefined,
      {},
      { photoFolders: vi.fn(), photos, photoMonths: () => Promise.resolve([]) },
    );
    await feed.load();
    const first = feed.load('older');
    expect(feed.load('older')).toBe(first);
    await feed.load();
    finish(page(1));
    await first;
    expect(feed.snapshot().photos).toHaveLength(PAGE_SIZE);
    expect(photos).toHaveBeenCalledTimes(3);
    const last = feed.load('older');
    feed.stop();
    await last;
    expect(feed.snapshot().photos).toHaveLength(PAGE_SIZE);
  });

  it('retains the visible page on failure and stops at a vanished boundary', async () => {
    const photos = vi
      .fn(() => Promise.resolve(page(0)))
      .mockResolvedValueOnce(page(0))
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({ photos: [], older: null, newer: null });
    const feed = new PhotoFeed(
      1,
      undefined,
      {},
      { photoFolders: vi.fn(), photos, photoMonths: () => Promise.resolve([]) },
    );
    await feed.load();
    await feed.load('older');
    expect(feed.snapshot()).toMatchObject({ failed: 'older', loading: null });
    expect(feed.snapshot().photos).toHaveLength(PAGE_SIZE);
    await feed.load('older');
    expect(feed.snapshot()).toMatchObject({ older: null, failed: null });
    await feed.load('older');
    expect(photos).toHaveBeenCalledTimes(3);
  });

  it('keeps only one copy when an updated camera date moves a photo through a cursor', async () => {
    const first = page(0);
    const second = page(1);
    second.photos[0].id = first.photos.at(-1)!.id;
    const photos = vi.fn().mockResolvedValueOnce(first).mockResolvedValueOnce(second);
    const feed = new PhotoFeed(
      1,
      undefined,
      {},
      { photos, photoMonths: vi.fn().mockResolvedValue([]), photoFolders: vi.fn() },
    );
    await feed.load();
    await feed.load('older');
    const items = feed.snapshot().photos;
    expect(items.length).toBe(2 * PAGE_SIZE - 1);
    expect(new Set(items.map((p) => p.id)).size).toBe(items.length);
    expect(second.photos.length).toBe(PAGE_SIZE);
  });

  it('pages through folder summaries, preserving search and recovering if a cursor disappears', async () => {
    const photoMonths = vi.fn();
    const photos = vi.fn();
    const photoFolders = vi
      .fn()
      .mockResolvedValueOnce({
        folders: [{ id: 8, path: 'Family 2', count: 331, cover: page(0).photos[0] }],
        next: 'f.8',
        previous: null,
      })
      .mockResolvedValueOnce({
        folders: [{ id: 12, path: 'Family 20', count: 12, cover: page(1).photos[0] }],
        next: 'f.12',
        previous: 'b.12',
      })
      .mockRejectedValueOnce(new FluxApiError(400, '/folders', 'stale cursor'));
    const feed = new PhotoFeed(4, undefined, { search: 'family' }, { photos, photoMonths, photoFolders });
    await feed.load();
    await feed.load('older');
    expect(photoFolders.mock.calls[1].slice(0, 3)).toEqual([4, 'family', 'f.8']);
    expect(feed.snapshot().photos.map((p) => p.folder?.id)).toEqual([8, 12]);
    await feed.load('older');
    expect(feed.snapshot().failed).toBe('start');
    expect(photos).not.toHaveBeenCalled();
    expect(photoMonths).not.toHaveBeenCalled();
  });

  it('bounds requests even on ultrawide and high-DPI monitors', () => {
    for (const [w, h] of [
      [3840, 2160],
      [7680, 4320],
      [5000, 900],
      [390, 844],
    ]) {
      for (const dense of [false, true]) {
        const { end, first } = photoLayout(w, h, 700, 0, PAGE_SIZE * MAX_PAGES, dense);
        expect(end - first).toBeLessThanOrEqual(dense ? 192 : 112);
      }
    }
  });

  it('keeps row geometry local at either end of a million-photo timeline', () => {
    for (const width of [320, 390, 1000, 1440, 3840]) {
      for (const offset of [-999999, -96, 0, 96, 999999]) {
        const layout = photoLayout(width, 900, 1500, offset, 480, false);
        const { cols, origin, pad, first, end, step, gap, visible } = layout;
        expect(cols * origin + pad).toBe(offset);
        expect(pad).toBeGreaterThanOrEqual(0);
        expect(pad).toBeLessThan(cols);
        expect(step * cols - gap).toBeCloseTo(width);
        expect(first).toBeLessThanOrEqual(visible);
        expect(end).toBeGreaterThan(visible);
        expect(end - first).toBeLessThanOrEqual((Math.ceil(900 / step) + 5) * cols);
      }
    }
  });
});
