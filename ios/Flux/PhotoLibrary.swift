import SwiftUI

private typealias Direction = PhotoWindow.Direction

private enum PhotoRequest: Hashable {
    case jump(Int?)
    case extend(Direction)
}

private struct TimelineTask<Value: Equatable>: Equatable {
    let media: PhotoFilter
    let value: Value
}

private struct MediaPicker: View {
    @Binding var media: PhotoFilter

    var body: some View {
        Picker("Media type", selection: $media) {
            Text("All").tag(PhotoFilter.all)
            Text("Photos").tag(PhotoFilter.photos)
            Text("Videos").tag(PhotoFilter.videos)
        }
        .pickerStyle(.segmented)
        .padding(.horizontal)
        .padding(.vertical, 6)
        .background(.regularMaterial)
    }
}

private enum CameraMode: Hashable { case folders, gallery, timeline }

private struct CameraPath: Hashable {
    let folder: String
}

struct PhotoLibraryPage: View {
    let library: Library
    @State private var media: PhotoFilter = .all
    @State private var mode: CameraMode = .folders
    @State private var sort = CameraSort.title
    @State private var show = CameraShow.all

    // A video-only Show choice cannot match Photos. Reset it in the same
    // update, including when the picker belongs to a pushed subfolder.
    private var selection: Binding<PhotoFilter> {
        Binding(get: { media }, set: { value in
            if value == .photos && show.requiresVideo { show = .all }
            media = value
        })
    }

    var body: some View {
        if library.combinesMedia {
            VStack(spacing: 0) {
                Picker("View", selection: $mode) {
                    Text("Folders").tag(CameraMode.folders)
                    Text("Gallery").tag(CameraMode.gallery)
                    Text("Timeline").tag(CameraMode.timeline)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal)
                .padding(.top, 6)

                if mode == .timeline {
                    PhotoGrid(library: library, media: selection)
                } else {
                    browser(folder: mode == .folders ? "" : nil)
                }
            }
            .background(Color.canvas)
            .navigationDestination(for: CameraPath.self) { path in
                browser(folder: path.folder)
            }
        } else {
            PhotoGrid(library: library, media: $media)
        }
    }

    private func browser(folder: String?) -> some View {
        CameraBrowser(library: library, folder: folder, media: selection, sort: $sort, show: $show)
    }
}

private extension CameraShow {
    var requiresVideo: Bool { self == .progress || self == .unwatched || self == .hdr }

    var label: String {
        switch self {
        case .all: "All"
        case .unwatched: "Unwatched"
        case .progress: "In Progress"
        case .new: "New"
        case .uhd: "4K"
        case .hdr: "HDR"
        }
    }
}

private extension CameraSort {
    var label: String {
        switch self {
        case .title: "Title A–Z"
        case .titleDescending: "Title Z–A"
        case .newest: "Newest"
        case .oldest: "Oldest"
        case .added: "Recently Added"
        case .longest: "Longest"
        case .shortest: "Shortest"
        case .colour: "Colour"
        }
    }
}

private struct CameraBrowser: View {
    let library: Library
    let folder: String?
    @Binding var media: PhotoFilter
    @Binding var sort: CameraSort
    @Binding var show: CameraShow
    @State private var search = ""
    @State private var submitted = ""

    var body: some View {
        let query = CameraQuery(folder: folder, sort: sort, show: show, search: submitted)
        PhotoGrid(library: library, media: $media, browser: query)
            .id(query)
            .searchable(text: $search, prompt: "Filter by name or year")
            .task(id: search) {
                let term = search.trimmingCharacters(in: .whitespacesAndNewlines)
                if !term.isEmpty { try? await Task.sleep(for: .milliseconds(180)) }
                if !Task.isCancelled { submitted = term }
            }
            .toolbar {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Menu {
                        Picker("Show", selection: $show) {
                            ForEach(CameraShow.allCases, id: \.self) { choice in
                                if media != .photos || !choice.requiresVideo {
                                    Text(choice.label).tag(choice)
                                }
                            }
                        }
                    } label: {
                        let icon = "line.3.horizontal.decrease.circle"
                        Label("Filter", systemImage: show == .all ? icon : icon + ".fill")
                    }
                    .accessibilityValue(show.label)
                    Menu {
                        Picker("Sort by", selection: $sort) {
                            ForEach(CameraSort.allCases, id: \.self) { choice in
                                Text(choice.label).tag(choice)
                            }
                        }
                    } label: {
                        Label("Sort", systemImage: "arrow.up.arrow.down")
                    }
                    .accessibilityValue(sort.label)
                }
            }
    }
}

