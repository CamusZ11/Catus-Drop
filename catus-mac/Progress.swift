import AppKit

struct Event: Decodable {
    let state: String
    let name: String
    let received: Int64
    let total: Int64
    let rate: Int64
    let path: String?
}

final class ClickArea: NSView {
    var clicked: (() -> Void)?
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
    override func mouseUp(with event: NSEvent) {
        if bounds.contains(convert(event.locationInWindow, from: nil)) { clicked?() }
    }
    override func resetCursorRects() { addCursorRect(bounds, cursor: .pointingHand) }
}

final class DropPanel: NSObject {
    let window = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 354, height: 120),
                         styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
    let card = NSVisualEffectView()
    let icon = NSImageView()
    let title = NSTextField(labelWithString: "Catus Drop")
    let name = NSTextField(labelWithString: "")
    let info = NSTextField(labelWithString: "")
    let percent = NSTextField(labelWithString: "")
    let track = NSView()
    let fill = NSView()
    let open = NSButton()
    let close = NSButton()
    let area = ClickArea()
    var files: [URL] = []
    var lastEvent: Event?
    var lastUpdate = 0.0
    var hideAfter = 0.0
    var dismissed = false
    var completing: Timer?
    var now: Double { ProcessInfo.processInfo.systemUptime }

    override init() {
        super.init()
        window.isOpaque = false
        window.backgroundColor = .clear
        window.hasShadow = true
        window.hidesOnDeactivate = false
        window.level = .floating
        window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .ignoresCycle, .transient]
        window.isReleasedWhenClosed = false
        window.title = "Catus Drop"
        card.frame = NSRect(origin: .zero, size: window.frame.size)
        card.material = .popover
        card.blendingMode = .behindWindow
        card.state = .active
        card.wantsLayer = true
        card.layer?.cornerRadius = 18
        card.layer?.masksToBounds = true
        card.layer?.borderWidth = 0.7
        card.layer?.borderColor = NSColor.white.withAlphaComponent(0.22).cgColor
        window.contentView = card
        func add(_ view: NSView, _ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat) {
            view.frame = NSRect(x: x, y: y, width: w, height: h)
            card.addSubview(view)
        }
        add(icon, 16, 84, 23, 23)
        add(title, 46, 86, 267, 19)
        title.font = .systemFont(ofSize: 13, weight: .semibold)
        add(name, 16, 56, 322, 21)
        name.font = .systemFont(ofSize: 15, weight: .medium)
        name.maximumNumberOfLines = 1
        name.lineBreakMode = .byTruncatingMiddle
        add(track, 18, 42, 318, 6)
        track.wantsLayer = true
        track.layer?.cornerRadius = 3
        track.layer?.backgroundColor = NSColor.systemGray.withAlphaComponent(0.22).cgColor
        track.addSubview(fill)
        fill.wantsLayer = true
        fill.layer?.backgroundColor = NSColor.systemTeal.cgColor
        fill.layer?.cornerRadius = 3
        add(info, 16, 12, 266, 19)
        info.font = .monospacedDigitSystemFont(ofSize: 12, weight: .regular)
        info.textColor = .secondaryLabelColor
        add(percent, 282, 12, 56, 19)
        percent.alignment = .right
        percent.font = .monospacedDigitSystemFont(ofSize: 13, weight: .semibold)
        add(area, 0, 0, 354, 120)
        area.clicked = { [weak self] in self?.reveal() }
        add(open, 192, 12, 146, 30)
        open.bezelStyle = .rounded
        open.title = "在 Finder 中显示"
        open.image = NSImage(systemSymbolName: "folder", accessibilityDescription: nil)
        open.imagePosition = .imageLeading
        open.target = self
        open.action = #selector(reveal)
        add(close, 315, 83, 26, 26)
        close.isBordered = false
        close.image = NSImage(systemSymbolName: "xmark", accessibilityDescription: "关闭")
        close.contentTintColor = .secondaryLabelColor
        close.title = ""
        close.toolTip = "关闭提示，不影响传输"
        close.target = self
        close.action = #selector(dismiss)
        Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in self?.tick() }
    }

    func tick() {
        guard window.isVisible else { return }
        if hideAfter > 0 {
            if window.frame.contains(NSEvent.mouseLocation) { hideAfter = now + 20 }
            if now >= hideAfter { dismiss() }
        } else if lastEvent?.state == "receiving", now - lastUpdate > 4 {
            info.stringValue = "等待手机继续发送…"
        }
    }

    func show() {
        if window.isVisible { return }
        guard let screen = NSScreen.screens.first(where: { $0.frame.contains(NSEvent.mouseLocation) })
                ?? NSScreen.main else { return }
        let rect = screen.visibleFrame
        window.setFrameTopLeftPoint(NSPoint(x: rect.maxX - window.frame.width - 16, y: rect.maxY - 14))
        window.orderFrontRegardless()
    }

    func symbol(_ value: String, _ color: NSColor) {
        icon.image = NSImage(systemSymbolName: value, accessibilityDescription: nil)?
            .withSymbolConfiguration(.init(pointSize: 18, weight: .medium))
        icon.contentTintColor = color
    }

    @objc func dismiss() {
        completing?.invalidate()
        window.orderOut(nil)
        dismissed = true
        files.removeAll()
        name.stringValue = ""
    }

    @objc func reveal() {
        guard !files.isEmpty else { return }
        let groups = Dictionary(grouping: files, by: { $0.deletingLastPathComponent() })
        for urls in groups.values {
            NSWorkspace.shared.activateFileViewerSelecting(urls)
        }
        dismiss()
    }

    func setActions(_ ready: Bool) {
        open.isHidden = !ready
        area.isHidden = !ready
        info.frame.size.width = ready ? 170 : 266
    }

    func handle(_ event: Event) {
        let elapsed = now - lastUpdate
        lastUpdate = now
        completing?.invalidate()
        hideAfter = 0
        if lastEvent?.state != "receiving" && lastEvent?.state != "verifying" {
            if elapsed > 2 { files.removeAll() }
            dismissed = false
        }
        lastEvent = event
        if event.state == "saved", let path = event.path {
            let url = URL(fileURLWithPath: path)
            if !files.contains(url) { files.append(url) }
            // Let the next file reuse this panel instead of flashing a receipt for each item.
            completing = Timer.scheduledTimer(withTimeInterval: 0.65, repeats: false) { [weak self] _ in
                self?.receipt()
            }
            return
        }
        if dismissed { return }
        let verifying = event.state == "verifying"
        let active = event.state == "receiving" || verifying
        setActions(!active && !files.isEmpty)
        track.isHidden = !active
        percent.isHidden = !active
        name.stringValue = event.name
        name.toolTip = event.name
        if active {
            symbol("arrow.down.circle.fill", .systemTeal)
            let state = verifying ? "正在校验" : "正在接收"
            title.stringValue = "Catus Drop  ·  " + state + (files.isEmpty ? "" : "  ·  已收 \(files.count) 个")
            let fraction = min(1, Double(event.received) / Double(max(1, event.total)))
            fill.frame = NSRect(x: 0, y: 0, width: track.frame.width * fraction, height: 6)
            percent.stringValue = verifying ? "" : "\(min(99, Int(fraction * 100)))%"
            let rate = event.rate > 0 && !verifying ? String(format: "  ·  %.1f MB/s", Double(event.rate) / 1e6) : ""
            info.stringValue = size(event.received) + " / " + size(event.total) + rate
        } else {
            symbol("exclamationmark.circle.fill", .systemOrange)
            title.stringValue = "Catus Drop  ·  " + (event.state == "invalid" ? "校验失败" : "传输中断")
            info.stringValue = files.isEmpty ? "等待手机重试" : "已保存 \(files.count) 个文件"
            hideAfter = now + 10
        }
        show()
    }

    func size(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }

    func receipt() {
        guard let first = files.first, let event = lastEvent else { return }
        dismissed = false
        symbol("checkmark.circle.fill", .systemGreen)
        title.stringValue = "Catus Drop  ·  传输完成"
        track.isHidden = true
        percent.isHidden = true
        setActions(true)
        let folders = Set(files.map { $0.deletingLastPathComponent().lastPathComponent })
        name.stringValue = files.count == 1 ? first.lastPathComponent : "\(files.count) 个文件"
        name.toolTip = name.stringValue
        info.stringValue = files.count == 1 ? size(event.total) : folders.sorted().joined(separator: "、")
        hideAfter = now + 20
        show()
    }
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory)
let panel = DropPanel()
DispatchQueue.global(qos: .utility).async {
    while let line = readLine() {
        if let event = try? JSONDecoder().decode(Event.self, from: Data(line.utf8)) {
            DispatchQueue.main.async { panel.handle(event) }
        }
    }
    DispatchQueue.main.async { app.terminate(nil) }
}
app.run()
