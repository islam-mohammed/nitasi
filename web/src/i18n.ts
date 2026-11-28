/**
 * Languages and text direction.
 *
 * Arabic is the default and reads right to left. English reads left to right.
 * Every piece of text shown to a user comes from the message tables below, so a
 * screen can never be released in one language only: a missing key is a type error.
 */

export const languages = ['ar', 'en'] as const;

export type Language = (typeof languages)[number];

export const defaultLanguage: Language = 'ar';

export type Direction = 'rtl' | 'ltr';

export function directionOf(language: Language): Direction {
  return language === 'ar' ? 'rtl' : 'ltr';
}

const arabic = {
  productName: 'نِطاسي',
  tagline: 'نظام معلومات المستشفيات',
  status: 'الهيكل الأساسي للمشروع جاهز. الشاشات السريرية تأتي في الطلبات القادمة.',
  switchLanguage: 'English',
  switchLanguageLabel: 'تغيير اللغة إلى الإنجليزية',
};

export type Messages = typeof arabic;

const english: Messages = {
  productName: 'Nitasi',
  tagline: 'Hospital information system',
  status: 'The project skeleton is in place. Clinical screens arrive in later pull requests.',
  switchLanguage: 'العربية',
  switchLanguageLabel: 'Switch language to Arabic',
};

const messages: Record<Language, Messages> = { ar: arabic, en: english };

export function messagesFor(language: Language): Messages {
  return messages[language];
}

export function otherLanguage(language: Language): Language {
  return language === 'ar' ? 'en' : 'ar';
}