private struct PhotoGrid: View {
    @Environment(FluxSession.self) private var session
    let library: Library
    @Binding var media: PhotoFilter
    var folder: PhotoFolder? = nil
    var browser: CameraQuery? = nil
    @State private var directory: CameraDirectory?
    @State private var colourPending = 0
    @State private var colourPaused = false
    @State private var displayed: PhotoFilter?
    @State private var playing: TimelineVideo?
    @State private var window = PhotoWindow()
    @State private var months: [PhotoMonth] = []
    @State private var top: Int64?
    @State private var selected: Photo?
    @State private var pending: PhotoRequest? = .jump(nil)
    @State private var failure: (request: PhotoRequest, error: Error)?
    @State private var dense = false
    @State private var token = UUID()

    private var noun: String {
        library.combinesMedia ? (media == .all ? "items" : media.rawValue) : "photos"
    }

    var body: some View {
        ScrollView {
            if displayed == media { browserHeader }
            if window.photos.isEmpty || displayed != media {
                if let failure, displayed == media {
                    FailureView(error: failure.error) { pending = failure.request }
                        .containerRelativeFrame(.vertical)
                } else if pending != nil || displayed != media {
                    ProgressView().containerRelativeFrame(.vertical)
                } else if directory?.folders.isEmpty != false {
                    ContentUnavailableView("No \(noun) here", systemImage: "photo",
                                           description: Text(browser == nil ? "Pull to refresh after the server scans this folder."
                                                             : "Check your search and filters, or pull to refresh."))
                        .containerRelativeFrame(.vertical)
                }
            } else {
                edge(.newer)
                LazyVGrid(columns: [GridItem(.adaptive(minimum: dense ? 72 : 112), spacing: 3)], spacing: 3) {
                    ForEach(window.photos) { photo in
                        Button {
                            if let clip = photo.video, photo.available {
                                playing = clip
                            } else {
                                selected = photo
                            }
                        } label: {
                            Color.panel.aspectRatio(1, contentMode: .fit)
                                .overlay { PhotoImage(photo: photo, size: .thumb) }
                                .clipped()
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("\(photo.video == nil ? "Photo" : "Video"), \(photo.name), \(photo.dateLabel)")
                    }
                }
                .scrollTargetLayout()
                .padding(.horizontal, 3)
                edge(.older)
            }
        }
        .background(Color.canvas)
        .safeAreaInset(edge: .top, spacing: 0) {
            if library.combinesMedia { MediaPicker(media: $media) }
        }
        .scrollPosition(id: $top, anchor: .top)
        .onChange(of: top) { old, new in
            // Prefetch in the direction of travel. The other edge remains
            // an explicit button when landing in the middle of a timeline.
            guard selected == nil, pending == nil, failure == nil,
                  let i = window.photos.firstIndex(where: { $0.id == old }),
                  let j = window.photos.firstIndex(where: { $0.id == new }) else { return }
            if j > i, j >= window.photos.count - 20, window.older != nil {
                pending = .extend(.older)
            } else if j < i, j < 12, window.newer != nil {
                pending = .extend(.newer)
            }
        }
        .safeAreaInset(edge: .bottom) {
            if let failure, !window.photos.isEmpty {
                Button("Couldn’t load \(noun). Retry") { pending = failure.request }
                    .padding().background(.regularMaterial, in: Capsule())
            }
        }
        .navigationTitle(directory?.at.name ?? folder?.name ?? library.name)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if folder == nil && browser == nil {
                    NavigationLink { PhotoFolders(library: library, media: $media) } label: {
                        Label("Browse folders", systemImage: "folder")
                    }
                    Menu {
                        Button("Most recent") { pending = .jump(nil) }
                        ForEach(months) { month in
                            Button("\(month.label) · \(month.count.formatted())") {
                                pending = .jump(month.month)
                            }
                        }
                    } label: {
                        Label("Jump to month", systemImage: "calendar")
                    }
                }
                Button {
                    dense.toggle()
                } label: {
                    Label(dense ? "Larger tiles" : "Smaller tiles",
                          systemImage: dense ? "square.grid.2x2" : "square.grid.3x3")
                }
            }
        }
        .refreshable { await load(.jump(nil)) }
        .task(id: TimelineTask(media: media, value: pending)) {
            if displayed != media {
                top = nil
                months = []
                directory = nil
                colourPending = 0
                window = PhotoWindow()
                await load(.jump(nil))
            } else if let pending {
                await load(pending)
            }
        }
        .fullScreenCover(item: $playing) { TimelinePlayer(clip: $0) }
        .fullScreenCover(item: $selected) { photo in
            PhotoViewer(libraryID: library.id, folderID: folder?.id, media: media,
                        browser: browser, window: $window, top: $top, initial: photo)
        }
    }

    @ViewBuilder
    private var browserHeader: some View {
        if colourPending > 0 {
            if colourPaused {
                Text("Colour indexing is paused on the server.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .padding()
            } else {
                Button {
                    pending = .jump(nil)
                } label: {
                    Label("Refresh colours · \(colourPending.formatted()) remaining at last check",
                          systemImage: "arrow.clockwise")
                        .font(.footnote)
                        .frame(minHeight: 44)
                }
                .disabled(pending != nil)
            }
        }
        if let directory, !directory.folders.isEmpty {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 150), spacing: 12)], spacing: 12) {
                ForEach(directory.folders) { child in
                    NavigationLink(value: CameraPath(folder: child.folder)) {
                        HStack(spacing: 10) {
                            Image(systemName: "folder.fill").font(.title2).foregroundStyle(.tint)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(child.name).font(.headline).lineLimit(2).truncationMode(.middle)
                                Text("\(child.itemCount.formatted()) \(child.itemCount == 1 ? String(noun.dropLast()) : noun)")
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer(minLength: 0)
                        }
                        .frame(minHeight: 48)
                        .padding(10)
                        .background(Color.panel, in: RoundedRectangle(cornerRadius: 12))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(12)
        }
    }

    @ViewBuilder
    private func edge(_ direction: Direction) -> some View {
        if window.cursor(direction) != nil {
            if pending == .extend(direction) {
                ProgressView().frame(height: 44)
            } else {
                Button(direction == .older ? "More \(noun)" : "Previous \(noun)") {
                    pending = .extend(direction)
                }
                .frame(minHeight: 44)
                .disabled(pending != nil)
            }
        }
    }

    @MainActor
    private func load(_ request: PhotoRequest) async {
        let current = UUID()
        let filter = media
        token = current
        failure = nil
        do {
            switch request {
            case .jump(let month):
                if let browser {
                    let page = try await session.api.cameraPage(libraryID: library.id, query: browser, media: filter)
                    guard !Task.isCancelled, current == token, media == filter else { return }
                    directory = page.directory
                    colourPending = page.colourPending ?? 0
                    colourPaused = page.colourPaused ?? false
                    window.load(page.windowPage)
                    // Leave the folder list or colour status in view on arrival.
                    top = directory?.folders.isEmpty == false || colourPending > 0 ? nil : page.items.first?.id
                } else {
                    let (buckets, page) = try await session.api.photoLanding(
                        libraryID: library.id, folder: folder?.id, month: month, media: filter)
                    guard !Task.isCancelled, current == token, media == filter else { return }
                    months = buckets
                    window.load(page)
                    top = page.photos.first?.id
                }
            case .extend(let direction):
                if let cursor = window.cursor(direction) {
                    let page = try await session.api.photoExtension(
                        libraryID: library.id, folderID: folder?.id, query: browser, media: filter, cursor: cursor)
                    guard !Task.isCancelled, current == token, media == filter else { return }
                    window.load(page, extending: direction)
                }
            }
        } catch {
            guard !Task.isCancelled, current == token, media == filter else { return }
            if case FluxError.http(400, _) = error {
                failure = (.jump(nil), error)
            } else {
                failure = (request, error)
            }
        }
        displayed = filter
        pending = nil
    }
}

