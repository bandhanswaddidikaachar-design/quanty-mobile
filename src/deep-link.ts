import { App, type URLOpenListenerEvent } from '@capacitor/app';
import { Browser } from '@capacitor/browser';
import { QuantyControl } from './quanty-control';

export interface QuantIdCallback {
  code: string;
  state: string;
}

export interface QuantIdErrorCallback {
  error: string;
  errorDescription: string;
  state: string;
}

export type QuantIdCallbackResult =
  | { kind: 'code'; code: string; state: string }
  | { kind: 'error'; error: string; errorDescription: string; state: string };

/** Custom scheme registered in AndroidManifest.xml for the QuantID OIDC PKCE callback. */
export const QUANTY_OIDC_REDIRECT = 'quanty://auth/callback';

export interface QuantIdConfig {
  issuer: string;
  clientId: string;
  scopes: string;
  authorizationEndpoint?: string;
  tokenEndpoint?: string;
}

/**
 * Placeholder public-client OIDC configuration (no secrets). Override at runtime with
 * configureQuantId({ issuer, clientId }) or pass a config into startQuantIdSignIn().
 */
export const QUANTID_ISSUER = 'https://id.quantrinity.in';
export const QUANTID_CLIENT_ID = 'quanty-mobile';
export const QUANTID_SCOPES = 'openid profile email offline_access';

export const DEFAULT_QUANT_ID_CONFIG: QuantIdConfig = {
  issuer: QUANTID_ISSUER,
  clientId: QUANTID_CLIENT_ID,
  scopes: QUANTID_SCOPES,
};

export let quantIdConfig: QuantIdConfig = { ...DEFAULT_QUANT_ID_CONFIG };

export function configureQuantId(patch: Partial<QuantIdConfig>): QuantIdConfig {
  quantIdConfig = { ...quantIdConfig, ...patch };
  return quantIdConfig;
}

export interface PkcePair {
  verifier: string;
  challenge: string;
  state: string;
  redirectUri: string;
}

export interface QuantIdTokens {
  access_token: string;
  token_type?: string;
  expires_in?: number;
  refresh_token?: string;
  id_token?: string;
  scope?: string;
}

const PKCE_STORAGE_KEY = 'quanty.oidc.pkce.v1';

function base64UrlEncode(bytes: Uint8Array): string {
  let binary = '';
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function randomUrlSafe(byteLength: number): string {
  const bytes = new Uint8Array(byteLength);
  crypto.getRandomValues(bytes);
  return base64UrlEncode(bytes);
}

/** RFC 7636 code verifier: 43-128 URL-safe characters, high entropy (48 random bytes). */
export function generateCodeVerifier(byteLength = 48): string {
  const size = Math.min(96, Math.max(32, Math.floor(byteLength)));
  return randomUrlSafe(size);
}

/** S256 code challenge = BASE64URL(SHA-256(ASCII(verifier))). */
export async function computeCodeChallenge(verifier: string): Promise<string> {
  if (typeof crypto === 'undefined' || !crypto.subtle) {
    throw new Error('PKCE_S256_UNAVAILABLE: WebCrypto is required for PKCE S256');
  }
  const data = new TextEncoder().encode(verifier);
  const digest = await crypto.subtle.digest('SHA-256', data);
  return base64UrlEncode(new Uint8Array(digest));
}

export async function createPkcePair(
  redirectUri: string = QUANTY_OIDC_REDIRECT,
): Promise<PkcePair> {
  const verifier = generateCodeVerifier();
  const challenge = await computeCodeChallenge(verifier);
  const state = randomUrlSafe(24);
  return { verifier, challenge, state, redirectUri };
}

export function rememberPkce(pair: PkcePair): void {
  try {
    localStorage.setItem(PKCE_STORAGE_KEY, JSON.stringify(pair));
  } catch {
    throw new Error('PKCE_STORAGE_FAILED: Could not persist the PKCE verifier');
  }
}

export function consumePkce(expectedState?: string): PkcePair | null {
  let raw: string | null = null;
  try {
    raw = localStorage.getItem(PKCE_STORAGE_KEY);
    localStorage.removeItem(PKCE_STORAGE_KEY);
  } catch {
    return null;
  }
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as Partial<PkcePair>;
    if (
      typeof parsed.verifier !== 'string' ||
      typeof parsed.challenge !== 'string' ||
      typeof parsed.state !== 'string' ||
      typeof parsed.redirectUri !== 'string'
    ) {
      return null;
    }
    if (expectedState && parsed.state !== expectedState) return null;
    return {
      verifier: parsed.verifier,
      challenge: parsed.challenge,
      state: parsed.state,
      redirectUri: parsed.redirectUri,
    };
  } catch {
    return null;
  }
}

