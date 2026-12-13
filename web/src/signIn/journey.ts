/**
 * The sign-in journey (P1-02 step 7): which screen to show, from what the core answers, and what
 * the person's actions do. The screens themselves are in screens.tsx.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import type { Language } from '../i18n';
import { askSignInPage, askSignedIn, signOut as signOutAtTheCore, startAddress, type Answer, type SignInPage } from './core';
import { forget, recall, remember } from './remembered';

/** What the sign-in screen says above its button. */
export type Notice =
  /** `/?sign-in=failed`: the sign-in did not count. */
  | 'failed'
  /** `/?sign-in=unavailable`: the customer's sign-in pages could not be reached. */
  | 'unavailable'
  /** This tab was signed in, and the core no longer knows the session: it ended. */
  | 'ended'
  /** The person has just signed out. */
  | 'signedOut';

export type Screen =
  | { name: 'loading' }
  | { name: 'signIn'; notice: Notice | null; starting: boolean }
  | { name: 'signedIn'; account: string; signingOut: boolean; signOutFailed: boolean }
  /** 503: the session's re-check could not be made. The session is kept. */
  | { name: 'recheckUnavailable'; retrying: boolean }
  | { name: 'suspended' }
  | { name: 'unknownAddress' }
  /** The core did not answer as it does. */
  | { name: 'unreachable'; retrying: boolean };

/** Whether this tab has been signed in, so that a session that ended is told apart from none. */
const SIGNED_IN = 'nitasi.signed-in';

/** The query parameter by which the core tells how a sign-in came back. */
const SIGN_IN_PARAMETER = 'sign-in';

/** What the core said on the way back from a sign-in, taken off the address so that a reload does not say it again. */
function takeNoticeFromAddress(): Notice | null {
  const url = new URL(window.location.href);
  const said = url.searchParams.get(SIGN_IN_PARAMETER);
  if (said === null) return null;
  url.searchParams.delete(SIGN_IN_PARAMETER);
  window.history.replaceState(window.history.state, '', url.pathname + url.search + url.hash);
  return said === 'failed' ? 'failed' : said === 'unavailable' ? 'unavailable' : null;
}

function screenFor(page: Answer<SignInPage>, signedIn: Answer<string>, notice: Notice | null): Screen {
  if (page.kind === 'notActive' || signedIn.kind === 'notActive') return { name: 'suspended' };
  if (page.kind === 'unknownAddress' || signedIn.kind === 'unknownAddress') return { name: 'unknownAddress' };
  switch (signedIn.kind) {
    case 'ok':
      return { name: 'signedIn', account: signedIn.value, signingOut: false, signOutFailed: false };
    case 'signInUnavailable':
      return { name: 'recheckUnavailable', retrying: false };
    case 'signInRequired':
      return { name: 'signIn', notice, starting: false };
    default:
      return { name: 'unreachable', retrying: false };
  }
}

export type Journey = {
  screen: Screen;
  /** The customer's names, once the core has given them. */
  page: SignInPage | null;
  /** Sends the browser to sign in, in [language]. */
  startSignIn: (language: Language) => void;
  signOut: () => Promise<void>;
  /** Asks the core again, after it could not be reached. */
  retry: () => Promise<void>;
};

export function useSignInJourney(navigate: (address: string) => void): Journey {
  const [screen, setScreen] = useState<Screen>({ name: 'loading' });
  const [page, setPage] = useState<SignInPage | null>(null);
  const noticeOnArrival = useRef<Notice | null | undefined>(undefined);

  const show = useCallback((next: Screen) => {
    if (next.name === 'signedIn') remember(SIGNED_IN, '1');
    if (next.name === 'signIn') forget(SIGNED_IN);
    setScreen(next);
  }, []);

  const load = useCallback(async () => {
    // Read once and kept until the person acts: React runs the first effect twice in development,
    // and the later of the two loads decides the screen.
    if (noticeOnArrival.current === undefined) noticeOnArrival.current = takeNoticeFromAddress();
    const fromAddress = noticeOnArrival.current;
    const wasSignedIn = recall(SIGNED_IN) !== null;
    const [pageAnswer, signedIn] = await Promise.all([askSignInPage(), askSignedIn()]);
    if (pageAnswer.kind === 'ok') setPage(pageAnswer.value);
    show(screenFor(pageAnswer, signedIn, fromAddress ?? (wasSignedIn ? 'ended' : null)));
  }, [show]);

  useEffect(() => {
    // The first answer of the core decides the first screen; nothing is shown before it but the skeleton.
    void load();
  }, [load]);

  // A person coming back to the tab sees at once whether the session has ended meanwhile. The app
  // does not ask on a timer: each question counts as use, and would keep an idle session going.
  useEffect(() => {
    if (screen.name !== 'signedIn') return;
    const recheck = async () => {
      if (document.visibilityState !== 'visible') return;
      const answer = await askSignedIn();
      if (answer.kind === 'signInRequired') show({ name: 'signIn', notice: 'ended', starting: false });
      else if (answer.kind === 'signInUnavailable') show({ name: 'recheckUnavailable', retrying: false });
      else if (answer.kind === 'notActive') show({ name: 'suspended' });
    };
    document.addEventListener('visibilitychange', recheck);
    return () => document.removeEventListener('visibilitychange', recheck);
  }, [screen.name, show]);

  // Coming back with the browser's Back button from the sign-in pages shows this page as it was
  // left, with its button waiting; let it be pressed again.
  useEffect(() => {
    const restored = (event: PageTransitionEvent) => {
      if (event.persisted) setScreen((now) => (now.name === 'signIn' ? { ...now, starting: false } : now));
    };
    window.addEventListener('pageshow', restored);
    return () => window.removeEventListener('pageshow', restored);
  }, []);

  const startSignIn = useCallback(
    (language: Language) => {
      noticeOnArrival.current = null;
      setScreen((now) => (now.name === 'signIn' ? { ...now, starting: true } : now));
      navigate(startAddress(language));
    },
    [navigate],
  );

  const signOut = useCallback(async () => {
    setScreen((now) => (now.name === 'signedIn' ? { ...now, signingOut: true, signOutFailed: false } : now));
    if (await signOutAtTheCore()) {
      show({ name: 'signIn', notice: 'signedOut', starting: false });
    } else {
      setScreen((now) => (now.name === 'signedIn' ? { ...now, signingOut: false, signOutFailed: true } : now));
    }
  }, [show]);

  const retry = useCallback(async () => {
    setScreen((now) => (now.name === 'unreachable' || now.name === 'recheckUnavailable' ? { ...now, retrying: true } : now));
    await load();
  }, [load]);

  return { screen, page, startSignIn, signOut, retry };
}
