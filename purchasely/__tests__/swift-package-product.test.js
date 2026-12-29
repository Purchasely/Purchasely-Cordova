/**
 * Unit tests for hooks/swift-package-product.js
 */

const { execFileSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const hook = require('../hooks/swift-package-product');

const ID = '@purchasely/cordova-plugin-purchasely';
const SCRIPT = path.join(__dirname, '../hooks/swift-package-product.js');

// The lines that Cordova iOS 8 appends for each plugin (lib/SwiftPackage.js).
const cordovaLines = (id) => `
package.dependencies.append(.package(name: "${id}", path: "../${id}"))
package.targets.first?.dependencies.append(.product(name: "${id}", package: "${id}"))
`;

describe('swift-package-product hook', () => {
  let root;

  const write = (file, content) => {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, content);
  };
  const read = (file) => fs.readFileSync(file, 'utf8');

  beforeEach(() => {
    root = fs.mkdtempSync(path.join(os.tmpdir(), 'ply-hook-'));
  });

  afterEach(() => {
    fs.rmSync(root, { recursive: true, force: true });
  });

  it('writes a name that Package.swift declares and that has no path separator', () => {
    const file = path.join(root, 'platforms/ios/packages/cordova-ios-plugins/Package.swift');
    write(file, cordovaLines(ID));
    hook({ hook: 'after_plugin_install', opts: { projectRoot: root } });

    const name = read(file).match(/\.product\(name: "([^"]+)"/)[1];
    expect(name).not.toMatch(/[/\\]/);
    const [manifest] = read(path.join(__dirname, '../Package.swift')).split('#if compiler(<6.4.4)');
    expect(manifest.match(/\.library\(\s*name: "([^"]+)"/)[1]).toBe(name);
  });

  it('changes only this plugin, and restores the file before the uninstall', () => {
    const file = path.join(root, 'platforms/ios/packages/cordova-ios-plugins/Package.swift');
    const other = cordovaLines('cordova-plugin-other');
    const original = other + cordovaLines(ID);
    write(file, original);

    hook({ hook: 'after_plugin_install', opts: { projectRoot: root } });
    expect(read(file)).toContain(other);
    expect(read(file)).toContain(`.package(name: "${ID}", path: "../${ID}")`);
    expect(read(file)).toContain(`.product(name: "PurchaselyCordovaPlugin", package: "${ID}")`);

    hook({ hook: 'before_plugin_uninstall', opts: { projectRoot: root } });
    expect(read(file)).toBe(original);
  });

  it('does nothing when the generated file does not exist', () => {
    expect(() => hook({ hook: 'after_plugin_install', opts: { projectRoot: root } })).not.toThrow();
  });

  it.each([
    ['the default ios folder', {}, 'ios'],
    ['a custom ios.path', { ios: { path: 'native/ios' } }, 'native/ios']
  ])('fixes the file of a Capacitor app with %s', (_, config, iosPath) => {
    const file = path.join(root, iosPath, 'App/CapApp-SPM/Package.swift');
    write(file, `.product(name: "${ID}", package: "${ID}")`);
    execFileSync(process.execPath, [SCRIPT], {
      env: {
        ...process.env,
        CAPACITOR_ROOT_DIR: root,
        CAPACITOR_PLATFORM_NAME: 'ios',
        CAPACITOR_CONFIG: JSON.stringify(config)
      }
    });
    expect(read(file)).toBe(`.product(name: "PurchaselyCordovaPlugin", package: "${ID}")`);
  });
});