/// The folder list is independently paged. Searching never loads the
/// library's photos or even all of its cover images.
private struct PhotoFolders: View {
    private struct Query: Equatable {
        var search = ""
        var cursor: String?
        var retry = 0
    }
    @Environment(FluxSession.self) private var session
    let library: Library
    @Binding var media: PhotoFilter
    @State private var displayed: PhotoFilter?
    @State private var query = Query()
    @State private var page: PhotoFolderPage?
    @State private var failure: Error?
    @State private var loading = true

    var body: some View {
        Group {
            if let failure {
                FailureView(error: failure) {
                    if case FluxError.http(400, _) = failure { query.cursor = nil }
                    query.retry += 1
                }
            } else if let page, !page.folders.isEmpty {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 145), spacing: 12)], spacing: 18) {
                        ForEach(page.folders) { folder in
                            NavigationLink {
                                PhotoGrid(library: library, media: $media, folder: folder)
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    Color.panel.aspectRatio(1, contentMode: .fit)
                                        .overlay { PhotoImage(photo: folder.cover, size: .thumb) }
                                        .clipShape(RoundedRectangle(cornerRadius: 12))
                                    Text(folder.name).font(.headline).lineLimit(1)
                                    Text("\(folder.count.formatted()) · \(folder.path)")
                                        .font(.caption)
                                        .lineLimit(1)
                                        .truncationMode(.middle)
                                        .foregroundStyle(.secondary)
                                }
                                .accessibilityElement(children: .combine)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding()
                }
                .id(page.folders.first?.id)
                .safeAreaInset(edge: .bottom) {
                    if page.previous != nil || page.next != nil {
                        HStack {
                            Button("Previous") { query.cursor = page.previous }
                                .disabled(page.previous == nil || loading)
                            Spacer()
                            Button("Next") { query.cursor = page.next }
                                .disabled(page.next == nil || loading)
                        }
                        .padding()
                        .background(.regularMaterial)
                    }
                }
            } else if !loading {
                ContentUnavailableView("No matching folders", systemImage: "folder")
            } else {
                // Keep the task and progress overlay mounted on first load.
                Color.clear
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .overlay { if loading { ProgressView() } }
        .background(Color.canvas)
        .safeAreaInset(edge: .top, spacing: 0) {
            if library.combinesMedia { MediaPicker(media: $media) }
        }
        .navigationTitle("Folders")
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: Binding(get: { query.search }, set: { query = Query(search: $0) }),
                    prompt: "Find a folder")
        .task(id: TimelineTask(media: media, value: query)) {
            if displayed != media {
                page = nil
                displayed = media
                if query.cursor != nil {
                    query.cursor = nil
                    return
                }
            }
            failure = nil
            loading = true
            do {
                if !query.search.isEmpty && query.cursor == nil { try await Task.sleep(for: .milliseconds(200)) }
                let result = try await session.api.photoFolders(libraryID: library.id,
                                                               search: query.search, cursor: query.cursor, media: media)
                guard !Task.isCancelled else { return }
                page = result
            } catch {
                guard !Task.isCancelled else { return }
                failure = error
            }
            loading = false
        }
    }
}

