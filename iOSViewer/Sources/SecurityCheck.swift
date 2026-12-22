import SwiftUI
import UltraViewerProtocol
import WebKit

/// The answer of UltraViewer's last security check (its command 60). Like the
/// Windows client, every later registration sends it (field 27) until another
/// check replaces it. Kept for this launch only.
enum SecurityCheckAnswer {
    private static let lock = NSLock()
    nonisolated(unsafe) private static var stored = ""

    static var current: String {
        lock.lock(); defer { lock.unlock() }
        return stored
    }

    static func store(_ answer: String) {
        lock.lock(); stored = answer; lock.unlock()
    }
}

/// Shows the check's page; it completes on its own, as in the Windows client.
struct SecurityCheckSheet: View {
    let challenge: UltraViewerVerification.Challenge
    let onAnswer: (String) -> Void
    let onCancel: () -> Void
    @State private var attempt = 0
    @State private var loadError: String?
    @State private var isLoading = true

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 12) {
                Text("UltraViewer runs a quick security check for this device. This can happen after many connections in a short time. It completes on its own — just keep this window open for a moment.")
                    .font(.callout).foregroundStyle(.secondary)
                    .padding(.horizontal)
                ZStack {
                    if let url = pageURL {
                        SecurityCheckWebView(url: url, attempt: attempt, onAnswer: onAnswer,
                                             onLoading: { isLoading = $0; if $0 { loadError = nil } },
                                             onError: { loadError = $0 })
                    }
                    if let message = loadError ?? (pageURL == nil ? String(localized: "The security check page could not be opened.") : nil) {
                        VStack(spacing: 10) {
                            Label(message, systemImage: "exclamationmark.triangle.fill")
                                .foregroundStyle(.secondary).multilineTextAlignment(.center)
                            Button("Try again") { attempt += 1 }
                        }
                        .padding(20)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(Color(.systemBackground))
                    } else if isLoading {
                        ProgressView()
                    }
                }
            }
            .padding(.top, 8)
            .navigationTitle("Security check")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onCancel) }
                ToolbarItem(placement: .primaryAction) {
                    Button { attempt += 1 } label: { Label("Reload", systemImage: "arrow.clockwise") }
                }
            }
        }
        .interactiveDismissDisabled()
    }

    private var pageURL: URL? {
        let language = Locale.preferredLanguages.first?.hasPrefix("vi") == true ? "vi" : "en"
        return challenge.pageURL(language: language, clientVersion: RegistrationProfile.clientVersion)
    }
}

/// The Windows client shows the page in a WebBrowser that exposes
/// `window.external.FromJS_CaptchaCorrect(a, b)` and also polls the page for
/// `//captcha_correct::a::b||`. Both routes are provided here.
private struct SecurityCheckWebView: UIViewRepresentable {
    let url: URL
    let attempt: Int
    let onAnswer: (String) -> Void
    let onLoading: (Bool) -> Void
    let onError: (String) -> Void

    private static let handlerName = "hviewerSecurityCheck"
    /// UltraViewer's page branches on the embedded browser's capabilities. The
    /// Windows client hosts it in an Internet Explorer `WebBrowser` control, where
    /// `String.prototype.includes` does not exist; there the page's own script
    /// takes its automatic branch and calls `FromJS_CaptchaCorrect` immediately,
    /// so a real UltraViewer user never sees a captcha. WebKit has `includes`,
    /// which sends the page down its manual-captcha branch and then rejects every
    /// entered code. Presenting the same capability profile as the official client
    /// restores its normal behaviour: the check completes on its own.
    private static let bridge = """
    (function () {
      try { delete String.prototype.includes; } catch (e) {}
      var post = function (name, args) {
        try { window.webkit.messageHandlers.\(handlerName).postMessage({ name: String(name), args: Array.prototype.map.call(args, String) }); } catch (e) {}
      };
      var external = new Proxy({}, { get: function (target, name) {
        if (typeof name !== 'string' || name === 'then') { return undefined; }
        return function () { post(name, arguments); };
      } });
      try { Object.defineProperty(window, 'external', { value: external, configurable: true }); }
      catch (e) { try { window.external = external; } catch (e2) {} }
    })();
    """

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        let controller = configuration.userContentController
        controller.addUserScript(WKUserScript(source: Self.bridge, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        controller.add(context.coordinator, name: Self.handlerName)
        let view = WKWebView(frame: .zero, configuration: configuration)
        view.navigationDelegate = context.coordinator
        context.coordinator.load(url, attempt: attempt, in: view)
        return view
    }

    func updateUIView(_ view: WKWebView, context: Context) {
        context.coordinator.parent = self
        context.coordinator.load(url, attempt: attempt, in: view)
    }

    static func dismantleUIView(_ view: WKWebView, coordinator: Coordinator) {
        coordinator.stop()
        view.stopLoading()
        view.configuration.userContentController.removeScriptMessageHandler(forName: handlerName)
    }

    @MainActor
    final class Coordinator: NSObject, WKNavigationDelegate, WKScriptMessageHandler {
        var parent: SecurityCheckWebView
        private var loaded: (URL, Int)?
        private var poll: Timer?
        private var answered = false

        init(_ parent: SecurityCheckWebView) { self.parent = parent }

        func load(_ url: URL, attempt: Int, in view: WKWebView) {
            guard loaded?.0 != url || loaded?.1 != attempt else { return }
            loaded = (url, attempt); answered = false
            parent.onLoading(true)
            view.load(URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 30))
            poll?.invalidate()
            // The Windows client also reads the page, in case the callback is missed.
            poll = Timer.scheduledTimer(withTimeInterval: 1.5, repeats: true) { [weak self, weak view] _ in
                Task { @MainActor in
                    guard let self, let view else { return }
                    self.readPage(view)
                }
            }
        }

        func stop() { poll?.invalidate(); poll = nil }

        private func readPage(_ view: WKWebView) {
            guard !answered, !view.isLoading else { return }
            view.evaluateJavaScript("document.documentElement ? document.documentElement.outerHTML : ''") { [weak self] result, _ in
                guard let html = result as? String, let answer = UltraViewerVerification.answer(inPage: html) else { return }
                Task { @MainActor in self?.finish(answer) }
            }
        }

        private func finish(_ answer: String) {
            guard !answered else { return }
            answered = true; stop()
            parent.onAnswer(answer)
        }

        func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
            guard let body = message.body as? [String: Any], let name = body["name"] as? String,
                  name.caseInsensitiveCompare("FromJS_CaptchaCorrect") == .orderedSame,
                  let args = body["args"] as? [String], args.count >= 2,
                  let answer = UltraViewerVerification.validAnswer(args[1].trimmingCharacters(in: .whitespacesAndNewlines))
            else { return }
            finish(answer)
        }

        func webView(_ view: WKWebView, didFinish navigation: WKNavigation!) {
            parent.onLoading(false)
            readPage(view)
        }

        func webView(_ view: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            failed(error)
        }

        func webView(_ view: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            failed(error)
        }

        private func failed(_ error: Error) {
            if (error as NSError).code == NSURLErrorCancelled { return }
            parent.onLoading(false)
            parent.onError(String(localized: "The security check page could not be opened. Check the internet connection and try again."))
        }
    }
}
