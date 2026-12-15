import CoreLocation

/// 위치. 웹의 navigator.geolocation 셰임과 geo.* RPC가 같이 쓴다
@MainActor
final class Geo: NSObject, CLLocationManagerDelegate {
    static let shared = Geo()

    /// code는 navigator.geolocation의 것과 같다: 권한 거부 1, 위치 없음 2, 시간 초과 3
    struct Failure: Error {
        let code: Int
        let message: String

        static let denied = Failure(code: 1, message: "위치 권한이 없습니다.")
        static let unavailable = Failure(code: 2, message: "위치 정보를 가져올 수 없습니다.")
        static let timeout = Failure(code: 3, message: "위치 확인 시간이 초과되었습니다.")
    }

    typealias Listener = (Result<CLLocation, Failure>) -> Void

    final class Watch {
        fileprivate let id = UUID()
        private weak var owner: Geo?

        fileprivate init(owner: Geo) {
            self.owner = owner
        }

        @MainActor func cancel() {
            owner?.remove(id)
        }
    }

    private let manager = CLLocationManager()
    private var authWaiters: [CheckedContinuation<Void, Never>] = []
    private var oneShots: [UUID: Listener] = [:]
    private var watches: [UUID: Listener] = [:]

    override private init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBest
    }

    var permission: String {
        switch manager.authorizationStatus {
        case .authorizedAlways, .authorizedWhenInUse: "granted"
        case .notDetermined: "prompt"
        default: "denied"
        }
    }

    /// 아직 묻지 않았으면 권한 창을 띄우고 답을 기다린다
    func requestPermission() async -> String {
        if manager.authorizationStatus == .notDetermined {
            await withCheckedContinuation { continuation in
                authWaiters.append(continuation)
                manager.requestWhenInUseAuthorization()
            }
        }
        return permission
    }

    func current(_ options: [String: Any]) async throws -> CLLocation {
        guard await requestPermission() == "granted" else { throw Failure.denied }
        // maximumAge 안에 받은 위치가 있으면 새로 재지 않는다.
        if let age = options.double("maximumAge"), age > 0, let last = manager.location,
           -last.timestamp.timeIntervalSinceNow * 1000 <= age {
            return last
        }
        let timeout = (options.double("timeout") ?? 10000) / 1000
        return try await withCheckedThrowingContinuation { continuation in
            let id = UUID()
            oneShots[id] = { [weak self] result in
                guard let self, self.oneShots.removeValue(forKey: id) != nil else { return }
                self.stopIfIdle()
                continuation.resume(with: result)
            }
            manager.startUpdatingLocation()
            DispatchQueue.main.asyncAfter(deadline: .now() + max(timeout, 1)) { [weak self] in
                self?.oneShots[id]?(.failure(.timeout))
            }
        }
    }

    func watch(_ options: [String: Any], _ listener: @escaping Listener) -> Watch {
        let watch = Watch(owner: self)
        watches[watch.id] = listener
        Task {
            guard await requestPermission() == "granted" else {
                watches[watch.id]?(.failure(.denied))
                return
            }
            guard watches[watch.id] != nil else { return }
            manager.startUpdatingLocation()
        }
        return watch
    }

    private func remove(_ id: UUID) {
        watches.removeValue(forKey: id)
        stopIfIdle()
    }

    private func stopIfIdle() {
        if oneShots.isEmpty, watches.isEmpty { manager.stopUpdatingLocation() }
    }

    private func deliver(_ result: Result<CLLocation, Failure>) {
        oneShots.values.forEach { $0(result) }
        watches.values.forEach { $0(result) }
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        MainActor.assumeIsolated {
            guard manager.authorizationStatus != .notDetermined else { return }
            let waiters = authWaiters
            authWaiters = []
            waiters.forEach { $0.resume() }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let location = locations.last else { return }
        MainActor.assumeIsolated { deliver(.success(location)) }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        let code = (error as? CLError)?.code
        // 위치를 아직 못 잡았다는 뜻이고 곧 다시 알려 준다.
        if code == .locationUnknown { return }
        MainActor.assumeIsolated { deliver(.failure(code == .denied ? .denied : .unavailable)) }
    }

    static func coords(_ location: CLLocation) -> [String: Any] {
        [
            "latitude": location.coordinate.latitude,
            "longitude": location.coordinate.longitude,
            "accuracy": max(location.horizontalAccuracy, 0),
        ]
    }

    static func shimError(_ error: Error) -> [String: Any] {
        let failure = error as? Failure ?? .unavailable
        return ["code": failure.code, "message": failure.message]
    }

    static func bridgeError(_ error: Error) -> BridgeError {
        let failure = error as? Failure ?? .unavailable
        let code: BridgeError.Code = switch failure.code {
        case 1: .permissionDenied
        case 3: .timeout
        default: .native
        }
        return BridgeError(code, failure.message)
    }
}