private struct PhotoImage: View {
    @Environment(FluxSession.self) private var session
    let photo: Photo
    let size: FluxAPI.PhotoSize
    var onLoad: ((CGSize) -> Void)? = nil
    @State private var loaded: UIImage?
    @State private var failed = false

    var body: some View {
        GeometryReader { frame in
            ZStack {
                if let loaded {
                    Image(uiImage: loaded)
                        .resizable()
                        .aspectRatio(contentMode: size == .thumb ? .fill : .fit)
                        .frame(width: frame.size.width, height: frame.size.height)
                } else if photo.video != nil {
                    VStack(spacing: 6) {
                        Image(systemName: "film")
                        Text(photo.name).font(.caption).lineLimit(1).truncationMode(.middle)
                    }
                    .foregroundStyle(.secondary)
                    .padding(6)
                } else if failed {
                    Label(photo.available ? "Unavailable" : "Offline", systemImage: "photo")
                        .font(.caption).foregroundStyle(.secondary)
                } else if size == .preview {
                    ProgressView().tint(.white)
                }
            }
            .frame(width: frame.size.width, height: frame.size.height)
            .overlay(alignment: .bottom) {
                if size == .preview, failed, loaded != nil {
                    Text("Preview unavailable. Showing thumbnail.")
                        .font(.caption)
                        .foregroundStyle(.white)
                        .padding(8)
                        .background(.black.opacity(0.65), in: Capsule())
                        .padding(.bottom, 84)
                }
            }
            .overlay(alignment: .topTrailing) {
                if size == .thumb, let video = photo.video {
                    HStack(spacing: 3) {
                        Image(systemName: "play.fill")
                        Text(photo.available ? video.durationMs.map(MediaTime.clock) ?? "Video" : "Offline")
                            .monospacedDigit()
                    }
                    .font(.caption2.bold())
                    .foregroundStyle(.white)
                    .padding(.horizontal, 7).padding(.vertical, 4)
                    .background(.black.opacity(0.65), in: Capsule())
                    .padding(4)
                }
            }
        }
        .task(id: photo) {
            failed = false
            loaded = nil
            do {
                if size == .preview, let thumb = try? session.api.photoURL(photo, size: .thumb),
                   let cached = await session.artwork.cachedImage(at: thumb), !Task.isCancelled {
                    loaded = cached
                    onLoad?(cached.size)
                }
                let url = try session.api.photoURL(photo, size: size)
                let image = try await session.artwork.image(at: url, width: size == .thumb ? 384 : 2048)
                if !Task.isCancelled {
                    loaded = image
                    onLoad?(image.size)
                }
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
        .onDisappear { loaded = nil }
    }
}

/// Load the item only after a tap. The same player handles direct play,
/// HLS, track choices, progress and resuming as elsewhere in the app.
private struct TimelinePlayer: View {
    @Environment(FluxSession.self) private var session
    @Environment(\.dismiss) private var dismiss
    let clip: TimelineVideo
    @State private var request: PlaybackRequest?
    @State private var failure: Error?
    @State private var attempt = 0

    var body: some View {
        Group {
            if let request {
                PlayerScreen(api: session.api, request: request)
                    .onDisappear { session.watchStateChanged(request.item) }
            } else {
                VStack {
                    HStack {
                        Button("Close", systemImage: "xmark") { dismiss() }.padding()
                        Spacer()
                    }
                    Spacer()
                    if let failure {
                        FailureView(error: failure) { attempt += 1 }
                    } else {
                        ProgressView()
                    }
                    Spacer()
                }
            }
        }
        .task(id: attempt) {
            guard request == nil else { return }
            failure = nil
            do {
                let item = try await session.api.item(clip.itemId)
                if !Task.isCancelled { request = PlaybackRequest(item: item) }
            } catch {
                if !Task.isCancelled { failure = error }
            }
        }
    }
}

private struct PhotoViewer: View {
    @Environment(FluxSession.self) private var session
    @Environment(\.dismiss) private var dismiss
    let libraryID: Int64
    let folderID: Int64?
    let media: PhotoFilter
    let browser: CameraQuery?
    @State private var playing: TimelineVideo?
    @Binding var window: PhotoWindow
    @Binding var top: Int64?
    @State private var photo: Photo
    @State private var pending: Direction?
    @State private var failed = false
    @State private var details = false
    @State private var zoom = false
    @State private var displayedSize = CGSize.zero
    @State private var offset: CGSize = .zero
    @GestureState private var drag: CGSize = .zero

    init(libraryID: Int64, folderID: Int64?, media: PhotoFilter, browser: CameraQuery?,
         window: Binding<PhotoWindow>, top: Binding<Int64?>, initial: Photo) {
        self.libraryID = libraryID
        self.folderID = folderID
        self.media = media
        self.browser = browser
        _window = window
        _top = top
        _photo = State(initialValue: initial)
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            GeometryReader { frame in
                PhotoImage(photo: photo, size: .preview, onLoad: { displayedSize = $0 })
                    .id(photo.id)
                    .scaleEffect(zoom ? 2 : 1)
                    .offset(zoom ? limit(CGSize(width: offset.width + drag.width,
                                              height: offset.height + drag.height), in: frame.size) : .zero)
                    .frame(width: frame.size.width, height: frame.size.height)
                    .contentShape(Rectangle())
                    .onTapGesture(count: 2) { toggleZoom() }
                    .gesture(DragGesture(minimumDistance: 15)
                        .updating($drag) { value, state, _ in state = value.translation }
                        .onEnded { value in
                            let delta = value.translation
                            if zoom {
                                offset = limit(CGSize(width: offset.width + delta.width,
                                                      height: offset.height + delta.height), in: frame.size)
                            } else if abs(delta.width) > max(50, abs(delta.height) * 1.5) {
                                move(delta.width < 0 ? .older : .newer)
                            } else if delta.height > 120 {
                                dismiss()
                            }
                        })
            }
            if let video = photo.video {
                Button {
                    playing = video
                } label: {
                    Label(photo.available ? "Play video" : "Offline", systemImage: "play.fill")
                        .padding().background(.black.opacity(0.65), in: Capsule())
                }
                .foregroundStyle(.white)
                .disabled(!photo.available)
            }
            VStack(spacing: 12) {
                HStack {
                    Button("Close", systemImage: "xmark") { dismiss() }
                    Spacer()
                    Text(photo.name).font(.headline).lineLimit(1).truncationMode(.middle)
                    Spacer()
                    Button("Details", systemImage: details ? "info.circle.fill" : "info.circle") {
                        details.toggle()
                    }
                }
                Spacer()
                if pending != nil { ProgressView() }
                if failed { Text("Couldn’t load more items. Try again.").font(.callout) }
                if details {
                    VStack(spacing: 5) {
                        Text(photo.dateLabel).font(.headline)
                        if photo.metadataPending {
                            Text("Checking camera date and dimensions…")
                        } else {
                            Text(photo.video?.fromContainer == true ? "Movie creation time · UTC" : photo.fromExif ? "Camera time" : "File modified · UTC")
                            Text(photo.fileDetails)
                        }
                    }
                    .font(.subheadline)
                    .padding()
                    .background(.thinMaterial, in: RoundedRectangle(cornerRadius: 16))
                }
                HStack(spacing: 32) {
                    Button("Previous item", systemImage: "chevron.left") { move(.newer) }
                        .disabled(!canMove(.newer))
                    if photo.video == nil {
                        Button(zoom ? "Zoom out" : "Zoom in", systemImage: zoom ? "minus.magnifyingglass" : "plus.magnifyingglass") {
                            toggleZoom()
                        }
                    }
                    Button("Next item", systemImage: "chevron.right") { move(.older) }
                        .disabled(!canMove(.older))
                }
            }
            .padding()
            .labelStyle(.iconOnly)
            .buttonStyle(.bordered)
            .buttonBorderShape(.circle)
            .controlSize(.large)
            .tint(.white)
            .shadow(radius: 3)
        }
        .preferredColorScheme(.dark)
        .task(id: pending) {
            if let pending { await extend(pending) }
        }
        .fullScreenCover(item: $playing) { TimelinePlayer(clip: $0) }
        .onDisappear { top = photo.id }
    }

    private func limit(_ delta: CGSize, in size: CGSize) -> CGSize {
        guard displayedSize.width > 0 && displayedSize.height > 0 else { return .zero }
        let scale = min(size.width / displayedSize.width, size.height / displayedSize.height)
        let x = max(0, displayedSize.width * scale - size.width / 2)
        let y = max(0, displayedSize.height * scale - size.height / 2)
        return CGSize(width: min(x, max(-x, delta.width)), height: min(y, max(-y, delta.height)))
    }

    private func toggleZoom() {
        guard photo.video == nil else { return }
        offset = .zero
        zoom.toggle()
    }

    private func canMove(_ direction: Direction) -> Bool {
        pending == nil && (window.adjacent(to: photo.id, direction) != nil || window.cursor(direction) != nil)
    }

    private func move(_ direction: Direction) {
        guard canMove(direction) else { return }
        failed = false
        if let next = window.adjacent(to: photo.id, direction) {
            photo = next
            zoom = false
        } else {
            pending = direction
        }
    }

    @MainActor
    private func extend(_ direction: Direction) async {
        defer { pending = nil }
        guard let cursor = window.cursor(direction) else { return }
        do {
            let page = try await session.api.photoExtension(
                libraryID: libraryID, folderID: folderID, query: browser, media: media, cursor: cursor)
            guard !Task.isCancelled, cursor == window.cursor(direction) else { return }
            window.load(page, extending: direction)
            if let next = window.adjacent(to: photo.id, direction) {
                photo = next
                zoom = false
            }
        } catch {
            if !Task.isCancelled { failed = true }
        }
    }
}
