import Foundation

/// Seasonal top row (2026-12-08). Jordan: "for the entire month of December,
/// replace the top row ... with Christmas movies" - Continue Watching and every
/// other row move down one place.
///
/// The hub decides what is in season (`GET /chaotv/seasonal`): outside the
/// season it answers `active: false` and Home shows no extra row, so the window
/// and the list change without an app build. Same contract on Google TV
/// (android/.../chao/ChaoSeasonal.kt).
@MainActor
enum ChaoSeasonal {
    static let sectionId = "chao_seasonal"

    struct Row {
        let title: String
        let items: [NuvioMeta]
    }

    private struct Response: Decodable {
        struct Meta: Decodable {
            let id: String
            let type: String?
            let name: String?
            let poster: String?
            let releaseInfo: String?
        }
        let active: Bool
        let title: String?
        let metas: [Meta]?
    }

    /// nil = nothing in season (or the hub is unreachable).
    static func fetch() async -> Row? {
        guard let hub = await ChaoLink.shared.resolveHub() else { return nil }
        var request = URLRequest(url: hub.appendingPathComponent("seasonal"))
        request.timeoutInterval = 30
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let decoded = try? JSONDecoder().decode(Response.self, from: data),
              decoded.active else { return nil }
        let items: [NuvioMeta] = (decoded.metas ?? []).compactMap { m in
            guard m.id.hasPrefix("tt"), let name = m.name, !name.isEmpty else { return nil }
            return NuvioMeta(
                id: m.id, name: name, description: nil, posterUrl: m.poster, backgroundUrl: nil,
                logoUrl: nil, imdbId: m.id, tmdbId: nil, type: m.type ?? "movie",
                year: m.releaseInfo.flatMap { Int($0) }, genres: nil, rating: nil,
                releaseInfo: m.releaseInfo, runtime: nil, cast: nil, director: nil,
                writer: nil, certification: nil, country: nil, released: nil
            )
        }
        guard !items.isEmpty else { return nil }
        return Row(title: decoded.title ?? "Seasonal", items: items)
    }
}
