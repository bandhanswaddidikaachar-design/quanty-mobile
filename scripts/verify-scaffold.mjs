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
check('capacitor hostname', cfg.includes("hostname: 'quanty.quantrinity.in'"));
check(
  'capacitor allowNavigation covers Quanty + QuantID OIDC hosts',
  ["'quanty.quantrinity.in'", "'*.quantrinity.in'", "'id.quantmail.in'", "'*.quantmail.in'"].every((host) =>
    cfg.includes(host),
  ),
);
check('capacitor errorPath points to local error page', cfg.includes("errorPath: 'error.html'"));
check('capacitor cleartext disabled', cfg.includes('cleartext: false') && cfg.includes("backgroundColor: '#070812'"));

// Fallback web shell
const indexHtml = read('www/index.html');
check('www fallback splash', indexHtml.includes('#070812') && indexHtml.includes('icon.svg'));
check('www native bridge hint', indexHtml.includes('QuantyControl'));
const errorHtml = read('www/error.html');
check('www error page exists', existsSync(join(root, 'www/error.html')));
check(
  'www error page dark brand + retry + QuantID sign-in',
  errorHtml.includes('#070812') &&
    errorHtml.includes("Can't reach Quanty") &&
    errorHtml.includes('<svg') &&
    errorHtml.includes('id="retry-btn"') &&
    errorHtml.includes('id="quantid-signin-btn"') &&
    errorHtml.includes('>Retry<') &&
    errorHtml.includes('Sign in with QuantID') &&
    errorHtml.includes("location.href='https://quanty.quantrinity.in/'") &&
    !/(?:src|href)\s*=\s*["']https?:\/\/(?!quanty\.quantrinity\.in)/i.test(errorHtml),
);
check('brand icon 192', pngSize('resources/icon-192.png')?.width === 192);
check('brand icon 512', pngSize('resources/icon-512.png')?.width === 512);
check('svg icon non-empty', statSync(join(root, 'resources/icon.svg')).size > 1000);

// Android manifest
const manifest = read('android/app/src/main/AndroidManifest.xml');
check('manifest INTERNET', manifest.includes('android.permission.INTERNET'));
check('manifest accessibility service', manifest.includes('.QuantyAccessibilityService') && manifest.includes('BIND_ACCESSIBILITY_SERVICE'));
check('manifest accessibility config', manifest.includes('@xml/accessibility_service_config'));
check('manifest deep link', manifest.includes('android:scheme="quanty"') && manifest.includes('android:host="auth"'));
check(
  'manifest deep links singleTask + hosts/paths',
  manifest.includes('android:launchMode="singleTask"') &&
    manifest.includes('android:host="pair"') &&
    manifest.includes('android:host="auth"') &&
    manifest.includes('android:pathPrefix="/callback"'),
);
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
check(
  'MainActivity relays quanty:// deep links into WebView',
  mainKt.includes('override fun onNewIntent(intent: Intent)') &&
    mainKt.includes('super.onNewIntent(intent)') &&
    mainKt.includes('setIntent(intent)') &&
    mainKt.includes('processDeepLink') &&
    mainKt.includes('getBridge()') &&
    mainKt.includes('evaluateJavascript') &&
    mainKt.includes("CustomEvent('quanty:deep-link'") &&
    mainKt.includes('window.__quantyDeepLink') &&
    mainKt.includes('quanty://auth/callback') &&
    mainKt.includes('webView.loadUrl(APP_URL)'),
);
check(
  'MainActivity handles launch intent deep link',
  mainKt.includes('intent?.data') &&
    mainKt.includes('QUANTY_SCHEME') &&
    mainKt.includes('processDeepLink(url, coldStart = true)'),
);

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
check(
  'plugin getDeviceInfo @PluginMethod bridge contract',
  /@PluginMethod\s+fun getDeviceInfo\(call: PluginCall\)/.test(plugin),
);

const service = read('android/app/src/main/java/in/quantrinity/quanty/QuantyAccessibilityService.kt');
check('service readScreen', service.includes('fun readScreen'));
check('service gestures', service.includes('dispatchGesture') && service.includes('GestureDescription'));
check('service global actions', service.includes('GLOBAL_ACTION_BACK') && service.includes('GLOBAL_ACTION_HOME') && service.includes('GLOBAL_ACTION_RECENTS'));
check('service type text', service.includes('ACTION_SET_TEXT'));
check('service password flag', service.includes('hasPasswordField'));

// Wave 48 hardened security requirements
const secureStore = read('android/app/src/main/java/in/quantrinity/quanty/QuantySecureStore.kt');
check(
  'keystore AES-256-GCM encryption',
  secureStore.includes('AndroidKeyStore') &&
    secureStore.includes('AES/GCM/NoPadding') &&
    secureStore.includes('KeyGenParameterSpec') &&
    secureStore.includes('GCMParameterSpec') &&
    secureStore.includes('deviceTokenEnc') &&
    secureStore.includes('hmacSecretEnc') &&
    secureStore.includes('KEY_TOKEN_LEGACY'),
);
check(
  'plugin uses keystore store + migrates legacy plaintext',
  plugin.includes('QuantySecureStore.writeDeviceToken') &&
    plugin.includes('QuantySecureStore.readHmacSecret') &&
    plugin.includes('QuantySecureStore.clearSecrets') &&
    !/putString\(\s*KEY_TOKEN\s*,/.test(plugin),
);
const verifier = read('android/app/src/main/java/in/quantrinity/quanty/QuantyTicketVerifier.kt');
check(
  'real HMAC approval verification',
  verifier.includes('HmacSHA256') &&
    verifier.includes('MessageDigest.isEqual') &&
    verifier.includes('TICKET_REPLAYED') &&
    verifier.includes('TICKET_EXPIRED') &&
    verifier.includes('TICKET_INVALID') &&
    verifier.includes('APPROVAL_REQUIRED'),
);
check(
  'HMAC canonical payload string',
  verifier.includes('$ticketId|$tAction|$tTarget|$expiresAt|$nonce') && verifier.includes('qt1'),
);
check(
  'approvalTicket + approvalId compatibility wired in guard',
  plugin.includes('approvalTicket') &&
    plugin.includes('approvalId') &&
    plugin.includes('QuantyTicketVerifier.verify') &&
    plugin.includes('ticketTarget'),
);
check(
  'OTP/PIN/password/CAPTCHA/CVV handoff + scrub',
  service.includes('HANDOFF_WAITING_USER') &&
    service.includes('resumeAfterHandoff') &&
    service.includes('isPassword') &&
    service.includes('SENSITIVE_PATTERN') &&
    /captcha/i.test(service) &&
    /cvv/i.test(service) &&
    service.includes('Done — Resume Agent') &&
    service.includes('enterHandoff'),
);
check(
  'service fail-closed allowlist gate',
  service.includes('checkActionAllowed') &&
    service.includes('allowedPackages.isEmpty()') &&
    service.includes('NO_ALLOWLIST') &&
    (service.match(/checkActionAllowed\(/g) || []).length >= 8,
);
check(
  'plugin resumeAfterHandoff + handoff rejection',
  plugin.includes('fun resumeAfterHandoff(call: PluginCall)') &&
    plugin.includes('HANDOFF_WAITING_USER') &&
    plugin.includes('getHandoffState'),
);
check(
  'real takeScreenshot (API 30+ HardwareBuffer) + refusal',
  service.includes('super.takeScreenshot') &&
    service.includes('AccessibilityService.TakeScreenshotCallback') &&
    service.includes('wrapHardwareBuffer') &&
    service.includes('hardwareBuffer') &&
    service.includes('SCREENSHOT_UNSUPPORTED') &&
    service.includes('containsSensitiveNode') &&
    service.includes('takeScreenshotSafe') &&
    plugin.includes('service.takeScreenshotSafe') &&
    !plugin.includes('Screenshot capture is a stub'),
);
const ink = read('android/app/src/main/java/in/quantrinity/quanty/QuantyInkOverlay.kt');
check(
  'guide ink click-through overlay',
  ink.includes('TYPE_ACCESSIBILITY_OVERLAY') &&
    ink.includes('FLAG_NOT_TOUCHABLE') &&
    ink.includes('FLAG_NOT_FOCUSABLE') &&
    ink.includes('FLAG_LAYOUT_IN_SCREEN') &&
    ink.includes('Quanty Listening') &&
    ink.includes('Tap to Ripcord') &&
    ink.includes('drawArrow') &&
    ink.includes('drawRing') &&
    ink.includes('drawCallout'),
);
check(
  'plugin guide ink methods',
  plugin.includes('fun drawGuideInk(call: PluginCall)') &&
    plugin.includes('fun clearGuideInk(call: PluginCall)') &&
    service.includes('fun drawGuideInk') &&
    service.includes('fun clearGuideInk') &&
    service.includes('clearGuideInk()'),
);
const notif = read('android/app/src/main/java/in/quantrinity/quanty/QuantyNotificationListenerService.kt');
check(
  'opt-in notification listener service',
  notif.includes('class QuantyNotificationListenerService') &&
    notif.includes('NotificationListenerService') &&
    manifest.includes('.QuantyNotificationListenerService') &&
    manifest.includes('BIND_NOTIFICATION_LISTENER_SERVICE') &&
    plugin.includes('QuantyNotificationListenerService.read') &&
    plugin.includes('openNotificationAccessSettings'),
);
check(
  'biometric prompt hook',
  plugin.includes('BiometricPrompt') &&
    plugin.includes('promptBiometric') &&
    plugin.includes('fun biometricApproval(call: PluginCall)') &&
    plugin.includes('withBiometricOrRun'),
);
const relay = read('android/app/src/main/java/in/quantrinity/quanty/QuantyRelayWorker.kt');
check(
  'background relay worker',
  relay.includes('object QuantyRelayWorker') &&
    relay.includes('/pending') &&
    relay.includes('/results/') &&
    relay.includes('X-Quanty-Device-Token') &&
    relay.includes('class QuantyRelayJobService') &&
    relay.includes('object QuantyRelayScheduler') &&
    plugin.includes('QuantyRelayScheduler.schedule') &&
    plugin.includes('QuantyRelayScheduler.cancel'),
);
const deep = read('src/deep-link.ts');
check(
  'quanty://pair manifest deep link',
  manifest.includes('android:scheme="quanty"') && manifest.includes('android:host="pair"'),
);
check(
  'QuantID PKCE S256 + custom tabs + token exchange',
  deep.includes('code_challenge_method') &&
    deep.includes("'S256'") &&
    deep.includes('generateCodeVerifier') &&
    deep.includes('computeCodeChallenge') &&
    deep.includes('exchangeQuantIdCode') &&
    deep.includes('Browser.open') &&
    deep.includes('parsePairingLink') &&
    deep.includes('completePairingFromLink'),
);
check(
  'deep-link Capacitor App appUrlOpen listeners',
  (deep.match(/App\.addListener\('appUrlOpen'/g) || []).length >= 2 &&
    deep.includes('onQuantIdCallback') &&
    deep.includes('onPairingLink') &&
    deep.includes('parseQuantIdCallbackResult'),
);
check(
  'deep-link native WebView relay helpers',
  deep.includes('QUANTY_DEEP_LINK_EVENT') &&
    deep.includes("'quanty:deep-link'") &&
    deep.includes('parseNativeDeepLink') &&
    deep.includes('onNativeDeepLink'),
);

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
check('workflow node 24', wf.includes('node-version: "24"'));
check('workflow jdk 21', wf.includes('java-version: "21"'));
check('workflow android sdk 37 packages', wf.includes('platform-tools') && wf.includes('platforms;android-37.0') && wf.includes('build-tools;37.0.0'));
check('workflow npm ci + cap sync + typecheck + verify', wf.includes('npm ci') && wf.includes('npx cap sync android') && wf.includes('npm run typecheck') && wf.includes('npm run verify'));
check('workflow gradle no-daemon stacktrace', wf.includes('./gradlew assembleDebug --no-daemon --stacktrace'));
check('workflow triggers + artifact', wf.includes('workflow_dispatch:') && wf.includes('branches: [main]') && wf.includes('quanty-android-debug') && wf.includes('quanty-debug.apk'));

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
const legacyRefRe = new RegExp('nano' + 'muse', 'i');
const legacyHits = [];
for (const f of files) {
  const rel = relative(root, f);
  if (!/\.(kt|java|ts|tsx|js|mjs|cjs|json|md|xml|gradle|properties|yml|yaml|html|pro|txt|sh|ps1)$/i.test(f) && !rel.endsWith('.gitignore')) continue;
  try {
    if (legacyRefRe.test(readFileSync(f, 'utf8'))) legacyHits.push(rel);
  } catch {
    // ignore unreadable/binary files
  }
}
check('zero legacy editor comment hits', legacyHits.length === 0, legacyHits.join(', '));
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
