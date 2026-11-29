// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "GroundZeroCore",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [.library(name: "GroundZeroCore", targets: ["GroundZeroCore"])],
    targets: [
        .target(name: "GroundZeroCore"),
        .testTarget(name: "GroundZeroCoreTests", dependencies: ["GroundZeroCore"]),
    ]
)
