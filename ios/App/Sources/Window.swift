import BrowserCore
import SwiftUI
import WebKit

/// The browser's window: a page, and under it within a thumb's reach everything to handle it.
struct Window: View {
    @EnvironmentObject private var browser: Browser

    var body: some View { Front(tab: browser.active, addons: browser.addons) }
}

private struct Front: View {
    @ObservedObject var tab: Tab
    @ObservedObject var addons: Addons
    @EnvironmentObject private var browser: Browser

    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                if tab.isNew { StartPage() } else { PageHolder(page: tab.page).id(tab.page.map(ObjectIdentifier.init)) }
                if let f = tab.failure { Failed(failure: f) { tab.reload() } }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            if let url = tab.url, Sources.canInstall(url.absoluteString), !tab.loading {
                Button("Install in Blood Browser") { browser.fetch(url.absoluteString) }.buttonStyle(Wide(filled: true)).padding(.horizontal, 12).padding(.top, 8)
            }
            Progress(on: tab.loading, part: tab.progress)
            bar
        }
        .background(Look.surface.ignoresSafeArea())
        // A page moves its own field above the keyboard; the bar stays where it is.
        .ignoresSafeArea(.keyboard)
        .overlay { if browser.editing { AddressEditor().transition(.opacity) } }
        .overlay(alignment: .bottom) { if let t = browser.toast { ToastView(toast: t) } }
        // One sheet for all, whose content changes: swapping sheets loses what comes while they move.
        .sheet(isPresented: browser.placing, onDismiss: { browser.closed() }) { Sheets().environmentObject(browser).environmentObject(browser.settings).tint(Look.accent) }
    }

    private var bar: some View {
        HStack(spacing: 0) {
            IconButton(symbol: "puzzlepiece.extension", says: "Extensions and scripts") { browser.show(.addons) }
                .overlay(alignment: .topTrailing) {
                    if let b = addons.all.first(where: { !$0.badge.isEmpty })?.badge {
                        Text(b).font(.system(size: 10, weight: .medium)).lineLimit(1).foregroundStyle(Look.onAccent).padding(.horizontal, 4).frame(minWidth: 16, minHeight: 16)
                            .background(Look.accent, in: Capsule()).offset(x: -2, y: 5).allowsHitTesting(false)
                    }
                }
            HStack(spacing: 8) {
                Button { withAnimation(.easeOut(duration: 0.12)) { browser.editing = true } } label: {
                    HStack(spacing: 8) {
                        Image(systemName: lock).font(.system(size: 13)).foregroundStyle(Look.muted)
                        Text(tab.isNew ? "Search or type an address" : tab.isOwn ? "Extension page" : Address.host(tab.url)).font(.subheadline).lineLimit(1)
                            .foregroundStyle(tab.isNew ? Look.muted : Look.ink)
                        Spacer(minLength: 0)
                    }
                    .padding(.leading, 14).frame(height: 44).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityElement(children: .ignore)
                .accessibilityAddTraits(.isButton)
                .accessibilityLabel("Address")
                .accessibilityValue(tab.url?.absoluteString ?? "")
                if !tab.isNew {
                    IconButton(symbol: tab.loading ? "xmark" : "arrow.clockwise", says: tab.loading ? "Stop" : "Reload") { if tab.loading { tab.page?.stopLoading() } else { tab.reload() } }.frame(width: 44, height: 44)
                }
            }
            .background(Look.field, in: Capsule())
            Button { browser.show(.tabs) } label: {
                Text(browser.tabs.count > 99 ? "∞" : "\(browser.tabs.count)").font(.system(size: 12, weight: .bold)).foregroundStyle(Look.ink).frame(width: 22, height: 22)
                    .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(Look.ink, lineWidth: 2)).frame(width: 48, height: 48).contentShape(Rectangle())
            }
            .buttonStyle(Pressed())
            .accessibilityLabel(browser.tabs.count == 1 ? "1 tab" : "\(browser.tabs.count) tabs")
            IconButton(symbol: "ellipsis", says: "Menu") { browser.show(.menu) }
        }
        .padding(4)
        .background(Look.surface)
    }

    private var lock: String {
        tab.isNew ? "magnifyingglass" : tab.isOwn ? "puzzlepiece.extension" : tab.url?.scheme == "https" ? "lock.fill" : "lock.open"
    }
}

/// Puts a tab's own web view on screen, wherever it was before.
struct PageHolder: UIViewRepresentable {
    let page: WKWebView?

    func makeUIView(context: Context) -> UIView {
        let v = UIView()
        v.backgroundColor = UIColor(Look.surface)
        v.clipsToBounds = true
        return v
    }

    func updateUIView(_ v: UIView, context: Context) {
        guard let page, page.superview !== v else { return }
        page.removeFromSuperview()
        page.frame = v.bounds
        page.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        v.addSubview(page)
    }
}

private struct Progress: View {
    let on: Bool, part: Double

    var body: some View {
        GeometryReader { g in Look.accent.frame(width: g.size.width * max(0.05, part)).opacity(on ? 1 : 0).animation(.easeOut(duration: 0.2), value: part) }
            .frame(height: 2).accessibilityHidden(true)
    }
}

