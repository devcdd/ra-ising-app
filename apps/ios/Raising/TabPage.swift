import Lottie
import UIKit
import WebKit

/// 지도 칸 안에서 웹 버튼이 없는 곳을 누르면 밑에 깔린 지도가 터치를 받게 한다
final class ShellWebView: WKWebView {
    weak var nativeMap: NativeMap?

    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        nativeMap?.hitTarget(point, in: self, with: event) ?? super.hitTest(point, with: event)
    }
}

/// 탭 하나의 화면. 웹뷰를 하나 들고 있고, 그 웹뷰가 보낸 메시지를 처리한다.
/// 탭을 처음 고를 때 뷰가 만들어지면서 웹을 읽고, 그 뒤로는 탭을 옮겨도 다시 읽지 않는다
@MainActor
final class TabPageController: UIViewController {
    private(set) var item: TabItem
    private unowned let shell: ShellTabBarController
    private(set) var webView: ShellWebView?
    private var nativeMap: NativeMap?
    private var sheetDrag: SheetDrag?
    private var loadingView: UIView?
    private var errorView: UIView?
    private var isLoaded = false
    /// 다 읽기 전에 받은 NAVIGATE. 읽은 뒤에 보낸다
    private var pendingPath: String?
    private var pendingEvents: [[String: Any]] = []
    private var geoWatches: [String: Geo.Watch] = [:]
    private var statusBarStyle: UIStatusBarStyle = .default
    private var hasSentInsetsOnRoute = false

    /// 마지막 ROUTE_CHANGED의 activeTab. 아직 받지 못했으면 이 탭으로 친다
    private(set) var routeTab: String?
    private(set) var isRootOfTab = true
    /// SET_TAB_BAR로 화면 전체를 덮는 중인지
    private(set) var isImmersive = false
    /// nav.state의 slideBack. 웹이 앞 화면을 쌓아 둬서 앱이 밀어 돌아갈 수 있을 때다
    private(set) var allowsSwipeBack = false

    var isTabRoute: Bool { routeTab != nil }

    init(item: TabItem, shell: ShellTabBarController) {
        self.item = item
        self.shell = shell
        routeTab = item.key
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func update(item: TabItem) {
        self.item = item
    }

    override var preferredStatusBarStyle: UIStatusBarStyle { statusBarStyle }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .surface
    }

    override func viewWillLayoutSubviews() {
        super.viewWillLayoutSubviews()
        // 창에 붙기 전에는 safe area를 몰라서 __RAISING_APP__의 insets가 0으로 들어간다.
        if webView == nil, view.window != nil { makeWebView() }
    }

    private func makeWebView() {
        let configuration = WKWebViewConfiguration()
        configuration.allowsInlineMediaPlayback = true
        configuration.mediaTypesRequiringUserActionForPlayback = []
        configuration.userContentController.addUserScript(
            WKUserScript(source: bootstrapScript(), injectionTime: .atDocumentStart, forMainFrameOnly: true))
        configuration.userContentController.add(ScriptBridge(page: self), name: "raising")

        let webView = ShellWebView(frame: view.bounds, configuration: configuration)
        webView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        webView.customUserAgent = AppConfig.userAgent
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = false
        webView.allowsLinkPreview = false
        // 지도를 보는 동안 배경을 비워야 해서 불투명을 끄고, 평소에는 웹의 바탕색을 깔아 둔다.
        webView.isOpaque = false
        webView.backgroundColor = .surface
        webView.scrollView.backgroundColor = .surface
        webView.scrollView.bounces = false
        // 위아래 여백은 웹이 SAFE_AREA_INSETS로 받은 값으로 직접 잡는다.
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        #if DEBUG
        if #available(iOS 16.4, *) { webView.isInspectable = true }
        #endif
        view.insertSubview(webView, at: 0)
        self.webView = webView
        isLoaded = false
        allowsSwipeBack = false
        showLoading()
        if let url = AppConfig.url(path: item.path) { webView.load(URLRequest(url: url)) }
    }

    private func bootstrapScript() -> String {
        let insets = shell.deviceInsets
        let app: [String: Any] = [
            "platform": "ios",
            "appVersion": AppConfig.version,
            "build": AppConfig.build,
            "shell": "native",
            "bridgeProtocol": Bridge.protocolVersion,
            "insets": ["top": insets.top, "bottom": insets.bottom, "left": 0, "right": 0],
            "tabBar": ["native": true, "height": shell.barHeight],
            "capabilities": Bridge.capabilities,
            "openURLSchemes": AppConfig.openURLSchemes,
            "tab": item.key,
        ]
        guard let url = Bundle.main.url(forResource: "bootstrap", withExtension: "js"),
              let source = try? String(contentsOf: url, encoding: .utf8), let json = Bridge.json(app) else {
            fatalError("bootstrap.js가 번들에 없습니다")
        }
        return source.replacingOccurrences(of: "/*__APP_JSON__*/ null", with: json)
    }


