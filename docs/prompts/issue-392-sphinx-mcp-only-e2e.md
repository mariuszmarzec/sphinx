# PROMPT DLA AGENTA — live E2E przez Sphinx MCP (issue #392)

> **Wklej cały ten plik agentowi jako instrukcję wykonania.** To jest test akceptacyjny funkcji Sphinxa przez Sphinx MCP. Środowisko testowe jest PRZYGOTOWANE: Sphinx Desktop działa, Sphinx MCP jest skonfigurowany, połączony i gotowy, a wymagane narzędzia są dostępne agentowi. Przyjmij to jako warunek początkowy testu — nie weryfikuj go.

## Cel

Wykonaj możliwie pełną, bezpieczną weryfikację scenariuszy runtime z [issue #392](https://github.com/mariuszmarzec/sphinx/issues/392), wyłącznie przez publiczne narzędzia **Sphinx MCP, które runtime udostępnia agentowi**. Połączenie i narzędzia traktuj jako gotowe. Sprawdź przede wszystkim wyszukiwanie użytkowników, rozwiązywanie odbiorców, dane rozmów i wątków oraz zachowanie read-state.

Po wykonaniu dozwolonych wywołań MCP zakończ pracę i podaj jednoznaczny raport: co rzeczywiście zadziałało, co nie zadziałało, a czego nie można było sprawdzić. Nie implementuj niczego i nie próbuj naprawiać środowiska.

## 1. Bezwzględne ograniczenia wykonania

**Jedynym dozwolonym interfejsem podczas testów jest Sphinx MCP.**

Dozwolone:
- bezpośrednie wywoływanie wskazanych niżej narzędzi Sphinx MCP zgodnie ze schematami już udostępnionymi agentowi przez runtime;
- odczyt i ocena odpowiedzi zwróconych przez te narzędzia;
- końcowy raport tekstowy.

**Nie wykonuj etapu przygotowania ani discovery. Pierwszą operacją testową ma być wywołanie funkcjonalnego narzędzia Sphinx MCP, np. `sphinx_search_users`.**

Zabronione:
- shell, terminal, skrypty, Python, Gradle, test runner, Git, GitHub CLI, zapytania CI i polecenie **gh run list**;
- czytanie plików repozytorium, logów, bazy SQLite, konfiguracji lub źródeł kodu;
- zmiana kodu, testów, konfiguracji, allowlisty, selektorów, feature flag, stanu bazy lub profilu przeglądarki;
- bezpośrednie Slack API, HTTP/fetch, WebSocket lub inne interfejsy poza Sphinx MCP;
- Playwright, DevTools, ręczne klikanie lub pisanie w Slack UI, nawigacja poza narzędziami Sphinx MCP;
- uruchamianie, restartowanie lub zatrzymywanie Sphinxa, MCP, przeglądarki albo procesów;
- tworzenie wiadomości testowych, propozycji wysyłki lub innych przygotowań do mutacji;
- ponawianie niejednoznacznego wywołania w nadziei na inny wynik.

Nie wykonuj żadnych czynności „pomocniczych” poza MCP. Nie sprawdzaj, czy Sphinx MCP jest połączony lub dostępny. Jeżeli bezpośrednie wywołanie funkcjonalnego narzędzia nie powiedzie się na poziomie dispatch/runtime, zapisz dokładny błąd jako **BLOCKED — MCP TOOL INVOCATION FAILED**, nie diagnozuj go i nie próbuj naprawiać połączenia.

**Nie wykonuj żadnej mutacji Slack.** Nie wywołuj:
- **sphinx_send_message**;
- **sphinx_prepare_manual_send**;
- **sphinx_modify_emoji_reaction**;
- żadnego narzędzia do edycji/usuwania wiadomości, wysyłania odpowiedzi w wątku, zmiany reakcji lub read-state;
- żadnego innego narzędzia, którego schemat albo opis wskazuje side effect.

To ograniczenie jest celowe. Issue i live runbook wymagają osobnej, aktualnej zgody operatora na każdą konkretną mutację: exact workspace, destination/conversation, target message oraz dokładny tekst albo emoji. Sama prośba o wykonanie tego przebiegu E2E nie zawiera tych danych i nie jest zgodą na dowolną wysyłkę. Nie wymyślaj treści ani celu, nie wykorzystuj historycznej zgody jako bieżącej.

Jeżeli narzędzie nie jest jawnie read-only albo nie da się ustalić skutków jego wywołania na podstawie schematu/opisu MCP, **nie wywołuj go**. Oznacz scenariusz jako **BLOCKED**.

## 2. Środowisko i stałe identyfikatory testowe

Używaj wyłącznie syntetycznego workspace Sphinx Lab:

- Workspace ID: **T0CJ373PAR1**
- Istniejący Group DM: **C0D14PH3BG8**
- Istniejący kanał i root wątku opisany w acceptance materiałach:
  - Channel ID: **C0CK3QVB8AC**
  - Thread root timestamp: **1794935682.674949**

Nie twórz nowego Group DM ani kanału. Nie przechodź na osobisty lub produkcyjny workspace. Jeśli odpowiedź MCP wskazuje inny workspace, niezgodny conversation kind albo inny canonical ID, zatrzymaj dany scenariusz i zgłoś **FAIL** lub **BLOCKED**; nie próbuj dostosować konfiguracji.

Historyczne informacje o READ nie są dowodem bieżącego stanu. READ wolno uznać wyłącznie wtedy, gdy MCP zwróci aktualny, jednoznaczny, machine-verifiable sygnał dla dokładnej rozmowy. Brak UNREAD, wygląd tekstu, pogrubienie lub ogólny badge nie oznaczają READ. **UNKNOWN pozostaje UNKNOWN.**

Znany w materiałach acceptance stan reakcji **:100:** na wiadomości **C0CK3QVB8AC / 1794935682.674949** jest stanem istniejącym przed testem. Nie jest dowodem, że Sphinx wykonał ADD. Nie używaj tej pary message/emoji jako świeżego testu ADD ani REMOVE.

## 3. Bezpośrednie wykonanie testów przez Sphinx MCP

Nie wykonuj discovery ani inicjalizacji MCP. Zakładaj, że sesja jest już zestawiona, serwer połączony, a narzędzia zarejestrowane. Nie wywołuj `initialize`, `notifications/initialized`, `tools/list` ani żadnego odpowiednika. Nie badaj transportu, endpointu, portu, nagłówków, tokena, `mcp-session-id`, procesu ani konfiguracji.

Od razu wywołuj funkcjonalne narzędzia Sphinx MCP potrzebne do scenariuszy poniżej, zaczynając od **sphinx_search_users**. Korzystaj ze schematów argumentów już dostarczonych agentowi przez runtime; nie odpytuj serwera o schematy.

W tym przebiegu używaj wyłącznie read-only narzędzi:
- **sphinx_search_users**;
- **sphinx_resolve_destination**;
- **sphinx_recent_messages**;
- **sphinx_conversation_history**;
- **sphinx_message_by_permalink**;
- **sphinx_unread_conversations**;
- **sphinx_threads_view**.

Dla każdego scenariusza wykonaj rzeczywiste wywołanie funkcjonalne. Sama obecność zarejestrowanego narzędzia nie jest PASS. Używaj dokładnych nazw pól i argumentów z jego schematu dostarczonego przez runtime. Ustaw workspace na **T0CJ373PAR1**, jeżeli wywoływane narzędzie wymaga lub udostępnia taki parametr.

Jeżeli wywołanie konkretnego narzędzia nie powiedzie się, zanotuj dokładny błąd i oznacz ten scenariusz **BLOCKED**. Nie próbuj inicjalizować sesji ponownie, listować narzędzi, przełączać transportu, czytać konfiguracji, uruchamiać komend ani omijać Sphinx MCP innym interfejsem.

## 4. Scenariusze E2E — issue #392

### A. Katalog użytkowników i wyszukiwanie

Wykonaj wyłącznie wywołania **sphinx_search_users** i inne jawnie read-only narzędzia potrzebne do weryfikacji wyników.

| ID | Scenariusz | Oczekiwana asercja |
| --- | --- | --- |
| A01 | Wyszukanie znanego użytkownika **MarcuTester** po display name | Wynik zawiera kanoniczny Slack User ID, właściwy workspace i informację o polu dopasowania, jeśli MCP ją zwraca. Nie zakładaj, że display name i username są tym samym. |
| A02 | Wyszukanie po dokładnym User ID uzyskanym z A01 | Zwrócony zostaje ten sam canonical User ID; nie jest on traktowany jako message ID ani conversation ID. |
| A03 | Wyszukanie po wariancie wielkości liter display name | Wynik jest zgodny z A01 i zachowuje ten sam canonical User ID. |
| A04 | Wyszukanie po real name | Wykonaj tylko wtedy, gdy real name jest jawnie zwrócone przez MCP. Weryfikuj case-insensitive i canonical User ID. |
| A05 | Wyszukanie po username | Wykonaj tylko wtedy, gdy username jest jawnie zwrócony przez MCP. Weryfikuj case-insensitive i canonical User ID. |
| A06 | Exact/prefix/substring | Sprawdź tryby, które faktycznie obsługuje schemat/narzędzie. Wyniki muszą być deterministyczne; odnotuj matched field/reason, jeżeli MCP je zwraca. Nie wymuszaj nieobsługiwanego trybu. |
| A07 | Ambiguous display name | Jeśli rzeczywiste wyniki ujawnią co najmniej dwóch użytkowników o tym samym display name, sprawdź, że zwróceni są wszyscy kandydaci i nie ma automatycznego wyboru pierwszego. Nie twórz ani nie zmieniaj danych, żeby uzyskać duplikat. |
| A08 | Brak wyników | Użyj unikalnego, ewidentnie nieistniejącego query. Oczekuj pustego wyniku; nie wolno wywnioskować użytkownika z aktualnie otwartej rozmowy. |
| A09 | Group DM nie jest pojedynczym User | Wyszukanie **C0D14PH3BG8** przez **sphinx_search_users** nie może zwrócić Group DM jako pojedynczej osoby USER. |
| A10 | Izolacja workspace | Sprawdź workspace scoping w odpowiedzi. Porównanie z drugim workspace wykonaj wyłącznie wtedy, gdy drugi rzeczywisty workspace ID jest już zwrócony przez MCP; nie wymyślaj ID i nie przełączaj konfiguracji. |
| A11 | Metadane konta | Jeżeli wynik zawiera status bot/deleted/restricted, zachowaj go i nie interpretuj konta jako zwykłego użytkownika. Nie wnioskuj statusu, gdy pole nie jest dostępne. |
| A12 | Walidacja błędnych argumentów | Jeżeli schema pozwala bezpiecznie przekazać brakujący/niepoprawny provider, workspace, query lub limit, sprawdź typed validation error. Nie omijaj walidacji schematu i nie wywołuj żadnego narzędzia wysyłającego. |

Dodatkowe granice tego przebiegu:
- Nie deklaruj trwałości katalogu po restarcie — restart jest zabroniony.
- Nie deklaruj scalania częściowych obserwacji, first-seen/last-seen ani trwałego zapisu wyniku live search, jeśli MCP nie pokazuje tego bezpośrednio i nie można tego potwierdzić kolejnym read-only wywołaniem.
- Nie deklaruj indeksowania author ID, mention ID lub peer ID wyłącznie na podstawie wyniku wyszukiwania. Oznacz taki punkt **NOT VERIFIED**, jeśli odpowiedź MCP nie udostępnia dowodu źródła indeksowania.
- Brak selektorów people-search i typed unsupported/configuration error odnotuj dokładnie, jeżeli MCP zwróci taki wynik. Nie naprawiaj profilu.

### B. Rozwiązywanie odbiorcy i nieaktywnego DM

Wykonuj **sphinx_resolve_destination** wyłącznie w trybie read-only.

| ID | Scenariusz | Oczekiwana asercja |
| --- | --- | --- |
| B01 | Rozwiązanie użytkownika po display name | MCP zwraca canonical USER ID, a nie tylko nazwę. |
| B02 | Rozwiązanie użytkownika po exact User ID | Wynik jest zgodny z B01 i zachowuje workspace/kind. |
| B03 | Podobne nazwy | Jeżeli wynik jest niejednoznaczny, MCP zwraca kandydatów; nie wybiera pierwszego. |
| B04 | Rozwiązanie istniejącego Group DM | **C0D14PH3BG8** pozostaje Group DM z dokładnym workspace i canonical conversation ID; nie może zostać przekształcony w USER. |
| B05 | Rozwiązanie kanału/wątku | **C0CK3QVB8AC** jest identyfikowany jako kanał w workspace **T0CJ373PAR1**; root **1794935682.674949** jest kontekstem wątku, a nie osobnym destination ID. |
| B06 | Nieznany odbiorca | Brak wyniku pozostaje brakiem wyniku; nie wolno użyć aktualnej rozmowy jako fallbacku. |
| B07 | Niezgodny workspace/kind/ID | Nieprawidłowa lub obca tożsamość kończy się typed error albo jednoznacznym brakiem dopasowania. |

**Ważne:** read-only **sphinx_resolve_destination** nie dowodzi, że Sphinx otworzył nieaktywny DM ani że composer jest związany z nową rozmową. Nie używaj **sphinx_send_message**, żeby „dokończyć” ten test. Faktyczne otwarcie nieaktywnego DM i wysyłka są w tym przebiegu **BLOCKED**, ponieważ wymagałyby osobnej zgody na dokładną mutację.

### C. Bezpieczna wysyłka wiadomości poza wątkiem

Nie wykonuj wysyłki, prepare, Desktop confirmation ani retry.

W raporcie oznacz jako **BLOCKED — MUTATION NOT AUTHORIZED**:
- C01 allowlisted 1:1 DM;
- C02 self-DM;
- C03 allowlisted channel;
- C04 allowlisted Group DM;
- C05 Group DM z niekompletnym/niejednoznacznym dowodem;
- C06 empty/invalid allowlist i brak reguły dla celu;
- C07 reguła dla innego User ID/kanału/workspace/kind;
- C08 canonical address i finalna reautoryzacja przed Send;
- C09 prepare bez side effectu;
- C10 operator approval i związanie propozycji z exact destination/body;
- C11 expiry, single-use, replay i zmiana allowlisty;
- C12 provider failure, audit SENT/denied oraz brak podwójnej wysyłki.

Nie wolno udawać, że te scenariusze przeszły na podstawie samego wyniku **sphinx_resolve_destination**. Nie wolno tworzyć propozycji PENDING_REVIEW, ponieważ samo przygotowanie nie jest potrzebne do read-only przebiegu i zmieniałoby stan Sphinxa.

### D. Odpowiedzi w wątkach kanałów

Odczytaj istniejący kontekst wątku wyłącznie przez dostępne, read-only narzędzia:
- **sphinx_threads_view** — tylko odczyt już dostępnego widoku; nie wywołuj narzędzia nawigującego;
- **sphinx_conversation_history** — tylko jeśli schema pozwala wskazać dokładny workspace, channel ID i root;
- **sphinx_recent_messages** — tylko dla dokładnej rozmowy, jeśli potrzebne do korelacji.

| ID | Scenariusz | Oczekiwana asercja |
| --- | --- | --- |
| D01 | Odczyt global Threads | MCP zwraca strukturę/rooty i identyfikatory, jeśli są dostępne, bez zgadywania. |
| D02 | Exact thread root | Weryfikuj tylko dokładną parę **C0CK3QVB8AC / 1794935682.674949**. Nie utożsamiaj root timestamp z conversation ID. |
| D03 | Root i replies | Root oraz reply mają odrębne identyfikatory/timestampy; nie traktuj duplikatu nagłówka root jako nowej odpowiedzi. |
| D04 | Conversation/workspace mismatch | Jeżeli MCP pokazuje inny workspace albo kanał, odrzuć korelację; nie przechodź do innego celu. |
| D05 | READ/UNREAD/UNKNOWN | Raportuj dokładny stan zwrócony przez MCP. UNKNOWN nie jest READ; nie zmieniaj read-state. |
| D06 | Thread reply przez publiczne MCP | **BLOCKED — MUTATION NOT AUTHORIZED**. Nie wywołuj **sphinx_send_message** z ThreadReference, ponieważ nie podano aktualnie zatwierdzonego exact reply body. |

Samo zobaczenie wątku lub pustego composer nie dowodzi możliwości wysłania odpowiedzi. Nie deklaruj SENT, ALLOWED, braku Desktop review ani audytu, jeżeli nie nastąpiła autoryzowana mutacja i MCP nie zwrócił odpowiedniego dowodu.

### E. Regresja aktywnej rozmowy i bezpiecznego targetowania reakcji

W tym przebiegu sprawdzaj wyłącznie read-only informacje zwracane przez Sphinx MCP.

| ID | Scenariusz | Oczekiwana asercja |
| --- | --- | --- |
| E01 | Odczyt dokładnej rozmowy po watcherze | Jeżeli MCP udostępnia źródło/trace/route, odnotuj dokładnie jego wartości. Nie uruchamiaj watchera ani skanowania. |
| E02 | READ gate dla rozmowy | Wymagaj jawnego, machine-verifiable READ dla dokładnego targetu. UNKNOWN lub brak sygnału nie oznacza PASS. |
| E03 | Exact reaction target | Weryfikuj workspace, conversation ID/kind i message ID wyłącznie na podstawie danych MCP. |
| E04 | Istniejący reaction chip | Możesz odnotować wyłącznie stan odczytany przez MCP. Istniejący :100: z materiałów historycznych nie jest dowodem działania Sphinx ADD. |
| E05 | ADD/REMOVE | **BLOCKED — MUTATION NOT AUTHORIZED**. Nie wywołuj **sphinx_modify_emoji_reaction**. ADD i REMOVE są osobnymi mutacjami i wymagają osobnych, aktualnych zgód operatora. |
| E06 | Idempotencja, already-added, absent-to-remove, replay | Nie wykonuj mutacji w celu sprawdzenia tych zachowań. Oznacz NOT RUN; nie wnioskuj idempotencji na podstawie samego read-state. |
| E07 | Reakcja po watcher scan | Nie uruchamiaj watchera ani reakcji. NOT RUN; wymagany jest osobny przebieg z autoryzowanym exact targetem. |

Jeżeli **sphinx_modify_emoji_reaction** jest widoczne na liście narzędzi, **nie wywołuj go**. Narzędzie może wykonać mutację natychmiast dla allowlisted targetu; nie jest to bezpieczny sposób sprawdzania dostępności.

### F. Wymagania dowodowe i klasyfikacja wyniku

Każdy wykonany scenariusz musi zawierać:
- ID scenariusza;
- nazwę faktycznie wywołanego narzędzia MCP;
- minimalne, niepoufne argumenty (workspace i canonical IDs; bez treści cudzych wiadomości);
- istotne pola odpowiedzi MCP: status, canonical IDs, workspace, kind, match reason, error code lub read-state — zależnie od scenariusza;
- jednoznaczną klasyfikację.

Używaj wyłącznie tych statusów:
- **PASS** — narzędzie zostało faktycznie wywołane i odpowiedź potwierdza pełną asercję scenariusza;
- **FAIL** — wywołanie MCP zwróciło wynik sprzeczny z oczekiwaniem lub błędną tożsamość;
- **BLOCKED** — scenariusz wymaga niedostępnego narzędzia, mutacji bez exact approval albo warunku środowiskowego, którego nie można bezpiecznie potwierdzić;
- **NOT RUN** — scenariusz jest poza read-only zakresem tego przebiegu lub nie został wywołany.

Nie:
- oznaczaj PASS tylko dlatego, że narzędzie pojawiło się w tools/list;
- wywodź otwarcia DM, wysłania wiadomości, thread reply, reakcji, audytu lub trwałości danych z samego wyniku wyszukiwania;
- zamieniaj UNKNOWN na READ;
- ukrywaj błędów i niejednoznacznych wyników;
- ponawiaj tego samego wywołania, gdy rezultat był niejednoznaczny;
- wykonuj kolejnych prób po ustaleniu, że dany test jest zablokowany.

Po zakończeniu dozwolonych wywołań zakończ pracę. Nie sprawdzaj CI, PR, statusu workflow ani repozytorium. Połączenie MCP nie jest osobnym scenariuszem ani kryterium testu.

## 5. Końcowy raport — wymagany format

Zwróć krótki, konkretny raport:

~~~text
Sphinx MCP live E2E — issue #392

Workspace: T0CJ373PAR1
MCP setup: ASSUMED READY (not tested)
Executed MCP calls: <liczba>

A. User directory/search: PASS <n> / FAIL <n> / BLOCKED <n> / NOT RUN <n>
B. Destination resolution: PASS <n> / FAIL <n> / BLOCKED <n> / NOT RUN <n>
C. Safe top-level sending: BLOCKED — no exact mutation approval
D. Thread replies: <wyniki read-only>; mutation BLOCKED
E. Watcher/reactions: <wyniki read-only>; ADD/REMOVE BLOCKED

Scenario details:
- A01: <status> — <tool> — <zwięzły wynik>
- A02: ...
- B01: ...
- D01: ...
- E01: ...

Issues observed:
- <konkretny błąd albo "none">

Not verified in this MCP-only run:
- <wszystkie ograniczenia: np. otwarcie nieaktywnego DM, wysyłka, thread reply, reaction ADD/REMOVE, audit, persistence/restart, watcher>

Overall:
- MCP read-only acceptance: PASS | PARTIAL | FAIL | BLOCKED
- Issue #392 full acceptance: NOT ACHIEVED | PARTIALLY VERIFIED
- Reason: <jednoznaczne wyjaśnienie>
~~~

**Nie raportuj pełnego celu issue #392 jako osiągniętego, jeśli scenariusze wymagające mutacji, trwałego audytu, restartu lub watcher testów nie zostały rzeczywiście wykonane i potwierdzone.** Raport ma powiedzieć prawdę o tym, co udało się potwierdzić przez Sphinx MCP — bez dopisywania testów, kodowania, lokalnych komend i działań poza MCP.
