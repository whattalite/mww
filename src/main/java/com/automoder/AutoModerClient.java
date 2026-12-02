package com.automoder;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AutoModerClient implements ClientModInitializer {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("automoder.json");

    static ModConfig config = new ModConfig();
    static KeyMapping toggleKey;
    static KeyMapping menuKey;

    private static String lastClipboard = "";
    private static boolean clipboardInitialized = false;

    private static final Queue<QueuedAction> actionQueue = new ArrayDeque<>();
    private static long nextActionAllowedMs = 0;

    private static PendingRealname pendingRealname = null;
    private static PendingDonatorPunish pendingDonatorPunish = null;

    // Кэш для 5.3 (/alts)
    private static String lastScannedAltsTarget = "";
    private static int lastScannedBannedCount = 0;
    private static long lastScannedAltsMs = 0;
    private static final Map<String, Long> recentlyBanned53 = new HashMap<>();

    static final Set<String> HELPERS_LIST = Set.of(
            "nezex", "rooli303", "menendess1", "astr0hunter", "vict0r",
            "kekey", "whattal1te", "kwickie", "l808", "iq_xlebywka"
    );

    private static final Set<String> FORBIDDEN_BAN_RULES = Set.of(
            "5.2", "5.3", "5.4", "5.19", "6.1", "6.4", "7.1", "7.2", "7.3"
    );

    private static final Set<String> FORBIDDEN_MUTE_RULES = Set.of(
            "5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.8", "5.9", "5.10",
            "5.12", "5.13", "5.14", "5.15", "5.16", "5.17", "5.18", "5.19",
            "6.2", "6.3", "6.4",
            "7.4", "7.5", "7.6", "7.7", "7.8", "7.9", "7.10",
            "8.1", "8.2",
            "9.1", "9.2", "9.3", "9.4", "9.5", "9.6", "9.7"
    );

    private static final Set<String> FORBIDDEN_KICK_RULES = Set.of(
            "5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.9", "5.10",
            "5.12", "5.13", "5.14", "5.15", "5.16", "5.17", "5.18", "5.19",
            "6.1", "6.2", "6.3", "6.4",
            "7.4", "7.5", "7.6", "7.7", "7.8", "7.9", "7.10",
            "8.1", "8.2",
            "9.1", "9.2", "9.3", "9.4", "9.5", "9.6", "9.7", "9.8", "9.9", "10.0"
    );

    private static final Set<String> FORBIDDEN_WARN_RULES = Set.of(
            "5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.9", "5.10",
            "5.12", "5.13", "5.14", "5.15", "5.16", "5.17", "5.18", "5.19",
            "6.1", "6.2", "6.3", "6.4",
            "7.1", "7.2", "7.3", "7.4", "7.5", "7.6", "7.7", "7.8", "7.9", "7.10",
            "8.1", "8.2",
            "9.1", "9.2", "9.3", "9.4", "9.5", "9.6", "9.7"
    );

    private enum DonatorActionType {
        BAN("4h", "5.12", "unban", FORBIDDEN_BAN_RULES),
        MUTE("2h", "5.13", "unmute", FORBIDDEN_MUTE_RULES),
        KICK("1h", "5.14", null, FORBIDDEN_KICK_RULES),
        WARN("30m", "5.15", "unwarn", FORBIDDEN_WARN_RULES);

        final String duration;
        final String ruleCode;
        final String revokeCmd;
        final Set<String> forbiddenRules;

        DonatorActionType(String duration, String ruleCode, String revokeCmd, Set<String> forbiddenRules) {
            this.duration = duration;
            this.ruleCode = ruleCode;
            this.revokeCmd = revokeCmd;
            this.forbiddenRules = forbiddenRules;
        }

        static DonatorActionType fromRussianVerb(String verb) {
            String v = verb.toLowerCase(Locale.ROOT);
            if (v.startsWith("забанен") || v.startsWith("забанил")) return BAN;
            if (v.startsWith("замучен") || v.startsWith("замутил")) return MUTE;
            if (v.startsWith("кикнут") || v.startsWith("кикнул")) return KICK;
            return WARN;
        }
    }

    private static final Pattern ALTS_SCAN_PATTERN = Pattern.compile(
            "Сканируем\\s+игрока\\s+([A-Za-z0-9_]{3,20})",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern SERVER_PORT_PATTERN = Pattern.compile(
            "(?:Сервер:\\s*|server:\\s*|\\b)(surv-\\d+)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PUNISH_HEADER_PATTERN = Pattern.compile(
            "(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?»?\\s*([A-Za-z0-9_]{3,20})\\s+(?:был\\s+)?(забанен|замучен|кикнут|предупрежд[её]н)\\s+([А-Яа-яЁёA-Za-z]+)\\s+([A-Za-z0-9_]{3,20})",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIST_PASSIVE_PATTERN = Pattern.compile(
            "(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?(?:#\\d+\\s*)?(?:Игрок\\s+)?([A-Za-z0-9_]{3,20})\\s+(?:был\\s+)?(забанен|замучен|кикнут|предупрежд[её]н)\\s+(?:([А-Яа-яЁёA-Za-z]+)\\s+)?([A-Za-z0-9_]{3,20})",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIST_ACTIVE_PATTERN = Pattern.compile(
            "(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?(?:#\\d+\\s*)?(?:\\[[^\\]]+\\]\\s*)?(?:([А-Яа-яЁёA-Za-z]+)\\s+)?([A-Za-z0-9_]{3,20})\\s+(забанил|замутил|кикнул|предупредил)\\s+(?:игрока\\s+)?([A-Za-z0-9_]{3,20})",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DONATOR_REASON_PATTERN = Pattern.compile(
            "(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?»?\\s*Причина:\\s*(.+?)(?=\\s*(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?»?\\s*(?:Время|Дата|Истекает|Сервер):|\\)|\\]|$)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern RULE_NUMBER_EXTRACT = Pattern.compile("\\b(\\d{1,2}\\.\\d{1,2})\\b");

    private static final Pattern VALID_WORD_REASONS = Pattern.compile(
            "^(?:" +
            "(?:оск\\S*|оскорбл\\S*|флуд\\S*|спам\\S*|капс\\S*|мат\\S*|нецензур\\S*|" +
            "реклам\\S*|пиар\\S*|попрошай\\S*|чит\\S*|сторон\\S*|багоюз\\S*|дюп\\S*|" +
            "помех\\S*|неадекват\\S*|провокац\\S*|обман\\S*|грифер\\S*|тим\\S*|лив\\S*|" +
            "упом\\S*|родн\\S*|дезинф\\S*|выдач\\S*|попрошайничество)" +
            ")(?:[\\s.,!\\-()\\[\\]]+.*)?$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PROMO_TG_DC_74 = Pattern.compile(
            "(?:https?://)?(?:t\\.me|telegram\\.me|tg://|discord\\.gg|discord\\.com/invite|dsc\\.gg)/[A-Za-z0-9_\\-+]+|" +
            "(?:\\b(?:тгк|телеграм\\S*|телега|дс|дискорд\\S*)\\b.*?(?:подпис\\S*|заход\\S*|залет\\S*|вступай\\S*|ссылк\\S*|@\\w{4,}))|" +
            "(?:(?:подпис\\S*|заход\\S*|залет\\S*|вступай\\S*|ссылк\\S*|@\\w{4,}).*?\\b(?:тгк|телеграм\\S*|телега|дс|дискорд\\S*)\\b)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PROMO_MC_SERVER_75 = Pattern.compile(
            "(?:\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d{2,5})?\\b)|" +
            "(?:\\b(?!masedworld)[a-z0-9\\-]{3,25}\\.(?:ru|su|com|net|org|fun|me|pw|xyz|online|site|club|pro|gg|mc)(?::\\d{2,5})?\\b)|" +
            "(?:\\b(?:заходите|залетайте|айпи|ip)\\s+(?:на\\s+)?(?:мой\\s+|новый\\s+|топ\\s+)?(?:серв\\S*|анарх\\S*|гриф\\S*))",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern SERVER_INSULT_77 = Pattern.compile(
            "(?:\\b(?:серв\\S*|сервер\\S*|проект\\S*|масед\\S*|mased\\S*|mw|мв)\\b.*?" +
            "(?:говн\\S*|хуйн\\S*|хует\\S*|помойк\\S*|параш\\S*|кал\\b|дерьм\\S*|мусор\\S*|уебищ\\S*|уёбищ\\S*|дрисн\\S*|шлак\\S*|сдох\\S*))|" +
            "(?:(?:говн\\S*|хуйн\\S*|хует\\S*|помойк\\S*|параш\\S*|дерьм\\S*|мусор\\S*|уебищ\\S*|уёбищ\\S*|дрисн\\S*|шлак\\S*).*?" +
            "\\b(?:серв\\S*|сервер\\S*|проект\\S*|масед\\S*|mased\\S*|mw|мв)\\b)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern FAMILY_INSULT_63 = Pattern.compile(
            "(?:\\b(?:мам\\S*|мать|матер\\S*|мамаш\\S*|мамку|маму|маме|мамы|мама|матери|батя\\S*|бат[юеи]\\S*|отц\\S*|отец|пап[ауеы]\\S*|папаш\\S*|сестр\\S*|брат\\S*|родн\\S*|семь\\S*|дед\\S*|бабк\\S*|бабуш\\S*|родител\\S*|т[её]щ\\S*|отчим\\S*|мачех\\S*|сын\\S*|доч\\S*)\\b.*?" +
            "(?:еб\\S*|ёб\\S*|трах\\S*|пидор\\S*|пидр\\S*|шлюх\\S*|сук\\S*|суч\\S*|мраз\\S*|хуй\\S*|хуе\\S*|хуё\\S*|хуи\\S*|бля\\S*|сос\\S*|сдох\\S*|умер\\S*|умр\\S*|подох\\S*|конч\\S*|уеб\\S*|уёб\\S*|гандон\\S*|гондон\\S*|шмар\\S*|шалав\\S*|даун\\S*|чмо\\S*|лох\\S*|тварь\\S*|твар\\S*|в\\s*канав\\S*|под\\s*забор\\S*|без\\s*мам\\S*|сирот\\S*|детдом\\S*))|" +
            "(?:(?:еб\\S*|ёб\\S*|трах\\S*|пидор\\S*|пидр\\S*|шлюх\\S*|сук\\S*|суч\\S*|мраз\\S*|хуй\\S*|хуе\\S*|хуё\\S*|хуи\\S*|бля\\S*|сос\\S*|сдох\\S*|умер\\S*|умр\\S*|подох\\S*|конч\\S*|уеб\\S*|уёб\\S*|гандон\\S*|гондон\\S*|шмар\\S*|шалав\\S*|даун\\S*|чмо\\S*|лох\\S*|тварь\\S*|твар\\S*|в\\s*канав\\S*|под\\s*забор\\S*).*?" +
            "\\b(?:мам\\S*|мать|матер\\S*|мамаш\\S*|батя\\S*|бат[юеи]\\S*|отц\\S*|отец|пап[ауеы]\\S*|сестр\\S*|брат\\S*|родн\\S*|семь\\S*|дед\\S*|бабк\\S*|бабуш\\S*|родител\\S*|отчим\\S*|мачех\\S*)\\b)|" +
            "(?:\\b(?:mq|мкью|мкю|мать\\s*ебал|маму\\s*ебал|ебал\\s*мать|ебал\\s*маму|мать\\s*в\\s*канаве|без\\s*матери|сын\\s*шлюхи|сын\\s*шалавы|сын\\s*бляди|сын\\s*собаки|сын\\s*говна)\\b)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern INSULT_HUMILIATION_THREAT_61 = Pattern.compile(
            "\\b(?:" +
            "даун\\S*|еблан\\S*|ебанат\\S*|ебан\\S*|ебуч\\S*|пидор\\S*|пидр\\S*|пидарас\\S*|педик\\S*|" +
            "хуесос\\S*|хуисос\\S*|хуйло\\S*|хуил\\S*|хуеплет\\S*|хуеплёт\\S*|" +
            "уеб\\S*|уёб\\S*|уебок\\S*|уёбок\\S*|уебан\\S*|уебищ\\S*|уёбищ\\S*|" +
            "шлюх\\S*|шалав\\S*|шмар\\S*|бляд\\S*|блят\\S*|мраз\\S*|тварь\\S*|твар\\S*|" +
            "выбляд\\S*|выродок\\S*|гандон\\S*|гондон\\S*|чмо\\S*|чмошник\\S*|чмыр\\S*|" +
            "долбоеб\\S*|долбоёб\\S*|долбаеб\\S*|долбаёб\\S*|дебил\\S*|дегенерат\\S*|имбецил\\S*|" +
            "кретин\\S*|идиот\\S*|придурок\\S*|придур\\S*|мудак\\S*|мудил\\S*|мудозвон\\S*|" +
            "сучар\\S*|сук[аи]\\b|псина\\S*|шавка\\S*|чушк\\S*|чухан\\S*|петух\\S*|петушар\\S*|" +
            "гавноед\\S*|говноед\\S*|хуеглот\\S*|пиздобол\\S*|залуп\\S*|конч\\S*|" +
            "опущен\\S*|терпил\\S*|соси\\S*|отсос\\S*|хуй\\s*соси|пошел\\s*нахуй|пошёл\\s*нахуй|иди\\s*нахуй|" +
            "нищ\\S*|нищеброд\\S*|бездар\\S*|клоун\\S*|лох\\S*|лошар\\S*|бомж\\S*|слит\\S*|попущ\\S*|" +
            "обоссан\\S*|обосран\\S*|беспомощ\\S*|жалк\\S*|позор\\S*|слабак\\S*|слаб\\S*|рак\\b|ракал\\S*|" +
            "подсос\\S*|шестерк\\S*|шестёрк\\S*|раб\\b|рабыня\\S*|собака\\s*сутулая|черт\\b|чёрт\\b|" +
            "сдохни\\S*|подохни\\S*|убью\\S*|убить\\s*тебя|вырежу\\S*|зарежу\\S*|вскройся\\S*|убейся\\S*|" +
            "найду\\s*тебя|вычислю\\S*|по\\s*айпи\\s*вычислю|жди\\s*докс\\S*|задокс\\S*|доксн\\S*|" +
            "сватн\\S*|засват\\S*|жди\\s*сват\\S*|взломаю\\S*|снесу\\s*тебе|ебало\\s*разобью|разобью\\s*ебало|" +
            "зубы\\s*выбью|ноги\\s*переломаю|голову\\s*отрежу|повесься\\S*|захлебнись\\S*" +
            ")\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CHAT_MSG_PATTERN = Pattern.compile(
            "^(?:\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*)?(?:\\[[^\\]]+\\]\\s*)*(?:[^\\s⇨»:\\[\\]]+\\s+){0,4}(~?[A-Za-z0-9_]{3,20})\\s*(?:⇨|»|:)\\s*(.+)$"
    );

    private static final Pattern REALNAME_PATTERN = Pattern.compile(
            "^>?\\s*~?([A-Za-z0-9_]+)\\s+является\\s+([A-Za-z0-9_]+)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern NICK_EXTRACT_PATTERN = Pattern.compile("([A-Za-z0-9_]{3,20})");

    static String getToggleKeyName() {
        return toggleKey != null ? toggleKey.getTranslatedKeyMessage().getString() : "F8";
    }

    static String getMenuKeyName() {
        return menuKey != null ? menuKey.getTranslatedKeyMessage().getString() : "RShift";
    }

    static String getDiscordNick() {
        if (config.discordNick == null || config.discordNick.isBlank()) {
            return "yostaaa";
        }
        return config.discordNick.trim();
    }

    @Override
    public void onInitializeClient() {
        loadConfig();
        DatabaseManager.verifySavedNickAsync();

        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("automoder", "general"));

        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.automoder.toggle",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F8,
                category
        ));

        menuKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.automoder.menu",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT_SHIFT,
                category
        ));

        registerCommands();
        registerChatListener();
        registerTickListener();
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("ww")
                    .executes(ctx -> {
                        if (!DatabaseManager.isAuthorized()) {
                            info("§cДоступ запрещён: §e" + DatabaseManager.getDetailedStatus() + "§7. Зарегистрируйтесь через §e/automoder reg <ник>");
                            return 0;
                        }

                        Minecraft client = Minecraft.getInstance();
                        if (client.player == null || client.getConnection() == null) return 0;

                        String rawClip = client.keyboardHandler.getClipboard();
                        if (rawClip == null) rawClip = "";
                        String cleanClip = stripColors(rawClip).trim();

                        String targetNick = extractNickFromClipboard(cleanClip);
                        if (targetNick == null) {
                            info("§cВ буфере обмена не найден ник игрока для /ww.");
                            return 0;
                        }

                        String ds = getDiscordNick();
                        enqueueCommandWithDelay("tpohere " + targetNick, 2000);
                        enqueueChatMessage(
                                targetNick + " Приветствую, необходимо добавиться в дискорд для проведения проверки на запрещённые модификаторы, юз: " + ds + " | У вас есть 5 минут чтобы оставить заявку | В Случае ОТКАЗА/ИГНОРИРОВАНИЯ просьбы пройти на проверку = моментальная блокировка"
                        );

                        info("Вызов на проверку §e" + targetNick + "§7 отправлен (ДС: §b" + ds + "§7).");
                        return 1;
                    })
            );

            dispatcher.register(ClientCommandManager.literal("automoder")
                    .executes(ctx -> {
                        Minecraft client = Minecraft.getInstance();
                        client.execute(() -> client.setScreen(new AutoModerScreen()));
                        return 1;
                    })
                    .then(ClientCommandManager.literal("reg")
                            .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                    .executes(ctx -> {
                                        String nick = StringArgumentType.getString(ctx, "nick");
                                        info("Проверка и привязка ника §e" + nick + "§7 в базе данных...");
                                        DatabaseManager.registerNickAsync(nick).thenAccept(st -> {
                                            Minecraft.getInstance().execute(() -> {
                                                if (st == DatabaseManager.AuthState.AUTHORIZED) {
                                                    info("§aУспешно! Ник §e" + nick + " §aзакреплён за этим ПК. Мод активен.");
                                                } else {
                                                    info("§cОшибка регистрации: §e" + DatabaseManager.getDetailedStatus());
                                                }
                                            });
                                        });
                                        return 1;
                                    })))
                    .then(ClientCommandManager.literal("ds")
                            .then(ClientCommandManager.argument("discord", StringArgumentType.greedyString())
                                    .executes(ctx -> {
                                        String ds = StringArgumentType.getString(ctx, "discord").trim();
                                        if (ds.isEmpty()) return 0;
                                        config.discordNick = ds;
                                        saveConfig();
                                        info("§aДискорд для /ww обновлён: §b" + ds);
                                        return 1;
                                    })))
                    .then(ClientCommandManager.literal("toggle")
                            .executes(ctx -> {
                                if (!DatabaseManager.isAuthorized()) {
                                    info("§cМод заблокирован: §e" + DatabaseManager.getDetailedStatus());
                                    return 0;
                                }
                                config.enabled = !config.enabled;
                                saveConfig();
                                info("Статус мода: " + (config.enabled ? "§aВКЛ" : "§cВЫКЛ"));
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("status")
                            .executes(ctx -> {
                                info("Доступ: §e" + DatabaseManager.getDetailedStatus()
                                        + " §7| Работа: " + (config.enabled ? "§aВКЛ" : "§cВЫКЛ")
                                        + " §7| ДС: §b" + getDiscordNick()
                                        + " §7| Ожидание 2-й строки: " + (config.waitForReason ? "§aВКЛ (" + config.waitSeconds + "с)" : "§cВЫКЛ"));
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("db")
                            .then(ClientCommandManager.argument("key", StringArgumentType.word())
                                    .then(ClientCommandManager.literal("addhelper")
                                            .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                                    .executes(ctx -> handleDbAdmin(
                                                            StringArgumentType.getString(ctx, "key"),
                                                            "addhelper",
                                                            StringArgumentType.getString(ctx, "nick")
                                                    ))))
                                    .then(ClientCommandManager.literal("delhelper")
                                            .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                                    .executes(ctx -> handleDbAdmin(
                                                            StringArgumentType.getString(ctx, "key"),
                                                            "delhelper",
                                                            StringArgumentType.getString(ctx, "nick")
                                                    ))))
                                    .then(ClientCommandManager.literal("free")
                                            .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                                    .executes(ctx -> handleDbAdmin(
                                                            StringArgumentType.getString(ctx, "key"),
                                                            "free",
                                                            StringArgumentType.getString(ctx, "nick")
                                                    ))))
                                    .then(ClientCommandManager.literal("occupy")
                                            .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                                    .executes(ctx -> handleDbAdmin(
                                                            StringArgumentType.getString(ctx, "key"),
                                                            "occupy",
                                                            StringArgumentType.getString(ctx, "nick")
                                                    ))))
                            ))
            );
        });
    }

    private int handleDbAdmin(String key, String action, String targetNick) {
        if (!DatabaseManager.checkAdminKey(key)) {
            info("§cНеверный админ-ключ базы данных.");
            return 0;
        }
        switch (action) {
            case "addhelper" -> DatabaseManager.adminSetHelper(targetNick, true)
                    .thenAccept(ok -> Minecraft.getInstance().execute(() ->
                            info(ok ? "§aНик §e" + targetNick + " §aдобавлен в список хелперов БД." : "§cОшибка записи в БД.")));
            case "delhelper" -> DatabaseManager.adminSetHelper(targetNick, false)
                    .thenAccept(ok -> Minecraft.getInstance().execute(() ->
                            info(ok ? "§aНик §e" + targetNick + " §aудалён из списка хелперов и освобождён." : "§cОшибка записи в БД.")));
            case "free" -> DatabaseManager.adminSetOccupied(targetNick, false)
                    .thenAccept(ok -> Minecraft.getInstance().execute(() ->
                            info(ok ? "§aПривязка ника §e" + targetNick + " §aсброшена (теперь свободен)." : "§cОшибка записи в БД.")));
            case "occupy" -> DatabaseManager.adminSetOccupied(targetNick, true)
                    .thenAccept(ok -> Minecraft.getInstance().execute(() ->
                            info(ok ? "§aНик §e" + targetNick + " §aпомечен как занятый в БД." : "§cОшибка записи в БД.")));
        }
        return 1;
    }

    private void registerTickListener() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) return;

            while (menuKey.consumeClick()) {
                client.setScreen(new AutoModerScreen());
            }

            while (toggleKey.consumeClick()) {
                if (!DatabaseManager.isAuthorized()) {
                    info("§cМод не активирован: §e" + DatabaseManager.getDetailedStatus());
                    continue;
                }
                config.enabled = !config.enabled;
                saveConfig();
                info("AutoModer: " + (config.enabled ? "§aВКЛЮЧЕН" : "§cВЫКЛЮЧЕН"));
            }

            if (!DatabaseManager.isAuthorized()) {
                return;
            }

            long now = System.currentTimeMillis();

            if (!actionQueue.isEmpty() && now >= nextActionAllowedMs) {
                QueuedAction action = actionQueue.poll();
                if (action != null && client.getConnection() != null) {
                    if (action.isCommand) {
                        client.getConnection().sendCommand(action.payload);
                    } else {
                        client.getConnection().sendChat(action.payload);
                    }
                    nextActionAllowedMs = now + action.delayAfterMs;
                }
            }

            if (pendingDonatorPunish != null && now >= pendingDonatorPunish.deadlineMs) {
                PendingDonatorPunish p = pendingDonatorPunish;
                pendingDonatorPunish = null;
                issueDonatorPunishment(p.donatorNick, p.victimNick, p.actionType, "время ожидания 2-й строки истекло", p.targetPort);
            }

            if (!config.enabled) return;

            String clip = client.keyboardHandler.getClipboard();
            if (clip == null || clip.isBlank()) {
                return;
            }

            if (!clipboardInitialized) {
                lastClipboard = clip;
                clipboardInitialized = true;
                return;
            }

            if (!clip.equals(lastClipboard)) {
                lastClipboard = clip;
                String cleanClip = stripColors(clip).trim();
                if (!cleanClip.isEmpty()) {
                    handleClipboardText(cleanClip);
                }
            }
        });
    }

    private void registerChatListener() {
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!DatabaseManager.isAuthorized() || !config.enabled) return;

            String raw = stripColors(message.getString()).trim();
            if (raw.isEmpty()) return;

            long now = System.currentTimeMillis();

            if (pendingRealname != null) {
                if (now - pendingRealname.createdMs > 5000) {
                    pendingRealname = null;
                } else {
                    Matcher m = REALNAME_PATTERN.matcher(raw);
                    if (m.find()) {
                        String fake = m.group(1);
                        String real = m.group(2);
                        if (fake.equalsIgnoreCase(pendingRealname.fakeNick)) {
                            String msgToProcess = pendingRealname.messageText;
                            pendingRealname = null;
                            processChatViolation(real, msgToProcess);
                            return;
                        }
                    }
                }
            }

            Matcher altsChatM = ALTS_SCAN_PATTERN.matcher(raw);
            if (altsChatM.find()) {
                lastScannedAltsTarget = altsChatM.group(1);
                lastScannedBannedCount = 0;
                lastScannedAltsMs = now;
                return;
            }

            if (!lastScannedAltsTarget.isEmpty() && now - lastScannedAltsMs <= 2000) {
                int redCount = countRedNicksInMessage(message);
                if (redCount > 0) {
                    lastScannedBannedCount += redCount;
                }
            }
        });
    }

    private void handleClipboardText(String text) {
        long now = System.currentTimeMillis();

        // 0. Сканирование /alts ("Сканируем игрока <Ник>...") -> 5.3
        Matcher altsMatcher = ALTS_SCAN_PATTERN.matcher(text);
        if (altsMatcher.find()) {
            String targetNick = altsMatcher.group(1);
            if (isHelper(targetNick)) {
                return;
            }
            if (!targetNick.equalsIgnoreCase(lastScannedAltsTarget) || now - lastScannedAltsMs > 300_000L) {
                return;
            }
            if (isRecentlyBanned53(targetNick)) {
                info("§e" + targetNick + " §7уже есть в списке забаненных по §c5.3§7.");
                return;
            }

            markBanned53(targetNick);
            String bannedInfo = lastScannedBannedCount > 0
                    ? " (забаненных твинков: §c" + lastScannedBannedCount + "§7)"
                    : "";
            info("5.3 (/alts): §e" + targetNick + "§7" + bannedInfo + " → §c/ban " + targetNick + " 5.3");
            enqueueCommand("ban " + targetNick + " 5.3");
            return;
        }

        String normalized = text.replaceAll("\\r?\\n+", " ")
                                .replaceAll("\\s{2,}", " ")
                                .trim();

        String detectedPort = extractServerPort(normalized);

        // 1. Если активно ожидание 2-й строки и скопирована строка "Причина: ..."
        if (pendingDonatorPunish != null && now < pendingDonatorPunish.deadlineMs) {
            Matcher reasonOnlyM = DONATOR_REASON_PATTERN.matcher(normalized);
            Matcher headerCheckM = PUNISH_HEADER_PATTERN.matcher(normalized);
            if (reasonOnlyM.find() && !headerCheckM.find()) {
                PendingDonatorPunish p = pendingDonatorPunish;
                pendingDonatorPunish = null;
                String port = detectedPort != null ? detectedPort : p.targetPort;
                String reason = cleanReasonText(reasonOnlyM.group(1));
                evaluateDonatorReasonAndPunish(p.donatorNick, p.victimNick, p.actionType, reason, port);
                return;
            }
        }

        // 2. Копирование наказания из чата ("забанен", "замучен", "кикнут", "предупрежден")
        Matcher headerM = PUNISH_HEADER_PATTERN.matcher(normalized);
        if (headerM.find()) {
            String victimNick = headerM.group(1).trim();
            DonatorActionType actionType = DonatorActionType.fromRussianVerb(headerM.group(2));
            String issuerRole = headerM.group(3).toLowerCase(Locale.ROOT);
            String issuerNick = headerM.group(4).trim();

            if (isStaffRole(issuerRole) || isHelper(issuerNick)) {
                return;
            }

            Matcher inlineReasonM = DONATOR_REASON_PATTERN.matcher(normalized);
            if (inlineReasonM.find()) {
                pendingDonatorPunish = null;
                String reason = cleanReasonText(inlineReasonM.group(1));
                evaluateDonatorReasonAndPunish(issuerNick, victimNick, actionType, reason, detectedPort);
                return;
            }

            if (!config.waitForReason) {
                pendingDonatorPunish = null;
                issueDonatorPunishment(issuerNick, victimNick, actionType, "мгновенная выдача", detectedPort);
            } else {
                int waitSec = Math.max(1, Math.min(30, config.waitSeconds));
                pendingDonatorPunish = new PendingDonatorPunish(issuerNick, victimNick, actionType, now + waitSec * 1000L, detectedPort);
                info("§7Зафиксировано действие (§e" + actionType.ruleCode + "§7) от §e" + issuerNick + "§7 по §e" + victimNick + "§7. Ожидание 2-й строки (§e" + waitSec + "с§7)...");
            }
            return;
        }

        // 3. Строка из листов наказаний (/kicklist, /banlist, /mutelist, /warnlist)
        if (tryHandlePunishListLine(normalized, detectedPort)) {
            return;
        }

        // 4. Обычные сообщения игроков в чате (6.1 / 6.3 / 7.4 / 7.5 / 7.7 + /realname)
        String firstLine = text.split("\\r?\\n")[0].trim();
        Matcher chatMatcher = CHAT_MSG_PATTERN.matcher(firstLine);
        if (chatMatcher.find()) {
            String rawNick = chatMatcher.group(1);
            String msgContent = chatMatcher.group(2).trim();

            if (isHelper(rawNick.replace("~", ""))) {
                return;
            }

            if (rawNick.startsWith("~")) {
                String cleanFakeNick = rawNick.substring(1);
                pendingRealname = new PendingRealname(cleanFakeNick, msgContent, now);
                enqueueCommand("realname " + cleanFakeNick);
            } else {
                processChatViolation(rawNick, msgContent);
            }
        }
    }

    private boolean tryHandlePunishListLine(String normalized, String targetPort) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (!lower.contains("забанен") && !lower.contains("забанил")
                && !lower.contains("замучен") && !lower.contains("замутил")
                && !lower.contains("кикнут") && !lower.contains("кикнул")
                && !lower.contains("предупрежд") && !lower.contains("предупредил")) {
            return false;
        }

        DonatorActionType actionType = null;
        String issuerRole = "";
        String issuerNick = null;
        String victimNick = null;
        int matchEnd = 0;

        Matcher passiveM = LIST_PASSIVE_PATTERN.matcher(normalized);
        if (passiveM.find()) {
            victimNick = passiveM.group(1).trim();
            actionType = DonatorActionType.fromRussianVerb(passiveM.group(2));
            issuerRole = passiveM.group(3) != null ? passiveM.group(3).toLowerCase(Locale.ROOT) : "";
            issuerNick = passiveM.group(4).trim();
            matchEnd = passiveM.end();
        } else {
            Matcher activeM = LIST_ACTIVE_PATTERN.matcher(normalized);
            if (activeM.find()) {
                issuerRole = activeM.group(1) != null ? activeM.group(1).toLowerCase(Locale.ROOT) : "";
                issuerNick = activeM.group(2).trim();
                actionType = DonatorActionType.fromRussianVerb(activeM.group(3));
                victimNick = activeM.group(4).trim();
                matchEnd = activeM.end();
            }
        }

        if (actionType == null || issuerNick == null || issuerNick.isEmpty()) {
            return false;
        }

        if (isStaffRole(issuerRole) || isHelper(issuerNick)) {
            return true;
        }

        pendingDonatorPunish = null;

        Matcher reasonM = DONATOR_REASON_PATTERN.matcher(normalized);
        if (reasonM.find()) {
            String reason = cleanReasonText(reasonM.group(1));
            evaluateDonatorReasonAndPunish(issuerNick, victimNick, actionType, reason, targetPort);
            return true;
        }

        String tail = normalized.substring(matchEnd)
                .replaceFirst("^[\\s|\\-–—:()\\[\\]]+", "")
                .replaceFirst("[)\\]]+$", "")
                .trim();

        if (!tail.isEmpty()
                && !tail.toLowerCase(Locale.ROOT).startsWith("время")
                && !tail.toLowerCase(Locale.ROOT).startsWith("дата")
                && !tail.toLowerCase(Locale.ROOT).startsWith("сервер")) {
            evaluateDonatorReasonAndPunish(issuerNick, victimNick, actionType, cleanReasonText(tail), targetPort);
        } else {
            issueDonatorPunishment(issuerNick, victimNick, actionType, "из листа (без причины)", targetPort);
        }
        return true;
    }

    private static String extractServerPort(String text) {
        Matcher m = SERVER_PORT_PATTERN.matcher(text);
        if (m.find()) {
            return m.group(1).toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private static String cleanReasonText(String rawReason) {
        return rawReason
                .replace("»", "")
                .replaceFirst("^[\\s:()\\[\\]]+", "")
                .replaceFirst("[)\\]]+$", "")
                .trim();
    }

    private static boolean isStaffRole(String roleLower) {
        return roleLower.startsWith("модер")
                || roleLower.startsWith("хелпер")
                || roleLower.startsWith("админ")
                || roleLower.startsWith("куратор");
    }

    private void evaluateDonatorReasonAndPunish(String donatorNick, String victimNick, DonatorActionType actionType, String reason, String targetPort) {
        if (reason.isEmpty()) {
            issueDonatorPunishment(donatorNick, victimNick, actionType, "пустая причина", targetPort);
            return;
        }

        if (checkAndPunishRuleViolation(donatorNick, reason, true, targetPort)) {
            enqueueRevokePunishment(victimNick, actionType, targetPort);
            return;
        }

        Matcher ruleMatcher = RULE_NUMBER_EXTRACT.matcher(reason);
        boolean foundAnyRuleNumber = false;
        while (ruleMatcher.find()) {
            foundAnyRuleNumber = true;
            String ruleNum = ruleMatcher.group(1);
            if (actionType.forbiddenRules.contains(ruleNum)) {
                issueDonatorPunishment(donatorNick, victimNick, actionType, "запрещённый пункт " + ruleNum + " для этого типа наказания", targetPort);
                return;
            }
        }

        if (foundAnyRuleNumber) {
            info("§aПункт правила в причине «§e" + reason + "§a» допустим — бан для §e" + donatorNick + "§a не требуется.");
            return;
        }

        if (VALID_WORD_REASONS.matcher(reason).matches()) {
            info("§aПричина «§e" + reason + "§a» корректна — бан для §e" + donatorNick + "§a не требуется.");
            return;
        }

        issueDonatorPunishment(donatorNick, victimNick, actionType, "некорректная причина «" + reason + "»", targetPort);
    }

    private void issueDonatorPunishment(String donatorNick, String victimNick, DonatorActionType actionType, String details, String targetPort) {
        String portSuffix = (targetPort != null && !targetPort.isEmpty()) ? " server:" + targetPort : "";
        String banCmd = "ban " + donatorNick + " " + actionType.duration + " " + actionType.ruleCode + portSuffix;
        info(actionType.ruleCode + ": §e" + donatorNick + " §7(" + details + ") → §c/" + banCmd);
        enqueueCommand(banCmd);
        enqueueRevokePunishment(victimNick, actionType, targetPort);
    }

    private void enqueueRevokePunishment(String victimNick, DonatorActionType actionType, String targetPort) {
        if (actionType.revokeCmd == null || victimNick == null || victimNick.isEmpty()) {
            return;
        }
        String portSuffix = (targetPort != null && !targetPort.isEmpty()) ? " server:" + targetPort : "";
        String revokeFullCmd = actionType.revokeCmd + " " + victimNick + portSuffix;
        info("Снятие наказания: §e" + victimNick + " §7→ §a/" + revokeFullCmd);
        enqueueCommand(revokeFullCmd);
    }

    private void processChatViolation(String nick, String msg) {
        checkAndPunishRuleViolation(nick, msg, false, null);
    }

    private boolean checkAndPunishRuleViolation(String nick, String text, boolean fromReason, String targetPort) {
        String sourceTag = fromReason ? " в причине" : "";

        if (FAMILY_INSULT_63.matcher(text).find()) {
            enqueueWithOptionalPort("6.3" + sourceTag, nick, "ban " + nick + " 2d 6.3", targetPort);
            return true;
        }

        if (PROMO_MC_SERVER_75.matcher(text).find()) {
            enqueueWithOptionalPort("7.5 (пиар сервера)" + sourceTag, nick, "ban " + nick + " 7.5", targetPort);
            return true;
        }

        if (PROMO_TG_DC_74.matcher(text).find()) {
            enqueueWithOptionalPort("7.4 (пиар ТГК/ДС)" + sourceTag, nick, "ban " + nick + " 7d 7.4", targetPort);
            return true;
        }

        if (SERVER_INSULT_77.matcher(text).find()) {
            enqueueWithOptionalPort("7.7 (оск. сервера)" + sourceTag, nick, "ban " + nick + " 7d 7.7", targetPort);
            return true;
        }

        if (INSULT_HUMILIATION_THREAT_61.matcher(text).find()) {
            enqueueWithOptionalPort("6.1 (оск./унижение/угроза)" + sourceTag, nick, "mute " + nick + " 2h 6.1", targetPort);
            return true;
        }

        return false;
    }

    private void enqueueWithOptionalPort(String label, String nick, String cmd, String targetPort) {
        String fullCmd = (targetPort != null && !targetPort.isEmpty()) ? cmd + " server:" + targetPort : cmd;
        info(label + ": §e" + nick + " §7→ §c/" + fullCmd);
        enqueueCommand(fullCmd);
    }

    private static String extractNickFromClipboard(String cleanClip) {
        Matcher chatM = CHAT_MSG_PATTERN.matcher(cleanClip.split("\\r?\\n")[0].trim());
        if (chatM.find()) {
            return chatM.group(1).replace("~", "");
        }
        Matcher nickM = NICK_EXTRACT_PATTERN.matcher(cleanClip);
        if (nickM.find()) {
            return nickM.group(1);
        }
        return null;
    }

    private static int countRedNicksInMessage(Component message) {
        final int[] count = {0};
        message.visit((style, part) -> {
            if (style.getColor() != null) {
                int rgb = style.getColor().getValue();
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (r >= 170 && g <= 95 && b <= 95) {
                    Matcher m = NICK_EXTRACT_PATTERN.matcher(part);
                    while (m.find()) {
                        String word = m.group(1);
                        if (!word.equalsIgnoreCase("Забанен")) {
                            count[0]++;
                        }
                    }
                }
            }
            return Optional.empty();
        }, Style.EMPTY);
        return count[0];
    }

    private static boolean isRecentlyBanned53(String nick) {
        String lower = nick.toLowerCase(Locale.ROOT);
        if (config.banned53Nicks != null && config.banned53Nicks.contains(lower)) {
            return true;
        }
        Long ts = recentlyBanned53.get(lower);
        return ts != null && System.currentTimeMillis() - ts <= 86_400_000L;
    }

    private static void markBanned53(String nick) {
        String lower = nick.toLowerCase(Locale.ROOT);
        recentlyBanned53.put(lower, System.currentTimeMillis());
        if (config.banned53Nicks == null) {
            config.banned53Nicks = new ArrayList<>();
        }
        if (!config.banned53Nicks.contains(lower)) {
            config.banned53Nicks.add(lower);
            saveConfig();
        }
    }

    private static boolean isHelper(String nick) {
        return HELPERS_LIST.contains(nick.toLowerCase(Locale.ROOT));
    }

    static void enqueueCommand(String cmd) {
        actionQueue.add(new QueuedAction(true, cmd, 450));
    }

    static void enqueueCommandWithDelay(String cmd, long delayAfterMs) {
        actionQueue.add(new QueuedAction(true, cmd, delayAfterMs));
    }

    static void enqueueChatMessage(String message) {
        actionQueue.add(new QueuedAction(false, message, 450));
    }

    private static String stripColors(String input) {
        return input.replaceAll("§.", "");
    }

    static void info(String msg) {
        Minecraft client = Minecraft.getInstance();
        if (client.gui != null) {
            client.gui.getChat().addMessage(Component.literal("§8[§6AutoModer§8] §7" + msg));
        }
    }

    static void loadConfig() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                config = GSON.fromJson(Files.readString(CONFIG_PATH), ModConfig.class);
                if (config == null) config = new ModConfig();
                if (config.myNick == null) config.myNick = "";
                if (config.discordNick == null || config.discordNick.isBlank()) config.discordNick = "yostaaa";
                if (config.banned53Nicks == null) config.banned53Nicks = new ArrayList<>();
                if (config.waitSeconds < 1 || config.waitSeconds > 15) {
                    config.waitSeconds = 3;
                }
            } else {
                saveConfig();
            }
        } catch (IOException e) {
            config = new ModConfig();
        }
    }

    static void saveConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(config));
        } catch (IOException ignored) {
        }
    }

    static class ModConfig {
        boolean enabled = true;
        String myNick = "";
        String discordNick = "yostaaa";
        boolean waitForReason = true;
        int waitSeconds = 3;
        List<String> banned53Nicks = new ArrayList<>();
    }

    private record QueuedAction(boolean isCommand, String payload, long delayAfterMs) {}

    private record PendingRealname(String fakeNick, String messageText, long createdMs) {}

    private record PendingDonatorPunish(String donatorNick, String victimNick, DonatorActionType actionType, long deadlineMs, String targetPort) {}
}