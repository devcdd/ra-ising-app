import KakaoSDKShare
import Photos
import SafariServices
import StoreKit
import UIKit
import UserNotifications

/// 웹이 부르는 RPC method. 이름과 주고받는 값은 docs/bridge.md의 "RPC method"에 있다.
/// 앱을 다시 내지 않고 웹 배포만으로 쓸 수 있게, 언제 부를지는 웹이 정한다
@MainActor
enum Rpc {
    private static let ok: [String: Any] = ["ok": true]
    private static let storagePrefix = "raising.storage."

    static func handle(_ method: String, _ params: [String: Any], page: TabPageController, shell: ShellTabBarController) async throws -> Any? {
        switch method {
        case "system.getInfo":
            let insets = shell.deviceInsets
            return [
                "platform": "ios",
                "appVersion": AppConfig.version,
                "build": AppConfig.build,
                "systemVersion": UIDevice.current.systemVersion,
                "bridgeProtocol": Bridge.protocolVersion,
                "insets": ["top": insets.top, "bottom": insets.bottom, "left": 0, "right": 0],
                "capabilities": Bridge.capabilities,
                "notificationPermission": await notificationPermission(),
            ]

        case "geo.getCurrent":
            do {
                return Geo.coords(try await Geo.shared.current(params))
            } catch {
                throw Geo.bridgeError(error)
            }
        case "geo.watch":
            let id = UUID().uuidString
            page.watchGeo(id: id, params)
            return ["watchId": id]
        case "geo.clearWatch":
            if let id = params.string("watchId") { page.clearGeoWatch(id: id) }
            return ok

        case "net.getStatus":
            return NetStatus.shared.current

        case "haptic.impact":
            Haptics.play(params.string("style") ?? "medium")
            return ok
        case "haptic.notification":
            Haptics.play(params.string("type") ?? "success")
            return ok
        case "haptic.selection":
            Haptics.play("selection")
            return ok

        case "share.open": return try await share(params)
        case "kakao.share": return try await kakaoShare(params)

        case "openURL":
            guard let raw = params.string("url"), let url = URL(string: raw), let scheme = url.scheme?.lowercased(),
                  !["javascript", "file", "data"].contains(scheme) else {
                throw BridgeError(.invalidParams, "허용되지 않은 URL입니다")
            }
            guard await UIApplication.shared.open(url) else { throw BridgeError(.native, "주소를 열지 못했습니다") }
            return ok
        case "browser.open":
            let url = try webURL(params["url"])
            guard let presenter = UIApplication.shared.topViewController else { throw BridgeError(.native) }
            presenter.present(SFSafariViewController(url: url), animated: true)
            return ok

        case "clipboard.write":
            UIPasteboard.general.string = params.string("text") ?? ""
            return ok
        case "clipboard.read":
            return ["text": UIPasteboard.general.string ?? ""]

        case "storage.get":
            let value = UserDefaults.standard.string(forKey: try storageKey(params))
            return ["value": value.map { $0 as Any } ?? NSNull()]
        case "storage.set":
            guard let value = params.string("value") else { throw BridgeError(.invalidParams, "value가 필요합니다") }
            UserDefaults.standard.set(value, forKey: try storageKey(params))
            return ok
        case "storage.remove":
            UserDefaults.standard.removeObject(forKey: try storageKey(params))
            return ok

        case "permissions.query":
            return ["status": try await permission(params.string("name"), requests: false)]
        case "permissions.request":
            return ["status": try await permission(params.string("name"), requests: true)]

        case "app.openSettings":
            var target = UIApplication.openSettingsURLString
            if #available(iOS 16, *), params.string("target") == "notifications" {
                target = UIApplication.openNotificationSettingsURLString
            }
            if let url = URL(string: target) { await UIApplication.shared.open(url) }
            return ok
        case "app.requestReview":
            if let scene = UIApplication.shared.activeScene { SKStoreReviewController.requestReview(in: scene) }
            return ok
        case "app.setBadge":
            let count = max(0, Int(params.double("count") ?? 0))
            if #available(iOS 16, *) {
                try await UNUserNotificationCenter.current().setBadgeCount(count)
            } else {
                UIApplication.shared.applicationIconBadgeNumber = count
            }
            return ok
        case "theme.set":
            Theme.apply(params.string("theme") ?? "light")
            return ok
        case "image.save":
            try await saveImage(try webURL(params["url"]))
            return ok

        case "notification.schedule":
            try await LocalNotifications.shared.schedule(params)
            return ok
        case "notification.cancel":
            let center = UNUserNotificationCenter.current()
            if params.bool("all") == true {
                center.removeAllPendingNotificationRequests()
            } else {
                center.removePendingNotificationRequests(withIdentifiers: params["ids"] as? [String] ?? [])
            }
            return ok
        case "notification.list":
            return ["ids": await UNUserNotificationCenter.current().pendingNotificationRequests().map(\.identifier)]

        case "tabs.set":
            try shell.setTabs(params)
            return ok

        case "nav.slideIn", "nav.slideBack":
            // 보이지 않는 탭의 웹뷰가 부르면 지금 보이는 탭의 화면이 대신 밀린다.
            guard page === shell.currentPage, let host = shell.slideHost else { return ["moved": false] }
            return ["moved": method == "nav.slideIn" ? await host.slideIn() : await host.slideBack()]

