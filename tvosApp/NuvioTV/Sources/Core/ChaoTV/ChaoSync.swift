import Foundation

/// Chao Sync: watch progress shared by every Chao TV in the house.
///
/// The raw progress ledger (`WatchProgressLedger`) is mirrored to the house hub
/// (`/chaotv/progress` on the stremio-cache add-on). Each device pushes rows it
/// changed and pulls rows other devices changed; the newest `lastWatchedAt`
/// wins and removals travel as tombstones. Continue Watching is rebuilt from
/// the ledger after every pull that changed something.
@MainActor
final class ChaoSync {
    static let shared = ChaoSync()

    private let defaults = UserDefaults.standard
    private let pushedKey = "chaotv.sync.pushed"      // progressKey -> lastWatchedAt ms we last sent/saw
    private let cursorKey = "chaotv.sync.cursor"      // hub `now` of the last pull
    private var loopTask: Task<Void, Never>?
    private var pushTask: Task<Void, Never>?
    private var observer: NSObjectProtocol?
    private var extraObservers: [NSObjectProtocol] = []
    private var isApplyingRemote = false
    private var tail: Task<Void, Never>?

    private let session: URLSession = {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 10
        config.timeoutIntervalForResource = 20
        return URLSession(configuration: config)
    }()

    private init() {}

