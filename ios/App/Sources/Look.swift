import SwiftUI

/// The Android app's colors.
enum Look {
    static let surface = pair(0xFFFFFF, 0x111114), field = pair(0xEAEAEE, 0x29292F), ink = pair(0x17171B, 0xF1F1F4)
    static let muted = pair(0x62626B, 0xA0A0AA), line = pair(0xDEDEE4, 0x303037), accent = pair(0xB1102B, 0xFF6275), onAccent = pair(0xFFFFFF, 0x2A0008)

    private static func pair(_ light: Int, _ dark: Int) -> Color {
        func one(_ v: Int) -> UIColor { UIColor(red: CGFloat(v >> 16) / 255, green: CGFloat(v >> 8 & 255) / 255, blue: CGFloat(v & 255) / 255, alpha: 1) }
        return Color(uiColor: UIColor { $0.userInterfaceStyle == .dark ? one(dark) : one(light) })
    }
}

struct Drop: Shape {
    func path(in r: CGRect) -> Path {
        var p = Path()
        let k = r.width / 24
        func at(_ x: CGFloat, _ y: CGFloat) -> CGPoint { CGPoint(x: r.minX + x * k, y: r.minY + y * k) }
        p.move(to: at(12, 2.5))
        p.addCurve(to: at(5, 15), control1: at(12, 2.5), control2: at(5, 10.5))
        p.addArc(center: at(12, 15), radius: 7 * k, startAngle: .degrees(180), endAngle: .degrees(0), clockwise: true)
        p.addCurve(to: at(12, 2.5), control1: at(19, 10.5), control2: at(12, 2.5))
        p.closeSubpath()
        return p
    }
}

/// A wide button: filled for the thing to do, plain for the others.
struct Wide: ButtonStyle {
    var filled = false

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.subheadline.weight(.medium))
            .multilineTextAlignment(.center)
            .foregroundStyle(filled ? Look.onAccent : Look.ink)
            .padding(.horizontal, 16)
            .frame(maxWidth: .infinity, minHeight: 48)
            .background(filled ? Look.accent : Look.field, in: Capsule())
            .opacity(configuration.isPressed ? 0.6 : 1)
    }
}

struct Pressed: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.contentShape(Rectangle()).background(Look.ink.opacity(configuration.isPressed ? 0.08 : 0))
    }
}

/// A symbol with a finger's worth of room.
struct IconButton: View {
    let symbol: String, says: String
    var on = true
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(size: 19)).foregroundStyle(Look.ink).frame(width: 48, height: 48).contentShape(Rectangle())
        }
        .buttonStyle(Pressed())
        .disabled(!on)
        .opacity(on ? 1 : 0.35)
        .accessibilityLabel(says)
    }
}

/// One line of a list: a picture, what it is, and more about it.
struct Row<Picture: View>: View {
    let title: String
    var more = ""
    @ViewBuilder let picture: Picture

    var body: some View {
        HStack(spacing: 16) {
            picture.frame(width: 24, height: 24).foregroundStyle(Look.muted)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.body).foregroundStyle(Look.ink).lineLimit(2)
                if !more.isEmpty { Text(more).font(.footnote).foregroundStyle(Look.muted).lineLimit(2) }
            }
            Spacer(minLength: 0)
        }
        .multilineTextAlignment(.leading)
        .padding(.horizontal, 20)
        .padding(.vertical, 8)
        .frame(minHeight: 52)
        .accessibilityElement(children: .combine)
    }
}

extension Row where Picture == Image {
    init(_ title: String, _ more: String = "", symbol: String) {
        self.init(title: title, more: more) { Image(systemName: symbol) }
    }
}

struct RowButton: View {
    let title: String, more: String, symbol: String
    let action: () -> Void

    init(_ title: String, _ more: String = "", symbol: String, action: @escaping () -> Void) {
        self.title = title; self.more = more; self.symbol = symbol; self.action = action
    }

    var body: some View { Button(action: action) { Row(title, more, symbol: symbol) }.buttonStyle(Pressed()) }
}

/// What slides up from below: a title, a way out, and a list no taller than it has to be.
struct Panel<Tools: View, Content: View>: View {
    let title: String
    var scrolls = true
    @ViewBuilder var tools: Tools
    @ViewBuilder var content: Content
    @EnvironmentObject private var browser: Browser
    @State private var tall: CGFloat = 320

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                Text(title).font(.title3.weight(.medium)).foregroundStyle(Look.ink).lineLimit(1).accessibilityAddTraits(.isHeader)
                Spacer(minLength: 8)
                tools
                IconButton(symbol: "xmark", says: "Close") { browser.close() }
            }
            .padding(.leading, 20).padding(.trailing, 6).padding(.top, 14)
            if scrolls {
                ScrollView {
                    VStack(alignment: .leading, spacing: 0) { content }
                        .frame(maxWidth: 640, alignment: .leading)
                        .frame(maxWidth: .infinity)
                        .padding(.bottom, 16)
                        .background(GeometryReader { g in Color.clear.onAppear { tall = g.size.height }.onChange(of: g.size.height) { _, h in tall = h } })
                }
                .scrollBounceBehavior(.basedOnSize)
            } else { content }
        }
        .background(Look.surface)
        .presentationDetents(scrolls ? [.height(tall + 70)] : [.large])
        .presentationDragIndicator(.visible)
        .presentationBackground(Look.surface)
    }
}

extension Panel where Tools == EmptyView {
    init(_ title: String, scrolls: Bool = true, @ViewBuilder content: () -> Content) {
        self.init(title: title, scrolls: scrolls, tools: { EmptyView() }, content: content)
    }
}

/// Questions that come from outside SwiftUI: from a page, WebKit or an extension.
@MainActor
enum Ask {
    static var top: UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        var c = (scenes.first { $0.activationState == .foregroundActive } ?? scenes.first)?.windows.first { $0.isKeyWindow }?.rootViewController
        while let next = c?.presentedViewController, !next.isBeingDismissed { c = next }
        return c
    }

    /// The answer is the number of the button, and what was typed. Without a screen to ask on, it's the first button, which always declines.
    static func question(_ title: String, _ text: String, _ buttons: [String], fields: [(hint: String, value: String, secret: Bool)] = []) async -> (Int, [String]) {
        guard let top else { return (0, []) }
        return await withCheckedContinuation { done in
            let a = UIAlertController(title: title, message: text.isEmpty ? nil : text, preferredStyle: .alert)
            for f in fields {
                a.addTextField { t in
                    t.placeholder = f.hint
                    t.text = f.value
                    t.isSecureTextEntry = f.secret
                }
            }
            for (i, b) in buttons.enumerated() {
                a.addAction(UIAlertAction(title: b, style: i == 0 && buttons.count > 1 ? .cancel : .default) { [unowned a] _ in
                    done.resume(returning: (i, a.textFields?.map { $0.text ?? "" } ?? []))
                })
            }
            top.present(a, animated: true)
        }
    }

    static func say(_ title: String, _ text: String) async { _ = await question(title, text, ["OK"]) }

    static func share(_ items: [Any]) {
        guard let top else { return }
        let c = UIActivityViewController(activityItems: items, applicationActivities: nil)
        c.popoverPresentationController?.sourceView = top.view
        c.popoverPresentationController?.sourceRect = CGRect(x: top.view.bounds.midX, y: top.view.bounds.maxY - 60, width: 1, height: 1)
        top.present(c, animated: true)
    }
}
