---
eyebrow: Юридическая информация
effective: Effective 2026-12-22 · Сведения о компании обновлены: 2026-11-16
contents: Contents
---

# Политика конфиденциальности

This policy explains how BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED collects, uses, stores and discloses personal data when you use [[web.host]] and the AI WorkDeck desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then OpenRouter and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- **The desktop application is local-first:** your documents, projects and work history stay on your own machine. They are not uploaded, not retained, and never used to train models.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). It is strictly necessary, so there is no consent banner to click through. No third-party analytics, no advertising, no tracking, and web fonts are self-hosted.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off in settings.
- **Three things leave the country you are in.** Content you send to the AI goes to OpenRouter in the United States. Payments go to Stripe. **Product feedback you choose to send goes to a server we operate in mainland China** — clause 7 explains why and what that means.
- **You can delete your account yourself** from your account page. We delete or anonymise your data within 30 days, except transaction records we are legally required to keep — see clause 8.
- **Your rights** — access, rectification, erasure, portability, restriction, objection, withdrawal of consent — are set out in clause 10. Write to ; we respond within one month. You may also complain to the data protection authority where you live.
- [[web.host]] и www.aiworkdeck.com управляются одной компанией. Инфраструктура, базы данных, учётные записи, пароли, балансы, приобретённые права и ключи учётных записей остаются раздельными и не переносятся между сайтами. Для другого сайта требуется отдельная регистрация; ознакомьтесь с его условиями и политикой конфиденциальности.

## 1. Who we are {#controller}

