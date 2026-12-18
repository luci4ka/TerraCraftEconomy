# TerraCraftEconomy

[![Version](https://img.shields.io/badge/version-2.0.0-blue.svg)](https://github.com/luci4ka/TerrCraftEconomy/releases)
[![Paper](https://img.shields.io/badge/Paper-26.2-orange.svg)](https://papermc.io/)
[![Java](https://img.shields.io/badge/Java-25-red.svg)](https://adoptium.net/)
[![License](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE)

Экономический плагин для Paper (включая Folia) с поддержкой Vault, офлайн-переводов, налогов, подтверждения крупных переводов, логирования транзакций и локализации. Команды — на нативном Brigadier Paper (без внешних библиотек).

---

## ✨ Возможности

- 💰 **Полноценная экономика** — баланс, переводы, админ-команды, топ `/baltop`
- 🧵 **Folia-совместимость** — единые планировщики Paper (AsyncScheduler / EntityScheduler)
- ⌨️ **Нативный Brigadier** — команды на Brigadier API Paper, без CommandAPI
- 🔌 **Vault-совместимость** — Vault (legacy) + Vault 2 (VaultUnlocked) с BigDecimal-балансами
- 📬 **Офлайн-переводы** — платёж доставляется при входе получателя
- 💸 **Налог на перевод** — настраиваемый процент, минимум/максимум, опция «в казну»
- ✅ **Подтверждение крупных переводов** — нативный диалог Paper Dialog API (`pay.use-dialog-confirm`) с fallback на `/payconfirm`
- 📜 **Логирование транзакций** — все операции пишутся в таблицу `transactions`
- 🧹 **Очистка мёртвых аккаунтов** — `/eco cleanup <days>`
- 🌍 **Мультиязычность** — у каждого игрока свой язык (клиентская локаль)
- 🎨 **Красивые уведомления** — Title, Action Bar, hover/click-события
- 🔊 **Настраиваемые звуки** — отдельно для онлайн-перевода и доставки офлайн-платежей
- 💾 **MineSQL + MariaDB** — общий пул соединений для всех плагинов
- ⚡ **Асинхронные операции** — БД не блокирует главный поток
- 🔄 **ConfigLib** — автоматическое обновление конфига
- 🧩 **PlaceholderAPI** — баланс, форматирование, сокращения (`1.5к`, `$1.5к`)
- 📊 **bStats** — анонимная статистика

---

## 📦 Установка

1. Скачай последний релиз из [Releases](https://github.com/luci4ka/TerrCraftEconomy/releases).
2. Положи `TerrCraftEconomy-2.0.0.jar` в папку `plugins/`.
3. Установи зависимости:
   - [Vault](https://www.spigotmc.org/resources/vault.34315/) — **обязательно**
   - [MineSQL](https://github.com/CarmJos/MineSQL) — **обязательно** (для подключения к MariaDB)
   - [PlaceholderAPI](https://www.spigotmc.org/resources/placeholderapi.6245/) — опционально
   - [VaultUnlocked](https://github.com/TheNewEconomy/VaultUnlocked) — опционально (Vault 2 API)
4. Запусти сервер.
5. Настрой источник данных в `plugins/MineSQL/config.yml` (см. ниже).
6. Настрой `plugins/TerrCraftEconomy/config.yml` под себя.

### Настройка MineSQL

В `plugins/MineSQL/config.yml` создай источник данных с ID, который указан в `config.yml` плагина (`database.source-id`, по умолчанию `economy-db`):

```yaml
databases:
  "economy-db":
    driver-type: mariadb
    host: 127.0.0.1
    port: 3306
    database: terracraft_eco
    username: your_user
    password: your_password
```

> Для MariaDB рекомендуется указывать `driver-type: mariadb`, а не `mysql`.

---

## 🎮 Команды

| Команда | Описание | Права |
|---|---|---|
| `/balance [игрок]` | Показать свой или чужой баланс | — |
| `/bal`, `/money` | Алиасы `/balance` | — |
| `/pay <игрок> <сумма>` | Перевести деньги игроку | — |
| `/payconfirm` | Подтвердить крупный перевод | — |
| `/baltop` | Топ-10 богатейших игроков | — |
| `/eco give <игрок> <сумма>` | Выдать деньги | `terracraft.economy.admin` |
| `/eco take <игрок> <сумма>` | Забрать деньги | `terracraft.economy.admin` |
| `/eco set <игрок> <сумма>` | Установить баланс | `terracraft.economy.admin` |
| `/eco reset <игрок>` | Сбросить баланс к стартовому | `terracraft.economy.admin` |
| `/eco cleanup <days>` | Удалить неактивные аккаунты с нулевым балансом | `terracraft.economy.admin` |
| `/eco reload` | Перезагрузить конфиг, языки и команды | `terracraft.economy.admin` |

---

## 🔑 Права

| Право | Описание | По умолчанию |
|---|---|---|
| `terracraft.economy.admin` | Доступ к `/eco ...` | OP |
| `terracraft.economy.balance.others` | Просмотр баланса других игроков | OP |

---

## ⚙️ Конфигурация

### `config.yml`

```yaml
lang:
  # Локаль по умолчанию для консоли и игроков с неподдерживаемым языком
  locale: ru_RU

database:
  # ID источника данных в plugins/MineSQL/config.yml
  source-id: economy-db

economy:
  # Выдавать стартовый баланс новым игрокам.
  # false — новый аккаунт создаётся с нулём, starting-balance игнорируется.
  give-starting-balance: true
  # Стартовый баланс новых игроков (если give-starting-balance = true)
  starting-balance: 0.0
  # Максимальный баланс
  max-balance: 1000000000.0
  # Символ валюты
  currency-symbol: "$"
  # Название валюты в единственном числе
  currency-name-singular: "монета"
  # Название валюты во множественном числе
  currency-name-plural: "монет"
  # Знаков после запятой
  fractional-digits: 2
  # Интервал автосохранения (секунды)
  auto-save-interval: 60

pay:
  # true — нативный диалог подтверждения (Paper Dialog API), false — /payconfirm
  use-dialog-confirm: true
  # Процент налога (0 — отключено)
  tax-percent: 0.0
  # Минимальная сумма, с которой берётся налог
  min-tax-amount: 1.0
  # Максимальный налог с одной операции (0 — без ограничения)
  max-tax-amount: 1000.0
  # true — налог уходит в казну сервера, false — сгорает
  tax-to-server: true
  # Разрешить переводы офлайн-игрокам
  allow-offline: true
  # Порог суммы, выше которого требуется подтверждение (0 — отключено)
  confirm-threshold: 1000.0
  # Время на подтверждение (секунды)
  confirm-timeout: 15

notify:
  # Звук при получении перевода (онлайн)
  receive-sound:
    enabled: true
    key: "entity.experience_orb.pickup"
    volume: 1.0
    pitch: 1.2
  # Звук при доставке офлайн-платежей при входе
  offline-delivered-sound:
    enabled: true
    key: "entity.experience_orb.pickup"
    volume: 1.0
    pitch: 1.2

updates:
  # Проверять обновления при старте сервера
  check: true
```

> **Про ключи конфига.** ConfigLib сериализует поля в kebab-case (`startingBalance` → `starting-balance`). В коде поля называются в camelCase — это нормально, ConfigLib сам преобразует.

### Новые настройки (2.0.0)

```yaml
database:
  # Хранить записи аудита N дней (0 — бессрочно)
  transactions-retention-days: 30
  # Потоки чтения (записи всегда идут одним потоком — гарантия порядка)
  read-threads: 2
  # Размер очереди записи
  write-queue-capacity: 8192
economy:
  # Максимум записей в кэше балансов
  cache-max-entries: 50000
pay:
  # UUID счёта-казны (при tax-to-server: true)
  tax-account-uuid: "00000000-0000-0000-0000-000000000000"
```

```yaml
pay:
  # Нативный диалог подтверждения перевода (Paper Dialog API)
  use-dialog-confirm: true
integrations:
  # Регистрировать Vault 2 (VaultUnlocked) провайдер, если API есть на сервере
  vault2: true
```

### Миграция БД (автоматически при старте)

Версия 2.0.0 добавляет идемпотентность и аудит: колонки `operation_id` в `pending_payments`/`transactions`
(уникальные индексы), `actor_uuid` и `balance_after` в `transactions`, индексы по `created_at`.
Миграции выполняются при запуске; существующие данные (включая дубликаты pending) не теряются.

---

## 🧵 Folia

Плагин не использует `BukkitScheduler`: автосейв, чистка и обслуживание кэша идут через `AsyncScheduler`,
а любые действия с игроком (сообщения, Title, ActionBar, звук) — через `EntityScheduler` игрока.
Поэтому один и тот же JAR работает и на Paper, и на Folia.

---

## 🔊 Звуки

Звуки проигрываются через Adventure Sound API:
- `notify.receive-sound` — когда игрок получает перевод **онлайн**.
- `notify.offline-delivered-sound` — когда игроку доставляются **офлайн-платежи** при входе.

Категория звука — `PLAYER` (подчиняется настройке «Звуки игроков» в клиенте). Если игрок отключил эту категорию, звук не сыграет — это ожидаемо.

Ключ звука — любой валидный `resource location` Minecraft. Хорошие кандидаты:
- `entity.experience_orb.pickup` — привычный «дзынь» опыта
- `block.note_block.pling` — мягкий, нейтральный
- `entity.item.pickup` — короткий, но может сливаться с обычным подбором предметов

---

## 🌍 Локализация

Плагин поддерживает **автоматический выбор языка** по клиентской локали игрока.

### Как это работает

1. Игрок заходит с клиентом на русском → видит `ru_RU.yml`.
2. Игрок заходит с клиентом на английском → видит `en_US.yml`.
3. Если локали нет в папке `lang/` → используется `locale` из конфига.

### Добавление своего языка

1. Скопируй `plugins/TerrCraftEconomy/lang/en_US.yml`.
2. Переименуй в код своей локали, например `de_DE.yml`.
3. Переведи все сообщения (включая `abbrev.k/m/b` — суффиксы сокращений).
4. Перезапусти сервер или выполни `/eco reload`.

---

## 🔌 Интеграция с Vault

Плагин **автоматически регистрируется в Vault** при запуске. Другие плагины видят экономику через стандартный API:

```java
RegisteredServiceProvider<Economy> rsp = Bukkit.getServicesManager().getRegistration(Economy.class);
Economy economy = rsp.getProvider();
economy.depositPlayer(player, 100.0);
```

### Vault 2 (VaultUnlocked)

Если на сервере установлен VaultUnlocked, плагин автоматически регистрирует провайдер
`net.milkbowl.vault2.economy.Economy` (отключается через `integrations.vault2: false`):
BigDecimal-балансы без конвертации в `double`, одна валюта (`economy.currency-name-plural`),
shared-аккаунты не поддерживаются. Если VaultUnlocked отсутствует, класс провайдера
не загружается и плагин работает только как Vault 1.

### Офлайн-игроки в Vault/PAPI

- Vault: если аккаунта нет в кэше (офлайн-игрок), баланс лениво подгружается из БД при первом
  запросе и остаётся в кэше; `createPlayerAccount` не перезаписывает существующий баланс.
- PAPI: плейсхолдеры не блокируют поток — при первом запросе для незагруженного игрока
  запускается асинхронная предзагрузка (не чаще раза в 30 с), следующие запросы возвращают
  реальный баланс.

### Банки

`hasBankSupport() = false` — общие счёта (Vault bank accounts) **не поддерживаются**. Это стандартная практика для базовых экономик: банки — нишевая фича, которую большинство Vault-потребителей не использует. При попытке вызвать bank-методы возвращается `EconomyResponse.NOT_IMPLEMENTED`.

### PlaceholderAPI

Плагин регистрирует собственное расширение `terr_economy`. Доступные плейсхолдеры:

| Плейсхолдер | Описание | Пример |
|---|---|---|
| `%terr_economy_balance%` | Баланс без округления | `1234.5678` |
| `%terr_economy_balance_format%` | Баланс с округлением | `1234.57` |
| `%terr_economy_balance_format_symvol%` | Баланс с символом валюты | `$1234.57` |
| `%terr_economy_balance_short%` | Сокращённый баланс | `1.2к` |
| `%terr_economy_balance_short_symvol%` | Сокращённый баланс с символом | `$1.2к` |

Суффиксы сокращений (`к`, `М`, `млрд` / `k`, `M`, `B`) настраиваются в языковых файлах через ключи `abbrev.k`, `abbrev.m`, `abbrev.b`.

---

## 🛠️ Сборка из исходников

### Требования

- **JDK 25** ([Adoptium](https://adoptium.net/))
- **Gradle 9.x** (wrapper уже в репозитории)

### Команды

```bash
git clone https://github.com/luci4ka/TerrCraftEconomy.git
cd TerrCraftEconomy
./gradlew clean shadowJar
```

Готовый JAR появится в `build/libs/TerrCraftEconomy-2.0.0.jar`.

Тесты: `./gradlew test`.

### Структура проекта

```
src/main/java/ru/terracraft/economy/
├── TerrEconomyPlugin.java       # главный класс
├── command/                     # команды на нативном Brigadier Paper
├── config/                      # PluginConfig + ConfigLoader
├── db/                          # DatabaseProvider + PlayerRepository
├── economy/                     # EconomyService, EconomyCache, Vault-провайдер
├── hook/                        # TerrEconomyExpansion (PlaceholderAPI)
├── lang/                        # LangManager + LangKey (enum)
├── listener/                    # PlayerConnectionListener
└── util/                        # NotificationManager, Amounts, Schedulers, CooldownManager, ...

src/main/resources/
├── paper-plugin.yml
└── lang/
    ├── ru_RU.yml
    └── en_US.yml
```

### Зависимости в `paper-plugin.yml`

`Vault` и `MineSQL` объявлены с `join-classpath: true` — их классы используются в runtime (реализация Vault-провайдера, доступ к `SQLManager`). `PlaceholderAPI` и `VaultUnlocked` — опционально. CommandAPI больше не требуется: команды регистрируются через нативный Brigadier Paper (`LifecycleEvents.COMMANDS`).

---

## 🗺️ Roadmap

- [x] Базовая экономика + Vault
- [x] Переводы между игроками
- [x] Налог на перевод (с учётом `tax-to-server`)
- [x] Офлайн-переводы
- [x] Локализация по клиенту
- [x] Красивые уведомления (Title, ActionBar, hover/click)
- [x] Настраиваемые звуки уведомлений
- [x] ConfigLib + автообновление конфига
- [x] Подтверждение крупных переводов
- [x] Логирование транзакций в БД
- [x] Очистка мёртвых аккаунтов
- [x] Folia-совместимость (единые планировщики Paper)
- [x] Команды на нативном Brigadier Paper
- [x] Топ `/baltop`
- [x] Налог в казну (`tax-to-server` + `tax-account-uuid`)
- [x] Идемпотентность БД (`operation_id`), ретеншн аудита, аудит с `actor_uuid`/`balance_after`
- [x] Юнит-тесты (кэш, парсер сумм) + Gradle Wrapper
- [x] Vault 2 (VaultUnlocked) провайдер
- [x] Dialog-подтверждение перевода (Paper Dialog API)
- [x] Ленивая загрузка офлайн-балансов (Vault) и предзагрузка для PAPI
- [x] PlaceholderAPI-расширение (включая сокращения)
- [x] Миграция на MineSQL + MariaDB
- [x] Флаг `give-starting-balance` для отключения стартового бонуса
- [ ] `/eco history <player>` — просмотр истории транзакций в чате
- [ ] Отдельный тип транзакции `OFFLINE_PAY` для офлайн-переводов

---

## 📄 Лицензия

MIT License — используй свободно, изменяй, распространяй.

---

## 💬 Поддержка

- **Issues**: [github.com/luci4ka/TerrCraftEconomy/issues](https://github.com/luci4ka/TerrCraftEconomy/issues)