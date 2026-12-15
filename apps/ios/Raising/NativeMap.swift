import NMapsMap
import UIKit
import WebKit

/// 지도 화면(/map)의 네이버 지도를 네이티브 SDK로 그린다. 규격은 docs/bridge.md의 "네이티브 지도"에 있다.
/// 웹뷰 안 맨 아래에 깔아서 웹의 지도 칸이 투명한 동안 비쳐 보이고, 웹 버튼이 없는 곳의 터치는 ShellWebView가 지도로 넘긴다
@MainActor
final class NativeMap: NSObject {
    private struct Sprite {
        let image: NMFOverlayImage
        let size: CGSize
        let anchor: CGPoint
        let captionOffset: CGFloat
    }

    private struct Spec: Equatable {
        let lat: Double
        let lng: Double
        let icon: String
        let selectedIcon: String?
        let caption: String
        let zIndex: Int
    }

    private struct CaptionStyle: Equatable {
        var size: CGFloat = 12
        var color = UIColor(hex: "#333333") ?? .black
        var haloColor = UIColor.white
    }

    // 고른 마커가 다른 마커에 가리지 않게 웹이 준 zIndex 위로 올린다.
    private static let selectedZIndex = 100_000
    // 네이티브 SDK는 타일 한 장이 512px이라 같은 범위를 JavaScript 지도보다 1 작은 줌으로 그린다. 웹과는 JavaScript 지도의 줌으로 주고받는다.
    private static let webZoomOffset = 1.0

    private weak var webView: WKWebView?
    private let emit: ([String: Any]) -> Void
    private var mapView: NMFMapView?
    private var isShown = false
    private var isReady = false
    private var failure: String?
    private var frame = CGRect.zero
    private var blocks: [CGRect] = []
    private var isInteractive = true
    private var sprites: [String: Sprite] = [:]
    private var spriteSerial = 0
    private var specs: [String: Spec] = [:]
    private var markers: [String: NMFMarker] = [:]
    private var selectedID: String?
    private var captionStyle = CaptionStyle()
    /// 카메라를 마지막으로 움직인 것이 사람의 손짓인지
    private var movedByUser = false
    /// 직접 알아챈 마커 탭. SDK가 늦게 같은 탭을 알려 오면 버린다
    private var lastQuickTap: (id: String, time: CFTimeInterval)?
    private static let quickTapWindow: CFTimeInterval = 0.6

    init(webView: WKWebView, emit: @escaping ([String: Any]) -> Void) {
        self.webView = webView
        self.emit = emit
        super.init()
        MapAuth.shared.observe(self) { [weak self] message in self?.fail(message) }
    }

    func handle(_ action: String, _ params: [String: Any]) throws -> Any? {
        switch action {
        case "show": return show(params)
        case "hide": hide()
        case "sprites": setSprites(params)
        case "markers": setMarkers(params)
        case "select": select(params.string("id"))
        case "location": setLocation(params)
        case "camera": try moveCamera(params)
        default: throw BridgeError(.unsupported)
        }
        return ["ok": true]
    }

    private func show(_ params: [String: Any]) -> [String: Any] {
        guard let webView else { return ["ready": false] }
        if let next = Self.rect(params["frame"]) { frame = next }
        blocks = (params["blocks"] as? [Any] ?? []).compactMap(Self.rect)
        isInteractive = params.bool("interactive") ?? true
        // 웹뷰는 자기 배경색을 문서를 그리는 뷰에도 칠해서, 바탕색이 남아 있으면 지도를 가린다. 지도를 보는 동안만 비운다.
        webView.backgroundColor = .clear
        webView.scrollView.backgroundColor = .clear
        if #available(iOS 15, *) { webView.underPageBackgroundColor = .clear }

        let mapView = mapView ?? makeMapView(in: webView, camera: params["camera"] as? [String: Any])
        if mapView.frame != frame { mapView.frame = frame }
        mapView.isHidden = false
        if let margin = params["logoMargin"] as? [String: Any] {
            mapView.logoMargin = UIEdgeInsets(top: 0, left: CGFloat(margin.double("left") ?? 0), bottom: CGFloat(margin.double("bottom") ?? 0), right: 0)
        }
        if !isShown {
            isShown = true
            // 웹은 지도 화면에 들어올 때마다 error를 새로 기다리는데, 인증은 처음 한 번만 해서 다시 알려 준다.
            if let failure { emit(["event": "error", "message": failure]) }
        }
        var result: [String: Any] = ["ready": isReady && failure == nil]
        if isReady { result["viewport"] = viewport(of: mapView) }
        return result
    }