export function parseQuantIdCallback(url: string): QuantIdCallback | null {
  try {
    const parsed = new URL(url);
    if (parsed.protocol !== 'quanty:' || parsed.host !== 'auth') return null;
    if (!parsed.pathname.startsWith('/callback')) return null;
    const code = parsed.searchParams.get('code');
    const state = parsed.searchParams.get('state');
    if (!code || !state) return null;
    return { code, state };
  } catch {
    return null;
  }
}

export function parseQuantIdCallbackResult(url: string): QuantIdCallbackResult | null {
  try {
    const parsed = new URL(url);
    if (parsed.protocol !== 'quanty:' || parsed.host !== 'auth') return null;
    if (!parsed.pathname.startsWith('/callback')) return null;
    const error = parsed.searchParams.get('error');
    const state = parsed.searchParams.get('state') ?? '';
    if (error) {
      return {
        kind: 'error',
        error,
        errorDescription: parsed.searchParams.get('error_description') ?? '',
        state,
      };
    }
    const code = parsed.searchParams.get('code');
    if (!code || !state) return null;
    return { kind: 'code', code, state };
  } catch {
    return null;
  }
}

interface QuantIdEndpoints {
  authorizationEndpoint: string;
  tokenEndpoint: string;
}

let discoveredEndpoints: { issuer: string; endpoints: QuantIdEndpoints } | null = null;

function normalizeIssuer(issuer: string): string {
  return issuer.trim().replace(/\/+$/g, '');
}

/** OIDC discovery from <issuer>/.well-known/openid-configuration. Errors are explicit. */
export async function discoverQuantIdConfig(
  issuer: string = quantIdConfig.issuer,
  fetchImpl: typeof fetch = fetch,
): Promise<QuantIdEndpoints> {
  const base = normalizeIssuer(issuer);
  if (!base) throw new Error('OIDC_DISCOVERY_FAILED: issuer is empty');
  let response: Response;
  try {
    response = await fetchImpl(`${base}/.well-known/openid-configuration`, {
      headers: { Accept: 'application/json' },
    });
  } catch (error) {
    throw new Error(
      `OIDC_DISCOVERY_FAILED: network error (${error instanceof Error ? error.message : 'unknown'})`,
    );
  }
  if (!response.ok) {
    throw new Error(`OIDC_DISCOVERY_FAILED: HTTP ${response.status}`);
  }
  const raw: unknown = await response.json().catch(() => null);
  const doc =
    raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : null;
  const authorizationEndpoint = doc?.authorization_endpoint;
  const tokenEndpoint = doc?.token_endpoint;
  if (typeof authorizationEndpoint !== 'string' || typeof tokenEndpoint !== 'string') {
    throw new Error('OIDC_DISCOVERY_FAILED: document is missing authorization_endpoint/token_endpoint');
  }
  const endpoints: QuantIdEndpoints = { authorizationEndpoint, tokenEndpoint };
  discoveredEndpoints = { issuer: base, endpoints };
  return endpoints;
}

export interface AuthorizeUrlOptions {
  challenge: string;
  state: string;
  redirectUri?: string;
  config?: QuantIdConfig;
  extraParams?: Record<string, string>;
}

/**
 * Build the Authorization Code + PKCE (S256) authorize URL for the system browser (Custom Tabs).
 * This app is a public client: no client secret is ever embedded or sent.
 */
