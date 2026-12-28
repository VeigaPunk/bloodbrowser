import SwiftUI

@main
struct BloodApp: App {
    @StateObject private var browser = Browser()
    @Environment(\.scenePhase) private var phase

    init() {
        #if DEBUG
        // Tests start with nothing installed and nothing visited.
        if ProcessInfo.processInfo.arguments.contains("-fresh") {
            for f in [Disk.home, Disk.documents] { try? FileManager.default.contentsOfDirectory(at: f, includingPropertiesForKeys: nil).forEach { try FileManager.default.removeItem(at: $0) } }
        }
        #endif
    }

    var body: some Scene {
        WindowGroup {
            Window().environmentObject(browser).environmentObject(browser.settings).tint(Look.accent)
                .onAppear { browser.settings.apply() }
                .onOpenURL { u in
                    if u.isFileURL { browser.take(u); return }
                    // bloodbrowser:https://example.com or bloodbrowser://open?url=…
                    let asked = URLComponents(url: u, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "url" }?.value ?? String(u.absoluteString.dropFirst("bloodbrowser:".count))
                    if let to = URL(string: asked), to.scheme?.hasPrefix("http") == true { browser.open(to) }
                }
                .onReceive(NotificationCenter.default.publisher(for: UIApplication.didReceiveMemoryWarningNotification)) { _ in browser.shed() }
        }
        .onChange(of: phase) { _, p in if p == .background { browser.keep() } }
    }
}
