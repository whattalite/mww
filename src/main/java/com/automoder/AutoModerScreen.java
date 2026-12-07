package com.automoder;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.Collection;
import java.util.List;

public class AutoModerScreen extends Screen {

    private enum Tab {
        MODULES("Модули"),
        CHECKS("Проверки / IP"),
        NOTES("Заметки"),
        LOGS("Логи и чат"),
        STATS("Статистика"),
        SETTINGS("Настройки");

        final String title;

        Tab(String title) {
            this.title = title;
        }
    }

    private Tab currentTab = Tab.MODULES;
    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;

    // Поля ввода
    private EditBox nickRegBox;
    private EditBox targetPlayerBox;
    private EditBox banReason51Box;
    private EditBox noteNickBox;
    private EditBox noteTextBox;
    private EditBox discordNickBox;
    private EditBox twoIpTokenBox;
    private EditBox waitSecBox;

    public AutoModerScreen() {
        super(Component.literal("AutoModer"));
    }

    @Override
    protected void init() {
        super.init();
        this.panelW = Math.min(540, this.width - 24);
        this.panelH = Math.min(340, this.height - 24);
        this.panelX = (this.width - this.panelW) / 2;
        this.panelY = (this.height - this.panelH) / 2;

        // Вкладки сверху
        Tab[] tabs = Tab.values();
        int tabGap = 4;
        int tabW = (this.panelW - 24 - tabGap * (tabs.length - 1)) / tabs.length;
        int tabY = this.panelY + 28;

        for (int i = 0; i < tabs.length; i++) {
            Tab tab = tabs[i];
            int tx = this.panelX + 12 + i * (tabW + tabGap);
            String label = (tab == currentTab) ? "§b§l" + tab.title : "§7" + tab.title;
            this.addRenderableWidget(Button.builder(Component.literal(label), btn -> {
                this.currentTab = tab;
                this.rebuildWidgets();
            }).bounds(tx, tabY, tabW, 20).build());
        }

        // Кнопка закрытия
        this.addRenderableWidget(Button.builder(Component.literal("§c✕"), btn -> this.onClose())
                .bounds(this.panelX + this.panelW - 26, this.panelY + 6, 18, 16)
                .build());

        int contentY = this.panelY + 58;
        int leftX = this.panelX + 16;
        int colW = this.panelW - 32;

        if (!DatabaseManager.isAuthorized()) {
            initAuthWidgets(leftX, contentY, colW);
            return;
        }

        switch (currentTab) {
            case MODULES -> initModulesWidgets(leftX, contentY, colW);
            case CHECKS -> initChecksWidgets(leftX, contentY, colW);
            case NOTES -> initNotesWidgets(leftX, contentY, colW);
            case LOGS -> initLogsWidgets(leftX, contentY, colW);
            case STATS -> initStatsWidgets(leftX, contentY, colW);
            case SETTINGS -> initSettingsWidgets(leftX, contentY, colW);
        }
    }

    private void initAuthWidgets(int x, int y, int w) {
        this.nickRegBox = new EditBox(this.font, x, y + 36, w - 110, 20, Component.literal("Ник хелпера"));
        this.nickRegBox.setMaxLength(24);
        this.nickRegBox.setValue(AutoModerClient.config.myNick != null ? AutoModerClient.config.myNick : "");
        this.addRenderableWidget(this.nickRegBox);

        this.addRenderableWidget(Button.builder(Component.literal("§aПривязать ник"), btn -> {
            String nick = this.nickRegBox.getValue().trim();
            if (!nick.isEmpty()) {
                DatabaseManager.registerNickAsync(nick).thenRun(() ->
                        Minecraft.getInstance().execute(this::rebuildWidgets));
            }
        }).bounds(x + w - 104, y + 36, 104, 20).build());

        this.addRenderableWidget(Button.builder(Component.literal("§7Обновить статус"), btn ->
                DatabaseManager.verifySavedNickAsync()
        ).bounds(x, y + 66, 130, 20).build());
    }

