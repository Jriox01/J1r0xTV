import Foundation
import Combine

@MainActor final class AppViewModel: ObservableObject {
    @Published var movies:[MediaItem]=[]; @Published var series:[MediaItem]=[]; @Published var searchResults:[MediaItem]=[]
    @Published var isLoading=false; @Published var errorMessage:String?; @Published var playback:PlaybackSelection?
    let catalog=CatalogService(), searchService=SearchService(), detailsService=DetailsService(), streaming=StreamingService(), library:LibraryStore
    private var searchTask:Task<Void,Never>?
    let watchTogether = WatchTogetherManager()
    init(library:LibraryStore){
        self.library=library
        watchTogether.onOpen = { [weak self] in self?.playback = $0 }
        watchTogether.startListening()
    }
    private var generation = UUID()

    func settingsChanged() {
        generation = UUID()
        searchTask?.cancel()
        movies = []; series = []; searchResults = []
        errorMessage = nil
        isLoading = false
        Task { await loadHome() }
    }

    func loadHome() async {
        guard (try? APIConfig.endpoint(.catalog)) != nil else { return }
        let current = generation
        isLoading = true
        errorMessage = nil
        defer { if current == generation { isLoading = false } }
        do {
            async let m = catalog.catalog(type: "movie")
            async let s = catalog.catalog(type: "tv")
            let results = try await (m, s)
            guard current == generation else { return }
            (movies, series) = results
        } catch {
            if current == generation { errorMessage = "Не удалось загрузить каталог" }
        }
    }
    func search(_ query:String){ searchTask?.cancel(); guard !query.trimmingCharacters(in:.whitespaces).isEmpty else {searchResults=[];return}; searchTask=Task { try? await Task.sleep(for:.milliseconds(450)); guard !Task.isCancelled else{return}; isLoading=true; do{let results=try await searchService.search(query);guard !Task.isCancelled else{return};searchResults=results}catch{guard !Task.isCancelled else{return};errorMessage="Не удалось выполнить поиск"};isLoading=false } }
    func continueWatching(_ entry: WatchProgressEntity) async {
        guard let media = library.media(from: entry.rawJSON) else { return }
        if let local = DownloadManager.shared.records.first(where: {
            $0.state == .completed && $0.media.id == media.id && $0.media.mediaType == media.mediaType &&
            ($0.season ?? "") == entry.season && ($0.episode ?? "") == entry.episode &&
            ($0.translationID ?? "") == entry.translationID && ($0.sourceID ?? "") == entry.sourceID
        }) {
            playback = DownloadManager.shared.playback(local.id, resumeAt: entry.position)
            return
        }
        do {
            playback = try await streaming.resolve(.init(media: media, sourceID: entry.sourceID,
                translationID: entry.translationID, season: entry.season.isEmpty ? nil : entry.season,
                episode: entry.episode.isEmpty ? nil : entry.episode, resumeAt: entry.position))
        } catch { errorMessage = error.localizedDescription }
    }
}
