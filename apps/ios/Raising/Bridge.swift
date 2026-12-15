import Foundation

/// 웹과 주고받는 봉투. 규격은 docs/bridge.md에 있다
enum Bridge {
    static let envelopeVersion = 1
    static let protocolVersion = 1

    enum Topic {
        static let routeChanged = "ROUTE_CHANGED"
        static let setTabBar = "SET_TAB_BAR"
        static let switchTab = "SWITCH_TAB"
        static let setStatusBar = "SET_STATUS_BAR"
        static let backState = "back.state"
        static let navState = "nav.state"

        static let navigate = "NAVIGATE"
        static let scrollTop = "scroll.top"
        static let safeAreaInsets = "SAFE_AREA_INSETS"
        static let keyboard = "KEYBOARD"
        static let appLifecycle = "app.lifecycle"
        static let tabFocus = "tab.focus"
        static let netStatus = "net.status"
        static let geoWatchUpdate = "geo.watch.update"
        static let mapEvent = "map.event"
        static let notificationOpened = "notification.opened"
    }

    /// __RAISING_APP__.capabilities에 넣는 이름. 웹은 여기 있는 것만 부른다
    static let capabilities = [
        "system.getInfo", "geo.getCurrent", "geo.watch", "geo.clearWatch", "net.getStatus",
        "haptic.impact", "haptic.notification", "haptic.selection",
        "share.open", "kakao.share", "openURL", "browser.open", "clipboard.write", "clipboard.read",
        "storage.get", "storage.set", "storage.remove", "permissions.query", "permissions.request",
        "app.openSettings", "app.requestReview", "app.setBadge", "theme.set", "image.save",
        "notification.schedule", "notification.cancel", "notification.list", "tabs.set",
        "nav.slideIn", "nav.slideBack", "nav.swipeBack", "events.tabFocus",
        "map.show", "map.hide", "map.sprites", "map.markers", "map.select", "map.location", "map.camera",
        "sheet.handle",
    ]

    static func event(_ topic: String, _ payload: Any?) -> [String: Any] {
        var envelope: [String: Any] = ["v": envelopeVersion, "kind": "event", "topic": topic, "ts": now()]
        if let payload { envelope["payload"] = payload }
        return envelope
    }

    static func response(id: String, result: Any?) -> [String: Any] {
        ["v": envelopeVersion, "kind": "rpc.response", "id": id, "ok": true, "result": result ?? NSNull(), "ts": now()]
    }

    static func failure(id: String, error: BridgeError) -> [String: Any] {
        var body: [String: Any] = ["code": error.code.rawValue]
        if let message = error.message { body["message"] = message }
        return ["v": envelopeVersion, "kind": "rpc.response", "id": id, "ok": false, "error": body, "ts": now()]
    }

    /// 웹에 넣을 JS. 값은 JSON으로 직렬화해서 넣고 문자열을 이어 붙이지 않는다
    static func receiveScript(_ envelope: [String: Any]) -> String? {
        guard let json = json(envelope) else { return nil }
        return "window.__RAISING_BRIDGE__&&window.__RAISING_BRIDGE__.receive(\(json));true;"
    }

    static func json(_ value: Any) -> String? {
        guard JSONSerialization.isValidJSONObject(value),
              let data = try? JSONSerialization.data(withJSONObject: value) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    /// JS 문자열 리터럴로 바꾼다
    static func jsString(_ value: String) -> String {
        guard let array = json([value]) else { return "\"\"" }
        return String(array.dropFirst().dropLast())
    }

    private static func now() -> Int {
        Int(Date().timeIntervalSince1970 * 1000)
    }
}

struct BridgeError: Error {
    enum Code: String {
        case unsupported = "E_UNSUPPORTED"
        case permissionDenied = "E_PERMISSION_DENIED"
        case timeout = "E_TIMEOUT"
        case cancelled = "E_CANCELLED"
        case invalidParams = "E_INVALID_PARAMS"
        case native = "E_NATIVE"
    }

    let code: Code
    let message: String?

    init(_ code: Code, _ message: String? = nil) {
        self.code = code
        self.message = message
    }
}

/// JSON에서 온 값은 NSNumber라 Int와 Double 어느 쪽으로도 읽힌다. 숫자 하나를 Double로 읽는다
extension Dictionary where Key == String, Value == Any {
    func double(_ key: String) -> Double? {
        (self[key] as? NSNumber)?.doubleValue
    }

    func string(_ key: String) -> String? {
        self[key] as? String
    }

    func bool(_ key: String) -> Bool? {
        self[key] as? Bool
    }
}
