// Sets the Swift product name of this plugin in the Package.swift that the host generates.
//
// Cordova iOS and the Capacitor CLI both write `.product(name: "<plugin id>", ...)`. The id of
// this plugin contains a "/", and SwiftPM refuses that in a product name since Swift 6.4.4
// (Xcode 27.3). So Package.swift declares the product under another name, and this script
// writes that name in the generated file.
//
// Who runs it:
//   * Cordova: the <hook> elements of plugin.xml, after the install and before the uninstall.
//   * Capacitor: the `capacitor:update:after` script of package.json, on each sync or update.

const fs = require('fs');
const path = require('path');

const PLUGIN_ID = '@purchasely/cordova-plugin-purchasely';
// Must equal the name of the product in Package.swift.
const PRODUCT = 'PurchaselyCordovaPlugin';

function renameProduct(file, from, to) {
    if (!fs.existsSync(file)) return;
    const reference = (name) => `.product(name: "${name}", package: "${PLUGIN_ID}"`;
    const content = fs.readFileSync(file, 'utf8');
    const updated = content.split(reference(from)).join(reference(to));
    if (updated !== content) fs.writeFileSync(file, updated);
}

module.exports = function (context) {
    const file = path.join(context.opts.projectRoot,
        'platforms', 'ios', 'packages', 'cordova-ios-plugins', 'Package.swift');
    if (context.hook === 'before_plugin_uninstall') {
        // Cordova iOS removes the exact lines that it wrote, so put the original name back.
        renameProduct(file, PRODUCT, PLUGIN_ID);
    } else {
        renameProduct(file, PLUGIN_ID, PRODUCT);
    }
};

if (require.main === module && process.env.CAPACITOR_PLATFORM_NAME === 'ios') {
    const config = JSON.parse(process.env.CAPACITOR_CONFIG || '{}');
    const iosPath = (config.ios && config.ios.path) || 'ios';
    renameProduct(
        path.resolve(process.env.CAPACITOR_ROOT_DIR, iosPath, 'App', 'CapApp-SPM', 'Package.swift'),
        PLUGIN_ID, PRODUCT);
}
