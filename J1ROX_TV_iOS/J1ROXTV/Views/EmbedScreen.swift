import SwiftUI
import WebKit

// An iframe is an HTML document. It must never enter AVPlayer or the download queue.
struct EmbedScreen: View {
    let selection: PlaybackSelection
    let library: LibraryStore
    @Environment(\.dismiss) private var dismiss
    @State private var failed = false

    var body: some View {
        ZStack(alignment: .topTrailing) {
            Color.black.ignoresSafeArea()
            if failed {
                Text("Плеер поставщика недоступен").frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                EmbeddedPage(selection: selection, library: library, failed: $failed)
            }
            Button { dismiss() } label: {
                Image(systemName: "xmark.circle.fill").font(.title).padding()
            }.foregroundStyle(.white).accessibilityLabel("Закрыть")
        }
    }
}

private struct EmbeddedPage: UIViewRepresentable {
    let selection: PlaybackSelection
    let library: LibraryStore
    @Binding var failed: Bool

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.allowsInlineMediaPlayback = true
        let time = selection.request.resumeAt
        let start = time.isFinite && time > 0 ? time : 0
        let script = """
        (() => {
          const videos = new WeakSet();
          let last = 0;
          function report(event) {
            const v = event.target;
            if (!(v instanceof HTMLVideoElement) || !Number.isFinite(v.duration) || v.duration <= 0) return;
            if (!videos.has(v)) {
              videos.add(v);
              if (\(start) > 0 && \(start) < v.duration - 5) v.currentTime = \(start);
            }
            if (event.type === 'timeupdate' && Date.now() - last < 5000) return;
            last = Date.now();
            window.webkit.messageHandlers.progress.postMessage([v.currentTime, v.duration, v.ended ? 1 : 0]);
          }
          for (const event of ['playing','timeupdate','pause','ended']) document.addEventListener(event,report,true);
        })();
        """
        let controller = config.userContentController
        controller.add(context.coordinator, contentWorld: .defaultClient, name: "progress")
        controller.addUserScript(WKUserScript(source: script, injectionTime: .atDocumentStart,
                                              forMainFrameOnly: true, in: .defaultClient))
        let web = WKWebView(frame: .zero, configuration: config)
        web.navigationDelegate = context.coordinator
        web.load(URLRequest(url: selection.source.url))
        return web
    }

    func updateUIView(_ view: WKWebView, context: Context) {}
    static func dismantleUIView(_ view: WKWebView, coordinator: Coordinator) {
        view.navigationDelegate = nil
        view.configuration.userContentController.removeAllScriptMessageHandlers()
        view.stopLoading()
        view.pauseAllMediaPlayback(completionHandler: nil)
    }

    @MainActor final class Coordinator: NSObject, WKNavigationDelegate, WKScriptMessageHandler {
        let page: EmbeddedPage
        var started = false
        init(_ page: EmbeddedPage) { self.page = page }

        func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            guard let frame = action.targetFrame, let url = action.request.url,
                  url.scheme == "https", url.user == nil, url.password == nil else {
                decisionHandler(.cancel)
                return
            }
            let origin = page.selection.source.url
            let allowed = !frame.isMainFrame || (url.host == origin.host && url.port == origin.port)
            decisionHandler(allowed ? .allow : .cancel)
            if !allowed && webView.url == nil { page.failed = true }
        }

        func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
                     decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
            if response.isForMainFrame, let http = response.response as? HTTPURLResponse,
               !(200..<300).contains(http.statusCode) || !response.canShowMIMEType {
                decisionHandler(.cancel)
                page.failed = true
            } else { decisionHandler(.allow) }
        }
        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            if (error as NSError).code != NSURLErrorCancelled { page.failed = true }
        }
        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            if (error as NSError).code != NSURLErrorCancelled { page.failed = true }
        }
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard message.frameInfo.isMainFrame, let values = message.body as? [NSNumber], values.count == 3 else { return }
            let seconds = values[0].doubleValue, duration = values[1].doubleValue
            guard seconds.isFinite, duration.isFinite, seconds > 0, seconds <= duration else { return }
            if !started {
                page.library.beginPlayback(page.selection)
                started = true
            }
            if values[2].boolValue {
                page.library.playbackEnded(page.selection)
            } else {
                page.library.save(page.selection, position: seconds, duration: duration)
            }
        }
    }
}
