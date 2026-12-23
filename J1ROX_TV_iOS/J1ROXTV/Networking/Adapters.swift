import Foundation

enum ServiceKind: String, Codable, CaseIterable {
    case legacy = "Atodo / совместимый API"
    case kinopoisk = "Кинопоиск Unofficial"
    case tmdb = "TMDB"
    case collaps = "Collaps"
    case alloha = "Alloha"
}

extension APIRole {
    var services: [ServiceKind] {
        switch self {
        case .catalog: return [.legacy, .kinopoisk]
        case .metadata: return [.legacy, .kinopoisk, .tmdb]
        case .posters: return [.legacy, .tmdb]
        case .playback: return [.legacy, .collaps, .alloha]
        }
    }
}

typealias Fields = [String: JSONValue]

struct KinopoiskAPI {
    let endpoint: APIEndpoint
    func list(type: String?, keyword: String?, page: Int) throws -> URLRequest {
        var query = ["page": String(max(page, 1) + max(0, min(399, endpoint.catalogPage ?? 1) - 1)), "order": endpoint.newest == true ? "YEAR" : "NUM_VOTE"]
        if let type { query["type"] = type == "tv" ? "TV_SERIES" : "FILM" }
        if let keyword { query["keyword"] = keyword }
        if let genre = endpoint.genre, !genre.isEmpty { query["genres"] = genre }
        return try endpoint.request(path: "api/v2.2/films", query: query)
    }

    static func normalize(_ row: Fields) throws -> Fields {
        let id = row.text("kinopoiskId", "filmId")
        guard Int(id) != nil, !row.text("nameRu","nameOriginal","nameEn").isEmpty else { throw APIError.invalidJSON }
        var result = row
        result["id"] = .string(id)
        result["kinopoisk_id"] = .string(id)
        result["imdb_id"] = row["imdbId"]
        result["title"] = .string(row.text("nameRu","nameOriginal","nameEn"))
        result["original_title"] = .string(row.text("nameOriginal","nameEn"))
        result["rating"] = row["ratingKinopoisk"]
        result["runtime"] = row["filmLength"]
        result["poster_path"] = row["posterUrl"]
        result["backdrop_path"] = row["coverUrl"]
        result["media_type"] = .string(["TV_SERIES","MINI_SERIES","TV_SHOW"].contains(row.text("type")) || row["serial"] == .bool(true) ? "tv" : "movie")
        result["genres"] = .array((row["genres"]?.array ?? []).compactMap { $0.object?["genre"] })
        return result
    }

    func film(_ id: String) async throws -> Fields {
        guard Int(id) != nil else { throw APISettingsError.invalid }
        let value = try await APIClient.load(endpoint.request(path: "api/v2.2/films/\(id)"))
        var row = try Self.normalize(value.object ?? [:])
        guard row.text("id") == id else { throw APIError.invalidJSON }
        if let staff = try? await APIClient.load(endpoint.request(path: "api/v1/staff", query: ["filmId": id])) {
            row["staff"] = staff
        }
        if row.text("media_type") == "tv" {
            row["seasons"] = try? await APIClient.load(endpoint.request(path: "api/v2.2/films/\(id)/seasons"))
        }
        return row
    }
}

struct TMDBAPI {
    let endpoint: APIEndpoint

    func resolve(imdb: String, type: String) async throws -> Fields {
        guard imdb.hasPrefix("tt"), Int(imdb.dropFirst(2)) != nil else { throw APIError.emptyResponse }
        let response = try await APIClient.load(endpoint.request(path: "find/\(imdb)", query: ["external_source":"imdb_id","language":"ru-RU"]))
        guard let hits = response.object?["\(type)_results"]?.array else { throw APIError.invalidJSON }
        guard hits.count == 1, let row = hits.first?.object, Int(row.text("id")) != nil else { throw APIError.emptyResponse }
        return row
    }

    func details(_ item: MediaItem) async throws -> MediaItem {
        let imdb = item.raw.text("imdb_id","imdbId")
        let type = item.mediaType
        guard ["movie","tv"].contains(type) else { throw APISettingsError.invalid }
        let id: String
        if !imdb.isEmpty {
            let hit = try await resolve(imdb: imdb, type: type)
            id = hit.text("id")
        } else {
            id = item.raw.text("tmdb_id")
        }
        guard Int(id) != nil else { throw APIError.emptyResponse }
        let response = try await APIClient.load(endpoint.request(path: "\(type)/\(id)", query: ["language":"ru-RU","append_to_response":"credits,external_ids"]))
        guard var row = response.object, row.text("id") == id else { throw APIError.invalidJSON }
        row["tmdb_id"] = row["id"]
        row["id"] = .string(item.id)
        row["kinopoisk_id"] = item.raw["kinopoisk_id"]
        row["imdb_id"] = row["external_ids"]?.object?["imdb_id"] ?? item.raw["imdb_id"]
        row["media_type"] = .string(type)
        if type == "tv" { row["runtime"] = row["episode_run_time"]?.array?.first }
        return MediaItem.parse(row, fallbackType: type)
    }
}

extension APIEndpoint {
    var service: ServiceKind { kind ?? .legacy }

    func check(_ role: APIRole) async throws {
        guard role.services.contains(service) else { throw APISettingsError.invalid }
        if service.embedded {
            guard let sample, (Int(sample) ?? 0) > 0 else { throw APISettingsError.invalid }
            let item = MediaItem.parse(["kinopoisk_id": .string(sample)])
            _ = try await EmbedProvider(service: service).fetch(item, endpoint: self)
            return
        }
        let path: String
        var query: [String:String] = [:]
        switch (role,service) {
        case (_, .kinopoisk): path = "api/v2.2/films/filters"
        case (.metadata, .tmdb): path = "configuration"
        case (.catalog, _): path = "api/list"; query = ["type_movie":"movie","page":"1"]
        case (.metadata, _): path = "api/details/movie/1"
        case (.playback, _): path = "api/source/list"; query = ["id":"1","type":"movie"]
        case (.posters, _):
            guard let sample, !sample.isEmpty, let url = URL(string: sample),
                  let req = imageRequest(url) else { throw APISettingsError.invalid }
            let (data, response) = try await APIRedirectPolicy.session.data(for: req)
            guard let http = response as? HTTPURLResponse else { throw APIError.invalidResponse }
            guard http.statusCode == 200 else { throw APIError.http(http.statusCode) }
            guard !data.isEmpty, response.mimeType?.hasPrefix("image/") == true else { throw APIError.invalidJSON }
            return
        }
        let value = try await APIClient.load(request(path: path, query: query))
        let obj = value.object ?? [:]
        switch service {
        case .kinopoisk:
            guard obj["genres"]?.array != nil else { throw APIError.invalidJSON }
        case .tmdb:
            guard obj["images"]?.object != nil else { throw APIError.invalidJSON }
        case .collaps, .alloha: throw APISettingsError.invalid
        case .legacy:
            if role == .metadata {
                guard !(obj["data"]?.object ?? obj).text("title","name","id").isEmpty else { throw APIError.invalidJSON }
            } else if value.array == nil && !["items","results","sources","data","movies","list","balancers"].contains(where: { obj[$0]?.array != nil }) {
                throw APIError.invalidJSON
            }
        }
    }
}