    func emit(_ topic: String, _ payload: Any? = nil, queuesUntilLoaded: Bool = false) {
        let envelope = Bridge.event(topic, payload)
        guard isLoaded else {
            if queuesUntilLoaded, pendingEvents.count < 20 { pendingEvents.append(envelope) }
            return
        }
        send(envelope)
    }

    private func send(_ envelope: [String: Any]) {
        guard let script = Bridge.receiveScript(envelope) else { return }
        webView?.evaluateJavaScript(script)
    }

    func navigate(to path: String) {
        guard AppConfig.url(path: path) != nil else { return }
        guard isLoaded else {
            pendingPath = path
            return
        }
        emit(Bridge.Topic.navigate, ["path": path])
    }

    /// 탭바가 이 웹뷰를 가리는 만큼을 아래 여백으로 알린다
    func sendInsets() {
        let insets = shell.deviceInsets
        let bottom = isTabRoute && !isImmersive ? shell.barHeight + insets.bottom : insets.bottom
        emit(Bridge.Topic.safeAreaInsets, ["insets": ["top": insets.top, "bottom": bottom, "left": 0, "right": 0]])
    }

    /// 웹의 함수를 부르고 true로 답하는지 기다린다. 웹이 제때 답하지 않으면 false다
    func asksWeb(_ call: String, arguments: [String: Any] = [:], timeout: TimeInterval) async -> Bool {
        guard isLoaded, let webView else { return false }
        return await withCheckedContinuation { continuation in
            var isAnswered = false
            let answer = { (value: Bool) in
                guard !isAnswered else { return }
                isAnswered = true
                continuation.resume(returning: value)
            }
            webView.callAsyncJavaScript("return (await \(call)) === true", arguments: arguments, in: nil, in: .page) { result in
                answer((try? result.get()) as? Bool ?? false)
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + timeout) { answer(false) }
        }
    }


    fileprivate func receive(_ body: Any) {
        guard let text = body as? String, let data = text.data(using: .utf8),
              let message = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        if let type = message.string("type"), type.hasPrefix("GEO_") {
            handleGeoShim(type, message)
            return
        }
        guard (message["v"] as? NSNumber)?.intValue == Bridge.envelopeVersion else { return }
        switch message.string("kind") {
        case "event":
            guard let topic = message.string("topic") else { return }
            handleEvent(topic, message["payload"] as? [String: Any] ?? [:])
        case "rpc.request":
            guard let id = message.string("id"), let method = message.string("method") else { return }
            let params = message["params"] as? [String: Any] ?? [:]
            Task {
                do {
                    let result = try await Rpc.handle(method, params, page: self, shell: self.shell)
                    self.send(Bridge.response(id: id, result: result))
                } catch let error as BridgeError {
                    self.send(Bridge.failure(id: id, error: error))
                } catch {
                    self.send(Bridge.failure(id: id, error: BridgeError(.native, error.localizedDescription)))
                }
            }
        default:
            break
        }
    }

    private func handleEvent(_ topic: String, _ payload: [String: Any]) {
        switch topic {
        case Bridge.Topic.routeChanged:
            let wasTabRoute = isTabRoute
            routeTab = payload.string("activeTab")
            isRootOfTab = payload.bool("isRootOfTab") ?? false
            shell.routeChanged(on: self)
            // 문서를 다 읽었을 때 보낸 여백은 웹의 리스너가 붙기 전이라 놓칠 수 있어서, 웹이 처음 화면을 알려 올 때 한 번 더 보낸다.
            if wasTabRoute != isTabRoute || !hasSentInsetsOnRoute { sendInsets() }
            hasSentInsetsOnRoute = true
        case Bridge.Topic.setTabBar:
            let hidden = payload.bool("hidden") ?? false
            guard hidden != isImmersive else { return }
            isImmersive = hidden
            shell.updateBar()
            sendInsets()
        case Bridge.Topic.switchTab:
            guard let key = payload.string("tab"), let path = payload.string("path") else { return }
            shell.switchTab(to: key, path: path)
        case Bridge.Topic.setStatusBar:
            statusBarStyle = switch payload.string("style") {
            case "light-content": .lightContent
            case "dark-content": .darkContent
            default: .default
            }
            setNeedsStatusBarAppearanceUpdate()
        case Bridge.Topic.navState:
            allowsSwipeBack = payload.bool("slideBack") ?? false
        default:
            break
        }
    }