private struct Failed: View {
    let failure: Tab.Failure
    let again: () -> Void

    var body: some View {
        VStack(spacing: 8) {
            Text(failure.title).font(.title3.weight(.medium)).foregroundStyle(Look.ink)
            Text(failure.words).font(.subheadline).foregroundStyle(Look.muted)
            Button("Try again", action: again).buttonStyle(Wide(filled: true)).frame(maxWidth: 200).padding(.top, 16)
        }
        .multilineTextAlignment(.center).padding(32).frame(maxWidth: .infinity, maxHeight: .infinity).background(Look.surface)
    }
}

private struct ToastView: View {
    let toast: Browser.Toast
    @EnvironmentObject private var browser: Browser

    var body: some View {
        HStack(spacing: 12) {
            Text(toast.words).font(.subheadline).foregroundStyle(Look.surface).lineLimit(3)
            Spacer(minLength: 0)
            if !toast.button.isEmpty {
                Button(toast.button) { browser.hush(); toast.then() }.font(.subheadline.weight(.semibold)).foregroundStyle(Look.surface).frame(minWidth: 44, minHeight: 44)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 6).frame(maxWidth: 520, minHeight: 48)
        .background(Look.ink, in: RoundedRectangle(cornerRadius: 14)).padding(.horizontal, 12).padding(.bottom, 64)
        .transition(.move(edge: .bottom).combined(with: .opacity))
    }
}

/// A new tab: a place to type, and how to add what makes the browser one's own.
private struct StartPage: View {
    @EnvironmentObject private var browser: Browser
    @State private var file = false

    var body: some View {
        GeometryReader { g in
            ScrollView {
                VStack(spacing: 0) {
                    Spacer(minLength: 24)
                    Drop().fill(Look.accent).frame(width: 56, height: 56)
                    Text("Blood Browser").font(.title2.weight(.medium)).foregroundStyle(Look.ink).padding(.top, 10)
                    Text("A light browser that takes your extensions and scripts").font(.subheadline).foregroundStyle(Look.muted).multilineTextAlignment(.center).padding(.top, 4).padding(.bottom, 24)
                    ForEach(browser.history.find("", 5)) { v in
                        Button { browser.active.go(v.url) } label: { Row(v.name, Address.host(v.url), symbol: "doc") }.buttonStyle(Pressed())
                    }
                    HStack(spacing: 10) {
                        Button("Add an extension") { browser.show(.add) }.buttonStyle(Wide())
                        Button("Add a script") { file = true }.buttonStyle(Wide())
                    }
                    .padding(.horizontal, 20).padding(.top, 16).padding(.bottom, 12)
                }
                .frame(maxWidth: 560, minHeight: g.size.height).frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
        .background(Look.surface)
        .modifier(PicksFile(shown: $file))
    }
}

struct PicksFile: ViewModifier {
    @Binding var shown: Bool
    @EnvironmentObject private var browser: Browser

    func body(content: Content) -> some View {
        content.fileImporter(isPresented: $shown, allowedContentTypes: [.data]) { r in if case .success(let u) = r { browser.take(u) } }
    }
}

/// Where addresses are typed. What was visited shows as one types; nothing typed is sent anywhere before it is entered.
private struct AddressEditor: View {
    @EnvironmentObject private var browser: Browser
    @State private var text = ""
    @FocusState private var typing: Bool

    var body: some View {
        VStack(spacing: 0) {
            GeometryReader { g in
                ScrollView {
                    VStack(spacing: 0) {
                        Spacer(minLength: 0)
                        ForEach(browser.history.find(text, 8).reversed()) { v in
                            Button { browser.visit(v.url.absoluteString) } label: { Row(v.name, v.url.absoluteString, symbol: "clock") }.buttonStyle(Pressed())
                        }
                    }
                    .frame(minHeight: g.size.height)
                }
                .defaultScrollAnchor(.bottom)
                .scrollBounceBehavior(.basedOnSize)
            }
            HStack(spacing: 0) {
                TextField("Search or type an address", text: $text)
                    .focused($typing).keyboardType(.webSearch).textInputAutocapitalization(.never).autocorrectionDisabled().submitLabel(.go)
                    .foregroundStyle(Look.ink).frame(height: 48).padding(.leading, 18)
                    .onSubmit { if text.isEmpty { done() } else { browser.visit(text) } }
                    .accessibilityIdentifier("address")
                IconButton(symbol: "xmark", says: text.isEmpty ? "Cancel" : "Clear") { if text.isEmpty { done() } else { text = "" } }
            }
            .background(Look.field, in: Capsule()).overlay(Capsule().strokeBorder(Look.accent, lineWidth: 1)).padding(8)
        }
        .background(Look.surface.ignoresSafeArea())
        .onAppear {
            text = browser.active.url?.absoluteString ?? ""
            typing = true
            // Typing replaces the address, as it does everywhere.
            Task { try? await Task.sleep(for: .milliseconds(80)); UIApplication.shared.sendAction(#selector(UIResponder.selectAll(_:)), to: nil, from: nil, for: nil) }
        }
    }

    private func done() { withAnimation(.easeOut(duration: 0.12)) { browser.editing = false } }
}
