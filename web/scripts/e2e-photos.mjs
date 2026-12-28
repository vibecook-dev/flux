#!/usr/bin/env node
// A self-contained, real-server photo smoke test + measurements. Build
// flux-server --release and web with VITE_FLUX_API=/ first. Set FLUX_WORK
// to scratch space. No personal media, ffmpeg or external services needed.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { linkSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync, existsSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright-core';
import { fluxWork, resultFile } from './work.mjs';

const web = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const repo = resolve(web, '..');
const win = process.platform === 'win32';
const bin =
  process.env.FLUX_SERVER ??
  join(process.env.CARGO_TARGET_DIR ?? join(repo, 'target'), 'release', win ? 'flux-server.exe' : 'flux-server');
const base = 'http://127.0.0.1:' + (process.env.E2E_PORT ?? '18506');
const count = Number(process.env.PHOTOS ?? 10000);
const work = fluxWork('synthetic photos and results');
const output = resultFile('flux-e2e-photos.json');
assert(Number.isSafeInteger(count) && count >= 1200);
assert(
  existsSync(bin) && existsSync(join(web, 'dist', 'index.html')),
  'Build the server and the real web client first',
);
assert(
  !(await fetch(base).then(
    () => true,
    () => false,
  )),
  'E2E_PORT is busy',
);
while (existsSync(join(work, 'QUIET'))) await sleep(60000);

