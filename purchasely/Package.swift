// swift-tools-version:5.9
//
// Swift Package Manager manifest for the iOS plugin.
//
// `plugin.xml` marks the ios platform with package="swift", which makes two hosts read
// this file:
//
//   * Cordova iOS 8 and later (Apache's own mechanism)
//   * Capacitor in SPM mode, which is the Capacitor 8 default
//
// Capacitor is the reason this exists. Its SPM path never reads <podspec>, so before this
// manifest a Capacitor 8 app scaffolded with the default package manager linked the plugin
// with no Purchasely SDK behind it at all, silently.
//
// The Purchasely pod stops at 6.3.0, so plugin.xml asks for Cordova iOS 8 or later and has
// no <podspec>. With one, Cordova iOS 8 runs `pod install` even when the pod is marked
// nospm, and the install of the plugin fails on a machine without CocoaPods.
//
// KEEP THE FIRST DEPENDENCY EXACTLY AS WRITTEN, AND ADD NO PROSE ABOVE IT.
// The Capacitor CLI rewrites this file in place on every sync
// (@capacitor/cli, dist/ios/update.js:83-89). It rewrites the first occurrence of the
// Apache org slug, every occurrence of the upstream repository slug, and then pins the
// version by replacing everything between the rewritten URL and the next ")". Both slugs
// are lowercase and hyphenated, and both first appear in the Cordova dependency below.
// Writing either one in a comment above that line silently retargets the URL to a
// repository that does not exist, and the plugin then builds with no SDK. The rewrite is
// idempotent, and this comment is deliberately written without those two literals.
//
// Note for local development: npm installs a `file:` dependency as a symlink, so a
// `npx cap sync` in a sample app that consumes this plugin by path rewrites THIS file in
// the repository, not a copy. Check `git status` after syncing a local sample.
//
// Both hosts refer to the package and to its product by the npm package id. SwiftPM refuses a
// "/" in a product name since Swift 6.4.4 (Xcode 27.3), so the product has another name, and
// hooks/swift-package-product.js writes it in the file that the host generates. The package
// name must stay equal to the npm package id.

import PackageDescription

let package = Package(
    name: "@purchasely/cordova-plugin-purchasely",
    // 13.0, not higher: Cordova iOS 8 builds its aggregate CordovaPlugins target at 13.0,
    // and a package declaring more fails the build outright ("requires minimum platform
    // version 15.0 ... but this target supports 13.0"). The Purchasely xcframework itself
    // is built for iOS 13.4, so that floor still applies at link time.
    platforms: [.iOS(.v13)],
    products: [
        .library(
            name: "PurchaselyCordovaPlugin",
            targets: ["PurchaselyCordovaPlugin", "PurchaselyCordovaPluginSwift"]
        )
    ],
    dependencies: [
        .package(url: "https://github.com/apache/cordova-ios.git", from: "8.0.0"),
        // exact, not `from:`. A range permits any 6.x, so a fresh resolve picks up
        // whatever is newest while VERSIONS.md documents another version. That makes the
        // linked SDK depend on install time. Bump VERSIONS.md in the same commit.
        .package(url: "https://github.com/Purchasely/Purchasely-iOS.git", exact: "6.4.1")
    ],
    targets: [
        .target(
            name: "PurchaselyCordovaPlugin",
            dependencies: [
                .product(name: "Cordova", package: "cordova-ios"),
                .product(name: "Purchasely", package: "Purchasely-iOS")
            ],
            path: "src/ios/LegacyModule",
            publicHeadersPath: "include"
        ),
        .target(
            name: "PurchaselyCordovaPluginSwift",
            dependencies: [
                .product(name: "Cordova", package: "cordova-ios"),
                .product(name: "Purchasely", package: "Purchasely-iOS")
            ],
            path: "src/ios",
            sources: [
                "CDVPurchasely.swift",
                "CDVPurchasely+Events.swift",
                "CDVPurchasely+UserAttributes.swift",
                "CDVPurchasely+Store.swift",
                "CDVPurchasely+Promotions.swift",
                "Hybrid/PLYProduct+Hybrid.swift",
                "Hybrid/PLYPlan+Hybrid.swift",
                "Hybrid/PLYSubscription+Hybrid.swift",
                "Hybrid/PLYPresentationPlan+Hybrid.swift",
                "Hybrid/UIColor+PLYHelper.swift",
                "Hybrid/UIViewController+Hybrid.swift"
            ]
        )
    ]
)

// An older Swift accepts the npm package id. Keep that product there, for an app that does not
// run the hook.
#if compiler(<6.4.4)
package.products.append(
    .library(
        name: "@purchasely/cordova-plugin-purchasely",
        targets: ["PurchaselyCordovaPlugin", "PurchaselyCordovaPluginSwift"]
    )
)
#endif
