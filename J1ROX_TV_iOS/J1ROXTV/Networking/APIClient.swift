import Foundation
import os

enum APIError: LocalizedError {
    case invalidResponse, http(Int), emptyResponse, invalidJSON, noConnection, cancelled
    var errorDescription: String? {
        switch self { case .invalidResponse, .invalidJSON: "Сервер вернул некорректные данные"; case .http(401), .http(403): "Неверный ключ или нет доступа"; case .http(429): "Превышен лимит запросов"; case .http(404): "Неверный адрес или объект не найден"; case .http(let code): code >= 500 ? "Сервер недоступен" : "Ошибка запроса (\(code))"; case .emptyResponse: "Сервер вернул пустой ответ"; case .noConnection: "Нет подключения к интернету"; case .cancelled: "Запрос отменён" }
    }
}

protocol ProviderAPI: Sendable {
    func get(path: String, query: [String: String]) async throws -> JSONValue
}
extension ProviderAPI {
    func get(path: String) async throws -> JSONValue { try await get(path: path, query: [:]) }
}

actor APIClient: ProviderAPI {
    static let shared = APIClient()
    private static let logger = Logger(subsystem: "com.jirox.jiroxtv", category: "API")

    func get(path: String, query: [String: String] = [:]) async throws -> JSONValue {
        let endpoint = try APIConfig.endpoint(APIRole.route(path))
        if endpoint.service == .kinopoisk {
            let api = KinopoiskAPI(endpoint: endpoint)
            if path.hasPrefix("api/details/") {
                return .object(try await api.film(String(path.split(separator: "/").last ?? "")))
            }
            let req = try api.list(type: query["type_movie"], keyword: query["query"], page: Int(query["page"] ?? "") ?? 1)
            let result = try await Self.load(req)
            guard let items = result.object?["items"]?.array else { throw APIError.invalidJSON }
            return .array(try items.map { .object(try KinopoiskAPI.normalize($0.object ?? [:])) })
        }
        guard endpoint.service == .legacy else { throw APISettingsError.invalid }
        return try await Self.load(endpoint.request(path: path, query: query))
    }

    static func load(_ input: URLRequest) async throws -> JSONValue {
        var request = input
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        do {
            let (data, response) = try await APIRedirectPolicy.session.data(for: request)
            guard let http = response as? HTTPURLResponse else { throw APIError.invalidResponse }
            if http.statusCode == 400, let obj = try? JSONDecoder().decode(JSONValue.self, from: data),
               obj.object?.text("message").lowercased() == "invalid api token" { throw APIError.http(401) }
            guard (200..<300).contains(http.statusCode) else { throw APIError.http(http.statusCode) }
            guard !data.isEmpty else { throw APIError.emptyResponse }
            do { return try JSONDecoder().decode(JSONValue.self, from: data) }
            catch { logger.error("JSON decode failed"); throw APIError.invalidJSON }
        } catch is CancellationError { throw APIError.cancelled }
        catch let error as APIError { throw error }
        catch let error as URLError where [.notConnectedToInternet, .networkConnectionLost, .cannotFindHost, .cannotConnectToHost].contains(error.code) { throw APIError.noConnection }
        catch { throw APIError.noConnection }
    }
}
