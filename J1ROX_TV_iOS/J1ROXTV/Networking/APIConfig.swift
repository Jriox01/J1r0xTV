import Foundation
import Security

enum APIRole: String, Codable, CaseIterable {
    case catalog, playback, posters, metadata

    var title: String {
        switch self {
        case .catalog: return "Каталог и поиск"
        case .playback: return "Воспроизведение"
        case .posters: return "Постеры и фоны"
        case .metadata: return "Метаданные"
        }
    }

    static func route(_ path: String) throws -> APIRole {
        if path == "api/list" || path == "api/search" { return .catalog }
        if path.hasPrefix("api/source/") { return .playback }
        if path.hasPrefix("api/details/") { return .metadata }
        throw APISettingsError.invalid
    }
}

enum APISettingsError: LocalizedError {
    case invalid, storage, missing(APIRole)
    var errorDescription: String? {
        switch self {
        case .invalid: return "Проверьте HTTPS-адрес и данные доступа."
        case .storage: return "Не удалось открыть или сохранить настройки в связке ключей."
        case .missing(let role): return "Настройте API «\(role.title)»."
        }
    }
}

struct APIEndpoint: Codable, Equatable {
    var address = ""
    var token = ""
    var apiKey = false
    var enabled = true
    var kind: ServiceKind?
    var newest: Bool?
    var genre: String?
    var catalogPage: Int?
    var size: String?
    var sample: String?
    var anonymous: Bool?

    func base() throws -> URL {
        guard let parts = URLComponents(string: address), parts.scheme?.lowercased() == "https",
              let host = parts.host, !host.isEmpty, parts.user == nil, parts.password == nil,
              parts.query == nil, parts.fragment == nil, let url = parts.url,
              token.utf8.allSatisfy({ (33...126).contains($0) }) else { throw APISettingsError.invalid }
        return url
    }

    func request(path: String, query: [String:String] = [:]) throws -> URLRequest {
        let root = try base()
        let segments = path.split(separator: "/")
        guard enabled, !segments.isEmpty, !segments.contains(".."), !segments.contains("."),
              var parts = URLComponents(url: root.appendingPathComponent(path), resolvingAgainstBaseURL: false)
        else { throw APISettingsError.invalid }
        parts.queryItems = query.isEmpty ? nil : query.map { URLQueryItem(name: $0.key, value: $0.value) }
        guard let url = parts.url, url.host == root.host, url.port == root.port else { throw APISettingsError.invalid }
        var request = URLRequest(url: url, timeoutInterval: 30)
        if anonymous != true && !token.isEmpty {
            request.setValue(apiKey ? token : "Bearer \(token)", forHTTPHeaderField: apiKey ? "X-API-Key" : "Authorization")
        }
        return request
    }
}

enum APIConfig {
    typealias Settings = [APIRole: APIEndpoint]
    private static let lock = NSLock()
    private static var cached: Settings?
    private static var key: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "com.jirox.jiroxtv.sources",
         kSecAttrAccount as String: "manual-v1"]
    }

    static func read() throws -> Settings {
        lock.lock()
        defer { lock.unlock() }
        if let cached { return cached }
        var query = key
        query[kSecReturnData as String] = true
        var value: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &value)
        if status == errSecItemNotFound { cached = [:]; return [:] }
        guard status == errSecSuccess, let data = value as? Data,
              let settings = try? JSONDecoder().decode(Settings.self, from: data)
        else { throw APISettingsError.storage }
        cached = settings
        return settings
    }

    static func save(_ settings: Settings) throws {
        for endpoint in settings.values { _ = try endpoint.base() }
        let data = try JSONEncoder().encode(settings)
        lock.lock()
        defer { lock.unlock() }
        var status = SecItemUpdate(key as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        if status == errSecItemNotFound {
            var item = key
            item[kSecValueData as String] = data
            item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            status = SecItemAdd(item as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw APISettingsError.storage }
        cached = settings
    }

    static func endpoint(_ role: APIRole) throws -> APIEndpoint {
        guard let endpoint = try read()[role], endpoint.enabled else { throw APISettingsError.missing(role) }
        return endpoint
    }

    static func imageRequest(_ url: URL) -> URLRequest? {
        try? endpoint(.posters).imageRequest(url)
    }
}

extension APIEndpoint {
    func imageRequest(_ url: URL) -> URLRequest? {
        guard let root = try? base(),
              url.user == nil, url.password == nil, url.query == nil, url.fragment == nil else { return nil }
        var path = url.path
        if url.host != nil || url.scheme != nil {
            guard url.scheme == "https", url.host == root.host, url.port == root.port else { return nil }
            let prefix = root.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            if !prefix.isEmpty {
                guard path.hasPrefix("/" + prefix + "/") else { return nil }
                path = String(path.dropFirst(prefix.count + 1))
            }
        }
        path = path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if service == .tmdb {
            var parts = path.split(separator: "/")
            if parts.count == 2, parts[0] == "original" || parts[0].hasPrefix("w") || parts[0].hasPrefix("h") {
                parts.removeFirst()
            }
            guard parts.count == 1, parts[0].contains("."), parts[0] != ".." else { return nil }
            path = (size ?? "w500") + "/" + String(parts[0])
        }
        return try? request(path: path)
    }
}

final class APIRedirectPolicy: NSObject, URLSessionTaskDelegate {
    static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForResource = 40
        return URLSession(configuration: config, delegate: APIRedirectPolicy(), delegateQueue: nil)
    }()

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
