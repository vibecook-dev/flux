/**
 * MSW handlers implementing flux's HTTP API (crates/flux-core/src/api.rs)
 * against the in-memory mock catalog, plus the web-only route this client
 * proposes (/invites). Shared by the browser worker (browser.ts) and the
 * Node test server (vitest).
 */
import { delay, http, HttpResponse, sse } from 'msw';
import type {
  AudioRef,
  CreateInvite,
  CreateLibrary,
  FluxEvent,
  FolderPage,
  FolderSort,
  Id,
  Invite,
  ItemFilter,
  ItemSummary,
  Library,
  LibrarySort,
  MarkWatched,
  MediaEntry,
  MediaPage,
  MetadataSource,
  Page,
  Photo,
  PhotoMonth,
  PhotoPage,
  PlanPreview,
  PlaybackPlan,
  PlayRequest,
  PlayResponse,
  ProbeResult,
  ProgressReport,
  ServerInfo,
  SessionDiagnostics,
  TailnetConnect,
  TailnetInfo,
  UpdateInfo,
  UpdateSettings,
  BrowseResult,
  ClaimedOwner,
  ClaimOwner,
  DeviceInfo,
  MediaTools,
  LibraryKind,
  OwnerLink,
} from '../api/types';
import { FOLDER_SORTS, hasTimeline, ITEM_FILTERS, LIBRARY_SORTS } from '../api/types';
import { channelLayout, codecShort, planLabel } from '../api/explain';
import { asTile } from '../api/media-list';
import { colourKey, foldWords, matchesShow, matchesText, parseShow, parseSort } from '../lens/sections';
import { addOtherAudioTracks, predictPlan } from '../plan/predict';
import { agentHandlers } from './agent';
import { hash32, wideSvg } from './art';
import { artResponse } from './art-serve';
import type { MockDb } from './db';
import { mockFolderPage } from './folders';
import { mediaFor, type MockMedia } from './media';

export interface MockOptions {
  /** Where playable media comes from (local dev middleware or public streams). */
  media: MockMedia;
  /** Simulated server latency in ms for JSON routes (0 in tests). */
  latencyMs?: number;
  /** Initial tailnet state; `running` skips onboarding. */
  tailnet?: 'off' | 'running';
  /** How the browser reached the server (ServerInfo.path). */
  path?: string;
  /** What the server matches titles against (ServerInfo.metadata); default `tmdb`. */
  metadata?: MetadataSource;
  /** The web client build the "server" serves (ServerInfo.web_build); default none. */
  webBuild?: string | null;
  /** flux's own updates: a newer release out (this install updates itself, or is the Docker image), or none. */
  update?: 'available' | 'docker' | 'none';
  /** A fresh server: no libraries until the setup screen adds one. */
  empty?: boolean;
  /** ffmpeg isn't installed on the "server". */
  noFfmpeg?: boolean;
  /** Prefix for handler paths; tests in Node use an absolute origin. */
  origin?: string;
}

interface Session {
  id: string;
  itemId: Id;
  assetId: Id;
  response: PlayResponse;
  started: number;
  last: ProgressReport | null;
}

type SseClient = { send: (msg: { data: string }) => void };

