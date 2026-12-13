/**
 * The screens of the sign-in journey (P1-02 step 7). Each is a card in the middle of a calm page:
 * the customer's name first, then what has happened, then the one thing to do next. A status is
 * always told by an icon and words as well as its colour.
 */
import {
  CircleCheck,
  Clock,
  CloudOff,
  HeartPulse,
  Loader2,
  LogIn,
  LogOut,
  MapPinOff,
  PauseCircle,
  RotateCw,
  ShieldCheck,
  TriangleAlert,
  WifiOff,
  type LucideIcon,
} from 'lucide-react';
import { cn } from 'cn';
import type { ReactNode } from 'react';
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardDescription, CardFooter, CardHeader } from '@/components/ui/card';
import { Skeleton } from '@/components/ui/skeleton';
import type { Language, Messages } from '../i18n';
import type { SignInPage } from './core';
import type { Journey, Notice } from './journey';

type ScreenProps = { journey: Journey; language: Language; text: Messages };

/** The customer's name in the language shown, or in the other one, or the product's if the catalogue gives neither. */
function customerName(page: SignInPage | null, language: Language, text: Messages): string {
  if (!page) return text.productName;
  return page.names[language] || page.names[language === 'ar' ? 'en' : 'ar'] || text.productName;
}

/** The page around every screen: the product, the language switch, and the card. */
export function Page({
  text,
  other,
  onSwitchLanguage,
  children,
}: {
  text: Messages;
  /** The language the switch leads to, in which its label is written. */
  other: Language;
  onSwitchLanguage: () => void;
  children: ReactNode;
}) {
  return (
    <div className="flex min-h-dvh flex-col">
      <header className="flex items-center justify-between gap-4 px-4 py-3 sm:px-8">
        <p className="flex items-center gap-2 text-lg font-bold text-primary">
          <span className="flex size-9 items-center justify-center rounded-lg bg-soft text-on-soft">
            <HeartPulse aria-hidden="true" className="size-5" />
          </span>
          {text.productName}
        </p>
        <Button type="button" variant="ghost" aria-label={text.switchLanguageLabel} onClick={onSwitchLanguage}>
          <span lang={other}>{text.switchLanguage}</span>
        </Button>
      </header>
      <main className="flex flex-1 justify-center px-4 pt-6 pb-12 sm:items-center sm:pt-0">
        <div className="w-full max-w-md">{children}</div>
      </main>
      <footer className="px-4 pb-6 text-center text-sm text-muted">{text.tagline}</footer>
    </div>
  );
}

/** A button that says, while its action runs, that it is running, and cannot be pressed twice. */
function ActionButton({
  pending,
  pendingLabel,
  icon: Icon,
  children,
  ...props
}: {
  pending: boolean;
  pendingLabel: string;
  icon: LucideIcon;
  children: ReactNode;
  variant?: 'default' | 'outline';
  onClick: () => void;
  className?: string;
}) {
  return (
    <Button type="button" size="lg" disabled={pending} aria-busy={pending || undefined} {...props}>
      {pending ? (
        <Loader2 aria-hidden="true" className="animate-spin motion-reduce:animate-none" data-icon="inline-start" />
      ) : (
        <Icon aria-hidden="true" className="rtl:-scale-x-100" data-icon="inline-start" />
      )}
      {pending ? pendingLabel : children}
    </Button>
  );
}

export function LoadingScreen({ text }: { text: Messages }) {
  return (
    <Card>
      <p role="status" className="sr-only">
        {text.loading}
      </p>
      <CardHeader className="gap-3">
        <Skeleton className="h-4 w-24" />
        <Skeleton className="h-8 w-3/4" />
        <Skeleton className="h-4 w-full" />
        <Skeleton className="h-4 w-2/3" />
      </CardHeader>
      <CardContent>
        <Skeleton className="h-12 w-full rounded-lg" />
      </CardContent>
    </Card>
  );
}

const notices: Record<Notice, { variant: 'warning' | 'info' | 'success'; icon: LucideIcon; title: keyof Messages; body: keyof Messages }> = {
  failed: { variant: 'warning', icon: TriangleAlert, title: 'signInFailedTitle', body: 'signInFailedBody' },
  unavailable: { variant: 'warning', icon: CloudOff, title: 'signInUnavailableTitle', body: 'signInUnavailableBody' },
  ended: { variant: 'info', icon: Clock, title: 'sessionEndedTitle', body: 'sessionEndedBody' },
  signedOut: { variant: 'success', icon: CircleCheck, title: 'signedOutTitle', body: 'signedOutBody' },
};

function NoticeAlert({ notice, text }: { notice: Notice; text: Messages }) {
  const { variant, icon: Icon, title, body } = notices[notice];
  return (
    <Alert variant={variant}>
      <Icon aria-hidden="true" />
      <AlertTitle>{text[title] as string}</AlertTitle>
      <AlertDescription>{text[body] as string}</AlertDescription>
    </Alert>
  );
}

