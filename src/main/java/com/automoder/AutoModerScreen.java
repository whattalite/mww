package com.automoder;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

public class AutoModerScreen extends Screen {

    private static final int COL_BACKDROP     = 0x8006070A;
    private static final int COL_WINDOW_BG    = 0xF5111318;
    private static final int COL_SIDEBAR_BG   = 0xFA0C0E13;
    private static final int COL_CARD_BG      = 0xFF171A22;
    private static final int COL_CARD_HOVER   = 0xFF1F232E;
    private static final int COL_BORDER       = 0xFF252A36;
    private static final int COL_ACCENT       = 0xFF5B8DEF;
    private static final int COL_ACCENT_SOFT  = 0x265B8DEF;
    private static final int COL_TEXT_PRIMARY = 0xFFF3F4F6;
    private static final int COL_TEXT_MUTED   = 0xFF8A91A4;
    private static final int COL_SUCCESS      = 0xFF22C55E;
    private static final int COL_SUCCESS_SOFT = 0x2422C55E;
    private static final int COL_DANGER       = 0xFFEF4444;
    private static final int COL_DANGER_SOFT  = 0x24EF4444;
    private static final int COL_WARNING      = 0xFFF59E0B;

    private enum Tab {
        OVERVIEW("Главная"),
        SETTINGS("Настройки"),
        RULES("Правила");

        final String title;
        Tab(String title) { this.title = title; }
    }

    private enum BindingTarget {
        NONE, MENU, TOGGLE
    }

    private record RuleEntry(String code, String title, String action) {}

    private record VisualButton(
            int x, int y, int w, int h,
            String label,
            int bg, int hoverBg,
            int border, int hoverBorder,
            int textColor,
            Tab tabIcon,
            boolean activeTab
    ) {}

    private static final List<RuleEntry> AUTO_RULES = List.of(
            new RuleEntry("5.1", "Признание в читах в чате", "Бан 30д"),
            new RuleEntry("5.3", "Сканирование /alts (из буфера)", "Бан навсегда"),
            new RuleEntry("5.9", "Некорректный бан по 5.9 (сервер)", "Разбан + Бан 4ч"),
            new RuleEntry("5.10", "Бан по 5.10 (проверка /doninfo)", "Разбан + Бан 4ч"),
            new RuleEntry("5.12–5.15", "Некорректные наказания / листы", "Бан 30м–4ч + снятие"),
            new RuleEntry("6.1", "Оскорбления / унижения / угрозы", "Мут 2ч"),
            new RuleEntry("6.2", "Оскорбление администрации / хелперов", "Бан 5ч"),
            new RuleEntry("6.3", "Оскорбление родных (чат / причины)", "Бан 2д"),
            new RuleEntry("7.3", "Попрошайничество в чате", "Мут 30м"),
            new RuleEntry("7.4", "Пиар ТГК / Дискорда", "Бан 7д"),
            new RuleEntry("7.5", "Пиар сторонних MC-серверов", "Бан навсегда"),
            new RuleEntry("7.7", "Оскорбление проекта / сервера", "Бан 7д"),
            new RuleEntry("9.8", "Реклама /warp или /c join (/hist)", "Мут 30м → Бан 1ч"),
            new RuleEntry("/ww", "Вызов на проверку из буфера", "/tpohere + чат")
    );

    private final List<VisualButton> visualButtons = new ArrayList<>();
    private Tab currentTab = Tab.OVERVIEW;
    private BindingTarget bindingTarget = BindingTarget.NONE;
    private int rulesOffset = 0;
    private String nickDraft = AutoModerClient.config.myNick != null ? AutoModerClient.config.myNick : "";
    private String discordDraft = AutoModerClient.getDiscordNick();
    private EditBox nickField;
    private EditBox discordField;

    private int winX, winY, winW, winH;
    private final int sidebarW = 132;

    public AutoModerScreen() {
        super(Component.literal("AutoModer"));
    }

    @Override
    protected void init() {
        winW = Math.min(520, this.width - 32);
        winH = Math.min(336, this.height - 20);
        winX = (this.width - winW) / 2;
        winY = (this.height - winH) / 2;

        refreshWidgets();
    }

