package ru.terracraft.economy.config;

import de.exlll.configlib.Comment;
import de.exlll.configlib.Configuration;

import java.math.BigDecimal;

@Configuration
public final class PluginConfig {

    @Comment("Язык сообщений: ru_RU, en_US")
    public LangSection lang = new LangSection();

    @Comment("Настройки подключения к базе данных через MineSQL")
    public DatabaseSection database = new DatabaseSection();

    @Comment("Основные настройки экономики")
    public EconomySection economy = new EconomySection();

    @Comment("Настройки переводов между игроками")
    public PaySection pay = new PaySection();

    @Comment("Уведомления: звуки и оформление")
    public NotifySection notify = new NotifySection();

    @Comment("Проверка обновлений плагина")
    public UpdatesSection updates = new UpdatesSection();

    @Comment("Ограничение частоты команд (антиспам)")
    public RateLimitSection rateLimit = new RateLimitSection();

    @Comment("Интеграции с другими API")
    public IntegrationsSection integrations = new IntegrationsSection();

    @Configuration
    public static final class LangSection {
        @Comment("Локаль: ru_RU или en_US")
        public String locale = "ru_RU";
    }

    @Configuration
    public static final class DatabaseSection {
        @Comment("""
                ID источника данных в plugins/MineSQL/config.yml.
                Должен совпадать с ключом в секции databases (например, "economy-db").
                """)
        public String sourceId = "economy-db";

        @Comment("Максимум попыток при transient SQL-ошибках (deadlock, lock wait timeout)")
        public int retryMaxAttempts = 3;

        @Comment("Базовая задержка между попытками (мс, экспоненциально: base, base*3, base*9)")
        public long retryBaseDelayMs = 50;

        @Comment("Сколько дней хранить записи в таблице transactions (0 — хранить бессрочно)")
        public int transactionsRetentionDays = 30;

        @Comment("Количество потоков чтения БД (записи всегда идут одним потоком — гарантия порядка)")
        public int readThreads = 2;

        @Comment("Размер очереди отложенных операций записи в БД")
        public int writeQueueCapacity = 8192;
    }

    @Configuration
    public static final class EconomySection {
        @Comment("""
            Выдавать стартовый баланс новым игрокам.
            false — новый аккаунт создаётся с нулём, startingBalance игнорируется.
            """)
        public boolean giveStartingBalance = true;

        @Comment("Стартовый баланс новых игроков (учитывается только если giveStartingBalance = true)")
        public BigDecimal startingBalance = BigDecimal.ZERO;

        @Comment("Максимальный баланс")
        public BigDecimal maxBalance = BigDecimal.valueOf(1_000_000_000);

        @Comment("Символ валюты")
        public String currencySymbol = "$";

        @Comment("Название валюты в единственном числе (Vault)")
        public String currencyNameSingular = "монета";

        @Comment("Название валюты во множественном числе (Vault)")
        public String currencyNamePlural = "монет";

        @Comment("Количество знаков после запятой")
        public int fractionalDigits = 2;

        @Comment("Интервал автосохранения (секунды)")
        public int autoSaveInterval = 60;

        @Comment("Максимум записей в кэше балансов (защита от роста на больших серверах)")
        public int cacheMaxEntries = 50_000;
    }

    @Configuration
    public static final class PaySection {
        @Comment("Процент налога с перевода (0 — отключено)")
        public double taxPercent = 0.0;

        @Comment("Минимальная сумма, с которой берётся налог")
        public BigDecimal minTaxAmount = BigDecimal.ONE;

        @Comment("Максимальный налог с одной операции (0 — без ограничения)")
        public BigDecimal maxTaxAmount = BigDecimal.valueOf(1000);

        @Comment("true — налог уходит в казну сервера, false — сгорает")
        public boolean taxToServer = true;

        @Comment("""
                UUID счёта-казны, куда зачисляется налог при tax-to-server = true.
                По умолчанию — нулевой UUID (виртуальный счёт сервера, имя в БД — [Server]).
                """)
        public String taxAccountUuid = "00000000-0000-0000-0000-000000000000";

        @Comment("Разрешить переводы офлайн-игрокам")
        public boolean allowOffline = true;

        @Comment("Порог суммы, выше которого требуется подтверждение (0 — отключено)")
        public BigDecimal confirmThreshold = BigDecimal.valueOf(1000);

        @Comment("Время на подтверждение (секунды)")
        public int confirmTimeout = 15;

        @Comment("""
                true — показывать нативный диалог подтверждения (Paper Dialog API),
                false — старое подтверждение через /payconfirm.
                Если диалог не удалось показать, автоматически используется /payconfirm.
                """)
        public boolean useDialogConfirm = true;

        @Comment("Через сколько дней удалять недоставленные pending-платежи (защита от роста таблицы)")
        public int orphanedPendingMaxAgeDays = 7;
    }

    @Configuration
    public static final class NotifySection {
        @Comment("Звук при получении перевода (онлайн)")
        public SoundSection receiveSound = new SoundSection();

        @Comment("Звук при доставке офлайн-платежей при входе")
        public SoundSection offlineDeliveredSound = new SoundSection();

        @Configuration
        public static final class SoundSection {
            @Comment("Включить звук")
            public boolean enabled = true;

            @Comment("""
                    Ключ звука Minecraft (resource location).
                    Примеры: entity.experience_orb.pickup, block.note_block.pling, entity.item.pickup
                    """)
            public String key = "entity.experience_orb.pickup";

            @Comment("Громкость (0.0–1.0)")
            public float volume = 1.0f;

            @Comment("Высота тона (0.5–2.0)")
            public float pitch = 1.2f;
        }
    }

    @Configuration
    public static final class UpdatesSection {
        @Comment("Проверять обновления через GitHub Releases")
        public boolean check = true;
    }

    @Configuration
    public static final class RateLimitSection {
        @Comment("Кулдаун /pay между вызовами (мс). 0 — без ограничения")
        public long payCooldownMs = 1000;

        @Comment("Кулдаун /balance между вызовами (мс). 0 — без ограничения")
        public long balanceCooldownMs = 500;
    }

    @Configuration
    public static final class IntegrationsSection {
        @Comment("Регистрировать Vault 2 (VaultUnlocked) провайдер, если API присутствует на сервере")
        public boolean vault2 = true;
    }
}