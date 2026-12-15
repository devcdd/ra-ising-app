import UIKit

struct TabItem: Equatable {
    let key: String
    let title: String
    let path: String
    /// 웹이 tabs.set으로 보낸 아이콘(PNG data URL). 없으면 key에 맞는 앱 안의 그림을 쓴다
    var iconURI: String?
    var iconWidth: CGFloat = 26
    var badge = 0

    var image: UIImage? {
        if let image = DataURL.image(iconURI, width: iconWidth) { return image.withRenderingMode(.alwaysTemplate) }
        return Self.assets[key].flatMap { UIImage(named: $0) }
    }

    private static let assets = ["home": "TabHome", "map": "TabMap", "community": "TabCommunity", "my": "TabMy"]

    // 웹이 tabs.set을 보내기 전에 쓰는 탭이다. 웹 raising-client의 탭 네 개와 맞춘다.
    static let defaults = [
        TabItem(key: "home", title: "홈", path: "/"),
        TabItem(key: "map", title: "지도", path: "/map"),
        TabItem(key: "community", title: "커뮤니티", path: "/community"),
        TabItem(key: "my", title: "마이", path: "/mypage"),
    ]
}

/// 웹이 tabs.set으로 바꾼 탭 구성. 다음 실행 때 웹이 뜨기 전부터 쓰이게 저장해 둔다
enum TabsStore {
    private static let key = "raising.tabs"

    static func load() -> (tabs: [TabItem], tint: UIColor) {
        guard let data = UserDefaults.standard.data(forKey: key),
              let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let parsed = try? parse(raw) else { return (TabItem.defaults, .brand) }
        return parsed
    }

    static func save(_ params: [String: Any]) throws -> (tabs: [TabItem], tint: UIColor) {
        let parsed = try parse(params)
        if let data = try? JSONSerialization.data(withJSONObject: params) { UserDefaults.standard.set(data, forKey: key) }
        return parsed
    }

    private static func parse(_ params: [String: Any]) throws -> (tabs: [TabItem], tint: UIColor) {
        let raws = params["tabs"] as? [[String: Any]] ?? []
        let tabs = raws.compactMap { raw -> TabItem? in
            guard let key = raw.string("key"), !key.isEmpty, let title = raw.string("title"),
                  let path = raw.string("path"), AppConfig.url(path: path) != nil else { return nil }
            let icon = raw["icon"] as? [String: Any]
            return TabItem(key: key, title: title, path: path, iconURI: icon?.string("uri"),
                           iconWidth: CGFloat(icon?.double("width") ?? 26), badge: Int(raw.double("badge") ?? 0))
        }
        // 탭이 5개를 넘으면 UITabBarController가 뒤의 것을 더 보기 탭으로 묶는다.
        guard !tabs.isEmpty, tabs.count <= 5, tabs.count == raws.count, Set(tabs.map(\.key)).count == tabs.count else {
            throw BridgeError(.invalidParams, "tabs가 올바르지 않습니다")
        }
        return (tabs, UIColor(hex: params.string("tint")) ?? .brand)
    }
}
