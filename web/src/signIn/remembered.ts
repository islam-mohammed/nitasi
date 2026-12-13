/**
 * Small conveniences that the browser keeps for this tab: whether it has been signed in. Nothing
 * secret is kept, and the app works the same when the browser keeps nothing (a private window,
 * blocked storage): it then shows the plain sign-in screen where it would say that a session ended.
 */
export function remember(key: string, value: string): void {
  try {
    window.sessionStorage.setItem(key, value);
  } catch {
    // Kept nowhere; see above.
  }
}

export function recall(key: string): string | null {
  try {
    return window.sessionStorage.getItem(key);
  } catch {
    return null;
  }
}

export function forget(key: string): void {
  try {
    window.sessionStorage.removeItem(key);
  } catch {
    // Nothing to forget.
  }
}

/** The language the person chose, kept in this browser so that it holds across the way to the sign-in pages and back. */
const LANGUAGE = 'nitasi.language';

export function rememberLanguage(language: string): void {
  try {
    window.localStorage.setItem(LANGUAGE, language);
  } catch {
    // The page opens in Arabic next time.
  }
}

export function recallLanguage(): string | null {
  try {
    return window.localStorage.getItem(LANGUAGE);
  } catch {
    return null;
  }
}
