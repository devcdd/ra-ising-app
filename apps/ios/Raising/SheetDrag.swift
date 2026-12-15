import UIKit
import WebKit

/// 지도 화면의 하단 시트를 손잡이로 끄는 움직임을 앱이 그린다. 규격은 docs/bridge.md의 "지도 시트 손잡이"에 있다.
/// WKWebView는 웹이 손가락을 따라 옮기는 것을 60Hz로만 그린다. 그래서 끄는 동안은 시트를 그림으로 떠서 앱이 120Hz로 옮기고,
/// 웹은 시트를 숨겨 뒀다가 앱이 놓은 높이로 다시 그린다
@MainActor
final class SheetDrag: NSObject, UIGestureRecognizerDelegate {
    private struct Layout {
        let handle: CGRect
        let top: CGFloat
        let bottom: CGFloat
        let radius: CGFloat
        /// 시트가 멈출 높이. 오름차순
        let detents: [CGFloat]

        var height: CGFloat { bottom - top }
        var lowest: CGFloat { detents.first ?? height }
        var highest: CGFloat { detents.last ?? height }
    }

    /// 손잡이를 잡은 한 번
    private final class Drag {
        let layout: Layout
        let cover: UIView
        /// 웹이 시트를 숨겼는지. 숨기지 못했으면 끌지 않는다
        let held: Task<Bool, Never>
        var isSettling = false

        init(layout: Layout, cover: UIView, held: Task<Bool, Never>) {
            self.layout = layout
            self.cover = cover
            self.held = held
        }
    }

    private var stageView: UIView?

    /// 손잡이 위 지도 쪽으로 더 받는 거리. 웹 시트는 overflow가 잘려서 시트 밖을 손잡이로 넓힐 수 없다
    private static let reachAbove: CGFloat = 16
    /// 위로 끝까지 끌고 고무줄로 더 당겨도 밑이 비지 않게 그림 밑에 깔아 두는 바탕의 여유
    private static let overshootRoom: CGFloat = 160
    /// 웹(sheetHeight.ts의 SHEET_FLICK_PROJECTION_MS)과 같은 플릭 투영 시간(ms)
    private static let flickProjection: CGFloat = 160
    private static let motionKey = "sheet"

    private weak var webView: WKWebView?
    private weak var page: TabPageController?
    private let pan = UIPanGestureRecognizer()
    private var layout: Layout?
    private var drag: Drag?
    private var dragLink: CADisplayLink?
    /// 손가락이 처음 닿은 자리. 손짓은 조금 움직인 뒤에야 시작돼서 그때의 자리는 손잡이를 벗어나 있을 수 있다
    private var touchStart: CGPoint?

    init(webView: WKWebView, page: TabPageController) {
        self.webView = webView
        self.page = page
        super.init()
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        pan.addTarget(self, action: #selector(handlePan))
        webView.addGestureRecognizer(pan)
    }

    /// sheet.handle. handle이 null이면 끌 수 없는 동안이다
    func update(_ params: [String: Any]) throws {
        guard let handle = Self.rect(params["handle"]) else {
            layout = nil
            return
        }
        guard let top = params.double("top"), let bottom = params.double("bottom"), bottom > top else {
            throw BridgeError(.invalidParams, "top, bottom이 필요합니다")
        }
        let detents = (params["detents"] as? [Any] ?? []).compactMap { ($0 as? NSNumber).map { CGFloat($0.doubleValue) } }.sorted()
        layout = Layout(handle: handle, top: CGFloat(top), bottom: CGFloat(bottom),
                        radius: CGFloat(params.double("radius") ?? 0), detents: detents.isEmpty ? [CGFloat(bottom - top)] : detents)
    }

    /// 새 문서에는 시트가 없다
    func reset() {
        layout = nil
    }

    private func reach(of layout: Layout) -> CGRect {
        layout.handle.inset(by: UIEdgeInsets(top: -Self.reachAbove, left: 0, bottom: 0, right: 0))
    }

    // 손잡이 자리의 터치만 받는다. 그 밖의 터치는 이 손짓과 상관없이 웹과 지도로 간다.
    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        guard let layout, let webView, drag == nil else { return false }
        let point = touch.location(in: webView)
        guard reach(of: layout).contains(point) else { return false }
        touchStart = point
        return true
    }