    func start() {
        if observer == nil {
            observer = NotificationCenter.default.addObserver(
                forName: WatchProgressLedger.changedNotification, object: nil, queue: .main
            ) { [weak self] _ in
                Task { @MainActor in self?.schedulePush() }
            }
            for name in [LibraryStore.changedNotification, WatchedStore.changedNotification] {
                extraObservers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                    Task { @MainActor in self?.schedulePush() }
                })
            }
        }
        guard loopTask == nil else { return }
        loopTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.syncNow()
                try? await Task.sleep(nanoseconds: 60_000_000_000)
            }
        }
    }

    func stop() {
        loopTask?.cancel(); loopTask = nil
    }

    /// Pull then push. Safe to call any time (foreground, Home appearing).
    func syncNow() async {
        await exclusive {
            guard let hub = await ChaoLink.shared.resolveHub() else { return }
            self.forgetEmptiedStores()
            // Never push a table whose pull failed: we'd be guessing at the hub's state.
            if await self.pull(hub: hub) { await self.push(hub: hub) }
            await self.syncTable(hub: hub, table: "library")
            await self.syncTable(hub: hub, table: "watched")
        }
    }

    /// One sync pass at a time. Every pass suspends on the network, so without
    /// this a push could overwrite the bookkeeping of a pull still under way.
    private func exclusive(_ body: @escaping @MainActor () async -> Void) async {
        let previous = tail
        let task = Task { @MainActor in
            await previous?.value
            await body()
        }
        tail = task
        await task.value
    }

    private func schedulePush() {
        guard !isApplyingRemote else { return }
        pushTask?.cancel()
        pushTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            guard !Task.isCancelled, let self else { return }
            await self.exclusive {
                guard let hub = await ChaoLink.shared.resolveHub() else { return }
                self.forgetEmptiedStores()
                await self.push(hub: hub)
                await self.syncTable(hub: hub, table: "library", pullFirst: false)
                await self.syncTable(hub: hub, table: "watched", pullFirst: false)
            }
        }
    }

    // MARK: - Bookkeeping

    private var pushed: [String: Int64] {
        get { (defaults.dictionary(forKey: pushedKey) ?? [:]).compactMapValues { ($0 as? NSNumber)?.int64Value } }
        set { defaults.set(newValue, forKey: pushedKey) }
    }

    /// The stores live in Caches when tvOS refuses Application Support, and tvOS
    /// may empty Caches while this bookkeeping (UserDefaults) survives. An empty
    /// or unreadable store then looks like "everything was removed". Real
    /// clean-ups are a few titles at a time, so a mass removal is never sent:
    /// the hub's copy is pulled again instead. Same rule on every Chao TV app
    /// and on the hub.
    static func isMassRemoval(gone: Int, known: Int) -> Bool { gone > 20 && gone * 2 > known }

    /// A small marker file sits next to each store and shares its fate. When it is
    /// missing or not the one this bookkeeping belongs to, tvOS emptied the store
    /// (the app then refills the ledger from the shorter Continue Watching list)
    /// or another profile is active. A missing row proves nothing then: forget the
    /// bookkeeping, so nothing is sent as removed and the hub's copy is pulled again.
    private func forgetEmptiedStores() {
        let stores: [(table: String, directory: String, profile: String?)] = [
            ("progress", "WatchProgressLedger", WatchProgressLedger.activeProfileId),
            ("library", "LibraryStore", LibraryStore.activeProfileId),
            ("watched", "WatchedStore", WatchedStore.activeProfileId),
        ]
        for store in stores {
            let file = "chaotv.sync.marker.\(store.profile ?? "")"
            let ours = "chaotv.sync.\(store.table).marker"
            let found = LargePayloadStore.read(key: file, directory: store.directory)
                .flatMap { String(data: $0, encoding: .utf8) }
            if let found, found == defaults.string(forKey: ours) { continue }
            print("[ChaoSync] \(store.table): storage is new or was emptied; pulling everything")
            if store.table == "progress" {
                pushed = [:]
                defaults.set(0, forKey: cursorKey)
            } else {
                setTableState(store.table, [:])
                defaults.set(0, forKey: "chaotv.sync.\(store.table).cursor")
            }
            let marker = found ?? "chaosync \(UUID().uuidString)"
            if found == nil { LargePayloadStore.write(Data(marker.utf8), key: file, directory: store.directory) }
            defaults.set(marker, forKey: ours)
        }
    }

    private static func ms(_ date: Date) -> Int64 { Int64((date.timeIntervalSince1970 * 1000).rounded()) }

    private static let encoder: JSONEncoder = {
        let e = JSONEncoder(); e.dateEncodingStrategy = .millisecondsSince1970; return e
    }()
    private static let decoder: JSONDecoder = {
        let d = JSONDecoder(); d.dateDecodingStrategy = .millisecondsSince1970; return d
    }()

    // MARK: - Push

    private func push(hub: URL) async {
        let records = WatchProgressLedger.records()
        var sent = pushed
        var items: [[String: Any]] = []
        var present = Set<String>()
        for record in records {
            present.insert(record.progressKey)
            let stamp = Self.ms(record.lastWatchedAt)
            if let last = sent[record.progressKey], last >= stamp { continue }
            guard let data = try? Self.encoder.encode(record),
                  let json = try? JSONSerialization.jsonObject(with: data) else { continue }
            items.append(["key": record.progressKey, "updatedAt": stamp, "record": json])
            sent[record.progressKey] = stamp
        }
        let now = Self.ms(Date())
        let gone = pushed.keys.filter { !present.contains($0) }
        if Self.isMassRemoval(gone: gone.count, known: pushed.count) {
            print("[ChaoSync] refusing to remove \(gone.count) progress rows; pulling again")
            pushed = [:]
            defaults.set(0, forKey: cursorKey)
            return
        }
        for key in gone {
            items.append(["key": key, "updatedAt": now, "deleted": true])
            sent.removeValue(forKey: key)
        }
        guard !items.isEmpty else { return }
        var request = URLRequest(url: hub.appendingPathComponent("progress"))
        request.httpMethod = "PUT"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try? JSONSerialization.data(withJSONObject: [
            "device": ChaoLink.shared.deviceName, "items": items
        ])
        guard let (_, response) = try? await session.data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return }
        pushed = sent
    }

    // MARK: - Library + watched (same hub rules, keyed "type:id[:s:e]")

    private static func kind(_ type: String) -> String { type == "movie" ? "movie" : "series" }

    /// Local rows for a table: key -> (stamp ms, wire record).
    private func localRows(_ table: String) -> [String: (Int64, [String: Any])] {
        var rows: [String: (Int64, [String: Any])] = [:]
        if table == "library" {
            for item in LibraryStore.items() {
                let type = Self.kind(item.meta.type)
                let stamp = Self.ms(item.addedAt)
                var rec: [String: Any] = ["id": item.meta.id, "type": type, "name": item.meta.name, "addedAt": stamp]
                if let poster = item.meta.posterUrl { rec["poster"] = poster }
                rows["\(type):\(item.meta.id)"] = (stamp, rec)
            }
        } else {
            for item in WatchedStore.items() {
                let type = Self.kind(item.meta.type)
                let stamp = Self.ms(item.watchedAt)
                var key = "\(type):\(item.meta.id)"
                var rec: [String: Any] = ["id": item.meta.id, "type": type, "name": item.meta.name, "watchedAt": stamp]
                if let season = item.season, let episode = item.episode {
                    key += ":\(season):\(episode)"; rec["season"] = season; rec["episode"] = episode
                }
                rows[key] = (stamp, rec)
            }
        }
        return rows
    }

    private func tableState(_ table: String) -> [String: Int64] {
        (defaults.dictionary(forKey: "chaotv.sync.\(table).pushed") ?? [:]).compactMapValues { ($0 as? NSNumber)?.int64Value }
    }

    private func setTableState(_ table: String, _ map: [String: Int64]) {
        defaults.set(map, forKey: "chaotv.sync.\(table).pushed")
    }

    private var metaCache: [String: NuvioMeta] = [:]
    /// Titles Cinemeta could not answer for in the current pull.
    private var metaMisses = Set<String>()

    /// Details for a row from the hub. When Cinemeta has nothing (or is down) the
    /// row's own name and poster are used, so the row is never dropped.
    private func meta(id: String, type: String, row: [String: Any]) async -> NuvioMeta {
        let cacheKey = "\(type):\(id)"
        if let hit = metaCache[cacheKey] { return hit }
        if !metaMisses.contains(cacheKey) {
            let lookup = await ContinueWatchingBuilder.lookupMetadata(
                id: id, type: type, needsVideos: false, repository: CinemetaCatalogRepository())
            // The stores key by meta.id, so an answer under another id is no use here.
            if let found = lookup.meta, found.id == id {
                metaCache[cacheKey] = found
                return found
            }
            metaMisses.insert(cacheKey)
        }
        let isImdb = id.hasPrefix("tt")
        let name = (row["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? id
        let poster = row["poster"] as? String
            ?? (isImdb ? "https://images.metahub.space/poster/medium/\(id)/img" : nil)
        return NuvioMeta(
            id: id, name: name, description: nil, posterUrl: poster, backgroundUrl: nil,
            logoUrl: nil, imdbId: isImdb ? id : nil, tmdbId: nil, type: type,
            year: nil, genres: nil, rating: nil, releaseInfo: nil, runtime: nil, cast: nil,
            director: nil, writer: nil, certification: nil, country: nil, released: nil
        )
    }

    /// `type:id` or `type:id:season:episode`; the id itself may contain colons (kitsu:123).
    static func splitKey(_ key: String) -> (type: String, id: String, season: Int?, episode: Int?)? {
        let parts = key.split(separator: ":", omittingEmptySubsequences: false).map(String.init)
        guard parts.count >= 2, !parts[0].isEmpty, !parts[1].isEmpty else { return nil }
        if parts.count >= 4, let season = Int(parts[parts.count - 2]), let episode = Int(parts[parts.count - 1]) {
            return (parts[0], parts[1..<(parts.count - 2)].joined(separator: ":"), season, episode)
        }
        return (parts[0], parts[1...].joined(separator: ":"), nil, nil)
    }

    private struct Addition {
        let meta: NuvioMeta
        let season: Int?
        let episode: Int?
        let date: Date
    }

    /// A few rows go through the same calls as a mark made on this TV. A first
    /// sync or a restore (thousands of rows) is merged in one write with the
    /// original dates: one by one it would freeze the app, and marking old
    /// episodes "watched now" would also finish the resume points of a rewatch.
    private func apply(_ added: [Addition], table: String) {
        guard !added.isEmpty else { return }
        if table == "library" {
            if added.count > 20 {
                LibraryStore.replaceAll(LibraryStore.items() + added.map { LibraryStoreItem(meta: $0.meta, addedAt: $0.date) })
            } else {
                for row in added { LibraryStore.add(row.meta) }
            }
        } else if added.count > 20 {
            let source = TraktSettingsStore.watchProgressSource(in: ProfileSettings.current)
            _ = WatchedStore.mergeRemote(added.map {
                WatchedStoreItem(meta: $0.meta.persistenceSnapshot, watchedAt: $0.date, season: $0.season,
                                 episode: $0.episode, sources: [source.rawValue])
            }, confirmsTombstoneDeletions: false)
        } else {
            for row in added { _ = WatchedStore.markWatched(row.meta, season: row.season, episode: row.episode) }
        }
    }

    func syncTable(hub: URL, table: String, pullFirst: Bool = true) async {
        var sent = tableState(table)
        if pullFirst {
            // Pull: apply other devices' adds/removes.
            let cursorKey = "chaotv.sync.\(table).cursor"
            let cursor = (defaults.object(forKey: cursorKey) as? NSNumber)?.int64Value ?? 0
            var comps = URLComponents(url: hub.appendingPathComponent(table), resolvingAgainstBaseURL: false)
            comps?.queryItems = [URLQueryItem(name: "since", value: String(cursor))]
            guard let url = comps?.url,
                  let (data, response) = try? await session.data(from: url),
                  (response as? HTTPURLResponse)?.statusCode == 200,
                  let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return }
            let items = object["items"] as? [[String: Any]] ?? []
            if !items.isEmpty {
                let local = localRows(table)
                metaMisses = []
                var added: [Addition] = []
                isApplyingRemote = true
                for item in items {
                    guard let key = item["key"] as? String else { continue }
                    let updatedAt = (item["updatedAt"] as? NSNumber)?.int64Value ?? 0
                    if let mine = local[key], mine.0 > updatedAt { continue }
                    guard let (type, id, season, episode) = Self.splitKey(key) else { continue }
                    if item["deleted"] as? Bool == true {
                        if local[key] != nil {
                            if table == "library" {
                                LibraryStore.remove(metaId: id, type: type)
                            } else if let season, let episode {
                                let m = await meta(id: id, type: type, row: item)
                                _ = WatchedStore.removeEpisode(meta: m, season: season, episode: episode)
                            } else {
                                _ = WatchedStore.remove(metaId: id, type: type)
                            }
                        }
                        sent.removeValue(forKey: key)
                        continue
                    }
                    if local[key] != nil { sent[key] = max(sent[key] ?? 0, updatedAt); continue }
                    let stamp = (item[table == "library" ? "addedAt" : "watchedAt"] as? NSNumber)?.doubleValue ?? Double(updatedAt)
                    added.append(Addition(meta: await meta(id: id, type: type, row: item), season: season,
                                          episode: episode, date: Date(timeIntervalSince1970: stamp / 1000)))
                    sent[key] = Int64.max / 2   // applied from the hub: never echo it back as new
                }
                apply(added, table: table)
                isApplyingRemote = false
                // A row the store did not take must not look like a local removal.
                let present = localRows(table)
                for item in items {
                    if let key = item["key"] as? String, present[key] == nil { sent.removeValue(forKey: key) }
                }
                // Saved with the cursor: if the push below fails, these rows still count as the hub's.
                setTableState(table, sent)
            }
            defaults.set((object["now"] as? NSNumber)?.int64Value ?? cursor, forKey: cursorKey)
        }
        // Push: local adds/changes and removals.
        let local = localRows(table)
        let gone = sent.keys.filter { local[$0] == nil }
        if Self.isMassRemoval(gone: gone.count, known: sent.count) {
            print("[ChaoSync] refusing to remove \(gone.count) \(table) rows; pulling again")
            setTableState(table, [:])
            defaults.set(0, forKey: "chaotv.sync.\(table).cursor")
            return
        }
        var items: [[String: Any]] = []
        for (key, row) in local where (sent[key] ?? -1) < row.0 {
            var item = row.1; item["key"] = key; item["updatedAt"] = row.0
            items.append(item); sent[key] = row.0
        }
        let now = Self.ms(Date())
        for key in gone {
            items.append(["key": key, "updatedAt": now, "deleted": true])
            sent.removeValue(forKey: key)
        }
        if !items.isEmpty {
            var request = URLRequest(url: hub.appendingPathComponent(table))
            request.httpMethod = "PUT"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try? JSONSerialization.data(withJSONObject: ["device": ChaoLink.shared.deviceName, "items": items])
            guard let (_, response) = try? await session.data(for: request),
                  (response as? HTTPURLResponse)?.statusCode == 200 else { return }
        }
        setTableState(table, sent)
    }

    // MARK: - Pull

    /// True when the hub answered.
    private func pull(hub: URL) async -> Bool {
        let cursor = (defaults.object(forKey: cursorKey) as? NSNumber)?.int64Value ?? 0
        var comps = URLComponents(url: hub.appendingPathComponent("progress"), resolvingAgainstBaseURL: false)
        comps?.queryItems = [URLQueryItem(name: "since", value: String(cursor))]
        guard let url = comps?.url,
              let (data, response) = try? await session.data(from: url),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return false }
        let items = object["items"] as? [[String: Any]] ?? []
        let hubNow = (object["now"] as? NSNumber)?.int64Value ?? cursor

        var incoming: [WatchProgressRecord] = []
        var removals: [String] = []
        var seen = pushed
        let local = Dictionary(WatchProgressLedger.records().map { ($0.progressKey, $0) },
                               uniquingKeysWith: { a, _ in a })
        for item in items {
            guard let key = item["key"] as? String else { continue }
            let updatedAt = (item["updatedAt"] as? NSNumber)?.int64Value ?? 0
            if item["deleted"] as? Bool == true {
                if let mine = local[key], Self.ms(mine.lastWatchedAt) > updatedAt { continue }
                if local[key] != nil { removals.append(key) }
                seen.removeValue(forKey: key)
                continue
            }
            guard let json = item["record"],
                  JSONSerialization.isValidJSONObject(json),
                  let recordData = try? JSONSerialization.data(withJSONObject: json),
                  var record = try? Self.decoder.decode(WatchProgressRecord.self, from: recordData) else { continue }
            if let mine = local[key], mine.lastWatchedAt >= record.lastWatchedAt { continue }
            record.isPendingPush = false
            incoming.append(record)
            seen[key] = Self.ms(record.lastWatchedAt)
        }

        if !incoming.isEmpty || !removals.isEmpty {
            isApplyingRemote = true
            if !incoming.isEmpty { _ = WatchProgressLedger.mergeRemote(incoming) }
            if !removals.isEmpty { _ = WatchProgressLedger.remove(keys: removals) }
            // A row the ledger did not take must not look like a local removal.
            let present = Set(WatchProgressLedger.records().map(\.progressKey))
            for record in incoming where !present.contains(record.progressKey) {
                seen.removeValue(forKey: record.progressKey)
            }
            pushed = seen
            isApplyingRemote = false
            ContinueWatchingBuilder.scheduleRebuild(reason: "chao sync")
        }
        defaults.set(hubNow, forKey: cursorKey)
        return true
    }
}
