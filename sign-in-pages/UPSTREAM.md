# Offering the change back to Zitadel

**Not yet sent.** Posting on Zitadel's repository is public and speaks for the owner, so it waits
for the owner. Checked on 2 December 2026:

- [zitadel/zitadel#12654](https://github.com/zitadel/zitadel/pull/12654), open since 27 August, one
  file: `<html lang dir>` from the locale, and an Arabic font. It does not touch the layout's
  physical classes, so a page still lays out half left to right.
- [zitadel/zitadel#12081](https://github.com/zitadel/zitadel/pull/12081), open since 18 April,
  "Arabic rtl support", 176 files. Large, and not moving.

Our patch also holds changes that are Nitasi's own and are not offered: the password meter, the
notices' look, the two logos and the colour variables. The layout part (below) is the one to offer.

Our patch contains what #12654 does (without the font) and the rest. The way to offer it is a second,
small pull request that builds on #12654, or a comment there, so that the same people review one
change. This is the text for it.

---

**Title:** fix(login): lay out right-to-left pages right to left

**Which Problems Are Solved**

With `dir="rtl"` on `<html>` (#12654), the sign-in pages still use physical Tailwind classes, so
spacing, alignment and positioning stay left to right: the "back" button sits on the wrong side,
icons touch the text they should be spaced from, the language and theme switches stay at the right
edge, and names, codes and addresses typed in a right-to-left page are laid out right to left, so
punctuation and the order of an email address or a code move around.

**How the Problems Are Solved**

- `ml-`, `mr-`, `pl-`, `pr-`, `left-`, `right-` and `text-left` become their logical twins
  (`ms-`, `me-`, `ps-`, `pe-`, `start-`, `end-`, `text-start`). In a left-to-right page nothing
  changes. `space-x-*` has no logical form in Tailwind, so it gets `rtl:space-x-reverse`.
- Text fields are laid out left to right and sit at the reading start of the line in a
  right-to-left page, so that an email address, a code or a password reads as written. The
  signed-in name, the authenticator URI and the address bar carry `dir="ltr"`.
- The arrow of the external link is turned in a right-to-left page.

42 files, one word each; no logic changes. Test files are not touched.

**Additional Context**

Checked against v4.21.0 with `Accept-Language: ar` (`dir="rtl"`) and `en` (`dir="ltr"`), through a
reverse proxy. The patch is `nitasi.patch` in this folder.

---

Whoever posts it should read `nitasi.patch` again first, and adapt it to what #12654 has by
then (it may have merged).