    private func handleGeoShim(_ type: String, _ message: [String: Any]) {
        guard let id = message.string("id") else { return }
        let options = message["options"] as? [String: Any] ?? [:]
        let jsID = Bridge.jsString(id)
        switch type {
        case "GEO_GET_CURRENT":
            Task {
                do {
                    let location = try await Geo.shared.current(options)
                    self.runGeo("resolve", jsID, Geo.coords(location))
                } catch {
                    self.runGeo("reject", jsID, Geo.shimError(error))
                }
            }
        case "GEO_WATCH":
            geoWatches[id]?.cancel()
            geoWatches[id] = Geo.shared.watch(options) { [weak self] result in
                switch result {
                case .success(let location): self?.runGeo("update", jsID, Geo.coords(location))
                case .failure(let error): self?.runGeo("fail", jsID, Geo.shimError(error))
                }
            }
        case "GEO_CLEAR_WATCH":
            geoWatches.removeValue(forKey: id)?.cancel()
        default:
            break
        }
    }

    private func runGeo(_ function: String, _ jsID: String, _ value: [String: Any]) {
        guard let json = Bridge.json(value) else { return }
        webView?.evaluateJavaScript("window.__RAISING_GEO__&&window.__RAISING_GEO__.\(function)(\(jsID),\(json));true;")
    }

    func watchGeo(id: String, _ options: [String: Any]) {
        geoWatches[id]?.cancel()
        geoWatches[id] = Geo.shared.watch(options) { [weak self] result in
            guard case .success(let location) = result else { return }
            self?.emit(Bridge.Topic.geoWatchUpdate, [
                "watchId": id, "latitude": location.coordinate.latitude, "longitude": location.coordinate.longitude,
            ])
        }
    }

    func clearGeoWatch(id: String) {
        geoWatches.removeValue(forKey: id)?.cancel()
    }

    func map() -> NativeMap? {
        guard let webView else { return nil }
        if let nativeMap { return nativeMap }
        let map = NativeMap(webView: webView) { [weak self] payload in
            self?.emit(Bridge.Topic.mapEvent, payload)
        }
        webView.nativeMap = map
        nativeMap = map
        return map
    }

    func sheetDragger() -> SheetDrag? {
        guard let webView else { return nil }
        if let sheetDrag { return sheetDrag }
        let drag = SheetDrag(webView: webView, page: self)
        sheetDrag = drag
        return drag
    }


    private func showLoading() {
        guard loadingView == nil else { return }
        let cover = UIView(frame: view.bounds)
        cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        cover.backgroundColor = .surface
        let animation = LottieAnimationView(name: "loading")
        animation.loopMode = .loop
        animation.frame = CGRect(x: 0, y: 0, width: 100, height: 100)
        animation.center = CGPoint(x: cover.bounds.midX, y: cover.bounds.midY)
        animation.autoresizingMask = [.flexibleLeftMargin, .flexibleRightMargin, .flexibleTopMargin, .flexibleBottomMargin]
        animation.play()
        cover.addSubview(animation)
        view.addSubview(cover)
        loadingView = cover
    }

    private func hideLoading() {
        guard let cover = loadingView else { return }
        loadingView = nil
        UIView.animate(withDuration: 0.2, animations: { cover.alpha = 0 }, completion: { _ in cover.removeFromSuperview() })
    }

    private func showError() {
        hideLoading()
        guard errorView == nil else { return }
        let cover = UIView(frame: view.bounds)
        cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        cover.backgroundColor = .surface

        let label = UILabel()
        label.text = "연결에 실패했습니다"
        label.font = .systemFont(ofSize: 16, weight: .medium)
        label.textColor = UIColor(hex: "#333333")

        var configuration = UIButton.Configuration.filled()
        configuration.title = "다시 시도"
        configuration.baseBackgroundColor = .brand
        configuration.baseForegroundColor = .white
        configuration.contentInsets = NSDirectionalEdgeInsets(top: 10, leading: 20, bottom: 10, trailing: 20)
        let button = UIButton(configuration: configuration, primaryAction: UIAction { [weak self] _ in self?.reload() })

        let stack = UIStackView(arrangedSubviews: [label, button])
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        cover.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.centerXAnchor.constraint(equalTo: cover.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: cover.centerYAnchor),
        ])
        view.addSubview(cover)
        errorView = cover
    }

    private func reload() {
        errorView?.removeFromSuperview()
        errorView = nil
        showLoading()
        guard let webView else { return }
        if webView.url == nil, let url = AppConfig.url(path: item.path) {
            webView.load(URLRequest(url: url))
        } else {
            webView.reload()
        }
    }

    /// 연결이 돌아오면 실패 화면에 머물러 있던 탭을 다시 읽는다
    func retryIfFailed() {
        if errorView != nil { reload() }
    }
}

