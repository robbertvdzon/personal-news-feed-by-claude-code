# Personal News Feed — Backend Functionele Specificatie

> **Doel van dit document:** Een volledige black-box beschrijving van het gedrag van de backend — wat de app doet, niet hoe het gebouwd is. Voor architectuur, patterns, monitoring en testing: zie [`backend-technical-spec.md`](./backend-technical-spec.md).

---

## 1. Overzicht

De backend is een **persoonlijke nieuwsfeed-service** die:
- RSS-feeds ophaalt en met AI samenvat en categoriseert
- Artikelen selecteert voor een persoonlijke feed op basis van gebruikersinteresses
- Ad-hoc zoekverzoeken verwerkt op basis van een opgegeven onderwerp
- Dagelijks een AI-samenvatting genereert van alle nieuwsitems
- Podcasts genereert (script + audio) op basis van recente nieuwsartikelen
- Multi-user: elke gebruiker heeft volledig eigen data en instellingen

**Stack:** REST API + WebSocket, PostgreSQL (Neon) met Flyway-migraties, JWT authenticatie, asynchrone achtergrondverwerking. Voor de technische invulling hiervan: zie [`backend-technical-spec.md`](./backend-technical-spec.md).

---

## 2. Dataopslag

### Persistentie
Alle data wordt opgeslagen in een **PostgreSQL**-database (gehost bij **Neon**,
cloud). Het schema wordt bij elke start beheerd via **Flyway**-migraties in
`src/main/resources/db/migration/` (`V1__init.sql` t/m de hoogste `V{n}`). De
JDBC-URL komt binnen via `PNF_DATABASE_URL` (intern ook gemapt op
`SPRING_DATASOURCE_URL`).

Belangrijkste tabellen:
```
users                 # alle gebruikersaccounts (bcrypt)
rss_feeds             # geconfigureerde RSS-feed URLs per gebruiker
rss_items             # ruwe + verwerkte RSS-artikelen
feed_items            # gecureerde feed-items
news_requests         # verzoeken (ad-hoc + dagelijkse updates)
category_settings     # categorie-instellingen per gebruiker
topic_history         # onderwerp-geschiedenis per gebruiker
podcasts              # podcast-metadata + audio (BYTEA)
podcast_feeds         # podcast-feed URLs
podcast_episodes      # podcast-source ingest/transcriptie
external_calls        # audit-/kostenlog van externe API-calls
shedlock              # scheduler-lock
flyway_schema_history # Flyway-migratiehistorie
```

Podcast-audio (MP3) wordt opgeslagen in de Postgres-tabel `podcasts`
(kolom `audio_bytes BYTEA`), níet op het filesystem. Reden: op de
OpenShift PVC kan de pod-user `/data/users` soms niet aanmaken
(`AccessDeniedException` uit `Files.createDirectories`), waardoor de
audio-render-stap faalde. Door audio in de DB te zetten verdwijnt die
dependency en gaat de audio mee in de DB-backup.

Het pad `app.data-dir` (standaard `./data`) wordt alleen nog gebruikt voor het
JSONL-audit-logbestand van externe calls (`external_calls.jsonl`) en runtime-/
cleanup-paden — niet als primaire dataopslag.

Het enige overgebleven cleanup-pad is `<data-dir>/users/<gebruikersnaam>/audio`, dat
`DELETE /api/admin/users/{username}` recursief opruimt. Omdat de gebruikersnaam daar een
padsegment vormt, gebeurt dat alleen als het genormaliseerde doelpad aantoonbaar ónder
`<data-dir>/users/` valt; valt het erbuiten (een oud account met een `..` of een `/` in de
naam), dan wordt er niets verwijderd en volgt alleen een `WARN`-logregel — het account zelf
wordt wél gewoon verwijderd. Voor een normale gebruiker bestaat die map sinds de overstap
naar `audio_bytes` in de regel niet meer, en dan is de opruiming een no-op. Zie §3 voor de
allowlist op de gebruikersnaam die dit aan de voorkant afvangt (SF-2207).

### Concurrency
- Alle achtergrondtaken zijn asynchroon (`@Async`).
- Per-gebruiker vergrendeling voorkomt dat dezelfde gebruiker meerdere RSS-verwerkingen tegelijk uitvoert.
- Maximaal 3 gelijktijdige OpenAI API-aanroepen (semaphore).

---

## 3. Authenticatie

**Mechanisme:** JWT Bearer token (HS256), geldig 30 dagen. Alle endpoints vereisen een geldig token in de `Authorization: Bearer {token}` header, behalve de vijf publieke paden die `SecurityConfig` op `permitAll` zet: `/api/auth/**`, `/api/version`, `/api/shared/**`, `/ws/**` en `/actuator/**`. Diezelfde vijf staan sinds SF-2130 ook in de inleidende `description` van `openapi.yaml` — die noemde er drie. `permitAll` betekent daarbij niet in alle gevallen "onbeschermd": `/ws/**` staat er alleen op omdat de servlet-securityketen een WebSocket-handshake niet kan afhandelen, en authenticeert sinds SF-2165 zelf via een handshake-interceptor (zie §5).

**Rollen:** een gebruiker heeft precies één rol met als waarde `user` of `admin` (`User.ROLE_USER` / `User.ROLE_ADMIN`; let op: dat zijn de namen van de Kotlin-constanten, de wáárdes zijn de kleine-letter-strings). De rol wordt gezet bij registratie — de eerste gebruiker die zich registreert terwijl er nog geen admin bestaat wordt automatisch admin, daarna is elke registratie `user` — of later via `PUT /api/admin/users/{username}/role`, dat elke andere waarde dan `user`/`admin` weigert met een `400`. Een admin kan zichzelf niet buitenspel zetten: zijn eigen rol terugzetten naar `user` geeft `400` ("Je kunt je eigen admin-rol niet verwijderen") en `DELETE /api/admin/users/{username}` op het eigen account ook ("Je kunt jezelf niet verwijderen") — beide meldingen komen letterlijk in de app terecht en staan sinds SF-2179 ook in `openapi.yaml`. `/api/admin/**` is admin-only via `hasRole("ADMIN")`; dat is de Spring-Security-autoriteitsnaam (`ROLE_` + rol in hoofdletters) en niet de waarde die de API in- of uitgaat. Zowel `POST /api/auth/register` als `POST /api/auth/login` geven de rol mee in de response (`AuthResponse.role`, sinds SF-2130 ook in het contract), zodat de client het admin-onderscheid kan maken zonder het JWT te parsen; de rol zit óók in het token, dus na een rolwijziging werkt een oud token door tot de gebruiker opnieuw inlogt.

**Uitzondering — audio endpoint:** `GET /api/podcasts/{id}/audio` accepteert het JWT token ook als query-parameter `?token=...`. Dit is nodig omdat browser mediaplayers en Flutter's `AudioPlayer` geen `Authorization` header kunnen meesturen bij het streamen van audio. De JWT-filter moet deze query-parameter herkennen en als geldig authenticatiemiddel beschouwen.

**Wachtwoord:** BCrypt gehasht. Minimale lengte: 4 tekens — afgedwongen op alle drie de plekken waar een wachtwoord binnenkomt (`POST /api/auth/register`, `PUT /api/account/password` en de admin-reset `PUT /api/admin/users/{username}/password`), telkens met een `400`. Sinds SF-2186 staat die grens ook als `minLength: 4` in `openapi.yaml`, op alle drie de request-schema's (`AuthRequest.password`, `ChangePasswordRequest.newPassword`, `ResetPasswordRequest.newPassword`) — niet op `currentPassword`, want dat veld wordt nergens op lengte gecontroleerd.

