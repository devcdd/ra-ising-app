import Network
import UIKit
import UserNotifications

@MainActor
enum Haptics {
    private static let notification = UINotificationFeedbackGenerator()
    private static let selection = UISelectionFeedbackGenerator()
    private static let impacts: [String: UIImpactFeedbackGenerator] = [
        "light": UIImpactFeedbackGenerator(style: .light),
        "medium": UIImpactFeedbackGenerator(style: .medium),
        "heavy": UIImpactFeedbackGenerator(style: .heavy),
        "soft": UIImpactFeedbackGenerator(style: .soft),
        "rigid": UIImpactFeedbackGenerator(style: .rigid),
    ]

    static func play(_ kind: String) {
        switch kind {
        case "success": notification.notificationOccurred(.success)
        case "warning": notification.notificationOccurred(.warning)
        case "error": notification.notificationOccurred(.error)
        case "selection": selection.selectionChanged()
        default: impacts[kind]?.impactOccurred()
        }
    }
}

/// 연결 상태. 바뀔 때마다 net.status로 웹에 알린다
@MainActor
final class NetStatus {
    static let shared = NetStatus()

    private let monitor = NWPathMonitor()
    private(set) var current: [String: Any] = ["isConnected": true, "type": "other"]
    var onChange: (([String: Any]) -> Void)?

    private init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let isConnected = path.status == .satisfied
            let type = !isConnected ? "none"
                : path.usesInterfaceType(.wifi) ? "wifi"
                : path.usesInterfaceType(.cellular) ? "cellular" : "other"
            Task { @MainActor in
                guard let self else { return }
                let next: [String: Any] = ["isConnected": isConnected, "type": type]
                let isSame = self.current["isConnected"] as? Bool == isConnected && self.current["type"] as? String == type
                self.current = next
                if !isSame { self.onChange?(next) }
            }
        }
        monitor.start(queue: DispatchQueue(label: "raising.net"))
    }
}

/// 웹의 테마(system, light, dark)를 상태 표시줄과 탭바에도 맞춘다.
/// 다음 실행 때 웹이 뜨기 전부터 같은 색이 되게 저장해 둔다
@MainActor
enum Theme {
    private static let key = "raising.theme"

    static func apply(_ theme: String) {
        UserDefaults.standard.set(theme, forKey: key)
        restore()
    }

    static func restore() {
        // 웹이 밝은 화면만 그려서, 웹이 theme.set으로 바꾸기 전에는 기기가 어두운 모드여도 밝게 둔다.
        let style: UIUserInterfaceStyle = switch UserDefaults.standard.string(forKey: key) {
        case "system": .unspecified
        case "dark": .dark
        default: .light
        }
        for scene in UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }) {
            scene.windows.forEach { $0.overrideUserInterfaceStyle = style }
        }
    }
}

/// 기기 안에서 예약하는 알림. 서버가 보내는 푸시는 아직 없다
@MainActor
final class LocalNotifications: NSObject, UNUserNotificationCenterDelegate {
    static let shared = LocalNotifications()

    /// 알림을 눌러 들어왔을 때 부른다. 화면이 뜨기 전에 눌렸으면 붙는 순간 넘긴다
    var onOpen: (([String: Any]) -> Void)? {
        didSet {
            guard let onOpen, let pending else { return }
            self.pending = nil
            onOpen(pending)
        }
    }
    private var pending: [String: Any]?

    /// at은 ms epoch다. repeats를 주면 at의 시각에 맞춰 되풀이하고, 같은 id로 다시 예약하면 앞의 것을 바꾼다
    func schedule(_ params: [String: Any]) async throws {
        guard let id = params.string("id"), !id.isEmpty, let title = params.string("title"), let at = params.double("at") else {
            throw BridgeError(.invalidParams, "id, title, at이 필요합니다")
        }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = params.string("body") ?? ""
        content.sound = .default
        if let path = params.string("path") { content.userInfo = ["path": path] }

        let date = Date(timeIntervalSince1970: at / 1000)
        let repeats = params.string("repeats")
        let fields: Set<Calendar.Component> = switch repeats {
        case "daily": [.hour, .minute]
        case "weekly": [.weekday, .hour, .minute]
        case "monthly": [.day, .hour, .minute]
        case "yearly": [.month, .day, .hour, .minute]
        default: [.year, .month, .day, .hour, .minute, .second]
        }
        if repeats == nil, date <= Date() { throw BridgeError(.invalidParams, "지난 시각에는 예약할 수 없습니다") }
        let trigger = UNCalendarNotificationTrigger(dateMatching: Calendar.current.dateComponents(fields, from: date), repeats: repeats != nil)
        try await UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: content, trigger: trigger))
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let request = response.notification.request
        var payload: [String: Any] = ["id": request.identifier]
        if let path = request.content.userInfo["path"] as? String { payload["path"] = path }
        let sendable = Bridge.json(payload) ?? "{}"
        await MainActor.run {
            guard let data = sendable.data(using: .utf8),
                  let payload = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
            if let onOpen = self.onOpen { onOpen(payload) } else { self.pending = payload }
        }
    }
}