    private void initModulesWidgets(int x, int y, int w) {
        int btnW = (w - 10) / 2;

        this.addRenderableWidget(Button.builder(
                Component.literal("Мод: " + (AutoModerClient.config.enabled ? "§aВКЛ" : "§cВЫКЛ")),
                btn -> {
                    AutoModerClient.config.enabled = !AutoModerClient.config.enabled;
                    AutoModerClient.saveConfig();
                    this.rebuildWidgets();
                }
        ).bounds(x, y, btnW, 22).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Авто-Дон: " + (AutoModerClient.config.autoPunishDonators ? "§aВКЛ" : "§cВЫКЛ")),
                btn -> {
                    AutoModerClient.config.autoPunishDonators = !AutoModerClient.config.autoPunishDonators;
                    AutoModerClient.saveConfig();
                    this.rebuildWidgets();
                }
        ).bounds(x + btnW + 10, y, btnW, 22).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Авто 5.3 (/24): " + (AutoModerClient.config.autoCheck53 ? "§aВКЛ" : "§cВЫКЛ")),
                btn -> {
                    AutoModerClient.config.autoCheck53 = !AutoModerClient.config.autoCheck53;
                    AutoModerClient.saveConfig();
                    this.rebuildWidgets();
                }
        ).bounds(x, y + 28, btnW, 22).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Чит-радар: " + (AutoModerClient.config.cheatRadarEnabled ? "§aВКЛ" : "§cВЫКЛ")),
                btn -> {
                    AutoModerClient.config.cheatRadarEnabled = !AutoModerClient.config.cheatRadarEnabled;
                    AutoModerClient.saveConfig();
                    this.rebuildWidgets();
                }
        ).bounds(x + btnW + 10, y + 28, btnW, 22).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("HUD модулей: " + (AutoModerClient.config.showModuleHud ? "§aВКЛ" : "§cВЫКЛ")),
                btn -> {
                    AutoModerClient.config.showModuleHud = !AutoModerClient.config.showModuleHud;
                    AutoModerClient.saveConfig();
                    this.rebuildWidgets();
                }
        ).bounds(x, y + 56, btnW, 22).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Ждать причину в чате: " + (AutoModerClient.config.waitForReason ? "§aВКЛ" : "§cВЫКЛ")),
                btn -> {
                    AutoModerClient.config.waitForReason = !AutoModerClient.config.waitForReason;
                    AutoModerClient.saveConfig();
                    this.rebuildWidgets();
                }
        ).bounds(x + btnW + 10, y + 56, btnW, 22).build());
    }

    private void initChecksWidgets(int x, int y, int w) {
        this.targetPlayerBox = new EditBox(this.font, x, y + 14, w - 180, 20, Component.literal("Ник игрока"));
        this.targetPlayerBox.setMaxLength(24);
        if (AutoModerClient.activeCheatCheck != null) {
            this.targetPlayerBox.setValue(AutoModerClient.activeCheatCheck.targetNick);
        }
        this.addRenderableWidget(this.targetPlayerBox);

        this.addRenderableWidget(Button.builder(Component.literal("§6Вызвать 5.1 (/ww)"), btn -> {
            String nick = this.targetPlayerBox.getValue().trim();
            if (!nick.isEmpty()) {
                AutoModerClient.startCheatCheck(nick);
                this.onClose();
            }
        }).bounds(x + w - 174, y + 14, 96, 20).build());

        this.addRenderableWidget(Button.builder(Component.literal("§b/ipcheck"), btn -> {
            String nick = this.targetPlayerBox.getValue().trim();
            if (!nick.isEmpty()) {
                AutoModerClient.startAccountIpCheck(nick);
                this.onClose();
            }
        }).bounds(x + w - 74, y + 14, 74, 20).build());

        // Кнопка остановки активного /ipcheck
        this.addRenderableWidget(Button.builder(Component.literal("§eОстановить /ipcheck"), btn -> {
            AutoModerClient.stopAccountIpCheck();
            this.rebuildWidgets();
        }).bounds(x, y + 40, 140, 20).build());

        // Управление активной проверкой 5.1
        if (AutoModerClient.activeCheatCheck != null) {
            this.banReason51Box = new EditBox(this.font, x, y + 92, w - 190, 20, Component.literal("Причина бана 5.1 (напр. отказ / читы)"));
            this.banReason51Box.setMaxLength(60);
            this.banReason51Box.setValue(AutoModerClient.activeCheatCheck.pendingBanReason);
            this.addRenderableWidget(this.banReason51Box);

            this.addRenderableWidget(Button.builder(Component.literal("§cЗабанить 5.1"), btn -> {
                String r = this.banReason51Box.getValue().trim();
                AutoModerClient.executeCheatCheckBan(AutoModerClient.activeCheatCheck.targetNick, r);
                this.rebuildWidgets();
            }).bounds(x + w - 184, y + 92, 92, 20).build());

            this.addRenderableWidget(Button.builder(Component.literal("§aОтпустить"), btn -> {
                AutoModerClient.releaseCheatCheck();
                this.rebuildWidgets();
            }).bounds(x + w - 88, y + 92, 88, 20).build());
        }
    }

    private void initNotesWidgets(int x, int y, int w) {
        this.noteNickBox = new EditBox(this.font, x, y + 12, 115, 20, Component.literal("Ник"));
        this.noteNickBox.setMaxLength(24);
        this.addRenderableWidget(this.noteNickBox);

        this.noteTextBox = new EditBox(this.font, x + 120, y + 12, w - 235, 20, Component.literal("Текст заметки"));
        this.noteTextBox.setMaxLength(120);
        this.addRenderableWidget(this.noteTextBox);

        this.addRenderableWidget(Button.builder(Component.literal("§aСохранить"), btn -> {
            String n = this.noteNickBox.getValue().trim();
            String t = this.noteTextBox.getValue().trim();
            if (!n.isEmpty() && !t.isEmpty()) {
                AutoModerClient.saveNoteFromCommand(n, t);
                this.noteNickBox.setValue("");
                this.noteTextBox.setValue("");
                this.rebuildWidgets();
            }
        }).bounds(x + w - 110, y + 12, 62, 20).build());

        this.addRenderableWidget(Button.builder(Component.literal("§cУдал."), btn -> {
            String n = this.noteNickBox.getValue().trim();
            if (!n.isEmpty()) {
                AutoModerClient.deleteNoteFromCommand(n);
                this.noteNickBox.setValue("");
                this.rebuildWidgets();
            }
        }).bounds(x + w - 44, y + 12, 44, 20).build());
    }

    private void initLogsWidgets(int x, int y, int w) {
        this.addRenderableWidget(Button.builder(Component.literal("§7Очистить логи действий"), btn -> {
            AutoModerClient.actionLogs.clear();
            this.rebuildWidgets();
        }).bounds(x, y, 160, 18).build());

        this.addRenderableWidget(Button.builder(Component.literal("§7Очистить лог чата"), btn -> {
            synchronized (AutoModerClient.chatViolationLogs) {
                AutoModerClient.chatViolationLogs.clear();
            }
            this.rebuildWidgets();
        }).bounds(x + 168, y, 140, 18).build());
    }

    private void initStatsWidgets(int x, int y, int w) {
        AutoModerClient.ensureStatsPeriodCurrent();
        this.addRenderableWidget(Button.builder(Component.literal("§eСбросить дневную статистику"), btn -> {
            AutoModerClient.config.dailyPlaytimeMs = 0L;
            AutoModerClient.config.dailyBans = 0;
            AutoModerClient.config.dailyMutes = 0;
            AutoModerClient.config.dailyChecks = 0;
            AutoModerClient.saveConfig();
            this.rebuildWidgets();
        }).bounds(x, y + 160, 185, 20).build());
    }

    private void initSettingsWidgets(int x, int y, int w) {
        this.discordNickBox = new EditBox(this.font, x + 135, y, w - 135, 20, Component.literal("Discord юз"));
        this.discordNickBox.setMaxLength(32);
        this.discordNickBox.setValue(AutoModerClient.getDiscordNick());
        this.addRenderableWidget(this.discordNickBox);

        this.twoIpTokenBox = new EditBox(this.font, x + 135, y + 28, w - 135, 20, Component.literal("2ip.io токен (опционально)"));
        this.twoIpTokenBox.setMaxLength(80);
        this.twoIpTokenBox.setValue(AutoModerClient.config.twoIpToken != null ? AutoModerClient.config.twoIpToken : "");
        this.addRenderableWidget(this.twoIpTokenBox);

        this.waitSecBox = new EditBox(this.font, x + 135, y + 56, 60, 20, Component.literal("Сек."));
        this.waitSecBox.setMaxLength(2);
        this.waitSecBox.setValue(String.valueOf(AutoModerClient.config.waitSeconds));
        this.addRenderableWidget(this.waitSecBox);

        this.addRenderableWidget(Button.builder(Component.literal("§aСохранить настройки"), btn -> {
            AutoModerClient.config.discordNick = this.discordNickBox.getValue().trim();
            AutoModerClient.config.twoIpToken = this.twoIpTokenBox.getValue().trim();
            try {
                int sec = Integer.parseInt(this.waitSecBox.getValue().trim());
                AutoModerClient.config.waitSeconds = Math.max(1, Math.min(10, sec));
            } catch (NumberFormatException ignored) {
            }
            AutoModerClient.saveConfig();
            AutoModerClient.info("§aНастройки сохранены.");
            this.rebuildWidgets();
        }).bounds(x, y + 90, 155, 22).build());

        this.addRenderableWidget(Button.builder(Component.literal("§bСинхронизировать Firebase"), btn ->
                DatabaseManager.syncAllAsync().thenRun(() ->
                        Minecraft.getInstance().execute(() ->
                                AutoModerClient.info("§aСинхронизация завершена!")))
        ).bounds(x + 163, y + 90, 175, 22).build());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor ctx, int mouseX, int mouseY, float partialTick) {
        // Фон панели
        ctx.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xE60B0F17);
        ctx.fill(panelX, panelY, panelX + panelW, panelY + 2, 0xFF38BDF8);
        ctx.fill(panelX, panelY + panelH - 1, panelX + panelW, panelY + panelH, 0xFF1E293B);
        ctx.fill(panelX, panelY, panelX + 1, panelY + panelH, 0xFF1E293B);
        ctx.fill(panelX + panelW - 1, panelY, panelX + panelW, panelY + panelH, 0xFF1E293B);

        String authBadge = DatabaseManager.isAuthorized()
                ? "§a[" + AutoModerClient.config.myNick + "]"
                : "§c[Не авторизован]";
        ctx.text(this.font, "§b§lAutoModer §7v1.0 " + authBadge, panelX + 12, panelY + 10, 0xFFFFFFFF, true);

        super.extractRenderState(ctx, mouseX, mouseY, partialTick);

        int x = panelX + 16;
        int y = panelY + 58;

        if (!DatabaseManager.isAuthorized()) {
            ctx.text(this.font, "§cДоступ ограничен. Привяжите ник из списка хелперов:", x, y + 4, 0xFFFFFFFF, true);
            ctx.text(this.font, "§7Статус: §e" + DatabaseManager.getDetailedStatus(), x, y + 18, 0xFFFFFFFF, true);
            return;
        }

        switch (currentTab) {
            case MODULES -> {
                ctx.text(this.font, "§7Горячие клавиши: Вкл/Выкл мод — §e" + AutoModerClient.getToggleKeyName()
                        + "§7, Меню — §e" + AutoModerClient.getMenuKeyName(), x, y + 94, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7Быстрые команды: §e/ww <ник>§7, §e/ipcheck <ник>§7, §e/ipcheck stop§7, §e/note§7, §e/qq", x, y + 110, 0xFFFFFFFF, true);
            }
            case CHECKS -> {
                ctx.text(this.font, "§7Ник игрока для проверки 5.1 или /ipcheck:", x, y + 2, 0xFFFFFFFF, true);
                if (AutoModerClient.activeCheatCheck != null) {
                    AutoModerClient.ActiveCheatCheck chk = AutoModerClient.activeCheatCheck;
                    long remSec = chk.getRemainingMs() / 1000L;
                    String timer = String.format("%02d:%02d", remSec / 60L, remSec % 60L);
                    ctx.text(this.font, "§6Активная проверка 5.1: §e" + chk.targetNick + " §7| Осталось: §e" + timer, x, y + 76, 0xFFFFFFFF, true);
                } else {
                    ctx.text(this.font, "§8Активных проверок 5.1 сейчас нет.", x, y + 76, 0xFFFFFFFF, true);
                }
            }
            case NOTES -> {
                ctx.text(this.font, "§7Добавить или обновить общую заметку на игрока:", x, y, 0xFFFFFFFF, true);
                Collection<DatabaseManager.PlayerNote> notes = DatabaseManager.getAllNotesSnapshot();
                int ny = y + 42;
                if (notes.isEmpty()) {
                    ctx.text(this.font, "§8Заметок пока нет.", x, ny, 0xFFFFFFFF, true);
                } else {
                    int shown = 0;
                    for (DatabaseManager.PlayerNote n : notes) {
                        if (shown++ >= 14) break;
                        ctx.text(this.font, "§8• §e" + n.nick() + "§7: §f" + n.text() + " §8(" + n.author() + ")", x, ny, 0xFFFFFFFF, true);
                        ny += 13;
                    }
                }
            }
            case LOGS -> {
                int ly = y + 26;
                ctx.text(this.font, "§6Последние действия мода:", x, ly, 0xFFFFFFFF, true);
                ly += 13;
                List<AutoModerClient.ActionLogEntry> logs = AutoModerClient.actionLogs;
                if (logs.isEmpty()) {
                    ctx.text(this.font, "§8Пока пусто.", x, ly, 0xFFFFFFFF, true);
                } else {
                    int count = Math.min(12, logs.size());
                    for (int i = 0; i < count; i++) {
                        AutoModerClient.ActionLogEntry e = logs.get(i);
                        ctx.text(this.font, "§8[" + e.time() + "] §e" + e.nick() + " §c[" + e.rule() + "] §7" + e.command(), x, ly, 0xFFFFFFFF, true);
                        ly += 12;
                    }
                }
            }
            case STATS -> {
                ctx.text(this.font, "§b§lСтатистика за сегодня (" + AutoModerClient.config.statsDayKey + "):", x, y + 4, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Онлайн на сервере: §f" + AutoModerClient.formatDurationRussian(AutoModerClient.config.dailyPlaytimeMs), x + 8, y + 20, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Выдано банов: §c" + AutoModerClient.config.dailyBans, x + 8, y + 34, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Выдано мутов: §e" + AutoModerClient.config.dailyMutes, x + 8, y + 48, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Проверок 5.1 (/ww): §a" + AutoModerClient.config.dailyChecks, x + 8, y + 62, 0xFFFFFFFF, true);

                ctx.text(this.font, "§d§lСтатистика за неделю (с " + AutoModerClient.config.statsWeekKey + "):", x, y + 86, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Онлайн за неделю: §f" + AutoModerClient.formatDurationRussian(AutoModerClient.config.weeklyPlaytimeMs), x + 8, y + 102, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Банов за неделю: §c" + AutoModerClient.config.weeklyBans, x + 8, y + 116, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Мутов за неделю: §e" + AutoModerClient.config.weeklyMutes, x + 8, y + 130, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7• Проверок за неделю: §a" + AutoModerClient.config.weeklyChecks, x + 8, y + 144, 0xFFFFFFFF, true);
            }
            case SETTINGS -> {
                ctx.text(this.font, "§7Discord для /ww:", x, y + 6, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7API токен 2ip.io:", x, y + 34, 0xFFFFFFFF, true);
                ctx.text(this.font, "§7Ожидание причины (сек):", x, y + 62, 0xFFFFFFFF, true);
            }
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
