#!/usr/bin/env node
// Static scaffold verifier for quanty-mobile. No Android build required.
import { readFileSync, existsSync, statSync, readdirSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const failures = [];
const checks = [];

function check(name, condition, detail = '') {
  checks.push({ name, ok: !!condition, detail });
  if (!condition) failures.push(`FAIL ${name}${detail ? `: ${detail}` : ''}`);
}

function read(rel) {
  const full = join(root, rel);
  return existsSync(full) ? readFileSync(full, 'utf8') : '';
}

function pngSize(rel) {
  const full = join(root, rel);
  if (!existsSync(full)) return null;
  const buf = readFileSync(full);
  if (buf.length < 24 || buf.toString('ascii', 1, 4) !== 'PNG') return null;
  return { width: buf.readUInt32BE(16), height: buf.readUInt32BE(20), bytes: buf.length };
}

// Config
const cfg = read('capacitor.config.ts');
check('capacitor appId', cfg.includes("appId: 'in.quantrinity.quanty'"));
check('capacitor appName', cfg.includes("appName: 'Quanty'"));
check('capacitor remote url', cfg.includes("url: 'https://quanty.quantrinity.in'"));
check('capacitor allowNavigation', cfg.includes('allowNavigation'));

// Fallback web shell
const indexHtml = read('www/index.html');
check('www fallback splash', indexHtml.includes('#070812') && indexHtml.includes('icon.svg'));
check('www native bridge hint', indexHtml.includes('QuantyControl'));
check('brand icon 192', pngSize('resources/icon-192.png')?.width === 192);
check('brand icon 512', pngSize('resources/icon-512.png')?.width === 512);
check('svg icon non-empty', statSync(join(root, 'resources/icon.svg')).size > 1000);

// Android manifest
const manifest = read('android/app/src/main/AndroidManifest.xml');
check('manifest INTERNET', manifest.includes('android.permission.INTERNET'));
check('manifest accessibility service', manifest.includes('.QuantyAccessibilityService') && manifest.includes('BIND_ACCESSIBILITY_SERVICE'));
check('manifest accessibility config', manifest.includes('@xml/accessibility_service_config'));
check('manifest deep link', manifest.includes('android:scheme="quanty"') && manifest.includes('android:host="auth"'));
check('manifest launcher queries', manifest.includes('android.intent.category.LAUNCHER'));
check('manifest no cleartext', manifest.includes('android:usesCleartextTraffic="false"'));
check('manifest backup disabled', manifest.includes('android:allowBackup="false"'));

// Accessibility config
const a11y = read('android/app/src/main/res/xml/accessibility_service_config.xml');
check('a11y gestures', a11y.includes('android:canPerformGestures="true"'));
check('a11y window content', a11y.includes('android:canRetrieveWindowContent="true"'));
check('a11y view ids', a11y.includes('flagReportViewIds'));

// Kotlin sources
const mainKt = read('android/app/src/main/java/in/quantrinity/quanty/MainActivity.kt');
check('MainActivity registers plugin', mainKt.includes('registerPlugin(QuantyControlPlugin::class.java)'));
check('MainActivity is Kotlin', !existsSync(join(root, 'android/app/src/main/java/in/quantrinity/quanty/MainActivity.java')));

const plugin = read('android/app/src/main/java/in/quantrinity/quanty/QuantyControlPlugin.kt');
const pluginMethods = [
  'getDeviceInfo', 'setPairing', 'clearPairing', 'getPairingState', 'getAuditLog',
  'getAccessibilityStatus', 'openAccessibilitySettings', 'listApps', 'openApp', 'openUrl',
  'share', 'toast', 'readScreen', 'clickNode', 'typeText', 'tap', 'swipe', 'pressBack',
  'pressHome', 'pressRecents', 'takeScreenshot', 'readNotifications',
];
for (const method of pluginMethods) {
  check(`plugin.${method}`, plugin.includes(`fun ${method}(call: PluginCall)`));
}
check('plugin token gate', plugin.includes('NOT_PAIRED') && plugin.includes('PACKAGE_NOT_ALLOWED') && plugin.includes('APPROVAL_REQUIRED'));
check('plugin audit ring', plugin.includes('auditLog') && plugin.includes('AUDIT_MAX = 200'));

const service = read('android/app/src/main/java/in/quantrinity/quanty/QuantyAccessibilityService.kt');
check('service readScreen', service.includes('fun readScreen'));
check('service gestures', service.includes('dispatchGesture') && service.includes('GestureDescription'));
check('service global actions', service.includes('GLOBAL_ACTION_BACK') && service.includes('GLOBAL_ACTION_HOME') && service.includes('GLOBAL_ACTION_RECENTS'));
check('service type text', service.includes('ACTION_SET_TEXT'));
check('service password flag', service.includes('hasPasswordField'));

// Branded assets
const iconSizes = [
  ['mipmap-mdpi/ic_launcher.png', 48],
  ['mipmap-hdpi/ic_launcher.png', 72],
  ['mipmap-xhdpi/ic_launcher.png', 96],
  ['mipmap-xxhdpi/ic_launcher.png', 144],
  ['mipmap-xxxhdpi/ic_launcher.png', 192],
];
for (const [rel, size] of iconSizes) {
  const s = pngSize(`android/app/src/main/res/${rel}`);
  check(`icon ${rel}`, s?.width === size && s?.height === size, s ? `${s.width}x${s.height}` : 'missing');
}
check('splash port xxxhdpi', (pngSize('android/app/src/main/res/drawable-port-xxxhdpi/splash.png')?.width ?? 0) === 1280);

// TypeScript bridge + CI workflow
const ts = read('src/quanty-control.ts');
check('ts plugin registration', ts.includes("registerPlugin<QuantyControlPlugin>('QuantyControl')"));
check('ts deep link', read('src/deep-link.ts').includes("'quanty://auth/callback'"));
check('gradle wrapper', existsSync(join(root, 'android/gradlew')) && existsSync(join(root, 'android/gradle/wrapper/gradle-wrapper.jar')));
const wf = read('.github/workflows/android-debug.yml');
check('workflow assembleDebug', wf.includes('./gradlew assembleDebug') && wf.includes('upload-artifact'));

const packageJson = JSON.parse(read('package.json'));
check('deps core/cli/android/app', ['@capacitor/core', '@capacitor/cli', '@capacitor/android', '@capacitor/app'].every((d) => packageJson.dependencies?.[d] || packageJson.devDependencies?.[d]));

// Count files under project (excluding node_modules/build artifacts)
function walk(dir, out = []) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === 'node_modules' || entry.name === 'build' || entry.name === '.gradle') continue;
    const full = join(dir, entry.name);
    if (entry.isDirectory()) walk(full, out);
    else out.push(full);
  }
  return out;
}
const files = walk(root);
const byExt = {};
for (const f of files) {
  const ext = f.includes('.') ? f.slice(f.lastIndexOf('.') + 1) : 'other';
  byExt[ext] = (byExt[ext] || 0) + 1;
}

const okCount = checks.filter((c) => c.ok).length;
console.log(`Quanty mobile scaffold: ${okCount}/${checks.length} checks passed, ${files.length} files`);
console.log(`By extension: ${Object.entries(byExt).sort((a, b) => b[1] - a[1]).map(([k, v]) => `${k}=${v}`).join(' ')}`);
if (failures.length) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log('PASS');
