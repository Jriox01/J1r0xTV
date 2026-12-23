import SwiftUI

struct APISettingsView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var settings: APIConfig.Settings = [:]
    @State private var ready = false
    @State private var error: String?
    let saved: () -> Void

    var body: some View {
        NavigationStack {
            Form {
                ForEach(APIRole.allCases, id: \.self) { role in
                    APIEndpointSection(role: role, endpoint: Binding(
                        get: { settings[role] ?? APIEndpoint() },
                        set: { settings[role] = $0 }
                    ))
                }
            }
            .disabled(!ready)
            .navigationTitle("API и источники")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Отмена") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Сохранить") { save() }.disabled(!ready)
                }
            }
            .onAppear {
                guard !ready else { return }
                do {
                    settings = try APIConfig.read()
                    ready = true
                } catch { self.error = error.localizedDescription }
            }
            .alert("Настройки API", isPresented: Binding(
                get: { error != nil }, set: { if !$0 { error = nil } }
            )) { Button("OK") { error = nil } } message: { Text(error ?? "") }
        }
        .tint(.red)
    }

    private func save() {
        let filled = settings.filter { !$0.value.address.isEmpty || !$0.value.token.isEmpty }
        for (role, endpoint) in filled {
            guard (try? endpoint.base()) != nil else {
                error = "\(role.title). Проверьте HTTPS-адрес и токен."
                return
            }
        }
        do {
            try APIConfig.save(filled)
            ImageCache.shared.removeAllObjects()
            saved()
            dismiss()
        } catch { self.error = error.localizedDescription }
    }
}

private struct APIEndpointSection: View {
    let role: APIRole
    @Binding var endpoint: APIEndpoint
    @State private var checking = false
    @State private var status: String?

    private var auth: Binding<Int> {
        Binding(get: { endpoint.anonymous == true ? 0 : (endpoint.apiKey ? 2 : 1) },
                set: { value in
                    endpoint.token = ""
                    endpoint.apiKey = value == 2
                    endpoint.anonymous = value == 0
                })
    }

    var body: some View {
        Section {
            Picker("Поставщик", selection: Binding(
                get: { endpoint.service },
                set: { service in
                    guard service != endpoint.service else { return }
                    endpoint = APIEndpoint(apiKey: service == .kinopoisk, kind: service,
                                           anonymous: role == .posters)
                }
            )) {
                ForEach(role.services, id: \.self) { Text($0.rawValue).tag($0) }
            }
            TextField("https://…", text: Binding(
                get: { endpoint.address },
                set: { value in
                    let address = value.trimmingCharacters(in: .whitespacesAndNewlines)
                    if address != endpoint.address {
                        endpoint.address = address
                        endpoint.token = ""
                    }
                }
            ))
            .keyboardType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            if !endpoint.address.isEmpty {
                if endpoint.service.embedded {
                    TextField("Кинопоиск ID фильма для проверки", text: Binding(get: { endpoint.sample ?? "" }, set: { endpoint.sample = $0 }))
                        .keyboardType(.numberPad)
                    Picker("Авторизация", selection: auth) {
                        Text("Без авторизации").tag(0)
                        Text("token в запросе").tag(1)
                    }
                } else {
                Picker("Авторизация", selection: auth) {
                    Text("Без авторизации").tag(0)
                    Text("Bearer").tag(1)
                    Text("X-API-Key").tag(2)
                }
                }
                if endpoint.anonymous != true {
                    SecureField("Токен или ключ, если нужен", text: $endpoint.token)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                }
                if role == .catalog && endpoint.service == .kinopoisk {
                    Picker("Сортировка", selection: Binding(get: { endpoint.newest ?? false }, set: { endpoint.newest = $0 })) {
                        Text("По числу голосов").tag(false)
                        Text("Новинки по году").tag(true)
                    }
                    Stepper("Страница: \(endpoint.catalogPage ?? 1)", value: Binding(
                        get: { endpoint.catalogPage ?? 1 }, set: { endpoint.catalogPage = $0 }
                    ), in: 1...400)
                    TextField("ID жанра (необязательно)", text: Binding(get: { endpoint.genre ?? "" }, set: { endpoint.genre = $0 }))
                        .keyboardType(.numberPad)
                }
                if role == .posters {
                    if endpoint.service == .tmdb {
                        Picker("Размер", selection: Binding(get: { endpoint.size ?? "w500" }, set: { endpoint.size = $0 })) {
                            ForEach(["w342","w500","w780","original"], id: \.self) { Text($0).tag($0) }
                        }
                    }
                    TextField("Путь к картинке для проверки", text: Binding(get: { endpoint.sample ?? "" }, set: { endpoint.sample = $0 }))
                        .textInputAutocapitalization(.never)
                }
                Button("Проверить подключение") {
                    let snapshot = endpoint
                    checking = true
                    status = nil
                    Task {
                        defer { checking = false }
                        do {
                            try await snapshot.check(role)
                            if snapshot == endpoint { status = "Подключение установлено" }
                        } catch {
                            if snapshot == endpoint {
                                if error is APIError || error is ProviderError || error is APISettingsError {
                                    status = error.localizedDescription
                                } else { status = "Сервер недоступен" }
                            }
                        }
                    }
                }.disabled(checking).buttonStyle(.borderless)
                if let status { Text(status).font(.caption) }
                Toggle("Включено", isOn: $endpoint.enabled)
                Button("Удалить", role: .destructive) { endpoint = APIEndpoint() }
            }
        } header: {
            Text(role.title)
        } footer: {
            Text(hint)
        }.onChange(of: endpoint) { _ in status = nil }
    }

    private var hint: String {
        if endpoint.service.embedded { return "Корень API. Для проверки укажите ID доступного фильма. Качество выбирается в плеере поставщика." }
        if endpoint.service == .kinopoisk { return "Корень сервера без /api, авторизация X-API-Key" }
        if endpoint.service == .tmdb { return role == .posters ? "Адрес CDN с /t/p без размера" : "Адрес API с /3, авторизация Bearer" }
        switch role {
        case .catalog: return "Базовый URL для api/list и api/search"
        case .playback: return "Базовый URL для api/source/list и api/source/{id}"
        case .posters: return "Корневая папка постеров и фоновых изображений"
        case .metadata: return "Базовый URL для api/details/{type}/{id}"
        }
    }
}