export function buildQuantIdAuthorizeUrl(options: AuthorizeUrlOptions): string {
  const cfg = options.config ?? quantIdConfig;
  const redirectUri = options.redirectUri ?? QUANTY_OIDC_REDIRECT;
  const endpoint =
    cfg.authorizationEndpoint ?? `${normalizeIssuer(cfg.issuer)}/oauth2/authorize`;
  if (!options.challenge) {
    throw new Error('PKCE_REQUIRED: code_challenge is required');
  }
  const url = new URL(endpoint);
  url.searchParams.set('response_type', 'code');
  url.searchParams.set('client_id', cfg.clientId);
  url.searchParams.set('redirect_uri', redirectUri);
  url.searchParams.set('scope', cfg.scopes);
  url.searchParams.set('state', options.state);
  url.searchParams.set('code_challenge', options.challenge);
  url.searchParams.set('code_challenge_method', 'S256');
  if (options.extraParams) {
    for (const [key, value] of Object.entries(options.extraParams)) {
      url.searchParams.set(key, value);
    }
  }
  return url.toString();
}

/**
 * Start QuantID sign-in: discover endpoints if needed, generate PKCE S256 + state, persist the
 * verifier, and open the authorize URL in system Chrome Custom Tabs (never a password form in
 * the WebView). Returns the PKCE pair; the redirect arrives as quanty://auth/callback.
 */
export async function startQuantIdSignIn(options: {
  config?: Partial<QuantIdConfig>;
  redirectUri?: string;
  extraParams?: Record<string, string>;
  fetchImpl?: typeof fetch;
} = {}): Promise<PkcePair> {
  const merged: QuantIdConfig = { ...quantIdConfig, ...(options.config ?? {}) };
  let authorizationEndpoint = merged.authorizationEndpoint;
  let tokenEndpoint = merged.tokenEndpoint;
  if (!authorizationEndpoint || !tokenEndpoint) {
    const issuer = normalizeIssuer(merged.issuer);
    const cached =
      discoveredEndpoints && discoveredEndpoints.issuer === issuer
        ? discoveredEndpoints.endpoints
        : await discoverQuantIdConfig(issuer, options.fetchImpl);
    authorizationEndpoint = authorizationEndpoint ?? cached.authorizationEndpoint;
    tokenEndpoint = tokenEndpoint ?? cached.tokenEndpoint;
  }
  const redirectUri = options.redirectUri ?? QUANTY_OIDC_REDIRECT;
  const pair = await createPkcePair(redirectUri);
  const url = buildQuantIdAuthorizeUrl({
    challenge: pair.challenge,
    state: pair.state,
    redirectUri,
    config: {
      ...merged,
      authorizationEndpoint,
      tokenEndpoint,
    },
    extraParams: options.extraParams,
  });
  rememberPkce(pair);
  await Browser.open({ url, windowName: '_system' });
  return pair;
}

/**
 * Exchange the authorization code for tokens with the stored PKCE verifier (public client,
 * no client_secret). Throws explicit errors instead of pretending success.
 */
export async function exchangeQuantIdCode(params: {
  code: string;
  state: string;
  redirectUri?: string;
  config?: Partial<QuantIdConfig>;
  fetchImpl?: typeof fetch;
}): Promise<QuantIdTokens> {
  const saved = consumePkce(params.state);
  if (!saved || saved.state !== params.state) {
    throw new Error('OIDC_STATE_MISMATCH: no stored PKCE verifier matches this callback state');
  }
  const merged: QuantIdConfig = { ...quantIdConfig, ...(params.config ?? {}) };
  const issuer = normalizeIssuer(merged.issuer);
  let tokenEndpoint = merged.tokenEndpoint;
  if (!tokenEndpoint) {
    if (discoveredEndpoints && discoveredEndpoints.issuer === issuer) {
      tokenEndpoint = discoveredEndpoints.endpoints.tokenEndpoint;
    } else {
      const discovered = await discoverQuantIdConfig(issuer, params.fetchImpl);
      tokenEndpoint = discovered.tokenEndpoint;
    }
  }
  const redirectUri = params.redirectUri ?? saved.redirectUri;
  const body = new URLSearchParams({
    grant_type: 'authorization_code',
    code: params.code,
    redirect_uri: redirectUri,
    client_id: merged.clientId,
    code_verifier: saved.verifier,
  });
  const fetchImpl = params.fetchImpl ?? fetch;
  let response: Response;
  try {
    response = await fetchImpl(tokenEndpoint, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded',
        Accept: 'application/json',
      },
      body: body.toString(),
    });
  } catch (error) {
    throw new Error(
      `OIDC_TOKEN_EXCHANGE_FAILED: network error (${error instanceof Error ? error.message : 'unknown'})`,
    );
  }
  const raw: unknown = await response.json().catch(() => null);
  const payload =
    raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : null;
  if (!response.ok) {
    const code = typeof payload?.error === 'string' ? payload.error : `HTTP ${response.status}`;
    const description =
      typeof payload?.error_description === 'string' ? `: ${payload.error_description}` : '';
    throw new Error(`OIDC_TOKEN_EXCHANGE_FAILED: ${code}${description}`);
  }
  if (!payload || typeof payload.access_token !== 'string' || !payload.access_token) {
    throw new Error('OIDC_TOKEN_EXCHANGE_FAILED: response is missing access_token');
  }
  const tokens: QuantIdTokens = { access_token: payload.access_token };
  if (typeof payload.token_type === 'string') tokens.token_type = payload.token_type;
  if (typeof payload.expires_in === 'number') tokens.expires_in = payload.expires_in;
  if (typeof payload.refresh_token === 'string') tokens.refresh_token = payload.refresh_token;
  if (typeof payload.id_token === 'string') tokens.id_token = payload.id_token;
  if (typeof payload.scope === 'string') tokens.scope = payload.scope;
  return tokens;
}