mkdirSync(dirname(output), { recursive: true });
mkdirSync(join(work, 'tmp'), { recursive: true });
const run = mkdtempSync(join(work, 'tmp', 'photos-'));
const camera = join(run, 'Camera');
// The optional camera-sized case uses only gen-photo-samples.py's
// synthetic JPEG. Create one copy per date and link within scratch.
const fullSize = process.env.PHOTO_SAMPLES;
const jpeg = readFileSync(
  fullSize ? join(fullSize, 'photo.jpg') : join(repo, 'crates', 'flux-photo', 'tests', 'rotated.jpg'),
);
const stamp = jpeg.indexOf(fullSize ? '2018:10:20 16:15:14' : '2020:02:29 23:14:15');
assert(stamp >= 0);
// Lots of ties at each timestamp. Split over subdirectories to cover path handling.
for (let i = 0; i < count; i++) {
  const root = join(camera, 'Trip ' + Math.floor(i / 100));
  if (!(i % 100)) mkdirSync(root, { recursive: true });
  const dest = join(root, 'Café ' + i + '.jpg');
  if (fullSize && i >= 10) {
    // NTFS has a link count limit. Start a new set every 5,000 files.
    const group = Math.floor(i / 5000);
    const first = group * 5000 + (i % 10);
    if (i !== first) {
      linkSync(join(camera, 'Trip ' + group * 50, 'Café ' + first + '.jpg'), dest);
      continue;
    }
  }
  jpeg.write(String(2010 + (i % 10)) + ':02:14 23:14:15', stamp, 'ascii');
  writeFileSync(dest, jpeg);
}
const checkFrames = process.env.PHOTO_FRAMES === '1';
assert(!checkFrames || process.env.FLUX_FFMPEG, 'PHOTO_FRAMES needs FLUX_FFMPEG');
const args = [
  '--data-dir',
  join(run, 'data'),
  '--web-dir',
  join(web, 'dist'),
  '--bind',
  '127.0.0.1',
  '--port',
  new URL(base).port,
  '--tailnet',
  'off',
  ...(checkFrames ? [] : ['--no-jobs']),
  '--no-watch',
  '--update-check',
  'false',
  '--library',
  'Trips:photos:' + camera,
];
const start = performance.now();
// Do not inherit a real server's libraries, keys or networking settings.
const env = Object.fromEntries(
  Object.entries(process.env).filter(
    ([key]) =>
      !key.startsWith('TMDB_') &&
      (!key.startsWith('FLUX_') || ['FLUX_FFMPEG', 'FLUX_FFPROBE', 'FLUX_VIDEO_ENCODER'].includes(key)),
  ),
);
const server = win ? spawn(bin, args, { env, windowsHide: true }) : spawn('nice', ['-n', '19', bin, ...args], { env });
server.stderr.pipe(process.stderr);
server.stdout.pipe(process.stdout);
const stop = () => {
  if (server.exitCode === null) server.kill();
};
process.on('exit', stop);
const results = { count, jpegBytes: jpeg.length };
const errors = [];
let browser;
async function scan(expected = count) {
  for (let i = 0; i < 3000; i++) {
    assert.equal(server.exitCode, null, 'server exited');
    const r = await fetch(base + '/api/v1/libraries').catch(() => null);
    if (r?.ok) {
      const lib = (await r.json()).find((l) => l.name === 'Trips');
      if (lib?.item_count === expected && lib.scan.state === 'idle') return lib.id;
      if (lib?.scan.state === 'error') throw new Error(JSON.stringify(lib.scan));
    }
    await sleep(20);
  }
  throw new Error('Scan did not finish');
}
try {
  const id = await scan();
  results.startAndScanMs = Math.round(performance.now() - start);
  const path = '/api/v1/libraries/' + id;
  const t = performance.now();
  const again = await fetch(base + path + '/scan', {
    method: 'POST',
    headers: { 'x-flux-request': '1' },
  });
  assert(again.ok, await again.text());
  await scan();
  results.rescanMs = Math.round(performance.now() - t);
  browser = await chromium.launch({ channel: 'chrome', headless: true });
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    hasTouch: true,
    colorScheme: 'dark',
  });
  await context.addInitScript(() => localStorage.setItem('flux.coach.done', 'true'));
  const page = await context.newPage();
  page.setDefaultTimeout(fullSize ? 20000 : 7000);
  const cdp = await context.newCDPSession(page);
  const latency = Number(process.env.PHOTO_RTT_MS || 0);
  if (latency > 0) {
    await cdp.send('Network.enable');
    await cdp.send('Network.emulateNetworkConditions', {
      offline: false,
      latency,
      downloadThroughput: -1,
      uploadThroughput: -1,
    });
    results.latencyMs = latency;
  }
  page.on('pageerror', (e) => errors.push(e.toString()));
  page.on('response', (r) => {
    if (r.status() >= 400) errors.push(r.status() + ' ' + r.url());
  });
  const downloads = [];
  page.on('download', (file) => downloads.push(new URL(file.url()).pathname));
  const paths = [];
  page.on('request', (r) => paths.push(new URL(r.url()).pathname));
  const grid = page.getByRole('region', { name: 'Trips photos' });
  const tiles = grid.locator('[data-photo]');
  const month = page.getByLabel('Jump to month');
  const dialog = page.getByRole('dialog');
  const button = (name) => page.getByRole('button', { name, exact: true });
  const view = async (name) => {
    const tab = page.getByRole('tab', { name, exact: true });
    await tab.click();
    await page.getByRole('tab', { name, exact: true, selected: true }).waitFor();
  };
  const choose = async (row, value) => {
    await page.getByTitle('Spaces and search (/)').click();
    const group = page.locator('header').getByRole('group', { name: row, exact: true });
    await group.getByRole('button', { name: value, exact: true }).click();
    await group.getByRole('button', { name: value, exact: true, pressed: true }).waitFor();
    await page.keyboard.press('Escape');
  };
  const shot = (name) => page.screenshot({ path: join(run, name + '.png') });
  const open = async () => {
    const t = performance.now();
    await page.goto(base + '/library/' + id, { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => document.querySelector('[data-photo] img')?.naturalWidth > 0);
    const first = Math.round(performance.now() - t);
    await page.waitForFunction(() =>
      [...document.querySelectorAll('[data-photo]')].every(
        (el) => el.getBoundingClientRect().top >= window.innerHeight || el.querySelector('img')?.naturalWidth > 0,
      ),
    );
    const visibleMs = Math.round(performance.now() - t);
    await page.waitForFunction(() =>
      [...document.querySelectorAll('[data-photo]')].every((el) => el.querySelector('img')?.naturalWidth > 0),
    );
    const allMountedMs = Math.round(performance.now() - t);
    const resources = await page.evaluate(() => {
      const timings = performance.getEntriesByType('resource');
      const group = (pattern) => timings.filter((r) => pattern.test(new URL(r.name).pathname));
      const end = (pattern) => Math.round(Math.max(0, ...group(pattern).map((r) => r.responseEnd)));
      const thumbs = group(/\/thumb$/);
      return {
        librariesMs: end(/\/libraries$/),
        photoScriptMs: end(/\/Photos-.*\.js$/),
        pageMs: end(/\/photos$/),
        firstThumbStartMs: Math.round(Math.min(...thumbs.map((r) => r.startTime))),
        firstThumbEndMs: Math.round(Math.min(...thumbs.map((r) => r.responseEnd))),
        lastThumbEndMs: end(/\/thumb$/),
        thumbBytes: thumbs.reduce((sum, r) => sum + r.transferSize, 0),
      };
    });
    return { firstThumbMs: first, visibleMs, allMountedMs, ...resources };
  };
  results.cold = await open();
  results.initialTiles = await tiles.count();
  results.initialThumbRequests = paths.filter((p) => p.endsWith('/thumb')).length;
  assert.equal(paths.filter((p) => p === path + '/photos').length, 1);
  assert(!paths.some((p) => /\/(items|preview|original)$/.test(p)));
  assert(!paths.some((p) => /\/assets\/(?:gpu-wall|wall|LensGallery)-/.test(p)), 'loaded a video lens');
  assert(results.initialTiles > 0 && results.initialTiles < 96 && results.initialThumbRequests <= results.initialTiles);
  await shot('desktop');
  assert(await grid.evaluate((el) => el.scrollWidth <= el.clientWidth), 'grid overflows');
  assert.equal(await month.inputValue(), '201902');
  results.warm = await open();
  await button('Browse folders').click();
  const folders = page.getByRole('region', { name: 'Photo folders' });
  await folders.locator('[data-photo]').first().waitFor();
  await shot('folders');
  const filtered = page.waitForResponse(
    (r) => r.url().includes('/photos/folders?') && new URL(r.url()).searchParams.get('q') === 'Trip 10',
  );
  await page.getByLabel('Find a folder').fill('Trip 10');
  const album = folders.getByRole('button', {
    name: 'Camera/Trip 10, 100 photos',
    exact: true,
  });
  await filtered;
  await album.click();
  const inside = page.getByRole('region', { name: 'Camera/Trip 10 photos' });
  await inside.getByRole('button', { name: /^Café 1000\.jpg/ }).click();
  await dialog.waitFor();
  await page.keyboard.press('ArrowRight');
  assert.equal(await dialog.getAttribute('aria-label'), 'Café 1001.jpg');
  // Navigate past a cursor boundary without returning to the grid.
  for (let i = 2; i <= 96; i++) await page.keyboard.press('ArrowRight');
  await page.waitForFunction(() => document.querySelector('dialog')?.getAttribute('aria-label') === 'Café 1096.jpg');
  await page.keyboard.press('ArrowLeft');
  assert.equal(await dialog.getAttribute('aria-label'), 'Café 1095.jpg');
  await button('Close viewer').click();
  await button('Folders').click();
  await album.waitFor();
  assert.equal(await page.getByLabel('Find a folder').inputValue(), 'Trip 10');
  await button('Timeline').click();
  await grid.waitFor();
  await tiles.first().waitFor();
  const firstId = await tiles.first().getAttribute('data-photo');
  await tiles.first().click();
  await dialog.waitFor();
  await page.waitForFunction(() => document.querySelector('dialog img[alt]:not([alt=""])')?.naturalWidth > 0);
  const name = await dialog.getAttribute('aria-label');
  await page.keyboard.press('ArrowRight');
  assert.notEqual(await dialog.getAttribute('aria-label'), name);
  await page.keyboard.press('ArrowLeft');
  assert.equal(await dialog.getAttribute('aria-label'), name);
  await button('Photo details').click();
  await dialog.getByText('Camera time').waitFor();
  await shot('viewer');
  await button('Zoom in').click();
  const magnified = button('Zoom out');
  // A portrait shot fits the width even when zoomed. Verify vertical
  // panning, and that a mouse drag doesn't become an accidental click.
  const y = await magnified.evaluate((el) => el.scrollTop);
  assert(y > 0);
  await page.mouse.move(730, 450);
  await page.mouse.down();
  await page.mouse.move(730, 310, { steps: 4 });
  await page.mouse.up();
  assert((await magnified.evaluate((el) => el.scrollTop)) > y);
  await button('Zoom out').click();
  await page.keyboard.press('Escape');
  await dialog.waitFor({ state: 'hidden' });
  const scrollPage = async (bottom) => {
    const next = page.waitForResponse((r) => new URL(r.url()).pathname === path + '/photos');
    await grid.evaluate((el, bottom) => {
      el.scrollTop = bottom ? el.scrollHeight : 0;
    }, bottom);
    await next;
    await page.waitForFunction(
      () => document.querySelector('[aria-label="Trips photos"]')?.getAttribute('aria-busy') === 'false',
    );
  };
  for (let i = 0; i < 8; i++) await scrollPage(true);
  assert((await tiles.count()) < 96);
  for (let i = 0; i < 4; i++) await scrollPage(false);
  await grid.evaluate((el) => {
    el.scrollTop = 0;
  });
  await tiles.first().waitFor();
  await grid.locator('[data-photo="' + firstId + '"]').waitFor();
  await month.selectOption('201102');
  await page.waitForFunction(() => document.querySelector('select[aria-label="Jump to month"]')?.value === '201102');
  await button('Newer').waitFor();
  const old = await tiles.first().getAttribute('data-photo');
  await button('Newer').click();
  await page.waitForFunction(
    (old) => document.querySelector('[aria-label="Trips photos"] [data-photo]')?.getAttribute('data-photo') !== old,
    old,
  );
  assert.equal(await grid.evaluate((el) => el.scrollTop), 0);
  await page.setViewportSize({ width: 3840, height: 2160 });
  await button('Smaller photos').click();
  await page.waitForFunction(() => document.querySelectorAll('[aria-label="Trips photos"] [data-photo]').length > 96);
  results.dense4kTiles = await tiles.count();
  assert(results.dense4kTiles <= 192);
  await button('Larger photos').click();
  await page.setViewportSize({ width: 390, height: 844 });
  await button('Smaller photos').click();
  await page.waitForFunction(() => document.querySelector('[data-photo] img')?.naturalWidth > 0);
  await page.waitForFunction(() =>
    [...document.querySelectorAll('[data-photo]')].every((el) => el.querySelector('img')?.naturalWidth > 0),
  );
  const gap = await grid.evaluate(
    (el) => el.querySelector('[data-photo]').getBoundingClientRect().left - el.getBoundingClientRect().left,
  );
  assert(gap < 1, 'Newer jump left a leading gap in the grid');
  await shot('mobile');
  assert(await grid.evaluate((el) => el.scrollWidth <= el.clientWidth));
  await tiles.first().tap();
  const before = await dialog.getAttribute('aria-label');
  for (const x of [310, 230, 110, 50]) {
    await cdp.send('Input.dispatchTouchEvent', {
      type: x === 310 ? 'touchStart' : 'touchMove',
      touchPoints: [{ x, y: 400 }],
    });
  }
  await cdp.send('Input.dispatchTouchEvent', {
    type: 'touchEnd',
    touchPoints: [],
  });
  await page.waitForFunction((old) => document.querySelector('dialog')?.getAttribute('aria-label') !== old, before);
  await page.waitForFunction(() => document.querySelector('dialog img[alt]:not([alt=""])')?.naturalWidth > 0);
  await button('Close viewer').tap();
  await dialog.waitFor({ state: 'hidden' });
  assert(!paths.some((p) => p.endsWith('/original')));
  // A cached thumbnail remains usable even if the drive goes offline.
  await page.route('**/photos/*/preview?*', (route) => route.abort());
  await tiles.first().tap();
  await dialog.getByText(/Showing the thumbnail/).waitFor();
  await page.waitForFunction(() => document.querySelector('dialog img')?.naturalWidth > 0);
  await button('Close viewer').tap();
  await dialog.waitFor({ state: 'hidden' });
  await page.unroute('**/photos/*/preview?*');
  // The small generated folders can finish indexing before the first
  // browser navigation. Replay a provisional first page deterministically.
  // Actual pending files (including a spoof) are tested by the Rust router.
  const discovery = '**' + path + '/photos?*';
  await page.route(discovery, async (route) => {
    const response = await route.fetch();
    const data = await response.json();
    for (const p of data.photos) {
      Object.assign(p, {
        metadata_pending: true,
        from_exif: false,
        width: 0,
        height: 0,
      });
    }
    await route.fulfill({ response, json: data });
  });
  await page.reload({ waitUntil: 'domcontentloaded' });
  // Only a deliberate download should request the original, byte for byte.
  await tiles.first().tap();
  await button('Photo details').tap();
  await dialog.getByText(/Checking camera date/).waitFor();
  await page.unroute(discovery);
  assert.equal(downloads.length, 0);
  const download = page.waitForEvent('download');
  await dialog.getByLabel('Download original').click();
  const file = await download;
  assert.equal(file.suggestedFilename(), await dialog.getAttribute('aria-label'));
  const index = Number(file.suggestedFilename().match(/(\d+)\.jpg$/)[1]);
  assert.deepEqual(
    readFileSync(await file.path()),
    readFileSync(join(camera, 'Trip ' + Math.floor(index / 100), file.suggestedFilename())),
  );
  assert.equal(downloads.length, 1);
  assert.match(downloads[0], /^\/api\/v1\/photos\/\d+\/original$/);
  results.pendingDownload = true;
  // Create another library through the actual owner UI, with two roots.
  const roots = ['Phone', 'Tablet'].map((name) => join(run, name));
  for (const root of roots) {
    mkdirSync(root);
    writeFileSync(join(root, 'Snap.jpg'), jpeg);
  }
  await page.setViewportSize({ width: 1280, height: 820 });
  await page.goto(base + '/admin', { waitUntil: 'domcontentloaded' });
  const sheet = page.getByRole('dialog', { name: 'Libraries & scanning' });
  await sheet.getByRole('button', { name: 'Add library' }).click();
  const form = page.getByRole('dialog', { name: 'Add a library' });
  await form.getByLabel('Name', { exact: true }).fill('Snapshots');
  await form.getByLabel('Photos', { exact: true }).check();
  await form.getByText(/download originals/).waitFor();
  await form.getByLabel('Folder 1').fill(roots[0]);
  await form.getByRole('button', { name: 'Add another folder' }).click();
  await form.getByLabel('Folder 2', { exact: true }).fill(roots[1]);
  await form.getByRole('button', { name: 'Add and scan' }).click();
  await sheet.getByRole('link', { name: 'Snapshots', exact: true }).click();
  const added = page.getByRole('region', { name: 'Snapshots photos' });
  await added.locator('[data-photo] img').nth(1).waitFor();
  assert.equal(await added.locator('[data-photo]').count(), 2);
  const beforeSwitch = await added
    .locator('[data-photo]')
    .evaluateAll((buttons) => buttons.map((b) => b.dataset.photo));
  await sheet.waitFor({ state: 'hidden' });
  await shot('new-library');
  if (env.FLUX_FFMPEG) {
    // A silent synthetic clip newer than the two photos. Test the UI
    // through playback without external media, sound or metadata jobs.
    const roll = join(run, 'Camera roll');
    const weekend = join(roll, 'Weekend');
    mkdirSync(weekend, { recursive: true });
    writeFileSync(join(roll, 'Other.jpg'), jpeg);
    writeFileSync(join(weekend, 'View.jpg'), jpeg);
    execFileSync(
      env.FLUX_FFMPEG,
      [
        '-loglevel',
        'error',
        '-nostdin',
        '-f',
        'lavfi',
        '-i',
        'testsrc2=size=320x180:rate=24:duration=8',
        '-c:v',
        'libx264',
        '-pix_fmt',
        'yuv420p',
        '-preset',
        'ultrafast',
        '-movflags',
        '+faststart',
        '-metadata',
        'creation_time=2024-02-01T00:00:00Z',
        join(weekend, 'Clip.mp4'),
      ],
      { windowsHide: true },
    );
    await page.goto(base + '/admin', { waitUntil: 'domcontentloaded' });
    await sheet.getByRole('button', { name: 'Add library' }).click();
    await form.getByLabel('Name', { exact: true }).fill('Camera roll');
    await form.getByLabel('Photos & Videos', { exact: true }).check();
    await form.getByLabel('Folder 1').fill(roll);
    await form.getByRole('button', { name: 'Add and scan' }).click();
    await sheet.getByRole('link', { name: 'Camera roll', exact: true }).click();
    await sheet.waitFor({ state: 'hidden' });
    // The combined library starts in the same physical tree as Videos.
    await page.getByRole('tab', { name: 'Folders', selected: true }).waitFor();
    const weekendLink = page.getByRole('link', { name: /Weekend.*2 items/ });
    await weekendLink.waitFor();
    await page.getByRole('group', { name: 'Media type' }).getByRole('button', { name: 'Videos' }).click();
    await page.getByRole('link', { name: /Weekend.*1 video/ }).waitFor();
    await page.getByRole('group', { name: 'Media type' }).getByRole('button', { name: 'All', exact: true }).click();
    await weekendLink.waitFor();
    await page.setViewportSize({ width: 360, height: 780 });
    await page.waitForTimeout(550);
    await shot('camera-folders-phone');
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await page.setViewportSize({ width: 1280, height: 820 });
    await page.waitForTimeout(300);
    await shot('camera-folders');
    await weekendLink.click();
    const files = page.getByRole('grid', { name: 'Weekend files' });
    await files.locator('[data-video]').waitFor();
    await choose('Media type', 'Photos');
    await files.locator('[data-photo] img').waitFor();
    assert.equal(await files.locator('[data-video]').count(), 0);
    await choose('Sort', 'Colour');
    await files.locator('[data-photo] img').waitFor();
    assert.equal(await page.getByRole('combobox', { name: 'Sort', exact: true }).inputValue(), 'colour');
    await files.locator('[data-photo]').first().click();
    await button('Close viewer').click();
    await choose('Media type', 'All');
    await files.locator('[data-video]').waitFor();
    await page.getByRole('combobox', { name: 'Sort', exact: true }).selectOption('-duration');
    await files.locator('[data-video]').waitFor();
    assert(await files.locator('[data-photo]').first().getAttribute('data-video'));
    // Step from a photo to a clip with the keyboard, play, and come
    // back to the selected folder, media filter and sort.
    await files.locator('[data-photo]:not([data-video])').first().click();
    await button('Close viewer').waitFor();
    await page.keyboard.press('ArrowLeft');
    await button('Play video').click();
    await page.waitForFunction(() => {
      const v = document.querySelector('video');
      return v?.videoWidth === 320 && v.currentTime > 0.4 && !v.paused;
    });
    await page.goBack();
    await files.locator('[data-video]').waitFor();
    await page.locator('video').waitFor({ state: 'detached' });
    assert.equal(await page.getByRole('combobox', { name: 'Sort', exact: true }).inputValue(), '-duration');
    results.folderPlayback = true;
    await view('Wall');
    const wall = page.getByRole('grid', { name: 'Library', exact: true });
    await wall.locator('[data-photo]').nth(2).waitFor();
    assert.equal(await wall.locator('[data-video]').count(), 1);
    await choose('Media type', 'Videos');
    await wall.locator('[data-video]').waitFor();
    assert.equal(await wall.locator('[data-photo]').count(), 1);
    await choose('Show', 'HDR');
    await page.getByText('Nothing matches these filters.').waitFor();
    await choose('Show', 'All');
    await wall.locator('[data-video]').waitFor();
    await choose('Media type', 'Photos');
    await wall.locator('[data-photo]').nth(1).waitFor();
    await choose('Sort', 'Colour');
    await wall.locator('[data-photo]').nth(1).waitFor();
    await page.getByTitle('Spaces and search (/)').click();
    await page.getByLabel('Filter this library').fill('view 2019');
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => {
      const tiles = document.querySelectorAll('#main [role="grid"] [data-photo]');
      return tiles.length === 1 && tiles[0].getAttribute('aria-label')?.includes('View.jpg');
    });
    await page.getByRole('button', { name: 'Clear search' }).click();
    await wall.locator('[data-photo]').nth(1).waitFor();
    await page.getByTitle('Spaces and search (/)').click();
    await page.locator('header').getByRole('group', { name: 'Media type' }).waitFor();
    await page.waitForTimeout(550);
    await shot('camera-controls');
    await page.keyboard.press('Escape');
    await wall.locator('[data-photo]').first().click();
    await button('Close viewer').waitFor();
    await page.keyboard.press('Escape');
    await dialog.waitFor({ state: 'hidden' });
    await view('Gallery');
    await page.locator('#main [aria-label="Gallery"]').first().waitFor();
    await page.waitForTimeout(900);
    await shot('camera-gallery');
    await page.keyboard.press('Enter');
    await button('Close viewer').click();
    await view('Folders');
    await files.locator('[data-photo]').first().waitFor();
    assert.equal(await files.locator('[data-video]').count(), 0);
    assert.equal(await page.getByRole('combobox', { name: 'Sort', exact: true }).inputValue(), 'colour');
    await choose('Media type', 'All');
    await choose('Sort', 'Title');
    await view('Timeline');
    results.cameraViews = true;
    const timeline = page.getByRole('region', {
      name: 'Camera roll timeline',
      exact: true,
    });
    const media = page.getByRole('group', { name: 'Media type' });
    const pick = (name) => media.getByRole('button', { name, exact: true }).click();
    const clip = timeline.locator('[data-video]');
    const cells = timeline.locator('[data-photo]');
    await cells.nth(2).waitFor();
    assert.equal(await cells.count(), 3);
    const item = await cells.first().getAttribute('data-video');
    assert(item);
    assert.equal(await month.inputValue(), '202402');
    await sheet.waitFor({ state: 'hidden' });
    if (checkFrames) {
      await clip.locator('img').waitFor({ timeout: 60000 });
      await page.waitForFunction(() => document.querySelector('[data-video] img')?.naturalWidth > 0);
      results.hasVideoFrame = true;
    }
    const libraryCount = (n) =>
      page
        .getByTitle('Spaces and search (/)')
        .filter({ hasText: 'Camera roll' })
        .getByText(String(n), { exact: true })
        .waitFor();
    await libraryCount(3);
    await shot('combined');
    await pick('Photos');
    await cells.nth(1).waitFor();
    assert.equal(await clip.count(), 0);
    assert.equal(await month.inputValue(), '201902');
    await libraryCount(2);
    const filterStart = performance.now();
    await pick('Videos');
    await clip.waitFor();
    assert.equal(await cells.count(), 1);
    assert.equal(await month.locator('option').count(), 2);
    await libraryCount(1);
    results.videoFilterMs = Math.round(performance.now() - filterStart);
    await button('Search folders').click();
    const group = folders.getByRole('button', { name: /Weekend, 1 video/ });
    await group.waitFor();
    assert.equal(await folders.locator('[data-photo]').count(), 1);
    const filteredFolders = page.waitForResponse((r) => {
      const url = new URL(r.url());
      return (
        url.pathname.endsWith('/photos/folders') &&
        url.searchParams.get('q') === 'end' &&
        url.searchParams.get('media') === 'videos'
      );
    });
    await page.getByLabel('Find a folder').fill('end');
    assert((await filteredFolders).ok());
    await group.click();
    const insideRoll = page.getByRole('region', {
      name: 'Camera roll/Weekend timeline',
    });
    await insideRoll.locator('[data-video]').waitFor();
    await pick('Photos');
    await insideRoll.locator('[data-photo] img').waitFor();
    assert.equal(await insideRoll.locator('[data-video]').count(), 0);
    await pick('All');
    await insideRoll.locator('[data-photo]').nth(1).waitFor();
    await insideRoll.getByRole('button', { name: /^View/ }).click();
    await page.keyboard.press('ArrowLeft');
    await button('Play video').waitFor();
    assert.equal(await dialog.getByLabel('Download original').count(), 0);
    const playing = async () => {
      await page.waitForURL('**/play/' + item + '?*');
      await page.waitForFunction(() => {
        const video = document.querySelector('video');
        return video?.videoWidth === 320 && video.currentTime > 0.8 && !video.paused;
      });
    };
    await button('Play video').click();
    await playing();
    await page.goBack();
    await insideRoll.locator('[data-video]').waitFor();
    assert.equal(await insideRoll.locator('[data-photo]').count(), 2, 'return to the active folder');
    await page.setViewportSize({ width: 390, height: 844 });
    await button('Folders').click();
    assert.equal(await page.getByLabel('Find a folder').inputValue(), 'end');
    await button('Timeline').click();
    await clip.waitFor();
    // The app fades the exiting player over the gallery. Check it is
    // released before we capture the phone view and start another clip.
    await page.locator('video').waitFor({ state: 'detached' });
    const selected = (name) => media.getByRole('button', { name, exact: true, pressed: true }).waitFor();
    const checkBar = async () => {
      await page.waitForFunction(() => {
        const where = document.querySelector('button[title="Spaces and search (/)"]');
        const bar = where?.closest('[data-mode="rest"]')?.getBoundingClientRect();
        const search = document.querySelector('button[aria-label="Search"]')?.getBoundingClientRect();
        return bar && search && where.getBoundingClientRect().left >= bar.left && search.right <= bar.right;
      });
    };
    await selected('All');
    await libraryCount(3);
    await checkBar();
    await shot('combined-mobile');
    assert(await timeline.evaluate((el) => el.scrollWidth <= el.clientWidth));
    await pick('Photos');
    await cells.nth(1).waitFor();
    await selected('Photos');
    await libraryCount(2);
    assert.equal(await clip.count(), 0);
    await shot('photos-mobile');
    await pick('Videos');
    await clip.waitFor();
    await selected('Videos');
    await libraryCount(1);
    assert.equal(await cells.count(), 1);
    await checkBar();
    await shot('videos-mobile');
    await page.setViewportSize({ width: 320, height: 640 });
    await checkBar();
    assert(await timeline.evaluate((el) => el.scrollWidth <= el.clientWidth));
    await page.setViewportSize({ width: 390, height: 844 });
    await clip.tap();
    await playing();
    await page.goBack();
    await clip.waitFor();
    assert.equal(await cells.count(), 1, 'return to the filtered view after video playback');
    assert.equal(new URL(page.url()).searchParams.get('media'), 'videos');
    await page.reload({ waitUntil: 'domcontentloaded' });
    await clip.waitFor();
    assert.equal(await cells.count(), 1, 'shared URL opens on the same filter');
    await pick('All');
    await cells.nth(2).waitFor();
    assert.equal(new URL(page.url()).searchParams.has('media'), false);
    assert.equal(downloads.length, 1);
    results.combinedPlayback = true;

    // Enable home videos in the existing, two-root photo library. Make
    // sure Cancel is inert and the earlier photo IDs survive the switch.
    writeFileSync(join(roots[1], 'Movie.mp4'), readFileSync(join(weekend, 'Clip.mp4')));
    await page.goto(base + '/admin', { waitUntil: 'domcontentloaded' });
    const snapshotCard = sheet.getByRole('article').filter({ hasText: 'Snapshots' });
    const include = snapshotCard.getByRole('button', {
      name: 'Include home videos',
    });
    await include.click();
    const confirm = page.getByRole('dialog', {
      name: 'Switch Snapshots to Photos & Videos?',
    });
    await confirm.getByText(/embedded location data/).waitFor();
    await shot('switch-mobile');
    await confirm.getByRole('button', { name: 'Cancel' }).click();
    assert(!paths.some((p) => p.endsWith('/photos-videos')));
    await include.click();
    const changed = page.waitForResponse((r) => r.url().endsWith('/photos-videos'));
    await confirm.getByRole('button', { name: 'Switch and scan' }).click();
    assert((await changed).ok(), 'enable a shared timeline');
    await confirm.waitFor({ state: 'hidden' });
    await sheet.getByRole('link', { name: 'Snapshots', exact: true }).click();
    await sheet.waitFor({ state: 'hidden' });
    await page.getByRole('link', { name: /Tablet.*2 items/ }).waitFor();
    await view('Timeline');
    const afterSwitch = page.getByRole('region', {
      name: 'Snapshots timeline',
    });
    await afterSwitch.locator('[data-video]').waitFor();
    await pick('Photos');
    await afterSwitch.locator('[data-photo] img').nth(1).waitFor();
    assert.deepEqual(
      await afterSwitch.locator('[data-photo]').evaluateAll((buttons) => buttons.map((b) => b.dataset.photo)),
      beforeSwitch,
    );
    results.existingLibrary = true;

    // Start with the original video folder browser. Opt in to photos
    // from the other direction and check the existing playback ID.
    const classic = join(run, 'Home recordings');
    mkdirSync(classic);
    writeFileSync(join(classic, 'Day.mp4'), readFileSync(join(weekend, 'Clip.mp4')));
    writeFileSync(join(classic, 'Day.jpg'), jpeg);
    await page.goto(base + '/admin', { waitUntil: 'domcontentloaded' });
    await sheet.getByRole('button', { name: 'Add library' }).click();
    await form.getByLabel('Name', { exact: true }).fill('Recordings');
    await form.getByLabel('Home videos & clips', { exact: true }).check();
    await form.getByLabel('Folder 1').fill(classic);
    await form.getByRole('button', { name: 'Add and scan' }).click();
    await sheet.getByRole('link', { name: 'Recordings', exact: true }).click();
    await page.getByRole('heading', { name: 'Recordings', exact: true }).waitFor();
    await page.getByText(/^1 video · /).waitFor();
    assert.equal(await media.count(), 0);
    const recordings = (await (await fetch(base + '/api/v1/libraries')).json()).find((l) => l.name === 'Recordings');
    assert.equal(recordings.kind, 'videos');
    const earlier = await (await fetch(base + '/api/v1/libraries/' + recordings.id + '/items')).json();
    assert.equal(earlier.items.length, 1);
    await page.goto(base + '/admin', { waitUntil: 'domcontentloaded' });
    await sheet
      .getByRole('article')
      .filter({ hasText: 'Recordings' })
      .getByRole('button', { name: 'Include photos' })
      .click();
    const optIn = page.getByRole('dialog', {
      name: 'Switch Recordings to Photos & Videos?',
    });
    await optIn.getByRole('button', { name: 'Switch and scan' }).click();
    await optIn.waitFor({ state: 'hidden' });
    await sheet.getByRole('link', { name: 'Recordings', exact: true }).click();
    await sheet.waitFor({ state: 'hidden' });
    await page.getByRole('grid', { name: 'Recordings files' }).locator('[data-photo]').nth(1).waitFor();
    await view('Timeline');
    const upgraded = page.getByRole('region', { name: 'Recordings timeline' });
    await upgraded.locator('[data-photo]').nth(1).waitFor();
    assert.equal(await upgraded.locator('[data-video]').getAttribute('data-video'), String(earlier.items[0].id));
    await pick('Photos');
    await upgraded.locator('[data-photo] img').waitFor();
    assert.equal(await upgraded.locator('[data-video]').count(), 0);
    results.existingVideos = true;

    // The setup flow samples names. A phone folder should suggest a
    // shared timeline and still let an owner choose only one type.
    const phone = join(run, 'Phone camera');
    mkdirSync(phone);
    writeFileSync(join(phone, 'IMG_1233.jpg'), jpeg);
    if (env.FLUX_FFPROBE) {
      // Exercise a legacy home movie that needs FFprobe and transcoding
      // in addition to the direct-play phone clip above.
      execFileSync(
        env.FLUX_FFMPEG,
        [
          '-loglevel',
          'error',
          '-nostdin',
          '-f',
          'lavfi',
          '-i',
          'testsrc2=size=320x240:rate=25:duration=10',
          '-an',
          '-c:v',
          'mpeg1video',
          '-g',
          '12',
          '-q:v',
          '4',
          '-f',
          'mpeg',
          join(phone, 'IMG_1234.MPG'),
        ],
        { windowsHide: true },
      );
    } else {
      writeFileSync(join(phone, 'IMG_1234.mp4'), readFileSync(join(weekend, 'Clip.mp4')));
    }
    await page.goto(base + '/setup', { waitUntil: 'domcontentloaded' });
    const setup = page.getByRole('region', { name: 'Your media' });
    await setup.getByLabel(/type a folder/).fill(phone);
    await setup.getByRole('button', { name: 'Open', exact: true }).click();
    const choice = setup.getByRole('radio', {
      name: 'Photos & Videos',
      exact: true,
    });
    await choice.waitFor({ state: 'attached' });
    assert(await choice.isChecked(), 'detected a mixed camera folder');
    await setup.getByText(/1 video · 1 photo.*[Tt]imeline/).waitFor();
    await setup.getByText(/embedded location data/).waitFor();
    const created = page.waitForResponse(
      (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/libraries'),
    );
    await setup.getByRole('button', { name: 'Add Phone camera', exact: true }).click();
    const library = await (await created).json();
    assert.equal(library.kind, 'photos_videos');
    await page.goto(base + '/library/' + library.id, {
      waitUntil: 'domcontentloaded',
    });
    await view('Timeline');
    const cameraTimeline = page.getByRole('region', {
      name: 'Phone camera timeline',
    });
    await cameraTimeline.locator('[data-photo]').nth(1).waitFor();
    assert.equal(await cameraTimeline.locator('[data-video]').count(), 1);
    results.setup = true;
    if (env.FLUX_FFPROBE) {
      await pick('Videos');
      const movie = cameraTimeline.locator('[data-video]');
      await movie.waitFor();
      assert.equal(await cameraTimeline.locator('[data-photo]').count(), 1);
      const id = await movie.getAttribute('data-video');
      await movie.click();
      await page.waitForURL('**/play/' + id + '?*');
      await page.waitForFunction(
        () => {
          const v = document.querySelector('video');
          return v?.videoWidth > 0 && v.currentTime > 0.8 && !v.paused;
        },
        null,
        { timeout: 30000 },
      );
      await page.goBack();
      await movie.waitFor();
      await page.locator('video').waitFor({ state: 'detached' });
      results.mpgPlayback = true;
    }

    // A sparse filter must find two clips older than every picture in
    // the full-size library with just one timeline page, even on mobile.
    for (const [i, trip] of [0, Math.floor((count - 1) / 100)].entries()) {
      execFileSync(
        env.FLUX_FFMPEG,
        [
          '-loglevel',
          'error',
          '-nostdin',
          '-i',
          join(weekend, 'Clip.mp4'),
          '-c',
          'copy',
          '-metadata',
          'creation_time=2001-06-0' + (i + 1) + 'T12:00:00Z',
          join(camera, 'Trip ' + trip, 'Summer ' + i + '.mp4'),
        ],
        { windowsHide: true },
      );
    }
    const enable = await fetch(base + path + '/photos-videos', {
      method: 'POST',
      headers: { 'x-flux-request': '1', 'content-type': 'application/json' },
      body: JSON.stringify({ from: 'photos' }),
    });
    assert(enable.ok, await enable.text());
    assert.equal(await scan(count + 2), id);
    await page.goto(base + '/library/' + id, { waitUntil: 'domcontentloaded' });
    await page.getByRole('tab', { name: 'Folders', selected: true }).waitFor();
    await page.getByRole('list', { name: 'Folders' }).getByRole('link').first().waitFor();
    await choose('Media type', 'Videos');
    await page.getByRole('link', { name: /Trip 0.*1 video/ }).waitFor();
    assert.equal(await page.getByRole('list', { name: 'Folders' }).getByRole('link').count(), 2);
    await view('Wall');
    await wall.locator('[data-video]').nth(1).waitFor();
    await choose('Media type', 'All');
    await wall.locator('[data-photo]').nth(2).waitFor();
    await page.setViewportSize({ width: 1440, height: 900 });
    const beforeJump = paths.filter((p) => p === path + '/media').length;
    const jump = page.waitForResponse((r) => {
      const url = new URL(r.url());
      return url.pathname === path + '/media' && Number(url.searchParams.get('offset')) > count / 2;
    });
    await wall.evaluate((el) => { el.parentElement.scrollTop = el.parentElement.scrollHeight; });
    assert((await jump).ok());
    await wall.locator('[data-video]').nth(1).waitFor();
    assert(await wall.locator('[data-photo]').count() < 192);
    assert(paths.filter((p) => p === path + '/media').length - beforeJump <= 3);
    await page.waitForTimeout(1100);
    await wall.locator('[data-photo] img').first().waitFor();
    await shot('camera-wall');
    await view('Gallery');
    await page.locator('#main [aria-label="Gallery"]').first().waitFor();
    await page.waitForTimeout(850);
    await view('Wall');
    await wall.locator('[data-photo]').first().waitFor();
    await page.waitForTimeout(650);
    assert(await wall.evaluate((el) => el.parentElement.scrollTop > el.parentElement.scrollHeight * 0.8));
    await wall.evaluate((el) => { el.parentElement.scrollTop = 0; });
    await wall.locator('[data-photo]').first().waitFor();
    await choose('Sort', 'Newest');
    await wall.locator('[data-photo]').first().waitFor();
    await page.setViewportSize({ width: 390, height: 844 });
    await view('Timeline');
    results.cameraJump = true;
    const large = page.getByRole('region', { name: 'Trips timeline' });
    await large.locator('[data-photo]').first().waitFor();
    assert.equal(await large.locator('[data-video]').count(), 0);
    const beforeFilter = paths.length;
    const started = performance.now();
    await pick('Videos');
    await large.locator('[data-video]').nth(1).waitFor();
    await page
      .getByTitle('Spaces and search (/)')
      .filter({ hasText: 'Trips' })
      .getByText('2', { exact: true })
      .waitFor();
    results.sparseFilterMs = Math.round(performance.now() - started);
    assert.equal(await month.inputValue(), '200106');
    assert.equal(await large.locator('[data-photo]').count(), 2);
    const requests = paths.slice(beforeFilter);
    assert.equal(requests.filter((p) => p === path + '/photos').length, 1);
    assert.equal(requests.filter((p) => p === path + '/photos/months').length, 1);
    await button('Search folders').click();
    await folders.locator('[data-video]').nth(1).waitFor();
    assert.equal(await folders.locator('[data-photo]').count(), 2);
  }
  assert.deepEqual(errors, []);
  writeFileSync(output, JSON.stringify(results, null, 2) + '\n');
  console.log(results, 'Screenshots in', run);
} catch (e) {
  const failed = browser?.contexts()[0]?.pages()[0];
  if (failed) await failed.screenshot({ path: join(run, 'failure.png') }).catch(() => {});
  console.error('Run directory', run, errors, results, e.message);
  throw e;
} finally {
  stop();
  await browser?.close();
}