**Gebruikersnaam:** bij registratie (`POST /api/auth/register`) moet de gebruikersnaam voldoen aan de allowlist `^[A-Za-z0-9._-]{3,64}$` — 3 tot 64 tekens, uitsluitend letters, cijfers, `.`, `_` en `-`. Elke andere vorm (leeg, te kort, te lang, met een `/`, met een `\`, met een spatie, met een null-byte of met een regeleinde) geeft een `400`. Een naam als `a..b` wordt wél geaccepteerd — de punt zit in de tekenset — maar kan zonder `/` of `\` nooit een eigen padsegment worden. De regel wordt afgedwongen in `AuthServiceImpl.register`, ná de wachtwoordcontrole en vóór de duplicaatcontrole, zodat een ongeldige naam altijd `400` geeft en nooit `409`. Reden: de naam wordt als padsegment gebruikt onder `app.data-dir` (pad-veiligheid) en komt in logregels terecht (logvervalsing via een regeleinde). `POST /api/auth/login` en `PUT /api/account/password` controleren de naam bewust níét, zodat bestaande accounts met een afwijkende naam kunnen blijven inloggen; als vangnet voor juist die accounts weigert `AdminServiceImpl.deleteAudioDir` elk opruimpad dat niet onder `<data-dir>/users/` valt. Dezelfde grenzen staan als `pattern`/`minLength`/`maxLength` op `AuthRequest.username` in `openapi.yaml`.

**Wachtwoord wijzigen (`PUT /api/account/password`):** dit is het enige endpoint dat het *huidige* wachtwoord meevraagt. Klopt `currentPassword` niet, dan volgt een **401** met de gebruikerszichtbare melding "Huidig wachtwoord klopt niet" — een bedrijfsmatige 401, niet een authenticatiefout: de gebruiker is ingelogd en zijn token is geldig. Dezelfde 401 (met "Invalid credentials") volgt als de gebruiker uit het token niet meer bestaat, bijvoorbeeld omdat het account elders is verwijderd terwijl het token nog niet verlopen was. De lengtecontrole op het nieuwe wachtwoord gaat vóór de wachtwoordcontrole, dus een nieuw wachtwoord van minder dan 4 tekens geeft `400` ook als `currentPassword` fout is. Beide 401-bronnen staan sinds SF-2186 in `openapi.yaml`; de generieke 401 van een ontbrekend of ongeldig token is geen onderdeel van deze operatie maar van het globale `security`-blok.

**CORS:** Alle origins toegestaan, methoden: GET, POST, PUT, DELETE, OPTIONS.

**Sessies:** Stateless (geen server-side sessies).

---

## 4. Data Modellen

De volledige datamodellen voor de REST API (velden, types, validaties) staan gedefinieerd in **[`openapi.yaml`](./openapi.yaml)** onder `components/schemas`. Dit zijn: `RssItem`, `FeedItem`, `NewsRequest`, `CategoryResult`, `Podcast`, `CategorySettings`, `RssFeedsSettings` en alle bijbehorende enums.

Hieronder staan alleen de **interne modellen** die niet via de API worden blootgesteld.

---

### User
Wordt nooit via de API teruggegeven; `passwordHash` blijft altijd server-side.

| Veld | Type | Beschrijving |
|---|---|---|
| `id` | String (UUID) | Uniek ID |
| `username` | String | Gebruikersnaam (uniek) |
| `passwordHash` | String | BCrypt hash van wachtwoord |

---

### TopicEntry
Onderwerp-geschiedenis per gebruiker. Wordt intern bijgehouden en als context meegegeven aan de AI; nooit direct via de API beschikbaar.

| Veld | Type | Beschrijving |
|---|---|---|
| `topic` | String | Onderwerp (Nederlands) |
| `firstSeen` | String | Eerste keer gezien (ISO-8601) |
| `lastSeenNews` | String? | Laatste keer in nieuws |
| `lastSeenPodcast` | String? | Laatste keer in podcast |
| `newsCount` | Int | Aantal keer in nieuws gezien |
| `podcastMentionCount` | Int | Aantal keer genoemd in podcast |
| `podcastDeepCount` | Int | Aantal keer diepgaand behandeld in podcast |
| `likedCount` | Int | Aantal keer geliket door gebruiker |
| `starredCount` | Int | Aantal keer bewaard door gebruiker |

---

### Systeemcategorie "overig"
De categorie `overig` is een speciale vangnetcategorie: als de AI een artikel niet in een van de gebruikerscategorieën kan plaatsen, krijgt het automatisch categorie `overig`. Deze categorie heeft `isSystem: true` en kan niet verwijderd worden.

---

## 5. API Specificatie

De volledige REST API is gespecificeerd in **[`openapi.yaml`](./openapi.yaml)** (OpenAPI 3.1).

Daarin staan alle endpoints met paden, methoden, request/response bodies, query parameters, statuscodes en datamodellen.

**Publiek endpoint — versie-informatie:** `GET /api/version` geeft zonder authenticatie een JSON terug met `appName` (vaste waarde `"Personal News Feed"`), `sha` (kort git-SHA van de huidige build, gelezen uit env-var `BUILD_SHA`, fallback `"unknown"`), `buildTime` (ISO-8601 UTC build-timestamp, gelezen uit env-var `BUILD_TIME`, fallback `"unknown"`), `springVersion` (de Spring Boot-versie) en `environment` (naam van de omgeving, gelezen uit env-var `APP_ENVIRONMENT`, fallback `"prod"`). Voor backwards-compatibility blijft `gitSha` als alias van `sha` in de response staan. De response-header is `Cache-Control: no-cache, must-revalidate` zodat de frontend bij window-focus altijd de actuele waarde ziet. Handig voor health-checks, het verifiëren welke build live staat en — in combinatie met het WebSocket `serverVersion`-bericht — voor de frontend om nieuwe deploys te detecteren en de gebruiker een snackbar met "Nu vernieuwen" aan te bieden.

**Publieke endpoints — gedeelde feed (reader-app):** `GET /api/shared/feed` en `GET /api/shared/categories` geven zonder authenticatie de gecureerde feed respectievelijk de ingeschakelde categorieën van één vaste gebruiker terug (`app.shared-feed.username`, zie §8). De feed-items volgen een eigen responseschema `SharedFeedItem` (SF-1884) dat afwijkt van `FeedItem`: de persoonlijke vlaggen `isRead`, `starred` en `liked` worden **niet** meegestuurd, zodat het leesgedrag van de bron-gebruiker niet naar bezoekers kan lekken. De reader-app houdt gelezen/bewaard daarom lokaal op het toestel bij; er zijn bewust geen schrijf-endpoints onder `/api/shared/**`. Ook de categorieën hebben een eigen responseschema `SharedCategory` (SF-1992) met uitsluitend `id`, `name` en `enabled` — de privé `extraInstructions` waarmee de bron-gebruiker het taalmodel bijstuurt (en het interne `isSystem`) blijven daarmee buiten de publieke response. Het volledige `CategorySettings`-schema wordt alleen nog door de geauthenticeerde `/api/settings/categories`-endpoints gebruikt.

**WebSocket:** `ws://{host}/ws/requests?token={jwt}`
- **Authenticatie op de handshake (SF-2165):** het JWT gaat als queryparameter `token` mee — een browser-WebSocket kan geen `Authorization`-header zetten, dus volgt dit endpoint hetzelfde patroon als het audio-endpoint. `JwtHandshakeInterceptor` valideert het token vóór de upgrade en onthoudt de gebruikersnaam op de sessie. Ontbreekt het token of is het ongeldig/verlopen, dan wordt de handshake geweigerd met **401**: er komt geen verbinding tot stand en dus ook geen `serverVersion`-bericht. `/ws/**` blijft in `SecurityConfig` op `permitAll` staan (de servlet-keten kan een handshake niet afhandelen); de interceptor is de grens.
- Alleen server → client (berichten van de client worden genegeerd)
- Kapotte verbindingen worden bij de volgende verzending verwijderd — ongeacht van welke gebruiker ze zijn
- **Levering per eigenaar:** een `NewsRequest`-update gaat uitsluitend naar de verbindingen van de gebruiker van wie dat verzoek is. Een gelijktijdig verbonden andere gebruiker ontvangt het bericht niet; er is geen codepad meer dat naar álle sessies stuurt. Het filteren dat de frontend deed (zie frontend-spec sectie 7) is daarmee een vangnet geworden in plaats van een privacymaatregel.

**Berichttypes:**

1. **`serverVersion`** — wordt **direct na (re)connect** alleen naar de verbindende client gestuurd (geen broadcast). Bevat de actuele backend-build zodat de frontend tijdens lange sessies een nieuwe deploy kan detecteren zonder periodieke polling. Formaat: `{"type": "serverVersion", "sha": "<short-git-sha>", "buildTime": "<ISO-8601 UTC>"}`.

2. **`NewsRequest`-updates** — bij elke statuswijziging van een `NewsRequest` stuurt de server het volledige `NewsRequest`-object naar de verbindingen van **de eigenaar** van dat verzoek (sinds SF-2165; daarvóór ging het ongefilterd naar iedereen). Deze berichten hebben **geen `type`-veld**; clients herkennen ze aan het `id`-veld en kunnen `serverVersion`-berichten daarvan onderscheiden via de aanwezigheid van `type`.

**`NewsRequest`-berichtformaat:** een enkel JSON-object, identiek aan het `NewsRequest` schema uit `openapi.yaml`. Voorbeeld:
```json
{
  "id": "hourly-update-robbert",
  "subject": "Uurlijkse RSS-update",
  "status": "DONE",
  "isHourlyUpdate": true,
  "isDailySummary": false,
  "newItemCount": 7,
  "durationSeconds": 43,
  "createdAt": "2025-05-08T06:00:00Z",
  "completedAt": "2025-05-08T06:00:43Z",
  "categoryResults": [
    { "categoryId": "kotlin", "categoryName": "Kotlin", "articleCount": 3, "searchResultCount": 12, "filteredCount": 3 }
  ]
}
```

De ontvanger (frontend) matcht het bericht op `id` en vervangt het bestaande item in de lokale lijst.

---

## 6. Gedrag & Achtergrondprocessen

### 6.1 RSS-verwerking (automatisch, elk uur)

Wordt elk uur automatisch uitgevoerd voor elke gebruiker. Handmatig te triggeren via `POST /api/rss/refresh`.

> **Naamgeving:** het bijbehorende `NewsRequest`-record heeft id `hourly-update-{username}` en subject `"Uurlijkse RSS-update"`. Dit is één vast record per gebruiker dat bij elke run (uurlijks of handmatig via `POST /api/rss/refresh`) **in-place** wordt bijgewerkt — er ontstaat dus geen nieuw record per uur. Het record vertegenwoordigt "de status van de laatste RSS-refresh".

**Pipeline:**
1. Haal alle RSS-feeds op die de gebruiker geconfigureerd heeft (parallel, met connect-/read-timeout om hangende feeds niet de hele run te laten blokkeren). Filter artikelen ouder dan 4 dagen.
2. Filter artikelen waarvan de URL al bekend is in de opgeslagen RssItems.
3. Voor elk nieuw artikel: vraag de AI om een Nederlandse samenvatting (150-250 woorden), categorie-toewijzing en 2-3 canonieke onderwerpen. De prompt bevat per beschikbare categorie ook de gebruikersinstructies (`extraInstructions`) zodat de AI de meest passende categorie kan kiezen.
4. Sla alle nieuwe RssItems op (`inFeed: false`).
5. Vraag de AI in één batch-aanroep om per artikel te bepalen of het in de feed hoort (maximaal ~50 artikelen per aanroep; bij meer artikelen worden ze opgesplitst in batches). Er is geen minimum of maximum percentage — als niets interessant genoeg is selecteert de AI niets, als alles interessant is selecteert de AI alles. `max_tokens` voor deze call is 16000 zodat 50+ verdicts comfortabel passen. **De parser is tolerant**: hij stript ` ```json ... ``` ` markdown-fences, vindt de eerste `[` of `{` (de eerdere van de twee — niet de eerste `{` binnen de array, want dan zou de array-opener worden overgeslagen) en gebruikt brace-/bracket-tracking met respect voor strings en escape-chars om de matchende sluiter te vinden. Zo werkt het ook als de AI prose ervoor zet of het in code-fences wikkelt. Context die meegestuurd wordt:
   - Categorieën + bijbehorende `extraInstructions` (gebruikersvoorkeur per categorie)
   - Recente onderwerpen uit de `topic_history`-tabel (gerangschikt op gewogen score van likes/sterren/news-count)
   - Titels van eerder gelikete artikelen (max 20)
   - Titels van eerder afgewezen artikelen (max 20)
   - Titels van bewaarde (gesternde) artikelen (max 10)
6. Update `inFeed` en `feedReason` op alle nieuwe RssItems. **Ook items die níet geselecteerd worden krijgen een `feedReason`** (bv. "Niet geselecteerd voor de persoonlijke feed" of de motivatie van de AI). Zo weet de gebruiker altijd waarom een item wel/niet in de feed staat.
7. Voor elk geselecteerd item: haal de volledige artikeltekst op via een eenvoudige HTML-fetch (max 8000 tekens, na strip van scripts/styles/nav/header/footer). Vraag de AI vervolgens in **één call** om drie Nederlandstalige velden op basis van die tekst + gebruikersinstructies van de toegewezen categorie:
   - `titleNl`: korte beschrijvende Nederlandse titel (max ~70 tekens) — voor de feed-lijst en als headline op het detail-scherm.
   - `shortSummary`: 2-regel Nederlandse samenvatting (~30-50 woorden, **plain text**) — voor de preview onder de titel op de feed-lijst.
   - `longSummary`: uitgebreide journalistieke Nederlandse samenvatting (400-600 woorden, mag markdown bevatten zoals **vet** en aparte paragrafen, géén headers) — voor het detail-scherm.

   De AI antwoordt met JSON `{"titleNl": "...", "shortSummary": "...", "longSummary": "..."}`. De parser is dezelfde tolerant-extractor als bij `selectFeedItems` (markdown-fence-strip + balanced-bracket extraction). Bij parse-fout valt elk veld terug op respectievelijk de originele RSS-titel, de eerste 200 tekens van de RssItem-samenvatting, en de complete ruwe AI-output — zodat een fout nooit een volledig leeg feed-item oplevert.
8. Sla FeedItems op en koppel `feedItemId` terug op de RssItems.
9. Werk onderwerp-geschiedenis bij op basis van alle nieuwe items met topics.
10. Stuur WebSocket updates bij elke statuswijziging van het bijbehorende `hourly-update-{username}` record.

**Concurrency:** Per-gebruiker lock voorkomt overlappende runs.

**Geen API-key:** Als `PNF_OPENAI_API_KEY` ontbreekt logt de AI-client een waarschuwing en retourneert hij een lege respons. De pipeline gaat door — items worden opgeslagen, maar zonder samenvatting/categorie/topics, en niets eindigt in de feed. Zet de env-var en trigger handmatig een refresh om dat goed te maken.

---

### 6.2 Dagelijkse samenvatting (automatisch 06:00 + handmatig)

Wordt elke dag om 06:00 automatisch uitgevoerd voor elke gebruiker. **Daarnaast handmatig te triggeren**: de gebruiker kan het bijbehorende vaste verzoek-record `daily-summary-{username}` herstarten via `POST /api/requests/{id}/rerun` (in de Flutter-app de "Genereer dagelijkse samenvatting nu"-knop onder *Achtergrond-taken* in de Settings-tab). Het rerun-event wordt door de rss-module afgehandeld zodat dezelfde pipeline draait als bij de scheduled job.

**Pipeline:**
1. Verzamel alle FeedItems van de afgelopen 24 uur + alle RssItems van de afgelopen 7 dagen.
2. Stuur dit naar de AI voor een uitgebreid Nederlandstalig dagelijks nieuwsoverzicht in Markdown-formaat (600-1000 woorden).
3. Sla op als FeedItem met `isSummary: true` en ID `daily-summary-feed-{datum}`. Een eventueel bestaand item met hetzelfde ID wordt eerst verwijderd.
4. Zet het `daily-summary-{username}` request op `DONE` met de geactualiseerde `newItemCount`.

---

### 6.3 Ad-hoc verzoek verwerking

Wordt asynchroon gestart bij `POST /api/requests`.

**Pipeline:**
1. Haal RSS-feeds op die relevant zijn voor het opgegeven onderwerp.
2. Filter op datum (`maxAgeDays`) en dedupliceer tegen bestaande RssItem URLs.
3. Vraag de AI welke kandidaat-artikelen het best passen bij het onderwerp.
4. Haal de volledige tekst op van de geselecteerde artikelen via Tavily `/extract`.
5. Vraag de AI voor elk artikel een Nederlandse samenvatting te genereren.
6. Sla elk artikel direct op als FeedItem zodra het beschikbaar is (streaming aanpak).
7. Werk de status bij na elk item; stuur WebSocket updates.
8. Verzoek ondersteunt annulering: als het verzoek geannuleerd wordt, stopt de verwerking bij het eerstvolgende veilige moment. Annuleren raakt alleen je eigen verzoek: de eigenaarscheck gaat vooraf aan het zetten van de annuleervlag, en een onbekend of andermans id geeft `404` zonder enig effect op de verwerking van de eigenaar (SF-2051).

---

### 6.4 Podcast-bron-ingestie (KAN-56, herzien in KAN-60)

Twee-fasen async-pipeline voor elke geconfigureerde **podcast-RSS-bron** (`podcast_feeds`). De snelle fase (show-notes-samenvatting) draait op het kritieke pad zodat een nieuw kaartje binnen seconden in de RSS-tab verschijnt; de zware fase (Whisper-transcript) wordt door een aparte achtergrondtaak op een rustig tempo afgewerkt zodat een burst-feed (KAN-59-incident: 7 Latent Space-afleveringen in 1 min) Whisper niet in een rate-limit-storm gooit.

**Statusverloop per aflevering (`podcast_episodes.status`):**

`PENDING` → `SUMMARIZING_FROM_NOTES` → `NEEDS_TRANSCRIPT` → `DOWNLOADING` → `TRANSCRIBING` → `SUMMARIZING` → `DONE`

Variaties:
- Bij `transcribeEnabled=false` op de feed-rij eindigt de snelle fase op `SHOW_NOTES_DONE` (geen transcript-fase). De show-notes-badge blijft permanent staan.
- `FAILED` blijft de terminale state voor fatale fouten in de show-notes-fase. Whisper-rate-limit-/server-fouten leiden NIET tot `FAILED`; de aflevering blijft op `NEEDS_TRANSCRIPT` met `retry_count++` en een `next_attempt_at` in de toekomst.

**Snelle fase (binnen 30s na refresh, AC #1):**
1. Per `<item>` uit de feed-fetch: top-7-window (zelfde logica als KAN-56 — sorteer op `<pubDate>` DESC, neem 7) en filter op nieuwe GUIDs. Idempotency-cache: `(username, guid)` in `podcast_episodes`.
2. Voor elke écht nieuwe aflevering: schrijf een `podcast_episodes`-rij (status `PENDING`) en kick een async-task ([PodcastEpisodeProcessor.processShowNotes]) per aflevering.
3. `SUMMARIZING_FROM_NOTES`: de AI krijgt de `<description>` (show-notes) als input en levert in één call `shortSummary`, `longSummary`, `keyTakeaways`, `topics` en `category` (KAN-62). Geen MP3-download, geen Whisper-call. Resultaat: een `rss_items`-rij met `media_type='PODCAST'`, `summary_source='show_notes'`. De RSS-tab toont de card direct met een `📝 voorlopig`-badge.
4. Status naar `NEEDS_TRANSCRIPT` (of `SHOW_NOTES_DONE` bij uitgeschakelde transcriptie).

**Async transcript-fase ([PodcastTranscriptPipeline], event-driven — SF-1739):**
- Start op het applicatie-event `PodcastTranscriptRequested` (username + guid), dat de show-notes-fase publiceert bij de overgang naar `NEEDS_TRANSCRIPT`. Er is **geen poll meer**: de oude `@Scheduled(fixedDelay=2 min)`-tick van `PodcastTranscriptWorker` is verwijderd omdat die de database wakker hield en Neon-scale-to-zero blokkeerde.
- De `@EventListener @Async`-consument draait op de single-threaded executor `podcastTranscriptExecutor` en neemt daarnaast een proceswijde lock: **maximaal één aflevering tegelijk** in verwerking (AC #3). Per event wordt de rij opnieuw uit de database gelezen; alleen `status=NEEDS_TRANSCRIPT` met `next_attempt_at <= now()` wordt opgepakt, dus dubbele events leiden niet tot dubbele verwerking (idempotent).
- **Vangnet ([PodcastRecoveryScheduler], `@Scheduled(cron)` + `@SchedulerLock`):** draait hoogstens elk uur (`app.podcast.recovery.cron`, default `0 5 * * * *`; `-` schakelt 'm uit) en hertriggert afleveringen op `NEEDS_TRANSCRIPT` met een verlopen (of lege) `next_attempt_at` — bv. omdat het event door een restart verloren ging of omdat een backoff-retry aan de beurt is. De job doet zelf geen Whisper-werk maar publiceert hetzelfde event (max 10 per run), zodat alles serieel via dezelfde pipeline loopt. Bewuste keuze: er is géén in-memory hertrigger op `next_attempt_at`, dus een retry start op z'n laatst bij de eerstvolgende uurlijkse run.
- Doorloopt `DOWNLOADING` → `TRANSCRIBING` → `SUMMARIZING` → `DONE`. Het transcript wordt opgeslagen, de AI genereert een nieuwe samenvatting en overschrijft `rss_items.summary` + `rss_items.long_summary` + `rss_items.key_takeaways` + zet `summary_source='transcript'` (badge verdwijnt — AC #5). KAN-62: de AI krijgt tot 80.000 chars transcript-input zodat de lange samenvatting (3-5 alinea's, ~400-600 woorden) het inhoudelijk verloop van een 60-90-min aflevering reflecteert i.p.v. alleen de opening.
- **Rate-limit-retry (AC #4):** bij HTTP 429 of 5xx van Whisper blijft de aflevering op `NEEDS_TRANSCRIPT` met `retry_count++` en `next_attempt_at = now() + backoff`:
  - 1e mislukte poging → wacht 5 min
  - 2e → wacht 15 min
  - 3e → wacht 45 min
  - 4e+ → wacht 24 u
  De retry-state overleeft een restart (kolommen `retry_count` + `next_attempt_at` op `podcast_episodes`); de uurlijkse recovery-job pakt 'm daarna weer op.
- Bij een fatale fout (geen API-key, HTTP 4xx ≠ 429, parse-fout, lege transcript): status naar `SHOW_NOTES_DONE`. De show-notes-card blijft permanent staan; geen retry-storm.

**Feed-promotie (AC #6):**
- Voor podcasts is promotie naar de Feed-tab **niet automatisch via de hourly RSS-refresh**: de async transcript-fase (of de show-notes-fase bij `transcribeEnabled=false`) publiceert een `PodcastPromotionRequested`-event waarop `RssRefreshPipeline.promoteSingleItem(...)` reageert. Die draait de bestaande AI-feed-selectie op precies die ene rss-rij en — bij positief verdict — genereert een FeedItem.
- Promotie gebeurt:
  - **Op het transcript-pad:** zodra `status=DONE` is gezet.
  - **Op het show-notes-timeout-pad:** als een aflevering langer dan `app.podcast.transcript-worker.promotion-timeout-hours` (default 24h) op `NEEDS_TRANSCRIPT` staat én de show-notes-promotie nog niet eerder is getriggerd (kolom `feed_promotion_attempted_at IS NULL`). De aflevering blijft daarna `NEEDS_TRANSCRIPT` — de transcript-poging gaat door — maar het FeedItem is alvast aangemaakt op basis van de show-notes-samenvatting. De recovery-job zet `feed_promotion_attempted_at = now()` vóór het publishen van het event, zodat een AI-afwijzing (die `rss_items.feed_item_id` op NULL laat) niet leidt tot een loop van AI-selectie-calls op iedere run.
- De promoter is idempotent: rss-items met een bestaande `feed_item_id` worden overgeslagen.
- `generateFeedItem(...)` gebruikt het transcript (via `PodcastTranscriptLookup`) i.p.v. de MP3-URL voor de uitgebreide samenvatting; bij show-notes-timeout-promotie valt 'ie terug op `snippet` (show-notes-tekst).
- `FeedItem.media_type` wordt overgenomen van de bron-rss-rij zodat de Feed-tab filter (AC #8) op rij-niveau kan filteren.

**Validatie bij toevoegen:** `PUT /api/podcast-feeds` toetst nieuwe URLs synchroon door één feed-fetch te doen. Faalt die binnen ~10s → HTTP 400 met Nederlandse foutmelding ("Kon feed niet ophalen: ..."). Bestaande URLs (en blanco URLs) worden niet hertoetst. Sinds SF-1683 zit die validatie — samen met opslaan en het triggeren van de ingestion, in die volgorde — achter de publieke `PodcastFeedsService` van de module `podcast_source` (implementatie in `podcast_source/domain/`); `PodcastFeedsController` delegeert er alleen naartoe. Gedrag en responsvorm zijn ongewijzigd.

**SSRF-hardening (SF-1387, SF-1877):** analoog aan de RSS-feeds (§7.5) wordt elke
URL waar de server in de podcast-tak zelf naartoe fetcht gevalideerd via
`SsrfUrlValidator` — alleen `http`/`https`
toegestaan, en de host mag niet resolven naar een loopback-, link-local-,
private- (RFC1918/ULA) of multicast-adres. Op drie plekken:
- **Bij opslaan** (`PUT /api/podcast-feeds`, in `SettingsServiceImpl.savePodcastFeeds`):
  bij afwijzing → HTTP 400 met een Nederlandse foutmelding, niets wordt opgeslagen.
- **Vlak vóór elke fetch** (`PodcastFeedFetcher.fetch()`), met een verse
  DNS-resolutie op dat moment (dekt DNS-rebinding af). Bij afwijzing wordt
  er geen HTTP-request verstuurd; de fetch levert `FetchResult(ok=false)` op
  met een `errorMessage` die "geblokkeerd" bevat, gelogd als `status="error"`.
  Net als bij `RssFetcher` staat die validatie sinds SF-2249 vóór het opbouwen
  van het `HttpRequest`, zodat dat ook geldt voor een niet-`http`/`https`-URL.
- **Vlak vóór elke audio-/enclosure-fetch** (`PodcastAudioDownloader.download()`,
  SF-1877): de audio-URL komt uit de feed-inhoud zelf (tweede-orde-URL) en is
  dus nooit bij opslaan gevalideerd. Ook hier een verse DNS-resolutie op dat
  moment. Bij afwijzing wordt er geen HTTP-request verstuurd, wordt de temp-file
  opgeruimd en levert `download()` `null` op; er wordt één externe call gelogd
  (`action=podcast_audio_download`, `status="error"`, `units=0`, `errorMessage`
  bevat "geblokkeerd"). `PodcastTranscriptProcessor` volgt dan het bestaande
  "audio-download faalde"-pad (status `SHOW_NOTES_DONE`) — geen nieuw foutpad.

Hiermee is de eerdere uitzondering uit §7.5 ("Buiten scope: `PodcastFeedFetcher`
heeft deze validatie nog niet") vervallen — beide feed-fetchers zijn nu gelijk
gehard. Sinds SF-1877 geldt hetzelfde voor de tweede-orde-URLs in beide takken:
`ArticleFetcher` (artikel-URL, §7.5) en `PodcastAudioDownloader`
(audio-/enclosure-URL) valideren allebei vlak vóór hun fetch.

**Kosten:** ~$0.05 per aflevering (Whisper $0.006/min × ~7 min + AI-samenvatting ~$0.011). Gelogd in `external_calls` als `podcast_transcribe`, `podcast_episode_summarize`, `podcast_audio_download`, `podcast_feed_fetch`.

**KAN-62 retroactieve verrijking ([PodcastBackfillRunner]):** bij elke app-start scant een achtergrond-runner alle `podcast_episodes` met `status=DONE`, `summary_source='transcript'` en `long_summary IS NULL` en draait de AI opnieuw op het al opgeslagen transcript om alsnog `long_summary` + `key_takeaways` te vullen. Geen nieuwe Whisper-call — transcript zit al in DB. Tempo: 5 seconden pauze tussen AI-calls (single-threaded, daemon-thread) zodat een lopende backfill nieuwe live-podcast-ingest niet blokkeert en de OpenAI-quota gespaard blijven. Voor 14 bestaande rijen ≈ 8 min totaal. Idempotent — een tweede run vindt geen werk meer.

---

### 6.5 Podcast generatie

Wordt asynchroon gestart bij `POST /api/podcasts`.

**Statusverloop:** `PENDING` → `DETERMINING_TOPICS` → `GENERATING_SCRIPT` → `GENERATING_AUDIO` → `DONE`

**Pipeline:**
1. Haal RSS-feeds op voor de opgegeven periode (`periodDays`).
2. Laad gebruikersfeedback (gelikete/gedislikete/bewaarde artikeltitels) als context.
3. Als geen `customTopics` opgegeven: vraag de AI om een redactioneel onderwerpenplan op te stellen op basis van de RSS-artikelen (Nederlands, journalistiek format).
4. Vraag de AI een Nederlandstalig interviewscript te genereren in INTERVIEWER/GAST-format, afgestemd op de gewenste duur (~140 woorden per minuut). Met of zonder onderwerpenplan, of met `customTopics`.
5. Vraag de AI om 5-10 onderwerpen te extraheren uit het script.
6. Stel de podcasttitel samen: `"DevTalk {N}, {datum} — {onderwerp1}, {onderwerp2}"`.
7. Werk onderwerp-geschiedenis bij (eerste helft van onderwerpen telt als diepgaand behandeld).
8. Genereer audio via de gekozen TTS-provider, regel voor regel:
   - INTERVIEWER-regels → stem A
   - GAST-regels → stem B
   - De script-parser tolereert markdown-wrappers (`**INTERVIEWER:**`), alternatieve aliassen (`Host`, `Moderator`, `Presentator`, `Guest`, `Expert`) en positionele labels (`Spreker 1`/`Spreker 2`, `Speaker 1`/`Speaker 2`, in encounter-volgorde toegewezen aan interviewer/gast)
   - Regie-aanwijzingen tussen haakjes/blokhaken en horizontale separators worden overgeslagen
   - Segmenten worden aaneengevoegd tot één MP3-bestand
9. Sla de MP3-bytes op in de `podcasts.audio_bytes` BYTEA-kolom in Postgres. `GET /api/podcasts/{id}/audio` streamt rechtstreeks uit die kolom.

---

### 6.5b Podcast-aflevering vertalen (KAN-63)

Naast de zelf-gegenereerde DevTalk-podcasts kan een gebruiker een Engelse RSS-podcast-aflevering ([6.4]) door de pipeline halen om er een Nederlandse audio-podcast van te maken. Een rij in `podcasts` met de nieuwe velden `translated_from_episode_guid`, `translated_from_feed_url`, `translated_from_feed_name`, `translated_from_episode_title`, `translated_from_rss_item_id` en `error_message` (V10-migratie).

**Statusverloop (translate-flow):** `PENDING` → `TRANSLATING` → `TTS_GENERATING` → `DONE` / `FAILED`. Twee extra waarden op de bestaande `PodcastStatus`-enum; geen DDL-constraint omdat het status-veld een `TEXT`-kolom is.

**Trigger:** `POST /api/podcast-source/{episodeGuid}/translate`. Pre-condities: de bron-aflevering bestaat voor deze user én staat op `PodcastEpisodeStatus.DONE` (transcript klaar). Bestaat de aflevering niet voor deze user → HTTP 404; is de aflevering er wel maar is de status nog niet `DONE` of ontbreekt het transcript → HTTP 409. Beide met een Nederlandse foutmelding.

**Idempotency:** als er al een vertaling bestaat voor deze (`username`, `translated_from_episode_guid`) met status `PENDING`/`TRANSLATING`/`TTS_GENERATING`/`DONE`, returnt de API HTTP 200 met de bestaande `podcastId`. Alleen na een eerdere `FAILED` start de API opnieuw (HTTP 202).

**Lookup-helper:** `GET /api/podcast-source/by-rss-item/{rssItemId}` returnt episode-metadata + transcript-char-count + eventueel bestaande vertaling. Wordt door de Flutter-app gebruikt om te bepalen of de knop "Vertaal & genereer" of "Bekijk vertaling" toont, en om de cost-popup te vullen.

**Pipeline ([PodcastTranslator] in `podcast/domain`, dispatch via Spring `@Async`):**
1. **TRANSLATING** — één `gpt-4o-mini`-call (`/v1/chat/completions`) met als input het volledige Whisper-transcript van de bron-aflevering. System-prompt: vertaal Engels → Nederlands, houd Engelse vaktermen letterlijk (RLHF, transformer, embeddings, prompt-engineering, MoE, fine-tuning, RAG, etc.), kort zelf in tot maximaal 9000 Nederlandse woorden (≈ 1 uur audio bij 150 wpm) als de letterlijke vertaling langer zou worden, schrap filler ("uh", "you know") maar behoud inhoud + argumentatielijn, geen markdown / spreker-attributies, alleen platte zinnen.
2. **TTS_GENERATING** — splits het vertaalde script op zin-grenzen in chunks van ≤4000 tekens (OpenAI tts-1-limiet = 4096). Per chunk: één `tts-1`-call met vaste stem `nova` en speed 1.0. MP3-snippets worden via ffmpeg's concat-demuxer (`-f concat -safe 0 -c copy`) samengevoegd tot één doorlopende MP3 in een tempdir die na afronding wordt opgeruimd ([Mp3Concatenator]).
3. Opslag: MP3-bytes in `podcasts.audio_bytes` (zelfde route als de DevTalk-podcasts). Titel: `"${origineleTitel} (NL)"`. `durationSeconds` wordt geschat als `aantalWoorden × 60 / 150`.
4. **DONE** / **FAILED** — bij elke fout (translate-call faalt, TTS-chunk faalt, ffmpeg-concat faalt) wordt de podcast op `FAILED` gezet met een korte `error_message` die de UI mag tonen.

**External call-logging:** elke OpenAI-call wordt gelogd via `ExternalCallLogger`:
- `provider=openai`, `action=podcast_translate`, `unitType=tokens`, kosten op basis van `AiPricingProperties.tokenCost(translateModel, …)` (per-model tarieven uit `app.ai.pricing`).
- `provider=openai`, `action=podcast_translate_tts`, `unitType=characters`, kosten op basis van `AiPricingProperties.characterCost(...)` (tts-tarief uit `app.ai.pricing`, ~$15 / 1M chars).

**UI-gedrag:** de "Vertaal & genereer"-knop staat op het RSS-podcast-detail-scherm. Vóór start verschijnt een dialog met de geschatte kosten (vertaling + TTS in $, 2 decimalen) die de Flutter-app client-side berekent uit de transcript-lengte. Zodra een vertaling bestaat (in progress of DONE) verandert de knop in "Bekijk vertaling" die naar het bestaande podcast-detail-scherm navigeert. In de Podcast-tab krijgt iedere vertaal-podcast een chip "Vertaald van \<feed-naam\>" met een tap-actie die teruggaat naar de bron-aflevering.

---

### 6.6 Opstartgedrag

Bij serverstart worden alle verzoeken met status `PENDING` of `PROCESSING` gereset naar `FAILED` (herstel na herstart). Zo'n gereset verzoek krijgt daarbij een `completedAt` op het moment van de reset; dat onderscheidt het van een verzoek dat al eerder faalde. De reset loopt over álle gebruikers — het is startup-herstel, geen gebruikersactie — en laat afgeronde verzoeken (`DONE`, `CANCELLED`, `FAILED`) ongemoeid, inclusief hun oorspronkelijke `completedAt`. Een tweede reset direct erna verandert dus niets meer (SF-2158 legt dit vast in `RequestRecoveryE2eTest`).

Voor elke bestaande gebruiker worden de vaste verzoekrecords `hourly-update-{username}` en `daily-summary-{username}` aangemaakt als ze nog niet bestaan.

---

### 6.7 Onderwerp-geschiedenis

De onderwerp-geschiedenis (`topic_history`-tabel) wordt bijgehouden per gebruiker en bijgewerkt na:
- Elke RSS-verwerking (topics van nieuwe items)
- Elke podcast-generatie (topics uit script)
- Like/dislike feedback (verhoogt/verlaagt relevantiescore)
- Ster-actie (verhoogt starredCount)

Deze geschiedenis wordt als context meegegeven aan de AI bij:
- Feed-selectie (welke onderwerpen zijn recent genoeg behandeld?)
- Podcast onderwerpenplanning (welke onderwerpen verdienen meer aandacht?)

---

## 7. Externe Systemen

### 7.1 OpenAI (AI backbone)

**API:** `https://api.openai.com/v1/chat/completions` (chat-completions; alle
JSON-antwoorden worden uit vrije tekst geparsed, er wordt geen `response_format`/
Structured Outputs gebruikt — de ongebruikte `completeJson`-variant is in SF-1753
verwijderd). Transcriptie via `/v1/audio/transcriptions`.

**Configuratie:**
- Model per actie is configureerbaar via `PNF_AI_MODEL_*` omgevingsvariabelen
  (defaults in `application.properties`). Defaults o.a.: `gpt-5.4-mini`
  (rss/feed-samenvatting, selectie, ad-hoc), `gpt-5.4` (dagelijkse
  samenvatting) en `gpt-4o-mini-transcribe` voor transcriptie.
- API-sleutel: omgevingsvariabele `PNF_OPENAI_API_KEY`

**Betrouwbaarheid:**
- Maximaal 3 gelijktijdige aanroepen
- Automatische retry met exponentieel backoff (tot 4 pogingen, startend bij 15 seconden) bij HTTP 429 of verbindingsfouten

**Aanroepen en hun doel:**

| Aanroep | Doel | Input | Output |
|---|---|---|---|
| `summarizeRssItem` | Samenvatting + categorie + topics van één RSS-artikel | Titel, snippet, beschikbare categorieën | Samenvatting (150-250 w), categorie-ID, 2-3 topics |
| `selectFeedItems` | Batch-selectie van artikelen voor feed | Lijst van nieuwe artikelen, liked/disliked context, bestaande feed, topic-geschiedenis | Per artikel: wel/niet in feed + reden (geen minimum of maximum) |
| `generateFeedItemSummary` | Uitgebreide samenvatting voor feed | Artikel-URL, titel, ruwe tekst | Samenvatting (400-600 woorden, Nederlands) |
| `generateDailySummaryFromRss` | Dagelijks nieuwsoverzicht | Alle FeedItems (24h) + RssItems (7d) | Markdown-briefing (600-1000 woorden) |
| `selectArticles` | Selecteer beste artikelen voor ad-hoc verzoek | Onderwerp, kandidaatartikelen (titel+snippet) | 0-gebaseerde indices van beste keuzes |
| `summarizeArticle` | Samenvatting ad-hoc artikel na full-text fetch | Volledige artikeltekst | 400-woord Nederlandse samenvatting |
| `extractNewsTopics` | Topics uit één artikel | Artikeltekst | 2-3 canonieke topics (Nederlands) |
| `determinePodcastTopics` | Redactioneel onderwerpenplan voor podcast | RSS-artikelen, topic-geschiedenis, feedback | Nederlandstalig editorial plan |
| `generatePodcastScript` | Volledig podcastscript | Onderwerpenplan of custom topics, artikelen, gewenste duur | INTERVIEWER/GAST-format script (Nederlands) |
| `extractPodcastTopics` | Topics uit podcastscript | Scripttext | 5-10 topics |

---

### 7.2 Tavily (webzoekopdrachten & extractie)

**API:** `https://api.tavily.com`

**API-sleutel:** omgevingsvariabele `PNF_TAVILY_API_KEY`

**Gebruikte endpoints:**

| Endpoint | Doel | Input | Output |
|---|---|---|---|
| `POST /search` | Zoek artikelen op onderwerp | Zoekopdracht (Engels, 4-8 woorden, afgeleid van het `subject` veld via de AI of directe vertaling), max_results, days, optioneel domeinfilter | Lijst van {title, url, snippet, publishedDate} |
| `POST /extract` | Haal volledige artikeltekst op | Lijst van URLs | Map van {url → volledige tekst, max 8000 tekens} |

Tavily wordt gebruikt voor ad-hoc nieuws-verzoeken (`POST /api/requests`), **niet** voor de reguliere uurlijkse RSS-pipeline.

---

### 7.3 OpenAI TTS (tekst-naar-spraak voor podcasts)

**API:** `https://api.openai.com/v1/audio/speech`

**API-sleutel:** omgevingsvariabele `PNF_OPENAI_API_KEY`

**Gebruik:**
- Model: `tts-1`
- INTERVIEWER-regels → stem `onyx`
- GAST-regels → stem `alloy`
- Afspeelsnelheid: 1.2x
- Outputformaat: MP3
- Segmenten worden direct aaneengevoegd

**Kosteninschatting:** ~$15 per 1 miljoen tekens

---

### 7.4 ElevenLabs TTS (alternatieve tekst-naar-spraak)

**API:** `https://api.elevenlabs.io/v1/text-to-speech/{voiceId}`

**API-sleutel:** omgevingsvariabele `PNF_ELEVENLABS_API_KEY` (optioneel)

**Gebruik:**
- Model: `eleven_multilingual_v2`
- INTERVIEWER-stem: configureerbaar via `app.elevenlabs.voice-interviewer` (standaard: `Jn7U4vF8ZkmjZIZRn4Uk`)
- GAST-stem: configureerbaar via `app.elevenlabs.voice-guest` (standaard: `h6uBOiAjLKklte8hdYio`)
- Stemstabiliteit: 0.5, similarity_boost: 0.75
- ID3v2/v1-tags en Xing/Info VBR-headers worden uit elk segment gestript vóór aaneenvoeging (voorkomt dat mediaspelers stoppen na het eerste segment)

**Kosteninschatting:** ~$0.30 per 1000 tekens

---

### 7.5 RSS-feeds (nieuwsbronnen)

Gewone HTTP GET-requests naar door de gebruiker geconfigureerde RSS-feed URLs.

**Ondersteunde formaten:** RSS 2.0 en Atom

**Verwerking:**
- Parallelle fetch van alle geconfigureerde feeds
- HTML wordt gestript uit snippets (max 1000 tekens)
- Publicatiedatums worden geparsed in diverse formaten
- Artikelen ouder dan 4 dagen worden gefilterd

**SSRF-hardening (SF-1345, SF-1843):** elke URL waar de server zelf naartoe
fetcht wordt gevalideerd — alleen `http`/`https` toegestaan, en de host mag
niet resolven naar een loopback-, link-local-, private- (RFC1918/ULA) of
multicast-adres. Dit gebeurt in de RSS-tak op drie plekken:
- **Bij opslaan** (`PUT /api/rss-feeds`, in `SettingsServiceImpl.saveRssFeeds`):
  bij afwijzing → HTTP 400 met een Nederlandse foutmelding, niets wordt
  opgeslagen.
- **Vlak vóór elke fetch** (`RssFetcher.fetch()`), met een verse DNS-resolutie
  op dat moment — dekt DNS-rebinding af (een URL die bij opslaan nog geldig
  was maar inmiddels naar een privé-adres resolvet). Bij afwijzing wordt er
  geen HTTP-request verstuurd; de fetch wordt behandeld als een gewone
  fetch-fout (`status="error"`, lege itemlijst, gelogd via `logFetch` met een
  `errorMessage` die "geblokkeerd" bevat). Die validatie staat sinds SF-2249
  vóór het opbouwen van het `HttpRequest`, zodat ook een niet-`http`/`https`-URL
  (`file://`) als eigen weigering in het auditspoor komt en niet als
  JDK-melding "invalid URI scheme" (zie de SSRF-conventie in
  `docs/factory/technical-spec.md`).
- **Vlak vóór elke artikel-fetch** (`ArticleFetcher.fetchPlainText()`, SF-1843):
  de artikel-URL komt uit de feed-inhoud zelf (tweede-orde-URL) en is dus nooit
  door de gebruiker ingetypt of bij opslaan gevalideerd. Ook hier een verse
  DNS-resolutie op dat moment. Bij afwijzing wordt er geen HTTP-request
  verstuurd, levert de fetch `null` op (`status="error"`, `units=0`, gelogd via
  `logFetch` met een `errorMessage` die "geblokkeerd" bevat) en valt
  `FeedItemGenerator` terug op `rss.snippet` — precies zoals bij een gewone
  mislukte artikel-fetch. Er gaat geen fout richting API; de RSS-refresh
  loopt door.

`PodcastFeedFetcher` (podcast-RSS-bronnen, §6.4) is sinds SF-1387 op dezelfde
manier gehard, en `PodcastAudioDownloader` (audio-/enclosure-URL, §6.4) sinds
SF-1877. Ook wordt SSRF-via-redirect (een server die pas ná validatie
via een 3xx naar een privé-adres doorstuurt) niet tegengehouden — bekend
restrisico, `HttpClient.Redirect.ALWAYS` is ongewijzigd (geldt voor
`RssFetcher`, `ArticleFetcher`, `PodcastFeedFetcher` en `PodcastAudioDownloader`).

---

## 8. Configuratie

Alle configuratie via `application.properties` of omgevingsvariabelen.

| Property | Omgevingsvariabele | Standaard | Beschrijving |
|---|---|---|---|
| `server.port` | — | `8080` | Serverpoort |
| `app.data-dir` | — | `./data` | Root voor het `external_calls.jsonl` audit-log en runtime-paden |
| `PNF_DATABASE_URL` | `PNF_DATABASE_URL` | — | Verplicht — JDBC-URL naar PostgreSQL (Neon) |
| `app.jwt.secret` | `APP_JWT_SECRET` | leeg | JWT-signeringssleutel (≥ 32 bytes). Leeg/ontbrekend → de backend genereert bij het opstarten een random ephemeral sleutel en logt een waarschuwing; alle tokens vervallen dan bij herstart. In productie verplicht te zetten; PR-previews draaien bewust op de ephemeral sleutel. |
| `app.openai.api-key` | `PNF_OPENAI_API_KEY` | — | Verplicht (AI-tekst, transcriptie, TTS) |
| `app.openai.base-url` | — | `https://api.openai.com` | — |
| `app.ai.models.<actie>` | `PNF_AI_MODEL_*` | per actie (bijv. `gpt-5.4-mini`) | OpenAI-model per AI-actie |
| `app.tavily.api-key` | `PNF_TAVILY_API_KEY` | — | Verplicht voor ad-hoc nieuws-verzoeken |
| `app.shared-feed.username` | — | `robbert` | Gebruiker wiens feed/categorieën via de publieke `/api/shared/*`-endpoints gedeeld worden |
| `app.elevenlabs.api-key` | `PNF_ELEVENLABS_API_KEY` | — | Optioneel (alleen bij ElevenLabs TTS) |
| `app.elevenlabs.base-url` | — | `https://api.elevenlabs.io` | — |
| `app.elevenlabs.voice-interviewer` | — | `Jn7U4vF8ZkmjZIZRn4Uk` | ElevenLabs stem voor interviewer |
| `app.elevenlabs.voice-guest` | — | `h6uBOiAjLKklte8hdYio` | ElevenLabs stem voor gast |

---

## 9. Geplande taken

| Tijd | Taak |
|---|---|
| Elk uur (`0 0 * * * *`) | RSS ophalen en verwerken voor alle gebruikers |
| Dagelijks 06:00 (`0 0 6 * * *`) | Dagelijkse AI-samenvatting genereren voor alle gebruikers |
| Elk uur op :05 (`app.podcast.recovery.cron`, default `0 5 * * * *`) | Podcast-recovery-job (vangnet, SF-1739): hertriggert `NEEDS_TRANSCRIPT`-afleveringen met verlopen `next_attempt_at` en doet de show-notes-timeout-promotie. De normale transcript-start is event-driven, niet gepland (zie 6.4) |

---

## 10. Foutafhandeling & Grenzen

- **RSS-verwerking:** Als de AI-aanroep mislukt voor één artikel, wordt dat artikel overgeslagen; verwerking gaat door.
- **RSS SSRF-afwijzing (SF-1345):** wijst de defense-in-depth-check in `RssFetcher.fetch()` een feed-URL af (zie §7.5), dan wordt die feed als `status="error"` gelogd met een `errorMessage` die "geblokkeerd" bevat en levert de fetch een lege itemlijst op — geen exception richting de caller/scheduler. Dat geldt sinds SF-2249 voor élke afwijzingsreden, ook een niet-`http`/`https`-schema: daarvóór ketste die categorie af op `HttpRequest.Builder.uri(...)` en kwam er "invalid URI scheme" in het auditspoor.
- **Artikel-URL SSRF-afwijzing (SF-1843):** wijst de check in `ArticleFetcher.fetchPlainText()` de artikel-URL uit een feed-item af (zie §7.5), dan wordt er geen HTTP-request gedaan, wordt één externe call gelogd (`status="error"`, `units=0`, `errorMessage` bevat "geblokkeerd") en levert de fetch `null` op. `FeedItemGenerator` valt dan terug op het feed-fragment (`rss.snippet`) — identiek aan het bestaande gedrag bij een mislukte artikel-fetch; geen exception, de RSS-refresh loopt door.
- **Podcast-feed SSRF-afwijzing (SF-1387):** wijst de defense-in-depth-check in `PodcastFeedFetcher.fetch()` een feed-URL af (zie §6.4), dan wordt de externe call als `status="error"` gelogd en levert de fetch `FetchResult(ok=false, errorMessage bevat "geblokkeerd")` op — geen HTTP-request, geen exception richting de caller.
- **Podcast-audio SSRF-afwijzing (SF-1877):** wijst de defense-in-depth-check in `PodcastAudioDownloader.download()` de audio-/enclosure-URL af (zie §6.4), dan wordt er geen HTTP-request gedaan, wordt één externe call gelogd (`action=podcast_audio_download`, `status="error"`, `units=0`, `errorMessage` bevat "geblokkeerd") en levert `download()` `null` op. `PodcastTranscriptProcessor` volgt het bestaande `audioFile == null`-pad (status `SHOW_NOTES_DONE`, `errorMessage` "Audio-download faalde") — geen nieuw foutpad.
- **Podcast:** Bij een fout in een van de stappen wordt de podcast gemarkeerd als `FAILED`. Ook als de TTS-fase geen audio oplevert (alle segmenten faalden of het script bevatte geen INTERVIEWER/GAST-regels) wordt de podcast `FAILED`, niet `DONE`.
- **Ad-hoc verzoek:** Bij een fatale fout wordt het verzoek gemarkeerd als `FAILED`.
- **Annulering:** Verzoeken kunnen geannuleerd worden; de verwerking stopt bij het eerstvolgende controlepunt. Alleen de eigenaar kan annuleren (SF-2051): `POST /api/requests/{id}/cancel` controleert eerst of het verzoek van de ingelogde gebruiker is en geeft anders `404` — bewust geen `403`, zodat het antwoord niet verraadt of een id van een andere gebruiker bestaat. Bij een `404` wordt er geen annuleervlag gezet.
- **Podcast-aflevering vertalen (SF-2094):** `POST /api/podcast-source/{episodeGuid}/translate` onderscheidt twee foutsoorten. Bestaat de aflevering niet voor deze gebruiker, dan volgt `404` (`NotFoundException`) — hetzelfde antwoord als de lookup ernaast, en net als bij de andere resource-endpoints verraadt het niet of de guid van iemand anders is. Bestaat de aflevering wél maar is de status nog niet `DONE` of is het transcript leeg, dan volgt `409` (`ConflictException`). Tot SF-2094 gaf ook het niet-gevonden-pad een `409`, wat afweek van het contract en van alle andere 404-plekken.
- **Restart-herstel:** Bij serverherstart worden openstaande PENDING/PROCESSING verzoeken gereset naar FAILED.
- **OpenAI rate limiting:** Bij HTTP 429 wordt automatisch gewacht en opnieuw geprobeerd (exponentieel backoff, max 4 pogingen).

---

## 11. RSS-items opnieuw laten beoordelen

De pipeline behandelt alleen artikelen waarvan de URL nog niet in de `rss_items`-tabel staat. Wil je een batch opnieuw laten beoordelen, dan zijn er twee scenario's:

### A. Alleen de AI-selectie opnieuw (goedkoop, behoudt summaries)

Wanneer de items al verwerkt zijn (summaries + categorieën aanwezig) maar de AI in een eerdere run niets heeft geselecteerd — bijvoorbeeld door een parse-fout of een te strenge prompt — gebruik dan `POST /api/rss/reselect`. Dit:

- **Slaat fetch en samenvatting over** — geen tokens voor stap 1 en 2.
- Doet één enkele AI-call met **alle** opgeslagen items + de huidige gebruikersvoorkeuren.
- Werkt `inFeed` en `feedReason` bij voor items waarvoor de AI een verdict geeft.
- Genereert een uitgebreide FeedItem-samenvatting voor items die nieuw `inFeed=true` worden.
- Items zonder verdict blijven onaangeraakt (zodat een lege AI-respons je bestaande feed niet leegmaakt).

In de Flutter-app: knop met sparkle-icoon (`auto_awesome`) bovenin de RSS-tab.

### B. Volledig opnieuw verwerken (duurder, verse samenvattingen)

Wanneer je items helemaal opnieuw wilt laten samenvatten en categoriseren (bv. omdat het summary-model is verbeterd, of omdat je tijdens de eerste run zonder API-key draaide), moeten de bestaande `rss_items`-rijen van die gebruiker eerst weg. Twee manieren:

1. **Via de API** — `DELETE /api/rss/cleanup?olderThanDays=0&keepStarred=false&keepLiked=false&keepUnread=false` ruimt alles op (combineer met `DELETE /api/feed/cleanup?...`). Dezelfde knop zit in de Flutter-app onder Settings → "Artikelen opruimen" (bij 0 dagen worden ook bewaard/geliket/ongelezen meegenomen).
2. **Direct in de database** — selectief `rss_items`-rijen (en eventueel `feed_items`) van de gebruiker verwijderen met een `DELETE`-query. Goed voor het terugbrengen van specifieke artikelen. Let op: dit is de gedeelde prod-DB; wees voorzichtig met handmatige mutaties.

Na een van bovenstaande acties: `POST /api/rss/refresh` of de "RSS-feeds nu vernieuwen"-knop onder *Achtergrond-taken* in de Settings-tab (triggert de rerun van het `hourly-update-{username}` record).

## Begrensde feedlezing voor MCP (5 december 2026)

Naast de bestaande volledige feedlijst zijn er twee gewone geauthenticeerde leesendpoints:
`GET /api/feed/page?limit=1..50&cursor=...` geeft artikelkaartjes met een begrensde korte
samenvatting en een optionele vervolgcursor; `GET /api/feed/{id}` geeft één volledig artikel.
Beide zijn uitsluitend van de ingelogde gebruiker en no-store. De bestaande lijst blijft
ongewijzigd. Cursorvolgorde is `(createdAt DESC, id DESC)`: gelijke tijdstippen blijven stabiel
en nieuwe artikelen vóór een volgende pagina verschuiven die pagina niet. Een cursor is
navigatie, geen toegangsgrant. Ongeldige cursor/limiet geeft 400; onbekend/anders eigendom 404.
Geen AI-aanroep, leesvlagwijziging of andere mutatie tijdens lezen.