Оператор персональных данных: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), зарегистрирована в Пекине, Китай. Единый код общественного кредита: 911101053483482356. Юридический адрес: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Контакт: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] и www.aiworkdeck.com управляются одной компанией. Инфраструктура, базы данных, учётные записи, пароли, балансы, приобретённые права и ключи учётных записей остаются раздельными и не переносятся между сайтами. Для другого сайта требуется отдельная регистрация; ознакомьтесь с его условиями и политикой конфиденциальности.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. What we collect, why, and on what legal basis {#collect}

We collect on a "no more than needed" basis. The table sets out each category of personal data, what we use it for, and the legal basis we rely on under the GDPR and equivalent laws.

| Context | Data | Purpose | Legal basis |
| --- | --- | --- | --- |
| Registration | Username, email, password, display name, bio (optional) | Create and identify your account, account recovery, public profile | Performance of a contract (Art. 6(1)(b)) |
| Staying signed in | Session token (in the awd_session cookie) | Maintain your session | Performance of a contract (Art. 6(1)(b)) |
| Password storage | Salted scrypt hash only | Verify your password | Performance of a contract (Art. 6(1)(b)) |
| Payments | Order number, Stripe payment identifier, amount, currency, tax status, country, payment status, timestamps | Take payment, calculate tax, reconcile, handle refunds and chargebacks | Contract (Art. 6(1)(b)) + legal obligation for tax and accounting records (Art. 6(1)(c)) |
| Wallet and transactions | Balance, ledger entries, purchases, entitlements, creator earnings | Accounting, entitlement checks, settlement | Performance of a contract (Art. 6(1)(b)) |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application and Office add-ins | Performance of a contract (Art. 6(1)(b)) |
| AI credit | Ключ среды выполнения, выданный вышестоящим провайдером модели (хранится в зашифрованном виде), лимит квоты и итоги использования | Обеспечение и учёт ваших AI Credits | Исполнение договора (ст. 6(1)(b)) |
| Публикации в Plaza | Отправленный вами Skill или плагин и ваша личность автора | Проверка, публикация, распространение, расчёты | Исполнение договора (ст. 6(1)(b)) |
| Обратная связь по продукту | Написанный вами текст, любой прикреплённый файл или скриншот, версия приложения и идентификатор установки | Диагностика проблемы, её устранение и ответ вам | Ваше согласие, выраженное отправкой отзыва (ст. 6(1)(a)) |
| Телеметрия десктопного приложения | Случайный идентификатор установки (UUID), версия приложения, имена разрешённых событий, ключ последовательности сессии и небольшой набор нечувствительных атрибутов | Измерение активности и использования функций, диагностика сбоев | Ваше согласие (ст. 6(1)(a)); можно отключить в любой момент |
| Журналы сервера | Временная метка, путь запроса, код состояния, IP-адрес, user agent | Обеспечение безопасности сервиса, отражение атак, диагностика неисправностей | Наш законный интерес в обеспечении безопасной работы сервиса (ст. 6(1)(f)) |
| Синхронизация хранилища знаний команды/фирмы (Team Vault) | Заметки Markdown, вложения и имена файлов и папок, которые участники помещают в хранилище команды или фирмы; ID аккаунта автора и время каждой версии; блокировки папок | Синхронизация хранилища между участниками команды, хранение истории версий и возможность отката, применение блокировок папок | Performance of a contract (Art. 6(1)(b)) |
| Панель загрузки команды (необязательно) | По участнику и дню: активные минуты, запуски приложения, обращения к ИИ, вызовы инструментов ИИ, число правок ИИ и вручную, созданные проекты, неназначенные задачи; по проекту: минуты, обращения к ИИ и правки, с названием проекта только если команда делится названиями проектов (иначе анонимный код) | Показывать руководителям команды и фирмы панель загрузки | Performance of a contract (Art. 6(1)(b)) |

> **О телеметрии:** IP-адрес запроса телеметрии используется в памяти только для ограничения частоты запросов и **никогда не записывается в базу данных**. Ничто не фиксирует связь между случайным идентификатором установки и вашей учётной записью, поэтому мы не можем отследить телеметрию до конкретного человека. Отключение телеметрии в настройках полностью её останавливает; больше ничего в продукте не меняется.

Там, где мы опираемся на законные интересы, мы сопоставили этот интерес с вашими правами и заключили, что он их не отменяет; обработка ограничена вопросами безопасности и диагностики сбоев, и вы можете возразить в любой момент согласно пункту 10.

Предоставление данных, помеченных как необходимые для договора, является условием наличия учётной записи: без них мы не можем создать или использовать её. Всё, что основано на согласии, является полностью добровольным.

## 3. Что мы не собираем {#not-collect}

Приведённые ниже положения о документах и AI-разговорах касаются локального использования десктопного приложения. Надстройка для Office/WPS обрабатывает документы и разговоры через наш размещённый бэкенд, как описано в пунктах 6 и 8. В остальном мы активно не собираем следующее:

- Ваши документы, материалы дел или файлы проектов и их содержимое — десктопное приложение работает локально в первую очередь, и они остаются на вашем устройстве;
- Ваши разговоры с ИИ на настольном компьютере — настольное приложение взаимодействует с поставщиком модели напрямую; размещённая обработка и хранение данных для надстройки Office/WPS отдельно описаны в пунктах 6 и 8;
- Специальные категории данных по ст. 9 GDPR: мы не запрашиваем и не хотим получать данные о здоровье, этнической принадлежности, политических взглядах, религии, членстве в профсоюзах, половой жизни или биометрических идентификаторах;
- Государственные идентификаторы, номера платёжных карт (ими занимается Stripe, и мы их никогда не видим), местоположение, контакты, журнал вызовов, сообщения или фотобиблиотеки;
- Ваше поведение вне этого сервиса — мы не используем сторонние SDK для аналитики или рекламы и не покупаем данные о вас у кого-либо.

Мы не используем ваш контент для обучения моделей, не продаём персональные данные и не осуществляем профилирование или автоматизированное принятие решений, имеющее юридические или иные значимые для вас последствия.

## 4. Cookies {#cookies}

Сайт устанавливает один cookie:

| Имя | Назначение | Атрибуты | Срок действия |
| --- | --- | --- | --- |
| awd_session | Поддерживает вашу авторизацию | HttpOnly, SameSite=Lax, Secure | 30 дней |

> **Именно поэтому на сайте нет баннера о cookie.** Согласно директиве ePrivacy согласие требуется для cookie, не являющихся строго необходимыми. Наш cookie строго необходим — он существует только для поддержания вашей авторизации и не может быть отключён, пока вы авторизованы. Мы не используем cookie для аналитики, рекламы или межсайтового отслеживания, поэтому нам не о чём вас спрашивать.

Веб-шрифты встроены в сайт на этапе сборки, поэтому загрузка страницы не отправляет запросы сторонним хостам. Вы можете удалить cookie в своём браузере; эффект будет таким же, как при выходе из аккаунта.

## 5. Как мы используем данные {#use}

- Работа сервиса: идентификация аккаунтов, проверка прав доступа, расчёт платежей, предоставление купленного вами;
- Безопасность: выявление аномальных входов и злоупотреблений, ограничение частоты запросов, защита от атак, диагностика сбоев;
- Улучшение продукта: агрегированная статистика анонимной телеметрии, показывающая, какие функции используются и где пользователи прекращают работу;
- Обработка ваших отзывов: чтение отправленного вами, воспроизведение проблемы, её исправление и ответ вам;
- Юридические обязательства: ведение налоговой и бухгалтерской отчётности, требуемой законом;
- Коммуникация с вами: изменения в сервисе, инциденты безопасности, изменения условий.

Мы не используем данные ни для чего другого. Если когда-либо возникнет такая необходимость, мы отдельно запросим ваше согласие. Мы не используем персональные данные для таргетированной рекламы или дифференцированного ценообразования и не отправляем маркетинговые письма без вашего запроса.

## 6. Раскрытие данных и третьи стороны {#third-parties}

> **Recipients of add-in AI requests.** Official add-in requests reach the AI WorkDeck cloud backend, then **OpenRouter**, then the inference provider serving the selected model. Available model developers include DeepSeek, Z.ai, Moonshot AI, Alibaba/Qwen, Anthropic, Google, OpenAI and xAI. A model's developer and its inference host can differ depending on routing. Requests include the current question, necessary conversation history, the current document and references the user selects. OpenRouter and each inference provider have their own retention, training and processing-location policies; our transient processing rule does not promise third-party zero retention. See the OpenRouter provider list (https://openrouter.ai/providers/) and OpenRouter privacy policy (https://openrouter.ai/privacy/).

We do not provide your personal data to third parties except as follows. Each of these acts as our processor or as an independent controller for its own purposes, under its own published terms.

| Получатель | Data | Purpose | Location |
| --- | --- | --- | --- |
| Stripe, Inc. and Stripe Payments Europe, Ltd. | Order number, amount, currency, item description, your billing country and any tax registration number you enter; card details go to Stripe directly and never reach us | Take payment, calculate and collect tax, handle refunds and chargebacks | Ireland and United States |
| OpenRouter, Inc. | Content you send to the AI; the quota key issued for you | Route model calls, meter usage | United States |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud (Singapore) Private Limited | Server and network-level technical data for this site | Hosting and network for this site | Singapore |
| Our feedback inbox | Only the feedback you actively choose to send, with anything you attach to it | Diagnose and fix the problem you reported | Mainland China — see clause 7 |

> **Where AI content actually goes deserves a note.** The direct desktop connection described below does not apply to the Office/WPS add-in, which uses the hosted route set out in this clause. When you use the platform AI channel in the desktop application, your content goes **directly** from your machine to OpenRouter and never passes through our servers — we only issue the quota key and cannot see your conversations. When you use the website's "AI-assisted Skill drafting", the brief you type is relayed to OpenRouter by our server. Either way, the content leaves the country you are in. When the international site issues your platform AI key and model list, it looks up your country or region from your IP address in a database kept on our own server, to decide which models are available in your region; the lookup is not sent to any third party, neither your IP address nor the result is stored, and the code is cached only on your device for up to 24 hours.

**Проверка обновлений приложения.** После выбора сайта настольное приложение периодически загружает подписанный манифест обновлений, а при наличии новой версии — соответствующий пакет обновления или установщик. Всё загруженное перед использованием проверяется по встроенному в приложение открытому ключу и хешам из манифеста. Эти запросы только получают файлы: данные документов, проектов и учётной записи не передаются, а сервер видит ваш IP-адрес и время запроса. Используемые хосты: наш источник обновлений www.aiworkdeck.com (путь /update/desktop/) и загрузки GitHub Release с github.com (для выдачи файла GitHub перенаправляет на собственный хост файлового хранилища). Китайский сайт сначала обращается к нашему источнику обновлений, затем к GitHub; международный сайт сначала обращается к GitHub и, **если GitHub недоступен (например, в сети материкового Китая), переключается на наш источник обновлений**, где размещены те же подписанные файлы. Чистые сборки (clean builds) используют только источник обновлений, заданный в установщике, а изолированные экземпляры (например, с заданной переменной AWD_HOME) не проверяют обновления.

**Мобильный ящик постоянных поручений (передача в реальном времени только в памяти, без хранения в облаке).** Когда вы просматриваете записи постоянных поручений на мобильном устройстве или действуете по ним, запросы передаются в памяти через наш существующий облачный бэкенд надстройки (addin.aiworkdeck.com / addin.workdeck.ai) на ваш настольный клиент, находящийся в сети; он возвращает сводку отчёта и применяет ваше решение локально; ничего не сохраняется в облачной базе данных, на диске или в журналах.

**Общение с помощниками и просмотр постоянных поручений с телефона (передача в реальном времени, без хранения в облаке).** Когда вы просматриваете на телефоне своих помощников и статус постоянных поручений или общаетесь с помощником, ваши сообщения, ответы помощника, а также названия, содержание, названия дел, ход выполнения и расходы помощников и постоянных поручений и имя обрабатываемого файла передаются через наше облако в реальном времени между вашим телефоном и вашим компьютером, который в данный момент находится в сети. Диалог обрабатывается вашим компьютером и сохраняется на нём; облако передаёт его только в памяти и не записывает в базу данных, не сохраняет на диске и не ведёт журнал его содержимого. Когда ваш компьютер не в сети, телефон лишь сообщает, что он не в сети.

Профиль и воспоминания помощника сохраняются только на вашем компьютере. Когда вы общаетесь с этим помощником или он выполняет постоянное поручение, они передаются как контекст выбранной вами ИИ-модели.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

Оператор сервиса и персональных данных находится в материковом Китае; международный сервис размещён в Сингапуре и использует поставщиков из других стран. Если вы находитесь в ЕЭЗ, Великобритании или другой стране с правилами передачи данных, ваши данные передаются за её пределы в следующих случаях:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | Материковый Китай (оператор); Сингапур (хостинг) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Файлы обновлений приложения, если GitHub недоступен | Материковый Китай (наш сервер в Пекине, www.aiworkdeck.com) | Необходимо для используемой вами функции обновления; сервер видит только ваш IP-адрес и время запроса |
| Product feedback you choose to send | Mainland China (our own server) | Your explicit consent, given by sending the feedback (Art. 49(1)(a) GDPR) |

> **Feedback you send reaches a server in mainland China. We want you to know that before you press send.** The feedback inbox is a machine we operate in Beijing, shared with our China service. Chinese law gives state authorities powers to compel access to data held there that are broader than those in the EEA, the UK or Hong Kong, and no contractual safeguard we could offer would change that. We therefore treat feedback as consent-based and entirely optional: the product works exactly the same if you never send any. **Do not paste client material, case details or anything confidential into a feedback message.** If you want to report a problem without that transfer, email us instead and say so.

> **AI content can stay in your own region — or on your own machine.** The desktop application lets you configure your own model provider instead of the platform channel, including providers in your own country and models running fully locally. Once you do, AI content no longer passes through OpenRouter. Installer downloads from this site are currently served only by GitHub, which cannot be avoided. When GitHub cannot be reached, the desktop app's update files come from our Beijing server www.aiworkdeck.com, which sees only your IP address and the time of the request.

Where a transfer rests on your consent, you can withdraw it at any time — stop sending feedback, or switch the AI channel — and we stop the corresponding transfer. Withdrawal does not affect the lawfulness of what happened before it. You can ask us for a copy of the relevant transfer safeguards by email.

## 8. Как долго мы её храним {#retention}

> **Хранение документов и переписки в надстройке.** Встроенное содержимое документов и необработанные аргументы/результаты инструментов используются только в рамках текущего запроса и временных кэшей памяти; они не сохраняются в очереди запросов и в истории переписки. Надстройка не создаёт автоматически долговременных сводок переписки. Тела запросов в очереди удаляются не позднее чем через 30 минут и могут быть вытеснены раньше или потеряны при перезапуске; в этом случае потребуется новая загрузка документа. Сообщения пользователя, ответы AI и рассуждения остаются в истории переписки **до тех пор, пока пользователь не удалит переписку, без отдельного автоматического срока удаления**. Это касается и текста документов, вставленного пользователем или процитированного AI. Удаление переписки также удаляет запросы из очереди и производные сводки и очищает кэши документов; записи об использовании для биллинга сохраняются. Копии, уже перенесённые в настольный проект, подчиняются правилам этого проекта и не удаляются удалённо при удалении облачной переписки. В более ранних версиях встроенные тела хранились в очереди, а выдержки из инструментов и сводки — в хранилище переписок. Это обновление удаляет исторические встроенные тела из активной очереди запросов. Оно также удаляет необработанные выдержки инструментов и производные сводки из переписок, которые всё ещё можно идентифицировать как переписки надстройки Office/WPS по записям об источнике запросов. Исторические переписки без таких записей об источнике невозможно надёжно классифицировать, и они не охватываются этой очисткой, специфичной для Office. Операционные резервные копии и материалы, уже переданные третьим лицам, рассматриваются отдельно; это не обещание ретроспективного удаления каждой копии.

| Категория | Срок хранения |
| --- | --- |
| Данные учётной записи | Пока существует учётная запись; удаление или анонимизация в течение 30 дней после её закрытия |
| Сессионные токены | 30 дней, затем удаляются автоматически |
| Хэши ключей учётной записи | Удаляются при отзыве или закрытии учётной записи |
| Заказы, записи реестра, налоговые и платёжные документы | Не менее 7 лет после окончания соответствующего финансового года, либо дольше, если того требует применимое право. Закрытие учётной записи не сокращает этот срок; записи хранятся с ограниченным доступом только для бухгалтерского учёта. |
| Публикации на Plaza | Удаляются в течение 90 дней после снятия с публикации; уже распространённые копии не затрагиваются |
| Отзывы о продукте | 24 месяца, либо до закрытия указанной проблемы и отправки вам ответа, в зависимости от того, что позже; удаляются по запросу в любое время |
| Анонимная телеметрия | 24 месяца, затем удаляются по мере ротации |
| Серверные журналы | 90 дней |
| Синхронизация хранилища знаний команды/фирмы (Team Vault) | Хранится, пока существует команда или фирма; удалённые файлы и прежние версии сохраняются в истории для восстановления; содержимое, написанное участником, остаётся в хранилище команды после его ухода. Чтобы удалить всё хранилище команды или фирмы, свяжитесь с нами. Содержимое хранилища передаётся моделям ИИ только когда участник использует функцию ИИ, которая его читает (например, память команды в чате с ИИ); мы не используем его для обучения моделей |
| Панель загрузки команды (необязательно) | Ничего не принимается, пока администратор фирмы (для команды вне фирмы — администратор команды) не включит панель; после включения настольные приложения могут отправить данные до 30 последних дней. Выключение скрывает данные, но сохраняет их. Хранятся, пока существует команда; команда, перешедшая в другую фирму, забирает свою историю, и её могут видеть администраторы головной команды этой фирмы. Когда участник удаляет свой аккаунт, его данные сразу обезличиваются, и у команды остаются только анонимные итоги; удалить их можно также по запросу к нам |

> **При удалении.** Вы можете закрыть свою учётную запись самостоятельно на странице аккаунта. В течение 30 дней мы удаляем ваш профиль, учётные данные, хэши ключей учётной записи и сессионные данные, а также анонимизируем всё остальное, на что не распространяется приведённое выше правило хранения. Что остаётся — это финансовая отчётность: записи о заказах и реестре, сокращённые до идентификатора транзакции, суммы, налоговых данных и дат, необходимых для выполнения налогового и корпоративного законодательства. Эту часть мы не вправе удалять по запросу, и ни один поставщик в таком положении не может честно обещать иное.

**История проектов в облачной резервной копии.** Если отключить историю версий проекта (удалив его историю) или удалить проект, копии истории этого проекта также удаляются из облачной резервной копии (если устройство не в сети — при следующем подключении); копии в наших зашифрованных серверных резервных копиях хранятся не более 28 дней.

По истечении этих сроков мы удаляем или анонимизируем данные. Если закон требует более длительного хранения, действует закон.

## 9. Как мы её защищаем {#security}

- При передаче: HTTPS принудительно используется на всём сайте;
- Пароли: хранятся в виде хэшей scrypt с солью — мы не можем восстановить исходный пароль;
- Ключи учётной записи: хранятся только хэш и префикс; открытый текст показывается вам один раз при создании и после этого нигде не существует в наших системах;
- Payment card data: never touches our servers — it goes from your browser to Stripe;
- Model keys: stored encrypted;
- Access control: production access is limited to those who need it;
- Durability: financial data is written transactionally and backed up regularly.

No system is perfectly secure. If a personal data breach occurs that is likely to result in a risk to your rights and freedoms, we will notify the competent supervisory authority without undue delay and, where the risk is high, tell you directly.

## 10. Your rights {#rights}

If the GDPR, the UK GDPR or a comparable law applies to you, you have the following rights over the personal data we hold about you. We honour them for everyone, wherever you are.

- **Access** — find out whether we process data about you, what and why, and obtain a copy (Art. 15);
- **Rectification** — have inaccurate or incomplete data corrected; you can also edit your account details yourself (Art. 16);
- **Erasure** — have your data deleted where the purpose is fulfilled, you withdraw consent, you successfully object, or we have processed unlawfully. You can trigger this yourself by closing your account; the limits are in clause 8 (Art. 17);
- **Portability** — receive the data you gave us in a structured, commonly used, machine-readable format, and have it sent to another controller where technically feasible (Art. 20);
- **Restriction** — have processing paused while a dispute about accuracy or lawfulness is resolved (Art. 18);
- **Objection** — object to processing based on our legitimate interests, including the security logging described in clause 2 (Art. 21);
- **Withdraw consent** — for anything based on consent, such as telemetry and feedback, at any time and without giving a reason (Art. 7(3));
- **Not be subject to automated decision-making** — we do not carry out any that produces legal or similarly significant effects (Art. 22);
- **Complain to a supervisory authority** — see clause 13.

How to exercise them: edit your details, revoke account keys, switch telemetry off, and close your account yourself from your account page. For anything else, write to  saying which account you mean and what you want. We may ask you to verify your identity, and we will not ask for more identifying data than necessary to do so.

> **We respond within one month.** If a request is complex or you have made several, we may extend by up to two further months, and we will tell you within the first month why. Exercising these rights is free; we only charge, or decline, where a request is manifestly unfounded or excessive, and we explain our reasoning if that ever happens.

## 11. Children {#minors}

The Service is aimed at professionals and is not offered to anyone under 18. We do not knowingly collect personal data from children. If we learn that we hold data about a child, we delete it promptly.

A parent or guardian who becomes aware of such a case can reach us at  and we will act on it without delay.

## 12. Changes to this policy {#changes}

We may revise this policy. For substantive changes — new purposes, new categories of data, new recipients or new transfer destinations — we will notify you by website announcement and by email at least 30 days before they take effect, and we will seek fresh consent where the law requires it.

The effective date at the top of this page always reflects the current version. Earlier versions are available on request by email.

## 13. Contact and complaints {#contact}

По любым вопросам, запросам или жалобам, связанным с настоящей политикой или обработкой нами ваших персональных данных, пишите на . Мы отвечаем в течение одного месяца.

Сначала сообщите об этом нам — в большинстве случаев решить вопрос напрямую быстрее. Однако вы не обязаны это делать и никогда не теряете право обратиться в другое место:

- Если вы находитесь в ЕЭЗ, вы можете подать жалобу в орган по защите данных страны, в которой проживаете, работаете или в которой предположительно произошло нарушение;
- Если вы находитесь в Великобритании, в Управление комиссара по информации (Information Commissioner's Office);
- Если вы находитесь в Гонконге, в Управление комиссара по вопросам защиты персональных данных;
- В других странах — в орган, осуществляющий надзор за защитой данных в стране вашего проживания.

Вы также можете обратиться за судебной защитой или использовать порядок разрешения споров, установленный в Условиях предоставления услуг.
