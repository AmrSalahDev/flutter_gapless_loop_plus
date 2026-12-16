// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "flutter_gapless_loop_plus",
    platforms: [
        .iOS("14.0"),
        .macOS("11.0"),
    ],
    products: [
        .library(name: "flutter-gapless-loop-plus", targets: ["flutter_gapless_loop_plus"]),
    ],
    targets: [
        .target(
            name: "flutter_gapless_loop_plus",
            path: "Sources/flutter_gapless_loop_plus"
        ),
    ]
)
