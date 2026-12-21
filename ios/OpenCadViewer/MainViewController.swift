import UIKit
import ImageIO
import UniformTypeIdentifiers
import OcvCore

final class MainViewController: UIViewController, UIDocumentPickerDelegate {

    private let core = CadCore(dp: 1)
    private lazy var canvas = CadCanvasView(core: core)
    private let home = UIScrollView()
    private let homeStack = UIStackView()
    private let recentStack = UIStackView()
    private let statusLabel = UILabel()
    private let toolsScroll = UIScrollView()
    private let toolsStack = UIStackView()
    private let spinner = UIActivityIndicatorView(style: .large)
    private var toolButtons: [(Int32, UIButton)] = []
    private var fileName = "drawing"
    private var exportURL: URL?

    var skipWelcome = false
    private var welcomeDone = false
    private var welcomeView: UIView?
    private var welcomeAnimating = false

    private let accent = UIColor(red: 0.31, green: 0.76, blue: 0.97, alpha: 1)
    private let dim = UIColor(red: 0.69, green: 0.75, blue: 0.77, alpha: 1)

    // MARK: setup

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(white: 0.07, alpha: 1)
        title = "Open Cad Viewer"
        setupNavBar()
        setupLayout()
        buildTools()
        buildHome()

        core.onStatus = { [weak self] s in self?.statusLabel.text = s }
        core.onEdited = { [weak self] in self?.updateTitle() }
        core.onAskText = { [weak self] title, cb in self?.askText(title: title, button: "Add") { cb($0) } }
        statusLabel.text = "Open a DWG or DXF drawing to start"
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if !skipWelcome && !welcomeDone { showWelcome() }
        welcomeDone = true
    }

    private func setupNavBar() {
        let appearance = UINavigationBarAppearance()
        appearance.configureWithOpaqueBackground()
        appearance.backgroundColor = UIColor(white: 0.1, alpha: 1)
        appearance.titleTextAttributes = [.foregroundColor: UIColor.white]
        navigationController?.navigationBar.standardAppearance = appearance
        navigationController?.navigationBar.scrollEdgeAppearance = appearance

        let more = UIBarButtonItem(title: nil, image: UIImage(systemName: "ellipsis.circle"), primaryAction: nil, menu: buildMenu())
        let layers = UIBarButtonItem(image: UIImage(systemName: "square.3.stack.3d"), style: .plain, target: self, action: #selector(showLayers))
        let open = UIBarButtonItem(image: UIImage(systemName: "folder"), style: .plain, target: self, action: #selector(pickFile))
        navigationItem.rightBarButtonItems = [more, layers, open]
    }

    private func buildMenu() -> UIMenu {
        func a(_ t: String, _ icon: String, _ f: @escaping () -> Void) -> UIAction {
            UIAction(title: t, image: UIImage(systemName: icon)) { _ in f() }
        }
        return UIMenu(children: [
            a("Open drawing", "folder") { [weak self] in self?.pickFile() },
            a("Recent drawings", "clock") { [weak self] in self?.showRecentList() },
            UIMenu(options: .displayInline, children: [
                a("Layers", "square.3.stack.3d") { [weak self] in self?.showLayers() },
                a("Layouts", "doc.richtext") { [weak self] in self?.showLayouts() },
                a("Find text", "magnifyingglass") { [weak self] in self?.findText() },
                a("Fit to screen", "arrow.up.left.and.arrow.down.right") { [weak self] in self?.core.fit() },
                a("Light / dark background", "circle.lefthalf.filled") { [weak self] in self?.toggleBackground() },
            ]),
            UIMenu(options: .displayInline, children: [
                a("Save as DXF", "square.and.arrow.down") { [weak self] in self?.saveDXF() },
                a("Share as image", "photo") { [weak self] in self?.shareImage() },
                a("Share as PDF", "doc") { [weak self] in self?.sharePDF() },
            ]),
            a("About", "info.circle") { [weak self] in self?.showAbout() },
        ])
    }

    private func setupLayout() {
        canvas.translatesAutoresizingMaskIntoConstraints = false
        home.translatesAutoresizingMaskIntoConstraints = false
        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        toolsScroll.translatesAutoresizingMaskIntoConstraints = false
        spinner.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(canvas)
        view.addSubview(home)
        view.addSubview(statusLabel)
        view.addSubview(toolsScroll)
        view.addSubview(spinner)

        statusLabel.font = .systemFont(ofSize: 13)
        statusLabel.textColor = UIColor(white: 0.88, alpha: 1)
        statusLabel.numberOfLines = 3
        statusLabel.backgroundColor = UIColor(white: 0.12, alpha: 1)
        statusLabel.layoutMargins = UIEdgeInsets(top: 6, left: 10, bottom: 6, right: 10)

        toolsScroll.showsHorizontalScrollIndicator = false
        toolsScroll.backgroundColor = UIColor(white: 0.1, alpha: 1)
        toolsStack.axis = .horizontal
        toolsStack.spacing = 6
        toolsStack.translatesAutoresizingMaskIntoConstraints = false
        toolsScroll.addSubview(toolsStack)

        spinner.color = .white
        spinner.hidesWhenStopped = true

        let g = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            canvas.topAnchor.constraint(equalTo: g.topAnchor),
            canvas.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            canvas.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            canvas.bottomAnchor.constraint(equalTo: statusLabel.topAnchor),

            home.topAnchor.constraint(equalTo: canvas.topAnchor),
            home.leadingAnchor.constraint(equalTo: canvas.leadingAnchor),
            home.trailingAnchor.constraint(equalTo: canvas.trailingAnchor),
            home.bottomAnchor.constraint(equalTo: canvas.bottomAnchor),

            statusLabel.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            statusLabel.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            statusLabel.bottomAnchor.constraint(equalTo: toolsScroll.topAnchor),
            statusLabel.heightAnchor.constraint(greaterThanOrEqualToConstant: 34),

            toolsScroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            toolsScroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            toolsScroll.bottomAnchor.constraint(equalTo: g.bottomAnchor),
            toolsScroll.heightAnchor.constraint(equalToConstant: 52),

            toolsStack.leadingAnchor.constraint(equalTo: toolsScroll.contentLayoutGuide.leadingAnchor, constant: 6),
            toolsStack.trailingAnchor.constraint(equalTo: toolsScroll.contentLayoutGuide.trailingAnchor, constant: -6),
            toolsStack.topAnchor.constraint(equalTo: toolsScroll.contentLayoutGuide.topAnchor, constant: 6),
            toolsStack.bottomAnchor.constraint(equalTo: toolsScroll.contentLayoutGuide.bottomAnchor, constant: -6),
            toolsStack.heightAnchor.constraint(equalTo: toolsScroll.frameLayoutGuide.heightAnchor, constant: -12),

            spinner.centerXAnchor.constraint(equalTo: canvas.centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: canvas.centerYAnchor),
        ])
    }

    // MARK: tools row

    private func buildTools() {
        let tools: [(String, Int32)] = [
            ("Pan", 0), ("Select", 1), ("Distance", 2), ("Area", 3), ("X,Y", 4), ("Pen", 5), ("Note", 6),
            ("Line", 7), ("Circle", 8), ("Text", 9), ("Move", 10), ("Copy", 11),
        ]
        for (label, id) in tools {
            var c = UIButton.Configuration.gray()
            c.title = label
            let b = UIButton(configuration: c)
            b.addAction(UIAction { [weak self] _ in self?.selectTool(id) }, for: .touchUpInside)
            toolButtons.append((id, b))
            toolsStack.addArrangedSubview(b)
        }
        let sep = UIView()
        sep.widthAnchor.constraint(equalToConstant: 6).isActive = true
        toolsStack.addArrangedSubview(sep)
        let actions: [(String, () -> Void)] = [
            ("Delete", { [weak self] in self?.core.deleteSelection() }),
            ("Undo", { [weak self] in self?.core.undo() }),
            ("Fit", { [weak self] in self?.core.fit() }),
        ]
        for (label, f) in actions {
            var c = UIButton.Configuration.tinted()
            c.title = label
            let b = UIButton(configuration: c)
            b.addAction(UIAction { _ in f() }, for: .touchUpInside)
            toolsStack.addArrangedSubview(b)
        }
        highlightTool(0)
    }

    private func selectTool(_ id: Int32) {
        core.selectTool(t: id)
        canvas.toolChanged()
        highlightTool(id)
    }

    private func highlightTool(_ id: Int32) {
        for (tid, b) in toolButtons {
            var c: UIButton.Configuration = tid == id ? .filled() : .gray()
            c.title = b.configuration?.title ?? b.title(for: .normal)
            c.baseForegroundColor = tid == id ? .black : .white
            if tid == id { c.baseBackgroundColor = accent }
            b.configuration = c
        }
    }

    // MARK: home screen

    private func buildHome() {
        home.backgroundColor = UIColor(white: 0.07, alpha: 1)
        homeStack.axis = .vertical
        homeStack.alignment = .center
        homeStack.spacing = 10
        homeStack.translatesAutoresizingMaskIntoConstraints = false
        home.addSubview(homeStack)
        NSLayoutConstraint.activate([
            homeStack.topAnchor.constraint(equalTo: home.contentLayoutGuide.topAnchor, constant: 36),
            homeStack.bottomAnchor.constraint(equalTo: home.contentLayoutGuide.bottomAnchor, constant: -24),
            homeStack.leadingAnchor.constraint(equalTo: home.frameLayoutGuide.leadingAnchor, constant: 20),
            homeStack.trailingAnchor.constraint(equalTo: home.frameLayoutGuide.trailingAnchor, constant: -20),
            homeStack.heightAnchor.constraint(greaterThanOrEqualTo: home.frameLayoutGuide.heightAnchor, constant: -60),
        ])

        let icon = UIImageView(image: UIImage(named: "AppLogo"))
        icon.contentMode = .scaleAspectFit
        icon.layer.cornerRadius = 20
        icon.clipsToBounds = true
        icon.widthAnchor.constraint(equalToConstant: 96).isActive = true
        icon.heightAnchor.constraint(equalToConstant: 96).isActive = true

        let title = UILabel()
        title.text = "Open Cad Viewer"
        title.font = .boldSystemFont(ofSize: 26)
        title.textColor = .white

        let tag = UILabel()
        tag.text = "View, measure and mark up DWG and DXF drawings"
        tag.font = .systemFont(ofSize: 15)
        tag.textColor = dim
        tag.numberOfLines = 0
        tag.textAlignment = .center

        var oc = UIButton.Configuration.filled()
        oc.title = "Open drawing"
        oc.baseBackgroundColor = accent
        oc.baseForegroundColor = .black
        oc.cornerStyle = .capsule
        oc.contentInsets = NSDirectionalEdgeInsets(top: 12, leading: 26, bottom: 12, trailing: 26)
        let open = UIButton(configuration: oc)
        open.addAction(UIAction { [weak self] _ in self?.pickFile() }, for: .touchUpInside)

        recentStack.axis = .vertical
        recentStack.spacing = 2
        recentStack.alignment = .fill

        let spacer = UIView()
        spacer.setContentHuggingPriority(.defaultLow, for: .vertical)

        let brand = UIImageView(image: UIImage(named: "BrandLogo"))
        brand.contentMode = .scaleAspectFit
        brand.heightAnchor.constraint(equalToConstant: 96).isActive = true
        brand.widthAnchor.constraint(equalToConstant: 60).isActive = true

        homeStack.addArrangedSubview(icon)
        homeStack.addArrangedSubview(title)
        homeStack.addArrangedSubview(tag)
        homeStack.setCustomSpacing(24, after: tag)
        homeStack.addArrangedSubview(open)
        homeStack.setCustomSpacing(28, after: open)
        homeStack.addArrangedSubview(recentStack)
        recentStack.widthAnchor.constraint(equalTo: homeStack.widthAnchor).isActive = true
        homeStack.addArrangedSubview(spacer)
        homeStack.addArrangedSubview(brand)
        refreshRecent()
    }

    private func refreshRecent() {
        recentStack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        let list = RecentStore.load()
        if list.isEmpty { return }
        let header = UIStackView()
        header.axis = .horizontal
        let h = UILabel()
        h.text = "Recent drawings"
        h.font = .boldSystemFont(ofSize: 14)
        h.textColor = accent
        let clear = UIButton(type: .system)
        clear.setTitle("Clear", for: .normal)
        clear.tintColor = dim
        clear.addAction(UIAction { [weak self] _ in RecentStore.clear(); self?.refreshRecent() }, for: .touchUpInside)
        header.addArrangedSubview(h)
        header.addArrangedSubview(UIView())
        header.addArrangedSubview(clear)
        recentStack.addArrangedSubview(header)
        let df = DateFormatter()
        df.dateStyle = .medium
        df.timeStyle = .short
        for item in list {
            var c = UIButton.Configuration.plain()
            c.title = item.name
            c.subtitle = df.string(from: item.time)
            c.titleLineBreakMode = .byTruncatingMiddle
            c.baseForegroundColor = .white
            c.contentInsets = NSDirectionalEdgeInsets(top: 10, leading: 4, bottom: 10, trailing: 4)
            c.titleAlignment = .leading
            let b = UIButton(configuration: c)
            b.contentHorizontalAlignment = .leading
            b.addAction(UIAction { [weak self] _ in self?.openRecent(item) }, for: .touchUpInside)
            b.addInteraction(UIContextMenuInteraction(delegate: RecentMenu.shared))
            RecentMenu.shared.items[ObjectIdentifier(b)] = (item, { [weak self] in self?.refreshRecent() })
            recentStack.addArrangedSubview(b)
        }
    }

    // MARK: welcome screen

    private func showWelcome() {
        guard let host = navigationController?.view else { return }
        let w = UIView(frame: host.bounds)
        w.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        w.backgroundColor = UIColor(red: 0x0D / 255.0, green: 0x1B / 255.0, blue: 0x2A / 255.0, alpha: 1)

        let app = UIStackView()
        app.axis = .vertical
        app.alignment = .center
        app.spacing = 10
        let icon = UIImageView(image: UIImage(named: "AppLogo"))
        icon.layer.cornerRadius = 26
        icon.clipsToBounds = true
        icon.widthAnchor.constraint(equalToConstant: 120).isActive = true
        icon.heightAnchor.constraint(equalToConstant: 120).isActive = true
        let t = UILabel()
        t.text = "Open Cad Viewer"
        t.font = .boldSystemFont(ofSize: 34)
        t.textColor = .white
        let s = UILabel()
        s.text = "DWG · DXF · Measure · Mark up"
        s.font = .systemFont(ofSize: 15)
        s.textColor = accent
        app.addArrangedSubview(icon)
        app.setCustomSpacing(20, after: icon)
        app.addArrangedSubview(t)
        app.addArrangedSubview(s)

        let brand = UIStackView()
        brand.axis = .vertical
        brand.alignment = .center
        brand.spacing = 2
        let flask = UIImageView()
        flask.contentMode = .scaleAspectFit
        flask.widthAnchor.constraint(equalToConstant: 76).isActive = true
        flask.heightAnchor.constraint(equalToConstant: 101).isActive = true
        let name = UILabel()
        name.attributedText = NSAttributedString(string: "JURAIJ LABS", attributes: [
            .kern: 1.6, .font: UIFont.boldSystemFont(ofSize: 12), .foregroundColor: UIColor.white])
        brand.addArrangedSubview(flask)
        brand.addArrangedSubview(name)

        app.translatesAutoresizingMaskIntoConstraints = false
        brand.translatesAutoresizingMaskIntoConstraints = false
        w.addSubview(app)
        w.addSubview(brand)
        NSLayoutConstraint.activate([
            app.centerXAnchor.constraint(equalTo: w.centerXAnchor),
            app.centerYAnchor.constraint(equalTo: w.centerYAnchor, constant: -60),
            brand.centerXAnchor.constraint(equalTo: w.centerXAnchor),
            brand.bottomAnchor.constraint(equalTo: w.safeAreaLayoutGuide.bottomAnchor, constant: -28),
        ])
        host.addSubview(w)
        welcomeView = w

        // Animated Juraij Labs flask (animated WebP); falls back to the still logo.
        if let url = Bundle.main.url(forResource: "juraij_labs_logo", withExtension: "webp") {
            welcomeAnimating = true
            let status = CGAnimateImageAtURLWithBlock(url as CFURL, nil) { [weak self, weak flask] _, image, stop in
                flask?.image = UIImage(cgImage: image)
                if self?.welcomeAnimating != true { stop.pointee = true }
            }
            if status != noErr {
                flask.image = UIImage(named: "BrandLogo"); name.isHidden = true
            }
        } else {
            flask.image = UIImage(named: "BrandLogo"); name.isHidden = true
        }

        app.alpha = 0
        app.transform = CGAffineTransform(scaleX: 0.6, y: 0.6)
        UIView.animate(withDuration: 0.9, delay: 0, usingSpringWithDamping: 0.6, initialSpringVelocity: 0.4) {
            app.alpha = 1
            app.transform = .identity
        }
        brand.alpha = 0
        brand.transform = CGAffineTransform(translationX: 0, y: 30)
        UIView.animate(withDuration: 0.8, delay: 0.5) {
            brand.alpha = 1
            brand.transform = .identity
        }
        w.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(hideWelcome)))
        DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in self?.hideWelcome() }
    }

    @objc private func hideWelcome() {
        guard let w = welcomeView else { return }
        welcomeView = nil
        UIView.animate(withDuration: 0.38, animations: { w.alpha = 0 }) { [weak self] _ in
            self?.welcomeAnimating = false
            w.removeFromSuperview()
        }
    }

    // MARK: opening files

    @objc private func pickFile() {
        confirmDiscard { [weak self] in
            guard let self else { return }
            var types: [UTType] = [.data]
            if let dwg = UTType(filenameExtension: "dwg") { types.insert(dwg, at: 0) }
            if let dxf = UTType(filenameExtension: "dxf") { types.insert(dxf, at: 0) }
            let p = UIDocumentPickerViewController(forOpeningContentTypes: types, asCopy: true)
            p.delegate = self
            self.present(p, animated: true)
        }
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { return }
        if exportURL != nil {
            // This picker was the "Save as DXF" export.
            exportURL = nil
            core.markSaved()
            updateTitle()
            statusLabel.text = "Saved as DXF (AutoCAD \(core.doc?.versionLabel ?? ""))"
            return
        }
        importAndLoad(url)
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        exportURL = nil
    }

    /// Called when another app (Files, WhatsApp, Mail) opens a drawing with this app.
    func openExternal(_ url: URL) {
        if welcomeView != nil { hideWelcome() }
        skipWelcome = true
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        importAndLoad(url)
    }

    private func importAndLoad(_ url: URL) {
        let name = url.lastPathComponent
        do {
            let local = try RecentStore.add(copying: url, name: name)
            refreshRecent()
            load(local, name: name)
        } catch {
            showError("Can't open the drawing", error.localizedDescription)
        }
    }

    private func openRecent(_ item: RecentItem) {
        confirmDiscard { [weak self] in
            RecentStore.touch(item)
            self?.refreshRecent()
            self?.load(RecentStore.url(of: item), name: item.name)
        }
    }

    private func confirmDiscard(_ then: @escaping () -> Void) {
        guard core.modified else { then(); return }
        let a = UIAlertController(title: "Unsaved changes", message: "Your edits and markups are not saved. Open another drawing anyway?", preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        a.addAction(UIAlertAction(title: "Discard", style: .destructive) { _ in then() })
        present(a, animated: true)
    }

    private func load(_ url: URL, name: String) {
        fileName = name
        spinner.startAnimating()
        statusLabel.text = "Opening \(name)…"
        // A big stack: LibreDWG uses deep recursion on some drawings.
        let t = Thread { [weak self] in
            guard let self else { return }
            do {
                let doc = try self.readDrawing(url)
                self.core.prepare(d: doc)
                DispatchQueue.main.async {
                    self.spinner.stopAnimating()
                    self.home.isHidden = true
                    self.core.setDocument(d: doc)
                    self.navigationItem.prompt = doc.startLayout?.name
                    self.updateTitle()
                    self.statusLabel.text = self.core.summary()
                }
            } catch {
                let msg = (error as NSError).localizedDescription
                DispatchQueue.main.async {
                    self.spinner.stopAnimating()
                    self.statusLabel.text = msg
                    self.showError("Can't open the drawing", msg)
                }
            }
        }
        t.stackSize = 64 << 20
        t.start()
    }

    private struct OpenError: LocalizedError {
        let errorDescription: String?
        init(_ m: String) { errorDescription = m }
    }

    /// Reads a DWG (converted with LibreDWG) or DXF file into the shared engine. Runs off the main thread.
    private func readDrawing(_ url: URL) throws -> CadDocument {
        let fh = try FileHandle(forReadingFrom: url)
        let head = fh.readData(ofLength: 6)
        try? fh.close()
        let magic = String(decoding: head, as: UTF8.self)
        var dxfURL = url
        var fromDwg = false
        if magic.hasPrefix("AC1") || magic.hasPrefix("AC2") || magic.hasPrefix("MC0") {
            DispatchQueue.main.async { self.statusLabel.text = "Reading DWG…" }
            let out = FileManager.default.temporaryDirectory.appendingPathComponent("converted.dxf")
            try? FileManager.default.removeItem(at: out)
            let code = ocv_dwg_to_dxf(url.path, out.path)
            if code != 0 {
                throw OpenError("This DWG could not be read (error \(code)). If it was saved by a very new AutoCAD, save it as DWG 2018 or DXF and try again.")
            }
            dxfURL = out
            fromDwg = true
        }
        let data = try Data(contentsOf: dxfURL)
        var utf8 = true
        var text = String(data: data, encoding: .utf8)
        if text == nil {
            utf8 = false
            text = String(data: data, encoding: .windowsCP1252) ?? String(decoding: data, as: UTF8.self)
        }
        do {
            return try DxfReader.shared.readText(decoded: text!, utf8: utf8)
        } catch {
            let why = (error as NSError).localizedDescription
            throw OpenError(why + (fromDwg ? "\n\n(The file is a DWG; this happened after LibreDWG converted it.)" : "\n\n(The file was opened as DXF.)"))
        }
    }

    private func updateTitle() {
        if core.doc == nil { title = "Open Cad Viewer"; return }
        title = fileName + (core.modified ? " •" : "")
    }

    // MARK: menu actions

    private func needDoc() -> Bool {
        if core.doc == nil { statusLabel.text = "Open a drawing first"; return false }
        return true
    }

    @objc private func showLayers() {
        guard needDoc() else { return }
        let layers = core.layerList()
        let rows = layers.map { ListPickerViewController.Row(title: $0.name, subtitle: nil, checked: $0.visible) }
        let vc = ListPickerViewController(title: "Layers (\(layers.count))", rows: rows) { i, picker in
            layers[i].visible.toggle()
            picker.setChecked(i, layers[i].visible)
        }
        vc.extraButtonTitle = "All on"
        vc.onExtraButton = { picker in
            for l in layers { l.visible = true }
            picker.setAllChecked(true)
        }
        vc.onDone = { [weak self] in
            _ = self?.core.doc?.applyLayerChanges()
            self?.core.rebuild()
        }
        present(UINavigationController(rootViewController: vc), animated: true)
    }

    private func showLayouts() {
        guard needDoc() else { return }
        let layouts = core.layoutList()
        if layouts.isEmpty { statusLabel.text = "This drawing has no layouts, only model space"; return }
        var rows = [ListPickerViewController.Row(title: "Model", subtitle: nil, checked: core.layout == nil)]
        for l in layouts { rows.append(.init(title: l.name, subtitle: nil, checked: core.layout === l)) }
        let vc = ListPickerViewController(title: "Layouts", rows: rows) { [weak self] i, picker in
            picker.dismiss(animated: true)
            guard let self else { return }
            let target: Layout? = i == 0 ? nil : layouts[i - 1]
            self.spinner.startAnimating()
            DispatchQueue.global(qos: .userInitiated).async {
                if let t = target, let d = self.core.doc { _ = d.layoutPrims(l: t) }
                DispatchQueue.main.async {
                    self.spinner.stopAnimating()
                    self.core.showLayout(l: target)
                    self.navigationItem.prompt = target?.name
                }
            }
        }
        present(UINavigationController(rootViewController: vc), animated: true)
    }

    private func findText() {
        guard needDoc() else { return }
        askText(title: "Find text", button: "Find") { [weak self] q in
            guard let self else { return }
            let query = q.trimmingCharacters(in: .whitespaces)
            if query.isEmpty { return }
            let found = self.core.findText(q: query)
            if found.isEmpty { self.statusLabel.text = "No text found for \"\(query)\""; return }
            if found.count == 1 { self.core.showFound(f: found[0]); return }
            let rows = found.map { ListPickerViewController.Row(title: $0.label, subtitle: nil, checked: nil) }
            let vc = ListPickerViewController(title: "\(found.count)\(found.count >= 200 ? "+" : "") matches", rows: rows) { i, picker in
                picker.dismiss(animated: true)
                self.core.showFound(f: found[i])
            }
            self.present(UINavigationController(rootViewController: vc), animated: true)
        }
    }

    private func showRecentList() {
        let list = RecentStore.load()
        if list.isEmpty { statusLabel.text = "No recent drawings yet"; return }
        let df = DateFormatter()
        df.dateStyle = .medium
        df.timeStyle = .short
        let rows = list.map { ListPickerViewController.Row(title: $0.name, subtitle: df.string(from: $0.time), checked: nil) }
        let vc = ListPickerViewController(title: "Recent drawings", rows: rows) { [weak self] i, picker in
            picker.dismiss(animated: true)
            self?.openRecent(list[i])
        }
        present(UINavigationController(rootViewController: vc), animated: true)
    }

    private func toggleBackground() {
        core.dark.toggle()
        canvas.setNeedsDisplay()
    }

    private func saveDXF() {
        guard needDoc() else { return }
        let base = (fileName as NSString).deletingPathExtension
        let url = FileManager.default.temporaryDirectory.appendingPathComponent((base.isEmpty ? "drawing" : base) + ".dxf")
        spinner.startAnimating()
        let utf8 = core.saveIsUtf8()
        var data = Data()
        do {
            try core.saveText { chunk in
                if let d = chunk.data(using: utf8 ? .utf8 : .windowsCP1252, allowLossyConversion: true) { data.append(d) }
            }
            try data.write(to: url)
        } catch {
            spinner.stopAnimating()
            statusLabel.text = "Save failed: \((error as NSError).localizedDescription)"
            return
        }
        spinner.stopAnimating()
        exportURL = url
        let p = UIDocumentPickerViewController(forExporting: [url], asCopy: true)
        p.delegate = self
        present(p, animated: true)
    }

    private func share(_ url: URL) {
        let vc = UIActivityViewController(activityItems: [url], applicationActivities: nil)
        // iPad shows the share sheet as a popover; anchor it to the menu button area.
        vc.popoverPresentationController?.sourceView = view
        vc.popoverPresentationController?.sourceRect = CGRect(x: view.bounds.maxX - 60, y: view.safeAreaInsets.top, width: 1, height: 1)
        present(vc, animated: true)
    }

    private func shareImage() {
        guard needDoc() else { return }
        let base = (fileName as NSString).deletingPathExtension
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(base + ".png")
        guard let png = canvas.exportImage().pngData() else { return }
        do { try png.write(to: url); share(url) } catch { statusLabel.text = error.localizedDescription }
    }

    private func sharePDF() {
        guard needDoc() else { return }
        let base = (fileName as NSString).deletingPathExtension
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(base + ".pdf")
        do { try canvas.exportPDF(to: url); share(url) } catch { statusLabel.text = error.localizedDescription }
    }

    private func showAbout() {
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""
        let a = UIAlertController(title: "Open Cad Viewer \(v)",
                                  message: "View, measure, mark up and edit DWG and DXF drawings.\n\nMade by Juraij Labs\n\nDWG reading by GNU LibreDWG.\nThis app is free software under the GNU GPL version 3 or later.",
                                  preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "OK", style: .default))
        present(a, animated: true)
    }

    // MARK: dialogs

    private func askText(title: String, button: String, _ done: @escaping (String) -> Void) {
        let a = UIAlertController(title: title, message: nil, preferredStyle: .alert)
        a.addTextField { $0.placeholder = "Type here" }
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        a.addAction(UIAlertAction(title: button, style: .default) { _ in done(a.textFields?.first?.text ?? "") })
        present(a, animated: true)
    }

    private func showError(_ title: String, _ message: String) {
        let a = UIAlertController(title: title, message: message, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "OK", style: .default))
        present(a, animated: true)
    }
}

/// Long-press menu on a recent drawing: remove it from the list.
final class RecentMenu: NSObject, UIContextMenuInteractionDelegate {
    static let shared = RecentMenu()
    var items: [ObjectIdentifier: (RecentItem, () -> Void)] = [:]

    func contextMenuInteraction(_ interaction: UIContextMenuInteraction,
                                configurationForMenuAtLocation location: CGPoint) -> UIContextMenuConfiguration? {
        guard let v = interaction.view, let entry = items[ObjectIdentifier(v)] else { return nil }
        let item = entry.0
        let refresh = entry.1
        return UIContextMenuConfiguration(identifier: nil, previewProvider: nil) { _ in
            UIMenu(children: [UIAction(title: "Remove from recent", image: UIImage(systemName: "trash"), attributes: .destructive) { _ in
                RecentStore.remove(item)
                refresh()
            }])
        }
    }
}
