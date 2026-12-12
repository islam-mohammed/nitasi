/**
 * Languages and text direction.
 *
 * Arabic is the default and reads right to left. English reads left to right.
 * Every piece of text shown to a user comes from the message tables below, so a
 * screen can never be released in one language only: a missing key is a type error.
 * A message that names something, such as the customer, is a function of that name.
 */

export const languages = ['ar', 'en'] as const;

export type Language = (typeof languages)[number];

export const defaultLanguage: Language = 'ar';

export type Direction = 'rtl' | 'ltr';

export function directionOf(language: Language): Direction {
  return language === 'ar' ? 'rtl' : 'ltr';
}

export function isLanguage(value: unknown): value is Language {
  return typeof value === 'string' && (languages as readonly string[]).includes(value);
}

const arabic = {
  productName: 'نِطاسي',
  tagline: 'نظام معلومات المستشفيات',
  switchLanguage: 'English',
  switchLanguageLabel: 'تغيير اللغة إلى الإنجليزية',

  loading: 'جارٍ التحميل…',

  // Before sign-in.
  signInTo: 'تسجيل الدخول إلى',
  signInHint: 'ستُسجّل الدخول من صفحة الدخول الآمنة الخاصة بجهتك، بكلمة المرور ثم بعامل التحقق الثاني.',
  signIn: 'تسجيل الدخول',
  signInAgain: 'تسجيل الدخول مرة أخرى',
  openingSignIn: 'جارٍ فتح صفحة الدخول…',
  signInFooter: 'لا يرى نِطاسي كلمة مرورك أبدًا.',

  // What the sign-in page says on the way back.
  signInFailedTitle: 'لم يكتمل تسجيل الدخول',
  signInFailedBody: 'حاول مرة أخرى. إن تكرر ذلك، فتواصل مع مسؤول النظام في جهتك.',
  signInUnavailableTitle: 'تعذّر الوصول إلى خدمة الدخول الآن',
  signInUnavailableBody: 'حاول مرة أخرى بعد بضع دقائق.',
  sessionEndedTitle: 'انتهت جلستك',
  sessionEndedBody:
    'حفاظًا على سلامة المرضى وبياناتهم، تنتهي الجلسة بعد 30 دقيقة دون استخدام، أو بعد 12 ساعة من تسجيل الدخول. سجّل الدخول للمتابعة.',
  signedOutTitle: 'سجّلت الخروج',
  signedOutBody: 'يمكنك إغلاق هذه الصفحة، أو تسجيل الدخول مرة أخرى.',

  // Signed in.
  signedIn: 'تم تسجيل الدخول',
  signedInTo: (customer: string) => `أنت الآن في ${customer}`,
  account: 'رقم الحساب',
  sessionLimits: 'تنتهي جلستك بعد 30 دقيقة دون استخدام، أو بعد 12 ساعة من تسجيل الدخول.',
  nextScreens: 'الشاشات السريرية تأتي في المهام القادمة.',
  signOut: 'تسجيل الخروج',
  signingOut: 'جارٍ تسجيل الخروج…',
  signOutFailedTitle: 'لم يكتمل تسجيل الخروج',
  signOutFailedBody: 'ما زلت مسجّل الدخول. حاول مرة أخرى.',

  // The session was kept, but its check could not be made.
  recheckUnavailableTitle: 'تعذّر الوصول إلى خدمة الدخول الآن',
  recheckUnavailableBody: 'جلستك محفوظة. حاول مرة أخرى بعد قليل.',

  // A customer whose access is paused.
  suspendedTitle: 'الوصول إلى نِطاسي من هذا العنوان متوقف',
  suspendedBody: 'أوقِف وصول جهتك مؤقتًا. تواصل مع مسؤول النظام في جهتك.',

  // An address that leads to no customer.
  unknownAddressTitle: 'لا توجد جهة تستخدم نِطاسي على هذا العنوان',
  unknownAddressBody: 'تحقّق من العنوان الذي كتبته، أو استخدم الرابط الذي أعطتك إياه جهتك.',

  // The core could not be reached at all.
  unreachableTitle: 'تعذّر الوصول إلى نِطاسي',
  unreachableBody: 'تحقّق من اتصالك بالشبكة، أو حاول مرة أخرى بعد بضع دقائق.',
  tryAgain: 'حاول مرة أخرى',
  checking: 'جارٍ التحقق…',
};

export type Messages = typeof arabic;

const english: Messages = {
  productName: 'Nitasi',
  tagline: 'Hospital information system',
  switchLanguage: 'العربية',
  switchLanguageLabel: 'Switch language to Arabic',

  loading: 'Loading…',

  signInTo: 'Sign in to',
  signInHint: "You will sign in on your organisation's own secure page, with your password and then a second factor.",
  signIn: 'Sign in',
  signInAgain: 'Sign in again',
  openingSignIn: 'Opening the sign-in page…',
  signInFooter: 'Nitasi never sees your password.',

  signInFailedTitle: 'Sign-in did not complete',
  signInFailedBody: 'Please try again. If it keeps happening, contact your administrator.',
  signInUnavailableTitle: 'Sign-in cannot be reached right now',
  signInUnavailableBody: 'Please try again in a few minutes.',
  sessionEndedTitle: 'Your session ended',
  sessionEndedBody:
    "To keep patients and their records safe, a session ends after 30 minutes without use, or 12 hours after sign-in. Sign in to continue.",
  signedOutTitle: 'You signed out',
  signedOutBody: 'You can close this page, or sign in again.',

  signedIn: 'Signed in',
  signedInTo: (customer: string) => `You are in ${customer}`,
  account: 'Account number',
  sessionLimits: 'Your session ends after 30 minutes without use, or 12 hours after you signed in.',
  nextScreens: 'Clinical screens arrive with the next tasks.',
  signOut: 'Sign out',
  signingOut: 'Signing out…',
  signOutFailedTitle: 'Sign-out did not complete',
  signOutFailedBody: 'You are still signed in. Please try again.',

  recheckUnavailableTitle: 'Sign-in cannot be reached right now',
  recheckUnavailableBody: 'Your session is kept. Please try again in a moment.',

  suspendedTitle: 'Nitasi is paused at this address',
  suspendedBody: "Your organisation's access has been paused. Please contact your administrator.",

  unknownAddressTitle: 'No organisation uses Nitasi at this address',
  unknownAddressBody: 'Check the address you typed, or use the link your organisation gave you.',

  unreachableTitle: 'Nitasi cannot be reached',
  unreachableBody: 'Check your network connection, or try again in a few minutes.',
  tryAgain: 'Try again',
  checking: 'Checking…',
};

const messages: Record<Language, Messages> = { ar: arabic, en: english };

export function messagesFor(language: Language): Messages {
  return messages[language];
}

export function otherLanguage(language: Language): Language {
  return language === 'ar' ? 'en' : 'ar';
}
