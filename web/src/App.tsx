import { useEffect, useState } from 'react';
import { defaultLanguage, directionOf, messagesFor, otherLanguage, type Language } from './i18n';

export function App() {
  const [language, setLanguage] = useState<Language>(defaultLanguage);
  const text = messagesFor(language);

  // The language and direction live on <html> so that the browser, assistive
  // technology and every stylesheet rule see the same values.
  useEffect(() => {
    document.documentElement.lang = language;
    document.documentElement.dir = directionOf(language);
  }, [language]);

  return (
    <main className="mx-auto box-content max-w-3xl px-6 py-12">
      <header className="flex items-center justify-between gap-4">
        <h1 className="text-4xl/[1.6] font-bold">{text.productName}</h1>
        <button
          type="button"
          className="cursor-pointer rounded-lg border border-current px-3.5 py-1.5"
          aria-label={text.switchLanguageLabel}
          onClick={() => setLanguage(otherLanguage(language))}
        >
          {text.switchLanguage}
        </button>
      </header>
      <p className="mt-2 mb-6 text-lg/[1.6] opacity-80">{text.tagline}</p>
      <p className="my-4">{text.status}</p>
    </main>
  );
}
