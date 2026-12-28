# Photos and home videos

Choose **Photos & Videos** for a camera roll. On the web, switch between **Folders**, **Wall**, **Gallery** and **Timeline**. A **Photos** library is also available for pictures alone. Both read files in place and work with a read-only mount. Photo scanning and display work without ffmpeg, a GPU, external accounts or network services. Clips use the normal flux video player and its [ffmpeg setup](INSTALL.md).

## Before you add a library

**Everyone who can browse this server can see the photos and download originals.** This includes anonymous viewers on the LAN listener. An original can include location, camera serial number and other private metadata. The small JPEGs flux generates omit the source metadata. The library still exposes names, relative folder names and dates to viewers. Keep the server on loopback or a trusted network and check [access settings](INSTALL.md#setting-flux-up) first.

A folder can belong to only one library. Roots cannot overlap. Choose the kind when adding the library. Existing libraries keep their behavior until you make a change. Adding a second library over an existing root is unsupported.

| Library kind | Best for | What appears |
|---|---|---|
| **Photos & Videos** (`photos_videos`) | Phone backups, camera cards, family albums | Photos and clips share a library. Filter by either type in every view. |
| **Photos** (`photos`) | Still pictures | Pictures only. Clips are skipped. |
| **Videos** (`videos`) | Home videos without pictures | Existing video folder browser. |
| **Movies**, **Shows**, **Mixed** | Films and television | Existing titles, matching and artwork. `mixed` means films and shows. |

Every supported image in the camera roll is a picture, including loose artwork. Keep movie posters in movie libraries. A Live Photo with a separate movie file appears as two entries in **Photos & Videos**.

## Set up

1. Build the server and web client from the same revision using the [source instructions](../README.md#quickstart-build-from-source). Use a matching native client if you use iOS.
2. As an owner or admin, open **Libraries** in the web app or use **Set up flux**. Pick or enter the folder on the server. Select **Photos & Videos** or **Photos**, name the library and add it. The picker estimates counts from up to 1,000 filenames per listed folder. It suggests a library kind from up to 600 filenames in the selected folder and its subfolders. A few clips in a large photo collection can fall outside that sample. Choose **Photos & Videos** explicitly to include them.
3. Open the library by name from the space switcher or the native app's library list. Use **Folders** to browse directories or **Search folders** in Timeline to find folders by path. The **All** media filter here covers this library only. The separate **All** space and its video lenses do not load a camera roll.

### Add the second media type to an existing library

In **Libraries & scanning**, an owner or admin can select **Include photos** on a Videos library, or **Include home videos** on a Photos library. Check all its folders, review the privacy notice and select **Switch and scan**. Wait for any current scan to finish first. This changes the whole library to **Photos & Videos** in place and starts a quick scan. It keeps existing IDs, watch history and cached pictures. Earlier clips without a stored movie date use file time. Symbolic links are skipped, including any previously followed by the video scanner.

**This change is one-way.** Keep a backup of the data directory before switching. Only enable it if everyone with access to the server should see the additional media. You can use the filters to change your view afterwards. Filters do not restrict access. Conventional film and show libraries cannot be switched.

### Startup configuration

You can also declare a new library on startup. Quote the entire argument when the path contains spaces. Configuration only creates missing libraries by name. To change an existing one, use the web control above.

```powershell
.\target\release\flux-server.exe --web-dir web\dist --library 'Camera:photos_videos:D:\Pictures'
```

```sh
./target/release/flux-server --web-dir web/dist --library "Camera:photos_videos:/srv/pictures"
```

The equivalent entry in the [configuration file](INSTALL.md) is

```toml
[[library]]
name = "Camera"
kind = "photos_videos"
path = "/srv/pictures"
```

The catalog migrates on startup. Keep a backup of your data directory when upgrading. A server older than the photo schema needs its pre-upgrade catalog.

## Browse

- Open a **Photos & Videos** library on the web. New libraries start in **Folders**. The bottom bar switches views, and this browser remembers your choice for the library. Use the library name at the top or press `/` to open the controls. In the **Media** row, choose **All**, **Photos** or **Videos**. Links accept `?view=wall&media=photos` and the other view and media names in lowercase.
- In the [iOS app](../ios/README.md), switch between **Folders**, **Gallery** (a tile grid) and **Timeline**. The next row selects **All**, **Photos** or **Videos**. Folders and Gallery have search, filter and sort controls.
- **Folders** follows the disk hierarchy. Each child folder shows its matching count, including descendants. Files directly in the current folder appear below. Click an ancestor in the web breadcrumb to go back up. The search box narrows the current folder's files and child folder names.
- **Wall** shows the whole library in a zoomable grid. **Gallery** hangs the same selection in an exhibition. The two share your selection, filters and sort. Search by filename or year. Use **Show** to find new items, 4K or larger images, or videos with a 4K badge. Unwatched, In progress and HDR apply to videos.
- **Sort** in Folders, Wall and Gallery offers Title in either direction, Newest, Oldest, Added, Longest, Shortest and Colour. Date order uses capture time. Added uses import time. For pictures already indexed before this feature, the previous scan time approximates import time. Length sorts show timed clips first, then other clips and stills by filename.
- **Colour** uses the average colour of the image or video artwork. Choosing it starts a low-priority local pass over unsampled photos. The server stores one key per picture and yields to playback and thumbnail requests. The first pass can take time on a large collection. Unknown colours sort last. If you're partway down the list, use **Refresh** to pick up the latest order without having the view change under you.
- **Timeline** has its own date layout. Its month list, counts, folders, search results and covers follow the same Media choice. A filename search, a Show filter or another sort opens Wall. A photos-only library opens directly in its timeline.
- The timeline starts with the newest entries. Jump to a month with the calendar control and keep scrolling in either direction. Change tile size for a denser grid.
- Inside Timeline, **Search folders** lists directories with direct matches. The counts there exclude subdirectories. Search matches a substring of the displayed path without regard to case. Open a folder to read it in filename order, with numeric runs ordered naturally.
- In Folders, Wall or Gallery, open a clip for its detail page. Tap a clip on the timeline to play it directly. With background jobs and ffmpeg, the server can extract video frames. A clip can still play before its frame is ready.
- Open a picture to see a larger preview. Use the arrows or swipe to move between pictures. Zoom in and drag to pan. On the web, the arrow keys work in the viewer and Escape closes it. The details control shows the date source, filename, dimensions, format and size. The web download control retrieves the original file.
- Capture time uses the camera's calendar time. flux checks EXIF DateTimeOriginal, DateTimeDigitized and DateTime in that order. If none is usable it uses the file modification time in UTC. The client keeps the date shown by the camera even if you view it from a different time zone.
- For clips, flux uses the movie header creation time when available in MP4 or MOV, otherwise file modification time in UTC. A device may record its local time or an export date. A clip and picture taken together can therefore land in different months.

## What happens during a scan

For large imports, flux publishes batches of filenames, sizes and provisional dates while it walks the directories. You can open those pictures during the scan. A separate pass reads headers and corrects dates, dimensions and orientation. It checks the first timeline page before the rest of the queue. Photos can move between months and invalid files disappear. Counts settle at the end of the scan. If you download an original before the scan reaches it, flux checks its header immediately on the same file handle used for the download. An interrupted scan resumes outstanding checks on the next full walk.

A quick rescan compares directory entries with the catalog. Unchanged, already checked pictures need no source opens. The watcher picks up additions, changes and removals. If a network share misses events, start a scan in **Libraries**. A deep scan also retries previously rejected headers. An offline root keeps its entries. Cached previews may still work while it is disconnected. Reconnect and scan to make uncached images available again.

The scanner respects hidden-file exclusions and local `.ignore` and `.plexignore` rules. It skips symbolic links, and skips dataless cloud placeholders where the filesystem reports them. Keep your data directory outside your media roots. Scans don't upload, move, deduplicate or delete images. A move to a new path can give a photo a new ID.

## Formats and limits

| Input | Display |
|---|---|
| JPEG (`.jpg`, `.jpeg`, `.jpe`, `.jfif`), PNG, WebP, BMP | Oriented JPEG thumbnail and preview |
| HEIC and HEIF | HEVC still image with supported container transforms |
| GIF, multi-image TIFF, animated WebP or PNG | A single still frame or page |

The longest edge is at most 384 pixels for the grid and 2,048 pixels for the viewer. Smaller images keep their size. Transparent areas use a white background. Previews target standard 8-bit displays. Use the original for full resolution, color profiles, transparency or animation. RAW, AVIF, SVG, HDR display, video pairing, uploads, face recognition and automatic tagging are outside this feature.

A source must be at most 96 MiB, at most 32,768 pixels on either side and at most 64 million pixels in total. The image reader has a 256 MiB allocation limit where supported. Header parsing is bounded and can miss unusually placed metadata or reject unusual files. A valid header can still have a damaged or unsupported pixel stream. If a picture fails to open, check the source and the limits before rescanning. Extremely large collections on spinning disks or network shares can take a long time to finish the first header pass.

## Storage

Keep the **data directory** on a local SSD if possible, even when pictures live on a NAS. The catalog stores small records, dates, folder and month counts. JPEGs are generated on demand. With background jobs enabled, flux may prepare up to 24 recent thumbnails early in a large import and up to 96 after a changed scan. This stops when playback or interactive image requests need the server.

The disposable `photo-cache.sqlite3` database in the data directory uses up to about 1 GiB of database pages plus temporary journal files. Recent results also use up to 16 MiB of encoded bytes in memory. Decoding requires additional working memory. Cache hits can be served without waking the source drive. The server can fall back to memory if opening the cache fails.

Private caches can retain pictures after removal. To clear the server cache, stop flux and remove only `photo-cache.sqlite3` and its matching `-wal` and `-shm` files, if present. Keep the catalog. Restart flux to regenerate pictures on demand. Browser and device caches are separate and can persist on shared devices.

## HTTP contract

All routes below are GETs relative to `/api/v1`. To opt an existing library into a shared timeline, owners and admins can also POST `libraries/{library}/photos-videos` with `{"from":"videos"}` or `{"from":"photos"}` and the usual `X-Flux-Request` header. The shared types are in [flux-core](../crates/flux-core/src/api.rs).

| Request | Result |
|---|---|
| `libraries/{library}/photos` | `photos`, `older`, `newer`. Default 96 entries. |
| `libraries/{library}/photos?media=videos` | Just clips, using the same page shape. Also accepts `photos` and `all` (default). |
| `libraries/{library}/photos?month=202412` | Jump to the latest entry in or before December 2024. Follow the returned cursors to cross months. |
| `libraries/{library}/photos/months` | Nonempty `{month,count}` summaries, newest first. |
| `libraries/{library}/photos/folders?q=trip` | `folders`, `previous`, `next`. Each folder has an ID, display path, direct count and cover. Default 48 folders. |
| `libraries/{library}/photos?folder={folder}` | A timeline page for that folder in filename order. |
| `photos/{photo}/thumb?v={version}` | Small JPEG for the grid. |
| `photos/{photo}/preview?v={version}` | Larger JPEG for the viewer. |
| `photos/{photo}/original?v={version}` | Attachment with the original bytes. The browser must explicitly request this file. |

The timeline, month, folder list and folder contents endpoints all accept `media`. Use the opaque `cursor` returned by the previous request, URL-encoded. Preserve the media filter, folder or search query when paging. Changing a filter starts a fresh list. Drop `month` after a jump. A month cannot be combined with a folder or cursor. Page limits are clamped to 1–240. A deleted folder or sort anchor can invalidate a cursor. Restart that list to refresh. Each request reads a consistent page. A multi-page walk through a changing library is not a snapshot.

For the regular mixed browser use `GET /api/v1/libraries/{library}/media` with `offset` and `limit` (default 96, maximum 960). Omit `folder` for the entire library, send `folder=` for the root, and reuse URL-encoded folder tokens from `directory` to descend. The first page includes the folder's breadcrumb and child folders. `total` counts matching direct files. `items` contains timeline entries with import time and optional artwork colour, progress and badges.

This endpoint accepts `media=all|photos|videos`, `show=all|unwatched|progress|new|4k|hdr`, `q` and `sort=title|-title|-year|year|-added|duration|-duration|colour`. For Colour, `colour_pending` counts unsampled stills in the library and `colour_paused` signals disabled background jobs.

A timeline entry with a `video` object is a clip. Use `video.item_id` with the regular item and playback APIs, `video.art_url` for optional artwork and `video.duration_ms` for the badge. `video.from_container` indicates a movie header date. Passing this entry to the three photo file endpoints returns 404. The `video` field is omitted for pictures.

Photo IDs are independent of video item IDs. `taken` is a calendar number in `YYYYMMDDhhmmss` form. `metadata_pending` means the date and format are provisional and display dimensions are zero. Use `version` verbatim for image URLs. Versioned JPEGs are privately cacheable and support ETags. A stale source can return 410, an invalid header or undecodable file 422 and an offline source or full queue 503. Retry after refresh or back off as appropriate.

[Design, comparisons and benchmarks](../research/10-photo-libraries.md) · [Architecture](ARCHITECTURE.md) · [Running the tests](../CONTRIBUTING.md#photo-tests)
