import UIKit
import ImageIO
import UniformTypeIdentifiers
import OcvCore

final class MainViewController: UIViewController, UIDocumentPickerDelegate {
    private let sizePanel = UIStackView()
    private var sizeFields: [UITextField] = []
    private var sizePanelTool: Int32 = -1

    private let core = CadCore(dp: 1)
    private lazy var canvas = CadCanvasView(core: core)
    private let home = UIScrollView()
    private let homeStack = UIStackView()
    private let recentStack = UIStackView()
    private let statusLabel = UILabel()
    private let bottomStack = UIStackView()
    private let subScroll = UIScrollView()
    private let subStack = UIStackView()
    private let catBar = UIStackView()
    private let topBar = UIStackView()
    private let topBarBox = UIView()
    private let spinner = UIActivityIndicatorView(style: .large)
    private var catButtons: [UIButton] = []
    private var openCat = -1
    private var fullScreen = false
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

        core.onStatus = { [weak self] s in
            self?.statusLabel.text = s
            self?.updateSizePanel()
        }
        // Side panel for exact sizes (Line, Polyline, Circle, Rectangle): type the value, tap OK, and the shape is
        // drawn from the start point (already tapped, or the next tap). Tapping two points still draws by hand.
        sizePanel.axis = .vertical
        sizePanel.spacing = 6
        sizePanel.isLayoutMarginsRelativeArrangement = true
        sizePanel.layoutMargins = UIEdgeInsets(top: 10, left: 12, bottom: 10, right: 12)
        sizePanel.backgroundColor = UIColor(red: 0.12, green: 0.12, blue: 0.14, alpha: 0.95)
        sizePanel.layer.cornerRadius = 14
        sizePanel.layer.borderWidth = 1
        sizePanel.layer.borderColor = UIColor(white: 0.25, alpha: 1).cgColor
        sizePanel.isHidden = true
        sizePanel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(sizePanel)
        NSLayoutConstraint.activate([
            sizePanel.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -8),
            sizePanel.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerYAnchor),
            sizePanel.widthAnchor.constraint(equalToConstant: 175),
        ])
        core.onEdited = { [weak self] in self?.updateTitle() }
        core.onAskText = { [weak self] title, cb in
            let numeric = title.hasPrefix("Rotate") || title.hasPrefix("Scale") || title.hasPrefix("Offset")
            self?.askText(title: title, button: (numeric || title.hasPrefix("Arrow")) ? "OK" : "Add", numeric: numeric) { cb($0) }
        }
        let defaults = UserDefaults.standard
        core.showUnit = defaults.string(forKey: "showUnit") ?? ""
        if defaults.object(forKey: "decimals") != nil { core.decimals = Int32(defaults.integer(forKey: "decimals")) }
        statusLabel.text = "Open a DWG or DXF drawing to start"
    }

    private func updateSizePanel() {
        let labels = core.panelLabels()
        if labels.isEmpty { sizePanel.isHidden = true; sizePanelTool = -1; return }
        if sizePanelTool != core.tool {
            sizePanelTool = core.tool
            sizePanel.arrangedSubviews.forEach { $0.removeFromSuperview() }
            sizeFields.removeAll()
            let t = UILabel()
            t.text = core.panelTitle()
            t.font = .boldSystemFont(ofSize: 15)
            t.textColor = .white
            sizePanel.addArrangedSubview(t)
            let byValue = UserDefaults.standard.bool(forKey: "sizeByValue")
            let mode = UISegmentedControl(items: ["By hand", "By value"])
            mode.selectedSegmentIndex = byValue ? 1 : 0
            mode.addAction(UIAction { [weak self] a in
                guard let self = self, let sc = a.sender as? UISegmentedControl else { return }
                UserDefaults.standard.set(sc.selectedSegmentIndex == 1, forKey: "sizeByValue")
                if sc.selectedSegmentIndex == 0 { self.core.clearPendingSize() }
                self.sizePanelTool = -1
                self.updateSizePanel()
            }, for: .valueChanged)
            sizePanel.addArrangedSubview(mode)
            if !byValue {
                let h = UILabel()
                h.text = "Tap the first point, then the second point"
                h.font = .systemFont(ofSize: 11)
                h.textColor = UIColor(white: 0.55, alpha: 1)
                h.numberOfLines = 0
                sizePanel.addArrangedSubview(h)
                sizePanel.isHidden = false
                return
            }
            for label in labels {
                let l = UILabel()
                l.text = label
                l.font = .systemFont(ofSize: 12)
                l.textColor = UIColor(white: 0.7, alpha: 1)
                l.adjustsFontSizeToFitWidth = true
                sizePanel.addArrangedSubview(l)
                let f = UITextField()
                f.borderStyle = .roundedRect
                f.autocorrectionType = .no
                f.autocapitalizationType = .none
                f.keyboardType = .numbersAndPunctuation
                f.returnKeyType = .done
                f.addAction(UIAction { [weak self] _ in self?.applySizePanel() }, for: .editingDidEndOnExit)
                sizeFields.append(f)
                sizePanel.addArrangedSubview(f)
            }
            var cfg = UIButton.Configuration.filled()
            cfg.title = "OK"
            let ok = UIButton(configuration: cfg)
            ok.addAction(UIAction { [weak self] _ in self?.applySizePanel() }, for: .touchUpInside)
            sizePanel.addArrangedSubview(ok)
            let hint = UILabel()
            hint.text = "Type the size, tap OK, then tap the start point"
            hint.font = .systemFont(ofSize: 11)
            hint.textColor = UIColor(white: 0.55, alpha: 1)
            hint.numberOfLines = 0
            sizePanel.addArrangedSubview(hint)
        }
        sizePanel.isHidden = false
    }

    private func applySizePanel() {
        view.endEditing(true)
        core.applyPanel(values: sizeFields.map { $0.text ?? "" })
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
        for v in [canvas, home, bottomStack, spinner, topBarBox] as [UIView] {
            v.translatesAutoresizingMaskIntoConstraints = false
            view.addSubview(v)
        }
        statusLabel.font = .systemFont(ofSize: 13)
        statusLabel.textColor = UIColor(white: 0.88, alpha: 1)
        statusLabel.numberOfLines = 3
        statusLabel.backgroundColor = UIColor(white: 0.12, alpha: 1)

        subScroll.showsHorizontalScrollIndicator = false
        subScroll.backgroundColor = UIColor(red: 0.10, green: 0.106, blue: 0.118, alpha: 1)
        subStack.axis = .horizontal
        subStack.spacing = 8
        subStack.translatesAutoresizingMaskIntoConstraints = false
        subScroll.addSubview(subStack)
        subScroll.isHidden = true

        catBar.axis = .horizontal
        catBar.distribution = .fillEqually
        catBar.backgroundColor = UIColor(red: 0.137, green: 0.145, blue: 0.16, alpha: 1)

        bottomStack.axis = .vertical
        bottomStack.addArrangedSubview(statusLabel)
        bottomStack.addArrangedSubview(subScroll)
        bottomStack.addArrangedSubview(catBar)

        // Floating quick bar (save, undo, redo, fit, full screen), like DWG FastView.
        topBarBox.backgroundColor = UIColor(red: 0.133, green: 0.141, blue: 0.157, alpha: 0.92)
        topBarBox.layer.cornerRadius = 14
        topBarBox.layer.borderWidth = 1
        topBarBox.layer.borderColor = UIColor(white: 1, alpha: 0.2).cgColor
        topBarBox.isHidden = true
        topBar.axis = .horizontal
        topBar.translatesAutoresizingMaskIntoConstraints = false
        topBarBox.addSubview(topBar)

        spinner.color = .white
        spinner.hidesWhenStopped = true

        let g = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            canvas.topAnchor.constraint(equalTo: g.topAnchor),
            canvas.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            canvas.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            canvas.bottomAnchor.constraint(equalTo: bottomStack.topAnchor),

            home.topAnchor.constraint(equalTo: canvas.topAnchor),
            home.leadingAnchor.constraint(equalTo: canvas.leadingAnchor),
            home.trailingAnchor.constraint(equalTo: canvas.trailingAnchor),
            home.bottomAnchor.constraint(equalTo: canvas.bottomAnchor),

            bottomStack.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            bottomStack.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            bottomStack.bottomAnchor.constraint(equalTo: g.bottomAnchor),
            statusLabel.heightAnchor.constraint(greaterThanOrEqualToConstant: 34),
            subScroll.heightAnchor.constraint(equalToConstant: 52),
            catBar.heightAnchor.constraint(equalToConstant: 58),

            subStack.leadingAnchor.constraint(equalTo: subScroll.contentLayoutGuide.leadingAnchor, constant: 10),
            subStack.trailingAnchor.constraint(equalTo: subScroll.contentLayoutGuide.trailingAnchor, constant: -10),
            subStack.topAnchor.constraint(equalTo: subScroll.contentLayoutGuide.topAnchor, constant: 7),
            subStack.bottomAnchor.constraint(equalTo: subScroll.contentLayoutGuide.bottomAnchor, constant: -7),
            subStack.heightAnchor.constraint(equalTo: subScroll.frameLayoutGuide.heightAnchor, constant: -14),

            topBarBox.topAnchor.constraint(equalTo: canvas.topAnchor, constant: 10),
            topBarBox.trailingAnchor.constraint(equalTo: canvas.trailingAnchor, constant: -10),
            topBar.topAnchor.constraint(equalTo: topBarBox.topAnchor, constant: 2),
            topBar.bottomAnchor.constraint(equalTo: topBarBox.bottomAnchor, constant: -2),
            topBar.leadingAnchor.constraint(equalTo: topBarBox.leadingAnchor, constant: 2),
            topBar.trailingAnchor.constraint(equalTo: topBarBox.trailingAnchor, constant: -2),

            spinner.centerXAnchor.constraint(equalTo: canvas.centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: canvas.centerYAnchor),
        ])
    }

    // MARK: FastView-style bars

    private struct Tool { let label: String; let id: Int32?; let action: () -> Void }
    private struct Cat { let label: String; let icon: String; let tools: [Tool] }
    private var cats: [Cat] = []

    private func buildTools() {
        func t(_ l: String, _ id: Int32) -> Tool { Tool(label: l, id: id) { [weak self] in self?.selectTool(id) } }
        func a(_ l: String, _ f: @escaping () -> Void) -> Tool { Tool(label: l, id: nil, action: f) }
        cats = [
            Cat(label: "Annotation", icon: "text.bubble", tools: [t("Sketch", 5), t("Note", 6), t("Text", 9), t("Arrow", 19),
                                                                   t("Revcloud", 18), t("Rectangle", 17),
                                                                   a("Colour") { [weak self] in self?.pickColor(title: "Markup colour") { self?.core.markupColor = $0 } }]),
            Cat(label: "Draw", icon: "pencil", tools: [t("Polyline", 21), t("Line", 7), t("Text", 9), t("Circle", 8), t("Arc", 22),
                                                        t("Rectangle", 17), t("Ellipse", 23), t("Sketch", 5), t("Leader", 19), t("Revcloud", 18),
                                                        a("Length 123") { [weak self] in self?.core.enterLength() }]),
            Cat(label: "Edit", icon: "square.and.pencil", tools: [t("Pan", 0), t("Select", 1), t("Move", 10), t("Copy", 11),
                                                              t("Rotate", 15), t("Scale", 16), t("Offset", 29),
                                                              a("Length 123") { [weak self] in self?.core.enterLength() },
                                                              a("Delete") { [weak self] in self?.core.deleteSelection() }]),
            Cat(label: "Layer", icon: "square.3.stack.3d", tools: [
                a("Layer List") { [weak self] in self?.showLayers() },
                a("New layer") { [weak self] in self?.newLayer() },
                t("Layer Off", 30), t("Off Other layers", 31),
                a("Layer Previous") { [weak self] in self?.core.layerPrevious() },
                a("All Layers On") { [weak self] in self?.core.allLayersOn() },
                t("Make Current", 32)]),
            Cat(label: "Measure", icon: "ruler", tools: [t("Distance", 2), t("Continuous", 24), t("Area", 3), t("ID Point", 4),
                                                          t("Arc Length", 13), t("Entity", 14), t("Angle", 12),
                                                          a("Result") { [weak self] in self?.showRecords() },
                                                          a("Clear") { [weak self] in self?.core.clearMarks() },
                                                          a("Precision") { [weak self] in self?.showUnits() }]),
            Cat(label: "Dimension", icon: "arrow.left.and.right.square", tools: [t("Aligned", 20), t("Linear", 25), t("Angular", 28),
                                                                                  t("Radius", 26), t("Diameter", 27)]),
            Cat(label: "Color", icon: "paintpalette", tools: []),
            Cat(label: "Tool", icon: "wrench.and.screwdriver", tools: [
                a("New drawing") { [weak self] in self?.newDrawing() },
                a("Find") { [weak self] in self?.findText() },
                a("Share image") { [weak self] in self?.shareImage() },
                a("Share PDF") { [weak self] in self?.sharePDF() },
                a("Background") { [weak self] in self?.toggleBackground() },
                a("Recent") { [weak self] in self?.showRecentList() },
                a("Close drawing") { [weak self] in self?.closeDrawing() },
                a("About") { [weak self] in self?.showAbout() },
            ]),
            Cat(label: "Layout", icon: "doc.richtext", tools: []),
        ]
        for (i, c) in cats.enumerated() {
            var cfg = UIButton.Configuration.plain()
            cfg.image = UIImage(systemName: c.icon, withConfiguration: UIImage.SymbolConfiguration(pointSize: 19, weight: .regular))
            cfg.imagePlacement = .top
            cfg.imagePadding = 4
            cfg.attributedTitle = AttributedString(c.label, attributes: AttributeContainer([.font: UIFont.systemFont(ofSize: 11)]))
            cfg.contentInsets = NSDirectionalEdgeInsets(top: 6, leading: 2, bottom: 6, trailing: 2)
            let b = UIButton(configuration: cfg)
            b.addAction(UIAction { [weak self] _ in self?.onCategory(i) }, for: .touchUpInside)
            catButtons.append(b)
            catBar.addArrangedSubview(b)
        }
        func q(_ icon: String, _ f: @escaping () -> Void) {
            var c = UIButton.Configuration.plain()
            c.image = UIImage(systemName: icon, withConfiguration: UIImage.SymbolConfiguration(pointSize: 17, weight: .regular))
            c.baseForegroundColor = .white
            let b = UIButton(configuration: c)
            b.widthAnchor.constraint(equalToConstant: 44).isActive = true
            b.heightAnchor.constraint(equalToConstant: 44).isActive = true
            b.addAction(UIAction { _ in f() }, for: .touchUpInside)
            topBar.addArrangedSubview(b)
        }
        q("square.and.arrow.down") { [weak self] in self?.saveDXF() }
        q("arrow.uturn.backward") { [weak self] in self?.core.undo() }
        q("arrow.uturn.forward") { [weak self] in self?.core.redo() }
        q("viewfinder") { [weak self] in self?.core.fit() }
        q("arrow.up.left.and.arrow.down.right") { [weak self] in self?.setFullScreen(!(self?.fullScreen ?? false)) }
        refreshBars()
    }

    private func onCategory(_ i: Int) {
        guard needDoc() else { return }
        switch cats[i].label {
        case "Layout": showLayouts(); return
        case "Color":
            pickColor(title: core.selectionCount > 0 ? "Colour of the selected objects (and new ones)" : "Colour of new objects") { [weak self] in
                self?.core.setCurrentColor(aci: $0)
            }
            return
        default: break
        }
        openCat = openCat == i ? -1 : i
        refreshBars()
    }

    private func selectTool(_ id: Int32) {
        core.selectTool(t: id)
        canvas.toolChanged()
        refreshBars()
    }

    /** Highlights the category holding the active tool and fills the tool row of the open category. */
    private func refreshBars() {
        // the tool tabs only once a drawing is open (not on the start screen); the status line shows progress
        statusLabel.isHidden = fullScreen
        catBar.isHidden = core.doc == nil || fullScreen
        if core.doc == nil { subScroll.isHidden = true; return }
        for (i, b) in catButtons.enumerated() {
            let active = i == openCat || (core.tool != 0 && cats[i].tools.contains { $0.id == core.tool })
            b.configuration?.baseForegroundColor = active ? accent : dim
        }
        subStack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        guard openCat >= 0, !fullScreen else { subScroll.isHidden = true; return }
        subScroll.isHidden = false
        for tool in cats[openCat].tools {
            let selected = tool.id != nil && tool.id == core.tool
            var c: UIButton.Configuration = selected ? .filled() : .gray()
            c.title = tool.label
            c.cornerStyle = .capsule
            c.baseBackgroundColor = selected ? accent : UIColor(red: 0.17, green: 0.18, blue: 0.2, alpha: 1)
            c.baseForegroundColor = selected ? .black : .white
            let b = UIButton(configuration: c)
            b.addAction(UIAction { _ in tool.action() }, for: .touchUpInside)
            subStack.addArrangedSubview(b)
        }
    }

    /** Full screen hides the title bar, status line and bars; the floating bar stays to come back. */
    private func setFullScreen(_ on: Bool) {
        fullScreen = on
        navigationController?.setNavigationBarHidden(on, animated: true)
        refreshBars()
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
        // An empty sheet to draw on from scratch
        var nc = UIButton.Configuration.bordered()
        nc.title = "New drawing"
        nc.baseForegroundColor = accent
        nc.cornerStyle = .capsule
        nc.contentInsets = NSDirectionalEdgeInsets(top: 10, leading: 24, bottom: 10, trailing: 24)
        let newBtn = UIButton(configuration: nc)
        newBtn.addAction(UIAction { [weak self] _ in self?.newDrawing() }, for: .touchUpInside)
        homeStack.setCustomSpacing(12, after: open)
        homeStack.addArrangedSubview(newBtn)
        homeStack.setCustomSpacing(28, after: newBtn)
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
            types.append(.pdf)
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
                    self.topBarBox.isHidden = false
                    self.openCat = -1
                    self.core.setDocument(d: doc)
                    self.navigationItem.prompt = doc.startLayout?.name
                    self.updateTitle()
                    self.statusLabel.text = self.pdfNote ?? self.core.summary()
                    self.refreshBars()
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

    private var pdfNote: String?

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
        pdfNote = nil
        if magic.hasPrefix("%PDF") {
            DispatchQueue.main.async { self.statusLabel.text = "Reading PDF…" }
            let data = try Data(contentsOf: url)
            let latin = String(data: data, encoding: .isoLatin1) ?? ""
            let converted = Result { try PdfImport.shared.toDxfLatin1(text: latin) }
            if case .failure(let e) = converted { throw OpenError((e as NSError).localizedDescription) }
            guard case .success(let r) = converted else { throw OpenError("This PDF could not be read.") }
            if r.lines + r.fills + r.texts == 0 {
                throw OpenError(r.images > 0 ? "This PDF is a picture (a scan), so there are no lines in it to turn into a drawing."
                                             : "No lines or text were found in this PDF.")
            }
            pdfNote = "From PDF: \(r.pages) page\(r.pages == 1 ? "" : "s"), \(r.lines) lines, \(r.fills) filled shapes, \(r.texts) texts"
                + (r.images > 0 ? " (\(r.images) pictures left out)" : "") + ". Sizes in mm as on the paper. Save makes a DXF."
            return try DxfReader.shared.readText(decoded: r.dxf, utf8: true)
        }
        if magic.hasPrefix("AC1") || magic.hasPrefix("AC2") || magic.hasPrefix("MC0") {
            DispatchQueue.main.async { self.statusLabel.text = "Reading DWG…" }
            // Quick way first: LibreDWG hands the drawing over as binary DXF, read straight into the engine.
            let bin = FileManager.default.temporaryDirectory.appendingPathComponent("converted.dxb")
            try? FileManager.default.removeItem(at: bin)
            if ocv_dwg_to_dxfb(url.path, bin.path) == 0, let doc = try? IosFiles.shared.readDrawing(path: bin.path) {
                try? FileManager.default.removeItem(at: bin)
                return doc
            }
            try? FileManager.default.removeItem(at: bin)
            // Otherwise the older way, through text DXF.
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

    // PDF settings like DWG FastView: paper size, orientation, colour and what to print.
    private let paperSizes: [(String, CGSize)] = [("A4", CGSize(width: 595, height: 842)), ("A3", CGSize(width: 842, height: 1191)),
                                                  ("A2", CGSize(width: 1191, height: 1684)), ("A1", CGSize(width: 1684, height: 2384)),
                                                  ("Letter", CGSize(width: 612, height: 792))]
    private var pdfPaper = 0
    private var pdfOrient = 0 // 0 auto, 1 portrait, 2 landscape
    private var pdfMono = false
    private var pdfWhole = true
    private var pdfQuality = 0 // 0 high (sharp text), 1 small, 2 vector

    private func sharePDF() {
        guard needDoc() else { return }
        let orient = ["Automatic", "Portrait", "Landscape"]
        let msg = "Paper \(paperSizes[pdfPaper].0) • \(orient[pdfOrient]) • \(pdfMono ? "Black and white" : "Colour") • \(pdfWhole ? "Whole drawing" : "What is on screen") • \(["High quality", "Small file", "Vector"][pdfQuality])"
        let a = UIAlertController(title: "Export PDF", message: msg, preferredStyle: .actionSheet)
        a.addAction(UIAlertAction(title: "Share PDF", style: .default) { [weak self] _ in self?.writePDF() })
        a.addAction(UIAlertAction(title: "Choose an area, then share", style: .default) { [weak self] _ in
            guard let self = self else { return }
            self.core.pickPdfArea { [weak self] in
                DispatchQueue.main.async { self?.writePDF(area: true) }
            }
        })
        a.addAction(UIAlertAction(title: "Paper size…", style: .default) { [weak self] _ in
            guard let self = self else { return }
            self.choose(title: "Paper size", options: self.paperSizes.map { $0.0 }) { self.pdfPaper = $0; self.sharePDF() }
        })
        a.addAction(UIAlertAction(title: "Orientation…", style: .default) { [weak self] _ in
            self?.choose(title: "Orientation", options: orient) { self?.pdfOrient = $0; self?.sharePDF() }
        })
        a.addAction(UIAlertAction(title: pdfMono ? "Print in colour" : "Print in black and white", style: .default) { [weak self] _ in
            self?.pdfMono.toggle(); self?.sharePDF()
        })
        a.addAction(UIAlertAction(title: pdfWhole ? "Print what is on screen" : "Print the whole drawing", style: .default) { [weak self] _ in
            self?.pdfWhole.toggle(); self?.sharePDF()
        })
        a.addAction(UIAlertAction(title: "Quality…", style: .default) { [weak self] _ in
            self?.choose(title: "Quality", options: ["High: sharp text (300 dpi, a few MB)", "Small file (200 dpi, compressed)",
                                                     "Vector lines (zoomable, can be large)"]) { self?.pdfQuality = $0; self?.sharePDF() }
        })
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        anchor(a)
        present(a, animated: true)
    }

    private func writePDF(area: Bool = false) {
        let base = (fileName as NSString).deletingPathExtension
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(base + ".pdf")
        let land: Bool? = pdfOrient == 0 ? nil : pdfOrient == 2
        core.usePdfArea = area
        defer { core.usePdfArea = false; core.hidePdfArea() }
        do {
            try canvas.exportPDF(to: url, paper: paperSizes[pdfPaper].1, landscape: land, mono: pdfMono, whole: pdfWhole && !area, quality: pdfQuality)
            if let size = (try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? Int {
                statusLabel.text = "PDF ready: \(size / 1024) KB"
            }
            share(url)
        } catch { statusLabel.text = error.localizedDescription }
    }

    /// Action sheets on iPad need an anchor.
    private func anchor(_ a: UIAlertController) {
        a.popoverPresentationController?.sourceView = view
        a.popoverPresentationController?.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.maxY - 80, width: 1, height: 1)
    }

    private func choose(title: String, options: [String], _ done: @escaping (Int) -> Void) {
        let a = UIAlertController(title: title, message: nil, preferredStyle: .actionSheet)
        for (i, o) in options.enumerated() {
            a.addAction(UIAlertAction(title: o, style: .default) { _ in done(i) })
        }
        a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        anchor(a)
        present(a, animated: true)
    }

    private let colorChoices: [(String, Int32)] = [("Red", 1), ("Yellow", 2), ("Green", 3), ("Cyan", 4), ("Blue", 5), ("Magenta", 6),
                                                   ("White / black", 7), ("Grey", 8), ("Orange", 30), ("ByLayer", 256)]

    /// Quit the drawing: back to the start screen (asks first when there are unsaved changes).
    /// An empty drawing in mm to draw on from scratch (asks first when there are unsaved changes).
    private func newDrawing() {
        let start = { [weak self] in
            guard let self = self else { return }
            self.fileName = "New drawing"
            self.home.isHidden = true
            self.topBarBox.isHidden = false
            self.openCat = -1
            self.core.startNewDrawing()
            self.canvas.toolChanged()
            self.navigationItem.prompt = nil
            self.updateTitle()
            self.refreshBars()
            self.statusLabel.text = "New drawing (mm). Line is ready: tap two points, or use By value for an exact length. Save makes a DXF."
        }
        if core.modified {
            let a = UIAlertController(title: "Start a new drawing?", message: "Your changes are not saved.", preferredStyle: .alert)
            a.addAction(UIAlertAction(title: "New drawing", style: .destructive) { _ in start() })
            a.addAction(UIAlertAction(title: "Save first", style: .default) { [weak self] _ in self?.saveDXF() })
            a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
            present(a, animated: true)
        } else { start() }
    }

    private func closeDrawing() {
        guard core.doc != nil else { return }
        let close = { [weak self] in
            guard let self = self else { return }
            self.core.closeDocument()
            self.openCat = -1
            self.home.isHidden = false
            self.topBarBox.isHidden = true
            self.navigationItem.prompt = nil
            self.updateTitle()
            self.statusLabel.text = "Open a DWG or DXF drawing"
            self.refreshRecent()
            self.refreshBars()
        }
        if core.modified {
            let a = UIAlertController(title: "Close drawing?", message: "Your changes are not saved.", preferredStyle: .alert)
            a.addAction(UIAlertAction(title: "Close without saving", style: .destructive) { _ in close() })
            a.addAction(UIAlertAction(title: "Save first", style: .default) { [weak self] _ in self?.saveDXF() })
            a.addAction(UIAlertAction(title: "Cancel", style: .cancel))
            present(a, animated: true)
        } else { close() }
    }

    private func newLayer() {
        askText(title: "New layer name", button: "Next") { [weak self] name in
            let n = name.trimmingCharacters(in: .whitespaces)
            guard !n.isEmpty else { return }
            self?.pickColor(title: "Colour of layer \"\(n)\"") { (aci: Int32) in
                let colour: Int32 = aci == 256 ? 7 : aci
                self?.core.addLayer(name: n, aci: colour)
            }
        }
    }

    private func pickColor(title: String, _ done: @escaping (Int32) -> Void) {
        guard needDoc() else { return }
        choose(title: title, options: colorChoices.map { $0.0 }) { [weak self] i in
            guard let self = self else { return }
            done(self.colorChoices[i].1)
            self.canvas.setNeedsDisplay()
        }
    }

    /// Measurement results so far, with copy.
    private func showRecords() {
        let list = core.recordList()
        if list.isEmpty { statusLabel.text = "No measurements yet"; return }
        let text = list.enumerated().map { "\($0.offset + 1). \($0.element)" }.joined(separator: "\n")
        let a = UIAlertController(title: "Measurements (\(list.count))", message: text, preferredStyle: .alert)
        a.addAction(UIAlertAction(title: "Copy", style: .default) { [weak self] _ in
            UIPasteboard.general.string = text
            self?.statusLabel.text = "Measurements copied"
        })
        a.addAction(UIAlertAction(title: "Clear", style: .destructive) { [weak self] _ in
            self?.core.clearRecords(); self?.core.clearMarks()
        })
        a.addAction(UIAlertAction(title: "Close", style: .cancel))
        present(a, animated: true)
    }

    private let unitKeys = ["", "mm", "cm", "m", "in", "ft"]

    /// Measurement units and decimals; for drawings saved without a unit, the unit to assume.
    private func showUnits() {
        guard needDoc() else { return }
        let saved = core.doc?.unitName ?? ""
        let shown = core.showUnit.isEmpty ? "drawing's own (\(core.drawingUnit().isEmpty ? "none" : core.drawingUnit()))" : core.showUnit
        let msg = "Drawing unit: \(saved.isEmpty ? "not saved in the file" : saved)\nShowing: \(shown) • \(core.decimals) decimals"
        let a = UIAlertController(title: "Measurement units", message: msg, preferredStyle: .actionSheet)
        a.addAction(UIAlertAction(title: "Show measurements in…", style: .default) { [weak self] _ in
            guard let self = self else { return }
            self.choose(title: "Show measurements in", options: self.unitKeys.map { $0.isEmpty ? "Drawing's own" : $0 }) { i in
                self.core.showUnit = self.unitKeys[i]
                UserDefaults.standard.set(self.core.showUnit, forKey: "showUnit")
                self.showUnits()
            }
        })
        if saved.isEmpty {
            a.addAction(UIAlertAction(title: "Treat this drawing as…", style: .default) { [weak self] _ in
                guard let self = self else { return }
                self.choose(title: "This drawing has no unit saved. Treat it as", options: self.unitKeys.map { $0.isEmpty ? "No unit" : $0 }) { i in
                    self.core.assumeUnit = self.unitKeys[i]
                    self.showUnits()
                }
            })
        }
        a.addAction(UIAlertAction(title: "Decimal places…", style: .default) { [weak self] _ in
            guard let self = self else { return }
            self.choose(title: "Decimal places", options: (0...6).map { String($0) }) { i in
                self.core.decimals = Int32(i)
                UserDefaults.standard.set(i, forKey: "decimals")
                self.showUnits()
            }
        })
        a.addAction(UIAlertAction(title: "Done", style: .cancel))
        anchor(a)
        present(a, animated: true)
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

    private func askText(title: String, button: String, numeric: Bool = false, _ done: @escaping (String) -> Void) {
        let a = UIAlertController(title: title, message: nil, preferredStyle: .alert)
        a.addTextField { f in
            f.placeholder = numeric ? "Number" : "Type here"
            if numeric { f.keyboardType = .numbersAndPunctuation }
        }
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
