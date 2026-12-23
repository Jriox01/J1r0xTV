import Foundation

extension ServiceKind {
    var embedded: Bool { self == .collaps || self == .alloha }
}

struct EmbedProvider: VideoProvider {
    let service: ServiceKind
    var id: String { service.rawValue.lowercased() }
    var name: String { service.rawValue }
    var availability: ProviderAvailability { .available }
    private let selectors = AtodoProvider()

    static func current() -> EmbedProvider? {
        guard let kind = try? APIConfig.endpoint(.playback).service, kind.embedded else { return nil }
        return EmbedProvider(service: kind)
    }

    func lookup(_ item: MediaItem, endpoint: APIEndpoint) throws -> URLRequest {
        guard endpoint.service == service, service.embedded, endpoint.enabled else { throw APISettingsError.invalid }
        var url = try endpoint.base()
        let kp = item.raw.text("kinopoisk_id","kp_id","kinopoiskId")
        let imdb = item.raw.text("imdb_id","imdbId")
        let tmdb = item.raw.text("tmdb_id")
        let collaps = service == .collaps
        var params: [URLQueryItem] = []
        if (Int(kp) ?? 0) > 0 {
            params.append(.init(name: collaps ? "kinopoisk_id" : "kp", value: kp))
        } else if imdb.hasPrefix("tt"), Int(imdb.dropFirst(2)) != nil {
            params.append(.init(name: collaps ? "imdb_id" : "imdb", value: collaps ? String(imdb.dropFirst(2)) : imdb))
        } else if !collaps, (Int(tmdb) ?? 0) > 0 {
            params.append(.init(name: "tmdb", value: tmdb))
        } else { throw ProviderError.mediaNotFound }
        if collaps {
            url.appendPathComponent("list")
            params.append(.init(name: "limit", value: "64"))
        }
        if endpoint.anonymous != true && !endpoint.token.isEmpty {
            params.append(.init(name: "token", value: endpoint.token))
        }
        guard var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { throw APISettingsError.invalid }
        parts.queryItems = params
        parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        guard let target = parts.url else { throw APISettingsError.invalid }
        return URLRequest(url: target, timeoutInterval: 15)
    }

    struct Choice {
        let voice: String
        let season: Int?
        let episode: Int?
        let url: URL
    }

    func choices(_ payload: JSONValue, item: MediaItem, secret: String) throws -> [Choice] {
        guard let root = payload.object else { throw APIError.invalidJSON }
        let collaps = service == .collaps
        if root.text("status") == "error" {
            if root.text("error_info").lowercased().contains("token") { throw APIError.http(401) }
            throw ProviderError.mediaNotFound
        }
        let rows: [Fields]
        if collaps, let results = root["results"]?.array { rows = results.compactMap(\.object) }
        else if !collaps, let data = root["data"]?.object { rows = [data] }
        else { throw APIError.invalidJSON }

        func entries(_ value: JSONValue?) -> [(String, Fields)] {
            if let list = value?.array { return list.compactMap { $0.object.map { ("",$0) } } }
            return (value?.object ?? [:]).sorted { $0.key < $1.key }.compactMap { key, value in
                value.object.map { (key, $0) }
            }
        }
        var output: [Choice] = []
        func append(_ row: Fields, season: Int? = nil, episode: Int? = nil) throws {
            let variants = entries(row[episode == nil ? "translation_iframe" : "translation"])
            for (key, variant) in [("",row)] + variants {
                let link = variant.text(collaps ? "iframe_url" : "iframe")
                guard let url = URL(string: link), url.scheme == "https", url.host != nil,
                      url.user == nil, url.password == nil else { continue }
                let label = variant.text("name","translation")
                let voice = key.isEmpty ? name : (label.isEmpty ? key : label)
                if !secret.isEmpty && ((link.removingPercentEncoding ?? link).contains(secret) || voice.contains(secret)) {
                    throw ProviderError.forbidden
                }
                output.append(Choice(voice: voice, season: season, episode: episode, url: url))
            }
        }
        for row in rows.prefix(64) {
            let pairs = [(item.raw.text("kinopoisk_id","kp_id","kinopoiskId"),row.text("kinopoisk_id","id_kp")),
                         (item.raw.text("imdb_id","imdbId"),row.text("imdb_id","id_imdb")),
                         (item.raw.text("tmdb_id"),row.text("id_tmdb"))]
                .filter { !$0.0.isEmpty && !$0.1.isEmpty }
            guard !pairs.isEmpty, pairs.allSatisfy({ a,b in
                a.replacingOccurrences(of: "tt", with: "") == b.replacingOccurrences(of: "tt", with: "")
            }) else { continue }
            if item.mediaType == "tv" {
                for (sk,s) in entries(row["seasons"]) {
                    guard let season = Int(s.text("season")) ?? Int(sk), season >= 0 else { continue }
                    for (ek,e) in entries(s["episodes"]) {
                        guard let episode = Int(e.text("episode")) ?? Int(ek), episode > 0 else { continue }
                        try append(e, season: season, episode: episode)
                    }
                }
            } else if entries(row["seasons"]).isEmpty { try append(row) }
        }
        guard !output.isEmpty else { throw ProviderError.mediaNotFound }
        return output
    }

    func fetch(_ item: MediaItem, endpoint: APIEndpoint) async throws -> [Choice] {
        let json = try await APIClient.load(lookup(item, endpoint: endpoint))
        return try choices(json, item: item, secret: endpoint.token)
    }

    func search(_ query: MediaQuery) async throws -> [MediaItem] { [] }
    func sources(for item: MediaItem) async throws -> (MediaItem,[SourceOption]) {
        (item, [SourceOption(id: id, name: name)])
    }
    func content(for item: MediaItem, sourceID: String) async throws -> Fields {
        guard sourceID == id else { throw ProviderError.selectionUnavailable }
        let options = try await fetch(item, endpoint: APIConfig.endpoint(.playback))
        let voices = Dictionary(grouping: options, by: \.voice)
        let translations: [JSONValue] = voices.keys.sorted().map { voice in
            let groups = Dictionary(grouping: voices[voice] ?? [], by: { $0.season ?? -1 })
            let seasons: [JSONValue] = groups.keys.filter { $0 >= 0 }.sorted().map { number in
                let episodes = Set((groups[number] ?? []).compactMap(\.episode)).sorted()
                return .object(["season": .string(String(number)), "episodes": .array(
                    episodes.map { .object(["episode": .string(String($0))]) })])
            }
            return .object(["id":.string(voice),"name":.string(voice),"seasons":.array(seasons)])
        }
        return ["translations":.array(translations)]
    }
    func translations(in content: Fields) -> [TranslationOption] { selectors.translations(in: content) }
    func seasons(in translation: TranslationOption) -> [SeasonOption] { selectors.seasons(in: translation) }
    func episodes(in season: SeasonOption) -> [EpisodeOption] { selectors.episodes(in: season) }
    func requests(for request: PlaybackRequest) async throws -> [PlaybackRequest] { [request] }
    func playback(for request: PlaybackRequest) async throws -> PlaybackSource {
        let options = try await fetch(request.media, endpoint: APIConfig.endpoint(.playback))
        guard let option = options.first(where: {
            $0.voice == request.translationID && $0.season.map(String.init) == request.season &&
            $0.episode.map(String.init) == request.episode
        }) else { throw ProviderError.selectionUnavailable }
        var selected = request
        selected.providerID = id
        selected.sourceID = id
        return PlaybackSource(request: selected, url: option.url, providerID: id, providerName: name, isEmbed: true)
    }
}
