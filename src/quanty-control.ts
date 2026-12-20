import { Capacitor, registerPlugin } from '@capacitor/core';

export interface QuantyBounds {
  x: number;
  y: number;
  width: number;
  height: number;
  centerX: number;
  centerY: number;
}

export interface QuantyNode {
  id: string;
  text: string;
  desc: string;
  className: string;
  viewId: string;
  bounds: QuantyBounds;
  clickable: boolean;
  editable: boolean;
  scrollable: boolean;
  password: boolean;
  sensitive?: boolean;
  enabled: boolean;
  visible: boolean;
}

export interface QuantyHandoffInfo {
  required: boolean;
  waiting?: boolean;
  state: string;
  label: string;
}

export interface QuantyScreen {
  package: string;
  capturedAt: number;
  nodeCount: number;
  truncated: boolean;
  hasPasswordField: boolean;
  nodes: QuantyNode[];
  handoff?: QuantyHandoffInfo;
  refused?: string;
}

export interface QuantyApp {
  packageName: string;
  label: string;
  system: boolean;
}

export interface QuantyAccessibilityStatus {
  enabled: boolean;
  connected: boolean;
  handoffState?: string;
  handoffWaiting?: boolean;
}

export interface QuantyDeviceInfo {
  platform: 'android';
  bridgeVersion: string;
  manufacturer: string;
  model: string;
  device: string;
  release: string;
  androidSdk: number;
  packageName: string;
  appVersion: string;
  versionCode?: number;
  accessibilityEnabled: boolean;
  accessibilityConnected: boolean;
  paired: boolean;
  hasApprovalKey?: boolean;
  handoffState?: string;
  handoffWaiting?: boolean;
}

export interface QuantyPairingState {
  paired: boolean;
  baseUrl: string;
  deviceId: string;
  allowedPackages: string[];
  hasApprovalKey?: boolean;
  requireBiometric?: boolean;
}

export interface QuantyAuditEntry {
  ts: string;
  action: string;
  target: string;
  result: string;
  detail: string;
}

export interface QuantyGuideStep {
  type: 'arrow' | 'ring' | 'callout';
  x?: number;
  y?: number;
  x1?: number;
  y1?: number;
  x2?: number;
  y2?: number;
  text?: string;
  label?: string;
}

export interface QuantyHandoffState {
  state: string;
  waiting: boolean;
  label: string;
  serviceConnected?: boolean;
}

export interface QuantyNotificationAccessStatus {
  available: boolean;
  enabled: boolean;
  connected: boolean;
  optInRequired?: boolean;
}

export interface QuantyNotificationItem {
  package: string;
  title: string;
  text: string;
  postedAt: number;
  key: string;
}

export interface QuantyNotificationsResult {
  implemented: boolean;
  available: boolean;
  enabled: boolean;
  connected: boolean;
  notifications: QuantyNotificationItem[];
  count: number;
  reason: string;
}

export interface QuantyScreenshotResult {
  implemented: boolean;
  supported?: boolean;
  format?: string;
  width?: number;
  height?: number;
  bytes?: number;
  base64?: string;
  package?: string;
  capturedAt?: number;
  reason?: string;
}

export interface QuantyBiometricResult {
  approved: boolean;
  method: 'biometric' | string;
}

export interface QuantyControlPlugin {
  getDeviceInfo(): Promise<QuantyDeviceInfo>;
  setPairing(options: {
    baseUrl: string;
    deviceToken: string;
    deviceId: string;
    allowedPackages?: string[];
    hmacSecret?: string;
    requireBiometric?: boolean;
  }): Promise<{
    paired: boolean;
    baseUrl: string;
    deviceId: string;
    allowedPackages: number;
    hasApprovalKey?: boolean;
  }>;
  pairWithCode(options: {
    baseUrl: string;
    code: string;
    sessionToken?: string;
    name?: string;
  }): Promise<{
    paired: boolean;
    baseUrl: string;
    deviceId: string;
    allowedPackages: number;
    hasApprovalKey: boolean;
  }>;
  clearPairing(): Promise<{ paired: boolean }>;
  getPairingState(): Promise<QuantyPairingState>;
  getAuditLog(options?: { limit?: number }): Promise<{ entries: QuantyAuditEntry[]; count: number }>;
  getAccessibilityStatus(): Promise<QuantyAccessibilityStatus>;
  openAccessibilitySettings(): Promise<{ opened: boolean }>;
  getHandoffState(): Promise<QuantyHandoffState>;
  resumeAfterHandoff(): Promise<{ ok: boolean; state: string; serviceConnected: boolean }>;
  getNotificationAccessStatus(): Promise<QuantyNotificationAccessStatus>;
  openNotificationAccessSettings(): Promise<{ opened: boolean }>;
  biometricApproval(options?: { reason?: string; requireBiometric?: boolean }): Promise<QuantyBiometricResult>;
  listApps(options?: { includeSystem?: boolean }): Promise<{ apps: QuantyApp[]; count: number }>;
  openApp(options: { packageName: string }): Promise<{ opened: boolean; packageName: string }>;
  openUrl(options: {
    url: string;
    approvalId?: string;
    approvalTicket?: string;
    requireBiometric?: boolean;
  }): Promise<{ opened: boolean; host: string }>;
  share(options: {
    text: string;
    title?: string;
    approvalId?: string;
    approvalTicket?: string;
    requireBiometric?: boolean;
  }): Promise<{ opened: boolean }>;
  toast(options: { text: string }): Promise<{ shown: boolean }>;
  readScreen(options?: { maxNodes?: number }): Promise<QuantyScreen>;
  clickNode(options: { nodeId: string }): Promise<{ ok: boolean }>;
  typeText(options: {
    nodeId: string;
    text: string;
    approvalId?: string;
    approvalTicket?: string;
    requireBiometric?: boolean;
  }): Promise<{ ok: boolean }>;
  tap(options: { x: number; y: number }): Promise<{ ok: boolean }>;
  swipe(options: {
    x1: number;
    y1: number;
    x2: number;
    y2: number;
    durationMs?: number;
  }): Promise<{ ok: boolean }>;
  pressBack(): Promise<{ ok: boolean }>;
  pressHome(): Promise<{ ok: boolean }>;
  pressRecents(): Promise<{ ok: boolean }>;
  takeScreenshot(options?: { maxDim?: number }): Promise<QuantyScreenshotResult>;
  drawGuideInk(options: { steps: QuantyGuideStep[] }): Promise<{ ok: boolean; steps: number }>;
  clearGuideInk(): Promise<{ ok: boolean; serviceConnected?: boolean }>;
  readNotifications(options?: { limit?: number }): Promise<QuantyNotificationsResult>;
}

/** Native bridge implemented by QuantyControlPlugin.kt in the Quanty Android app. */
export const QuantyControl = registerPlugin<QuantyControlPlugin>('QuantyControl');

/** True only inside the Quanty Android shell, not in a mobile browser/PWA. */
export function isQuantyNative(): boolean {
  return Capacitor.isNativePlatform() && Capacitor.getPlatform() === 'android';
}