/**
 * Open the QuantID authorize URL in the system browser (Custom Tabs). Prefer
 * startQuantIdSignIn(), which builds a PKCE S256 URL and stores the verifier.
 */
export async function openQuantIdSignIn(
  authorizeUrl: string,
  redirectUri: string = QUANTY_OIDC_REDIRECT,
): Promise<void> {
  const url = new URL(authorizeUrl);
  url.searchParams.set('redirect_uri', redirectUri);
  await Browser.open({ url: url.toString(), windowName: '_system' });
}

/** Subscribe to quanty://auth/callback deep links. Returns an unsubscribe function. */
export async function onQuantIdCallback(
  handler: (callback: QuantIdCallback) => void | Promise<void>,
): Promise<() => void> {
  const listener = await App.addListener('appUrlOpen', async (event: URLOpenListenerEvent) => {
    const callback = parseQuantIdCallback(event.url);
    if (!callback) return;
    try {
      await Browser.close();
    } catch {
      // Browser may already be closed (e.g. app resumed from history).
    }
    await handler(callback);
  });
  return () => {
    void listener.remove();
  };
}

export interface PairingLink {
  code: string;
}

/** Parse a 1-tap pairing deep link: quanty://pair?code=<one-time-code>. */
export function parsePairingLink(url: string): PairingLink | null {
  try {
    const parsed = new URL(url);
    if (parsed.protocol !== 'quanty:' || parsed.host !== 'pair') return null;
    const code = parsed.searchParams.get('code');
    if (!code) return null;
    return { code };
  } catch {
    return null;
  }
}

/** Subscribe to quanty://pair?code=... links. Returns an unsubscribe function. */
export async function onPairingLink(
  handler: (pairing: PairingLink) => void | Promise<void>,
): Promise<() => void> {
  const listener = await App.addListener('appUrlOpen', async (event: URLOpenListenerEvent) => {
    const pairing = parsePairingLink(event.url);
    if (!pairing) return;
    await handler(pairing);
  });
  return () => {
    void listener.remove();
  };
}

/** Event dispatched by MainActivity.kt when a quanty:// deep link arrives in the app shell. */
export const QUANTY_DEEP_LINK_EVENT = 'quanty:deep-link';

export interface NativeDeepLinkPayload {
  url: string;
  callback: QuantIdCallbackResult | null;
  pairing: PairingLink | null;
}

/** Parse a quanty:// deep link relayed by the native MainActivity into the WebView. */
export function parseNativeDeepLink(url: string): NativeDeepLinkPayload | null {
  const callback = parseQuantIdCallbackResult(url);
  const pairing = parsePairingLink(url);
  if (!callback && !pairing) return null;
  return { url, callback, pairing };
}

