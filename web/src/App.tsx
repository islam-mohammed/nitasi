import { useEffect, useState, type ReactNode } from 'react';
import { DirectionProvider } from '@/components/ui/direction';
import { defaultLanguage, directionOf, isLanguage, messagesFor, otherLanguage, type Language } from './i18n';
import { useSignInJourney } from './signIn/journey';
import { recallLanguage, rememberLanguage } from './signIn/remembered';
import {
  LoadingScreen,
  Page,
  RecheckUnavailableScreen,
  SignedInScreen,
  SignInScreen,
  SuspendedScreen,
  UnknownAddressScreen,
  UnreachableScreen,
} from './signIn/screens';

/**
 * Tells the shared components the reading direction, so that arrow keys, menus and pop-ups follow
 * it. Without this they act left to right, whatever the page says.
 */
export function LanguageDirection({ language, children }: { language: Language; children: ReactNode }) {
  return <DirectionProvider direction={directionOf(language)}>{children}</DirectionProvider>;
}

function firstLanguage(): Language {
  const kept = recallLanguage();
  return isLanguage(kept) ? kept : defaultLanguage;
}

function goTo(address: string) {
  window.location.assign(address);
}

/**
 * The web app. Until the app shell exists (P1-21) it is the sign-in journey: the customer's name,
 * sign in, back signed in, sign out (docs/sign-in.md, "The web app's sign-in journey").
 */
export function App({ navigate = goTo }: { navigate?: (address: string) => void }) {
  const [language, setLanguage] = useState<Language>(firstLanguage);
  const text = messagesFor(language);
  const journey = useSignInJourney(navigate);
  const { screen } = journey;

  // The language and direction live on <html> so that the browser, assistive
  // technology and every stylesheet rule see the same values.
  useEffect(() => {
    document.documentElement.lang = language;
    document.documentElement.dir = directionOf(language);
    document.title = `${text.productName} · ${messagesFor(otherLanguage(language)).productName}`;
    rememberLanguage(language);
  }, [language, text.productName]);

  const props = { journey, language, text };

  return (
    <LanguageDirection language={language}>
      <Page text={text} other={otherLanguage(language)} onSwitchLanguage={() => setLanguage(otherLanguage(language))}>
        {screen.name === 'loading' && <LoadingScreen text={text} />}
        {screen.name === 'signIn' && <SignInScreen {...props} notice={screen.notice} starting={screen.starting} />}
        {screen.name === 'signedIn' && (
          <SignedInScreen {...props} account={screen.account} signingOut={screen.signingOut} signOutFailed={screen.signOutFailed} />
        )}
        {screen.name === 'recheckUnavailable' && <RecheckUnavailableScreen {...props} retrying={screen.retrying} />}
        {screen.name === 'unreachable' && <UnreachableScreen {...props} retrying={screen.retrying} />}
        {screen.name === 'suspended' && <SuspendedScreen text={text} />}
        {screen.name === 'unknownAddress' && <UnknownAddressScreen text={text} />}
      </Page>
    </LanguageDirection>
  );
}
