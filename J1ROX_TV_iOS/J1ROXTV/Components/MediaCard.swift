import SwiftUI

struct MediaCard:View {
    let item:MediaItem; var progress:Double=0
    @State private var mappedPoster: URL?

    private func resolvePoster() async {
        mappedPoster = nil
        guard item.raw["kinopoisk_id"] != nil, item.raw["tmdb_id"] == nil,
              (try? APIConfig.endpoint(.posters).service) == .tmdb,
              let api = try? APIConfig.endpoint(.metadata), api.service == .tmdb else { return }
        let imdb = item.raw.text("imdb_id")
        guard let result = try? await TMDBAPI(endpoint: api).resolve(imdb: imdb, type: item.mediaType),
              !Task.isCancelled, !result.text("poster_path").isEmpty else { return }
        mappedPoster = URL(string: result.text("poster_path"))
    }
    var body:some View { VStack(alignment:.leading,spacing:6){ZStack(alignment:.bottom){CachedAsyncImage(url:mappedPoster ?? URL(string:item.posterURL),contentMode:.fill).task(id: item) { await resolvePoster() }.frame(width:145,height:215).clipped().clipShape(RoundedRectangle(cornerRadius:12));if progress>0{ProgressView(value:progress).tint(.red).padding(6)}};Text(item.title).font(.subheadline.weight(.semibold)).lineLimit(1).frame(width:145,alignment:.leading);HStack{Text(item.year);Spacer();if !item.rating.isEmpty{Label(item.rating,systemImage:"star.fill").foregroundStyle(.yellow)}}.font(.caption).foregroundStyle(.secondary).frame(width:145)} }
}
struct MediaRow:View {
    let title:String;let items:[MediaItem]
    var body:some View{VStack(alignment:.leading,spacing:12){Text(title).font(.title2.bold()).padding(.horizontal);ScrollView(.horizontal,showsIndicators:false){LazyHStack(spacing:14){ForEach(items){item in NavigationLink(value:item){MediaCard(item:item)}.buttonStyle(.plain)}}.padding(.horizontal)}}}
}
