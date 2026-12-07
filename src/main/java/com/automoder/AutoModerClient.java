package com.automoder;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Camera;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.mojang.brigadier.arguments.StringArgumentType.getString;
import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
import static com.mojang.brigadier.arguments.StringArgumentType.word;

public class AutoModerClient implements ClientModInitializer {

    public static final String MOD_ID = "automoder";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("automoder.json");
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter SERVER_DATE_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter SERVER_DATETIME_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final String NICK_CHARS = "A-Za-zА-Яа-яЁё0-9_";
    private static final String DISPLAY_NICK_CHARS = "A-Za-zА-Яа-яЁё0-9_!\\-.";

    public static ModConfig config = new ModConfig();

    public record ActionLogEntry(String time, String nick, String rule, String command) {}

    public static class ChatViolationEntry {
        public final String time;
        public final String nick;
        public final String rule;
        public final String snippet;
        public boolean punished;

        public ChatViolationEntry(String time, String nick, String rule, String snippet, boolean punished) {
            this.time = time;
            this.nick = nick;
            this.rule = rule;
            this.snippet = snippet;
            this.punished = punished;
        }
    }

    public static final List<ActionLogEntry> actionLogs = Collections.synchronizedList(new ArrayList<>());
    public static final List<ChatViolationEntry> chatViolationLogs = Collections.synchronizedList(new ArrayList<>());

    private static KeyMapping toggleModKey;
    private static KeyMapping openMenuKey;

    private static final Queue<String> commandQueue = new ArrayDeque<>();
    private static final Queue<String> plainChatQueue = new ArrayDeque<>();
    private static long lastCommandSentMs = 0L;
    private static String lastClipboardText = "";
    private static long lastPlaytimeTickMs = 0L;

    // --- Проверка аккаунта на передачу (/ipcheck <ник>) ---
    public record IpGeoInfo(
            String ip,
            String country,
            String city,
            String isp,
            double lat,
            double lon,
            boolean vpnOrHosting,
            boolean valid
    ) {}

    private static class PendingAccountIpCheck {
        final String targetNick;
        int currentPage = 1;
        int totalPages = 1;
        final int maxPagesToScan = 50;
        final Map<String, Integer> ipCounts = new LinkedHashMap<>();
        final List<String> ipOrder = new ArrayList<>();
        final Set<String> checkedIps = new HashSet<>();
        final List<String> foundAlts = new ArrayList<>();
        IpGeoInfo mainGeo = null;
        int mainIpCount = 0;
        boolean headerSeenOnCurrentPage = false;
        boolean entriesSeenOnCurrentPage = false;
        boolean checkingGeoInProgress = false;
        long pageDeadlineMs;

        PendingAccountIpCheck(String targetNick, long deadlineMs) {
            this.targetNick = targetNick;
            this.pageDeadlineMs = deadlineMs;
        }
    }

    private static PendingAccountIpCheck pendingAccountIpCheck = null;
    private static final Map<String, IpGeoInfo> geoCache = new ConcurrentHashMap<>();

    // --- Активная проверка /ww (5.1) ---
    public static class ActiveCheatCheck {
        public final String targetNick;
        public final long startTimeMs;
        public long endTimeMs;
        public long lastSeenCheckMs;
        public boolean targetLeftServer = false;
        public boolean timerExpired = false;
        public String pendingBanReason = "";

        public ActiveCheatCheck(String targetNick, long durationMs) {
            this.targetNick = targetNick;
            this.startTimeMs = System.currentTimeMillis();
            this.endTimeMs = this.startTimeMs + durationMs;
            this.lastSeenCheckMs = this.startTimeMs;
        }

        public long getRemainingMs() {
            return Math.max(0L, endTimeMs - System.currentTimeMillis());
        }
    }

    public static ActiveCheatCheck activeCheatCheck = null;

    // --- Ожидание ответа /realname для /nickname (~ник) ---
    private static class PendingRealnamePunish {
        final String displayNickNoTilde;
        final String rule;
        final String duration;
        final long deadlineMs;

        PendingRealnamePunish(String displayNickNoTilde, String rule, String duration, long deadlineMs) {
            this.displayNickNoTilde = displayNickNoTilde;
            this.rule = rule;
            this.duration = duration;
            this.deadlineMs = deadlineMs;
        }
    }

    private static PendingRealnamePunish pendingRealnamePunish = null;

    // --- Регулярные выражения чата и правил ---
    private static final Pattern CHAT_MSG_PATTERN = Pattern.compile(
            "^(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?(?:\\[[^\\]]+\\]\\s*)*(?:[^⇨»:\\n]{0,45}?\\s)?(~?[" + DISPLAY_NICK_CHARS + "]{2,28})(?:\\s+(?:\\[[^\\]]+\\]|#[^\\s⇨»:\\[\\]]+|[^\\sA-Za-zА-Яа-яЁё0-9_⇨»:]))*\\s*(?:⇨|»|:)\\s*(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern IPHIST_HEADER_PATTERN = Pattern.compile(
            "История\\s+входов\\s+для\\s+игрока\\s+([" + NICK_CHARS + "]{2,24})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern IPHIST_PAGE_PATTERN = Pattern.compile(
            "\\(?страница\\s+(\\d+)\\s+из\\s+(\\d+)\\)?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern IPHIST_ENTRY_PATTERN = Pattern.compile(
            "-\\s*\\[\\d{2}\\.\\d{2}\\.\\d{4}\\]\\s*([" + NICK_CHARS + "]{2,24})\\s*:\\s*(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})(?:\\s*\\(x(\\d+)\\))?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern PUNISH_HEADER_PATTERN = Pattern.compile(
            "(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?»?\\s*([" + NICK_CHARS + "]{2,24})\\s+(?:был\\s+)?(забанен|замучен|кикнут|предупрежд[её]н)\\s+(?:по\\s+(?:айпи|ip)\\s+)?([А-Яа-яЁёA-Za-z.\\-]+)\\s+([" + NICK_CHARS + "]{2,24})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern LIST_PASSIVE_PATTERN = Pattern.compile(
            "(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?(?:#\\d+\\s*)?(?:Игрок\\s+)?([" + NICK_CHARS + "]{2,24})\\s+(?:был\\s+)?(забанен|замучен|кикнут|предупрежд[её]н)\\s+(?:по\\s+(?:айпи|ip)\\s+)?(?:([А-Яа-яЁёA-Za-z.\\-]+)\\s+)?([" + NICK_CHARS + "]{2,24})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern LIST_ACTIVE_PATTERN = Pattern.compile(
            "(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?(?:#\\d+\\s*)?(?:([А-Яа-яЁёA-Za-z.\\-]+)\\s+)?([" + NICK_CHARS + "]{2,24})\\s+(забанил|замутил|кикнул|предупредил)\\s+(?:игрока\\s+)?([" + NICK_CHARS + "]{2,24})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern DONATOR_REASON_PATTERN = Pattern.compile(
            "(?:Причина|по\\s+причине)\\s*:?\\s*'?([^'\\n]+)'?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern HIST_OWNER_HEADER_PATTERN = Pattern.compile(
            "Список\\s+наказаний,\\s+полученных\\s+игроком\\s+([" + NICK_CHARS + "]{2,24})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern SHIST_OWNER_HEADER_PATTERN = Pattern.compile(
            "Список\\s+наказаний,\\s+выданных\\s+игроком\\s+([" + NICK_CHARS + "]{2,24})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern SCAN_PLAYER_HEADER_PATTERN = Pattern.compile(
            "Сканируем\\s+игрока\\s+([" + NICK_CHARS + "]{2,24})(?:,\\s*(\\d+)\\s+адрес)?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern IP_OCTETS_PATTERN = Pattern.compile("\\b(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})\\.(\\d{1,3})\\b");
    private static final Pattern PUNISH_DATE_PATTERN = Pattern.compile("\\b(\\d{2}\\.\\d{2}\\.\\d{4})\\b");
    private static final Pattern PUNISH_DATETIME_PATTERN = Pattern.compile("\\b(\\d{2}\\.\\d{2}\\.\\d{4})\\s+(\\d{2}:\\d{2})\\b");
    private static final Pattern PORT_PATTERN = Pattern.compile("#?(surv-\\d+|anarchy-\\d+|grief-\\d+|hub-\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern RULE_NUMBER_EXTRACT = Pattern.compile("\\b(\\d+\\.\\d+(?:\\.\\d+)?)\\b");
    private static final Pattern DONATOR_PUNISH_RULE_PATTERN = Pattern.compile("\\b(5\\.12|5\\.13|5\\.14|5\\.15)\\b");

    private static final Pattern VALID_WORD_REASONS = Pattern.compile(
            "^(?:читы|софт|cheat|cheats|оск|оскорбление|оскорбления|мат|маты|флуд|спам|капс|пиар|реклама|помеха|багоюз|гриф|гриферство|обман|тим|тиминг|трапер|трапки|попрошайничество|неадекват|провокация|угрозы|упоминание\\s+родных|оск\\s+родных|оск\\s+адм|оск\\s+сервера|мультиакк|обход\\s+бана|обход\\s+мута)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Set<String> FORBIDDEN_59_PORTS = Set.of("surv-1", "surv-4", "surv-5", "surv-7");

    // --- Правила чата ---
    private static final Pattern CHEAT_CONFESSION_51 = Pattern.compile(
            "\\b(?:я\\s+с\\s+читами|у\\s+меня\\s+читы|я\\s+читер|юзаю\\s+читы|играю\\s+с\\s+читами|я\\s+с\\s+софтом|у\\s+меня\\s+софт|юзаю\\s+софт|акб\\s+юзаю|киллаура\\s+включена)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern FAMILY_INSULT_63 = Pattern.compile(
            "\\b(?:мать\\s+ебал|мамку\\s+ебал|маму\\s+ебал|мать\\s+шлюх\\S*|мать\\s+сдох\\S*|мамке\\s+привет|твою\\s+мать|твою\\s+мамку|ебал\\s+мать|отца\\s+ебал|батю\\s+ебал|сын\\s+шлюх\\S*|сын\\s+бляд\\S*|без\\s+мамн\\S*|безмамн\\S*|mq\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern STAFF_INSULT_62 = Pattern.compile(
            "\\b(?:админ\\S*|модер\\S*|хелпер\\S*|стафф\\S*)\\s+(?:даун\\S*|еблан\\S*|пидор\\S*|хуесос\\S*|клоун\\S*|мусор\\S*|туп\\S*|лох\\S*|дебил\\S*|уеб\\S*|чмо\\S*|бездар\\S*)|" +
            "\\b(?:даун\\S*|еблан\\S*|пидор\\S*|хуесос\\S*|клоун\\S*|мусор\\S*|дебил\\S*|уеб\\S*|чмо\\S*)\\s+(?:на\\s+)?(?:админ\\S*|модер\\S*|хелпер\\S*|стафф\\S*)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern INSULT_HUMILIATION_THREAT_61 = Pattern.compile(
            "\\b(?:" +
            "даун\\S*|еблан\\S*|ебанат\\S*|ебан\\S*|ебуч\\S*|ебобо\\S*|пидор\\S*|пидр\\S*|пидарас\\S*|педик\\S*|педрил\\S*|" +
            "хуесос\\S*|хуисос\\S*|хуйло\\S*|хуил\\S*|хуеплет\\S*|хуеплёт\\S*|хуемраз\\S*|" +
            "уеб\\S*|уёб\\S*|уебок\\S*|уёбок\\S*|уебан\\S*|уебищ\\S*|уёбищ\\S*|" +
            "шлюх\\S*|шалав\\S*|шмар\\S*|бляд\\S*|блят\\S*|мраз\\S*|тварь\\S*|твар\\S*|" +
            "выбляд\\S*|выродок\\S*|гандон\\S*|гондон\\S*|чмо\\S*|чмошник\\S*|чмыр\\S*|чмоня\\S*|" +
            "долбоеб\\S*|долбоёб\\S*|долбаеб\\S*|долбаёб\\S*|дебил\\S*|дегенерат\\S*|имбецил\\S*|аутист\\S*|шизик\\S*|даунич\\S*|" +
            "кретин\\S*|идиот\\S*|придурок\\S*|придур\\S*|мудак\\S*|мудил\\S*|мудозвон\\S*|мудачь\\S*|" +
            "сучар\\S*|сук[аи]\\b|сучк\\S*|псина\\S*|шавка\\S*|чушк\\S*|чухан\\S*|петух\\S*|петушар\\S*|кукарек\\S*|" +
            "гавноед\\S*|говноед\\S*|хуеглот\\S*|пиздобол\\S*|пиздабол\\S*|залуп\\S*|конч\\S*|кончен\\S*|" +
            "опущен\\S*|терпил\\S*|соси\\S*|отсос\\S*|хуй\\s*соси|пнх\\b|на\\s*хуй\\S*|нахуй\\S*|" +
            "(?:пош[её]л\\S*|пошла|пошли|иди\\S*|вали\\S*|катись\\S*|сходи\\S*|уйди\\S*|съеб\\S*|сьеб\\S*)\\s+(?:ты\\s+|вы\\s+)?(?:на\\s*хуй\\S*|нахуй\\S*|на\\s*хер\\S*|нахер\\S*)|" +
            "(?:на\\s*хуй\\S*|нахуй\\S*|на\\s*хер\\S*|нахер\\S*)\\s+(?:пош[её]л\\S*|пошла|пошли|иди\\S*|вали\\S*|катись\\S*|сходи\\S*)|" +
            "нищ\\S*|нищеброд\\S*|бездар\\S*|клоун\\S*|лох\\S*|лошар\\S*|бомж\\S*|слит\\S*|попущ\\S*|попущен\\S*|" +
            "обоссан\\S*|обосран\\S*|беспомощ\\S*|жалк\\S*|позор\\S*|слабак\\S*|слаб\\S*|рак\\b|ракал\\S*|криворук\\S*|" +
            "подсос\\S*|шестерк\\S*|шестёрк\\S*|раб\\b|рабыня\\S*|собака\\s*сутулая|черт\\b|чёрт\\b|чертил\\S*|чепух\\S*|чепушил\\S*|" +
            "свин\\S*|свинья\\S*|животное\\b|обезьян\\S*|макак\\S*|осел\\b|осёл\\b|баран\\b|тупиц\\S*|тупорыл\\S*|тупоголов\\S*|" +
            "гнид\\S*|падаль\\S*|отброс\\S*|мусор\\b|биомусор\\S*|недоразви\\S*|умственно\\s*отстал\\S*|" +
            "сдохни\\S*|подохни\\S*|убью\\S*|убить\\s*тебя|вырежу\\S*|зарежу\\S*|вскройся\\S*|убейся\\S*|выпили\\S*|" +
            "найду\\s*тебя|вычислю\\S*|по\\s*айпи\\s*вычислю|жди\\s*докс\\S*|задокс\\S*|доксн\\S*|доксом\\S*|" +
            "сватн\\S*|засват\\S*|жди\\s*сват\\S*|сватом\\S*|деанон\\S*|задеанон\\S*|взломаю\\S*|снесу\\s*тебе|" +
            "ебало\\s*разобью|разобью\\s*ебало|зубы\\s*выбью|ноги\\s*переломаю|голову\\s*отрежу|повесься\\S*|захлебнись\\S*" +
            ")\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern BEGGING_73 = Pattern.compile(
            "\\b(?:дайте\\s+(?:денег|монет|ресов|ресурсов|донат|привилегию|вещи|алмазов)|скиньте\\s+(?:денег|монет|на\\s+баланс)|кто\\s+даст\\s+(?:денег|ресов|донат)|подарите\\s+донат)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern PROMO_TG_DC_74 = Pattern.compile(
            "(?:t\\.me/|telegram\\.me/|discord\\.gg/|discord\\.com/invite/|dsc\\.gg/|@[" + NICK_CHARS + "]{4,}|\\b(?:мой\\s+тг|мой\\s+телеграм|мой\\s+дс|мой\\s+дискорд|заходите\\s+в\\s+(?:тг|дс|дискорд|телегу))\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern PROMO_MC_SERVER_75 = Pattern.compile(
            "(?:\\b(?:заходите\\s+на\\s+(?:сервер|проект)|новый\\s+сервер\\s+майнкрафт|айпи\\s+сервера|ip\\s*[:=]\\s*[a-z0-9.-]+\\.[a-z]{2,})\\b|\\b(?:funtime|holyworld|reallyworld|mst\\s*network|sunrise|prostocraft|aresmine)\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern SERVER_INSULT_77 = Pattern.compile(
            "\\b(?:(?:сервер|серв|masedworld|масед\\S*)\\s+(?:говно|говна|хуйн\\S*|параш\\S*|помойк\\S*|дно|лагучее\\s+говно))\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern WARP_CLAN_PROMO_98 = Pattern.compile(
            "(?:/warp\\s+[a-zA-Z0-9_]+|\\b(?:варп|клан|набор\\s+в\\s+клан|вступайте\\s+в\\s+клан|идет\\s+набор\\s+в\\s+клан)\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    // --- Типы наказаний донатеров и запрещённые пункты ---
    private enum DonatorActionType {
        BAN("5.12", "4h", false, Set.of(
                "5.2", "5.3", "5.4", "5.17", "5.19",
                "6.1", "6.4",
                "7.1", "7.2", "7.3",
                "8.2"
        )),
        MUTE("5.13", "2h", false, Set.of(
                "5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.8", "5.9", "5.10",
                "5.12", "5.13", "5.14", "5.15", "5.16", "5.18", "5.19",
                "6.2", "6.3", "6.4",
                "7.4", "7.5", "7.6", "7.7", "7.8", "7.9", "7.10",
                "8.1", "8.2",
                "9.1", "9.2", "9.3", "9.4", "9.5", "9.6", "9.7",
                "10.0"
        )),
        KICK("5.14", "1h", true, Set.of(
                "5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.9", "5.10",
                "5.12", "5.13", "5.14", "5.15", "5.16", "5.17", "5.18", "5.19",
                "6.1", "6.2", "6.3", "6.4",
                "7.1", "7.2", "7.3", "7.4", "7.5", "7.6", "7.7", "7.8", "7.9", "7.10",
                "8.1", "8.2"
        )),
        WARN("5.15", "30m", true, Set.of(
                "5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.9", "5.10",
                "5.12", "5.13", "5.14", "5.15", "5.16", "5.17", "5.18", "5.19",
                "6.1", "6.2", "6.3", "6.4",
                "7.1", "7.2", "7.3", "7.4", "7.5", "7.6", "7.7", "7.8", "7.9", "7.10",
                "8.1", "8.2"
        ));

        final String ruleCode;
        final String duration;
        final boolean forbid91To100;
        final Set<String> forbiddenRules;

        DonatorActionType(String ruleCode, String duration, boolean forbid91To100, Set<String> forbiddenRules) {
            this.ruleCode = ruleCode;
            this.duration = duration;
            this.forbid91To100 = forbid91To100;
            this.forbiddenRules = forbiddenRules;
        }

        boolean isRuleForbidden(String rawRuleCode) {
            if (rawRuleCode == null || rawRuleCode.isEmpty()) return false;
            String[] parts = rawRuleCode.split("\\.");
            if (parts.length < 2) return false;
            try {
                int major = Integer.parseInt(parts[0]);
                int minor = Integer.parseInt(parts[1]);
                if ((major >= 1 && major <= 4) || (major == 5 && minor == 0)) {
                    return true;
                }
                if (forbid91To100 && ((major == 9 && minor >= 1) || (major == 10 && minor == 0))) {
                    return true;
                }
                String baseCode = major + "." + minor;
                return forbiddenRules.contains(baseCode) || forbiddenRules.contains(rawRuleCode);
            } catch (NumberFormatException e) {
                return forbiddenRules.contains(rawRuleCode);
            }
        }

        static DonatorActionType fromRussianVerb(String verb) {
            if (verb == null) return null;
            String v = verb.toLowerCase(Locale.ROOT);
            if (v.startsWith("забан")) return BAN;
            if (v.startsWith("замут")) return MUTE;
            if (v.startsWith("кик")) return KICK;
            if (v.startsWith("предупре")) return WARN;
            return null;
        }
    }

    private static class PendingChatPunishBuffer {
        final String issuerNick;
        final String victimNick;
        final DonatorActionType actionType;
        final String port;
        final String chatDate;
        final LocalDateTime chatDateTime;
        final long createdMs;

        PendingChatPunishBuffer(String issuerNick, String victimNick, DonatorActionType actionType, String port, String chatDate, LocalDateTime chatDateTime, long createdMs) {
            this.issuerNick = issuerNick;
            this.victimNick = victimNick;
            this.actionType = actionType;
            this.port = port;
            this.chatDate = chatDate;
            this.chatDateTime = chatDateTime;
            this.createdMs = createdMs;
        }
    }

    private enum SpecialCheckType {
        CHECK_58_HIST_WARN_KICK,
        CHECK_59_BANLIST_PORT,
        CHECK_510_DONINFO_RANK
    }

    private static class PendingSpecialDonatorCheck {
        final SpecialCheckType type;
        final String donatorNick;
        final String victimNick;
        final DonatorActionType actionType;
        final String rawReason;
        final String targetPort;
        final String offenseDate;
        final LocalDateTime offenseDateTime;
        final boolean victimAlreadyRevoked;
        long deadlineMs;
        boolean verifiedOk = false;
        String failDetails = "";

        PendingSpecialDonatorCheck(
                SpecialCheckType type,
                String donatorNick,
                String victimNick,
                DonatorActionType actionType,
                String rawReason,
                String targetPort,
                String offenseDate,
                LocalDateTime offenseDateTime,
                boolean victimAlreadyRevoked,
                long deadlineMs
        ) {
            this.type = type;
            this.donatorNick = donatorNick;
            this.victimNick = victimNick;
            this.actionType = actionType;
            this.rawReason = rawReason;
            this.targetPort = targetPort;
            this.offenseDate = offenseDate;
            this.offenseDateTime = offenseDateTime;
            this.victimAlreadyRevoked = victimAlreadyRevoked;
            this.deadlineMs = deadlineMs;
        }
    }

    private static class PendingShistVerify {
        final String donatorNick;
        final String victimNick;
        final DonatorActionType actionType;
        final String issuedRule512_515;
        final String targetPort;
        final String offenseDate;
        final LocalDateTime offenseDateTime;
        final boolean victimAlreadyRevoked;
        long deadlineMs;

        boolean headerSeen = false;
        boolean foundValidAutoCase = false;
        DonatorActionType victimActualWrongAction = null;
        boolean foundWordReasonManual = false;
        String manualWordReasonSnippet = "";

        PendingShistVerify(
                String donatorNick,
                String victimNick,
                DonatorActionType actionType,
                String issuedRule512_515,
                String targetPort,
                String offenseDate,
                LocalDateTime offenseDateTime,
                boolean victimAlreadyRevoked,
                long deadlineMs
        ) {
            this.donatorNick = donatorNick;
            this.victimNick = victimNick;
            this.actionType = actionType;
            this.issuedRule512_515 = issuedRule512_515;
            this.targetPort = targetPort;
            this.offenseDate = offenseDate;
            this.offenseDateTime = offenseDateTime;
            this.victimAlreadyRevoked = victimAlreadyRevoked;
            this.deadlineMs = deadlineMs;
        }
    }

    private static class PendingDonatorHistVerify {
        final String donatorNick;
        final String victimNick;
        final DonatorActionType actionType;
        final String overrideRuleWithDetails;
        final String details;
        final String targetPort;
        final String offenseDate;
        final LocalDateTime offenseDateTime;
        final boolean victimAlreadyRevoked;
        long deadlineMs;
        boolean headerSeen = false;
        boolean alreadyPunished = false;
        String existingPunishInfo = "";

        PendingDonatorHistVerify(
                String donatorNick,
                String victimNick,
                DonatorActionType actionType,
                String overrideRuleWithDetails,
                String details,
                String targetPort,
                String offenseDate,
                LocalDateTime offenseDateTime,
                boolean victimAlreadyRevoked,
                long deadlineMs
        ) {
            this.donatorNick = donatorNick;
            this.victimNick = victimNick;
            this.actionType = actionType;
            this.overrideRuleWithDetails = overrideRuleWithDetails;
            this.details = details;
            this.targetPort = targetPort;
            this.offenseDate = offenseDate;
            this.offenseDateTime = offenseDateTime;
            this.victimAlreadyRevoked = victimAlreadyRevoked;
            this.deadlineMs = deadlineMs;
        }
    }

    private static PendingChatPunishBuffer pendingChatPunish = null;
    private static PendingSpecialDonatorCheck pendingSpecialCheck = null;
    private static PendingShistVerify pendingShistVerify = null;
    private static PendingDonatorHistVerify pendingDonatorHistVerify = null;
    private static final Queue<PendingDonatorHistVerify> donatorHistVerifyQueue = new ArrayDeque<>();

    private static long ignoreListParsingUntilMs = 0L;
    private static String lastListOffenseDate = null;
    private static LocalDateTime lastListOffenseDateTime = null;
    private static boolean lastListAlreadyRevoked = false;
    private static final Map<String, Long> recentAutoDonatorHandled = new ConcurrentHashMap<>();

    // --- Авто 5.3: пассивный разбор авто-скана при входе -> /iphist только если >= 3 банов ---
    private static class PassiveJoinScan53 {
        final String targetNick;
        final List<String> bannedNicks = new ArrayList<>();
        long deadlineMs;

        PassiveJoinScan53(String targetNick, long deadlineMs) {
            this.targetNick = targetNick;
            this.deadlineMs = deadlineMs;
        }
    }

    private static class Iphist53Session {
        final String primaryNick;
        final List<String> accountsToCheck;
        int currentIndex = 0;
        String currentCheckingNick;
        final Map<String, Set<String>> subnetToBannedNicks = new LinkedHashMap<>();
        final Set<String> activeBannedSubnets = new LinkedHashSet<>();
        long stepDeadlineMs;

        Iphist53Session(String primaryNick, List<String> accountsToCheck) {
            this.primaryNick = primaryNick;
            this.accountsToCheck = accountsToCheck;
        }
    }

    private static PassiveJoinScan53 activePassiveScan53 = null;
    private static Iphist53Session activeIphist53Session = null;
    private static final Queue<Iphist53Session> iphist53Queue = new ArrayDeque<>();
    private static final Map<String, Long> recent53CheckedNicks = new ConcurrentHashMap<>();

    // --- Чит-радар (без Speed) ---
    private static class RadarTrack {
        Vec3 lastPos;
        float lastYaw;
        double jumpPeakY;
        boolean wasOnGround = true;
        int usingTicks = 0;
        long lastHurtMs = 0L;
        Vec3 hurtPos = null;
        long offhandEmptyMs = 0L;
        boolean hadTotem = false;
        long lastDecayMs = System.currentTimeMillis();
        final Map<String, Double> scores = new LinkedHashMap<>();
    }

    private static final Map<UUID, RadarTrack> radarTracks = new ConcurrentHashMap<>();
    private static Method cachedMainCameraMethod = null;
    private static boolean mainCameraMethodSearched = false;
    private static Method cachedCameraPosMethod = null;
    private static boolean cameraPosMethodSearched = false;
    private static Field cachedSwingingField = null;
    private static Field cachedSwingTimeField = null;
    private static boolean swingFieldsSearched = false;

    @Override
    public void onInitializeClient() {
        loadConfig();
        ensureStatsPeriodCurrent();
        DatabaseManager.verifySavedNickAsync();

        KeyMapping.Category modCategory = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "general")
        );

        int f8Code = InputConstants.getKey("key.keyboard.f8").getValue();
        int leftAltCode = InputConstants.getKey("key.keyboard.left.alt").getValue();

        toggleModKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.automoder.toggle",
                InputConstants.Type.KEYBOARD,
                f8Code,
                modCategory
        ));

        openMenuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.automoder.menu",
                InputConstants.Type.KEYBOARD,
                leftAltCode,
                modCategory
        ));

        registerCommands();
        registerTickListener();
        registerChatListener();
        registerHudRenderer();
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            // Основная команда /automoder
            dispatcher.register(ClientCommands.literal("automoder")
                    .executes(ctx -> {
                        Minecraft.getInstance().execute(() ->
                                Minecraft.getInstance().gui.setScreen(new AutoModerScreen()));
                        return 1;
                    })
                    .then(ClientCommands.literal("reg")
                            .then(ClientCommands.argument("nick", word())
                                    .executes(ctx -> {
                                        String nick = getString(ctx, "nick").trim();
                                        info("§7Проверка и привязка ника §e" + nick + " §7в базе данных...");
                                        DatabaseManager.registerNickAsync(nick).thenAccept(state ->
                                                Minecraft.getInstance().execute(() -> {
                                                    if (state == DatabaseManager.AuthState.AUTHORIZED) {
                                                        info("§aНик §e" + nick + " §aуспешно привязан!");
                                                    } else {
                                                        info("§cОшибка регистрации: §e" + DatabaseManager.getDetailedStatus());
                                                    }
                                                }));
                                        return 1;
                                    })))
                    .then(ClientCommands.literal("sync")
                            .executes(ctx -> {
                                DatabaseManager.syncAllAsync().thenRun(() ->
                                        Minecraft.getInstance().execute(() ->
                                                info("§aБаза обновлена! Хелперов: §e" + DatabaseManager.getHelpersSnapshot().size()
                                                        + "§a, заметок: §e" + DatabaseManager.getAllNotesSnapshot().size())));
                                return 1;
                            }))
                    .then(ClientCommands.literal("note")
                            .then(ClientCommands.argument("nick", word())
                                    .then(ClientCommands.argument("text", greedyString())
                                            .executes(ctx -> {
                                                saveNoteFromCommand(getString(ctx, "nick"), getString(ctx, "text"));
                                                return 1;
                                            }))))
                    .then(ClientCommands.literal("delnote")
                            .then(ClientCommands.argument("nick", word())
                                    .executes(ctx -> {
                                        deleteNoteFromCommand(getString(ctx, "nick"));
                                        return 1;
                                    })))
                    .then(ClientCommands.literal("admin")
                            .then(ClientCommands.argument("key", word())
                                    .then(ClientCommands.literal("addhelper")
                                            .then(ClientCommands.argument("nick", word())
                                                    .executes(ctx -> {
                                                        if (!DatabaseManager.checkAdminKey(getString(ctx, "key"))) {
                                                            info("§cНеверный админ-ключ.");
                                                            return 1;
                                                        }
                                                        String target = getString(ctx, "nick");
                                                        DatabaseManager.adminSetHelper(target, true);
                                                        info("§aИгрок §e" + target + " §aдобавлен в хелперы.");
                                                        return 1;
                                                    })))
                                    .then(ClientCommands.literal("delhelper")
                                            .then(ClientCommands.argument("nick", word())
                                                    .executes(ctx -> {
                                                        if (!DatabaseManager.checkAdminKey(getString(ctx, "key"))) {
                                                            info("§cНеверный админ-ключ.");
                                                            return 1;
                                                        }
                                                        String target = getString(ctx, "nick");
                                                        DatabaseManager.adminSetHelper(target, false);
                                                        info("§eИгрок §c" + target + " §eудалён из хелперов.");
                                                        return 1;
                                                    })))
                                    .then(ClientCommands.literal("unlock")
                                            .then(ClientCommands.argument("nick", word())
                                                    .executes(ctx -> {
                                                        if (!DatabaseManager.checkAdminKey(getString(ctx, "key"))) {
                                                            info("§cНеверный админ-ключ.");
                                                            return 1;
                                                        }
                                                        String target = getString(ctx, "nick");
                                                        DatabaseManager.adminUnlockNick(target);
                                                        info("§aОккупация ника §e" + target + " §aсброшена.");
                                                        return 1;
                                                    })))))
            );

            // Проверка аккаунта на передачу: /ipcheck <ник> и /ipcheck stop
            dispatcher.register(ClientCommands.literal("ipcheck")
                    .then(ClientCommands.literal("stop")
                            .executes(ctx -> {
                                stopAccountIpCheck();
                                return 1;
                            }))
                    .then(ClientCommands.argument("target", word())
                            .executes(ctx -> {
                                String arg = getString(ctx, "target").trim();
                                if (arg.equalsIgnoreCase("stop") || arg.equalsIgnoreCase("отмена")) {
                                    stopAccountIpCheck();
                                } else {
                                    startAccountIpCheck(arg);
                                }
                                return 1;
                            })));

            // Система /note, /delnote, /notes
            dispatcher.register(ClientCommands.literal("note")
                    .then(ClientCommands.argument("nick", word())
                            .executes(ctx -> {
                                String target = getString(ctx, "nick").trim();
                                DatabaseManager.PlayerNote note = DatabaseManager.getNote(target);
                                if (note == null) {
                                    info("§7Заметок для игрока §e" + target + " §7не найдено.");
                                } else {
                                    info("§d[Заметка] §e" + note.nick() + "§7: §f" + note.text() + " §8(от " + note.author() + ")");
                                }
                                return 1;
                            })
                            .then(ClientCommands.argument("text", greedyString())
                                    .executes(ctx -> {
                                        saveNoteFromCommand(getString(ctx, "nick"), getString(ctx, "text"));
                                        return 1;
                                    }))));

            dispatcher.register(ClientCommands.literal("delnote")
                    .then(ClientCommands.argument("nick", word())
                            .executes(ctx -> {
                                deleteNoteFromCommand(getString(ctx, "nick"));
                                return 1;
                            })));

            dispatcher.register(ClientCommands.literal("notes")
                    .executes(ctx -> {
                        Collection<DatabaseManager.PlayerNote> notes = DatabaseManager.getAllNotesSnapshot();
                        if (notes.isEmpty()) {
                            info("§7Список заметок пуст.");
                            return 1;
                        }
                        info("§d§lАктивные заметки на игроков (" + notes.size() + "):");
                        for (DatabaseManager.PlayerNote n : notes) {
                            info("§8• §e" + n.nick() + "§7: §f" + n.text() + " §8(" + n.author() + ")");
                        }
                        return 1;
                    }));

            // Лог нарушений чата /qq
            dispatcher.register(ClientCommands.literal("qq")
                    .executes(ctx -> {
                        List<ChatViolationEntry> snapshot;
                        synchronized (chatViolationLogs) {
                            if (chatViolationLogs.isEmpty()) {
                                info("§7Зафиксированных нарушений чата пока нет.");
                                return 1;
                            }
                            int start = Math.max(0, chatViolationLogs.size() - 10);
                            snapshot = new ArrayList<>(chatViolationLogs.subList(start, chatViolationLogs.size()));
                        }

                        info("§6§lПоследние нарушения чата:");
                        for (ChatViolationEntry e : snapshot) {
                            String st = e.punished ? "§a[Выдано]" : "§c[" + e.rule + "]";
                            String safeSnippet = e.snippet != null ? e.snippet : "";
                            info("§8[" + e.time + "] " + st + " §e" + e.nick + "§7: §f" + safeSnippet);
                        }
                        return 1;
                    }));

            // Проверка на читы /ww и /wwban
            dispatcher.register(ClientCommands.literal("ww")
                    .then(ClientCommands.argument("nick", word())
                            .executes(ctx -> {
                                startCheatCheck(getString(ctx, "nick").trim());
                                return 1;
                            })));

            dispatcher.register(ClientCommands.literal("wwban")
                    .then(ClientCommands.argument("nick", word())
                            .then(ClientCommands.argument("reason", greedyString())
                                    .executes(ctx -> {
                                        String nick = getString(ctx, "nick").trim();
                                        String reason = getString(ctx, "reason").trim();
                                        executeCheatCheckBan(nick, reason);
                                        return 1;
                                    }))));
        });
    }

    // =========================================================================
    // ПРОВЕРКА АККАУНТА НА ПЕРЕДАЧУ (/IPCHECK <НИК> И /IPCHECK STOP)
    // =========================================================================

    public static void startAccountIpCheck(String targetNick) {
        if (targetNick == null || targetNick.isBlank()) return;
        String nick = targetNick.trim();

        pendingAccountIpCheck = new PendingAccountIpCheck(nick, System.currentTimeMillis() + 3200L);
        ignoreListParsingUntilMs = System.currentTimeMillis() + 3500L;

        info("§b[IP-Check] §7Запускаю проверку аккаунта §e" + nick + " §7(остановить: §e/ipcheck stop§7)...");
        enqueueCommand("alts " + nick);
        enqueueCommand("iphist " + nick);
    }

    public static void stopAccountIpCheck() {
        PendingAccountIpCheck chk = pendingAccountIpCheck;
        if (chk == null) {
            info("§7[IP-Check] Активная проверка сейчас не запущена.");
            return;
        }
        pendingAccountIpCheck = null;
        ignoreListParsingUntilMs = 0L;
        commandQueue.removeIf(cmd -> cmd.toLowerCase(Locale.ROOT).startsWith("iphist " + chk.targetNick.toLowerCase(Locale.ROOT)));
        info("§e[IP-Check] §7Проверка аккаунта §e" + chk.targetNick + " §7принудительно остановлена (проверено стр.: §e" + chk.currentPage + "§7).");
    }

    private boolean handleAccountIpCheckChatLine(String raw, long now) {
        PendingAccountIpCheck chk = pendingAccountIpCheck;
        if (chk == null) return false;

        String cleanLine = raw.replaceFirst("^\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*", "").trim();
        String lower = cleanLine.toLowerCase(Locale.ROOT);
        String targetLower = chk.targetNick.toLowerCase(Locale.ROOT);

        Matcher hM = IPHIST_HEADER_PATTERN.matcher(cleanLine);
        if (hM.find() && hM.group(1).equalsIgnoreCase(chk.targetNick)) {
            ignoreListParsingUntilMs = now + 2200L;
            chk.headerSeenOnCurrentPage = true;
            chk.pageDeadlineMs = now + 900L;

            Matcher pM = IPHIST_PAGE_PATTERN.matcher(cleanLine);
            if (pM.find()) {
                try {
                    int parsedCur = Integer.parseInt(pM.group(1));
                    int parsedTotal = Integer.parseInt(pM.group(2));
                    if (parsedCur > 0) chk.currentPage = parsedCur;
                    if (parsedTotal > 0) {
                        chk.totalPages = parsedTotal;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return true;
        }

        Matcher pM = IPHIST_PAGE_PATTERN.matcher(cleanLine);
        if (pM.find() && chk.headerSeenOnCurrentPage) {
            ignoreListParsingUntilMs = now + 2000L;
            chk.pageDeadlineMs = now + 850L;
            try {
                int parsedCur = Integer.parseInt(pM.group(1));
                int parsedTotal = Integer.parseInt(pM.group(2));
                if (parsedCur > 0) chk.currentPage = parsedCur;
                if (parsedTotal > 0) {
                    chk.totalPages = parsedTotal;
                }
            } catch (NumberFormatException ignored) {
            }
            return true;
        }

        Matcher entryM = IPHIST_ENTRY_PATTERN.matcher(cleanLine);
        if (entryM.find()) {
            String rowNick = entryM.group(1);
            String ip = entryM.group(2);
            int count = 1;
            if (entryM.group(3) != null) {
                try {
                    count = Integer.parseInt(entryM.group(3));
                } catch (NumberFormatException ignored) {
                }
            }

            if (rowNick.equalsIgnoreCase(chk.targetNick) || chk.headerSeenOnCurrentPage) {
                ignoreListParsingUntilMs = now + 2000L;
                chk.entriesSeenOnCurrentPage = true;
                chk.pageDeadlineMs = now + 750L;

                if (!chk.ipCounts.containsKey(ip)) {
                    chk.ipOrder.add(ip);
                    chk.ipCounts.put(ip, count);
                } else {
                    chk.ipCounts.put(ip, Math.max(chk.ipCounts.get(ip), count));
                }
                return true;
            }
        }

        if ((lower.contains("твинк") || lower.contains("аккаунт") || lower.contains("alts")) && lower.contains(targetLower)) {
            ignoreListParsingUntilMs = now + 1500L;
            chk.pageDeadlineMs = now + 1000L;
            Matcher nickM = Pattern.compile("\\b([" + NICK_CHARS + "]{3,24})\\b").matcher(cleanLine);
            while (nickM.find()) {
                String n = nickM.group(1);
                String nl = n.toLowerCase(Locale.ROOT);
                if (!nl.equals(targetLower) && !nl.equals("игрок") && !nl.equals("игрока")
                        && !nl.equals("твинки") && !nl.equals("аккаунты") && !nl.equals("история")
                        && !chk.foundAlts.contains(n)) {
                    chk.foundAlts.add(n);
                }
            }
            return true;
        }

        return false;
    }

    private void onAccountIpCheckPageTimeout(long now) {
        PendingAccountIpCheck chk = pendingAccountIpCheck;
        if (chk == null || chk.checkingGeoInProgress) return;

        List<String> newIps = new ArrayList<>();
        for (String ip : chk.ipOrder) {
            if (!chk.checkedIps.contains(ip)) {
                newIps.add(ip);
            }
        }

        if (!newIps.isEmpty()) {
            chk.checkingGeoInProgress = true;
            chk.pageDeadlineMs = now + 6000L;

            List<CompletableFuture<IpGeoInfo>> futures = new ArrayList<>();
            for (String ip : newIps) {
                chk.checkedIps.add(ip);
                futures.add(lookupIpGeoAsync(ip));
            }

            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).thenRun(() -> {
                List<IpGeoInfo> batch = new ArrayList<>();
                for (CompletableFuture<IpGeoInfo> f : futures) {
                    IpGeoInfo g = f.join();
                    if (g != null && g.valid()) {
                        batch.add(g);
                    }
                }

                Minecraft.getInstance().execute(() -> {
                    PendingAccountIpCheck active = pendingAccountIpCheck;
                    if (active == null || active != chk) return;
                    active.checkingGeoInProgress = false;

                    for (IpGeoInfo g : batch) {
                        if (g.vpnOrHosting()) continue;
                        int cnt = active.ipCounts.getOrDefault(g.ip(), 1);
                        if (active.mainGeo == null) {
                            active.mainGeo = g;
                            active.mainIpCount = cnt;
                        } else if (cnt > 1 && cnt > active.mainIpCount) {
                            active.mainGeo = g;
                            active.mainIpCount = cnt;
                        }
                    }

                    if (active.mainGeo != null) {
                        for (IpGeoInfo other : batch) {
                            if (other.ip().equals(active.mainGeo.ip()) || other.vpnOrHosting()) continue;

                            double distKm = haversineKm(active.mainGeo.lat(), active.mainGeo.lon(), other.lat(), other.lon());
                            if (distKm >= 400.0) {
                                pendingAccountIpCheck = null;
                                int mainCnt = active.ipCounts.getOrDefault(active.mainGeo.ip(), 1);
                                int otherCnt = active.ipCounts.getOrDefault(other.ip(), 1);

                                info("§c§l[ПЕРЕДАЧА АККАУНТА] §e" + active.targetNick
                                        + " §7(найдено на стр. " + active.currentPage + ", расстояние: §c" + Math.round(distKm) + " км§7)");
                                info("§7  • Основной IP: §f" + active.mainGeo.ip() + " §8(x" + mainCnt + ") §7— §a"
                                        + active.mainGeo.city() + ", " + active.mainGeo.country() + " §8(" + active.mainGeo.isp() + ")");
                                info("§7  • Подозрит. IP: §f" + other.ip() + " §8(x" + otherCnt + ") §7— §c"
                                        + other.city() + ", " + other.country() + " §8(" + other.isp() + ")");
                                recordActionLog(active.targetNick, "IP-Check (" + Math.round(distKm) + " км)", active.mainGeo.ip() + " ↔ " + other.ip());
                                return;
                            }
                        }
                    }

                    advanceToNextIpHistPage(active, System.currentTimeMillis());
                });
            });
            return;
        }

        advanceToNextIpHistPage(chk, now);
    }

    private void advanceToNextIpHistPage(PendingAccountIpCheck chk, long now) {
        int nextPage = chk.currentPage + 1;
        int limit = (chk.totalPages > 1)
                ? Math.min(chk.totalPages, chk.maxPagesToScan)
                : chk.maxPagesToScan;

        if (chk.headerSeenOnCurrentPage && chk.entriesSeenOnCurrentPage && nextPage <= limit) {
            chk.currentPage = nextPage;
            chk.headerSeenOnCurrentPage = false;
            chk.entriesSeenOnCurrentPage = false;
            chk.pageDeadlineMs = now + 2200L;
            ignoreListParsingUntilMs = now + 2500L;
            enqueueCommand("iphist " + chk.targetNick + " " + nextPage);
            return;
        }

        pendingAccountIpCheck = null;
        if (chk.ipOrder.isEmpty()) {
            info("§e[IP-Check] §7Не удалось получить список IP для §e" + chk.targetNick + "§7.");
        } else if (chk.mainGeo == null) {
            info("§e[IP-Check] §7Проверено стр.: §e" + chk.currentPage + "§7. Все найденные IP у §e" + chk.targetNick + " §7определились как VPN/хостинг.");
            for (String ip : chk.ipOrder) {
                IpGeoInfo g = geoCache.get(ip);
                if (g != null) {
                    info("§8  • §f" + ip + " §7— " + g.city() + ", " + g.country() + " §8[" + g.isp() + "]");
                }
            }
        } else {
            int mainCnt = chk.ipCounts.getOrDefault(chk.mainGeo.ip(), 1);
            info("§a[IP-Check] §7Проверено стр.: §e" + chk.currentPage + " §7(уникальных IP: §e" + chk.ipOrder.size() + "§7). Подозрительных входов (≥ 400 км) не найдено.");
            info("§7  • Основной IP: §f" + chk.mainGeo.ip() + " §8(x" + mainCnt + ") §7— §b"
                    + chk.mainGeo.city() + ", " + chk.mainGeo.country() + " §8[" + chk.mainGeo.isp() + "]");
        }
    }

    private static CompletableFuture<IpGeoInfo> lookupIpGeoAsync(String ip) {
        IpGeoInfo cached = geoCache.get(ip);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }

        return CompletableFuture.supplyAsync(() -> {
            if (config.twoIpToken != null && !config.twoIpToken.isBlank()) {
                try {
                    String url = "https://api.2ip.io/geo/" + ip + "?token=" + config.twoIpToken.trim();
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(5))
                            .header("User-Agent", "AutoModer/1.0")
                            .GET()
                            .build();
                    HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (resp.statusCode() == 200) {
                        JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                        String city = obj.has("city") && !obj.get("city").isJsonNull() ? obj.get("city").getAsString() : "Неизвестно";
                        String country = obj.has("country") && !obj.get("country").isJsonNull() ? obj.get("country").getAsString() : "";
                        double lat = obj.has("lat") && !obj.get("lat").isJsonNull() ? obj.get("lat").getAsDouble() : 0.0;
                        double lon = obj.has("lon") && !obj.get("lon").isJsonNull() ? obj.get("lon").getAsDouble() : 0.0;
                        String isp = "";
                        if (obj.has("asn") && obj.get("asn").isJsonObject()) {
                            JsonObject asn = obj.getAsJsonObject("asn");
                            if (asn.has("name") && !asn.get("name").isJsonNull()) {
                                isp = asn.get("name").getAsString();
                            }
                        }
                        if (lat != 0.0 || lon != 0.0) {
                            IpGeoInfo res = new IpGeoInfo(ip, country, city, isp, lat, lon, isVpnIspName(isp), true);
                            geoCache.put(ip, res);
                            return res;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            try {
                String url = "http://ip-api.com/json/" + ip + "?lang=ru&fields=status,country,city,isp,as,lat,lon,proxy,mobile";
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(5))
                        .header("User-Agent", "AutoModer/1.0")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) {
                    JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                    if (obj.has("status") && "success".equalsIgnoreCase(obj.get("status").getAsString())) {
                        String country = obj.has("country") ? obj.get("country").getAsString() : "";
                        String city = obj.has("city") ? obj.get("city").getAsString() : "Неизвестно";
                        String isp = obj.has("isp") ? obj.get("isp").getAsString() : "";
                        String as = obj.has("as") ? obj.get("as").getAsString() : "";
                        double lat = obj.has("lat") ? obj.get("lat").getAsDouble() : 0.0;
                        double lon = obj.has("lon") ? obj.get("lon").getAsDouble() : 0.0;
                        boolean proxy = obj.has("proxy") && obj.get("proxy").getAsBoolean();
                        boolean mobile = obj.has("mobile") && obj.get("mobile").getAsBoolean();
                        boolean isVpn = !mobile && (proxy || isVpnIspName(isp + " " + as));

                        IpGeoInfo res = new IpGeoInfo(ip, country, city, isp, lat, lon, isVpn, true);
                        geoCache.put(ip, res);
                        return res;
                    }
                }
            } catch (Exception ignored) {
            }

            return new IpGeoInfo(ip, "", "", "", 0.0, 0.0, false, false);
        });
    }

    private static boolean isVpnIspName(String isp) {
        if (isp == null || isp.isBlank()) return false;
        String s = isp.toLowerCase(Locale.ROOT);
        if (s.contains("rostelecom") || s.contains("mts") || s.contains("megafon")
                || s.contains("beeline") || s.contains("vimpelcom") || s.contains("tele2")
                || s.contains("t2 mobile") || s.contains("yota") || s.contains("er-telecom")
                || s.contains("dom.ru") || s.contains("ttk") || s.contains("transtelecom")
                || s.contains("kyivstar") || s.contains("vodafone") || s.contains("lifecell")
                || s.contains("beltelecom") || s.contains("kazakhtelecom")) {
            return false;
        }
        return s.contains("vpn") || s.contains("proxy")
                || s.contains("ovh") || s.contains("hetzner") || s.contains("digitalocean")
                || s.contains("amazon") || s.contains("google cloud")
                || s.contains("microsoft azure") || s.contains("cloudflare")
                || s.contains("mullvad") || s.contains("nordvpn") || s.contains("surfshark")
                || s.contains("proton") || s.contains("vultr") || s.contains("linode")
                || s.contains("contabo") || s.contains("aeza") || s.contains("selectel")
                || s.contains("timeweb") || s.contains("firstbyte") || s.contains("datacenter");
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return r * c;
    }

    // =========================================================================
    // ЗАМЕТКИ И ПРОВЕРКИ 5.1 (/WW)
    // =========================================================================

    public static void saveNoteFromCommand(String target, String text) {
        if (target == null || target.isBlank() || text == null || text.isBlank()) return;
        String cleanTarget = target.trim();
        String cleanText = text.trim();
        String author = (config.myNick != null && !config.myNick.isBlank()) ? config.myNick : "Staff";
        DatabaseManager.saveSharedNoteAsync(cleanTarget, cleanText, author).thenAccept(ok ->
                Minecraft.getInstance().execute(() -> {
                    if (ok) {
                        info("§a[Заметка] §7Сохранено для §e" + cleanTarget + "§7: §f" + cleanText);
                    } else {
                        info("§c[Заметка] §7Не удалось сохранить заметку в базу.");
                    }
                }));
    }

    public static void deleteNoteFromCommand(String target) {
        if (target == null || target.isBlank()) return;
        String cleanTarget = target.trim();
        DatabaseManager.deleteSharedNoteAsync(cleanTarget).thenAccept(ok ->
                Minecraft.getInstance().execute(() -> {
                    if (ok) {
                        info("§e[Заметка] §7Заметка для §e" + cleanTarget + " §7удалена.");
                    } else {
                        info("§c[Заметка] §7Ошибка удаления или заметка не найдена.");
                    }
                }));
    }

    public static void startCheatCheck(String targetNick) {
        if (targetNick == null || targetNick.isBlank()) return;
        String nick = targetNick.trim();
        String ds = getDiscordNick();

        enqueueCommand("tpohere " + nick);
        enqueueCommand("freezetroll " + nick);
        enqueueCommand("effect clear " + nick);

        String chatCallMsg = nick + " Приветствую, необходимо добавиться в дискорд для проведения проверки на запрещённые модификаторы, юз: "
                + ds + " | У вас есть 5 минут чтобы оставить заявку | В Случае ОТКАЗА/ИГНОРИРОВАНИЯ просьбы пройти на проверку = моментальная блокировка";
        plainChatQueue.offer(chatCallMsg);

        activeCheatCheck = new ActiveCheatCheck(nick, 5 * 60 * 1000L);

        ensureStatsPeriodCurrent();
        config.dailyChecks++;
        config.weeklyChecks++;
        saveConfig();
        recordActionLog(nick, "5.1 (/ww)", "/tpohere + /freezetroll + /effect clear + чат");
        info("§a[Проверка 5.1] §7Игрок §e" + nick + " §7вызван на проверку (ДС: §b" + ds + "§7). Таймер: §e05:00");
    }

    public static void executeCheatCheckBan(String targetNick, String reasonDetails) {
        if (targetNick == null || targetNick.isBlank()) return;
        String nick = targetNick.trim();
        if (activeCheatCheck != null && activeCheatCheck.targetNick.equalsIgnoreCase(nick)) {
            activeCheatCheck = null;
        }
        String suffix = (reasonDetails != null && !reasonDetails.isBlank()) ? " (" + reasonDetails + ")" : "";
        String cmd = "ban " + nick + " 14d 5.1" + suffix;
        enqueueCommand(cmd);
        incrementBanStat();
        recordActionLog(nick, "5.1", "/" + cmd);
        info("§c[Проверка 5.1] §7Игрок §e" + nick + " §7забанен: §c/" + cmd);
    }

    public static void finishCheatCheckWithBan() {
        if (activeCheatCheck == null) return;
        String reason = !activeCheatCheck.pendingBanReason.isEmpty() ? activeCheatCheck.pendingBanReason : "5.1";
        executeCheatCheckBan(activeCheatCheck.targetNick, reason.equals("5.1") ? "" : reason);
    }

    public static void releaseCheatCheck() {
        if (activeCheatCheck == null) return;
        String nick = activeCheatCheck.targetNick;
        activeCheatCheck = null;
        enqueueCommand("freezetroll " + nick);
        info("§a[Проверка 5.1] §7Игрок §e" + nick + " §7отпущен с проверки.");
    }

    private void registerTickListener() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            long now = System.currentTimeMillis();

            if (client.player != null && client.level != null) {
                if (lastPlaytimeTickMs > 0L) {
                    long delta = now - lastPlaytimeTickMs;
                    if (delta > 0L && delta < 5000L) {
                        ensureStatsPeriodCurrent();
                        config.dailyPlaytimeMs += delta;
                        config.weeklyPlaytimeMs += delta;
                    }
                }
                lastPlaytimeTickMs = now;
            } else {
                lastPlaytimeTickMs = 0L;
            }

            while (toggleModKey.consumeClick()) {
                if (!DatabaseManager.isAuthorized()) {
                    info("§cСначала привяжите ник: §e/automoder reg <ник>");
                } else {
                    config.enabled = !config.enabled;
                    saveConfig();
                    info("§6AutoModer: " + (config.enabled ? "§aВКЛЮЧЁН" : "§cВЫКЛЮЧЕН"));
                }
            }

            while (openMenuKey.consumeClick()) {
                if (client.gui.screen() == null) {
                    client.gui.setScreen(new AutoModerScreen());
                }
            }

            if (client.getConnection() != null && (now - lastCommandSentMs) >= 650L) {
                if (!commandQueue.isEmpty()) {
                    String cmd = commandQueue.poll();
                    if (cmd != null && !cmd.isBlank()) {
                        client.getConnection().sendCommand(cmd.startsWith("/") ? cmd.substring(1) : cmd);
                        lastCommandSentMs = now;
                    }
                } else if (!plainChatQueue.isEmpty()) {
                    String chatMsg = plainChatQueue.poll();
                    if (chatMsg != null && !chatMsg.isBlank()) {
                        client.getConnection().sendChat(chatMsg);
                        lastCommandSentMs = now;
                    }
                }
            }

            if (pendingAccountIpCheck != null && now >= pendingAccountIpCheck.pageDeadlineMs) {
                onAccountIpCheckPageTimeout(now);
            }

            if (activeCheatCheck != null) {
                if ((now - activeCheatCheck.lastSeenCheckMs) >= 30_000L && !activeCheatCheck.targetLeftServer) {
                    activeCheatCheck.lastSeenCheckMs = now;
                    enqueueCommand("seen " + activeCheatCheck.targetNick);
                }
                if (!activeCheatCheck.timerExpired && activeCheatCheck.getRemainingMs() == 0L) {
                    activeCheatCheck.timerExpired = true;
                    activeCheatCheck.pendingBanReason = "игнор проверки";
                    sendClickableBanPrompt(
                            "§c[Проверка 5.1] §7Время проверки игрока §e" + activeCheatCheck.targetNick + " §7(05:00) истекло! ",
                            activeCheatCheck.targetNick,
                            "игнор проверки"
                    );
                }
            }

            if (!config.enabled || !DatabaseManager.isAuthorized()) {
                return;
            }

            if (pendingRealnamePunish != null && now >= pendingRealnamePunish.deadlineMs) {
                PendingRealnamePunish pr = pendingRealnamePunish;
                pendingRealnamePunish = null;
                info("§e[Realname] §7Не удалось определить настоящий ник для §f~" + pr.displayNickNoTilde + "§7.");
            }

            if (pendingChatPunish != null && (now - pendingChatPunish.createdMs) >= config.waitSeconds * 1000L) {
                PendingChatPunishBuffer buf = pendingChatPunish;
                pendingChatPunish = null;
                markAutoDonatorHandled(buf.issuerNick, buf.victimNick, now);
                startDonatorHistVerification(buf.issuerNick, buf.victimNick, buf.actionType, null, "не указана причина", buf.port, buf.chatDate, buf.chatDateTime, false, now);
            }

            if (pendingSpecialCheck != null && now >= pendingSpecialCheck.deadlineMs) {
                finalizeSpecialDonatorCheck(now);
            }

            if (pendingShistVerify != null && now >= pendingShistVerify.deadlineMs) {
                finalizeShistVerify(now);
            }

            if (pendingDonatorHistVerify != null && now >= pendingDonatorHistVerify.deadlineMs) {
                finalizeDonatorHistVerify();
            }

            if (pendingDonatorHistVerify == null && !donatorHistVerifyQueue.isEmpty()) {
                PendingDonatorHistVerify nextHist = donatorHistVerifyQueue.poll();
                if (nextHist != null) {
                    launchDonatorHistVerificationNow(nextHist, now);
                }
            }

            if (activePassiveScan53 != null && now >= activePassiveScan53.deadlineMs) {
                finalizePassiveJoinScan53(now);
            }

            if (activeIphist53Session != null && now >= activeIphist53Session.stepDeadlineMs) {
                advanceIphist53Session(now);
            }

            if (activeIphist53Session == null && pendingAccountIpCheck == null && !iphist53Queue.isEmpty()) {
                activeIphist53Session = iphist53Queue.poll();
                if (activeIphist53Session != null) {
                    advanceIphist53Session(now);
                }
            }

            checkClipboard(client, now);

            if (config.cheatRadarEnabled && client.level != null && client.player != null) {
                tickCheatRadar(client, now);
            }
        });
    }

    private void registerChatListener() {
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            String raw = stripFormatting(message.getString()).trim();
            if (raw.isEmpty()) return;

            long now = System.currentTimeMillis();
            String rawFormatted = getFormattedMessageText(message);

            if (activeCheatCheck != null && !activeCheatCheck.targetLeftServer) {
                String lower = raw.toLowerCase(Locale.ROOT);
                String tLower = activeCheatCheck.targetNick.toLowerCase(Locale.ROOT);
                if (lower.contains(tLower) && (lower.contains("вышел с сервера") || lower.contains("покинул игру") || lower.contains("оффлайн"))) {
                    activeCheatCheck.targetLeftServer = true;
                    activeCheatCheck.pendingBanReason = "лив с проверки";
                    sendClickableBanPrompt(
                            "§c[Проверка 5.1] §e" + activeCheatCheck.targetNick + " §cвышел с сервера во время проверки! ",
                            activeCheatCheck.targetNick,
                            "лив с проверки"
                    );
                }
            }

            if (pendingAccountIpCheck != null && handleAccountIpCheckChatLine(raw, now)) {
                return;
            }

            if (pendingRealnamePunish != null && handleRealnameChatLine(raw)) {
                return;
            }

            if (config.enabled && DatabaseManager.isAuthorized() && config.autoCheck53) {
                if (handlePassiveJoinScan53Line(raw, rawFormatted, now)) {
                    return;
                }
                if (activeIphist53Session != null && handleIphist53ChatLine(raw, now)) {
                    return;
                }
            }

            if (pendingSpecialCheck != null && handleSpecialCheckChatLine(raw, now)) {
                return;
            }
            if (pendingShistVerify != null && handleShistVerifyChatLine(raw, now)) {
                return;
            }
            if (pendingDonatorHistVerify != null && handleDonatorHistVerifyChatLine(raw, now)) {
                return;
            }

            if (raw.contains("зашел на сервер") || raw.contains("зашёл на сервер")) {
                Matcher nm = Pattern.compile("([" + NICK_CHARS + "]{2,24})(?:\\s*\\([^)]+\\))?\\s+заш[её]л\\s+на\\s+сервер", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
                if (nm.find()) {
                    String joinedNick = nm.group(1);

                    DatabaseManager.PlayerNote note = DatabaseManager.getNote(joinedNick);
                    if (note != null) {
                        info("§d[Заметка] §e" + note.nick() + "§7: §f" + note.text() + " §8(от " + note.author() + ")");
                    }
                }
            }

            if (pendingChatPunish != null) {
                Matcher reasonM = DONATOR_REASON_PATTERN.matcher(raw);
                if (reasonM.find()) {
                    PendingChatPunishBuffer buf = pendingChatPunish;
                    pendingChatPunish = null;
                    String reason = cleanReasonText(reasonM.group(1));
                    markAutoDonatorHandled(buf.issuerNick, buf.victimNick, now);
                    lastListOffenseDate = buf.chatDate;
                    lastListOffenseDateTime = buf.chatDateTime;
                    routeDonatorPunishmentWithSpecialChecks(buf.issuerNick, buf.victimNick, buf.actionType, reason, buf.port, now);
                    lastListOffenseDate = null;
                    lastListOffenseDateTime = null;
                    return;
                }
            }

            if (config.enabled && DatabaseManager.isAuthorized() && config.autoPunishDonators) {
                if (tryHandleIncomingChatOrListDonatorPunish(raw, now)) {
                    return;
                }
            }

            Matcher chatM = CHAT_MSG_PATTERN.matcher(raw);
            if (chatM.find()) {
                String sender = chatM.group(1).trim();
                String text = chatM.group(2).trim();
                if (!sender.isEmpty() && !isSystemOrStaffIssuer("", sender.replace("~", ""))) {
                    analyzeChatMessage(sender, text);
                }
            }
        });
    }

    private static void sendClickableBanPrompt(String prefixMsg, String targetNick, String reason) {
        String cmd = "/wwban " + targetNick + " " + reason;
        MutableComponent base = Component.literal("§8[§6AutoModer§8] §r" + prefixMsg);
        MutableComponent btn = Component.literal("§c§l[ЗАБАНИТЬ ПО 5.1]");

        try {
            ClickEvent clickEvent = createRunCommandClickEvent(cmd);
            if (clickEvent != null) {
                btn.setStyle(Style.EMPTY.withClickEvent(clickEvent));
            }
        } catch (Exception ignored) {
        }

        base.append(btn).append(Component.literal(" §8(" + cmd + ")"));
        sendClientChatComponent(base);
    }

    private static ClickEvent createRunCommandClickEvent(String command) {
        try {
            for (Class<?> inner : ClickEvent.class.getDeclaredClasses()) {
                if (inner.getSimpleName().equals("RunCommand")) {
                    Constructor<?> ctor = inner.getDeclaredConstructor(String.class);
                    ctor.setAccessible(true);
                    return (ClickEvent) ctor.newInstance(command);
                }
            }
            for (Constructor<?> ctor : ClickEvent.class.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 2 && p[1] == String.class) {
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Object actionEnum = Enum.valueOf((Class<Enum>) p[0], "RUN_COMMAND");
                    ctor.setAccessible(true);
                    return (ClickEvent) ctor.newInstance(actionEnum, command);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean handleRealnameChatLine(String raw) {
        PendingRealnamePunish pr = pendingRealnamePunish;
        if (pr == null) return false;

        Pattern p1 = Pattern.compile(
                "(?:игрок|ник)?\\s*~?" + Pattern.quote(pr.displayNickNoTilde) + "\\s+(?:является|это|принадлежит(?:\\s+игроку)?|—|-)\\s+([" + NICK_CHARS + "]{2,24})",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        );
        Pattern p2 = Pattern.compile(
                "(?:настоящий\\s+ник|realname)\\s*:?\\s*([" + NICK_CHARS + "]{2,24})",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        );

        String realNick = null;
        Matcher m1 = p1.matcher(raw);
        if (m1.find()) {
            realNick = m1.group(1);
        } else {
            Matcher m2 = p2.matcher(raw);
            if (m2.find()) {
                realNick = m2.group(1);
            }
        }

        if (realNick != null && !realNick.isBlank()) {
            pendingRealnamePunish = null;
            info("§a[Realname] §7Ник §f~" + pr.displayNickNoTilde + " §7→ настоящий ник §e" + realNick);
            executeResolvedViolationPunishment(realNick, pr.rule, pr.duration);
            return true;
        }
        return false;
    }

    private void analyzeChatMessage(String sender, String text) {
        String timeStr = LocalTime.now().format(TIME_FMT);
        String safeText = text.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        if (safeText.length() > 110) {
            safeText = safeText.substring(0, 110) + "...";
        }

        String cleanSender = sender.replace("~", "");
        if (WARP_CLAN_PROMO_98.matcher(text).find() && !DatabaseManager.isHelper(cleanSender)) {
            addChatViolationEntry(new ChatViolationEntry(timeStr, sender, "9.8", safeText, false));
            return;
        }

        String rule = detectChatViolationRule(text);
        if (rule != null) {
            addChatViolationEntry(new ChatViolationEntry(timeStr, sender, rule, safeText, false));
            DatabaseManager.PlayerNote note = DatabaseManager.getNote(cleanSender);
            String noteBadge = (note != null) ? " §d[Заметка: " + note.text() + "]" : "";
            info("§c[Чат " + rule + "] §e" + sender + "§7: §f" + safeText + noteBadge);
        }
    }

    private static void addChatViolationEntry(ChatViolationEntry entry) {
        synchronized (chatViolationLogs) {
            chatViolationLogs.add(entry);
            while (chatViolationLogs.size() > 100) {
                chatViolationLogs.remove(0);
            }
        }
    }

    private String detectChatViolationRule(String text) {
        if (CHEAT_CONFESSION_51.matcher(text).find()) return "5.1";
        if (FAMILY_INSULT_63.matcher(text).find()) return "6.3";
        if (STAFF_INSULT_62.matcher(text).find()) return "6.2";
        if (PROMO_MC_SERVER_75.matcher(text).find()) return "7.5";
        if (PROMO_TG_DC_74.matcher(text).find()) return "7.4";
        if (SERVER_INSULT_77.matcher(text).find()) return "7.7";
        if (BEGGING_73.matcher(text).find()) return "7.3";
        if (INSULT_HUMILIATION_THREAT_61.matcher(text).find()) return "6.1";
        return null;
    }

    // =========================================================================
    // ПРОВЕРКА БУФЕРА ОБМЕНА (КОПИРОВАНИЕ ИЗ ЧАТА И ЛИСТОВ НАКАЗАНИЙ)
    // =========================================================================

    private void checkClipboard(Minecraft client, long now) {
        if (client.keyboardHandler == null) return;
        String clip;
        try {
            clip = client.keyboardHandler.getClipboard();
        } catch (Exception e) {
            return;
        }
        if (clip == null || clip.isBlank() || clip.equals(lastClipboardText)) return;
        lastClipboardText = clip;

        String clean = stripFormatting(clip).trim();
        if (clean.isEmpty()) return;

        if (tryHandleCopiedPunishmentFromClipboard(clean, now)) {
            return;
        }

        if (tryStart53FromScanText(clean)) {
            return;
        }

        String[] lines = clean.split("\\R");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            Matcher chatM = CHAT_MSG_PATTERN.matcher(trimmed);
            if (!chatM.find()) continue;

            String rawSender = chatM.group(1).trim();
            boolean hasCustomNick = rawSender.startsWith("~");
            String senderClean = rawSender.replace("~", "").trim();
            String msgText = chatM.group(2).trim();

            if (senderClean.isEmpty() || isSystemOrStaffIssuer("", senderClean)) continue;

            String rule = detectChatViolationRule(msgText);
            if (rule == null && WARP_CLAN_PROMO_98.matcher(msgText).find() && !DatabaseManager.isHelper(senderClean)) {
                rule = "9.8";
            }
            if (rule == null) continue;

            String dur = switch (rule) {
                case "5.1" -> "14d";
                case "6.3", "7.7" -> "12h";
                case "6.2" -> "6h";
                case "7.4", "7.5" -> "1d";
                case "7.3" -> "30m";
                case "9.8" -> "1h";
                default -> "2h";
            };

            markViolationPunishedInLog(rawSender, senderClean);

            if (hasCustomNick) {
                pendingRealnamePunish = new PendingRealnamePunish(senderClean, rule, dur, now + 2600L);
                info("§e[Буфер] §7Ник из /nickname (§f~" + senderClean + "§7) за §c" + rule + " §7→ проверяю §b/realname " + senderClean + "§7...");
                enqueueCommand("realname " + senderClean);
            } else {
                executeResolvedViolationPunishment(senderClean, rule, dur);
            }
            return;
        }
    }

    private boolean tryHandleCopiedPunishmentFromClipboard(String cleanClip, long now) {
        String singleLine = cleanClip.replaceAll("\\R+", " ").replaceAll("\\s{2,}", " ").trim();
        String lower = singleLine.toLowerCase(Locale.ROOT);

        boolean looksLikePunishment = lower.contains("забанен") || lower.contains("замучен")
                || lower.contains("кикнут") || lower.contains("предупрежд")
                || lower.contains("забанил") || lower.contains("замутил")
                || lower.contains("кикнул") || lower.contains("предупредил");
        if (!looksLikePunishment) {
            return false;
        }

        String victimNick = null;
        String issuerNick = null;
        String role = null;
        DonatorActionType actionType = null;

        Matcher headerM = PUNISH_HEADER_PATTERN.matcher(singleLine);
        if (headerM.find()) {
            victimNick = headerM.group(1);
            actionType = DonatorActionType.fromRussianVerb(headerM.group(2));
            role = headerM.group(3);
            issuerNick = headerM.group(4);
        } else {
            Matcher passiveM = LIST_PASSIVE_PATTERN.matcher(singleLine);
            if (passiveM.find()) {
                victimNick = passiveM.group(1);
                actionType = DonatorActionType.fromRussianVerb(passiveM.group(2));
                role = passiveM.group(3);
                issuerNick = passiveM.group(4);
            } else {
                Matcher activeM = LIST_ACTIVE_PATTERN.matcher(singleLine);
                if (activeM.find()) {
                    role = activeM.group(1);
                    issuerNick = activeM.group(2);
                    actionType = DonatorActionType.fromRussianVerb(activeM.group(3));
                    victimNick = activeM.group(4);
                }
            }
        }

        if (victimNick == null || issuerNick == null || actionType == null) {
            return false;
        }

        if (isSystemOrStaffIssuer(role, issuerNick)) {
            info("§7[Буфер-Дон] Игрок §e" + issuerNick + " §7является персоналом — пропуск.");
            return true;
        }
        if (isIgnoredTestNick(victimNick)) {
            return true;
        }

        String port = extractServerPort(singleLine);
        String reason = "";
        Matcher quotedReasonM = Pattern.compile("(?:Причина|по\\s+причине)\\s*:?\\s*'([^']*)'", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(singleLine);
        if (quotedReasonM.find()) {
            reason = cleanReasonText(quotedReasonM.group(1));
        } else {
            Matcher unquotedReasonM = Pattern.compile("(?:Причина|по\\s+причине)\\s*:?\\s*(.+)$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(singleLine);
            if (unquotedReasonM.find()) {
                reason = cleanReasonText(unquotedReasonM.group(1));
            }
        }

        String offenseDate = extractPunishDate(singleLine);
        LocalDateTime offenseDateTime = extractPunishDateTime(singleLine);
        boolean alreadyRevoked = lower.contains("[отменено]") || lower.contains("[истек]");

        info("§b[Буфер-Дон] §7Проверяю причину наказания от §e" + issuerNick + " §7(" + actionType.name() + " → §e" + victimNick + "§7, причина: «§f" + (reason.isEmpty() ? "не указана" : reason) + "§7»)...");

        markAutoDonatorHandled(issuerNick, victimNick, now);
        lastListOffenseDate = offenseDate;
        lastListOffenseDateTime = offenseDateTime;
        lastListAlreadyRevoked = alreadyRevoked;

        boolean violationDetected = evaluateAndProcessDonatorPunishment(
                issuerNick, victimNick, actionType, reason, port, offenseDate, offenseDateTime, alreadyRevoked, now, true
        );

        lastListOffenseDate = null;
        lastListOffenseDateTime = null;
        lastListAlreadyRevoked = false;

        if (!violationDetected) {
            info("§a[Буфер-Дон] §7Причина у §e" + issuerNick + " §7корректна — наказание не требуется.");
        }
        return true;
    }

    private void executeResolvedViolationPunishment(String realNick, String rule, String dur) {
        if (rule.equals("5.1")) {
            String cmd = "ban " + realNick + " " + dur + " 5.1 (признание)";
            enqueueCommand(cmd);
            incrementBanStat();
            recordActionLog(realNick, "5.1", "/" + cmd);
            info("§a[Буфер] §7Выдан бан §e" + realNick + " §7по §c5.1");
        } else {
            String cmd = "mute " + realNick + " " + dur + " " + rule;
            enqueueCommand(cmd);
            incrementMuteStat();
            recordActionLog(realNick, rule, "/" + cmd);
            info("§a[Буфер] §7Выдан мут §e" + realNick + " §7на §e" + dur + " §7по §c" + rule);
        }
    }

    private void markViolationPunishedInLog(String rawSender, String cleanSender) {
        synchronized (chatViolationLogs) {
            for (int i = chatViolationLogs.size() - 1; i >= 0; i--) {
                ChatViolationEntry e = chatViolationLogs.get(i);
                if (!e.punished && (e.nick.equalsIgnoreCase(rawSender) || e.nick.replace("~", "").equalsIgnoreCase(cleanSender))) {
                    e.punished = true;
                    break;
                }
            }
        }
    }

    // =========================================================================
    // ПЕРЕХВАТ И ПРОВЕРКА НАКАЗАНИЙ ОТ ДОНАТЕРОВ (АВТО-ДОН + ЛИСТЫ)
    // =========================================================================

    private boolean tryHandleIncomingChatOrListDonatorPunish(String raw, long now) {
        if (HIST_OWNER_HEADER_PATTERN.matcher(raw).find() || SHIST_OWNER_HEADER_PATTERN.matcher(raw).find()) {
            ignoreListParsingUntilMs = now + 1500L;
            return false;
        }
        if (now < ignoreListParsingUntilMs) {
            return false;
        }

        String port = extractServerPort(raw);

        Matcher headerM = PUNISH_HEADER_PATTERN.matcher(raw);
        if (headerM.find()) {
            String victimNick = headerM.group(1);
            DonatorActionType actionType = DonatorActionType.fromRussianVerb(headerM.group(2));
            String role = headerM.group(3);
            String issuerNick = headerM.group(4);

            if (actionType == null || isSystemOrStaffIssuer(role, issuerNick) || isIgnoredTestNick(victimNick)) {
                return false;
            }
            if (isRecentlyAutoDonatorHandled(issuerNick, victimNick, now)) {
                return true;
            }

            String chatDate = extractPunishDate(raw);
            LocalDateTime chatDateTime = extractPunishDateTime(raw);

            Matcher inlineReasonM = DONATOR_REASON_PATTERN.matcher(raw);
            if (inlineReasonM.find()) {
                markAutoDonatorHandled(issuerNick, victimNick, now);
                String reason = cleanReasonText(inlineReasonM.group(1));
                lastListOffenseDate = chatDate;
                lastListOffenseDateTime = chatDateTime;
                routeDonatorPunishmentWithSpecialChecks(issuerNick, victimNick, actionType, reason, port, now);
                lastListOffenseDate = null;
                lastListOffenseDateTime = null;
            } else if (config.waitForReason) {
                pendingChatPunish = new PendingChatPunishBuffer(issuerNick, victimNick, actionType, port, chatDate, chatDateTime, now);
            } else {
                markAutoDonatorHandled(issuerNick, victimNick, now);
                startDonatorHistVerification(issuerNick, victimNick, actionType, null, "не указана причина", port, chatDate, chatDateTime, false, now);
            }
            return true;
        }

        String lower = raw.toLowerCase(Locale.ROOT);
        if (!lower.contains("по причине:")) {
            return false;
        }

        String victimNick = null;
        String issuerNick = null;
        String role = null;
        DonatorActionType actionType = null;

        Matcher passiveM = LIST_PASSIVE_PATTERN.matcher(raw);
        if (passiveM.find()) {
            victimNick = passiveM.group(1);
            actionType = DonatorActionType.fromRussianVerb(passiveM.group(2));
            role = passiveM.group(3);
            issuerNick = passiveM.group(4);
        } else {
            Matcher activeM = LIST_ACTIVE_PATTERN.matcher(raw);
            if (activeM.find()) {
                role = activeM.group(1);
                issuerNick = activeM.group(2);
                actionType = DonatorActionType.fromRussianVerb(activeM.group(3));
                victimNick = activeM.group(4);
            }
        }

        if (victimNick == null || issuerNick == null || actionType == null) {
            return false;
        }
        if (isSystemOrStaffIssuer(role, issuerNick) || isIgnoredTestNick(victimNick)) {
            return false;
        }
        if (isRecentlyAutoDonatorHandled(issuerNick, victimNick, now)) {
            return true;
        }

        String reason = "";
        Matcher reasonM = Pattern.compile("по\\s+причине:\\s*'([^']*)'", Pattern.CASE_INSENSITIVE).matcher(raw);
        if (reasonM.find()) {
            reason = cleanReasonText(reasonM.group(1));
        }

        markAutoDonatorHandled(issuerNick, victimNick, now);
        String offenseDate = extractPunishDate(raw);
        LocalDateTime offenseDateTime = extractPunishDateTime(raw);
        boolean alreadyRevoked = lower.contains("[отменено]") || lower.contains("[истек]");

        if (reason.isEmpty() || reason.equalsIgnoreCase("Причина не указана!")) {
            startDonatorHistVerification(issuerNick, victimNick, actionType, null, "причина не указана", port, offenseDate, offenseDateTime, alreadyRevoked, now);
        } else {
            lastListOffenseDate = offenseDate;
            lastListOffenseDateTime = offenseDateTime;
            lastListAlreadyRevoked = alreadyRevoked;
            routeDonatorPunishmentWithSpecialChecks(issuerNick, victimNick, actionType, reason, port, now);
            lastListOffenseDate = null;
            lastListOffenseDateTime = null;
            lastListAlreadyRevoked = false;
        }
        return true;
    }

    private void routeDonatorPunishmentWithSpecialChecks(
            String donatorNick,
            String victimNick,
            DonatorActionType actionType,
            String rawReason,
            String targetPort,
            long now
    ) {
        String resolvedDate = (lastListOffenseDate != null && !lastListOffenseDate.isEmpty())
                ? lastListOffenseDate
                : LocalDate.now().format(SERVER_DATE_FMT);
        LocalDateTime resolvedDateTime = (lastListOffenseDateTime != null)
                ? lastListOffenseDateTime
                : LocalDateTime.now();
        boolean alreadyRevoked = lastListAlreadyRevoked;

        evaluateAndProcessDonatorPunishment(
                donatorNick, victimNick, actionType, rawReason, targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now, false
        );
    }

    private boolean evaluateAndProcessDonatorPunishment(
            String donatorNick,
            String victimNick,
            DonatorActionType actionType,
            String rawReason,
            String targetPort,
            String resolvedDate,
            LocalDateTime resolvedDateTime,
            boolean alreadyRevoked,
            long now,
            boolean fromClipboard
    ) {
        String reason = cleanReasonText(rawReason);
        String prefix = fromClipboard ? "§b[Буфер-Дон]" : "§e[Авто-Дон]";

        Matcher rule512M = DONATOR_PUNISH_RULE_PATTERN.matcher(reason);
        if (rule512M.find()) {
            String issuedCode = rule512M.group();
            if (pendingShistVerify != null) return true;

            pendingShistVerify = new PendingShistVerify(
                    donatorNick,
                    victimNick,
                    actionType,
                    issuedCode,
                    targetPort,
                    resolvedDate,
                    resolvedDateTime,
                    alreadyRevoked,
                    now + 2600L
            );
            info(prefix + " §7Выдано §e" + issuedCode + " §7от §e" + donatorNick + " §7игроку §e" + victimNick + " §7→ проверяю §b/shist " + victimNick + "§7...");
            enqueueCommand("shist " + victimNick);
            return true;
        }

        if (actionType == DonatorActionType.BAN && containsRuleNumber(reason, "5.8")) {
            if (pendingSpecialCheck != null) return true;
            pendingSpecialCheck = new PendingSpecialDonatorCheck(
                    SpecialCheckType.CHECK_58_HIST_WARN_KICK,
                    donatorNick, victimNick, actionType, reason, targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now + 2400L
            );
            enqueueCommand("hist " + victimNick);
            return true;
        }

        if (actionType == DonatorActionType.BAN && containsRuleNumber(reason, "5.9")) {
            if (targetPort != null && !targetPort.isEmpty()) {
                if (FORBIDDEN_59_PORTS.contains(targetPort.toLowerCase(Locale.ROOT))) {
                    startDonatorHistVerification(donatorNick, victimNick, actionType, null, "бан по 5.9 на запрещённом порту #" + targetPort, targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now);
                    return true;
                }
                return false;
            }
            if (pendingSpecialCheck != null) return true;
            pendingSpecialCheck = new PendingSpecialDonatorCheck(
                    SpecialCheckType.CHECK_59_BANLIST_PORT,
                    donatorNick, victimNick, actionType, reason, targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now + 2400L
            );
            enqueueCommand("banlist");
            return true;
        }

        String lowerReason = reason.toLowerCase(Locale.ROOT);
        if (actionType == DonatorActionType.BAN && (containsRuleNumber(reason, "5.10") || lowerReason.contains("трапер") || lowerReason.contains("трапк"))) {
            if (pendingSpecialCheck != null) return true;
            pendingSpecialCheck = new PendingSpecialDonatorCheck(
                    SpecialCheckType.CHECK_510_DONINFO_RANK,
                    donatorNick, victimNick, actionType, reason, targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now + 2400L
            );
            enqueueCommand("doninfo " + victimNick);
            return true;
        }

        if (reason.isEmpty() || reason.equalsIgnoreCase("Причина не указана!")) {
            startDonatorHistVerification(donatorNick, victimNick, actionType, null, "причина не указана", targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now);
            return true;
        }

        if (hasRuleViolationTextOnly(reason)) {
            startDonatorHistVerification(donatorNick, victimNick, actionType, null, "нарушение в причине: «" + reason + "»", targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now);
            return true;
        }

        Matcher rm = RULE_NUMBER_EXTRACT.matcher(reason);
        boolean hasRuleNumber = false;
        while (rm.find()) {
            hasRuleNumber = true;
            String code = rm.group(1);
            if (actionType.isRuleForbidden(code)) {
                startDonatorHistVerification(donatorNick, victimNick, actionType, null, "запрещённый пункт " + code + " для " + actionType.name(), targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now);
                return true;
            }
        }

        if (!hasRuleNumber && !VALID_WORD_REASONS.matcher(reason).matches()) {
            startDonatorHistVerification(donatorNick, victimNick, actionType, null, "некорректная причина: «" + reason + "»", targetPort, resolvedDate, resolvedDateTime, alreadyRevoked, now);
            return true;
        }

        return false;
    }

    private boolean handleShistVerifyChatLine(String raw, long now) {
        PendingShistVerify s = pendingShistVerify;
        if (s == null) return false;

        String lower = raw.toLowerCase(Locale.ROOT);
        String victimLower = s.victimNick.toLowerCase(Locale.ROOT);

        Matcher headerM = SHIST_OWNER_HEADER_PATTERN.matcher(raw);
        if (headerM.find()) {
            ignoreListParsingUntilMs = now + 1500L;
            if (headerM.group(1).equalsIgnoreCase(s.victimNick)) {
                s.headerSeen = true;
                s.deadlineMs = now + 950L;
            }
            return true;
        }

        if (s.headerSeen || lower.contains("выданных игроком " + victimLower) || lower.contains("донатером " + victimLower)) {
            ignoreListParsingUntilMs = now + 1200L;
            s.deadlineMs = now + 850L;

            DonatorActionType victimIssuedAction = null;
            Matcher passiveM = LIST_PASSIVE_PATTERN.matcher(raw);
            if (passiveM.find() && passiveM.group(4).equalsIgnoreCase(s.victimNick)) {
                victimIssuedAction = DonatorActionType.fromRussianVerb(passiveM.group(2));
            } else {
                Matcher activeM = LIST_ACTIVE_PATTERN.matcher(raw);
                if (activeM.find() && activeM.group(2).equalsIgnoreCase(s.victimNick)) {
                    victimIssuedAction = DonatorActionType.fromRussianVerb(activeM.group(3));
                }
            }

            if (victimIssuedAction == null) {
                return true;
            }

            LocalDateTime entryDt = extractPunishDateTime(raw);
            Matcher dateM = PUNISH_DATE_PATTERN.matcher(raw);
            String entryDate = dateM.find() ? dateM.group(1) : null;

            boolean dateMatches = false;
            if (entryDt != null && s.offenseDateTime != null) {
                long diffMin = Math.abs(Duration.between(entryDt, s.offenseDateTime).toMinutes());
                if (diffMin <= 240L) {
                    dateMatches = true;
                }
            }
            if (!dateMatches && entryDate != null && s.offenseDate != null && entryDate.equals(s.offenseDate)) {
                dateMatches = true;
            }
            if (!dateMatches && entryDate != null && entryDate.equals(LocalDate.now().format(SERVER_DATE_FMT))) {
                dateMatches = true;
            }

            if (!dateMatches) {
                return true;
            }

            String victimReason = "";
            Matcher reasonM = Pattern.compile("по\\s+причине:\\s*'([^']*)'", Pattern.CASE_INSENSITIVE).matcher(raw);
            if (reasonM.find()) {
                victimReason = cleanReasonText(reasonM.group(1));
            } else {
                Matcher altReasonM = DONATOR_REASON_PATTERN.matcher(raw);
                if (altReasonM.find()) {
                    victimReason = cleanReasonText(altReasonM.group(1));
                }
            }

            if (!victimReason.isEmpty()
                    && !RULE_NUMBER_EXTRACT.matcher(victimReason).find()
                    && VALID_WORD_REASONS.matcher(victimReason).matches()) {
                s.foundWordReasonManual = true;
                s.manualWordReasonSnippet = victimReason;
                return true;
            }

            boolean victimViolated = false;
            if (victimReason.isEmpty() || victimReason.equalsIgnoreCase("Причина не указана!")) {
                victimViolated = true;
            } else if (hasRuleViolationTextOnly(victimReason)) {
                victimViolated = true;
            } else {
                Matcher rm = RULE_NUMBER_EXTRACT.matcher(victimReason);
                boolean hasRuleNum = false;
                while (rm.find()) {
                    hasRuleNum = true;
                    if (victimIssuedAction.isRuleForbidden(rm.group(1))) {
                        victimViolated = true;
                        break;
                    }
                }
                if (!hasRuleNum) {
                    victimViolated = true;
                }
            }

            if (victimViolated) {
                if (victimIssuedAction.ruleCode.equals(s.issuedRule512_515)) {
                    s.foundValidAutoCase = true;
                }
                if (s.victimActualWrongAction == null
                        || victimIssuedAction.ordinal() < s.victimActualWrongAction.ordinal()) {
                    s.victimActualWrongAction = victimIssuedAction;
                }
            }
            return true;
        }

        return false;
    }

    private void finalizeShistVerify(long now) {
        PendingShistVerify s = pendingShistVerify;
        pendingShistVerify = null;
        if (s == null) return;

        if (s.foundWordReasonManual) {
            info("§e[Авто-Дон] §7У §e" + s.victimNick + " §7в /shist причина указана словами («§f" + s.manualWordReasonSnippet + "§7») — проверьте вручную!");
            return;
        }

        String portSuffix = (s.targetPort != null && !s.targetPort.isEmpty()) ? " server:" + s.targetPort : "";

        // Сценарий 1: Жертва действительно выдавала некорректное наказание
        if (s.victimActualWrongAction != null) {
            DonatorActionType realViolation = s.victimActualWrongAction;

            if (s.foundValidAutoCase) {
                info("§a[Авто-Дон] §7По /shist §e" + s.victimNick + " §7действительно нарушил — §e" + s.donatorNick + " §7выдал §e" + s.issuedRule512_515 + " §7корректно.");
                return;
            }

            info("§e[Авто-Дон] §7Игрок §e" + s.victimNick + " §7действительно нарушил (§c" + realViolation.ruleCode
                    + "§7), но §e" + s.donatorNick + " §7указал §e" + s.issuedRule512_515
                    + "§7. Донатера не трогаю, перебаниваю §e" + s.victimNick + " §7на §c" + realViolation.duration + " " + realViolation.ruleCode + "§7.");

            if (!s.victimAlreadyRevoked) {
                enqueueRevokePunishment(s.victimNick, s.actionType, s.targetPort);
            }

            String rebanCmd = "ban " + s.victimNick + " " + realViolation.duration + " " + realViolation.ruleCode + portSuffix;
            incrementBanStat();
            recordActionLog(s.victimNick, realViolation.ruleCode + " (перебан)", "/" + rebanCmd);
            enqueueCommand(rebanCmd);
            return;
        }

        // Сценарий 2: У жертвы в /shist вообще не было нарушений — перебаниваем обоих
        info("§c[Авто-Дон] §7В /shist §e" + s.victimNick + " §7нарушений не найдено — перебаниваю обоих (§e"
                + s.donatorNick + " §7и §e" + s.victimNick + "§7)!");

        if (!s.victimAlreadyRevoked) {
            enqueueRevokePunishment(s.victimNick, s.actionType, s.targetPort);
        }

        String rebanVictimCmd = "ban " + s.victimNick + " " + s.actionType.duration + " " + s.issuedRule512_515 + portSuffix;
        incrementBanStat();
        recordActionLog(s.victimNick, s.issuedRule512_515 + " (перебан)", "/" + rebanVictimCmd);
        enqueueCommand(rebanVictimCmd);

        startDonatorHistVerification(
                s.donatorNick,
                s.victimNick,
                s.actionType,
                null,
                "в /shist " + s.victimNick + " не найдено нарушений за " + s.offenseDate,
                s.targetPort,
                s.offenseDate,
                s.offenseDateTime,
                true,
                now
        );
    }

    private boolean handleSpecialCheckChatLine(String raw, long now) {
        PendingSpecialDonatorCheck c = pendingSpecialCheck;
        if (c == null) return false;

        String lower = raw.toLowerCase(Locale.ROOT);
        String victimLower = c.victimNick.toLowerCase(Locale.ROOT);

        if (c.type == SpecialCheckType.CHECK_58_HIST_WARN_KICK) {
            if (HIST_OWNER_HEADER_PATTERN.matcher(raw).find() || lower.startsWith("- " + victimLower + " ")) {
                ignoreListParsingUntilMs = now + 1200L;
                c.deadlineMs = now + 750L;
                if (lower.contains("кикнут") || lower.contains("предупрежд")) {
                    c.verifiedOk = true;
                }
                return true;
            }
        } else if (c.type == SpecialCheckType.CHECK_59_BANLIST_PORT) {
            if (lower.contains("список банов") || lower.contains("забанен")) {
                ignoreListParsingUntilMs = now + 1200L;
                c.deadlineMs = now + 750L;
                if (lower.contains(victimLower)) {
                    String port = extractServerPort(raw);
                    if (port != null && FORBIDDEN_59_PORTS.contains(port.toLowerCase(Locale.ROOT))) {
                        c.verifiedOk = false;
                        c.failDetails = "бан по 5.9 на запрещённом порту #" + port;
                    } else {
                        c.verifiedOk = true;
                    }
                }
                return true;
            }
        } else if (c.type == SpecialCheckType.CHECK_510_DONINFO_RANK) {
            if (lower.contains(victimLower) || lower.contains("привилег") || lower.contains("донат")) {
                c.deadlineMs = now + 700L;
                if (lower.contains("креатив") || lower.contains("модер") || lower.contains("админ")
                        || lower.contains("основатель") || lower.contains("владелец") || lower.contains("спонсор")
                        || lower.contains("император") || lower.contains("драгон") || lower.contains("элита")) {
                    c.verifiedOk = true;
                } else if (lower.contains("игрок") || lower.contains("вип") || lower.contains("vip") || lower.contains("премиум")) {
                    c.verifiedOk = false;
                    c.failDetails = "бан по 5.10 игрока без привилегии Креатив+";
                }
                return true;
            }
        }
        return false;
    }

    private void finalizeSpecialDonatorCheck(long now) {
        PendingSpecialDonatorCheck c = pendingSpecialCheck;
        pendingSpecialCheck = null;
        if (c == null) return;

        if (c.verifiedOk) {
            return;
        }

        String details = !c.failDetails.isEmpty()
                ? c.failDetails
                : switch (c.type) {
            case CHECK_58_HIST_WARN_KICK -> "бан по 5.8 без предварительного /warn или /kick в /hist";
            case CHECK_59_BANLIST_PORT -> "бан по 5.9 на запрещённом порту";
            case CHECK_510_DONINFO_RANK -> "бан по 5.10 без привилегии Креатив+ у жертвы";
        };

        startDonatorHistVerification(
                c.donatorNick,
                c.victimNick,
                c.actionType,
                null,
                details,
                c.targetPort,
                c.offenseDate,
                c.offenseDateTime,
                c.victimAlreadyRevoked,
                now
        );
    }

    private void startDonatorHistVerification(
            String donatorNick,
            String victimNick,
            DonatorActionType actionType,
            String overrideRuleWithDetails,
            String details,
            String targetPort,
            String offenseDate,
            LocalDateTime offenseDateTime,
            boolean victimAlreadyRevoked,
            long now
    ) {
        String resolvedDate = (offenseDate != null && !offenseDate.isEmpty())
                ? offenseDate
                : LocalDate.now().format(SERVER_DATE_FMT);
        LocalDateTime resolvedDateTime = (offenseDateTime != null)
                ? offenseDateTime
                : LocalDateTime.now();

        PendingDonatorHistVerify task = new PendingDonatorHistVerify(
                donatorNick,
                victimNick,
                actionType,
                overrideRuleWithDetails,
                details,
                targetPort,
                resolvedDate,
                resolvedDateTime,
                victimAlreadyRevoked,
                now + 2600L
        );

        if (pendingDonatorHistVerify != null) {
            donatorHistVerifyQueue.offer(task);
            return;
        }

        launchDonatorHistVerificationNow(task, now);
    }

    private void launchDonatorHistVerificationNow(PendingDonatorHistVerify task, long now) {
        task.deadlineMs = now + 2600L;
        pendingDonatorHistVerify = task;

        String histCmd = (task.targetPort != null && !task.targetPort.isEmpty())
                ? "hist " + task.donatorNick + " server:" + task.targetPort
                : "hist " + task.donatorNick;

        info("§e[Авто-Дон] §7Запретная причина у §e" + task.donatorNick + " §7(" + task.details + ") → проверяю §b/" + histCmd + "§7...");
        enqueueCommand(histCmd);
    }

    private boolean handleDonatorHistVerifyChatLine(String raw, long now) {
        PendingDonatorHistVerify v = pendingDonatorHistVerify;
        if (v == null) return false;

        String lower = raw.toLowerCase(Locale.ROOT);
        String donatorLower = v.donatorNick.toLowerCase(Locale.ROOT);

        Matcher histHeaderM = HIST_OWNER_HEADER_PATTERN.matcher(raw);
        if (histHeaderM.find()) {
            ignoreListParsingUntilMs = now + 1500L;
            if (histHeaderM.group(1).equalsIgnoreCase(v.donatorNick)) {
                v.headerSeen = true;
                v.deadlineMs = now + 850L;
            }
            return true;
        }

        if (v.headerSeen || lower.startsWith("- " + donatorLower + " ")) {
            ignoreListParsingUntilMs = now + 1200L;
            v.deadlineMs = now + 750L;

            Pattern expectedRulePattern = Pattern.compile("(?<![\\d.])" + Pattern.quote(v.actionType.ruleCode) + "(?![\\d.])");
            if (expectedRulePattern.matcher(raw).find()) {
                boolean isActive = lower.contains("[активен]");
                LocalDateTime histEntryDt = extractPunishDateTime(raw);

                if (histEntryDt != null && v.offenseDateTime != null) {
                    long diffMinutes = Duration.between(v.offenseDateTime, histEntryDt).toMinutes();
                    if (isActive || (diffMinutes >= -5L && diffMinutes <= 240L)) {
                        v.alreadyPunished = true;
                        v.existingPunishInfo = (isActive ? "[активен] " : "[через " + Math.max(0L, diffMinutes) + " мин] ")
                                + v.actionType.ruleCode + " (" + histEntryDt.format(SERVER_DATETIME_FMT) + ")";
                    }
                } else {
                    String todayStr = LocalDate.now().format(SERVER_DATE_FMT);
                    String entryDate = extractPunishDate(raw);
                    boolean isSameRecentDay = entryDate != null && (entryDate.equals(v.offenseDate) || entryDate.equals(todayStr));
                    if (isActive || isSameRecentDay) {
                        v.alreadyPunished = true;
                        v.existingPunishInfo = (isActive ? "[активен] " : "[" + entryDate + "] ") + v.actionType.ruleCode;
                    }
                }
            }
            return true;
        }

        return false;
    }

    private void finalizeDonatorHistVerify() {
        PendingDonatorHistVerify v = pendingDonatorHistVerify;
        pendingDonatorHistVerify = null;
        if (v == null) return;

        if (v.alreadyPunished) {
            info("§a[Авто-Дон] §7В §b/hist " + v.donatorNick + " §7уже выдано наказание (§e" + v.existingPunishInfo + "§7) — повторный бан отменён.");
            return;
        }

        String ruleStr = (v.overrideRuleWithDetails != null && !v.overrideRuleWithDetails.isEmpty())
                ? v.overrideRuleWithDetails
                : v.actionType.ruleCode;

        String portSuffix = (v.targetPort != null && !v.targetPort.isEmpty()) ? " server:" + v.targetPort : "";
        String banCmd = "ban " + v.donatorNick + " " + v.actionType.duration + " " + ruleStr + portSuffix;
        info("§c[Авто-Дон] §e" + v.donatorNick + " §7(" + v.details + ") → §c/" + banCmd);
        incrementBanStat();
        recordActionLog(v.donatorNick, ruleStr, "/" + banCmd);
        enqueueCommand(banCmd);

        if (!v.victimAlreadyRevoked) {
            enqueueRevokePunishment(v.victimNick, v.actionType, v.targetPort);
        }
    }

    private void enqueueRevokePunishment(String victimNick, DonatorActionType actionType, String targetPort) {
        String portSuffix = (targetPort != null && !targetPort.isEmpty()) ? " server:" + targetPort : "";
        if (actionType == DonatorActionType.BAN) {
            enqueueCommand("unban " + victimNick + portSuffix);
        } else if (actionType == DonatorActionType.MUTE) {
            enqueueCommand("unmute " + victimNick + portSuffix);
        } else if (actionType == DonatorActionType.WARN) {
            enqueueCommand("unwarn " + victimNick + portSuffix);
        }
    }

    // =========================================================================
    // АВТО 5.3: ПАССИВНЫЙ СБОР АВТО-СКАНА ПРИ ВХОДЕ -> /IPHIST ОТ 3 БАНОВ
    // =========================================================================

    private boolean tryStart53FromScanText(String text) {
        Matcher scanM = SCAN_PLAYER_HEADER_PATTERN.matcher(text);
        if (!scanM.find()) return false;

        String targetNick = scanM.group(1);
        if (isSystemOrStaffIssuer("", targetNick)) return true;

        String cmd = "ban " + targetNick + " 5.3 server:surv";
        info("§c[Буфер 5.3] §7Выдаю бан §e" + targetNick + " §7→ §c/" + cmd);
        incrementBanStat();
        recordActionLog(targetNick, "5.3", "/" + cmd);
        enqueueCommand(cmd);
        return true;
    }

    private static String getFormattedMessageText(Component message) {
        StringBuilder sb = new StringBuilder();
        message.visit((style, text) -> {
            if (text != null && !text.isEmpty()) {
                if (style.getColor() != null) {
                    sb.append(String.format("§#%06x", style.getColor().getValue()));
                }
                sb.append(text);
            }
            return Optional.empty();
        }, Style.EMPTY);
        String visited = sb.toString();
        return visited.isEmpty() ? message.getString() : visited;
    }

    private static boolean isBannedAltColorHex(String hex6) {
        try {
            int rgb = Integer.parseInt(hex6, 16);
            int r = (rgb >> 16) & 0xFF;
            int g = (rgb >> 8) & 0xFF;
            int b = rgb & 0xFF;
            return r >= 150 && g <= 130 && b <= 110;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private boolean handlePassiveJoinScan53Line(String raw, String rawFormatted, long now) {
        Matcher scanM = SCAN_PLAYER_HEADER_PATTERN.matcher(raw);
        if (scanM.find()) {
            if (activePassiveScan53 != null) {
                finalizePassiveJoinScan53(now);
            }
            String scannedNick = scanM.group(1);
            ignoreListParsingUntilMs = now + 2200L;

            if (!isSystemOrStaffIssuer("", scannedNick) && !isIgnoredTestNick(scannedNick)) {
                activePassiveScan53 = new PassiveJoinScan53(scannedNick, now + 850L);
            }
            return false;
        }

        if (activePassiveScan53 != null) {
            if (CHAT_MSG_PATTERN.matcher(raw).find() || raw.contains("зашел на сервер") || raw.contains("зашёл на сервер")) {
                finalizePassiveJoinScan53(now);
                return false;
            }

            ignoreListParsingUntilMs = now + 1500L;
            activePassiveScan53.deadlineMs = now + 700L;

            Matcher segM = Pattern.compile("(?:§#([0-9a-fA-F]{6})|§([0-9a-fA-F]))([^§,\\[\\]\\s]+)").matcher(rawFormatted);
            while (segM.find()) {
                String hex = segM.group(1);
                String legacyCode = segM.group(2);
                String token = segM.group(3).trim();

                if (token.length() < 2 || token.matches("\\d{2}:\\d{2}:\\d{2}")) continue;

                boolean isBannedColor = false;
                if (hex != null) {
                    isBannedColor = isBannedAltColorHex(hex);
                } else if (legacyCode != null) {
                    char code = Character.toLowerCase(legacyCode.charAt(0));
                    isBannedColor = (code == 'c' || code == '4' || code == '6');
                }

                if (isBannedColor && !activePassiveScan53.bannedNicks.contains(token)) {
                    activePassiveScan53.bannedNicks.add(token);
                }
            }
        }
        return false;
    }

    private void finalizePassiveJoinScan53(long now) {
        PassiveJoinScan53 scan = activePassiveScan53;
        activePassiveScan53 = null;
        if (scan == null) return;

        if (scan.bannedNicks.size() < 3) {
            return;
        }

        String keyLower = scan.targetNick.toLowerCase(Locale.ROOT);
        Long last = recent53CheckedNicks.get(keyLower);
        if (last != null && (now - last) < 120_000L) {
            return;
        }
        recent53CheckedNicks.put(keyLower, now);

        List<String> toCheck = new ArrayList<>();
        toCheck.add(scan.targetNick);
        for (String bannedNick : scan.bannedNicks) {
            if (!bannedNick.equalsIgnoreCase(scan.targetNick) && !toCheck.contains(bannedNick)) {
                toCheck.add(bannedNick);
            }
            if (toCheck.size() >= 6) break;
        }

        info("§e[Авто 5.3] §7У §e" + scan.targetNick + " §7найдено §c" + scan.bannedNicks.size()
                + " §7забаненных аккаунтов — проверяю §b/iphist§7...");
        iphist53Queue.offer(new Iphist53Session(scan.targetNick, toCheck));
    }

    private void advanceIphist53Session(long now) {
        Iphist53Session s = activeIphist53Session;
        if (s == null) return;

        if (s.currentIndex >= s.accountsToCheck.size()) {
            activeIphist53Session = null;
            finalizeIphist53Session(s);
            return;
        }

        s.currentCheckingNick = s.accountsToCheck.get(s.currentIndex++);
        s.stepDeadlineMs = now + 2200L;
        ignoreListParsingUntilMs = now + 2400L;
        enqueueCommand("iphist " + s.currentCheckingNick);
    }

    private boolean handleIphist53ChatLine(String raw, long now) {
        Iphist53Session s = activeIphist53Session;
        if (s == null) return false;

        String lower = raw.toLowerCase(Locale.ROOT);
        Matcher ipM = IP_OCTETS_PATTERN.matcher(raw);
        if (ipM.find()) {
            String subnet24 = ipM.group(1) + ".";
            s.stepDeadlineMs = now + 900L;
            ignoreListParsingUntilMs = now + 1200L;

            boolean isBannedLine = lower.contains("забанен") || lower.contains("бан");
            boolean isActiveBan = lower.contains("активен") || lower.contains("active");

            if (isBannedLine) {
                s.subnetToBannedNicks
                        .computeIfAbsent(subnet24, k -> new LinkedHashSet<>())
                        .add(s.currentCheckingNick);
                if (isActiveBan) {
                    s.activeBannedSubnets.add(subnet24);
                }
            }
        }
        return false;
    }

    private void finalizeIphist53Session(Iphist53Session s) {
        String matchedSubnet = null;
        int matchedCount = 0;

        for (Map.Entry<String, Set<String>> entry : s.subnetToBannedNicks.entrySet()) {
            int count = entry.getValue().size();
            if (count >= 3 || (s.activeBannedSubnets.contains(entry.getKey()) && count >= 2)) {
                matchedSubnet = entry.getKey();
                matchedCount = count;
                break;
            }
        }

        if (matchedSubnet != null) {
            String cmd = "ban " + s.primaryNick + " 7d 5.3";
            info("§c[Авто 5.3] §7Подтверждена общая подсеть §e" + matchedSubnet + "* §7(забаненных аккаунтов: §c"
                    + matchedCount + "§7) → §c/" + cmd);
            incrementBanStat();
            recordActionLog(s.primaryNick, "5.3 (подсеть " + matchedSubnet + "*)", "/" + cmd);
            enqueueCommand(cmd);
        } else {
            info("§7[Авто 5.3] §8Проверка /iphist для §7" + s.primaryNick + " §8завершена: совпадений по подсети для 5.3 недостаточно.");
        }
    }

    // =========================================================================
    // ЧИТ-РАДАР (БЕЗ SPEED, С ТОЧНОЙ ПРИВЯЗКОЙ К ГОЛОВЕ ИГРОКА)
    // =========================================================================

    private void tickCheatRadar(Minecraft client, long now) {
        Set<UUID> seenUuids = new HashSet<>();

        for (Player target : client.level.players()) {
            if (target == client.player || target.isSpectator()) continue;
            if (!isRealPlayerInTab(client, target)) continue;
            if (target.isCreative() || target.getAbilities().flying) continue;

            double distSq = target.distanceToSqr(client.player);
            if (distSq > 36.0 * 36.0) continue;

            UUID uuid = target.getUUID();
            seenUuids.add(uuid);

            RadarTrack track = radarTracks.computeIfAbsent(uuid, k -> new RadarTrack());
            Vec3 curPos = new Vec3(target.getX(), target.getY(), target.getZ());
            float curYaw = target.getYRot();

            if (now - track.lastDecayMs >= 1000L) {
                long sec = (now - track.lastDecayMs) / 1000L;
                track.lastDecayMs += sec * 1000L;
                track.scores.replaceAll((k, v) -> Math.max(0.0, v - 2.0 * sec));
            }

            if (track.lastPos != null) {
                double dx = curPos.x - track.lastPos.x;
                double dz = curPos.z - track.lastPos.z;
                double horizMove = Math.hypot(dx, dz);
                double dy = curPos.y - track.lastPos.y;
                float yawDelta = Math.abs(Mth.wrapDegrees(curYaw - track.lastYaw));

                if (target.isUsingItem()) {
                    track.usingTicks++;
                    if (track.usingTicks > 4 && target.onGround() && horizMove > 0.235 && horizMove < 1.2) {
                        addRadarScore(track, "NoSlow", 8.0);
                    }
                } else {
                    track.usingTicks = 0;
                }

                if (target.onGround()) {
                    track.wasOnGround = true;
                    track.jumpPeakY = curPos.y;
                } else {
                    if (track.wasOnGround) {
                        track.wasOnGround = false;
                        track.jumpPeakY = curPos.y;
                    } else if (curPos.y > track.jumpPeakY) {
                        track.jumpPeakY = curPos.y;
                    }
                }

                if (target.hurtTime == 9) {
                    track.lastHurtMs = now;
                    track.hurtPos = curPos;
                } else if (track.lastHurtMs > 0L && (now - track.lastHurtMs) >= 120L) {
                    if (track.hurtPos != null && target.onGround()) {
                        double kbMove = Math.hypot(curPos.x - track.hurtPos.x, curPos.z - track.hurtPos.z);
                        if (kbMove < 0.045) {
                            addRadarScore(track, "AKB", 16.0);
                        }
                    }
                    track.lastHurtMs = 0L;
                }

                boolean hasTotemNow = target.getOffhandItem().is(Items.TOTEM_OF_UNDYING);
                if (track.hadTotem && !hasTotemNow) {
                    track.offhandEmptyMs = now;
                } else if (!track.hadTotem && hasTotemNow && track.offhandEmptyMs > 0L) {
                    long swapMs = now - track.offhandEmptyMs;
                    if (swapMs < 150L && (target.isSprinting() || horizMove > 0.15 || isEntitySwinging(target))) {
                        addRadarScore(track, "Totem", 28.0);
                    }
                    track.offhandEmptyMs = 0L;
                }
                track.hadTotem = hasTotemNow;

                if (isEntitySwinging(target) && getEntitySwingTime(target) == 1) {
                    if (target.getXRot() > 68.0f && horizMove > 0.21 && !target.isShiftKeyDown()) {
                        addRadarScore(track, "Scaffold", 14.0);
                    }

                    if (!target.onGround() && dy < -0.02) {
                        double jumpHeight = track.jumpPeakY - curPos.y;
                        if (jumpHeight >= 0.02 && jumpHeight <= 0.28) {
                            addRadarScore(track, "Crit", 14.0);
                        }
                    }

                    Player nearestVictim = null;
                    double nearestDist = 6.0;
                    for (Player other : client.level.players()) {
                        if (other == target || other.isSpectator()) continue;
                        double d = target.distanceTo(other);
                        if (d < nearestDist) {
                            nearestDist = d;
                            nearestVictim = other;
                        }
                    }

                    if (nearestVictim != null) {
                        double angleDiff = getLookAngleToTarget(target, nearestVictim);
                        if (yawDelta > 65.0f && angleDiff < 18.0 && nearestDist <= 4.6) {
                            addRadarScore(track, "KA", 18.0);
                        } else if (nearestDist <= 4.5 && angleDiff > 52.0 && nearestVictim.hurtTime >= 8) {
                            addRadarScore(track, "KA", 16.0);
                        }

                        if (nearestDist > 3.35 && nearestDist <= 5.8 && angleDiff < 35.0 && nearestVictim.hurtTime >= 8) {
                            addRadarScore(track, "Reach", nearestDist > 3.8 ? 18.0 : 11.0);
                        }

                        if (nearestDist <= 4.5 && angleDiff >= 28.0 && angleDiff <= 52.0 && nearestVictim.hurtTime >= 8) {
                            addRadarScore(track, "Hitbox", 13.0);
                        }
                    }
                }
            }

            track.lastPos = curPos;
            track.lastYaw = curYaw;
        }

        radarTracks.keySet().removeIf(id -> !seenUuids.contains(id));
    }

    private static boolean isEntitySwinging(LivingEntity entity) {
        try {
            if (!swingFieldsSearched) {
                swingFieldsSearched = true;
                for (Field f : LivingEntity.class.getDeclaredFields()) {
                    if (f.getType() == boolean.class && f.getName().toLowerCase(Locale.ROOT).contains("swing")) {
                        f.setAccessible(true);
                        cachedSwingingField = f;
                    } else if (f.getType() == int.class && f.getName().toLowerCase(Locale.ROOT).contains("swing")) {
                        f.setAccessible(true);
                        cachedSwingTimeField = f;
                    }
                }
            }
            if (cachedSwingingField != null) {
                return cachedSwingingField.getBoolean(entity);
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static int getEntitySwingTime(LivingEntity entity) {
        try {
            if (cachedSwingTimeField != null) {
                return cachedSwingTimeField.getInt(entity);
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    private void addRadarScore(RadarTrack track, String name, double delta) {
        double cur = track.scores.getOrDefault(name, 0.0);
        track.scores.put(name, Math.min(99.0, cur + delta));
    }

    private double getLookAngleToTarget(Player attacker, Player victim) {
        Vec3 look = attacker.getViewVector(1.0f).normalize();
        Vec3 toTarget = new Vec3(
                victim.getX() - attacker.getX(),
                (victim.getY() + victim.getBbHeight() * 0.5) - (attacker.getY() + attacker.getEyeHeight()),
                victim.getZ() - attacker.getZ()
        ).normalize();
        double dot = Mth.clamp(look.dot(toTarget), -1.0, 1.0);
        return Math.toDegrees(Math.acos(dot));
    }

    // =========================================================================
    // HUD-РЕНДЕР: ВИДЖЕТ АКТИВНЫХ МОДУЛЕЙ + ТАЙМЕР /WW + ЧИТ-РАДАР
    // =========================================================================

    private void registerHudRenderer() {
        HudElementRegistry.attachElementAfter(
                VanillaHudElements.HOTBAR,
                Identifier.fromNamespaceAndPath(MOD_ID, "hud"),
                (ctx, tickCounter) -> {
                    Minecraft client = Minecraft.getInstance();
                    if (client.level == null || client.player == null) return;

                    if (config.enabled && config.showModuleHud && DatabaseManager.isAuthorized()) {
                        renderActiveModulesHud(ctx, client);
                    }

                    if (activeCheatCheck != null) {
                        renderCheatCheckTimerHud(ctx, client);
                    }

                    if (config.enabled && DatabaseManager.isAuthorized() && config.cheatRadarEnabled) {
                        renderCheatRadarPlates(ctx, client);
                    }
                }
        );
    }

    private void renderActiveModulesHud(GuiGraphicsExtractor ctx, Minecraft client) {
        List<String> lines = new ArrayList<>();
        lines.add("§b§lAutoModer §a[ON]");

        if (config.autoPunishDonators) {
            lines.add("§7• §fАвто-Дон §aВКЛ");
        }
        if (config.autoCheck53) {
            lines.add("§7• §fАвто 5.3 (/24) §aВКЛ");
        }
        if (config.cheatRadarEnabled) {
            lines.add("§7• §fЧит-радар §aВКЛ");
        }
        if (pendingAccountIpCheck != null) {
            lines.add("§7• §eIP-Check: §f" + pendingAccountIpCheck.targetNick + " (стр. " + pendingAccountIpCheck.currentPage + ")");
        }
        if (activeCheatCheck != null) {
            lines.add("§7• §cПроверка 5.1: §f" + activeCheatCheck.targetNick);
        }

        int maxW = 0;
        for (String line : lines) {
            int w = client.font.width(line);
            if (w > maxW) maxW = w;
        }

        int x = 8;
        int y = 8;
        int boxW = maxW + 14;
        int boxH = lines.size() * 11 + 8;

        ctx.fill(x, y, x + boxW, y + boxH, 0x880B0F17);
        ctx.fill(x, y, x + 2, y + boxH, 0xFF38BDF8);
        ctx.fill(x, y, x + boxW, y + 1, 0x551E293B);
        ctx.fill(x, y + boxH - 1, x + boxW, y + boxH, 0x551E293B);
        ctx.fill(x + boxW - 1, y, x + boxW, y + boxH, 0x551E293B);

        int ty = y + 5;
        for (String line : lines) {
            ctx.text(client.font, line, x + 7, ty, 0xFFFFFFFF, true);
            ty += 11;
        }
    }

    private void renderCheatCheckTimerHud(GuiGraphicsExtractor ctx, Minecraft client) {
        ActiveCheatCheck chk = activeCheatCheck;
        if (chk == null) return;

        int sw = client.getWindow().getGuiScaledWidth();
        int boxW = 172;
        int boxH = 44;
        int x = sw - boxW - 10;
        int y = 10;

        long remSec = chk.getRemainingMs() / 1000L;
        long mins = remSec / 60L;
        long secs = remSec % 60L;
        String timerStr = String.format("%02d:%02d", mins, secs);

        int borderCol = (chk.targetLeftServer || chk.timerExpired) ? 0xFFEF4444 : (remSec <= 60L ? 0xFFF59E0B : 0xFF3B82F6);
        ctx.fill(x, y, x + boxW, y + boxH, 0xB80F172A);
        ctx.fill(x, y, x + boxW, y + 1, borderCol);
        ctx.fill(x, y + boxH - 1, x + boxW, y + boxH, borderCol);
        ctx.fill(x, y, x + 1, y + boxH, borderCol);
        ctx.fill(x + boxW - 1, y, x + boxW, y + boxH, borderCol);

        ctx.text(client.font, "§6Проверка 5.1 §7| §e" + timerStr, x + 8, y + 6, 0xFFFFFFFF, true);
        ctx.text(client.font, "§7Игрок: §f" + chk.targetNick, x + 8, y + 19, 0xFFFFFFFF, true);
        String st = chk.targetLeftServer
                ? "§cЛИВ С ПРОВЕРКИ!"
                : (chk.timerExpired ? "§cВРЕМЯ ВЫШЛО (ИГНОР)!" : "§a/seen 30с • Alt → меню");
        ctx.text(client.font, st, x + 8, y + 31, 0xFFFFFFFF, true);
    }

    private void renderCheatRadarPlates(GuiGraphicsExtractor ctx, Minecraft client) {
        Camera camera = resolveMainCamera(client.gameRenderer);
        if (camera == null) return;

        Vec3 camPos = getCameraPosition(camera, client);
        float camYaw = camera.yRot();
        float camPitch = camera.xRot();

        Vec3 forward = Vec3.directionFromRotation(camPitch, camYaw).normalize();
        Vec3 right = Vec3.directionFromRotation(0.0f, camYaw + 90.0f).normalize();
        Vec3 up = right.cross(forward).normalize();

        double fovRad = Math.toRadians(client.options.fov().get());
        double tanHalfFov = Math.tan(fovRad / 2.0);
        int sw = client.getWindow().getGuiScaledWidth();
        int sh = client.getWindow().getGuiScaledHeight();
        double aspect = (double) sw / Math.max(1, sh);

        for (Player target : client.level.players()) {
            if (target == client.player || target.isSpectator()) continue;
            if (!isRealPlayerInTab(client, target)) continue;
            if (target.isCreative() || target.getAbilities().flying) continue;

            RadarTrack track = radarTracks.get(target.getUUID());
            if (track == null || track.scores.isEmpty()) continue;

            var active = new ArrayList();
            double maxScore = 0.0;
            for (var entry : track.scores.entrySet()) {
                double val = entry.getValue();
                if (val >= 15.0) {
                    active.add(entry);
                    if (val > maxScore) {
                        maxScore = val;
                    }
                }
            }
            if (active.isEmpty()) continue;

            active.sort((a, b) -> Double.compare(
                    ((Number) ((Map.Entry) b).getValue()).doubleValue(),
                    ((Number) ((Map.Entry) a).getValue()).doubleValue()
            ));
            StringBuilder sb = new StringBuilder();
            int limit = Math.min(4, active.size());
            for (int i = 0; i != limit; i++) {
                if (i != 0) sb.append(" ");
                Map.Entry e = (Map.Entry) active.get(i);
                sb.append(e.getKey()).append(":").append(((Number) e.getValue()).intValue()).append("%");
            }
            String label = sb.toString();

            Vec3 headWorld = new Vec3(target.getX(), target.getY() + target.getBbHeight() + 0.55, target.getZ());
            Vec3 rel = headWorld.subtract(camPos);

            double zCam = rel.dot(forward);
            if (zCam <= 0.15) continue;

            double xCam = rel.dot(right);
            double yCam = rel.dot(up);

            double ndcX = xCam / (zCam * tanHalfFov * aspect);
            double ndcY = -yCam / (zCam * tanHalfFov);

            int sx = (int) ((ndcX + 1.0) * 0.5 * sw);
            int sy = (int) ((ndcY + 1.0) * 0.5 * sh);

            if (sx < -60 || sx > sw + 60 || sy < -30 || sy > sh + 30) continue;

            int textW = client.font.width(label);
            int boxX = sx - textW / 2 - 3;
            int boxY = sy - 10;
            int boxW = textW + 6;
            int boxH = 12;

            int borderColor = maxScore >= 60.0 ? 0xFFEF4444 : (maxScore >= 35.0 ? 0xFFEAB308 : 0xFF3B82F6);
            ctx.fill(boxX, boxY, boxX + boxW, boxY + boxH, 0xB00F172A);
            ctx.fill(boxX, boxY, boxX + boxW, boxY + 1, borderColor);
            ctx.fill(boxX, boxY + boxH - 1, boxX + boxW, boxY + boxH, borderColor);
            ctx.fill(boxX, boxY, boxX + 1, boxY + boxH, borderColor);
            ctx.fill(boxX + boxW - 1, boxY, boxX + boxW, boxY + boxH, borderColor);
            ctx.text(client.font, label, sx - textW / 2, boxY + 2, 0xFFFFFFFF, true);
        }
    }

    private static Camera resolveMainCamera(GameRenderer gameRenderer) {
        if (gameRenderer == null) return null;
        try {
            if (!mainCameraMethodSearched) {
                mainCameraMethodSearched = true;
                for (Method m : GameRenderer.class.getMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == Camera.class) {
                        cachedMainCameraMethod = m;
                        break;
                    }
                }
            }
            if (cachedMainCameraMethod != null) {
                return (Camera) cachedMainCameraMethod.invoke(gameRenderer);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Vec3 getCameraPosition(Camera camera, Minecraft client) {
        try {
            if (!cameraPosMethodSearched) {
                cameraPosMethodSearched = true;
                for (Method m : Camera.class.getMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == Vec3.class) {
                        cachedCameraPosMethod = m;
                        break;
                    }
                }
            }
            if (cachedCameraPosMethod != null) {
                Vec3 pos = (Vec3) cachedCameraPosMethod.invoke(camera);
                if (pos != null && pos.lengthSqr() > 0.0001) {
                    return pos;
                }
            }
        } catch (Exception ignored) {
        }
        return client.player != null ? client.player.getEyePosition() : Vec3.ZERO;
    }

    private static boolean isRealPlayerInTab(Minecraft client, Player player) {
        if (client.getConnection() == null) return false;
        PlayerInfo entry = client.getConnection().getPlayerInfo(player.getUUID());
        if (entry == null || entry.getProfile() == null) return false;
        int v = player.getUUID().version();
        return v == 3 || v == 4;
    }

    private static boolean isIgnoredTestNick(String nick) {
        if (nick == null || nick.isBlank()) return false;
        String n = nick.trim().toLowerCase(Locale.ROOT);
        return n.equals("test") || n.equals("тест");
    }

    private static boolean isSystemOrStaffIssuer(String role, String issuerNick) {
        if (isIgnoredTestNick(issuerNick)) {
            return true;
        }
        if (issuerNick != null) {
            String n = issuerNick.trim().toLowerCase(Locale.ROOT);
            if (n.equals("console") || n.equals("rcon") || n.equals("server") || n.equals("anticheat")) {
                return true;
            }
            if (DatabaseManager.isHelper(issuerNick)) {
                return true;
            }
            if (config.myNick != null && !config.myNick.isBlank() && n.equals(config.myNick.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        if (role != null && !role.isBlank()) {
            String r = role.toLowerCase(Locale.ROOT);
            if (r.contains("модер") || r.contains("админ") || r.contains("хелпер")
                    || r.contains("куратор") || r.contains("стаж") || r.contains("консол")
                    || r.contains("руковод") || r.contains("владел") || r.contains("основат")) {
                return true;
            }
            if (!r.contains("донат")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasRuleViolationTextOnly(String text) {
        return CHEAT_CONFESSION_51.matcher(text).find()
                || FAMILY_INSULT_63.matcher(text).find()
                || STAFF_INSULT_62.matcher(text).find()
                || PROMO_MC_SERVER_75.matcher(text).find()
                || PROMO_TG_DC_74.matcher(text).find()
                || SERVER_INSULT_77.matcher(text).find()
                || INSULT_HUMILIATION_THREAT_61.matcher(text).find();
    }

    private static boolean containsRuleNumber(String text, String ruleCode) {
        Matcher m = RULE_NUMBER_EXTRACT.matcher(text);
        while (m.find()) {
            if (m.group(1).equals(ruleCode)) return true;
        }
        return false;
    }

    private static String extractServerPort(String text) {
        Matcher m = PORT_PATTERN.matcher(text);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : null;
    }

    private static String extractPunishDate(String text) {
        Matcher m = PUNISH_DATE_PATTERN.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static LocalDateTime extractPunishDateTime(String text) {
        Matcher m = PUNISH_DATETIME_PATTERN.matcher(text);
        if (m.find()) {
            try {
                return LocalDateTime.parse(m.group(1) + " " + m.group(2), SERVER_DATETIME_FMT);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String cleanReasonText(String raw) {
        if (raw == null) return "";
        String s = stripFormatting(raw).trim();
        s = s.replaceAll("\\(#?(?:surv|anarchy|grief|hub)-\\d+\\)", "").trim();
        s = s.replaceAll("\\[(?:активен|истек|отменено)\\]", "").trim();
        return s;
    }

    private static void markAutoDonatorHandled(String issuer, String victim, long now) {
        String key = (issuer + "->" + victim).toLowerCase(Locale.ROOT);
        recentAutoDonatorHandled.put(key, now);
    }

    private static boolean isRecentlyAutoDonatorHandled(String issuer, String victim, long now) {
        String key = (issuer + "->" + victim).toLowerCase(Locale.ROOT);
        Long ts = recentAutoDonatorHandled.get(key);
        return ts != null && (now - ts) < 15_000L;
    }

    public static void enqueueCommand(String cmd) {
        if (cmd != null && !cmd.isBlank()) {
            commandQueue.offer(cmd.trim());
        }
    }

    public static void recordActionLog(String nick, String rule, String command) {
        actionLogs.add(0, new ActionLogEntry(LocalTime.now().format(TIME_FMT), nick, rule, command));
        if (actionLogs.size() > 150) {
            actionLogs.remove(actionLogs.size() - 1);
        }
    }

    private static void sendClientChatComponent(Component comp) {
        Minecraft client = Minecraft.getInstance();
        if (client == null) return;
        if (client.player != null) {
            client.player.sendSystemMessage(comp);
        }
    }

    public static void info(String msg) {
        sendClientChatComponent(Component.literal("§8[§6AutoModer§8] §r" + msg));
    }

    public static String stripFormatting(String s) {
        return s == null ? "" : s.replaceAll("§[0-9a-fk-orA-FK-OR]", "");
    }

    public static String getDiscordNick() {
        return (config.discordNick != null && !config.discordNick.isBlank()) ? config.discordNick : "yostaaa";
    }

    public static String getToggleKeyName() {
        return toggleModKey != null ? toggleModKey.getTranslatedKeyMessage().getString() : "F8";
    }

    public static String getMenuKeyName() {
        return openMenuKey != null ? openMenuKey.getTranslatedKeyMessage().getString() : "Left Alt";
    }

    public static void ensureStatsPeriodCurrent() {
        LocalDate today = LocalDate.now();
        String dayKey = today.format(SERVER_DATE_FMT);
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        String weekKey = monday.format(SERVER_DATE_FMT);

        boolean changed = false;
        if (!dayKey.equals(config.statsDayKey)) {
            config.statsDayKey = dayKey;
            config.dailyPlaytimeMs = 0L;
            config.dailyBans = 0;
            config.dailyMutes = 0;
            config.dailyChecks = 0;
            changed = true;
        }
        if (!weekKey.equals(config.statsWeekKey)) {
            config.statsWeekKey = weekKey;
            config.weeklyPlaytimeMs = 0L;
            config.weeklyBans = 0;
            config.weeklyMutes = 0;
            config.weeklyChecks = 0;
            changed = true;
        }
        if (changed) {
            saveConfig();
        }
    }

    private static void incrementBanStat() {
        ensureStatsPeriodCurrent();
        config.dailyBans++;
        config.weeklyBans++;
        saveConfig();
    }

    private static void incrementMuteStat() {
        ensureStatsPeriodCurrent();
        config.dailyMutes++;
        config.weeklyMutes++;
        saveConfig();
    }

    public static String formatDurationRussian(long ms) {
        long totalSec = Math.max(0L, ms / 1000L);
        long hours = totalSec / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        return hours + " ч. " + mins + " мин.";
    }

    public static void saveConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(config), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    public static void loadConfig() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                ModConfig loaded = GSON.fromJson(Files.readString(CONFIG_PATH, StandardCharsets.UTF_8), ModConfig.class);
                if (loaded != null) {
                    config = loaded;
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static class ModConfig {
        public boolean enabled = true;
        public boolean autoCheck53 = true;
        public boolean autoPunishDonators = false;
        public boolean cheatRadarEnabled = false;
        public boolean showModuleHud = true;
        public boolean waitForReason = true;
        public int waitSeconds = 2;
        public String myNick = "";
        public String discordNick = "";
        public String twoIpToken = "";

        public String statsDayKey = "";
        public String statsWeekKey = "";
        public long dailyPlaytimeMs = 0L;
        public int dailyBans = 0;
        public int dailyMutes = 0;
        public int dailyChecks = 0;
        public long weeklyPlaytimeMs = 0L;
        public int weeklyBans = 0;
        public int weeklyMutes = 0;
        public int weeklyChecks = 0;
    }
}