    private void addFlatButton(int x, int y, int w, int h, String label, boolean isClose, Button.OnPress onPress) {
        addFlatButton(
                x, y, w, h, label,
                isClose ? COL_DANGER_SOFT : COL_CARD_BG,
                isClose ? 0x44EF4444 : COL_CARD_HOVER,
                COL_BORDER,
                isClose ? COL_DANGER : COL_ACCENT,
                isClose ? COL_DANGER : COL_TEXT_PRIMARY,
                onPress
        );
    }

    private void addFlatButton(int x, int y, int w, int h, String label, int bg, int textColor, Button.OnPress onPress) {
        addFlatButton(x, y, w, h, label, bg, COL_CARD_HOVER, COL_BORDER, COL_ACCENT, textColor, onPress);
    }

    private void addFlatButton(int x, int y, int w, int h, String label, int bg, int hoverBg, int border, int hoverBorder, int textColor, Button.OnPress onPress) {
        Button widget = Button.builder(Component.literal(label), onPress)
                .bounds(x, y, w, h)
                .build();
        this.addWidget(widget);
        visualButtons.add(new VisualButton(x, y, w, h, label, bg, hoverBg, border, hoverBorder, textColor, null, false));
    }

    private void addTabButton(int x, int y, int w, int h, Tab tab, boolean active, Button.OnPress onPress) {
        Button widget = Button.builder(Component.literal(tab.title), onPress)
                .bounds(x, y, w, h)
                .build();
        this.addWidget(widget);
        visualButtons.add(new VisualButton(
                x, y, w, h, tab.title,
                active ? COL_CARD_HOVER : 0x00000000,
                active ? COL_CARD_HOVER : 0x18FFFFFF,
                0x00000000, 0x00000000,
                active ? COL_TEXT_PRIMARY : COL_TEXT_MUTED,
                tab, active
        ));
    }

    private void refreshWidgets() {
        this.clearWidgets();
        visualButtons.clear();

        int cx = winX + sidebarW + 16;
        int cw = winW - sidebarW - 32;

        addFlatButton(winX + winW - 28, winY + 10, 18, 18, "✕", true, btn -> this.onClose());

        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabs.length; i++) {
            Tab tab = tabs[i];
            int by = winY + 52 + i * 28;
            addTabButton(winX + 8, by, sidebarW - 16, 24, tab, currentTab == tab, btn -> {
                currentTab = tab;
                bindingTarget = BindingTarget.NONE;
                rulesOffset = 0;
                refreshWidgets();
            });
        }

