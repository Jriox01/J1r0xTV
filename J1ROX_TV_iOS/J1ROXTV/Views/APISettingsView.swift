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

    var body: some View {
        Section {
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
                Picker("Авторизация", selection: $endpoint.apiKey) {
                    Text("Bearer").tag(false)
                    Text("X-API-Key").tag(true)
                }
                SecureField("Токен или ключ, если нужен", text: $endpoint.token)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Toggle("Включено", isOn: $endpoint.enabled)
                Button("Удалить", role: .destructive) { endpoint = APIEndpoint() }
            }
        } header: {
            Text(role.title)
        } footer: {
            Text(hint)
        }
    }

    private var hint: String {
        switch role {
        case .catalog: return "Базовый URL для api/list и api/search"
        case .playback: return "Базовый URL для api/source/list и api/source/{id}"
        case .posters: return "Корневая папка постеров и фоновых изображений"
        case .metadata: return "Базовый URL для api/details/{type}/{id}"
        }
    }
}
