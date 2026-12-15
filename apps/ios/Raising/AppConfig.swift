import UIKit
import WebKit

enum AppConfig {
    /// Config/Debug.xcconfig, Release.xcconfig의 RAISING_BASE_URL이 Info.plist를 거쳐 들어온다.
    static let baseURL: URL = {
        guard let raw = info("RaisingBaseURL"), let url = URL(string: raw) else {
            fatalError("Info.plist에 RaisingBaseURL이 없습니다")
        }
        return url
    }()

    static let version = info("CFBundleShortVersionString") ?? ""
    static let build = info("CFBundleVersion") ?? ""
    static let kakaoAppKey = info("KakaoNativeAppKey") ?? ""
    static let naverMapClientID = info("NaverMapClientID") ?? ""

    /// 구글 로그인이 웹뷰를 막아서 Safari의 User-Agent를 쓴다. 끝의 RaisingApp 표식은 웹이 앱인지 가리는 데 쓴다(docs/bridge.md).
    static let userAgent =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 15_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.0 Mobile/15E148 Safari/604.1 RaisingApp/\(version) (ios)"

    static let openURLSchemes = ["tel", "mailto", "nmap", "kakaomap", "itms-apps", "app-settings"]

    static func url(path: String) -> URL? {
        guard path.hasPrefix("/"), !path.hasPrefix("//"), !path.contains("\\"),
              let url = URL(string: path, relativeTo: baseURL)?.absoluteURL, isOwnPage(url) else { return nil }
        return url
    }

    static func isOwnPage(_ url: URL) -> Bool {
        url.scheme?.lowercased() == baseURL.scheme?.lowercased()
            && url.host?.lowercased() == baseURL.host?.lowercased() && url.port == baseURL.port
    }

    static func isOwnOrigin(_ origin: WKSecurityOrigin) -> Bool {
        origin.protocol == baseURL.scheme && origin.host == baseURL.host
            && port(origin.port, scheme: origin.protocol) == port(baseURL.port ?? 0, scheme: baseURL.scheme ?? "")
    }

    // WKSecurityOrigin은 기본 포트를 0으로, URL은 nil로 주어서 둘 다 실제 포트로 맞춰 비교한다.
    private static func port(_ port: Int, scheme: String) -> Int {
        guard port == 0 else { return port }
        return scheme == "https" ? 443 : 80
    }

    private static func info(_ key: String) -> String? {
        Bundle.main.object(forInfoDictionaryKey: key) as? String
    }
}

extension UIColor {
    /// 웹 index.css의 --color-surface와 맞춘다.
    static let surface = UIColor.white
    /// 웹 index.css의 --color-orange와 맞춘다.
    static let brand = UIColor(red: 1, green: 0x5e / 255, blue: 0, alpha: 1)
    static let hairline = UIColor(red: 0xf4 / 255, green: 0xf4 / 255, blue: 0xf5 / 255, alpha: 1)

    /// #rrggbb만 읽는다
    convenience init?(hex: String?) {
        guard let hex, hex.count == 7, hex.hasPrefix("#"), let value = UInt32(hex.dropFirst(), radix: 16) else { return nil }
        self.init(red: CGFloat((value >> 16) & 0xff) / 255, green: CGFloat((value >> 8) & 0xff) / 255, blue: CGFloat(value & 0xff) / 255, alpha: 1)
    }
}

extension UIApplication {
    var activeScene: UIWindowScene? {
        let scenes = connectedScenes.compactMap { $0 as? UIWindowScene }
        return scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
    }

    var topViewController: UIViewController? {
        var top = activeScene?.keyWindow?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }
}

enum DataURL {
    /// "data:image/png;base64,..."를 그림으로 바꾼다. width는 그릴 크기(pt)이고, 그에 맞춰 배율을 정한다
    static func image(_ uri: String?, width: CGFloat) -> UIImage? {
        guard let uri, uri.hasPrefix("data:image/"), let comma = uri.firstIndex(of: ","),
              let data = Data(base64Encoded: String(uri[uri.index(after: comma)...])),
              let raw = UIImage(data: data), let cgImage = raw.cgImage, width > 0 else { return nil }
        return UIImage(cgImage: cgImage, scale: CGFloat(cgImage.width) / width, orientation: .up)
    }
}
