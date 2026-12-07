package com.automoder;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.Collection;

public class AutoModerScreen extends Screen {

    private enum Tab {
        HOME("Главная"),
        CHECK_51("Проверка 5.1"),
        IP_CHECK("IP-Check"),
        STATS("Статистика"),
        NOTES("Заметки"),
        SETTINGS("Настройки"),
        LOGS("Логи"),
        RULES("Правила");

        final String title;

        Tab(String title) {
            this.title = title;
        }
    }

    private Tab currentTab = Tab.HOME;

    private EditBox checkNickField;
    private EditBox ipCheckNickField;
    private EditBox noteNickField;
    private EditBox noteTextField;
    private EditBox myNickField;
    private EditBox discordField;

    private int winX;
    private int winY;
    private int winW;
    private int winH;

    private final int sidebarW = 116;
    private final int headerH = 26;

    public AutoModerScreen() {
        super(Component.literal("AutoModer"));
    }

    private void calcWindowBounds() {
        this.winW = Math.min(540, Math.max(380, this.width - 70));
        this.winH = Math.min(315, Math.max(245, this.height - 56));
        this.winX = (this.width - this.winW) / 2;
        this.winY = (this.height - this.winH) / 2;
    }

    @Override
    protected void init() {
        this.clearWidgets();
        calcWindowBounds();

        this.addRenderableWidget(Button.builder(Component.literal("§c✕"), btn -> this.onClose())
                .bounds(winX + winW - 22, winY + 4, 18, 18)
                .build());

        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabs.length; i++) {
            final Tab tab = tabs[i];
            int ty = winY + headerH + 6 + i * 21;
            String prefix = (tab == currentTab) ? "§b▶ " : "§7  ";
            this.addRenderableWidget(Button.builder(Component.literal(prefix + tab.title), btn -> {
                currentTab = tab;
                this.init();
            }).bounds(winX + 6, ty, sidebarW - 12, 18).build());
        }

        int contentX = winX + sidebarW + 10;
        int contentY = winY + headerH + 8;
        int contentW = winW - sidebarW - 18;

