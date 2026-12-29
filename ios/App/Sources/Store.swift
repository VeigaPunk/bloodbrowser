import SwiftUI
import BrowserCore

/// Files of the app's own.
enum Disk {
    static let home: URL = {
        let u = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Blood", isDirectory: true)
        try? FileManager.default.createDirectory(at: u, withIntermediateDirectories: true)
        return u
    }()
    /// What the Files app shows under the app's name.
    static let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]

    static func read<T: Decodable>(_ type: T.Type, _ url: URL) -> T? {
        (try? Data(contentsOf: url)).flatMap { try? JSONDecoder().decode(type, from: $0) }
    }

    static func write<T: Encodable>(_ value: T, _ url: URL) {
        try? JSONEncoder().encode(value).write(to: url, options: .atomic)
    }

    /// A name in Documents that nothing has yet.
    static func free(_ name: String) -> URL {
        var clean = name.replacingOccurrences(of: #"[\p{Cc}/\\:*?"<>|]+"#, with: " ", options: .regularExpression).trimmingCharacters(in: .whitespaces)
        if clean.isEmpty || clean.hasPrefix(".") { clean = "file" + clean }
        let whole = clean as NSString
        let end = whole.pathExtension, base = String(whole.deletingPathExtension.prefix(80))
        var n = 1
        while true {
            let u = documents.appendingPathComponent(base + (n == 1 ? "" : " \(n)") + (end.isEmpty ? "" : "." + end))
            if !FileManager.default.fileExists(atPath: u.path) { return u }
            n += 1
        }
    }
}

struct Visit: Codable, Identifiable, Equatable {
    var url: URL
    var title: String
    var count: Int
    var last: Date
    var id: URL { url }
    var name: String { title.isEmpty ? Address.host(url) : title }
}

/// Pages seen, on this phone only.
@MainActor
final class History {
    private var all: [Visit]
    private let file = Disk.home.appendingPathComponent("history.json")
    private var saving = false

    init() { all = Disk.read([Visit].self, file) ?? [] }

    func add(_ url: URL, _ title: String) {
        guard url.scheme == "http" || url.scheme == "https" else { return }
        if let i = all.firstIndex(where: { $0.url == url }) {
            var v = all.remove(at: i)
            if Date().timeIntervalSince(v.last) > 5 { v.count += 1 }
            v.last = Date()
            if !title.isEmpty { v.title = title }
            all.insert(v, at: 0)
        } else { all.insert(Visit(url: url, title: title, count: 1, last: Date()), at: 0) }
        if all.count > 2000 { all.removeLast(all.count - 2000) }
        if saving { return }
        saving = true
        Task {
            try? await Task.sleep(for: .seconds(1))
            saving = false
            Disk.write(all, file)
        }
    }

    func find(_ words: String, _ most: Int) -> [Visit] {
        let w = words.lowercased().split(separator: " ")
        let hits = w.isEmpty ? all : all.filter { v in
            let text = (v.url.absoluteString + " " + v.title).lowercased()
            return w.allSatisfy { text.contains($0) }
        }
        return Array(hits.sorted { ($0.count, $0.last) > ($1.count, $1.last) }.prefix(most))
    }

    func clear() {
        all = []
        Disk.write(all, file)
    }
}

/// The person's choices.
@MainActor
final class Settings: ObservableObject {
    @AppStorage("search") var search = "DuckDuckGo"
    @AppStorage("theme") var theme = "dark"

    var engine: Address.Engine { Address.engines.first { $0.name == search } ?? Address.engines[1] }

    func apply() {
        let style: UIUserInterfaceStyle = theme == "light" ? .light : theme == "system" ? .unspecified : .dark
        for case let scene as UIWindowScene in UIApplication.shared.connectedScenes { for w in scene.windows { w.overrideUserInterfaceStyle = style } }
    }
}
