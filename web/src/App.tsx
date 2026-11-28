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
    <main className="shell">
      <header className="shell__header">
        <h1 className="shell__name">{text.productName}</h1>
        <button
          type="button"
          className="shell__language"
          aria-label={text.switchLanguageLabel}
          onClick={() => setLanguage(otherLanguage(language))}
        >
          {text.switchLanguage}
        </button>
      </header>
      <p className="shell__tagline">{text.tagline}</p>
      <p className="shell__status">{text.status}</p>
    </main>
  );
}
