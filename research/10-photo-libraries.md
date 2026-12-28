# Photo libraries at home

## What to optimize

A home server can hold a million small pictures on an external hard disk. Opening every file, decoding every image and building a full-resolution inventory in the browser are three separate costs. The user cares about when the first pictures appear, how soon they can find a particular directory or month, and whether playback or scrolling stutters while the server is busy.

Flux keeps the existing filesystem as the source of truth. It publishes an initial directory index, checks headers at lower priority, and only decodes pictures that are likely to be viewed. Each layer has a separate performance check. This keeps a single-binary installation and the existing SQLite, watcher and scheduling model.

## How other systems handle these costs

These are design references. The measurements below are of Flux only.

| System | Evidence and design choice | Application in Flux |
|---|---|---|
| Immich | The [v1.130 engineering notes](https://github.com/immich-app/immich/discussions/17090) separate batched discovery from later metadata and thumbnail work and describe virtualizing the timeline. [Image settings](https://docs.immich.app/administration/system-settings/) distinguish a tiny placeholder, a grid image and a viewer preview. | Measure discovery separately. Make metadata resumable and cache distinct grid and viewer sizes. Reuse a loaded thumbnail while opening the preview. Generating a perceptual placeholder for every file would add decoding to the initial import. |
| PhotoPrism | [Direct indexing](https://docs.photoprism.app/user-guide/library/index.html) preserves the original tree. [Static and dynamic size limits](https://docs.photoprism.app/user-guide/settings/advanced/) trade import CPU and cache space against first-view latency. The [caching guide](https://docs.photoprism.app/getting-started/advanced/caching/) describes putting derivatives on faster storage. | Leave pictures in place, keep derivatives with the local data directory, warm only a small landing set, generate larger previews on demand. |
| Nextcloud Memories | The [project's comparison with Photos](https://memories.gallery/memories-vs-photos/) links EXIF ordering, date jumps and pipelined previews. [Configuration](https://memories.gallery/config/) covers background EXIF indexing and the storage implications of 4,096-pixel previews, including a 2,048-pixel alternative. | Extract dates independently from rendering. Use 2,048 pixels for the preview, offer direct month jumps and serve the original only on an explicit request. |
| PiGallery2 | Its [feature overview](https://bpatrik.github.io/pigallery2/features/) describes a directory-first gallery, a database and temporary thumbnails. Folder organization can be valuable even with poor camera metadata. | Store one summary per directory with photos, plus an indexed filename order and a cover. Keep folder search usable during the first scan and when dates are missing. |
| digiKam | This desktop reference [separates catalog and thumbnail databases](https://docs.digikam.org/en/setup_application/database_settings.html) and discusses WAL and fast local storage. | Keep the authoritative index small and the JPEG cache disposable. Cache churn and backups of the catalog are independent. |

A useful counterexample is an [Immich issue involving 70,819 assets in one month](https://github.com/immich-app/immich/issues/28861). The reporter observed a long layout stall with only about 54 images mounted. The expensive step was computing geometry for the whole month. This is an individual report, not a general benchmark of Immich. It motivates testing pathological date distributions at every layer.

## Decisions and trade-offs

### Get a usable index early

- Walk through Mille with the same admission control, timers, ignore files and filesystem events as the rest of Flux. A Photos root skips symlinks and hidden subtrees. A directory of generated previews can add tens of thousands of misleading duplicates.
- Compare bounded batches of paths with the catalog. The first batch is at most 24 rows. On a large import, publish provisional calendar times from file metadata and mark the rows pending. A partial index holds that queue on disk. All roots get their discovery pass before bulk header reads.
- The header pass reads at most 96 pending records per batch. It checks the provisional first page across roots first, then takes the remaining entries in discovery order to preserve locality. It rechecks the opened file and keeps the ID when the pending row becomes final. An interrupted scan can find the remaining work next time. Small watcher changes can be checked immediately. Bad headers are remembered until a file changes or a deep scan retries them. Transient I/O failures remain retryable.
- During a large import the server can prepare up to 24 checked thumbnails when idle. It revisits the newest 96 at the end because camera dates can change which images are visible. A foreground image request or recent video streaming stops the background loop.
- A sparse set of bits identifies known IDs seen during the walk. A contiguous million IDs costs about 125 kB of bit payload. Reconcile missing paths only when necessary. Protect unread subtrees. A bounded retry at the end of a walk gives a briefly busy disk time to recover.
- A quick scan still lists directories. On Windows a listing without identity data compares size and modification time. The server checks the identity from the header pass when opening an original. For an explicit download ahead of that pass it checks the header on the same handle that will be streamed. A replacement preserving the same size and timestamp can require updating the timestamp and rescanning.
- The photo path avoids similarity search, full-file hashing, video probing and per-image external process launches. Its filesystem work grows with directories and changed files. The first complete header pass still has to open every eligible new file. For a cold rotating disk or remote filesystem, even a small read can be dominated by this latency.

### Share a camera roll without slowing down the video catalog

Most photos need only a capture date, display size, orientation and filesystem identity. Home videos also need streams, duration, playback state, sidecars and artwork. Unifying every file as a movie would duplicate this work across an entire collection of pictures. Merging two separately paged lists in the client would require tracking two cursors, reconciling month counts and performing extra requests to select folder covers.

A combined library (`photos_videos`) sends both kinds through one directory enumeration. Only video candidates and their sidecars enter the home-video pipeline. The writer projects one representative file per video item into the photo index in the same transaction that resolves the video. Its foreign key keeps deletion and playback consistent. The response adds a video reference when needed. Opening a clip follows the same play path as a video library.

The [QuickTime movie header](https://developer.apple.com/documentation/quicktime-file-format/movie_header_atom/creation_time) counts seconds from 1904. Flux reads that field from an existing MP4 or MOV probe, handles versions 0 and 1, and falls back to file time when it is unset or implausible. [Apple's notes](https://developer.apple.com/documentation/quicktime-file-format/movie_header_atom) explain why older clips may use local time. Camera EXIF wall time, UTC header time and file modification time cannot establish an exact event sequence across all cameras. Separate Live Photo clips remain separate entries.

`media=all`, `photos` and `videos` select server-side predicates. Month and folder summaries store total and video counts, so no per-photo count query runs when changing filters. Folder covers use the filtered membership index. The extra indexes on type and time or filename are partial and exclude image-only libraries. They trade more catalog space in a combined library for fast switching, especially when a single old video is surrounded by a million newer photos.

### Bound the cost of going back in time

[SQLite's scrolling-window example](https://www.sqlite.org/rowvalue.html) explains the linear cost of a deep offset. Flux sorts the timeline by capture time and ID, with a single index on library and time. ID is the implicit rowid suffix. A month jump supplies the initial time boundary. Ordinary pages in either direction have an exclusive cursor, with no large offsets. Counts by month and folder are maintained in the same transaction as each change.

A tuple comparison still performed poorly in a real SQLite plan when **every capture time was identical**. The first implementation took a median 40.16 ms for a deep 96-image page and executed 10,000,168 SQLite instructions in an isolated deep ID query. Flux now does up to two seeks. It first fills the page from the same timestamp using an ID range, then fills any remaining slots with other timestamps. The opposite-direction check uses indexed existence tests. A regression check caps the deep ID seek at 5,000 instructions.

A folder has entries only for its direct children. Numeric runs in filenames and paths get sortable keys. A search for a substring can be linear in the number of folders. It never walks image pixels or requires a full-text document for each photo. The search checks lowercased paths and is debounced by the client.

### Preserve arbitrary sorts in Folders, Wall and Gallery

In a time-ordered feed the next page has a known date and ID. Dragging the Wall scrollbar to a position in a colour-sorted collection gives only a rank. Guessing the date or sorting the visible page would give the wrong result. Flux handles these as two different queries over the same rows.

The [mixed browser](../crates/flux-catalog/src/photos/browse.rs) first restricts the media types, search terms, folder and Show filter, then uses an ordered index per media type. It merges IDs in SQLite and loads metadata only for the requested range. The secondary ID key breaks ties consistently. Duration sorts put timed videos first, followed by other clips and stills in filename order. The server uses the nearer end of the index for offset requests. This cuts the worst walk in half, but a jump to the middle still costs more than a jump to either edge. Searches and per-user watch filters can require a scan of catalog entries. Folder summaries provide child counts for the ordinary media filters without touching the source drive.

The [web browser](../web/src/api/media-list.ts) retains up to five 192-item pages. A jump requests its target range directly. If a scan or ongoing colour calculation shifts the boundary between adjacent pages, the client detects a count change or duplicate, then asks for the affected window in one consistent read. The [native client](../ios/FluxCore/LibraryListing.swift) uses three pages of 96. The viewer follows the same filters and ordering as the grid.

Colour is the only sort here that needs pixel data. It uses a [single on-demand worker](../crates/flux-server/src/photos/colour.rs) which pauses for playback and interactive image requests. Each batch stores up to 32 results. Stills use reduced images, and clips reuse the existing average colour of their artwork. [The sort key](../crates/flux-catalog/src/photos/colour.rs) places saturated colours around the hue circle, then neutrals from light to dark, followed by images with unknown colours. It doubles as a placeholder colour for the client. A missing drive can delay completion. This trades an initial pass over originals for a persistent local index without requiring every new library to pay that cost at import.

### Keep pixels off the hot path

The usual header read is 4 KiB, growing for larger metadata. For formats with metadata after compressed pixels, bounded seeking matters. On the synthetic camera samples a prefix-only implementation rejected a valid 4.6 MB WebP and a HEIC fallback read all 6.9 MB. The seekable reader skips over those payloads. Unusual HEIC layouts can still require a full-container read, serialized to limit memory.

The [libvips shrinking guide](https://github.com/libvips/libvips/wiki/HOWTO----Image-shrinking) describes resizing in the decoder before a final filter. Flux uses [reduced JPEG decoding](https://docs.rs/jpeg-decoder/latest/jpeg_decoder/struct.Decoder.html) for eligible grid tiles and a SIMD-capable resampler for the final size. It applies EXIF orientation to the reduced raster. HEIC container transforms are applied once by the decoder. The pure Rust codecs keep packaging portable. They have real limits, including slower decoding for progressive JPEG and WebP, incomplete format coverage and no fully color-managed HDR viewing.

A 384-pixel thumbnail and 2,048-pixel preview are JPEGs. Distinct, versioned URLs use private HTTP caching. The server coalesces simultaneous requests for one image, limits reads and decoding separately, and makes unusually large decodes reserve the full decode budget. The compressed input queue is bounded too. A larger preview has a separate entry in the request queue so an entire screen of thumbnails cannot get ahead of it.

The 16 MiB encoded memory cache uses LRU. A separate, approximately 1 GiB SQLite file uses FIFO eviction so a hit doesn't write a recency record. [SQLite's small-BLOB experiments](https://www.sqlite.org/fasterthanfs.html) are relevant to small JPEGs but sensitive to hardware, value sizes and cache state. This design principally limits file count and disk usage. It does not assume SQLite is always faster than loose files. At 16 KiB per thumbnail a million precomputed images would consume about 15.3 GiB even before filesystem overhead and viewer previews. Eviction means revisiting cold pictures can cause fresh decoding.

### Limit work in the clients

The normal timeline page has 96 records. The web app retains up to five pages per open list and computes geometry only for that window. It overscans a small number of rows, defers new image requests during fast scrolling and preserves an anchor as it drops pages. The month picker uses summary counts. Folder covers page separately. The web viewer uses a thumbnail immediately, then requests one larger preview. Keyboard and swipe navigation cross cursor boundaries. The native app uses three pages, a lazy grid and a bounded per-session image cache. On the web, the chosen media filter is in the address. A single bounded in-memory window keeps the selected clip in view when the player closes.

The server does not hold a transaction across user gestures. During a scan, a better camera date can move a picture across a cursor. The clients suppress duplicate IDs in their retained window. Refreshing rebuilds the view in its latest order.

## Reproducible tests

Run the [opt-in checks](../CONTRIBUTING.md#photo-tests) from the workspace root. Keep timing and correctness assertions separate. Hardware, disk sleep, antivirus, concurrent scans, OS file caching, client CPU and network latency can all change the numbers.

### Catalog stress

Measured in a Windows x86-64 release build on an Intel Core i9-13900K using Rust 1.99.1 and the bundled SQLite. The [million-row test](../crates/flux-catalog/tests/photos.rs) inserts 1,000,000 records in batches of 500, with 1,000 folders, one common timestamp and no media files. In a sequential run, the Photos case inserted and checkpointed in 8.96 s and occupied 210,132,992 bytes. The Photos & Videos case took 16.98 s and occupied 404,586,496 bytes. The larger catalog includes the indexes for alternate sort orders. Each timing pair below represents 100 timeline queries for a 96-record page. These numbers exclude HTTP, rendering and source filesystem operations.

| Location | Photos median | Photos p95 | Combined median | Combined p95 |
|---|---:|---:|---:|---:|
| First | 85.8 µs | 95.0 µs | 86.7 µs | 96.0 µs |
| Middle | 88.5 µs | 96.0 µs | 88.0 µs | 96.6 µs |
| Near end | 88.0 µs | 96.4 µs | 87.7 µs | 104.7 µs |
| Reverse | 81.2 µs | 96.6 µs | 79.6 µs | 89.0 µs |

Building the media indexes on the existing million-photo library took 3.87 s in one writer transaction. This is a one-time operation and excludes the subsequent directory scan for clips. A deep page with the Photos filter took 88.4 µs median on that upgraded catalog and 92.1 µs median on the catalog built for both types from the start.

The isolated deep ID seek took 494 SQLite virtual machine instructions in both cases. For a worst-case filter, the test then inserts one clip older than every photo. Requesting videos alone found it in 34.7 µs median and 42.1 µs p95. The isolated ID query used 21 instructions. Finding the single matching folder among 1,000 took 17 instructions. These step counts help detect accidental full scans even on machines with very different CPU or cache behavior. Differences of tens of microseconds between runs are common.

The same combined catalog also exercises arbitrary jumps in the mixed browser. Each cell below is the median of 20 queries for 96 entries, in milliseconds. All three offsets include both media types. The last column applies the Videos filter to find just the one clip. In this synthetic case the colour keys are unsampled and tied. It measures an ordered catalog read and excludes the cost of computing the colours.

| Sort | First | Offset 500,000 | Offset 990,000 | Videos only |
|---|---:|---:|---:|---:|
| Title A–Z | 0.168 | 32.32 | 0.584 | 0.043 |
| Newest | 0.128 | 19.87 | 0.506 | 0.041 |
| Colour | 0.138 | 23.30 | 0.612 | 0.042 |
| Longest | 0.192 | 15.97 | 0.322 | 0.057 |

The middle of the Title sort reached 34.47 ms at p95. Restricting it to Photos reduced the median to 15.74 ms by eliminating the merge. These numbers show why the browser prefetches nearby ranges, keeps only one range request active and reuses a window when changing views.

### Codec work

The [generator](../tools/corpus/gen-photo-samples.py) creates the same 4,032 × 3,024 gradient and noise field in six encodings. These figures used NumPy 1.23.5, Pillow 12.3.0 and pillow-heif 1.8.1. The [codec benchmark](../crates/flux-photo/tests/bench.rs) loads the input once, records bytes consumed by the header reader, then measures five independent decodes, resizes, orientation corrections and JPEG encodes per size. Values below are median CPU work measured by wall time with resident bytes. They exclude disk, client, queueing and cache costs.

| Source | Input bytes | Header bytes read | 384 px | 2,048 px |
|---|---:|---:|---:|---:|
| JPEG | 4,991,045 | 4,096 | 43 ms | 97 ms |
| Progressive JPEG | 4,458,228 | 4,096 | 175 ms | 214 ms |
| HEIC | 6,884,086 | 12,288 | 134 ms | 168 ms |
| PNG | 38,754,919 | 4,096 | 70 ms | 116 ms |
| TIFF | 36,578,506 | 4,096 | 25 ms | 64 ms |
| WebP | 4,613,872 | 4,256 | 344 ms | 387 ms |

The pixel payload, compression and metadata placement matter. An early general-purpose resampling implementation took about 200 ms for the JPEG viewer image here. Reduced JPEG decoding helps the smaller size substantially. Progressive JPEG and high-resolution WebP remain candidates for further codec work. Measurements on target hardware should precede any choice to add a native image processing dependency.

### Browser and network

The [Chrome test](../web/scripts/e2e-photos.mjs) exercises a release build of Flux on loopback. It populates 100 folders with 10,000 names using the 12.2 MP JPEG above. Each block of 5,000 names shares ten dated files through hard links. This deliberately reuses OS-cached source data. It measures a large grid with real decoding costs. It cannot predict the seek time of thousands of different originals on a hard drive.

Navigation starts after the scan with background jobs disabled. Each cold run uses a new headless Chrome profile and an empty server rendition cache. The warm run revisits the library in that profile. At 1,440 × 900 the test waits for the first tile, each visible tile and finally every mounted tile to report a nonzero natural image width. The timing includes the web app and HTTP requests. The latency run adds 80 ms with the Chrome DevTools Protocol and leaves bandwidth unrestricted. Each value is the median of three independent runs on the same machine as the catalog test.

| Network | Cache | First tile | Visible tiles | Including overscan | Thumbnail transfer |
|---|---|---:|---:|---:|---:|
| Loopback | Cold | 815 ms | 1,014 ms | 1,017 ms | 680,365 B |
| Loopback | Warm | 69 ms | 72 ms | 74 ms | 0 B |
| 80 ms added | Cold | 829 ms | 1,665 ms | 1,667 ms | 680,365 B |
| 80 ms added | Warm | 332 ms | 335 ms | 338 ms | 0 B |

Across the three runs, a cold viewport filled in 925–1,431 ms locally and 1,590–1,728 ms with extra latency. The first thumbnail request started 8–24 ms after the timeline response on loopback. An early build took 468 ms between the page response and the first thumbnail request on one visit. The client now mounts the photo module as soon as the import resolves and measures the grid before paint.

The initial grid requested a single timeline page and 49 thumbnails. It fetched no video item list, originals or large previews. The dense 4K layout mounted 154 tiles.

At 390 × 844 the test added two movies in different folders, both older than all 10,000 photos, and switched the full library to **Photos & Videos**. After clicking **Videos**, the two tiles and the count appeared in a median of 97 ms locally (77–112 ms) and 248 ms with the extra latency (247–250 ms). Each switch used one filtered page and one month summary. The matching folder list contained precisely those two folders. These timings do not include video startup.

The first tile column times the upper-left image, including browser startup work after navigation. On loopback, the earliest thumbnail response arrived at 327 ms median. In a separate diagnostic, a fresh headless Chrome process received the upper-left response at 225 ms but an animation-frame callback first observed a nonzero image width at 793 ms. No long JavaScript task was reported during that load. The next 23 page loads in isolated contexts in the same process showed just 3–18 ms between that response and observation. This experiment cannot identify which part of Chrome startup caused the difference. It does show why server latency alone understates the wait on a new client.

The diagnostic used 24 separate hundred-picture libraries and repeated each of four settings six times. Assigning [high fetch priority](https://web.dev/articles/fetch-priority) to the first two images gave mixed results. From the timeline response to a filled viewport, median time changed from 670 to 645 ms locally and from 933 to 946 ms with extra latency. The first load belonged to the default group. This small test did not show a consistent advantage, so grid images keep the default priority. The viewer preview still gets high priority.

The [plain HTTP listener](../crates/flux-net/src/serve.rs) uses HTTP/1.1. A cold grid needs multiple requests per connection. [MDN discusses the per-origin connection limits](https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/Connection_management_in_HTTP_1.x) and [Memories recommends HTTP/2 or HTTP/3](https://memories.gallery/troubleshooting/) for remote browsing. When tuning for a WAN, measure latency, throughput and TLS termination separately. The loopback tests here did not benchmark a multiplexed connection.