export function SignInScreen({ journey, language, text, notice, starting }: ScreenProps & { notice: Notice | null; starting: boolean }) {
  const again = notice !== null && notice !== 'signedOut';
  return (
    <Card>
      <CardHeader className="gap-2">
        {notice && <NoticeAlert notice={notice} text={text} />}
        <p className={cn('text-base text-muted', notice && 'mt-3')}>{text.signInTo}</p>
        <h1 className="text-3xl leading-body font-bold text-ink">{customerName(journey.page, language, text)}</h1>
        <CardDescription>{text.signInHint}</CardDescription>
      </CardHeader>
      <CardContent>
        <ActionButton
          className="w-full"
          icon={LogIn}
          pending={starting}
          pendingLabel={text.openingSignIn}
          onClick={() => journey.startSignIn(language)}
        >
          {again ? text.signInAgain : text.signIn}
        </ActionButton>
      </CardContent>
      <CardFooter className="gap-2 text-sm text-muted">
        <ShieldCheck aria-hidden="true" className="size-4 shrink-0 text-primary" />
        {text.signInFooter}
      </CardFooter>
    </Card>
  );
}

export function SignedInScreen({
  journey,
  language,
  text,
  account,
  signingOut,
  signOutFailed,
}: ScreenProps & { account: string; signingOut: boolean; signOutFailed: boolean }) {
  return (
    <Card>
      <CardHeader className="gap-2">
        <p className="flex items-center gap-1.5 font-medium text-success">
          <CircleCheck aria-hidden="true" className="size-5" />
          {text.signedIn}
        </p>
        <h1 className="text-3xl leading-body font-bold text-ink">{customerName(journey.page, language, text)}</h1>
        <CardDescription>{text.signedInTo(customerName(journey.page, language, text))}</CardDescription>
      </CardHeader>
      <CardContent className="grid gap-4">
        <dl className="grid gap-1 rounded-lg bg-soft px-4 py-3 text-on-soft">
          <dt className="text-sm">{text.account}</dt>
          <dd className="text-start font-medium tabular-nums">
            <bdi dir="ltr">{account}</bdi>
          </dd>
        </dl>
        <p className="flex items-start gap-2 text-sm text-muted">
          <Clock aria-hidden="true" className="mt-1 size-4 shrink-0" />
          {text.sessionLimits}
        </p>
        <p className="text-sm text-muted">{text.nextScreens}</p>
        {signOutFailed && (
          <Alert variant="warning">
            <TriangleAlert aria-hidden="true" />
            <AlertTitle>{text.signOutFailedTitle}</AlertTitle>
            <AlertDescription>{text.signOutFailedBody}</AlertDescription>
          </Alert>
        )}
      </CardContent>
      <CardFooter className="justify-end">
        <ActionButton variant="outline" icon={LogOut} pending={signingOut} pendingLabel={text.signingOut} onClick={() => void journey.signOut()}>
          {text.signOut}
        </ActionButton>
      </CardFooter>
    </Card>
  );
}

/**
 * A screen that says why nothing more can be done here now: an icon and a title in the status's
 * colour, what to do in words, and a way to try again where trying again can help.
 */
function StateScreen({
  icon: Icon,
  tone,
  title,
  body,
  retry,
}: {
  icon: LucideIcon;
  tone: 'warning' | 'info';
  title: string;
  body: string;
  retry?: { label: string; pendingLabel: string; pending: boolean; onClick: () => void };
}) {
  return (
    <Card>
      <CardHeader className="justify-items-start gap-3">
        <span
          className={cn(
            'flex size-12 items-center justify-center rounded-full',
            tone === 'warning' ? 'bg-warning-soft text-warning' : 'bg-info-soft text-info',
          )}
        >
          <Icon aria-hidden="true" className="size-6" />
        </span>
        <h1 className="text-2xl leading-body font-bold text-ink">{title}</h1>
        <CardDescription>{body}</CardDescription>
      </CardHeader>
      {retry && (
        <CardContent>
          <ActionButton className="w-full" icon={RotateCw} pending={retry.pending} pendingLabel={retry.pendingLabel} onClick={retry.onClick}>
            {retry.label}
          </ActionButton>
        </CardContent>
      )}
    </Card>
  );
}

export function RecheckUnavailableScreen({ journey, text, retrying }: ScreenProps & { retrying: boolean }) {
  return (
    <StateScreen
      icon={CloudOff}
      tone="warning"
      title={text.recheckUnavailableTitle}
      body={text.recheckUnavailableBody}
      retry={{ label: text.tryAgain, pendingLabel: text.checking, pending: retrying, onClick: () => void journey.retry() }}
    />
  );
}

export function UnreachableScreen({ journey, text, retrying }: ScreenProps & { retrying: boolean }) {
  return (
    <StateScreen
      icon={WifiOff}
      tone="warning"
      title={text.unreachableTitle}
      body={text.unreachableBody}
      retry={{ label: text.tryAgain, pendingLabel: text.checking, pending: retrying, onClick: () => void journey.retry() }}
    />
  );
}

export function SuspendedScreen({ text }: { text: Messages }) {
  return <StateScreen icon={PauseCircle} tone="warning" title={text.suspendedTitle} body={text.suspendedBody} />;
}

export function UnknownAddressScreen({ text }: { text: Messages }) {
  return <StateScreen icon={MapPinOff} tone="info" title={text.unknownAddressTitle} body={text.unknownAddressBody} />;
}
