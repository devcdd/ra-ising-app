import UIKit

/// iOS 기본 탭바. 탭마다 웹뷰를 가진 화면을 하나씩 두고, 웹이 보낸 화면 정보로 탭 선택과 탭바를 맞춘다.
/// 탭바를 숨기는 규칙은 docs/bridge.md의 "탭바"에 있다
@MainActor
final class ShellTabBarController: UITabBarController, UITabBarControllerDelegate {
    private var items: [TabItem]
    private var tint: UIColor
    /// 탭 구성이 바뀌어도 같은 key의 웹뷰는 그대로 쓴다
    private var pages: [String: TabPageController] = [:]
    // UITabBarController는 탭바를 보인 채로 시작한다.
    private var isBarShown = true
    /// ScreenSlideController가 화면을 옮기는 동안. 그동안 탭바는 덮여 있거나 화면 밖에 있어서 움직임 없이 바꾼다
    var isSliding = false
    weak var slideHost: ScreenSlideController?

    init() {
        (items, tint) = TabsStore.load()
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    var currentPage: TabPageController? { selectedViewController as? TabPageController }

    /// 화면 밖에서 뜬 뷰는 safe area를 모르기 때문에 창의 값을 쓴다
    var deviceInsets: UIEdgeInsets {
        view.window?.safeAreaInsets ?? UIApplication.shared.activeScene?.keyWindow?.safeAreaInsets ?? .zero
    }

    /// 홈 인디케이터 자리를 뺀 탭바 높이
    var barHeight: CGFloat {
        let height = tabBar.frame.height - deviceInsets.bottom
        return height > 0 ? height : 49
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        delegate = self
        view.backgroundColor = .surface
        tabBar.unselectedItemTintColor = UIColor(hex: "#cfcfcf")
        if #unavailable(iOS 26) {
            // 스크롤 끝에서 탭바 배경이 투명해지면 웹 내용과 겹쳐 보여서 늘 같은 배경을 쓴다.
            let appearance = UITabBarAppearance()
            appearance.configureWithOpaqueBackground()
            appearance.backgroundColor = .surface
            appearance.shadowColor = .hairline
            tabBar.standardAppearance = appearance
            tabBar.scrollEdgeAppearance = appearance
        }
        applyTabs()
        #if DEBUG
        _ = select(key: DebugScript.tab)
        #endif
        observeKeyboard()
        NetStatus.shared.onChange = { [weak self] status in
            guard let self else { return }
            for page in self.pages.values {
                page.emit(Bridge.Topic.netStatus, status)
                if status["isConnected"] as? Bool == true { page.retryIfFailed() }
            }
        }
        LocalNotifications.shared.onOpen = { [weak self] payload in
            self?.currentPage?.emit(Bridge.Topic.notificationOpened, payload, queuesUntilLoaded: true)
        }
    }

    override func viewSafeAreaInsetsDidChange() {
        super.viewSafeAreaInsetsDidChange()
        pages.values.forEach { $0.sendInsets() }
    }


    func setTabs(_ params: [String: Any]) throws {
        (items, tint) = try TabsStore.save(params)
        applyTabs()
    }

    private func applyTabs() {
        let selectedKey = currentPage?.item.key
        tabBar.tintColor = tint
        let controllers = items.map { item -> TabPageController in
            let page = pages[item.key] ?? TabPageController(item: item, shell: self)
            page.update(item: item)
            pages[item.key] = page
            page.tabBarItem.title = item.title
            page.tabBarItem.image = item.image
            page.tabBarItem.selectedImage = item.image
            page.tabBarItem.badgeValue = item.badge > 0 ? String(item.badge) : nil
            page.tabBarItem.badgeColor = tint
            return page
        }
        if controllers != viewControllers?.compactMap({ $0 as? TabPageController }) {
            setViewControllers(controllers, animated: false)
            if let selectedKey, let index = items.firstIndex(where: { $0.key == selectedKey }) { selectedIndex = index }
        }
        updateBar()
    }


    func tabBarController(_ tabBarController: UITabBarController, shouldSelect viewController: UIViewController) -> Bool {
        guard let page = viewController as? TabPageController else { return false }
        if page === currentPage {
            // 같은 탭을 다시 누른 것은 웹에 넘긴다. 첫 화면이면 맨 위로 올리고, 아니면 첫 화면으로 돌아간다.
            if page.isRootOfTab {
                page.emit(Bridge.Topic.scrollTop)
            } else {
                page.navigate(to: page.item.path)
            }
            return false
        }
        Haptics.play("medium")
        return true
    }

