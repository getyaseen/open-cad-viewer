import Foundation

/// Recently opened drawings. Each opened file is copied into the app's Drawings folder,
/// so it can be reopened later even if it came from WhatsApp or Mail.
struct RecentItem: Codable {
    let name: String
    let file: String
    let time: Date
}

enum RecentStore {
    private static let key = "recent"

    static var folder: URL {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let dir = docs.appendingPathComponent("Drawings", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    static func load() -> [RecentItem] {
        guard let data = UserDefaults.standard.data(forKey: key),
              let list = try? JSONDecoder().decode([RecentItem].self, from: data) else { return [] }
        return list.filter { FileManager.default.fileExists(atPath: url(of: $0).path) }
    }

    static func url(of item: RecentItem) -> URL { folder.appendingPathComponent(item.file) }

    private static func save(_ list: [RecentItem]) {
        if let data = try? JSONEncoder().encode(list) { UserDefaults.standard.set(data, forKey: key) }
    }

    /// Copies a picked/shared file into the Drawings folder and puts it at the top of the list.
    static func add(copying source: URL, name: String) throws -> URL {
        var list = load()
        if let same = list.first(where: { $0.name == name }) {
            let dest = url(of: same)
            if source.standardizedFileURL != dest.standardizedFileURL {
                try? FileManager.default.removeItem(at: dest)
                try FileManager.default.copyItem(at: source, to: dest)
            }
            list.removeAll { $0.file == same.file }
            list.insert(RecentItem(name: name, file: same.file, time: Date()), at: 0)
            save(list)
            return dest
        }
        let file = UUID().uuidString + "-" + name
        let dest = folder.appendingPathComponent(file)
        try FileManager.default.copyItem(at: source, to: dest)
        list.insert(RecentItem(name: name, file: file, time: Date()), at: 0)
        while list.count > 10 {
            let old = list.removeLast()
            try? FileManager.default.removeItem(at: url(of: old))
        }
        save(list)
        return dest
    }

    static func touch(_ item: RecentItem) {
        var list = load()
        list.removeAll { $0.file == item.file }
        list.insert(RecentItem(name: item.name, file: item.file, time: Date()), at: 0)
        save(list)
    }

    static func remove(_ item: RecentItem) {
        try? FileManager.default.removeItem(at: url(of: item))
        save(load().filter { $0.file != item.file })
    }

    static func clear() {
        for item in load() { try? FileManager.default.removeItem(at: url(of: item)) }
        save([])
    }
}
