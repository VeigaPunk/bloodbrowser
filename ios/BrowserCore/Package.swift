// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "BrowserCore",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [.library(name: "BrowserCore", targets: ["BrowserCore"])],
    targets: [
        .target(name: "BrowserCore"),
        .testTarget(name: "BrowserCoreTests", dependencies: ["BrowserCore"], resources: [.copy("Fixtures")]),
    ]
)