    func tabBarController(_ tabBarController: UITabBarController, didSelect viewController: UIViewController) {
        guard let page = viewController as? TabPageController else { return }
        focused(page)
    }

    private func select(key: String) -> TabPageController? {
        guard let index = items.firstIndex(where: { $0.key == key }), let page = pages[key] else { return nil }
        if selectedIndex != index {
            selectedIndex = index
            focused(page)
        }
        return page
    }

    private func focused(_ page: TabPageController) {
        page.loadViewIfNeeded()
        page.emit(Bridge.Topic.tabFocus)
        // 강제로 다른 탭의 화면에 가 있던 웹뷰는 이 탭의 첫 화면으로 돌려놓는다.
        if let routeTab = page.routeTab, routeTab != page.item.key { page.navigate(to: page.item.path) }
        updateBar()
        setNeedsStatusBarAppearanceUpdate()
    }

    /// SWITCH_TAB과 딥링크. 그 탭으로 옮기고 그 탭의 웹뷰를 path로 보낸다
    func switchTab(to key: String, path: String) {
        guard AppConfig.url(path: path) != nil, let page = select(key: key) else { return }
        page.loadViewIfNeeded()
        page.navigate(to: path)
    }

    /// raisingapp://oauth/<provider>?<query>. 카카오톡 앱에서 끝난 로그인이 이 주소로 돌아온다
    func open(deepLink url: URL) {
        guard url.scheme == "raisingapp", url.host == "oauth", !url.path.isEmpty else { return }
        let query = url.query.map { "?" + $0 } ?? ""
        switchTab(to: "my", path: "/oauth" + url.path + query)
    }

    func routeChanged(on page: TabPageController) {
        // 보이지 않는 탭의 웹뷰가 보낸 것으로는 탭을 옮기지 않는다.
        guard page === currentPage else { return }
        if let routeTab = page.routeTab, routeTab != page.item.key, select(key: routeTab) != nil { return }
        updateBar()
    }


    func updateBar() {
        guard let page = currentPage else { return }
        let hidden = !page.isTabRoute || page.item.key == "map" || page.isImmersive
        setBarShown(!hidden, animated: viewIfLoaded?.window != nil && !isSliding)
    }

    private func setBarShown(_ shown: Bool, animated: Bool) {
        guard shown != isBarShown else { return }
        isBarShown = shown
        if #available(iOS 18, *) {
            setTabBarHidden(!shown, animated: animated)
            return
        }
        if shown { tabBar.isHidden = false }
        let move = {
            self.tabBar.alpha = shown ? 1 : 0
            self.tabBar.transform = shown ? .identity : CGAffineTransform(translationX: 0, y: self.tabBar.bounds.height)
        }
        let finish = { (_: Bool) in
            if !self.isBarShown { self.tabBar.isHidden = true }
        }
        if animated {
            UIView.animate(withDuration: 0.25, delay: 0, options: [.beginFromCurrentState, .curveEaseInOut], animations: move, completion: finish)
        } else {
            move()
            finish(true)
        }
    }


    func emitLifecycle(_ state: String) {
        pages.values.forEach { $0.emit(Bridge.Topic.appLifecycle, ["state": state]) }
    }

    private func observeKeyboard() {
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(keyboardWillChange), name: UIResponder.keyboardWillShowNotification, object: nil)
        center.addObserver(self, selector: #selector(keyboardWillChange), name: UIResponder.keyboardWillHideNotification, object: nil)
    }

    @objc private func keyboardWillChange(_ notification: Notification) {
        let isShowing = notification.name == UIResponder.keyboardWillShowNotification
        let frame = (notification.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? NSValue)?.cgRectValue ?? .zero
        let duration = (notification.userInfo?[UIResponder.keyboardAnimationDurationUserInfoKey] as? NSNumber)?.doubleValue ?? 0.25
        currentPage?.emit(Bridge.Topic.keyboard, ["height": isShowing ? frame.height : 0, "duration": Int(duration * 1000)])
    }
}