    private func hide() {
        guard isShown else { return }
        isShown = false
        mapView?.isHidden = true
        webView?.backgroundColor = .surface
        webView?.scrollView.backgroundColor = .surface
        if #available(iOS 15, *) { webView?.underPageBackgroundColor = nil }
    }

    /// 지도 칸 안에서 웹 버튼이 없는 곳이면 지도가 터치를 받는다
    func hitTarget(_ point: CGPoint, in webView: WKWebView, with event: UIEvent?) -> UIView? {
        guard isShown, isInteractive, failure == nil, let mapView, frame.contains(point),
              !blocks.contains(where: { $0.contains(point) }) else { return nil }
        return mapView.hitTest(webView.convert(point, to: mapView), with: event) ?? mapView
    }

    private func makeMapView(in webView: WKWebView, camera: [String: Any]?) -> NMFMapView {
        let mapView = NMFMapView(frame: frame)
        mapView.isRotateGestureEnabled = false
        mapView.isTiltGestureEnabled = false
        mapView.logoAlign = .leftBottom
        // JavaScript 지도가 기기 언어와 상관없이 한국어라서 맞춘다.
        mapView.locale = "ko-KR"
        mapView.touchDelegate = self
        let tap = UITapGestureRecognizer(target: self, action: #selector(handleQuickTap(_:)))
        tap.cancelsTouchesInView = false
        tap.delaysTouchesEnded = false
        tap.delegate = self
        mapView.addGestureRecognizer(tap)
        mapView.addCameraDelegate(delegate: self)
        mapView.addLoadDelegate(delegate: self)
        if let camera, let lat = camera.double("lat"), let lng = camera.double("lng") {
            mapView.moveCamera(NMFCameraUpdate(position: NMFCameraPosition(NMGLatLng(lat: lat, lng: lng), zoom: (camera.double("zoom") ?? 14) - Self.webZoomOffset)))
        }
        // 웹 문서(스크롤뷰)보다 아래에 깔아서 웹의 검색창과 시트가 지도 위에 뜬다.
        webView.insertSubview(mapView, at: 0)
        self.mapView = mapView
        if mapView.loaded { ready(mapView) }
        return mapView
    }

    private func ready(_ mapView: NMFMapView) {
        guard !isReady else { return }
        isReady = true
        if failure == nil { emit(["event": "ready", "viewport": viewport(of: mapView)]) }
    }

    private func fail(_ message: String) {
        guard failure == nil else { return }
        failure = message
        if isShown { emit(["event": "error", "message": message]) }
    }

    private func viewport(of mapView: NMFMapView) -> [String: Any] {
        let position = mapView.cameraPosition
        let bounds = mapView.contentBounds
        return [
            "center": ["latitude": position.target.lat, "longitude": position.target.lng],
            "zoom": position.zoom + Self.webZoomOffset,
            "bounds": [
                "northEast": ["latitude": bounds.northEastLat, "longitude": bounds.northEastLng],
                "southWest": ["latitude": bounds.southWestLat, "longitude": bounds.southWestLng],
            ],
        ]
    }

    private func setSprites(_ params: [String: Any]) {
        for raw in params["sprites"] as? [[String: Any]] ?? [] {
            guard let key = raw.string("key"), let width = raw.double("width"), let height = raw.double("height"),
                  let image = DataURL.image(raw.string("uri"), width: CGFloat(width)) else { continue }
            spriteSerial += 1
            // 지도 SDK는 reuseIdentifier가 같으면 앞의 그림을 다시 써서, 같은 key를 새 그림으로 바꿀 때마다 이름을 달리한다.
            sprites[key] = Sprite(
                image: NMFOverlayImage(image: image, reuseIdentifier: "\(key)#\(spriteSerial)"),
                size: CGSize(width: width, height: height),
                anchor: CGPoint(x: raw.double("anchorX") ?? 0.5, y: raw.double("anchorY") ?? 1),
                captionOffset: CGFloat(raw.double("captionOffset") ?? 0))
        }
        markers.keys.forEach(render)
    }

    private func setMarkers(_ params: [String: Any]) {
        var next: [String: Spec] = [:]
        for raw in params["markers"] as? [[String: Any]] ?? [] {
            guard let id = raw.string("id"), let lat = raw.double("lat"), let lng = raw.double("lng"),
                  let icon = raw.string("icon") else { continue }
            next[id] = Spec(lat: lat, lng: lng, icon: icon, selectedIcon: raw.string("selectedIcon"),
                            caption: raw.string("caption") ?? "", zIndex: Int(raw.double("zIndex") ?? 0))
        }
        var style = CaptionStyle()
        if let raw = params["caption"] as? [String: Any] {
            if let size = raw.double("size") { style.size = CGFloat(size) }
            if let color = UIColor(hex: raw.string("color")) { style.color = color }
            if let color = UIColor(hex: raw.string("haloColor")) { style.haloColor = color }
        }
        let isRestyled = style != captionStyle
        captionStyle = style
        if params.keys.contains("selectedId") { selectedID = params.string("selectedId") }

        for id in markers.keys where next[id] == nil {
            markers.removeValue(forKey: id)?.mapView = nil
        }
        let previous = specs
        specs = next
        for (id, spec) in next where isRestyled || previous[id] != spec || markers[id] == nil {
            if markers[id] == nil { markers[id] = makeMarker(id: id) }
            render(id)
        }
        // 고른 마커가 바뀌었을 수 있어서, 고른 것과 그 앞에 골랐던 것의 그림을 다시 맞춘다.
        markers.keys.filter { next[$0] != nil && previous[$0] == next[$0] }.forEach(render)
    }

    private func makeMarker(id: String) -> NMFMarker {
        let marker = NMFMarker()
        // 지도의 빈 곳 탭(tap 이벤트)으로 번지지 않게 SDK가 알려 오는 마커 탭은 언제나 받아 둔다.
        marker.touchHandler = { [weak self] _ in
            guard let self else { return true }
            if let quick = lastQuickTap, quick.id == id, CACurrentMediaTime() - quick.time < Self.quickTapWindow { return true }
            tapMarker(id)
            return true
        }
        return marker
    }

    /// SDK는 두 번 탭(확대)이 아닌 것을 확인한 뒤에 마커 탭을 알려 줘서 손을 떼고 한참 뒤에 반응한다.
    /// 한 번 탭을 직접 받아서 그 자리의 마커를 찾는다
    @objc private func handleQuickTap(_ recognizer: UITapGestureRecognizer) {
        guard recognizer.state == .ended, let mapView else { return }
        let picked = mapView.pickAll(recognizer.location(in: mapView), withTolerance: 0).compactMap { $0 as? NMFMarker }
        guard let top = picked.max(by: { $0.zIndex < $1.zIndex }),
              let id = markers.first(where: { $0.value === top })?.key else { return }
        lastQuickTap = (id, CACurrentMediaTime())
        tapMarker(id)
    }

    /// 웹이 선택을 돌려보내기 전에 고른 그림으로 먼저 바꾼다. 웹이 보낼 select는 같은 값이라 그대로 지나간다
    private func tapMarker(_ id: String) {
        select(id)
        emit(["event": "markerTap", "id": id])
    }

    private func render(_ id: String) {
        guard let spec = specs[id], let marker = markers[id] else { return }
        let isSelected = id == selectedID
        let key = isSelected ? spec.selectedIcon ?? spec.icon : spec.icon
        // 그림이 아직 안 올라왔으면 올라올 때까지 지도에 걸지 않는다.
        guard let sprite = sprites[key] else {
            marker.mapView = nil
            return
        }
        marker.position = NMGLatLng(lat: spec.lat, lng: spec.lng)
        marker.iconImage = sprite.image
        marker.width = sprite.size.width
        marker.height = sprite.size.height
        marker.anchor = sprite.anchor
        marker.captionText = spec.caption
        marker.captionTextSize = captionStyle.size
        marker.captionColor = captionStyle.color
        marker.captionHaloColor = captionStyle.haloColor
        marker.captionOffset = sprite.captionOffset
        marker.zIndex = isSelected ? Self.selectedZIndex : spec.zIndex
        if marker.mapView == nil { marker.mapView = mapView }
    }

    private func select(_ id: String?) {
        let previous = selectedID
        selectedID = id
        [previous, id].compactMap { $0 }.forEach(render)
    }

    private func setLocation(_ params: [String: Any]) {
        guard let overlay = mapView?.locationOverlay else { return }
        guard let lat = params.double("lat"), let lng = params.double("lng") else {
            overlay.hidden = true
            return
        }
        overlay.location = NMGLatLng(lat: lat, lng: lng)
        overlay.hidden = false
    }

    private func moveCamera(_ params: [String: Any]) throws {
        guard let lat = params.double("lat"), let lng = params.double("lng") else {
            throw BridgeError(.invalidParams, "lat, lng가 필요합니다")
        }
        guard let mapView else { return }
        let target = NMGLatLng(lat: lat, lng: lng)
        let update = params.double("zoom").map { NMFCameraUpdate(scrollTo: target, zoomTo: $0 - Self.webZoomOffset) } ?? NMFCameraUpdate(scrollTo: target)
        if params.bool("animated") ?? true { update.animation = .easeOut }
        mapView.moveCamera(update)
    }

    private static func rect(_ raw: Any?) -> CGRect? {
        guard let raw = raw as? [String: Any], let x = raw.double("x"), let y = raw.double("y"),
              let width = raw.double("width"), let height = raw.double("height") else { return nil }
        return CGRect(x: x, y: y, width: width, height: height)
    }
}

extension NativeMap: UIGestureRecognizerDelegate {
    // SDK의 끌기와 확대 손짓을 막지 않고 같이 받는다.
    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool {
        true
    }
}

extension NativeMap: NMFMapViewCameraDelegate, NMFMapViewTouchDelegate, NMFMapViewLoadDelegate {
    nonisolated func mapViewDidFinishLoadingMap(_ mapView: NMFMapView) {
        MainActor.assumeIsolated { ready(mapView) }
    }