    func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        let velocity = pan.velocity(in: webView)
        return abs(velocity.y) >= abs(velocity.x)
    }

    // 손잡이 위 여백은 지도 칸이라, 지도가 같은 손짓으로 끌리지 않게 이 손짓이 실패할 때까지 기다리게 한다.
    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldBeRequiredToFailBy otherGestureRecognizer: UIGestureRecognizer) -> Bool {
        true
    }

    @objc private func handlePan(_ recognizer: UIPanGestureRecognizer) {
        switch recognizer.state {
        case .began:
            if begin() { startDragLink() } else { cancelPan() }
        case .changed:
            followFinger()
        case .ended:
            stopDragLink()
            Task { await settle(velocity: -recognizer.velocity(in: webView).y / 1000, isCancelled: false) }
        case .cancelled, .failed:
            stopDragLink()
            Task { await settle(velocity: 0, isCancelled: true) }
        default:
            break
        }
    }

    private func begin() -> Bool {
        guard let layout, let webView, let page, drag == nil else { return false }
        let width = webView.bounds.width
        let sheetRect = CGRect(x: 0, y: layout.top, width: width, height: layout.height)
        guard let shot = webView.resizableSnapshotView(from: sheetRect, afterScreenUpdates: false, withCapInsets: .zero) else { return false }

        // 시트를 가장 높이 올려도 밑이 비지 않게 그림 밑으로 바탕을 길게 깐다. 바탕이 늘어난 시트의 아래쪽 자리를 대신한다.
        let coverHeight = max(layout.height, layout.highest) + Self.overshootRoom
        let cover = UIView(frame: CGRect(x: 0, y: layout.top, width: width, height: coverHeight))
        cover.layer.shadowColor = UIColor.black.cgColor
        cover.layer.shadowOpacity = 0.1
        cover.layer.shadowRadius = 5
        cover.layer.shadowOffset = CGSize(width: 0, height: -5)
        cover.layer.shadowPath = UIBezierPath(
            roundedRect: cover.bounds, byRoundingCorners: [.topLeft, .topRight],
            cornerRadii: CGSize(width: layout.radius, height: layout.radius)).cgPath
        let clip = UIView(frame: cover.bounds)
        clip.backgroundColor = .surface
        clip.layer.cornerRadius = layout.radius
        clip.layer.maskedCorners = [.layerMinXMinYCorner, .layerMaxXMinYCorner]
        clip.layer.masksToBounds = true
        shot.frame = CGRect(origin: .zero, size: sheetRect.size)
        clip.addSubview(shot)
        cover.addSubview(clip)
        // 웹이 시트를 상한까지 펼치는 순간이 보이지 않게 시트 위쪽 화면을 그림으로 덮어 둔다.
        // 그림은 웹뷰 위의 따로 된 칸에 얹는다. 웹뷰 안에 얹으면 펼친 시트를 뜰 때 그 그림까지 같이 찍힌다.
        guard let stage = stage(over: webView) else { return false }
        // 밑에 깐 지도까지 담아야 해서 웹뷰가 아니라 그 부모에서 뜬다.
        let backdrop = stage.superview?.resizableSnapshotView(
            from: stage.convert(CGRect(x: 0, y: 0, width: width, height: layout.top), to: stage.superview),
            afterScreenUpdates: false, withCapInsets: .zero)
        if let backdrop {
            backdrop.frame = CGRect(x: 0, y: 0, width: width, height: layout.top)
            stage.addSubview(backdrop)
        }
        stage.addSubview(cover)

        let start = touchStart ?? pan.location(in: webView)
        let drag = Drag(layout: layout, cover: cover, held: Task {
            await self.hideSheet(layout: layout, start: start, page: page, clip: clip, shot: shot, backdrop: backdrop)
        })
        self.drag = drag
        Task {
            // 웹이 시트를 숨기지 못하면 그림 밑에 시트가 그대로 보여서 끌지 않는다.
            if await drag.held.value == false, self.drag === drag, !drag.isSettling { self.cancelPan() }
        }
        return true
    }

    /// 웹에 시트를 숨기게 한다. 그 전에 상한까지 펼친 모습을 그림으로 떠서, 위로 늘릴 때 드러나는 리스트가 비어 보이지 않게 한다
    private func hideSheet(layout: Layout, start: CGPoint, page: TabPageController, clip: UIView, shot: UIView, backdrop: UIView?) async -> Bool {
        defer { backdrop?.removeFromSuperview() }
        let call = "window.__RAISING_BRIDGE__?.sheetDrag?.(phase, params)"
        let params: [String: Any] = ["x": start.x, "y": start.y, "expand": true]
        guard await page.asksWeb(call, arguments: ["phase": "begin", "params": params], timeout: 0.3) else { return false }
        let fullRect = CGRect(x: 0, y: layout.bottom - layout.highest, width: clip.bounds.width, height: layout.highest)
        if let full = webView?.resizableSnapshotView(from: fullRect, afterScreenUpdates: true, withCapInsets: .zero) {
            full.frame = CGRect(origin: .zero, size: fullRect.size)
            clip.addSubview(full)
            shot.removeFromSuperview()
        }
        return await page.asksWeb(call, arguments: ["phase": "hide", "params": [String: Any]()], timeout: 0.3)
    }

    /// 웹뷰와 같은 자리에 겹친, 손가락을 받지 않는 칸. takeSnapshot은 화면에 보이는 그대로를 찍어서 쓰지 않는다
    private func stage(over webView: WKWebView) -> UIView? {
        if let stage = stageView, stage.superview === webView.superview {
            stage.frame = webView.frame
            return stage
        }
        guard let parent = webView.superview else { return nil }
        let stage = UIView(frame: webView.frame)
        stage.isUserInteractionEnabled = false
        parent.insertSubview(stage, aboveSubview: webView)
        stageView = stage
        return stage
    }

    private func cancelPan() {
        pan.isEnabled = false
        pan.isEnabled = true
    }

    private func place(_ drag: Drag, height: CGFloat) {
        drag.cover.transform = CGAffineTransform(translationX: 0, y: drag.layout.height - height)
    }

    private func shownHeight(of drag: Drag) -> CGFloat {
        let translation = drag.cover.layer.presentation()?.affineTransform().ty ?? drag.cover.transform.ty
        return drag.layout.height - translation
    }

    @objc private func followFinger() {
        guard let drag, !drag.isSettling else { return }
        let layout = drag.layout
        let raw = layout.height - pan.translation(in: webView).y
        let height: CGFloat
        if raw > layout.highest {
            height = layout.highest + Self.rubberBand(raw - layout.highest, dimension: layout.highest)
        } else if raw < layout.lowest {
            height = layout.lowest - Self.rubberBand(layout.lowest - raw, dimension: layout.lowest)
        } else {
            height = raw
        }
        place(drag, height: height)
    }

    /// 끝을 넘겨 끈 만큼에 저항을 건다. UIScrollView처럼 넘길수록 덜 따라온다
    private static func rubberBand(_ over: CGFloat, dimension: CGFloat) -> CGFloat {
        let constant: CGFloat = 0.55
        return over * dimension * constant / (dimension + over * constant)
    }

    // 손가락을 따라 옮기는 것은 애니메이션이 아니라서 화면이 120Hz로 올라가지 않는다. 끄는 동안 120Hz를 바라는 display link를 걸어 둔다.
    private func startDragLink() {
        let link = CADisplayLink(target: self, selector: #selector(followFinger))
        link.preferredFrameRateRange = SlideMotion.frameRate
        link.add(to: .main, forMode: .common)
        dragLink = link
    }

    private func stopDragLink() {
        dragLink?.invalidate()
        dragLink = nil
    }

    /// 손을 뗀 높이에 속도를 더해 가장 가까운 멈출 높이로 보낸다. velocity는 위로 잰 손 속도(pt/ms)다
    private func settle(velocity: CGFloat, isCancelled: Bool) async {
        guard let drag, !drag.isSettling, let page else { return }
        drag.isSettling = true
        let layout = drag.layout
        let from = shownHeight(of: drag)
        let isHeld = await drag.held.value
        let target = isHeld && !isCancelled ? Self.nearest(to: from + velocity * Self.flickProjection, in: layout.detents) : layout.height

        if isHeld, Self.nearest(to: layout.height, in: layout.detents) != target {
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
        }
        // 시트가 움직이는 동안 웹이 숨긴 채로 새 높이에 맞춰 다시 그려 둔다.
        async let ended = isHeld
            ? page.asksWeb("window.__RAISING_BRIDGE__?.sheetDrag?.(phase, params)",
                           arguments: ["phase": "end", "params": ["height": target]], timeout: 0.6)
            : false
        await spring(drag, from: from, to: target, velocity: velocity)
        _ = await ended
        // begin이 늦게 답해서 false로 본 경우에도 웹이 시트를 숨겼을 수 있어서 언제나 다시 보이게 한다.
        _ = await page.asksWeb("window.__RAISING_BRIDGE__?.sheetDrag?.(phase)", arguments: ["phase": "show"], timeout: 0.4)
        drag.cover.removeFromSuperview()
        if self.drag === drag { self.drag = nil }
    }

    private static func nearest(to height: CGFloat, in detents: [CGFloat]) -> CGFloat {
        detents.min { abs($0 - height) < abs($1 - height) } ?? height
    }

    /// 손을 뗀 속도를 이어받는 스프링으로 보낸다. 넘치지 않을 만큼만 덜 감쇠시켜 멈출 때 살짝 눌러 앉는다
    private func spring(_ drag: Drag, from: CGFloat, to target: CGFloat, velocity: CGFloat) async {
        let distance = target - from
        place(drag, height: target)
        guard abs(distance) > 0.5 else {
            drag.cover.layer.removeAnimation(forKey: Self.motionKey)
            return
        }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let animation = CASpringAnimation(keyPath: "transform.translation.y")
            animation.fromValue = drag.layout.height - from
            animation.toValue = drag.layout.height - target
            animation.mass = 1
            animation.stiffness = 320
            animation.damping = 2 * sqrt(animation.stiffness) * 0.88
            // initialVelocity는 남은 거리를 1로 친 초당 속도다.
            animation.initialVelocity = max(-20, min(20, velocity * 1000 / distance))
            animation.duration = animation.settlingDuration
            animation.preferredFrameRateRange = SlideMotion.frameRate
            CATransaction.begin()
            CATransaction.setCompletionBlock { continuation.resume() }
            drag.cover.layer.add(animation, forKey: Self.motionKey)
            CATransaction.commit()
        }
    }

    private static func rect(_ raw: Any?) -> CGRect? {
        guard let raw = raw as? [String: Any], let x = raw.double("x"), let y = raw.double("y"),
              let width = raw.double("width"), let height = raw.double("height") else { return nil }
        return CGRect(x: x, y: y, width: width, height: height)
    }
}