        switch (currentTab) {
            case OVERVIEW -> initOverview(cx, cw);
            case SETTINGS -> initSettings(cx, cw);
            case RULES -> initRules(cx, cw);
        }
    }

    private void initOverview(int cx, int cw) {
        boolean auth = DatabaseManager.isAuthorized();
        boolean on = auth && AutoModerClient.config.enabled;

        String statusLabel = !auth ? "ЗАБЛОКИРОВАН" : (on ? "● ВКЛЮЧЕН" : "○ НА ПАУЗЕ");
        int statusBg = on ? COL_SUCCESS_SOFT : COL_DANGER_SOFT;
        int statusCol = on ? COL_SUCCESS : COL_DANGER;

        addFlatButton(
                cx + cw - 102, winY + 54, 92, 22,
                statusLabel, statusBg, statusCol,
                btn -> {
                    if (!DatabaseManager.isAuthorized()) {
                        currentTab = Tab.SETTINGS;
                        refreshWidgets();
                        return;
                    }
                    AutoModerClient.config.enabled = !AutoModerClient.config.enabled;
                    AutoModerClient.saveConfig();
                    refreshWidgets();
                }
        );

        int halfW = (cw - 10) / 2;
        int bottomY = winY + winH - 36;
        addFlatButton(cx, bottomY, halfW, 24, "Авто-правила", false, btn -> {
            currentTab = Tab.RULES;
            refreshWidgets();
        });
        addFlatButton(cx + halfW + 10, bottomY, halfW, 24, "Регистрация / Настройки", false, btn -> {
            currentTab = Tab.SETTINGS;
            refreshWidgets();
        });
    }

    private void initSettings(int cx, int cw) {
        nickField = new EditBox(this.font, cx + 10, winY + 60, cw - 118, 18, Component.literal("Ник"));
        nickField.setHint(Component.literal("Введите ник хелпера..."));
        nickField.setValue(nickDraft);
        nickField.setResponder(s -> nickDraft = s);
        this.addRenderableWidget(nickField);

        addFlatButton(
                cx + cw - 102, winY + 60, 92, 18,
                "Привязать к ПК",
                COL_ACCENT_SOFT, COL_ACCENT,
                btn -> {
                    if (nickDraft.isBlank()) return;
                    DatabaseManager.registerNickAsync(nickDraft).thenAccept(st -> {
                        Minecraft.getInstance().execute(this::refreshWidgets);
                    });
                    refreshWidgets();
                }
        );

        discordField = new EditBox(this.font, cx + 10, winY + 110, cw - 118, 18, Component.literal("Discord"));
        discordField.setHint(Component.literal("Ваш юз в Discord..."));
        discordField.setValue(discordDraft);
        discordField.setResponder(s -> discordDraft = s);
        this.addRenderableWidget(discordField);

        addFlatButton(
                cx + cw - 102, winY + 110, 92, 18,
                "Сохранить ДС",
                COL_ACCENT_SOFT, COL_ACCENT,
                btn -> {
                    String val = discordDraft.trim();
                    AutoModerClient.config.discordNick = val.isEmpty() ? "yostaaa" : val;
                    discordDraft = AutoModerClient.config.discordNick;
                    AutoModerClient.saveConfig();
                    AutoModerClient.info("§aДискорд для /ww сохранён: §b" + discordDraft);
                    refreshWidgets();
                }
        );

        boolean enabled = AutoModerClient.config.enabled;
        addFlatButton(
                cx + cw - 92, winY + 144, 82, 20,
                enabled ? "ВКЛЮЧЕН" : "ВЫКЛЮЧЕН",
                enabled ? COL_SUCCESS_SOFT : COL_DANGER_SOFT,
                enabled ? COL_SUCCESS : COL_DANGER,
                btn -> {
                    AutoModerClient.config.enabled = !AutoModerClient.config.enabled;
                    AutoModerClient.saveConfig();
                    refreshWidgets();
                }
        );

        boolean wait = AutoModerClient.config.waitForReason;
        addFlatButton(
                cx + cw - 92, winY + 176, 82, 20,
                wait ? "ВКЛ" : "ВЫКЛ",
                wait ? COL_SUCCESS_SOFT : COL_CARD_BG,
                wait ? COL_SUCCESS : COL_TEXT_MUTED,
                btn -> {
                    AutoModerClient.config.waitForReason = !AutoModerClient.config.waitForReason;
                    AutoModerClient.saveConfig();
                    refreshWidgets();
                }
        );

        addFlatButton(cx + cw - 92, winY + 208, 22, 20, "-", false, btn -> {
            if (AutoModerClient.config.waitSeconds > 1) {
                AutoModerClient.config.waitSeconds--;
                AutoModerClient.saveConfig();
                refreshWidgets();
            }
        });
        addFlatButton(cx + cw - 32, winY + 208, 22, 20, "+", false, btn -> {
            if (AutoModerClient.config.waitSeconds < 10) {
                AutoModerClient.config.waitSeconds++;
                AutoModerClient.saveConfig();
                refreshWidgets();
            }
        });

        String menuBindLabel = bindingTarget == BindingTarget.MENU ? "[Нажмите...]" : "Меню: " + AutoModerClient.getMenuKeyName();
        addFlatButton(
                cx + cw - 196, winY + 250, 90, 22,
                menuBindLabel,
                bindingTarget == BindingTarget.MENU ? COL_SUCCESS_SOFT : COL_ACCENT_SOFT,
                bindingTarget == BindingTarget.MENU ? COL_SUCCESS : COL_ACCENT,
                btn -> {
                    bindingTarget = BindingTarget.MENU;
                    refreshWidgets();
                }
        );

        String toggleBindLabel = bindingTarget == BindingTarget.TOGGLE ? "[Нажмите...]" : "Пауза: " + AutoModerClient.getToggleKeyName();
        addFlatButton(
                cx + cw - 100, winY + 250, 90, 22,
                toggleBindLabel,
                bindingTarget == BindingTarget.TOGGLE ? COL_SUCCESS_SOFT : COL_ACCENT_SOFT,
                bindingTarget == BindingTarget.TOGGLE ? COL_SUCCESS : COL_ACCENT,
                btn -> {
                    bindingTarget = BindingTarget.TOGGLE;
                    refreshWidgets();
                }
        );
    }

    private void initRules(int cx, int cw) {
        int bottomY = winY + winH - 34;
        addFlatButton(cx, bottomY, 80, 22, "▲ Вверх", false, btn -> {
            if (rulesOffset > 0) {
                rulesOffset--;
                refreshWidgets();
            }
        });
        addFlatButton(cx + 88, bottomY, 80, 22, "▼ Вниз", false, btn -> {
            int maxOffset = Math.max(0, AUTO_RULES.size() - 8);
            if (rulesOffset < maxOffset) {
                rulesOffset++;
                refreshWidgets();
            }
        });
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (bindingTarget != BindingTarget.NONE) {
            InputConstants.Key key = InputConstants.getKey(event);
            if (bindingTarget == BindingTarget.MENU && AutoModerClient.menuKey != null) {
                AutoModerClient.menuKey.setKey(key);
            } else if (bindingTarget == BindingTarget.TOGGLE && AutoModerClient.toggleKey != null) {
                AutoModerClient.toggleKey.setKey(key);
            }
            if (this.minecraft != null) {
                this.minecraft.options.save();
            }
            bindingTarget = BindingTarget.NONE;
            refreshWidgets();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        graphics.fill(0, 0, this.width, this.height, COL_BACKDROP);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        this.extractBackground(graphics, mouseX, mouseY, a);

        graphics.fill(winX, winY, winX + winW, winY + winH, COL_WINDOW_BG);
        drawBorder(graphics, winX, winY, winW, winH, COL_BORDER);

        graphics.fill(winX + 1, winY + 1, winX + sidebarW, winY + winH - 1, COL_SIDEBAR_BG);
        graphics.fill(winX + sidebarW, winY + 1, winX + sidebarW + 1, winY + winH - 1, COL_BORDER);

        drawShieldIcon(graphics, winX + 14, winY + 15, COL_ACCENT);
        graphics.text(this.font, "AutoModer", winX + 32, winY + 14, COL_TEXT_PRIMARY, false);
        graphics.text(this.font, "survival 26.3", winX + 32, winY + 25, COL_TEXT_MUTED, false);
        graphics.fill(winX + 10, winY + 42, winX + sidebarW - 10, winY + 43, COL_BORDER);

        graphics.fill(winX + 10, winY + winH - 38, winX + sidebarW - 10, winY + winH - 37, COL_BORDER);
        drawUserIcon(graphics, winX + 14, winY + winH - 27, DatabaseManager.isAuthorized() ? COL_SUCCESS : COL_DANGER);
        String savedNick = AutoModerClient.config.myNick;
        String nickText = (savedNick == null || savedNick.isEmpty()) ? "Не привязан" : savedNick;
        int nickCol = DatabaseManager.isAuthorized() ? COL_TEXT_PRIMARY : COL_DANGER;
        graphics.text(this.font, trimText(nickText, 14), winX + 30, winY + winH - 29, nickCol, false);
        graphics.text(this.font, DatabaseManager.isAuthorized() ? "Доступ: ОК" : "Заблокирован", winX + 30, winY + winH - 18, COL_TEXT_MUTED, false);

        int cx = winX + sidebarW + 16;
        int cw = winW - sidebarW - 32;
        graphics.text(this.font, currentTab.title, cx, winY + 15, COL_TEXT_PRIMARY, false);
        graphics.fill(cx, winY + 33, cx + cw, winY + 34, COL_BORDER);

        switch (currentTab) {
            case OVERVIEW -> renderOverview(graphics, cx, cw);
            case SETTINGS -> renderSettings(graphics, cx, cw);
            case RULES -> renderRules(graphics, cx, cw);
        }

        renderCustomButtons(graphics, mouseX, mouseY);
        super.extractRenderState(graphics, mouseX, mouseY, a);
    }

    private void renderCustomButtons(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        for (VisualButton b : visualButtons) {
            boolean hovered = mouseX >= b.x() && mouseX < b.x() + b.w() && mouseY >= b.y() && mouseY < b.y() + b.h();
            int bg = hovered ? b.hoverBg() : b.bg();
            if ((bg >>> 24) > 0) {
                graphics.fill(b.x(), b.y(), b.x() + b.w(), b.y() + b.h(), bg);
            }

            if (b.tabIcon() != null) {
                if (b.activeTab()) {
                    graphics.fill(b.x(), b.y() + 4, b.x() + 2, b.y() + b.h() - 4, COL_ACCENT);
                }
                int iconColor = b.activeTab() ? COL_ACCENT : COL_TEXT_MUTED;
                int ix = b.x() + 8;
                int iy = b.y() + 7;
                switch (b.tabIcon()) {
                    case OVERVIEW -> drawHomeIcon(graphics, ix, iy, iconColor);
                    case SETTINGS -> drawSettingsIcon(graphics, ix, iy, iconColor);
                    case RULES -> drawRulesIcon(graphics, ix, iy, iconColor);
                }
                graphics.text(this.font, b.label(), b.x() + 24, b.y() + 8, b.textColor(), false);
            } else {
                int border = hovered ? b.hoverBorder() : b.border();
                if ((border >>> 24) > 0) {
                    drawBorder(graphics, b.x(), b.y(), b.w(), b.h(), border);
                }
                int tw = this.font.width(b.label());
                int tx = b.x() + (b.w() - tw) / 2;
                int ty = b.y() + (b.h() - 8) / 2;
                graphics.text(this.font, b.label(), tx, ty, b.textColor(), false);
            }
        }
    }

    private void renderOverview(GuiGraphicsExtractor graphics, int cx, int cw) {
        drawCard(graphics, cx, winY + 44, cw, 42);
        graphics.text(this.font, "Статус базы данных", cx + 12, winY + 52, COL_TEXT_PRIMARY, false);
        int stateColor = DatabaseManager.isAuthorized() ? COL_SUCCESS : COL_DANGER;
        graphics.text(this.font, DatabaseManager.getDetailedStatus(), cx + 12, winY + 65, stateColor, false);

        int gap = 8;
        int cardW = (cw - gap * 2) / 3;
        int statsY = winY + 94;

        drawCard(graphics, cx, statsY, cardW, 44);
        drawRulesIcon(graphics, cx + 10, statsY + 9, COL_ACCENT);
        graphics.text(this.font, "5.12–5.15", cx + 25, statsY + 9, COL_TEXT_PRIMARY, false);
        graphics.text(this.font, "Листы + снятие", cx + 10, statsY + 26, COL_TEXT_MUTED, false);

        int c2x = cx + cardW + gap;
        drawCard(graphics, c2x, statsY, cardW, 44);
        drawChatIcon(graphics, c2x + 10, statsY + 9, COL_SUCCESS);
        graphics.text(this.font, "6.1–7.7", c2x + 25, statsY + 9, COL_TEXT_PRIMARY, false);
        graphics.text(this.font, "Чат (+realname)", c2x + 10, statsY + 26, COL_TEXT_MUTED, false);

        int c3x = cx + (cardW + gap) * 2;
        drawCard(graphics, c3x, statsY, cardW, 44);
        drawKeyIcon(graphics, c3x + 10, statsY + 9, COL_WARNING);
        String keysLabel = trimText(AutoModerClient.getMenuKeyName() + " / " + AutoModerClient.getToggleKeyName(), 12);
        graphics.text(this.font, keysLabel, c3x + 25, statsY + 9, COL_TEXT_PRIMARY, false);
        graphics.text(this.font, "Меню / Пауза", c3x + 10, statsY + 26, COL_TEXT_MUTED, false);

        int featY = winY + 146;
        drawCard(graphics, cx, featY, cw, 128);
        graphics.text(this.font, "Активные модули (Survival 26.3)", cx + 12, featY + 10, COL_TEXT_PRIMARY, false);

        String waitInfo = AutoModerClient.config.waitForReason
                ? "ВКЛ (" + AutoModerClient.config.waitSeconds + " с)"
                : "ВЫКЛ (сразу бан)";

        String[] items = {
                "5.12–5.15: Бан 4ч/2ч/1ч/30м + /unban|/unmute|/unwarn • 2-я строка: " + waitInfo,
                "Чат и причины: 6.1 (оск/угрозы), 6.3 (родные), 7.4, 7.5, 7.7",
                "5.3 (/alts): автобан проверяемого игрока при копировании",
                "/ww (ДС: " + trimText(AutoModerClient.getDiscordNick(), 16) + "): /tpohere + вызов в чат"
        };
        for (int i = 0; i < items.length; i++) {
            int iy = featY + 30 + i * 22;
            drawCheckIcon(graphics, cx + 12, iy, COL_SUCCESS);
            graphics.text(this.font, items[i], cx + 25, iy, COL_TEXT_MUTED, false);
        }
    }

    private void renderSettings(GuiGraphicsExtractor graphics, int cx, int cw) {
        drawCard(graphics, cx, winY + 40, cw, 46);
        String regTitle = "Ник хелпера (" + DatabaseManager.getDetailedStatus() + ")";
        int titleCol = DatabaseManager.isAuthorized() ? COL_SUCCESS : COL_WARNING;
        graphics.text(this.font, regTitle, cx + 10, winY + 47, titleCol, false);

        drawCard(graphics, cx, winY + 90, cw, 46);
        graphics.text(this.font, "Discord для вызова на проверку (/ww)", cx + 10, winY + 97, COL_ACCENT, false);

        drawCard(graphics, cx, winY + 140, cw, 28);
        graphics.text(this.font, "Мониторинг буфера обмена", cx + 10, winY + 150, COL_TEXT_PRIMARY, false);

        drawCard(graphics, cx, winY + 172, cw, 28);
        graphics.text(this.font, "Ожидание 2-й строки причины наказания", cx + 10, winY + 182, COL_TEXT_PRIMARY, false);

        drawCard(graphics, cx, winY + 204, cw, 28);
        graphics.text(this.font, "Время ожидания второй строки (сек.)", cx + 10, winY + 214, COL_TEXT_PRIMARY, false);
        String secStr = AutoModerClient.config.waitSeconds + "с";
        int sw = this.font.width(secStr);
        graphics.text(this.font, secStr, cx + cw - 51 - sw / 2, winY + 214, COL_ACCENT, false);

        drawCard(graphics, cx, winY + 236, cw, 44);
        graphics.text(this.font, "Горячие клавиши:", cx + 10, winY + 245, COL_TEXT_PRIMARY, false);
        graphics.text(this.font, "Кликните кнопку справа", cx + 10, winY + 261, COL_TEXT_MUTED, false);
    }

    private void renderRules(GuiGraphicsExtractor graphics, int cx, int cw) {
        int visible = Math.min(8, Math.max(0, AUTO_RULES.size() - rulesOffset));
        for (int i = 0; i < visible; i++) {
            RuleEntry entry = AUTO_RULES.get(rulesOffset + i);
            int ry = winY + 42 + i * 31;
            drawCard(graphics, cx, ry, cw, 27);

            graphics.fill(cx + 6, ry + 6, cx + 56, ry + 21, COL_ACCENT_SOFT);
            graphics.text(this.font, entry.code(), cx + 10, ry + 9, COL_ACCENT, false);

            graphics.text(this.font, entry.title(), cx + 62, ry + 9, COL_TEXT_PRIMARY, false);

            int aw = this.font.width(entry.action());
            graphics.text(this.font, entry.action(), cx + cw - aw - 8, ry + 9, COL_WARNING, false);
        }
    }

    private static void drawCard(GuiGraphicsExtractor gfx, int x, int y, int w, int h) {
        gfx.fill(x, y, x + w, y + h, COL_CARD_BG);
        drawBorder(gfx, x, y, w, h, COL_BORDER);
    }

    private static void drawBorder(GuiGraphicsExtractor gfx, int x, int y, int w, int h, int color) {
        gfx.fill(x, y, x + w, y + 1, color);
        gfx.fill(x, y + h - 1, x + w, y + h, color);
        gfx.fill(x, y, x + 1, y + h, color);
        gfx.fill(x + w - 1, y, x + w, y + h, color);
    }

    private static String trimText(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        return text.substring(0, Math.max(0, maxChars - 1)) + "…";
    }

    private static void drawShieldIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        gfx.fill(x + 2, y + 1, x + 10, y + 3, col);
        gfx.fill(x + 1, y + 3, x + 11, y + 8, col);
        gfx.fill(x + 2, y + 8, x + 10, y + 10, col);
        gfx.fill(x + 4, y + 10, x + 8, y + 12, col);
        gfx.fill(x + 5, y + 12, x + 7, y + 13, col);
    }

    private static void drawHomeIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        gfx.fill(x + 4, y + 1, x + 6, y + 2, col);
        gfx.fill(x + 3, y + 2, x + 7, y + 3, col);
        gfx.fill(x + 2, y + 3, x + 8, y + 4, col);
        gfx.fill(x + 1, y + 4, x + 9, y + 5, col);
        gfx.fill(x + 2, y + 5, x + 8, y + 9, col);
        gfx.fill(x + 4, y + 6, x + 6, y + 9, COL_SIDEBAR_BG);
    }

    private static void drawSettingsIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        gfx.fill(x + 4, y, x + 6, y + 10, col);
        gfx.fill(x, y + 4, x + 10, y + 6, col);
        gfx.fill(x + 2, y + 2, x + 8, y + 8, col);
        gfx.fill(x + 4, y + 4, x + 6, y + 6, COL_SIDEBAR_BG);
    }

    private static void drawRulesIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        drawBorder(gfx, x + 1, y, 8, 10, col);
        gfx.fill(x + 3, y + 2, x + 7, y + 3, col);
        gfx.fill(x + 3, y + 4, x + 7, y + 5, col);
        gfx.fill(x + 3, y + 6, x + 6, y + 7, col);
    }

    private static void drawUserIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        gfx.fill(x + 3, y + 1, x + 7, y + 4, col);
        gfx.fill(x + 2, y + 5, x + 8, y + 6, col);
        gfx.fill(x + 1, y + 6, x + 9, y + 9, col);
    }

    private static void drawChatIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        gfx.fill(x + 1, y + 1, x + 9, y + 7, col);
        gfx.fill(x + 2, y + 7, x + 4, y + 9, col);
    }

    private static void drawKeyIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        drawBorder(gfx, x + 1, y + 2, 4, 4, col);
        gfx.fill(x + 5, y + 3, x + 9, y + 4, col);
        gfx.fill(x + 7, y + 4, x + 8, y + 6, col);
        gfx.fill(x + 8, y + 4, x + 9, y + 6, col);
    }

    private static void drawCheckIcon(GuiGraphicsExtractor gfx, int x, int y, int col) {
        gfx.fill(x + 1, y + 4, x + 2, y + 6, col);
        gfx.fill(x + 2, y + 5, x + 4, y + 7, col);
        gfx.fill(x + 4, y + 4, x + 5, y + 6, col);
        gfx.fill(x + 5, y + 3, x + 6, y + 5, col);
        gfx.fill(x + 6, y + 2, x + 7, y + 4, col);
        gfx.fill(x + 7, y + 1, x + 8, y + 3, col);
    }
}