        case "map.show", "map.hide", "map.sprites", "map.markers", "map.select", "map.location", "map.camera":
            guard let map = page.map() else { throw BridgeError(.native, "웹뷰가 없습니다") }
            return try map.handle(String(method.dropFirst(4)), params)

        case "sheet.handle":
            guard let drag = page.sheetDragger() else { throw BridgeError(.native, "웹뷰가 없습니다") }
            try drag.update(params)
            return ok

        default:
            throw BridgeError(.unsupported, "지원하지 않는 method입니다: \(method)")
        }
    }

    private static func storageKey(_ params: [String: Any]) throws -> String {
        guard let key = params.string("key"), !key.isEmpty else { throw BridgeError(.invalidParams, "key가 필요합니다") }
        return storagePrefix + key
    }

    private static func notificationPermission() async -> String {
        switch await UNUserNotificationCenter.current().notificationSettings().authorizationStatus {
        case .authorized, .provisional, .ephemeral: "granted"
        case .denied: "denied"
        default: "prompt"
        }
    }

    private static func permission(_ name: String?, requests: Bool) async throws -> String {
        switch name {
        case "location":
            return requests ? await Geo.shared.requestPermission() : Geo.shared.permission
        case "notification":
            if requests, await notificationPermission() == "prompt" {
                _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .badge, .sound])
            }
            return await notificationPermission()
        default:
            return "unavailable"
        }
    }

    /// 공유 창을 띄우고, 사람이 보내지 않고 닫았는지를 같이 돌려준다
    private static func share(_ params: [String: Any]) async throws -> Any? {
        var items: [Any] = []
        let text = [params.string("title"), params.string("text")].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: "\n")
        if !text.isEmpty { items.append(text) }
        if let raw = params["url"] { items.append(try webURL(raw)) }
        if let raw = params["imageUrl"] { items.append(try await downloadImage(try webURL(raw))) }
        guard !items.isEmpty, let presenter = UIApplication.shared.topViewController else {
            throw BridgeError(.invalidParams, "공유할 내용이 없습니다")
        }
        let completed = await withCheckedContinuation { continuation in
            let controller = UIActivityViewController(activityItems: items, applicationActivities: nil)
            controller.completionWithItemsHandler = { _, completed, _, _ in continuation.resume(returning: completed) }
            controller.popoverPresentationController?.sourceView = presenter.view
            presenter.present(controller, animated: true)
        }
        return ["ok": true, "dismissed": !completed]
    }

    /// 카카오톡이 있으면 앱으로, 없으면 카카오의 웹 공유 화면으로 피드 메시지를 보낸다
    private static func kakaoShare(_ params: [String: Any]) async throws -> Any? {
        guard let url = params.string("url"), !url.isEmpty else { throw BridgeError(.invalidParams, "kakao.share: url이 필요합니다") }
        let link = ["mobile_web_url": url, "web_url": url]
        var content: [String: Any] = [
            "title": params.string("title") ?? "",
            "image_url": params.string("imageUrl") ?? "",
            "link": link,
        ]
        if let description = params.string("description") { content["description"] = description }
        var template: [String: Any] = ["object_type": "feed", "content": content]
        if let title = params.string("buttonTitle") { template["buttons"] = [["title": title, "link": link]] }

        let target: URL = try await withCheckedThrowingContinuation { continuation in
            ShareApi.shared.shareDefault(templateObject: template) { result, error in
                if let result {
                    continuation.resume(returning: result.url)
                } else {
                    continuation.resume(throwing: BridgeError(.native, "kakao.share 실패: \(error?.localizedDescription ?? "")"))
                }
            }
        }
        if await UIApplication.shared.open(target) { return ok }
        // 카카오톡이 없으면 열리지 않는다.
        guard let web = ShareApi.shared.makeDefaultUrl(templateObject: template),
              let presenter = UIApplication.shared.topViewController else {
            throw BridgeError(.native, "kakao.share 실패: 공유 주소를 만들지 못했습니다")
        }
        presenter.present(SFSafariViewController(url: web), animated: true)
        return ok
    }

    private static func saveImage(_ url: URL) async throws {
        let image = try await downloadImage(url)
        guard await PHPhotoLibrary.requestAuthorization(for: .addOnly) == .authorized else {
            throw BridgeError(.permissionDenied, "사진 보관함 권한이 없습니다")
        }
        // Photos가 이 블록을 자기 큐에서 부른다. @Sendable이 없으면 메인 액터 격리를 이어받아 런타임 검사에 걸린다.
        try await PHPhotoLibrary.shared().performChanges { @Sendable in
            PHAssetChangeRequest.creationRequestForAsset(from: image)
        }
    }

    /// 상대 경로는 우리 웹 주소를 기준으로 푼다
    private static func webURL(_ raw: Any?) throws -> URL {
        guard let string = raw as? String, let url = URL(string: string, relativeTo: AppConfig.baseURL)?.absoluteURL,
              url.scheme == "https" || url.scheme == "http" else {
            throw BridgeError(.invalidParams, "주소가 올바르지 않습니다")
        }
        return url
    }

    private static func downloadImage(_ url: URL) async throws -> UIImage {
        let (data, _) = try await URLSession.shared.data(from: url)
        guard let image = UIImage(data: data) else { throw BridgeError(.native, "이미지를 읽지 못했습니다") }
        return image
    }
}
