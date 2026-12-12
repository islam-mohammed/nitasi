/**
 * What the web app asks the core about signing in (docs/sign-in.md, "Sign-in at the core, as built
 * (step 5)" and "The web app's sign-in journey, as built (step 7)"). The page and the core share one
 * address, so the session cookie goes with every request by itself; the app never sees it.
 */
import type { Language } from '../i18n';

/** The customer's names and languages, from `GET /api/sign-in-page`. */
export type SignInPage = { names: Record<Language, string>; languages: string[] };

/**
 * How the core answered. Each kind is a screen of its own: the core names why it refused in a
 * short code, and nothing more.
 */
export type Answer<T> =
  | { kind: 'ok'; value: T }
  /** 401 `sign_in_required`: no session, or one that ended. */
  | { kind: 'signInRequired' }
  /** 503 `sign_in_unavailable`: the session's re-check was due and the instance could not be asked. The session is kept. */
  | { kind: 'signInUnavailable' }
  /** 403 `tenant_not_active`: the customer is suspended or closed. */
  | { kind: 'notActive' }
  /** 404: the address leads to no customer. */
  | { kind: 'unknownAddress' }
  /** Anything else, or no answer at all. */
  | { kind: 'failed' };

export const paths = {
  signInPage: '/api/sign-in-page',
  signedIn: '/api/signed-in',
  start: '/api/sign-in/start',
  signOut: '/api/sign-out',
} as const;

async function ask<T>(path: string, read: (body: unknown) => T | null): Promise<Answer<T>> {
  let response: Response;
  try {
    response = await fetch(path, { credentials: 'same-origin', cache: 'no-store', headers: { Accept: 'application/json' } });
  } catch {
    return { kind: 'failed' };
  }
  if (response.status === 200) {
    const value = read(await response.json().catch(() => null));
    return value === null ? { kind: 'failed' } : { kind: 'ok', value };
  }
  if (response.status === 404) return { kind: 'unknownAddress' };
  const code = await errorCode(response);
  if (response.status === 401 && code === 'sign_in_required') return { kind: 'signInRequired' };
  if (response.status === 503 && code === 'sign_in_unavailable') return { kind: 'signInUnavailable' };
  if (response.status === 403 && code === 'tenant_not_active') return { kind: 'notActive' };
  return { kind: 'failed' };
}

async function errorCode(response: Response): Promise<string | null> {
  const body: unknown = await response.json().catch(() => null);
  return isObject(body) && typeof body.error === 'string' ? body.error : null;
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null;
}

function readSignInPage(body: unknown): SignInPage | null {
  if (!isObject(body) || !isObject(body.names)) return null;
  const { ar, en } = body.names;
  const languages = Array.isArray(body.languages) ? body.languages.filter((l): l is string => typeof l === 'string') : [];
  return { names: { ar: typeof ar === 'string' ? ar.trim() : '', en: typeof en === 'string' ? en.trim() : '' }, languages };
}

function readAccount(body: unknown): string | null {
  return isObject(body) && typeof body.account === 'string' && body.account !== '' ? body.account : null;
}

/** The customer's names, before or after sign-in. */
export function askSignInPage(): Promise<Answer<SignInPage>> {
  return ask(paths.signInPage, readSignInPage);
}

/** Whether the person is signed in, and as which account. Asking counts as using the session. */
export function askSignedIn(): Promise<Answer<string>> {
  return ask(paths.signedIn, readAccount);
}

/** Where "Sign in" sends the browser: the core, which sends it on to the customer's own sign-in pages. */
export function startAddress(language: Language): string {
  return `${paths.start}?lang=${language}`;
}

/**
 * Signs out at the core, which also ends the session at the customer's instance. The core answers
 * 204 with or without a session; anything else, or no answer, did not sign out.
 */
export async function signOut(): Promise<boolean> {
  try {
    const response = await fetch(paths.signOut, { method: 'POST', credentials: 'same-origin', cache: 'no-store' });
    return response.status === 204;
  } catch {
    return false;
  }
}