export function createHandlers(db: MockDb, opts: MockOptions) {
  const latency = opts.latencyMs ?? 0;
  const u = (path: string) => `${opts.origin ?? ''}${path}`;
  const wait = () => (latency > 0 ? delay(latency) : Promise.resolve());
  const sessions = new Map<string, Session>();
  const sseClients = new Set<SseClient>();
  const invites: Invite[] = [];
  const scanTimers = new Map<Id, ReturnType<typeof setInterval>>();

  const DNS_NAME = 'flux.tail4e2b1.ts.net';
  const running = opts.tailnet === 'running';
  const tailnet: TailnetInfo = {
    mode: running ? 'embedded' : 'off',
    state: running ? 'running' : 'off',
    auth_url: null,
    approve_url: null,
    tailnet_name: running ? 'tail4e2b1.ts.net' : null,
    dns_name: running ? DNS_NAME : null,
    url: running ? `http://${DNS_NAME}:8096` : null,
    owner_login: running ? 'james@example.com' : null,
    key_expiry: running ? db.now + 179 * 86_400_000 : null,
    system_tailscale: true,
    last_error: null,
    https: false,
    https_error: null,
  };

  const broadcast = (evt: FluxEvent) => {
    const data = JSON.stringify(evt);
    for (const c of sseClients) {
      try {
        c.send({ data });
      } catch {
        sseClients.delete(c); // the EventSource went away
      }
    }
  };

  const serverInfo = (): ServerInfo => ({
    name: 'flux on studio-mac',
    version: '0.1.0-prototype (mock)',
    you:
      tailnet.state === 'running'
        ? { login_name: 'james@example.com', display_name: 'James', profile_pic_url: null, node_name: 'macbook', role: 'owner', tags: [] }
        : null,
    path: opts.path ?? 'localhost',
    // ServerInfo.tailnet_name is the server's MagicDNS name.
    tailnet_name: tailnet.dns_name,
    metadata: { source: opts.metadata ?? 'tmdb' },
    https_url: tailnet.state === 'running' && tailnet.url?.startsWith('https://') ? tailnet.url : null,
    web_build: opts.webBuild ?? null,
  });

  const tailnetChanged = () => broadcast({ type: 'tailnet', info: { ...tailnet } });

  // flux's own updates (the Libraries screen's panel, the owner's note).
  const docker = opts.update === 'docker';
  const update: UpdateInfo = {
    current: serverInfo().version,
    check: true,
    check_fixed: false,
    checked_at: db.now - 3 * 3_600_000,
    available:
      opts.update === 'available' || docker
        ? {
            version: '0.1.0-alpha.5',
            published_at: db.now - 2 * 86_400_000,
            url: 'https://github.com/vibecook-dev/flux/releases',
            highlights: [
              'web: flux installs as an app and knows when it was updated',
              'server: flux updates itself, from the Libraries screen or flux-server update',
              'web: seamless poster flights, and a lens bar that comes back',
            ],
          }
        : null,
    install: docker
      ? {
          kind: 'docker',
          can_apply: false,
          why_not: 'The container updates from the new image, ghcr.io/vibecook-dev/flux:0.1.0-alpha.5. With Compose, pull it and recreate the container.',
          command: 'docker compose pull && docker compose up -d',
        }
      : { kind: 'archive', can_apply: true, why_not: null, command: 'flux-server update' },
    phase: 'idle',
    progress: null,
    error: null,
    previous: null,
  };
  const updateChanged = () => broadcast({ type: 'update', info: structuredClone(update) });

  // A fresh server (?mock_empty=1): the seeded libraries stay out of sight.
  const hidden = new Set(opts.empty ? db.libraries.map((l) => l.id) : []);
  const visibleLibraries = () => db.libraries.filter((l) => !hidden.has(l.id));

  // The setup screen's folder browser, over a made-up disk.
  const FOLDERS: Record<string, [string, number | null][]> = {
    '/': [['Users', 0], ['Volumes', 1000]],
    '/Users': [['james', 12]],
    '/Users/james': [['Desktop', 0], ['Downloads', 9], ['Movies', 3]],
    '/Volumes': [['Media', 1000], ['Backup', null]],
    '/Volumes/Media': [['Films', 412], ['TV', 1000], ['Home Videos', 238], ['Pictures', 0], ['Camera', 240]],
    '/Volumes/Media/Films': [['Heat (1995)', 1], ['Alien (1979)', 1], ['Arrival (2016)', 1]],
    '/Volumes/Media/TV': [['Severance', 19], ['The Bear', 28], ['Slow Horses', 30]],
  };
  const KINDS: Record<string, { films: number; episodes: number; kind: LibraryKind | null }> = {
    '/Volumes/Media': { films: 380, episodes: 220, kind: 'mixed' },
    '/Volumes/Media/Films': { films: 412, episodes: 0, kind: 'movies' },
    '/Volumes/Media/TV': { films: 0, episodes: 600, kind: 'shows' },
    '/Volumes/Media/Camera': { films: 0, episodes: 0, kind: 'photos_videos' },
    '/Volumes/Media/Pictures': { films: 0, episodes: 0, kind: 'photos' },
    '/Volumes/Media/Home Videos': { films: 4, episodes: 0, kind: 'videos' },
  };
  const browse = (path: string | null): BrowseResult => {
    if (!path) {
      return {
        path: null,
        parent: null,
        folders: [
          { name: 'Home', path: '/Users/james', videos: null },
          { name: 'Media', path: '/Volumes/Media', videos: null },
          { name: 'This computer', path: '/', videos: null },
        ],
        here: null,
      };
    }
    const clean = path.length > 1 ? path.replace(/\/+$/, '') : path;
    const kids = FOLDERS[clean] ?? [];
    const k = KINDS[clean] ?? { films: 0, episodes: 0, kind: null };
    const photos = k.kind === 'photos_videos' ? 2160 : k.kind === 'photos' ? 2400 : 0;
    const videos = k.kind === 'photos_videos' ? 240 : kids.reduce((n, [, v]) => n + (v ?? 0), 0);
    const taken = db.libraries.find((l) => !hidden.has(l.id) && l.roots.some((r) => r.path === clean || clean.startsWith(`${r.path}/`) || r.path.startsWith(`${clean}/`)));
    return {
      path: clean,
      parent: clean === '/' ? null : clean.slice(0, clean.lastIndexOf('/')) || '/',
      folders: kids.map(([name, v]) => ({ name, path: `${clean === '/' ? '' : clean}/${name}`, videos: v, photos: name === 'Pictures' || name === 'Camera' ? 1000 : 0 })),
      here: { videos: Math.min(videos, 600), photos: Math.min(photos, 600), more: videos + photos > 600, films: k.films, episodes: k.episodes, kind: videos || photos ? (k.kind ?? 'movies') : null, taken_by: taken?.name ?? null },
    };
  };
  // Each block of 120 pictures is a folder and a month. One clip per ten
  // entries in a combined library. Map filtered positions in constant space.
  const photoSelection = (lib: Library, query: URLSearchParams) => {
    const mixed = lib.kind === 'photos_videos';
    const media = query.get('media');
    const videos = mixed ? Math.ceil(lib.item_count / 10) : 0;
    const total = media === 'videos' ? videos : media === 'photos' ? lib.item_count - videos : lib.item_count;
    const stride = mixed && media === 'videos' ? 12 : mixed && media === 'photos' ? 108 : 120;
    const months: PhotoMonth[] = Array.from({ length: Math.ceil(total / stride) }, (_, i) => ({
      month: (2025 - Math.floor(i / 12)) * 100 + 12 - i % 12,
      count: Math.min(stride, total - i * stride),
    }));
    const at = (i: number) => mockPhoto(lib, stride === 120 ? i : stride === 12 ? i * 10 : Math.floor(i / 9) * 10 + i % 9 + 1);
    return { total, stride, months, at };
  };

  const mockPhoto = (lib: Library, n: number): Photo => {
    const id = lib.id * 10000 + n + 1;
    const month = (2025 - Math.floor(n / 1440)) * 100 + 12 - Math.floor(n / 120) % 12;
    const clip = lib.kind === 'photos_videos' && n % 10 === 0 ? db.libraryIds(lib.id, 'title')[n / 10] : undefined;
    if (clip) return {
      id, name: 'VID_' + id + '.mp4',
      taken: month * 1e8 + (28 - Math.floor(n % 120 / 5)) * 1e6, from_exif: false, metadata_pending: false,
      width: 1280, height: 720, bytes: 5245120, format: 'mp4', available: true, version: 'demo',
      video: { item_id: clip, duration_ms: db.summary(clip)?.duration_ms ?? null, art_url: null, from_container: true },
    };
    return {
      id, name: 'IMG_' + String(id).padStart(6, '0') + '.jpg',
      taken: month * 1e8 + (28 - Math.floor(n % 120 / 5)) * 1e6,
      from_exif: true, metadata_pending: false, width: 1280, height: 720,
      bytes: 245120, format: 'jpeg', available: true, version: 'demo',
    };
  };

  const tools: MediaTools = {
    platform: 'macos aarch64',
    ffmpeg: opts.noFfmpeg
      ? { path: 'ffmpeg', version: null, error: 'not found on PATH or in /opt/homebrew/bin' }
      : { path: '/opt/homebrew/bin/ffmpeg', version: 'ffmpeg version 9.0.2', error: null },
    ffprobe: opts.noFfmpeg ? { path: 'ffprobe', version: null, error: 'not found' } : { path: '/opt/homebrew/bin/ffprobe', version: 'ffprobe version 9.0.2', error: null },
    video: [{ codec: 'h264', encoder: opts.noFfmpeg ? null : 'video_toolbox', hardware: !opts.noFfmpeg, tonemap: opts.noFfmpeg ? null : 'gpu' }],
    aac_encoder: !opts.noFfmpeg,
    missing: opts.noFfmpeg
      ? [
          'ffprobe: not found: AVI and some MPEG-TS files cannot be indexed, and the scan’s fallback probe is off (install ffmpeg, or pass --ffprobe)',
          'ffmpeg: not found on PATH or in /opt/homebrew/bin: no audio or video transcodes and no frame posters (install ffmpeg, or pass --ffmpeg)',
        ]
      : [],
    ok: !opts.noFfmpeg,
  };
  // Owner links and owner devices.
  const links = new Set<string>();
  const devices: DeviceInfo[] = [];
  /** The steps of an update, as the real server reports them; then "restarted" as the new version. */
  const runUpdate = async () => {
    const total = 25_185_736;
    update.phase = 'downloading';
    for (let done = 0; done < total; done = Math.min(total, done + 1_400_000)) {
      update.progress = { done, total };
      updateChanged();
      await delay(140);
    }
    update.progress = { done: total, total };
    updateChanged();
    for (const phase of ['verifying', 'installing', 'restarting'] as const) {
      update.phase = phase;
      update.progress = null;
      updateChanged();
      await delay(phase === 'restarting' ? 1500 : 700);
    }
    update.previous = update.current;
    update.current = update.available?.version ?? update.current;
    update.available = null;
    update.phase = 'idle';
    updateChanged();
  };

  /**
   * `PlayResponse.audio` as flux-hls names its renditions: `{track}` copied,
   * `{track}-aac2` / `{track}-eac36` transcoded; the label is the playlist NAME.
   */
  const audioRefs = (plan: PlaybackPlan, probe: ProbeResult): AudioRef[] => {
    if (plan.delivery === 'progressive_file') return [];
    return plan.audio.flatMap((a, i) => {
      const t = probe.tracks.find((x) => x.index === a.track);
      if (!t) return [];
      const lang = t.title ?? (t.language === 'eng' ? 'English' : t.language ?? 'Unknown');
      const copy = a.op.op === 'copy';
      const codec = a.op.op === 'copy' ? t.codec : a.op.codec;
      const channels = a.op.op === 'copy' ? (t.channels ?? 2) : a.op.channels;
      const rendition = copy ? String(a.track) : `${a.track}-${codec === 'eac3' ? 'eac3' : 'aac'}${channels}`;
      return [{ rendition, track: a.track, label: `${lang} (${codecShort(codec)} ${channelLayout(channels)})`, language: t.language, codec, channels, default: i === 0 }];
    });
  };

  /**
   * Scan simulation. A rescan of an unchanged library walks every file but opens
   * none (flux's zero-change rescan, ARCHITECTURE.md §flux-scan); a new library
   * probes everything and items become browsable as they are found.
   */
  const startScan = (lib: Library) => {
    if (lib.scan.state === 'scanning') return lib.scan;
    const fresh = lib.item_count === 0;
    const total = fresh ? (hasTimeline(lib.kind) ? 2400 : 180) : Math.max(lib.scan.files_seen, lib.item_count);
    const unavailableRoots = lib.roots.filter((r) => db.rootAvailable.get(r.path) === false).map((r) => r.path);
    const reachable = unavailableRoots.length ? Math.round(total * 0.66) : total;
    const changed = fresh ? reachable : Math.max(3, Math.round(reachable * 0.002));
    lib.scan = { state: 'scanning', files_seen: 0, files_total: null, files_probed: 0, items_added: 0, items_updated: 0, items_removed: 0, started_at: Date.now(), finished_at: null, last_error: null, dirs_unavailable: 0 };
    broadcast({ type: 'scan_progress', library_id: lib.id, status: { ...lib.scan } });
    const walkPerTick = Math.max(40, Math.round(reachable / 18));
    const probePerTick = fresh ? 9 : 2;
    const timer = setInterval(() => {
      const s = lib.scan;
      s.files_seen = Math.min(reachable, s.files_seen + walkPerTick);
      // The total is known once the walk is done.
      if (s.files_seen >= reachable) s.files_total = reachable;
      const probeTarget = Math.min(changed, Math.round((s.files_seen / reachable) * changed) + probePerTick);
      const newlyProbed = Math.max(0, Math.min(probeTarget, changed) - s.files_probed);
      s.files_probed += newlyProbed;
      if (fresh && hasTimeline(lib.kind)) {
        const count = lib.item_count + newlyProbed;
        if (lib.kind === 'photos_videos') db.addItems(lib.id, Math.ceil(count / 10) - Math.ceil(lib.item_count / 10));
        lib.item_count = count;
        s.items_added += newlyProbed;
      } else if (fresh && newlyProbed > 0) {
        const added = db.addItems(lib.id, newlyProbed);
        s.items_added += added.length;
        broadcast({ type: 'items_changed', library_id: lib.id, added, updated: [], removed: [] });
      } else if (!fresh) {
        s.items_updated = s.files_probed;
      }
      const done = s.files_seen >= reachable && s.files_probed >= changed;
      if (done) {
        clearInterval(timer);
        scanTimers.delete(lib.id);
        s.finished_at = Date.now();
        s.state = unavailableRoots.length ? 'unavailable' : 'watching';
        s.last_error = unavailableRoots.length ? `${unavailableRoots.join(', ')} is not responding (NAS asleep?). Its items are kept.` : null;
        for (const r of lib.roots) {
          r.available = !unavailableRoots.includes(r.path);
          if (r.available) r.last_seen = s.finished_at;
        }
        for (const root of unavailableRoots) broadcast({ type: 'source_availability', library_id: lib.id, root, available: false });
      }
      broadcast({ type: 'scan_progress', library_id: lib.id, status: { ...s } });
    }, 160);
    scanTimers.set(lib.id, timer);
    return lib.scan;
  };

  const notFound = (what: string) => new HttpResponse(`${what} not found`, { status: 404 });

  /** The item and asset a play request refers to (shows and seasons play their next episode), or the error response. */
  const resolvePlayable = (req: PlayRequest) => {
    let rec = db.get(req.item_id);
    while (rec && (rec.kind === 'show' || rec.kind === 'season')) {
      const kids = rec.children.map((c) => db.get(c)).filter((c) => c !== undefined);
      rec = kids.find((k) => k.kind === 'episode' && !k.progress?.watched) ?? kids.find((k) => k.children.length > 0) ?? kids[0];
    }
    const detail = rec ? db.detail(rec.id) : undefined;
    if (!rec || !detail) return notFound('Item');
    const asset = req.asset_id !== null ? detail.assets.find((a) => a.id === req.asset_id) : detail.assets.find((a) => a.available) ?? detail.assets[0];
    if (!asset) return notFound('Asset');
    if (!asset.available) {
      return new HttpResponse('This file is on a drive that is not responding. flux kept the item; try again when the drive is back.', { status: 409 });
    }
    if (!asset.probe) return new HttpResponse('File has not been probed yet', { status: 409 });
    return { rec, asset: { ...asset, probe: asset.probe }, probe: asset.probe };
  };

  return [
    // Art first: MSW tries handlers in order, and each try reads the cookies and
    // parses the URL on the main thread, so the most requested route goes first.
    http.get(u('/api/v1/art/:artId'), async ({ params, request }) => {
      const res = await artResponse(db, String(params.artId), new URL(request.url).searchParams.get('w'), request.signal);
      return res ?? notFound('Art');
    }),

    // flux's request guard (docs/prototype/web.md, Phase D contract): unsafe
    // methods under /api/ need `X-Flux-Request: 1` and, when the browser sends
    // an Origin, flux's own. The mock is stricter than flux and wants the header
    // on every API fetch, GETs too, so a call that forgets it fails in tests
    // instead of only on a real server's POSTs. EventSource and <img> can't add
    // headers, so /events and /art are exempt (flux needs nothing on GETs).
    http.all(u('/api/*'), ({ request }) => {
      const url = new URL(request.url);
      if (url.pathname === '/api/v1/events' || url.pathname.startsWith('/api/v1/art/')) return undefined;
      if (request.headers.get('x-flux-request') !== '1') {
        return new HttpResponse('Missing X-Flux-Request header: flux only takes API calls from its own web page', { status: 403 });
      }
      const origin = request.headers.get('origin');
      if (request.method !== 'GET' && request.method !== 'HEAD' && origin !== null && origin !== url.origin) {
        return new HttpResponse(`Cross-site request from Origin ${origin} refused`, { status: 403 });
      }
      return undefined; // on to the route's own handler
    }),

    http.get(u('/api/v1/server'), async () => {
      await wait();
      return HttpResponse.json(serverInfo());
    }),

    http.get(u('/api/v1/libraries'), async () => {
      await wait();
      return HttpResponse.json(visibleLibraries());
    }),

    http.get(u('/api/v1/admin/browse'), async ({ request }) => {
      await wait();
      const path = new URL(request.url).searchParams.get('path');
      if (path && !path.startsWith('/')) return new HttpResponse(`"${path}" is not an absolute path`, { status: 400 });
      return HttpResponse.json(browse(path));
    }),

    http.get(u('/api/v1/admin/media-tools'), async () => {
      await wait();
      return HttpResponse.json(tools);
    }),

    http.get(u('/api/v1/admin/addresses'), async () => {
      await wait();
      return HttpResponse.json({ local: 'http://localhost:8096', lan: ['http://192.168.1.20:8097'] });
    }),

    http.post(u('/api/v1/admin/owner-links'), async () => {
      await wait();
      const token = Array.from(crypto.getRandomValues(new Uint8Array(24)), (b) => b.toString(16).padStart(2, '0')).join('');
      links.add(token);
      const path = `/own#${token}`;
      const link: OwnerLink = { path, expires_at: Date.now() + 86_400_000, places: [{ url: `http://192.168.1.20:8097${path}`, place: 'network' }] };
      return HttpResponse.json(link);
    }),

    // Like the server: a used link is 410; "demo" always works (?mock_* scenarios).
    http.post(u('/api/v1/owner/claim'), async ({ request }) => {
      await wait();
      const body = (await request.json()) as ClaimOwner;
      if (!links.delete(body.token) && body.token !== 'demo') {
        return new HttpResponse('This owner link doesn’t work any more: a link works once, within a day. Make a new one on the server with `flux-server owner-link`.', { status: 410 });
      }
      const id = (hash32(body.token) >>> 0).toString(16).padStart(12, '0');
      const device: DeviceInfo = { id, name: body.name, role: 'owner', added_by: 'this computer', created_at: Date.now(), last_seen_at: Date.now(), this_device: true };
      devices.forEach((d) => (d.this_device = false));
      devices.push(device);
      const claimed: ClaimedOwner = { device, key: `mock-key-${id}` };
      return HttpResponse.json(claimed);
    }),

    http.get(u('/api/v1/admin/devices'), async () => {
      await wait();
      return HttpResponse.json(devices);
    }),

    http.delete(u('/api/v1/admin/devices/:id'), async ({ params }) => {
      await wait();
      const at = devices.findIndex((d) => d.id === params.id);
      if (at < 0) return new HttpResponse('No such device', { status: 404 });
      devices.splice(at, 1);
      return new HttpResponse(null, { status: 204 });
    }),

    http.post(u('/api/v1/libraries'), async ({ request }) => {
      await wait();
      const body = (await request.json()) as CreateLibrary;
      if (!body.name?.trim() || !Array.isArray(body.roots) || body.roots.length === 0) {
        return new HttpResponse('A library needs a name and at least one folder', { status: 400 });
      }
      const lib = db.createLibrary(body.name.trim(), body.kind, body.roots);
      startScan(lib);
      return HttpResponse.json(lib, { status: 201 });
    }),

    http.post(u('/api/v1/libraries/:id/photos-videos'), async ({ params, request }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id));
      if (!lib) return notFound('Library');
      const { from } = await request.json() as { from: string };
      if (lib.kind !== from || (from !== 'photos' && from !== 'videos')) return new HttpResponse('Invalid library kind', { status: 400 });
      if (lib.scan.state === 'scanning') return new HttpResponse('Wait for the scan to finish.', { status: 409 });
      const count = from === 'videos' ? lib.item_count * 10 : lib.item_count + Math.ceil(lib.item_count / 9);
      lib.kind = 'photos_videos';
      if (from === 'photos') db.addItems(lib.id, Math.ceil(count / 10));
      lib.item_count = count;
      startScan(lib);
      return HttpResponse.json(lib);
    }),

    http.post(u('/api/v1/libraries/:id/scan'), async ({ params }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id));
      if (!lib) return notFound('Library');
      return HttpResponse.json(startScan(lib));
    }),

    http.get(u('/api/v1/libraries/:id/media'), async ({ params, request }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id) && l.kind === 'photos_videos');
      if (!lib) return notFound('Camera library');
      const q = new URL(request.url).searchParams;
      const { total, stride, at, months } = photoSelection(lib, q);
      const folder = q.get('folder');
      const search = foldWords(q.get('q') ?? '');
      const show = parseShow(q.get('show'));
      const sort = parseSort(q.get('sort'));
      const offset = Number(q.get('offset') ?? 0);
      const limit = Math.min(960, Math.max(1, Number(q.get('limit') ?? 96)));
      const root = { folder: '', name: lib.name };
      const trips = months.map((_, i) => ({ folder: lib.id + '/Trip ' + (i + 1), name: 'Trip ' + (i + 1), item_count: 0 }));
      const trip = trips.findIndex((t) => t.folder === folder);
      if (folder && trip < 0) return notFound('Folder');
      const matches: MediaEntry[] = [];
      const now = Date.now();
      for (let i = 0; i < total; ++i) {
        const dir = Math.floor(i / stride);
        if (folder && dir !== trip) continue;
        const p = at(i);
        const clip = p.video && db.summary(p.video.item_id);
        if (p.video && clip) p.video.art_url = clip.poster?.url ?? null;
        if (!p.video && (show === 'unwatched' || show === 'progress' || show === 'hdr')) continue;
        const entry: MediaEntry = {
          ...p, added_at: clip?.added_at ?? now - (p.id % 10000) * 3600000,
          progress: clip?.progress ?? undefined, badges: clip?.badges, blurhash: clip?.poster?.blurhash ?? undefined,
        };
        const tile = asTile(entry);
        if (!matchesShow(tile, show, now)) continue;
        if (folder === '') trips[dir].item_count++;
        else if (matchesText(tile, search)) matches.push(entry);
      }
      matches.sort((a, b) => {
        switch (sort) {
          case '-title': return b.name.localeCompare(a.name);
          case 'title': return a.name.localeCompare(b.name);
          case '-year': return b.taken - a.taken || b.id - a.id;
          case 'year': return a.taken - b.taken || a.id - b.id;
          case '-added': return b.added_at - a.added_at;
          case 'colour': return colourKey(asTile(a)) - colourKey(asTile(b));
          case '-duration':
          case 'duration': {
            const x = a.video?.duration_ms, y = b.video?.duration_ms;
            if (x != null && y != null) return sort === 'duration' ? x - y : y - x;
            if (x != null || y != null) return x != null ? -1 : 1;
            return Number(!!b.video) - Number(!!a.video) || a.name.localeCompare(b.name);
          }
        }
      });
      const page: MediaPage = { offset, total: matches.length, items: matches.slice(offset, offset + limit) };
      if (folder !== null) page.directory = {
        at: trips[trip] ?? root, parents: folder ? [root] : [],
        folders: folder ? [] : trips.filter((t) => t.item_count && search.every((word) => t.name.toLowerCase().includes(word))),
      };
      return HttpResponse.json(page);
    }),

    http.get(u('/api/v1/libraries/:id/photos/months'), async ({ params, request }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id) && hasTimeline(l.kind));
      return lib ? HttpResponse.json(photoSelection(lib, new URL(request.url).searchParams).months) : notFound('Photo library');
    }),

    http.get(u('/api/v1/libraries/:id/photos/folders'), async ({ params, request }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id) && hasTimeline(l.kind));
      if (!lib) return notFound('Photo library');
      const q = new URL(request.url).searchParams.get('q')?.toLowerCase() ?? '';
      const { months, stride, at } = photoSelection(lib, new URL(request.url).searchParams);
      const folders = months.map((m, i) => ({
        id: i + 1, path: 'Pictures/Trip ' + (i + 1), count: m.count, cover: at(i * stride),
      }));
      return HttpResponse.json({ folders: folders.filter((f) => f.path.toLowerCase().includes(q)), previous: null, next: null });
    }),

    http.get(u('/api/v1/libraries/:id/photos'), async ({ params, request }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id) && hasTimeline(l.kind));
      if (!lib) return notFound('Photo library');
      const q = new URL(request.url).searchParams;
      const limit = Math.min(240, Math.max(1, Number(q.get('limit') ?? 96)));
      const { months, stride, total: found, at } = photoSelection(lib, q);
      const folder = Number(q.get('folder'));
      const base = folder ? (folder - 1) * stride : 0;
      const total = folder ? months[folder - 1]?.count ?? 0 : found;
      const month = q.has('month') ? months.findIndex((m) => m.month <= Number(q.get('month'))) : 0;
      const cursor = q.get('cursor');
      const newer = cursor?.startsWith('n');
      const edge = cursor ? Number(cursor.slice(1)) : month < 0 ? total : month * stride;
      const start = newer ? Math.max(0, edge - limit) : edge;
      const end = newer ? edge : Math.min(total, start + limit);
      const page: PhotoPage = {
        photos: Array.from({ length: end - start }, (_, i) => at(base + start + i)),
        newer: start > 0 ? 'n' + start : null,
        older: end < total ? 'o' + end : null,
      };
      return HttpResponse.json(page);
    }),

    http.get(u('/api/v1/photos/:id/:size'), ({ params }) =>
      new HttpResponse(wideSvg({ seed: 'photo-' + String(params.id), source: 'generated' }), { headers: { 'Content-Type': 'image/svg+xml' } })),

    http.get(u('/api/v1/libraries/:id/items'), async ({ params, request }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id));
      if (!lib) return notFound('Library');
      const url = new URL(request.url);
      const sortParam = url.searchParams.get('sort') ?? 'title';
      const sort: LibrarySort = (LIBRARY_SORTS as readonly string[]).includes(sortParam) ? (sortParam as LibrarySort) : 'title';
      const limit = Math.min(1000, Math.max(1, Number(url.searchParams.get('limit') ?? 100)));
      const cursor = url.searchParams.get('cursor');
      const offset = cursor ? Number(cursor.replace(/^o/, '')) || 0 : 0;
      const filterParam = url.searchParams.get('filter');
      if (filterParam !== null && !(ITEM_FILTERS as readonly string[]).includes(filterParam)) {
        return new HttpResponse(`Unknown filter ${filterParam}`, { status: 400 });
      }
      const filter = filterParam as ItemFilter | null;
      const sorted = db.libraryIds(lib.id, sort);
      const ids = filter ? sorted.filter((id) => db.matchesFilter(id, filter)) : sorted;
      const page: Page<ItemSummary> = {
        items: ids.slice(offset, offset + limit).flatMap((id) => db.summary(id) ?? []),
        next: offset + limit < ids.length ? `o${offset + limit}` : null,
        total: ids.length,
      };
      return HttpResponse.json(page);
    }),

    http.get(u('/api/v1/libraries/:id/folders'), async ({ params, request }) => {
      await wait();
      const lib = db.libraries.find((l) => l.id === Number(params.id));
      if (!lib) return notFound('Library');
      // As the server: only a videos library has a folder view.
      if (lib.kind !== 'videos') return new HttpResponse(`a ${lib.kind} library has no folder view: folders are browsed in a videos library`, { status: 400 });
      const url = new URL(request.url);
      const sort = url.searchParams.get('sort') ?? 'title';
      if (!(FOLDER_SORTS as readonly string[]).includes(sort)) return new HttpResponse(`Unknown sort ${sort}`, { status: 400 });
      const limit = Math.min(500, Math.max(1, Number(url.searchParams.get('limit') ?? 100)));
      const offset = Number(url.searchParams.get('cursor')?.replace(/^o/, '') ?? 0) || 0;
      const root = lib.roots[0]?.path ?? '';
      const files = db.libraryIds(lib.id, 'title').flatMap((id, i) => {
        const rec = db.get(id);
        if (!rec) return [];
        return rec.files
          .filter((f) => f.path.startsWith(`${root}/`))
          .map((f) => ({ id, rel: f.path.slice(root.length + 1), mtime: rec.addedAt, sortKey: String(i).padStart(8, '0'), durationMs: db.summary(id)?.duration_ms ?? null }));
      });
      const page = mockFolderPage({ name: lib.name, root: lib.id }, files, url.searchParams.get('folder') ?? '', sort as FolderSort, offset, limit);
      if (!page) return notFound('Folder');
      const body: FolderPage = {
        at: page.at,
        parents: page.parents,
        folders: page.folders,
        items: page.ids.flatMap((id) => db.summary(id) ?? []),
        next: page.next,
        total: page.total,
      };
      return HttpResponse.json(body);
    }),

    http.get(u('/api/v1/home'), async () => {
      await wait();
      return HttpResponse.json(db.home());
    }),

    http.get(u('/api/v1/items/:id'), async ({ params }) => {
      await wait();
      const d = db.detail(Number(params.id));
      return d ? HttpResponse.json(d) : notFound('Item');
    }),

    http.get(u('/api/v1/items/:id/children'), async ({ params }) => {
      await wait();
      const id = Number(params.id);
      return db.get(id) ? HttpResponse.json(db.children(id)) : notFound('Item');
    }),

    http.post(u('/api/v1/items/:id/watched'), async ({ params, request }) => {
      await wait();
      const id = Number(params.id);
      if (!db.get(id)) return notFound('Item');
      const body = (await request.json()) as MarkWatched;
      db.setWatched(id, body.watched);
      return new HttpResponse(null, { status: 204 });
    }),

    http.get(u('/api/v1/search'), async ({ request }) => {
      await wait();
      const q = new URL(request.url).searchParams.get('q') ?? '';
      return HttpResponse.json(db.search(q));
    }),

    // Dry run of /play: what the server would do, no session.
    http.post(u('/api/v1/plan'), async ({ request }) => {
      await wait();
      const req = (await request.json()) as PlayRequest;
      const found = resolvePlayable(req);
      if (found instanceof HttpResponse) return found;
      const { plan, explain } = predictPlan({ probe: found.probe, caps: req.caps, audioTrack: req.audio_track, subtitleTrack: req.subtitle_track });
      addOtherAudioTracks(plan, found.probe, req.caps);
      const preview: PlanPreview = { asset_id: found.asset.id, plan, explain, label: planLabel(plan) };
      return HttpResponse.json(preview);
    }),

    http.post(u('/api/v1/play'), async ({ request }) => {
      await wait();
      const req = (await request.json()) as PlayRequest;
      const found = resolvePlayable(req);
      if (found instanceof HttpResponse) return found;
      const { rec, asset } = found;
      // Without local media the mock can only hand out an HLS stream, so it plans
      // as if progressive files were impossible and says so in the explanation.
      const remote = opts.media.mode === 'remote';
      const caps = remote ? { ...req.caps, progressive_containers: [] } : req.caps;
      const { plan, explain } = predictPlan({ probe: asset.probe, caps, audioTrack: req.audio_track, subtitleTrack: req.subtitle_track });
      // Every audio track as a rendition, as flux-hls does: the player switches between them in the session.
      addOtherAudioTracks(plan, asset.probe, caps);
      if (remote) {
        const note = 'Mock server without local media: playing a public test stream instead of this file';
        plan.reasons.push({ reason: 'client_quirk', note });
        explain.push(note);
      }
      const sessionId = `s${(hash32(`${rec.id}${Date.now()}${Math.random()}`) >>> 0).toString(36)}`;
      const fileIndex = asset.id - rec.id * 10;
      const media = mediaFor(opts.media, plan, asset.probe, db.profileFile(rec.id, fileIndex));
      const textSubs = asset.probe.tracks.filter((t) => t.kind === 'subtitle' && ['subrip', 'ass', 'ssa', 'web_vtt', 'mov_text'].includes(t.codec));
      // As flux-server: a stored position resumes (a finished viewing stores 0; a rewatch resumes).
      const resume = rec.progress ? rec.progress.position_ms : 0;
      let start = req.start_ms ?? resume;
      // The stand-in bytes can be shorter than the item; don't start past their end.
      if (media.durationMs !== null && start >= media.durationMs - 5000) start = 0;
      const response: PlayResponse = {
        session_id: sessionId,
        asset_id: asset.id,
        plan,
        url: media.url,
        explain,
        start_ms: start,
        duration_ms: media.durationMs ?? asset.duration_ms,
        prefetch: media.prefetch,
        audio: audioRefs(plan, asset.probe),
        subtitles: textSubs.map((t) => ({
          track: t.index,
          label: t.title ?? (t.language === 'eng' ? 'English' : t.language ?? `Track ${t.index}`),
          language: t.language,
          url: `/media/${sessionId}/s/${t.index}.vtt`,
          forced: t.forced,
        })),
      };
      sessions.set(sessionId, { id: sessionId, itemId: rec.id, assetId: asset.id, response, started: Date.now(), last: null });
      return HttpResponse.json(response);
    }),

    http.post(u('/api/v1/sessions/:id/progress'), async ({ params, request }) => {
      const s = sessions.get(String(params.id));
      if (!s) return notFound('Session');
      const report = (await request.json()) as ProgressReport;
      s.last = report;
      const dur = s.response.duration_ms ?? 0;
      if (dur > 0) db.setProgress(s.itemId, report.position_ms, dur);
      return new HttpResponse(null, { status: 204 });
    }),

    http.get(u('/api/v1/sessions/:id/diagnostics'), async ({ params }) => {
      await wait();
      const s = sessions.get(String(params.id));
      if (!s) return notFound('Session');
      const elapsed = (Date.now() - s.started) / 1000;
      const segs = 2 + Math.floor(elapsed / 6);
      const transcode = s.response.plan.video.op === 'transcode';
      const audioConv = s.response.plan.audio.some((a) => a.op.op !== 'copy');
      const p50 = s.response.plan.delivery === 'progressive_file' ? null : transcode ? 410 : audioConv ? 14 : 1.9;
      const diag: SessionDiagnostics = {
        session_id: s.id,
        plan: s.response.plan,
        explain: s.response.explain,
        path: opts.path ?? 'localhost',
        segments_served: s.response.plan.delivery === 'progressive_file' ? 0 : segs,
        bytes_served: Math.round(segs * 6 * 1.4e6),
        segment_ms_p50: p50,
        segment_ms_p95: p50 === null ? null : Math.round(p50 * 2.6 * 10) / 10,
        client: s.last,
      };
      return HttpResponse.json(diag);
    }),

    // MSW's SSE support needs a global EventSource (absent in Node without a flag).
    ...(typeof EventSource === 'undefined'
      ? []
      : [
          sse(u('/api/v1/events'), ({ client }) => {
            sseClients.add(client);
          }),
        ]),

    // WebVTT sidecars for text subtitle tracks.
    http.get(u('/media/:session/s/:file'), ({ params }) => {
      const s = sessions.get(String(params.session));
      const track = Number(String(params.file).replace(/\.vtt$/, ''));
      const asset = s ? db.detail(s.itemId)?.assets.find((a) => a.id === s.assetId) : undefined;
      const t = asset?.probe?.tracks.find((x) => x.index === track);
      if (!s || !t) return notFound('Subtitle');
      const label = t.title ?? 'Subtitles';
      const cues: string[] = ['WEBVTT', ''];
      const dur = Math.min(7200, Math.round((s.response.duration_ms ?? 600_000) / 1000));
      for (let at = 2; at < dur; at += 8) {
        const ts = (sec: number) => new Date(sec * 1000).toISOString().slice(11, 23);
        cues.push(`${ts(at)} --> ${ts(at + 3)}`, `[${label} · mock cue at ${Math.floor(at / 60)}:${String(at % 60).padStart(2, '0')}]`, '');
      }
      return new HttpResponse(cues.join('\n'), { headers: { 'content-type': 'text/vtt; charset=utf-8' } });
    }),

    http.get(u('/api/v1/admin/update'), async () => {
      await wait();
      return HttpResponse.json(update);
    }),

    http.post(u('/api/v1/admin/update/check'), async () => {
      update.phase = 'checking';
      updateChanged();
      await delay(Math.max(latency, 600));
      update.phase = 'idle';
      update.checked_at = Date.now();
      update.error = null;
      updateChanged();
      return HttpResponse.json(update);
    }),

    http.put(u('/api/v1/admin/update/settings'), async ({ request }) => {
      await wait();
      const body = (await request.json()) as UpdateSettings;
      update.check = body.check;
      updateChanged();
      return HttpResponse.json(update);
    }),

    http.post(u('/api/v1/admin/update/apply'), async () => {
      await wait();
      if (!update.install.can_apply) return new HttpResponse(update.install.why_not, { status: 409 });
      if (!update.available) return new HttpResponse('flux is up to date', { status: 409 });
      if (update.phase !== 'idle' && update.phase !== 'failed') return new HttpResponse('An update is already running.', { status: 409 });
      void runUpdate();
      return HttpResponse.json(update, { status: 202 });
    }),

    http.get(u('/api/v1/tailnet'), async () => {
      await wait();
      return HttpResponse.json(tailnet);
    }),

    http.post(u('/api/v1/tailnet/connect'), async ({ request }) => {
      await wait();
      const body = (await request.json().catch(() => ({ mode: 'embedded' }))) as TailnetConnect;
      if (body.mode === 'off') {
        Object.assign(tailnet, { mode: 'off', state: 'off', auth_url: null, tailnet_name: null, dns_name: null, url: null, key_expiry: null });
      } else if (tailnet.state === 'off' || tailnet.state === 'error') {
        tailnet.mode = body.mode;
        tailnet.state = 'needs_login';
        const code = (hash32(String(Date.now())) >>> 0).toString(16).padStart(8, '0');
        tailnet.auth_url = `https://login.tailscale.com/a/${code}${code.slice(0, 4)}`;
      }
      if (body.https !== undefined && body.https !== tailnet.https) {
        // The real server restarts its tailnet listener and fetches the certificate.
        tailnet.https = body.https;
        tailnet.https_error = null;
        if (tailnet.state === 'running') tailnet.url = `${body.https ? 'https' : 'http'}://${DNS_NAME}:8096`;
      }
      tailnetChanged();
      return HttpResponse.json(tailnet);
    }),

    // Mock-only: pretend the owner finished signing in on login.tailscale.com.
    http.post(u('/__mock/tailnet/sign-in'), () => {
      tailnet.state = 'running';
      tailnet.auth_url = null;
      tailnet.tailnet_name = 'tail4e2b1.ts.net';
      tailnet.dns_name = DNS_NAME;
      tailnet.url = `${tailnet.https ? 'https' : 'http'}://${DNS_NAME}:8096`;
      tailnet.owner_login = 'james@example.com';
      tailnet.key_expiry = Date.now() + 180 * 86_400_000;
      tailnetChanged();
      return HttpResponse.json(tailnet);
    }),

    // ── proposed routes (not in flux-core yet) ──

    http.get(u('/api/v1/invites'), async () => {
      await wait();
      return HttpResponse.json(invites);
    }),

    http.post(u('/api/v1/invites'), async ({ request }) => {
      await wait();
      if (tailnet.state !== 'running') return new HttpResponse('Connect flux to Tailscale before inviting people', { status: 409 });
      const body = (await request.json()) as CreateInvite;
      const code = (hash32(`${Date.now()}${invites.length}`) >>> 0).toString(36);
      const inv: Invite = {
        id: code,
        kind: body.kind,
        role: body.role,
        note: body.note,
        url: body.kind === 'share' ? `https://login.tailscale.com/admin/invite/${code}` : `https://login.tailscale.com/uinv/${code}`,
        created_at: Date.now(),
        expires_at: Date.now() + 30 * 86_400_000,
        accepted: 0,
      };
      invites.unshift(inv);
      return HttpResponse.json(inv, { status: 201 });
    }),

    // ── flux for agents: the operations the web client uses (agent.ts) ──
    ...agentHandlers({ db, u, latencyMs: latency, broadcast }),
  ];
}
