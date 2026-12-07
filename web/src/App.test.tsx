import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { App } from './App';
import { languages, messagesFor } from './i18n';

describe('App', () => {
  it('opens in Arabic, right to left', () => {
    render(<App />);

    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('نِطاسي');
    expect(document.documentElement).toHaveAttribute('lang', 'ar');
    expect(document.documentElement).toHaveAttribute('dir', 'rtl');
  });

  it('shows the state of the project as a notice in Arabic, with an icon as well as its colour', () => {
    render(<App />);

    const notice = screen.getByRole('status');
    expect(notice).toHaveTextContent(messagesFor('ar').status);
    expect(notice.querySelector('svg')).toHaveAttribute('aria-hidden', 'true');
  });

  it('switches to English, left to right, and back', async () => {
    const user = userEvent.setup();
    render(<App />);

    await user.click(screen.getByRole('button', { name: 'تغيير اللغة إلى الإنجليزية' }));

    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Nitasi');
    expect(screen.getByRole('status')).toHaveTextContent(messagesFor('en').status);
    expect(document.documentElement).toHaveAttribute('lang', 'en');
    expect(document.documentElement).toHaveAttribute('dir', 'ltr');

    await user.click(screen.getByRole('button', { name: 'Switch language to Arabic' }));

    expect(document.documentElement).toHaveAttribute('lang', 'ar');
    expect(document.documentElement).toHaveAttribute('dir', 'rtl');
  });

  it('switches the language from the keyboard', async () => {
    const user = userEvent.setup();
    render(<App />);

    await user.tab();
    expect(screen.getByRole('button', { name: 'تغيير اللغة إلى الإنجليزية' })).toHaveFocus();

    await user.keyboard('{Enter}');
    expect(document.documentElement).toHaveAttribute('lang', 'en');
    expect(screen.getByRole('button', { name: 'Switch language to Arabic' })).toHaveFocus();

    await user.keyboard(' ');
    expect(document.documentElement).toHaveAttribute('lang', 'ar');
  });
});

describe('messages', () => {
  it('has non-empty text for every key in every language', () => {
    for (const language of languages) {
      for (const [key, value] of Object.entries(messagesFor(language))) {
        expect(value.trim(), `${language}.${key}`).not.toBe('');
      }
    }
  });
});