    nonisolated func mapView(_ mapView: NMFMapView, cameraWillChangeByReason reason: Int, animated: Bool) {
        MainActor.assumeIsolated { movedByUser = reason == NMFMapChangedByGesture }
    }

    nonisolated func mapViewCameraIdle(_ mapView: NMFMapView) {
        MainActor.assumeIsolated {
            guard isReady else { return }
            emit(["event": "idle", "viewport": viewport(of: mapView), "byUser": movedByUser])
            movedByUser = false
        }
    }

    nonisolated func mapView(_ mapView: NMFMapView, didTapMap latlng: NMGLatLng, point: CGPoint) {
        MainActor.assumeIsolated {
            // 직접 알아챈 마커 탭을 SDK는 빈 곳 탭으로 볼 수 있다. 그러면 웹이 고른 것을 풀어 버린다.
            if let quick = lastQuickTap, CACurrentMediaTime() - quick.time < Self.quickTapWindow { return }
            emit(["event": "tap"])
        }
    }
}

/// 네이버 지도 SDK의 인증 결과. 인증은 앱에서 한 번만 해서 지도마다 따로 듣지 못하고 여기서 나눠 준다
@MainActor
final class MapAuth: NSObject, NMFAuthManagerDelegate {
    static let shared = MapAuth()

    private var failure: String?
    private var observers: [(owner: () -> AnyObject?, notify: (String) -> Void)] = []

    func start() {
        NMFAuthManager.shared().delegate = self
        NMFAuthManager.shared().client = NMFNcpKeyClient(ncpKeyId: AppConfig.naverMapClientID)
    }

    func observe(_ owner: AnyObject, _ notify: @escaping (String) -> Void) {
        observers.append((owner: { [weak owner] in owner }, notify: notify))
        if let failure { notify(failure) }
    }

    nonisolated func authorized(_ state: NMFAuthState, error: Error?) {
        guard state == .unauthorized || error != nil else { return }
        let message = error?.localizedDescription ?? "네이버 지도 인증에 실패했습니다"
        // 지도 SDK가 인증 결과를 자기 네트워크 큐에서 알려 준다.
        Task { @MainActor in
            failure = message
            observers.removeAll { $0.owner() == nil }
            observers.forEach { $0.notify(message) }
        }
    }
}