/**
 * Subscribe to quanty:// deep links relayed by MainActivity.kt through
 * window.dispatchEvent(new CustomEvent('quanty:deep-link', { detail: url })).
 * This reaches remote pages that do not bundle this module's Capacitor App listeners.
 * Returns an unsubscribe function.
 */
export function onNativeDeepLink(
  handler: (payload: NativeDeepLinkPayload) => void | Promise<void>,
): () => void {
  if (typeof window === 'undefined' || typeof window.addEventListener !== 'function') {
    return () => {};
  }
  const listener = (event: Event) => {
    const url = (event as CustomEvent<unknown>).detail;
    if (typeof url !== 'string') return;
    const payload = parseNativeDeepLink(url);
    if (!payload) return;
    void handler(payload);
  };
  window.addEventListener(QUANTY_DEEP_LINK_EVENT, listener);
  return () => {
    window.removeEventListener(QUANTY_DEEP_LINK_EVENT, listener);
  };
}

function defaultBaseUrl(): string {
  if (typeof location !== 'undefined' && location.protocol === 'https:' && location.origin) {
    return location.origin;
  }
  return 'https://quanty.quantrinity.in';
}

/**
 * Complete 1-tap pairing: POST the one-time code to the Host 1 quanty-phone-control plugin
 * (authenticated by the app's existing dashboard session), then store the returned one-time
 * device token + HMAC approval-verification key through QuantyControl.setPairing(), which
 * encrypts them with Android Keystore and schedules the background relay worker.
 */
export async function completePairingFromLink(options: {
  url: string;
  baseUrl?: string;
  sessionToken?: string;
  headers?: Record<string, string>;
  fetchImpl?: typeof fetch;
}): Promise<{ deviceId: string; allowedPackages: string[]; hasApprovalKey: boolean }> {
  const pairing = parsePairingLink(options.url);
  if (!pairing) throw new Error('PAIRING_LINK_INVALID: expected quanty://pair?code=...');
  const baseUrl = (options.baseUrl ?? defaultBaseUrl()).replace(/\/+$/g, '');
  const fetchImpl = options.fetchImpl ?? fetch;
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'application/json',
    ...(options.headers ?? {}),
  };
  if (options.sessionToken) {
    headers['X-Hermes-Session-Token'] = options.sessionToken;
    headers.Authorization = `Bearer ${options.sessionToken}`;
  }
  let response: Response;
  try {
    response = await fetchImpl(`${baseUrl}/api/plugins/quanty-phone-control/pair`, {
      method: 'POST',
      credentials: 'include',
      headers,
      body: JSON.stringify({ code: pairing.code, platform: 'android' }),
    });
  } catch (error) {
    throw new Error(
      `PAIRING_FAILED: network error (${error instanceof Error ? error.message : 'unknown'})`,
    );
  }
  const raw: unknown = await response.json().catch(() => null);
  const payload =
    raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : null;
  if (!response.ok) {
    const detail =
      typeof payload?.detail === 'string' ? payload.detail : `HTTP ${response.status}`;
    throw new Error(`PAIRING_FAILED: ${detail}`);
  }
  const deviceToken = typeof payload?.device_token === 'string' ? payload.device_token : '';
  const deviceId = typeof payload?.device_id === 'string' ? payload.device_id : '';
  const hmacSecret = typeof payload?.hmac_secret === 'string' ? payload.hmac_secret : '';
  if (!deviceToken || !deviceId) {
    throw new Error('PAIRING_FAILED: response is missing device_token or device_id');
  }
  const policy =
    payload?.policy && typeof payload.policy === 'object'
      ? (payload.policy as Record<string, unknown>)
      : null;
  const allowedPackages: string[] = Array.isArray(policy?.allowed_packages)
    ? policy.allowed_packages.filter((item): item is string => typeof item === 'string')
    : [];
  const policyOptions =
    policy?.options && typeof policy.options === 'object'
      ? (policy.options as Record<string, unknown>)
      : null;
  const requireBiometric = policyOptions?.require_biometric === true;
  await QuantyControl.setPairing({
    baseUrl,
    deviceToken,
    deviceId,
    allowedPackages,
    hmacSecret,
    requireBiometric,
  });
  return { deviceId, allowedPackages, hasApprovalKey: hmacSecret.length > 0 };
}
