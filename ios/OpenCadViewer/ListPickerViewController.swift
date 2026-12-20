import UIKit

/// A simple list screen used for layers (with checkmarks), layouts, recent drawings and search results.
final class ListPickerViewController: UITableViewController {
    struct Row {
        let title: String
        let subtitle: String?
        var checked: Bool?
    }

    private var rows: [Row]
    private let onPick: (Int, ListPickerViewController) -> Void
    var onDone: (() -> Void)?
    var extraButtonTitle: String?
    var onExtraButton: ((ListPickerViewController) -> Void)?

    init(title: String, rows: [Row], onPick: @escaping (Int, ListPickerViewController) -> Void) {
        self.rows = rows
        self.onPick = onPick
        super.init(style: .insetGrouped)
        self.title = title
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        navigationItem.rightBarButtonItem = UIBarButtonItem(barButtonSystemItem: .done, target: self, action: #selector(done))
        if let t = extraButtonTitle {
            navigationItem.leftBarButtonItem = UIBarButtonItem(title: t, style: .plain, target: self, action: #selector(extra))
        }
    }

    func setChecked(_ i: Int, _ v: Bool) {
        rows[i].checked = v
        tableView.reloadRows(at: [IndexPath(row: i, section: 0)], with: .none)
    }

    func setAllChecked(_ v: Bool) {
        for i in rows.indices where rows[i].checked != nil { rows[i].checked = v }
        tableView.reloadData()
    }

    func isChecked(_ i: Int) -> Bool { rows[i].checked ?? false }

    @objc private func done() {
        dismiss(animated: true) { [onDone] in onDone?() }
    }

    @objc private func extra() { onExtraButton?(self) }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { rows.count }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        let r = rows[indexPath.row]
        cell.textLabel?.text = r.title
        cell.textLabel?.lineBreakMode = .byTruncatingMiddle
        cell.detailTextLabel?.text = r.subtitle
        cell.detailTextLabel?.textColor = .secondaryLabel
        if let c = r.checked { cell.accessoryType = c ? .checkmark : .none }
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        onPick(indexPath.row, self)
    }
}
