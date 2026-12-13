import { act, render as renderOnly, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { StrictMode, type ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { languages, messagesFor, type Language } from './i18n';

/** Renders as main.tsx does: under StrictMode, which runs the first effects twice in development. */
const render = (ui: ReactNode) => renderOnly(<StrictMode>{ui}</StrictMode>);

/** The core as the web app sees it, standing in for what each path answers. */
type Answer = { status: number; body?: unknown } | 'no answer';

const names = { ar: 'عيادة الشفاء التجريبية', en: 'Al Shifa Demo Clinic' };
const account = '348213051230990500';

const signedOut: Answer = { status: 401, body: { error: 'sign_in_required' } };
const signedIn: Answer = { status: 200, body: { account } };
const page: Answer = { status: 200, body: { names, languages: ['ar', 'en'] } };

let answers: Record<string, Answer | Promise<Answer>>;
let asked: { path: string; method: string }[];

function respond(answer: Answer): Response {
  if (answer === 'no answer') throw new TypeError('Failed to fetch');
  const body = answer.body === undefined ? null : JSON.stringify(answer.body);
  return new Response(body, { status: answer.status, headers: body ? { 'Content-Type': 'application/json' } : {} });
}

beforeEach(() => {
  answers = { '/api/sign-in-page': page, '/api/signed-in': signedOut, '/api/sign-out': { status: 204 } };
  asked = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (path: string, init?: RequestInit) => {
      asked.push({ path, method: init?.method ?? 'GET' });
      const answer = answers[path];
      if (answer === undefined) throw new Error(`The test gave no answer for ${path}`);
      return respond(await answer);
    }),
  );
  window.history.replaceState(null, '', '/');
});

afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
  sessionStorage.clear();
});

/** The notice that the screen shows under [title], read as a status. */
async function noticeTitled(title: string): Promise<HTMLElement> {
  const notice = (await screen.findByText(title)).closest<HTMLElement>('[role=status]');
  if (!notice) throw new Error(`"${title}" is not in a notice`);
  return notice;
}

function openIn(language: Language, navigate = vi.fn()) {
  localStorage.setItem('nitasi.language', language);
  render(<App navigate={navigate} />);
  return { navigate, text: messagesFor(language) };
}

