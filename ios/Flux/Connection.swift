import Security
import SwiftUI
import UIKit

private extension SavedServer {
    static var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: Bundle.main.bundleIdentifier ?? "dev.vibecook.Flux",
         kSecAttrAccount as String: "connected-server"]
    }

    struct StorageError: LocalizedError {
        var errorDescription: String? {
            "Couldn’t access the saved server. Unlock this device and try again."
        }
    }

    static func read() throws -> SavedServer? {
        var request = query
        request[kSecReturnData as String] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data else { throw StorageError() }
        return try JSONDecoder().decode(Self.self, from: data)
    }

    func save() throws {
        let values: [String: Any] = [
            kSecValueData as String: try JSONEncoder().encode(self),
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        ]
        var status = SecItemUpdate(Self.query as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            let request = Self.query.merging(values) { _, new in new }
            status = SecItemAdd(request as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw StorageError() }
    }

    static func remove() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw StorageError() }
    }
}

private struct ConnectionConfirmation {
    let plan: ConnectionPlan
    let info: ServerInfo

    var action: String {
        if plan.claimToken(for: info) != nil { return "Claim link and connect" }
        if plan.target.token != nil, let user = info.you { return "Connect as \(user.role)" }
        return "Switch servers"
    }

    var explanation: String {
        var notes = ["Connect to \(plan.target.baseURL.absoluteString)?"]
        if plan.target.token != nil {
            if let user = info.you {
                notes.append("Flux already recognizes you as \(user.role). Your role will stay the same and the link will remain unused.")
            } else {
                notes.append("Claiming this one-time link saves a device key in Keychain.")
                if plan.target.baseURL.scheme == "http" {
                    notes.append("HTTP sends the link token and device key without encryption.")
                }
            }
        }
        for origin in plan.displacedOrigins {
            notes.append("This will forget the device key for \(origin.absoluteString). You’ll need a new link to pair again.")
        }
        return notes.joined(separator: "\n\n")
    }
}

struct ConnectScreen: View {
    let connected: (FluxSession) -> Void
    @State private var address = ""
    @State private var saved: SavedServer?
    @State private var pendingSave: SavedServer?
    @State private var link: ServerAddress?
    @State private var message: String?
    @State private var connecting = false
    @State private var restoring = true
    @State private var restoreTask: Task<Void, Never>?
    @State private var confirmation: ConnectionConfirmation?
    @State private var confirmForget = false
    @FocusState private var editing: Bool

    var body: some View {
        ZStack {
            Color.canvas.ignoresSafeArea()
            if restoring {
                VStack(spacing: 26) {
                    FluxMark().frame(width: 58, height: 44)
                    ProgressView().accessibilityLabel("Connecting to Flux")
                    if restoreTask != nil {
                        Button("Cancel") { restoreTask?.cancel() }
                    }
                }
            } else {
                GeometryReader { frame in
                    ScrollView {
                        connectionForm
                            .padding(24)
                            .frame(maxWidth: 510)
                            .frame(maxWidth: .infinity, minHeight: frame.size.height)
                    }
                    .scrollDismissesKeyboard(.interactively)
                }
            }
        }
        .task { await restore() }
        .onDisappear { restoreTask?.cancel() }
        .alert("Confirm connection", isPresented: Binding(
            get: { confirmation != nil },
            set: { if !$0 { confirmation = nil } }
        ), presenting: confirmation) { request in
            Button("Cancel", role: .cancel) {}
            Button(request.action, role: request.plan.displacedOrigins.isEmpty ? nil : .destructive) {
                Task { await connect(request.plan.target, approved: request) }
            }
        } message: { request in
            Text(request.explanation)
        }
    }

    private var connectionForm: some View {
        VStack(alignment: .leading, spacing: 24) {
            ConnectionArt().frame(height: editing ? 80 : 170)
            VStack(alignment: .leading, spacing: 8) {
                Text("Connect to flux").font(.largeTitle.bold())
                Text("Enter your server address or paste a one-time owner link.")
                    .foregroundStyle(.secondary)
            }
            VStack(alignment: .leading, spacing: 12) {
                addressField
                if let message {
                    Text(message).foregroundStyle(.orange).font(.callout)
                }
                Button(action: submit) {
                    HStack {
                        if connecting {
                            ProgressView().tint(Color.canvas)
                            Text("Connecting…")
                        } else {
                            Text(link == nil ? "Connect" : "Review link")
                            Image(systemName: "arrow.right")
                        }
                    }
                    .frame(maxWidth: .infinity, minHeight: 36)
                    .font(.headline)
                }
                .buttonStyle(.borderedProminent)
                .foregroundStyle(Color.canvas)
                .disabled(address.isEmpty || connecting)
            }
            Text("Use the same local network as your server, or connect through Tailscale. Use HTTPS outside your trusted network.")
                .foregroundStyle(.secondary).font(.footnote)
            if saved != nil || pendingSave != nil {
                Button("Forget saved server", role: .destructive) {
                    confirmForget = true
                }
                .disabled(connecting)
                .confirmationDialog("Forget this server and its device key?", isPresented: $confirmForget, titleVisibility: .visible) {
                    Button("Forget server", role: .destructive) {
                        do {
                            try SavedServer.remove()
                            saved = nil
                            pendingSave = nil
                            address = ""
                            link = nil
                            message = nil
                        } catch { message = error.localizedDescription }
                    }
                } message: {
                    Text("If this device was paired, you’ll need a new owner link to pair it again.")
                }
            }
        }
    }