extension TabPageController: WKNavigationDelegate {
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction) async -> WKNavigationActionPolicy {
        guard let url = navigationAction.request.url, let scheme = url.scheme?.lowercased() else { return .cancel }
        // 로그인이 카카오, 네이버, 구글, 애플 사이트에 다녀와서 http와 https는 어느 사이트든 이 웹뷰에서 연다.
        if ["http", "https", "about", "blob", "data"].contains(scheme) { return .allow }
        if navigationAction.targetFrame?.isMainFrame != false { await UIApplication.shared.open(url) }
        return .cancel
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        // 새 문서에는 앞 화면을 깔아 줄 함수가 아직 없다. 웹이 nav.state를 다시 보낼 때까지 밀지 않는다.
        allowsSwipeBack = false
        hasSentInsetsOnRoute = false
        sheetDrag?.reset()
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        isLoaded = true
        hideLoading()
        sendInsets()
        let events = pendingEvents
        pendingEvents = []
        events.forEach(send)
        #if DEBUG
        if let script = DebugScript.take(tab: item.key) { webView.evaluateJavaScript(script) }
        #endif
        guard let path = pendingPath else { return }
        pendingPath = nil
        emit(Bridge.Topic.navigate, ["path": path])
        // 웹의 리스너가 늦게 붙으면 처음 보낸 것을 놓쳐서 한 번 더 보낸다.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
            self?.emit(Bridge.Topic.navigate, ["path": path])
        }
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        fail(error)
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        fail(error)
    }

    private func fail(_ error: Error) {
        let error = error as NSError
        // 다른 주소로 넘어가면서 끊긴 것과 OS에 넘긴 주소는 실패가 아니다.
        if error.domain == NSURLErrorDomain, error.code == NSURLErrorCancelled { return }
        if error.domain == "WebKitErrorDomain", error.code == 102 { return }
        if !isLoaded { showError() }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        isLoaded = false
        allowsSwipeBack = false
        showLoading()
        webView.reload()
    }
}

extension TabPageController: WKUIDelegate {
    // target="_blank"와 window.open은 새 창을 만들지 않고 같은 웹뷰에서 연다.
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if navigationAction.targetFrame == nil { webView.load(navigationAction.request) }
        return nil
    }

    func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "확인", style: .default) { _ in continuation.resume() })
            present(alert, orResume: { continuation.resume() })
        }
    }

    func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo) async -> Bool {
        await withCheckedContinuation { continuation in
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "취소", style: .cancel) { _ in continuation.resume(returning: false) })
            alert.addAction(UIAlertAction(title: "확인", style: .default) { _ in continuation.resume(returning: true) })
            present(alert, orResume: { continuation.resume(returning: false) })
        }
    }

    // 화면에 없는 탭의 웹이 띄운 창은 보여 줄 수 없어서 바로 닫힌 것으로 답한다.
    private func present(_ alert: UIAlertController, orResume resume: () -> Void) {
        guard view.window != nil, let presenter = UIApplication.shared.topViewController else {
            resume()
            return
        }
        presenter.present(alert, animated: true)
    }
}

/// WKUserContentController는 핸들러를 강하게 쥐고 있어서 화면과 서로 붙잡지 않게 사이에 둔다
private final class ScriptBridge: NSObject, WKScriptMessageHandler {
    private weak var page: TabPageController?

    init(page: TabPageController) {
        self.page = page
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        // 로그인하러 간 다른 사이트와 iframe이 보낸 메시지는 버린다.
        guard message.frameInfo.isMainFrame, AppConfig.isOwnOrigin(message.frameInfo.securityOrigin) else { return }
        page?.receive(message.body)
    }
}

#if DEBUG
/// 시뮬레이터에서 손대지 않고 화면을 옮겨 보려고 Debug 빌드에만 둔다.
/// simctl launch <기기> <번들 ID> -RaisingDebugTab map -RaisingDebugScript "<JS>"로 켜면 그 탭으로 시작해서, 그 탭을 처음 읽었을 때 JS를 한 번 돌린다.
/// 탭을 주지 않으면 home이다. 값이 "("나 "{"로 시작하면 실행 인자가 plist로 읽혀서 문자열로 들어오지 않는다
@MainActor
enum DebugScript {
    static let tab = UserDefaults.standard.string(forKey: "RaisingDebugTab") ?? "home"
    private static var pending = UserDefaults.standard.string(forKey: "RaisingDebugScript")

    static func take(tab key: String) -> String? {
        guard key == tab else { return nil }
        defer { pending = nil }
        return pending
    }
}
#endif