describe.each(languages)('the sign-in journey in %s', (language) => {
  const direction = language === 'ar' ? 'rtl' : 'ltr';

  it('shows a skeleton and says it is loading until the core answers', async () => {
    let answer: (a: Answer) => void = () => {};
    answers['/api/signed-in'] = new Promise((resolve) => (answer = resolve));
    const { text } = openIn(language);

    expect(screen.getByRole('status')).toHaveTextContent(text.loading);
    expect(screen.queryByRole('heading')).not.toBeInTheDocument();

    await act(async () => answer(signedOut));
    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(names[language]);
  });

  it("shows the customer's name and sends the browser to sign in, in the language shown", async () => {
    const user = userEvent.setup();
    const { navigate, text } = openIn(language);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(names[language]);
    expect(screen.getByText(text.signInTo)).toBeInTheDocument();
    expect(document.documentElement).toHaveAttribute('lang', language);
    expect(document.documentElement).toHaveAttribute('dir', direction);

    await user.click(screen.getByRole('button', { name: text.signIn }));

    expect(navigate).toHaveBeenCalledWith(`/api/sign-in/start?lang=${language}`);
    const pending = screen.getByRole('button', { name: text.openingSignIn });
    expect(pending).toBeDisabled();
  });

  it('starts the sign-in from the keyboard', async () => {
    const user = userEvent.setup();
    const { navigate, text } = openIn(language);
    await screen.findByRole('button', { name: text.signIn });

    await user.tab();
    await user.tab();
    expect(screen.getByRole('button', { name: text.signIn })).toHaveFocus();
    await user.keyboard('{Enter}');

    expect(navigate).toHaveBeenCalledOnce();
  });

  it('says calmly that a sign-in did not complete, offers it again, and takes the reason off the address', async () => {
    window.history.replaceState(null, '', '/?sign-in=failed');
    const { text } = openIn(language);

    const notice = await noticeTitled(text.signInFailedTitle);
    expect(notice).toHaveTextContent(text.signInFailedBody);
    expect(notice.querySelector('svg')).toHaveAttribute('aria-hidden', 'true');
    expect(screen.getByRole('button', { name: text.signInAgain })).toBeEnabled();
    expect(window.location.search).toBe('');
  });

  it('says that sign-in cannot be reached when the core could not ask the instance', async () => {
    window.history.replaceState(null, '', '/?sign-in=unavailable');
    const { text } = openIn(language);

    expect(await noticeTitled(text.signInUnavailableTitle)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: text.signInAgain })).toBeEnabled();
  });

  it('says a session ended when this tab was signed in and the core no longer knows it', async () => {
    sessionStorage.setItem('nitasi.signed-in', '1');
    const { text } = openIn(language);

    const notice = await noticeTitled(text.sessionEndedTitle);
    expect(notice).toHaveTextContent(text.sessionEndedBody);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(names[language]);
    expect(sessionStorage.getItem('nitasi.signed-in')).toBeNull();
  });

  it('shows who is signed in, and signs out at the core', async () => {
    const user = userEvent.setup();
    answers['/api/signed-in'] = signedIn;
    const { text } = openIn(language);

    expect(await screen.findByText(text.signedIn)).toBeInTheDocument();
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(names[language]);
    const id = screen.getByText(account);
    expect(id).toHaveAttribute('dir', 'ltr');
    expect(sessionStorage.getItem('nitasi.signed-in')).toBe('1');

    answers['/api/signed-in'] = signedOut;
    await user.click(screen.getByRole('button', { name: text.signOut }));

    expect(asked).toContainEqual({ path: '/api/sign-out', method: 'POST' });
    expect(await noticeTitled(text.signedOutTitle)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: text.signIn })).toBeEnabled();
    expect(sessionStorage.getItem('nitasi.signed-in')).toBeNull();
  });

  it('says so when sign-out did not complete, and stays signed in', async () => {
    const user = userEvent.setup();
    answers['/api/signed-in'] = signedIn;
    answers['/api/sign-out'] = { status: 403, body: { error: 'wrong_origin' } };
    const { text } = openIn(language);

    await user.click(await screen.findByRole('button', { name: text.signOut }));

    expect(await noticeTitled(text.signOutFailedTitle)).toBeInTheDocument();
    expect(screen.getByText(account)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: text.signOut })).toBeEnabled();
  });

  it('sees that the session ended when the person comes back to the tab', async () => {
    answers['/api/signed-in'] = signedIn;
    const { text } = openIn(language);
    await screen.findByText(account);
    // The screen starts to listen for the tab in an effect, and that effect can run a moment after
    // the name is on the page. A person cannot come back to a tab that fast, but a test can: now
    // and then the event went out before anything listened, and the notice never came. Let the
    // effects run first.
    await act(async () => {});

    answers['/api/signed-in'] = signedOut;
    await act(async () => document.dispatchEvent(new Event('visibilitychange')));

    expect(await noticeTitled(text.sessionEndedTitle)).toBeInTheDocument();
  });

  it('says the session is kept when its check could not be made, and tries again', async () => {
    const user = userEvent.setup();
    answers['/api/signed-in'] = { status: 503, body: { error: 'sign_in_unavailable' } };
    const { text } = openIn(language);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(text.recheckUnavailableTitle);
    expect(screen.getByText(text.recheckUnavailableBody)).toBeInTheDocument();

    answers['/api/signed-in'] = signedIn;
    await user.click(screen.getByRole('button', { name: text.tryAgain }));

    expect(await screen.findByText(account)).toBeInTheDocument();
  });

  it('says a suspended customer is paused, with no way to sign in', async () => {
    answers['/api/sign-in-page'] = { status: 403, body: { error: 'tenant_not_active' } };
    answers['/api/signed-in'] = { status: 403, body: { error: 'tenant_not_active' } };
    const { text } = openIn(language);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(text.suspendedTitle);
    expect(screen.getByText(text.suspendedBody)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: text.signIn })).not.toBeInTheDocument();
  });

  it('says plainly when the address leads to no customer', async () => {
    answers['/api/sign-in-page'] = { status: 404 };
    answers['/api/signed-in'] = { status: 404 };
    const { text } = openIn(language);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(text.unknownAddressTitle);
    expect(screen.queryByRole('button', { name: text.signIn })).not.toBeInTheDocument();
  });

  it('says when Nitasi cannot be reached, and tries again', async () => {
    const user = userEvent.setup();
    answers['/api/sign-in-page'] = 'no answer';
    answers['/api/signed-in'] = 'no answer';
    const { text } = openIn(language);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(text.unreachableTitle);

    answers['/api/sign-in-page'] = page;
    answers['/api/signed-in'] = signedOut;
    await user.click(screen.getByRole('button', { name: text.tryAgain }));

    expect(await screen.findByRole('button', { name: text.signIn })).toBeInTheDocument();
  });

  it("shows the product's name when the catalogue gives the customer none", async () => {
    answers['/api/sign-in-page'] = { status: 200, body: { names: { ar: '', en: '' }, languages: [] } };
    const { text } = openIn(language);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(text.productName);
  });
});

describe('the language', () => {
  it('opens in Arabic, right to left, when none was chosen', async () => {
    render(<App navigate={vi.fn()} />);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(names.ar);
    expect(document.documentElement).toHaveAttribute('lang', 'ar');
    expect(document.documentElement).toHaveAttribute('dir', 'rtl');
  });

  it('switches to English and back, and keeps the choice for the way back from sign-in', async () => {
    const user = userEvent.setup();
    render(<App navigate={vi.fn()} />);
    await screen.findByRole('heading', { level: 1 });

    await user.click(screen.getByRole('button', { name: 'تغيير اللغة إلى الإنجليزية' }));

    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(names.en);
    expect(document.documentElement).toHaveAttribute('dir', 'ltr');
    expect(localStorage.getItem('nitasi.language')).toBe('en');

    await user.click(screen.getByRole('button', { name: 'Switch language to Arabic' }));

    expect(document.documentElement).toHaveAttribute('lang', 'ar');
    expect(localStorage.getItem('nitasi.language')).toBe('ar');
  });

  it('switches the language from the keyboard', async () => {
    const user = userEvent.setup();
    render(<App navigate={vi.fn()} />);
    await screen.findByRole('heading', { level: 1 });

    await user.tab();
    expect(screen.getByRole('button', { name: 'تغيير اللغة إلى الإنجليزية' })).toHaveFocus();
    await user.keyboard('{Enter}');

    await waitFor(() => expect(document.documentElement).toHaveAttribute('lang', 'en'));
    expect(screen.getByRole('button', { name: 'Switch language to Arabic' })).toHaveFocus();
  });

  it('opens in Arabic when the browser keeps nothing', async () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('blocked');
    });
    render(<App navigate={vi.fn()} />);

    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(names.ar);
    vi.restoreAllMocks();
  });
});

describe('messages', () => {
  it('has non-empty text for every key in every language', () => {
    for (const language of languages) {
      for (const [key, value] of Object.entries(messagesFor(language))) {
        const shown = typeof value === 'function' ? value('x') : value;
        expect(shown.trim(), `${language}.${key}`).not.toBe('');
      }
    }
  });
});