    private var addressField: some View {
        HStack {
            Image(systemName: link == nil ? "server.rack" : "key.fill")
                .foregroundStyle(Color.flux)
            TextField("http://192.168.1.20:8097", text: $address)
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .focused($editing)
                .privacySensitive()
                .accessibilityLabel("Server address or owner link")
                .submitLabel(.go)
                .onSubmit { submit() }
                .onChange(of: address) { _, value in
                    message = nil
                    if let target = try? ServerAddress(value), target.token != nil {
                        link = target
                        address = target.baseURL.absoluteString
                    } else if value != link?.baseURL.absoluteString {
                        link = nil
                    }
                }
            if !address.isEmpty {
                Button {
                    address = ""
                    link = nil
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .foregroundStyle(.secondary)
                        .frame(width: 44, height: 44)
                }
                .accessibilityLabel("Clear address")
            }
        }
        .frame(minHeight: 44)
        .padding(.leading, 16).padding(.trailing, 6).padding(.vertical, 6)
        .background(.white.opacity(0.07), in: RoundedRectangle(cornerRadius: 15))
        .disabled(connecting)
    }

    @MainActor private func restore() async {
        defer { restoring = false }
        do {
            saved = try SavedServer.read()
            if let saved {
                address = saved.origin.absoluteString
                let target = try ServerAddress(address)
                let task = Task { await connect(target) }
                restoreTask = task
                await task.value
                restoreTask = nil
            }
        } catch { message = error.localizedDescription }
    }

    private func submit() {
        guard !connecting else { return }
        editing = false
        do {
            let target: ServerAddress
            if let link, link.baseURL.absoluteString == address {
                target = link
            } else {
                target = try ServerAddress(address)
            }
            Task { await connect(target) }
        } catch { message = error.localizedDescription }
    }

    @MainActor private func connect(_ target: ServerAddress, approved: ConnectionConfirmation? = nil) async {
        guard !connecting else { return }
        connecting = true
        defer { connecting = false }
        message = nil
        do {
            // Recheck Keychain after a failed restore and before accepting
            // a prompt. Never overwrite an unread or newly changed pairing.
            saved = try SavedServer.read()
            let plan = ConnectionPlan(target: target, saved: saved, pending: pendingSave)
            let origin = target.baseURL
            var key = plan.key
            var api = FluxAPI(baseURL: origin, deviceKey: key)
            var info: ServerInfo
            if let approved, approved.plan == plan {
                info = approved.info
            } else {
                info = try await api.server()
                try Task.checkCancellation()
                if plan.requiresConfirmation {
                    confirmation = ConnectionConfirmation(plan: plan, info: info)
                    return
                }
            }
            try Task.checkCancellation()
            let token = plan.claimToken(for: info)
            if let token {
                let name = UIDevice.current.userInterfaceIdiom == .pad ? "Flux on iPad" : "Flux on iPhone"
                key = try await api.claim(token: token, name: name)
                // The link has been consumed. If Keychain is temporarily
                // locked, retry with this device key on the next attempt.
                pendingSave = SavedServer(origin: origin, key: key)
                api = FluxAPI(baseURL: origin, deviceKey: key)
                link = nil
            }
            let server = SavedServer(origin: origin, key: key)
            if saved != server {
                try server.save()
                saved = server
            }
            pendingSave = nil
            if token != nil { info = try await api.server() }
            try Task.checkCancellation()
            connected(FluxSession(api: api, info: info))
        } catch {
            if !Task.isCancelled { message = error.localizedDescription }
        }
    }
}

struct ServerScreen: View {
    @Environment(FluxSession.self) private var session
    let disconnect: () -> Void
    @State private var confirming = false
    @State private var error: String?

    var body: some View {
        List {
            Section {
                HStack(spacing: 16) {
                    FluxMark().frame(width: 42, height: 32)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(session.info.name).font(.headline)
                        Text(session.api.baseURL.absoluteString)
                            .font(.subheadline).foregroundStyle(.secondary)
                            .textSelection(.enabled)
                    }
                }
                .padding(.vertical, 8)
                LabeledContent("Version", value: session.info.version)
                LabeledContent("Network", value: session.info.path)
                LabeledContent("Transport", value: session.api.baseURL.scheme?.uppercased() ?? "")
                if let user = session.info.you {
                    LabeledContent("Identity", value: user.displayName)
                    LabeledContent("Role", value: user.role.capitalized)
                } else {
                    LabeledContent("Identity", value: "Anonymous")
                }
            }
            if session.info.metadata.source == "tmdb" {
                Section("Metadata") {
                    Text("This product uses the TMDB API but is not endorsed or certified by TMDB.")
                        .font(.footnote)
                    Link("The Movie Database", destination: URL(string: "https://www.themoviedb.org")!)
                }
            }
            if let error { Text(error).foregroundStyle(.orange) }
            Section {
                Button("Disconnect", role: .destructive) { confirming = true }
                    .confirmationDialog("Forget this server?", isPresented: $confirming, titleVisibility: .visible) {
                        Button("Disconnect", role: .destructive) {
                            do {
                                try SavedServer.remove()
                                disconnect()
                            } catch { self.error = error.localizedDescription }
                        }
                    }
            } footer: {
                Text("Disconnect to switch servers. This forgets the address and device key on this device.")
            }
        }
        .navigationTitle("Server")
        .refreshable { await refreshServer() }
    }

    @MainActor private func refreshServer() async {
        do {
            let info = try await session.api.server()
            try Task.checkCancellation()
            session.info = info
            error = nil
            session.refreshCatalog()
        } catch {
            if !Task.isCancelled { self.error = error.localizedDescription }
        }
    }
}
