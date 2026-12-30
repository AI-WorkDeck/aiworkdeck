# aiworkdeck: the default brand

Today's values, read on 2026-12-22 from aiworkdeck `61ff923b3` with PR #2501 (marketplace keys from `57463826b`), aiworkdeck-website `e40ec0f` and
aiworkdeck-mobile `be050b2`. Until a reader has moved here, its old source file still decides, and both must hold the
same value.

Not here yet:

- `templates/email/`: the emails are built in code (website `lib/mail-auth.ts` and others, backend `service/mail/`).
- `store/`: "what's new" texts. They are written for every release and are in `release-notes/` of aiworkdeck-mobile. The
  links, categories and, without `copyright.txt`, the copyright line are made from `brand.json`.

`legal/intl/` has the texts of 2026-12-26 in Chinese and English only. The other 18 translations belonged to the texts
before them and were taken out: until new ones are checked, those languages get English, and Traditional Chinese gets
Chinese, as on the website since then.

Kept as they are although they look wrong, because the default brand must not change:

- `ids.ios.teamId` and `messaging.sms.signName` belong to 北京京微资易科技有限公司, not to the company in `company`.
- `sites.cn.filing.icp` is registered to the earlier entity.
- `ids.desktop.packageName` (`aiworkdeck-desktop`) decides the folder that holds the sign-in of existing users.