        if (currentTab == Tab.HOME) {
            String toggleText = AutoModerClient.config.enabled ? "§a• ВКЛ" : "§c• ВЫКЛ";
            this.addRenderableWidget(Button.builder(Component.literal(toggleText), btn -> {
                if (!DatabaseManager.isAuthorized()) {
                    AutoModerClient.info("§cСначала привяжите ник во вкладке Настройки!");
                    return;
                }
                AutoModerClient.config.enabled = !AutoModerClient.config.enabled;
                AutoModerClient.saveConfig();
                this.init();
            }).bounds(winX + winW - 86, contentY + 8, 70, 20).build());

            int btnY = winY + winH - 28;
            int gap = 8;
            int btnW = (contentW - gap * 2) / 3;

            this.addRenderableWidget(Button.builder(Component.literal("§cПроверка 5.1"), btn -> {
                currentTab = Tab.CHECK_51;
                this.init();
            }).bounds(contentX, btnY, btnW, 20).build());

            this.addRenderableWidget(Button.builder(Component.literal("§bIP-Check"), btn -> {
                currentTab = Tab.IP_CHECK;
                this.init();
            }).bounds(contentX + btnW + gap, btnY, btnW, 20).build());

            this.addRenderableWidget(Button.builder(Component.literal("§eСтатистика"), btn -> {
                currentTab = Tab.STATS;
                this.init();
            }).bounds(contentX + (btnW + gap) * 2, btnY, btnW, 20).build());

        } else if (currentTab == Tab.CHECK_51) {
            checkNickField = new EditBox(this.font, contentX + 10, contentY + 26, 175, 19, Component.literal("Ник игрока"));
            checkNickField.setMaxLength(24);
            checkNickField.setHint(Component.literal("Ник игрока..."));
            this.addRenderableWidget(checkNickField);

            this.addRenderableWidget(Button.builder(Component.literal("§aВызвать (/ww)"), btn -> {
                String nick = checkNickField.getValue().trim();
                if (!nick.isEmpty()) {
                    AutoModerClient.startCheatCheck(nick);
                    this.init();
                }
            }).bounds(contentX + 192, contentY + 26, 105, 19).build());

            if (AutoModerClient.activeCheatCheck != null) {
                int actY = contentY + 86;
                this.addRenderableWidget(Button.builder(Component.literal("§e+1 мин"), btn -> {
                    if (AutoModerClient.activeCheatCheck != null) {
                        AutoModerClient.activeCheatCheck.endTimeMs += 60_000L;
                    }
                }).bounds(contentX + 10, actY, 64, 19).build());

                this.addRenderableWidget(Button.builder(Component.literal("§cБан 5.1 (14d)"), btn -> {
                    AutoModerClient.finishCheatCheckWithBan();
                    this.init();
                }).bounds(contentX + 80, actY, 96, 19).build());

                this.addRenderableWidget(Button.builder(Component.literal("§aОтпустить"), btn -> {
                    AutoModerClient.releaseCheatCheck();
                    this.init();
                }).bounds(contentX + 182, actY, 82, 19).build());
            }

        } else if (currentTab == Tab.IP_CHECK) {
            ipCheckNickField = new EditBox(this.font, contentX + 10, contentY + 26, 175, 19, Component.literal("Ник игрока"));
            ipCheckNickField.setMaxLength(24);
            ipCheckNickField.setHint(Component.literal("Ник для /ipcheck..."));
            this.addRenderableWidget(ipCheckNickField);

            this.addRenderableWidget(Button.builder(Component.literal("§bПроверить IP"), btn -> {
                String nick = ipCheckNickField.getValue().trim();
                if (!nick.isEmpty()) {
                    AutoModerClient.startAccountIpCheck(nick);
                    this.onClose();
                }
            }).bounds(contentX + 192, contentY + 26, 110, 19).build());

        } else if (currentTab == Tab.STATS) {
            int btnY = winY + winH - 28;
            this.addRenderableWidget(Button.builder(Component.literal("§cСбросить день"), btn -> {
                AutoModerClient.config.dailyPlaytimeMs = 0L;
                AutoModerClient.config.dailyBans = 0;
                AutoModerClient.config.dailyMutes = 0;
                AutoModerClient.config.dailyChecks = 0;
                AutoModerClient.saveConfig();
                this.init();
            }).bounds(contentX, btnY, 120, 19).build());

            this.addRenderableWidget(Button.builder(Component.literal("§cСбросить неделю"), btn -> {
                AutoModerClient.config.weeklyPlaytimeMs = 0L;
                AutoModerClient.config.weeklyBans = 0;
                AutoModerClient.config.weeklyMutes = 0;
                AutoModerClient.config.weeklyChecks = 0;
                AutoModerClient.saveConfig();
                this.init();
            }).bounds(contentX + 128, btnY, 130, 19).build());

        } else if (currentTab == Tab.NOTES) {
            noteNickField = new EditBox(this.font, contentX + 8, contentY + 22, 95, 19, Component.literal("Ник"));
            noteNickField.setMaxLength(24);
            noteNickField.setHint(Component.literal("Ник"));
            this.addRenderableWidget(noteNickField);

            int textW = Math.max(100, contentW - 195);
            noteTextField = new EditBox(this.font, contentX + 108, contentY + 22, textW, 19, Component.literal("Текст"));
            noteTextField.setMaxLength(140);
            noteTextField.setHint(Component.literal("Текст заметки..."));
            this.addRenderableWidget(noteTextField);

            this.addRenderableWidget(Button.builder(Component.literal("§a+"), btn -> {
                String n = noteNickField.getValue().trim();
                String t = noteTextField.getValue().trim();
                if (!n.isEmpty() && !t.isEmpty()) {
                    AutoModerClient.saveNoteFromCommand(n, t);
                    noteNickField.setValue("");
                    noteTextField.setValue("");
                }
            }).bounds(contentX + 112 + textW, contentY + 22, 28, 19).build());

            this.addRenderableWidget(Button.builder(Component.literal("§cDel"), btn -> {
                String n = noteNickField.getValue().trim();
                if (!n.isEmpty()) {
                    AutoModerClient.deleteNoteFromCommand(n);
                    noteNickField.setValue("");
                }
            }).bounds(contentX + 144 + textW, contentY + 22, 36, 19).build());

        } else if (currentTab == Tab.SETTINGS) {
            int y = contentY + 6;
            int btnW = Math.min(260, contentW - 16);

            this.addRenderableWidget(Button.builder(
                    Component.literal("Авто-Дон (/hist server:surv-X): " + (AutoModerClient.config.autoPunishDonators ? "§aВКЛ" : "§cВЫКЛ")),
                    btn -> {
                        AutoModerClient.config.autoPunishDonators = !AutoModerClient.config.autoPunishDonators;
                        AutoModerClient.saveConfig();
                        this.init();
                    }).bounds(contentX + 8, y, btnW, 19).build());

            y += 23;
            this.addRenderableWidget(Button.builder(
                    Component.literal("Авто 5.3 (подсеть /iphist): " + (AutoModerClient.config.autoCheck53 ? "§aВКЛ" : "§cВЫКЛ")),
                    btn -> {
                        AutoModerClient.config.autoCheck53 = !AutoModerClient.config.autoCheck53;
                        AutoModerClient.saveConfig();
                        this.init();
                    }).bounds(contentX + 8, y, btnW, 19).build());

            y += 23;
            this.addRenderableWidget(Button.builder(
                    Component.literal("Чит-радар: " + (AutoModerClient.config.cheatRadarEnabled ? "§aВКЛ" : "§cВЫКЛ")),
                    btn -> {
                        AutoModerClient.config.cheatRadarEnabled = !AutoModerClient.config.cheatRadarEnabled;
                        AutoModerClient.saveConfig();
                        this.init();
                    }).bounds(contentX + 8, y, btnW, 19).build());

            y += 23;
            this.addRenderableWidget(Button.builder(
                    Component.literal("Виджет модулей на экране: " + (AutoModerClient.config.showModuleHud ? "§aВКЛ" : "§cВЫКЛ")),
                    btn -> {
                        AutoModerClient.config.showModuleHud = !AutoModerClient.config.showModuleHud;
                        AutoModerClient.saveConfig();
                        this.init();
                    }).bounds(contentX + 8, y, btnW, 19).build());

            y += 27;
            myNickField = new EditBox(this.font, contentX + 8, y, 145, 19, Component.literal("Ваш ник"));
            myNickField.setMaxLength(24);
            myNickField.setValue(AutoModerClient.config.myNick != null ? AutoModerClient.config.myNick : "");
            myNickField.setHint(Component.literal("Ник в игре"));
            this.addRenderableWidget(myNickField);

            this.addRenderableWidget(Button.builder(Component.literal("§aПривязать"), btn -> {
                String nick = myNickField.getValue().trim();
                if (!nick.isEmpty()) {
                    AutoModerClient.config.myNick = nick;
                    AutoModerClient.saveConfig();
                    DatabaseManager.registerNickAsync(nick).thenRun(() -> {
                        if (this.minecraft != null) {
                            this.minecraft.execute(this::init);
                        }
                    });
                }
            }).bounds(contentX + 158, y, 95, 19).build());

            y += 24;
            discordField = new EditBox(this.font, contentX + 8, y, 145, 19, Component.literal("Discord"));
            discordField.setMaxLength(40);
            discordField.setValue(AutoModerClient.config.discordNick != null ? AutoModerClient.config.discordNick : "yostaaa");
            discordField.setHint(Component.literal("Discord юз"));
            this.addRenderableWidget(discordField);

            this.addRenderableWidget(Button.builder(Component.literal("§bСохранить ДС"), btn -> {
                AutoModerClient.config.discordNick = discordField.getValue().trim();
                AutoModerClient.saveConfig();
                AutoModerClient.info("§aDiscord сохранён: §b" + AutoModerClient.getDiscordNick());
                this.init();
            }).bounds(contentX + 158, y, 95, 19).build());
        }
    }

    @Override
    public void renderBackground(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        ctx.fill(0, 0, this.width, this.height, 0x44000000);
    }

    @Override
    public void render(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        this.renderBackground(ctx, mouseX, mouseY, delta);
        AutoModerClient.ensureStatsPeriodCurrent();

        ctx.fill(winX, winY, winX + winW, winY + winH, 0xB80B0F17);
        ctx.fill(winX, winY, winX + winW, winY + 1, 0xAA38BDF8);
        ctx.fill(winX, winY + winH - 1, winX + winW, winY + winH, 0xAA1E293B);
        ctx.fill(winX, winY, winX + 1, winY + winH, 0xAA1E293B);
        ctx.fill(winX + winW - 1, winY, winX + winW, winY + winH, 0xAA1E293B);

        ctx.fill(winX + 1, winY + 1, winX + sidebarW, winY + winH - 1, 0xC8111622);
        ctx.fill(winX + sidebarW, winY + 1, winX + sidebarW + 1, winY + winH - 1, 0x991E293B);

        ctx.drawString(this.font, "§b■ §fAutoModer", winX + 10, winY + 8, 0xFFFFFFFF, true);

        String nick = (AutoModerClient.config.myNick != null && !AutoModerClient.config.myNick.isBlank())
                ? AutoModerClient.config.myNick : "Не привязан";
        String accessStr = DatabaseManager.isAuthorized() ? "§aДоступ: ОК" : "§cДоступ: НЕТ";
        ctx.drawString(this.font, "§a● §f" + nick, winX + 8, winY + winH - 22, 0xFFFFFFFF, true);
        ctx.drawString(this.font, accessStr, winX + 16, winY + winH - 12, 0xFF94A3B8, false);

        int contentX = winX + sidebarW + 10;
        int contentY = winY + headerH + 8;
        int contentW = winW - sidebarW - 18;
        ctx.drawString(this.font, "§f" + currentTab.title, contentX, winY + 9, 0xFFFFFFFF, true);
        ctx.fill(contentX, winY + headerH, winX + winW - 8, winY + headerH + 1, 0x991E293B);

        if (currentTab == Tab.HOME) {
            renderHomeTab(ctx, contentX, contentY, contentW);
        } else if (currentTab == Tab.CHECK_51) {
            renderCheck51Tab(ctx, contentX, contentY, contentW);
        } else if (currentTab == Tab.IP_CHECK) {
            renderIpCheckTab(ctx, contentX, contentY, contentW);
        } else if (currentTab == Tab.STATS) {
            renderStatsTab(ctx, contentX, contentY, contentW);
        } else if (currentTab == Tab.NOTES) {
            renderNotesTab(ctx, contentX, contentY, contentW);
        } else if (currentTab == Tab.SETTINGS) {
            renderSettingsTab(ctx, contentX, contentY, contentW);
        } else if (currentTab == Tab.LOGS) {
            renderLogsTab(ctx, contentX, contentY, contentW);
        } else if (currentTab == Tab.RULES) {
            renderRulesTab(ctx, contentX, contentY, contentW);
        }

        super.render(ctx, mouseX, mouseY, delta);
    }

    private void renderHomeTab(GuiGraphics ctx, int x, int y, int w) {
        drawCard(ctx, x, y, w, 38);
        ctx.drawString(this.font, "§fСтатус базы данных", x + 8, y + 6, 0xFFFFFFFF, true);
        String dbStatus = DatabaseManager.isAuthorized()
                ? "§aАвторизован (" + AutoModerClient.config.myNick + ")"
                : "§cНе авторизован (" + DatabaseManager.getDetailedStatus() + ")";
        ctx.drawString(this.font, dbStatus, x + 8, y + 20, 0xFFFFFFFF, false);

        int cardY = y + 44;
        int gap = 6;
        int cardW = (w - gap * 2) / 3;

        drawCard(ctx, x, cardY, cardW, 36);
        ctx.drawString(this.font, "§bСегодня", x + 8, cardY + 6, 0xFFFFFFFF, true);
        ctx.drawString(this.font, "§7Б:§c" + AutoModerClient.config.dailyBans + " §7М:§e" + AutoModerClient.config.dailyMutes + " §7П:§b" + AutoModerClient.config.dailyChecks, x + 8, cardY + 20, 0xFF94A3B8, false);

        drawCard(ctx, x + cardW + gap, cardY, cardW, 36);
        ctx.drawString(this.font, "§eНеделя", x + cardW + gap + 8, cardY + 6, 0xFFFFFFFF, true);
        ctx.drawString(this.font, "§7Б:§c" + AutoModerClient.config.weeklyBans + " §7М:§e" + AutoModerClient.config.weeklyMutes + " §7П:§b" + AutoModerClient.config.weeklyChecks, x + cardW + gap + 8, cardY + 20, 0xFF94A3B8, false);

        drawCard(ctx, x + (cardW + gap) * 2, cardY, cardW, 36);
        ctx.drawString(this.font, "§6Клавиши", x + (cardW + gap) * 2 + 8, cardY + 6, 0xFFFFFFFF, true);
        ctx.drawString(this.font, "§7" + AutoModerClient.getMenuKeyName() + " / " + AutoModerClient.getToggleKeyName(), x + (cardW + gap) * 2 + 8, cardY + 20, 0xFF94A3B8, false);

        int modY = cardY + 42;
        int modH = (winY + winH - 34) - modY;
        drawCard(ctx, x, modY, w, modH);
        ctx.drawString(this.font, "§fАктивные модули", x + 8, modY + 7, 0xFFFFFFFF, true);

        int ly = modY + 21;
        ctx.drawString(this.font, "§a✔ §fАвто-Дон (" + (AutoModerClient.config.autoPunishDonators ? "§aВКЛ" : "§cВЫКЛ") + "§f) + мгновенный бан при копировании из чата", x + 8, ly, 0xFFE2E8F0, false);
        ly += 13;
        ctx.drawString(this.font, "§a✔ §f5.3 Авто + Буфер + /ipcheck <ник> (передача ≥ 400 км)", x + 8, ly, 0xFFE2E8F0, false);
        ly += 13;
        ctx.drawString(this.font, "§a✔ §fПроверка /ww + Чит-радар (" + (AutoModerClient.config.cheatRadarEnabled ? "§aВКЛ" : "§cВЫКЛ") + "§f)", x + 8, ly, 0xFFE2E8F0, false);
        ly += 13;
        int notesCount = DatabaseManager.getAllNotesSnapshot().size();
        ctx.drawString(this.font, "§a✔ §fЗаметок: " + notesCount + " • /note, /delnote, /notes, /qq", x + 8, ly, 0xFFE2E8F0, false);
    }

    private void renderCheck51Tab(GuiGraphics ctx, int x, int y, int w) {
        drawCard(ctx, x, y, w, 54);
        ctx.drawString(this.font, "§fВызов игрока на проверку читов (/ww <ник>)", x + 8, y + 7, 0xFFFFFFFF, true);

        if (AutoModerClient.activeCheatCheck != null) {
            AutoModerClient.ActiveCheatCheck chk = AutoModerClient.activeCheatCheck;
            long remSec = chk.getRemainingMs() / 1000L;
            String timer = String.format("%02d:%02d", remSec / 60L, remSec % 60L);

            drawCard(ctx, x, y + 60, w, 54);
            ctx.drawString(this.font, "§6Активная проверка: §e" + chk.targetNick + "  §7|  Таймер: §c" + timer, x + 8, y + 68, 0xFFFFFFFF, true);
        } else {
            drawCard(ctx, x, y + 60, w, 36);
            ctx.drawString(this.font, "§7Активных проверок нет. Введите ник выше или /ww <ник>.", x + 8, y + 72, 0xFF94A3B8, false);
        }
    }

    private void renderIpCheckTab(GuiGraphics ctx, int x, int y, int w) {
        drawCard(ctx, x, y, w, (winY + winH - 12) - y);
        ctx.drawString(this.font, "§fПроверка аккаунта на передачу (/ipcheck <ник>)", x + 8, y + 7, 0xFFFFFFFF, true);

        int ty = y + 54;
        ctx.drawString(this.font, "§7Алгоритм работы:", x + 8, ty, 0xFFE2E8F0, true);
        ty += 14;
        ctx.drawString(this.font, "§b1. §7Выполняет §f/alts <ник> §7и листает страницы §f/iphist <ник>§7.", x + 8, ty, 0xFF94A3B8, false);
        ty += 13;
        ctx.drawString(this.font, "§b2. §7Выбирает основной не-VPN IP (где счётчик §fxN > 1§7).", x + 8, ty, 0xFF94A3B8, false);
        ty += 13;
        ctx.drawString(this.font, "§b3. §7Пробивает города через 2IP / GeoIP после каждой страницы.", x + 8, ty, 0xFF94A3B8, false);
        ty += 13;
        ctx.drawString(this.font, "§b4. §7Как только найден вход §c≥ 400 км §7— сразу останавливается.", x + 8, ty, 0xFF94A3B8, false);
    }

    private void renderStatsTab(GuiGraphics ctx, int x, int y, int w) {
        int colGap = 8;
        int colW = (w - colGap) / 2;
        int cardH = (winY + winH - 36) - y;

        drawCard(ctx, x, y, colW, cardH);
        ctx.drawString(this.font, "§b§lЗа день", x + 8, y + 7, 0xFFFFFFFF, true);
        ctx.drawString(this.font, "§7Дата: §f" + AutoModerClient.config.statsDayKey, x + 8, y + 20, 0xFF94A3B8, false);
        ctx.fill(x + 8, y + 31, x + colW - 8, y + 32, 0x881E293B);

        int dy = y + 38;
        ctx.drawString(this.font, "§7Онлайн: §a" + AutoModerClient.formatDurationRussian(AutoModerClient.config.dailyPlaytimeMs), x + 8, dy, 0xFFE2E8F0, false);
        dy += 15;
        ctx.drawString(this.font, "§7Банов: §c" + AutoModerClient.config.dailyBans, x + 8, dy, 0xFFE2E8F0, false);
        dy += 15;
        ctx.drawString(this.font, "§7Мутов: §e" + AutoModerClient.config.dailyMutes, x + 8, dy, 0xFFE2E8F0, false);
        dy += 15;
        ctx.drawString(this.font, "§7Проверок 5.1: §b" + AutoModerClient.config.dailyChecks, x + 8, dy, 0xFFE2E8F0, false);

        int rx = x + colW + colGap;
        drawCard(ctx, rx, y, colW, cardH);
        ctx.drawString(this.font, "§e§lЗа неделю", rx + 8, y + 7, 0xFFFFFFFF, true);
        ctx.drawString(this.font, "§7С пн: §f" + AutoModerClient.config.statsWeekKey, rx + 8, y + 20, 0xFF94A3B8, false);
        ctx.fill(rx + 8, y + 31, rx + colW - 8, y + 32, 0x881E293B);

        int wy = y + 38;
        ctx.drawString(this.font, "§7Онлайн: §a" + AutoModerClient.formatDurationRussian(AutoModerClient.config.weeklyPlaytimeMs), rx + 8, wy, 0xFFE2E8F0, false);
        wy += 15;
        ctx.drawString(this.font, "§7Банов: §c" + AutoModerClient.config.weeklyBans, rx + 8, wy, 0xFFE2E8F0, false);
        wy += 15;
        ctx.drawString(this.font, "§7Мутов: §e" + AutoModerClient.config.weeklyMutes, rx + 8, wy, 0xFFE2E8F0, false);
        wy += 15;
        ctx.drawString(this.font, "§7Проверок 5.1: §b" + AutoModerClient.config.weeklyChecks, rx + 8, wy, 0xFFE2E8F0, false);
    }

    private void renderNotesTab(GuiGraphics ctx, int x, int y, int w) {
        drawCard(ctx, x, y, w, (winY + winH - 12) - y);
        ctx.drawString(this.font, "§fОбщие заметки (/note <ник> <текст>, /delnote, /notes):", x + 8, y + 7, 0xFFFFFFFF, true);

        Collection<DatabaseManager.PlayerNote> notes = DatabaseManager.getAllNotesSnapshot();
        int ny = y + 48;
        if (notes.isEmpty()) {
            ctx.drawString(this.font, "§7Список заметок пока пуст.", x + 8, ny, 0xFF94A3B8, false);
        } else {
            int shown = 0;
            for (DatabaseManager.PlayerNote n : notes) {
                if (shown >= 8) break;
                ctx.drawString(this.font, "§d• §e" + n.nick() + "§7: §f" + n.text() + " §8(" + n.author() + ")", x + 8, ny, 0xFFE2E8F0, false);
                ny += 13;
                shown++;
            }
        }
    }

    private void renderSettingsTab(GuiGraphics ctx, int x, int y, int w) {
        drawCard(ctx, x, y, w, (winY + winH - 12) - y);
    }

    private void renderLogsTab(GuiGraphics ctx, int x, int y, int w) {
        drawCard(ctx, x, y, w, (winY + winH - 12) - y);
        ctx.drawString(this.font, "§fПоследние действия мода:", x + 8, y + 7, 0xFFFFFFFF, true);

        int ly = y + 22;
        synchronized (AutoModerClient.actionLogs) {
            if (AutoModerClient.actionLogs.isEmpty()) {
                ctx.drawString(this.font, "§7Лог действий пока пуст.", x + 8, ly, 0xFF94A3B8, false);
            } else {
                int max = Math.min(10, AutoModerClient.actionLogs.size());
                for (int i = 0; i < max; i++) {
                    AutoModerClient.ActionLogEntry e = AutoModerClient.actionLogs.get(i);
                    ctx.drawString(this.font, "§8[" + e.time() + "] §e" + e.nick() + " §c[" + e.rule() + "] §7→ §f" + e.command(), x + 8, ly, 0xFFE2E8F0, false);
                    ly += 13;
                }
            }
        }
    }

    private void renderRulesTab(GuiGraphics ctx, int x, int y, int w) {
        drawCard(ctx, x, y, w, (winY + winH - 12) - y);
        int ry = y + 7;
        ctx.drawText(this.font, "§fЗапрещённые пункты для донатеров (Авто-Дон):", x + 8, ry, 0xFFFFFFFF, true);
        ry += 15;
        ctx.drawString(this.font, "§eВсе: §f1.0 – 5.0 (запрещены полностью)", x + 8, ry, 0xFFE2E8F0, false);
        ry += 14;
        ctx.drawString(this.font, "§cБан (5.12, 4h): §f5.2–5.4, 5.17, 5.19, 6.1, 6.4, 7.1–7.3, 8.2", x + 8, ry, 0xFFE2E8F0, false);
        ry += 14;
        ctx.drawString(this.font, "§6Мут (5.13, 2h): §f5.1–5.10, 5.12–5.16, 5.18–5.19, 6.2–6.4, 7.4–10.0", x + 8, ry, 0xFFE2E8F0, false);
        ry += 14;
        ctx.drawString(this.font, "§bКик (5.14, 1h) / Варн (5.15, 30m): §f5.1–5.7, 5.9–5.10, 5.12–5.19, 6.1–10.0", x + 8, ry, 0xFFE2E8F0, false);
        ry += 18;
        ctx.drawString(this.font, "§aКоманды: §f/ipcheck, /note, /delnote, /notes, /qq, /ww, /wwban", x + 8, ry, 0xFF94A3B8, false);
    }

    private void drawCard(GuiGraphics ctx, int x, int y, int w, int h) {
        ctx.fill(x, y, x + w, y + h, 0x77131926);
        ctx.fill(x, y, x + w, y + 1, 0x881E293B);
        ctx.fill(x, y + h - 1, x + w, y + h, 0x881E293B);
        ctx.fill(x, y, x + 1, y + h, 0x881E293B);
        ctx.fill(x + w - 1, y, x + w, y + h, 0x881E293B);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
