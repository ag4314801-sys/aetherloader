package com.aetherloader.gui;

import com.aetherloader.AetherLoaderClient;
import com.aetherloader.agent.ZeroFlagAgentAttacher;
import com.aetherloader.config.AetherConfig;
import com.aetherloader.engine.ModCompatibility;
import com.aetherloader.engine.RuntimeModEngine;
import com.aetherloader.engine.ScannedModInfo;
import com.aetherloader.engine.WorldReloadBridge;
import com.aetherloader.modrinth.ModrinthClient;
import com.aetherloader.modrinth.ModrinthProject;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.input.CharInput;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import net.minecraft.util.Util;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dark-glassmorphic custom Screen for ModSwitcher 1.2.
 * Features 5 sidebar tabs: Live Mods (/hotmods), Modrinth Store, Standard Mods (/mods),
 * Config Editor, and Settings & Logs (with live Zero-Flag Instrumentation / Standard Mode status).
 */
public final class AetherLoaderScreen extends Screen {

    private enum Tab {
        LIVE_MODS("Live Mods", "/hotmods"),
        MODRINTH("Modrinth Store", "1.21.11 Fabric"),
        STANDARD_MODS("Standard Mods", "/mods"),
        CONFIG_EDITOR("Config Editor", "/config"),
        SETTINGS("Settings & Logs", "Agent & Diagnostics");

        private final String label;
        private final String subtitle;

        Tab(String label, String subtitle) {
            this.label = label;
            this.subtitle = subtitle;
        }
    }

    private static final int COL_BACKDROP_TOP    = 0xEB0B0E14;
    private static final int COL_BACKDROP_BOTTOM = 0xF2121824;
    private static final int COL_SHELL_BG        = 0xE60E1117;
    private static final int COL_SIDEBAR_BG      = 0xF0111620;
    private static final int COL_CARD_BG         = 0xCC161C28;
    private static final int COL_CARD_HOVER      = 0xE61D2636;
    private static final int COL_INPUT_BG        = 0xE60B0F17;
    private static final int COL_BORDER_SUBTLE   = 0xFF232C3D;
    private static final int COL_TEXT_PRIMARY    = 0xFFF1F5F9;
    private static final int COL_TEXT_SECONDARY  = 0xFF94A3B8;
    private static final int COL_TEXT_MUTED      = 0xFF64748B;
    private static final int COL_DANGER          = 0xFFEF4444;
    private static final int COL_SUCCESS         = 0xFF10B981;
    private static final int COL_WARN            = 0xFFF59E0B;

    private final Screen parent;
    private final RuntimeModEngine engine;
    private final AetherConfig config;
    private final ModrinthClient modrinth;

    private Tab activeTab = Tab.LIVE_MODS;
    private String searchQuery = "";
    private boolean searchFocused = false;
    private double scrollOffset = 0.0;
    private double maxScroll = 0.0;

    private List<ScannedModInfo> hotMods = new ArrayList<>();
    private List<ScannedModInfo> standardMods = new ArrayList<>();
    private List<Path> configFiles = new ArrayList<>();
    private long lastObservedDirChange = -1L;

    private ModrinthClient.CategoryFilter modrinthFilter = ModrinthClient.CategoryFilter.ALL;
    private List<ModrinthProject> modrinthResults = new ArrayList<>();
    private boolean modrinthLoading = false;
    private boolean modrinthInitialized = false;
    private final Set<String> installingProjectIds = ConcurrentHashMap.newKeySet();

    private Path selectedConfigFile = null;
    private List<String> configLines = new ArrayList<>();
    private int configEditLine = -1;
    private boolean configDirty = false;
    private double configScroll = 0.0;

    private boolean capturingKeybind = false;
    private final Map<String, Float> toggleAnimations = new HashMap<>();

    private String statusMessage = "ModSwitcher ready. Drop any Fabric 1.21.11 .jar onto this window.";
    private int statusColor = COL_TEXT_SECONDARY;

    private int shellX, shellY, shellW, shellH;
    private int sidebarW;
    private int contentX, contentY, contentW, contentH;
    private int listTop, listBottom;

    private final List<HitAction> hitActions = new ArrayList<>();

    private record HitAction(int x, int y, int w, int h, Runnable action) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    public AetherLoaderScreen(Screen parent) {
        super(Text.translatable("screen.aetherloader.title"));
        this.parent = parent;
        this.engine = AetherLoaderClient.getEngine();
        this.config = AetherLoaderClient.getConfig();
        this.modrinth = AetherLoaderClient.getModrinthClient();
    }

    @Override
    protected void init() {
        super.init();
        int marginX = Math.max(16, this.width / 18);
        int marginY = Math.max(14, this.height / 18);
        this.shellX = marginX;
        this.shellY = marginY;
        this.shellW = Math.max(480, this.width - marginX * 2);
        this.shellH = Math.max(300, this.height - marginY * 2);
        this.sidebarW = Math.min(168, Math.max(136, shellW / 4));
        this.contentX = shellX + sidebarW + 14;
        this.contentY = shellY + 14;
        this.contentW = shellW - sidebarW - 28;
        this.contentH = shellH - 44;
        this.listTop = contentY + 62;
        this.listBottom = shellY + shellH - 32;

        refreshLocalLists();
    }

    private void refreshLocalLists() {
        this.hotMods = engine.scanHotMods();
        this.standardMods = engine.scanStandardMods();
        this.configFiles = engine.scanConfigFiles();
        this.lastObservedDirChange = engine.getLastDirectoryChangeMs();
    }

    private void triggerModrinthSearch() {
        modrinthLoading = true;
        modrinthInitialized = true;
        setStatus("Searching Modrinth for 1.21.11 Fabric mods...", config.getTheme().primary());
        modrinth.searchProjects(searchQuery, modrinthFilter, 24).whenComplete((results, err) -> {
            if (this.client == null) {
                return;
            }
            this.client.execute(() -> {
                modrinthLoading = false;
                if (err != null) {
                    setStatus("Modrinth error: " + err.getMessage(), COL_DANGER);
                } else {
                    this.modrinthResults = results;
                    this.scrollOffset = 0;
                    setStatus("Found " + results.size() + " Fabric 1.21.11 mod(s) on Modrinth.", COL_SUCCESS);
                }
            });
        });
    }

    private void setStatus(String msg, int colorArgb) {
        this.statusMessage = msg;
        this.statusColor = colorArgb;
    }

    @Override
    public void tick() {
        super.tick();
        if (engine.getLastDirectoryChangeMs() != lastObservedDirChange) {
            refreshLocalLists();
        }
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float deltaTicks) {
        hitActions.clear();
        AetherConfig.AccentTheme theme = config.getTheme();

        context.fillGradient(0, 0, this.width, this.height, COL_BACKDROP_TOP, COL_BACKDROP_BOTTOM);

        context.fill(shellX, shellY, shellX + shellW, shellY + shellH, COL_SHELL_BG);
        drawOutline(context, shellX, shellY, shellW, shellH, COL_BORDER_SUBTLE);
        context.fillGradient(shellX + 1, shellY + 1, shellX + shellW - 1, shellY + 3, theme.primary(), theme.secondary());

        renderSidebar(context, mouseX, mouseY, theme);
        renderHeader(context, mouseX, mouseY, theme);

        switch (activeTab) {
            case LIVE_MODS -> renderLiveModsTab(context, mouseX, mouseY, deltaTicks, theme);
            case MODRINTH -> renderModrinthTab(context, mouseX, mouseY, theme);
            case STANDARD_MODS -> renderStandardModsTab(context, mouseX, mouseY, deltaTicks, theme);
            case CONFIG_EDITOR -> renderConfigEditorTab(context, mouseX, mouseY, theme);
            case SETTINGS -> renderSettingsTab(context, mouseX, mouseY, theme);
        }

        renderFooter(context, mouseX, mouseY, theme);
    }

    private void renderSidebar(DrawContext context, int mouseX, int mouseY, AetherConfig.AccentTheme theme) {
        context.fill(shellX + 1, shellY + 3, shellX + sidebarW, shellY + shellH - 1, COL_SIDEBAR_BG);
        context.fill(shellX + sidebarW, shellY + 3, shellX + sidebarW + 1, shellY + shellH - 1, COL_BORDER_SUBTLE);

        context.drawText(this.textRenderer, "MODSWITCHER", shellX + 14, shellY + 14, theme.primary(), true);
        context.drawText(this.textRenderer, "v" + AetherLoaderClient.MOD_VERSION + " • Fabric 1.21.11",
            shellX + 14, shellY + 27, COL_TEXT_MUTED, false);

        // Live Agent / Standard Mode indicator (never stuck on Agent Pending on restricted JVMs)
        ZeroFlagAgentAttacher.AttachState state = ZeroFlagAgentAttacher.getAttachState();
        int dotCol = switch (state) {
            case ATTACHED -> COL_SUCCESS;
            case STANDARD_FALLBACK -> COL_WARN;
            case PENDING -> COL_TEXT_MUTED;
        };
        context.fill(shellX + 14, shellY + 41, shellX + 19, shellY + 46, dotCol);
        context.drawText(this.textRenderer, trimToWidth(ZeroFlagAgentAttacher.getSidebarBadgeText(), sidebarW - 30),
            shellX + 24, shellY + 39, dotCol, false);

        int navY = shellY + 56;
        int navH = 34;
        for (Tab tab : Tab.values()) {
            boolean selected = tab == activeTab;
            boolean hovered = isInside(mouseX, mouseY, shellX + 8, navY, sidebarW - 16, navH);

            if (selected) {
                context.fill(shellX + 8, navY, shellX + sidebarW - 8, navY + navH, theme.glow());
                context.fill(shellX + 8, navY + 4, shellX + 11, navY + navH - 4, theme.primary());
                drawOutline(context, shellX + 8, navY, sidebarW - 16, navH, theme.secondary());
            } else if (hovered) {
                context.fill(shellX + 8, navY, shellX + sidebarW - 8, navY + navH, COL_CARD_HOVER);
            }

            String countBadge = null;
            if (tab == Tab.LIVE_MODS) {
                countBadge = engine.getActiveHotMods().size() + "/" + hotMods.size();
            } else if (tab == Tab.STANDARD_MODS) {
                countBadge = Integer.toString(standardMods.size());
            }

            int badgeReserve = countBadge != null ? this.textRenderer.getWidth(countBadge) + 18 : 8;
            int maxNavTextW = Math.max(40, sidebarW - 24 - badgeReserve);
            context.drawText(this.textRenderer, trimToWidth(tab.label, maxNavTextW), shellX + 18, navY + 7,
                selected ? COL_TEXT_PRIMARY : COL_TEXT_SECONDARY, selected);
            context.drawText(this.textRenderer, trimToWidth(tab.subtitle, maxNavTextW), shellX + 18, navY + 19,
                COL_TEXT_MUTED, false);

            if (countBadge != null) {
                int bw = this.textRenderer.getWidth(countBadge) + 8;
                int bx = shellX + sidebarW - 14 - bw;
                context.fill(bx, navY + 10, bx + bw, navY + 22, 0xCC1E293B);
                context.drawText(this.textRenderer, countBadge, bx + 4, navY + 12, theme.primary(), false);
            }

            Tab targetTab = tab;
            hitActions.add(new HitAction(shellX + 8, navY, sidebarW - 16, navH, () -> {
                this.activeTab = targetTab;
                this.scrollOffset = 0;
                this.searchFocused = false;
                this.capturingKeybind = false;
                if (targetTab == Tab.MODRINTH && !modrinthInitialized) {
                    triggerModrinthSearch();
                } else {
                    refreshLocalLists();
                }
            }));
            navY += navH + 5;
        }

        int pendingCount = engine.getPendingRestartMods().size();
        int btnY = shellY + shellH - 38;
        int btnW = sidebarW - 16;
        boolean exitHover = isInside(mouseX, mouseY, shellX + 8, btnY, btnW, 26);
        int exitBg = pendingCount > 0 ? (exitHover ? 0xFFDC2626 : 0xCC991B1B) : (exitHover ? COL_CARD_HOVER : COL_CARD_BG);
        context.fill(shellX + 8, btnY, shellX + 8 + btnW, btnY + 26, exitBg);
        drawOutline(context, shellX + 8, btnY, btnW, 26, pendingCount > 0 ? COL_DANGER : COL_BORDER_SUBTLE);
        String exitLabel = pendingCount > 0 ? "Clean Exit (" + pendingCount + ")" : "Clean Exit";
        int lw = this.textRenderer.getWidth(exitLabel);
        context.drawText(this.textRenderer, exitLabel, shellX + 8 + (btnW - lw) / 2, btnY + 9, COL_TEXT_PRIMARY, true);
        hitActions.add(new HitAction(shellX + 8, btnY, btnW, 26, () -> {
            if (this.client != null) {
                this.client.scheduleStop();
            }
        }));
    }

    private void renderHeader(DrawContext context, int mouseX, int mouseY, AetherConfig.AccentTheme theme) {
        context.drawText(this.textRenderer, activeTab.label, contentX, contentY, COL_TEXT_PRIMARY, true);

        int rightX = contentX + contentW;

        int closeW = 22;
        rightX -= closeW;
        drawActionButton(context, rightX, contentY - 2, closeW, 20, "X", mouseX, mouseY, COL_BORDER_SUBTLE, this::close);
        rightX -= 6;

        if (activeTab == Tab.LIVE_MODS || activeTab == Tab.STANDARD_MODS) {
            int importW = 82;
            rightX -= importW;
            boolean toHot = (activeTab == Tab.LIVE_MODS);
            drawActionButton(context, rightX, contentY - 2, importW, 20, "+ Import .jar", mouseX, mouseY, theme.primary(),
                () -> openSystemJarPicker(toHot));
            rightX -= 6;
        }

        if (activeTab == Tab.STANDARD_MODS) {
            int disW = 74;
            rightX -= disW;
            drawActionButton(context, rightX, contentY - 2, disW, 20, "Disable All", mouseX, mouseY, COL_WARN, () -> {
                int n = engine.setAllStandardModsEnabled(false);
                refreshLocalLists();
                setStatus("Disabled " + n + " standard mod(s). Click Clean Exit to apply.", COL_WARN);
            });
            rightX -= 6;

            int enW = 70;
            rightX -= enW;
            drawActionButton(context, rightX, contentY - 2, enW, 20, "Enable All", mouseX, mouseY, COL_SUCCESS, () -> {
                int n = engine.setAllStandardModsEnabled(true);
                refreshLocalLists();
                setStatus("Enabled " + n + " standard mod(s). Click Clean Exit to apply.", COL_SUCCESS);
            });
        }

        if (activeTab == Tab.CONFIG_EDITOR) {
            int relW = 104;
            rightX -= relW;
            drawActionButton(context, rightX, contentY - 2, relW, 20, "Reload (F3+T)", mouseX, mouseY, theme.primary(), () -> {
                if (this.client != null) {
                    this.client.reloadResources();
                    setStatus("Triggered Minecraft resource reload (F3+T).", COL_SUCCESS);
                }
            });
        }

        if (activeTab != Tab.SETTINGS) {
            int searchY = contentY + 26;
            int totalFilterW = 0;
            if (activeTab == Tab.MODRINTH) {
                for (ModrinthClient.CategoryFilter f : ModrinthClient.CategoryFilter.values()) {
                    totalFilterW += this.textRenderer.getWidth(f.label()) + 14;
                }
            }
            int searchW = activeTab == Tab.MODRINTH ? Math.max(110, contentW - totalFilterW - 6) : contentW;

            context.fill(contentX, searchY, contentX + searchW, searchY + 24, COL_INPUT_BG);
            drawOutline(context, contentX, searchY, searchW, 24, searchFocused ? theme.primary() : COL_BORDER_SUBTLE);

            String placeholder = activeTab == Tab.MODRINTH
                ? "Search Modrinth 1.21.11 (Enter)..."
                : "Filter by name, ID, or file...";
            String shownText = searchQuery.isEmpty() && !searchFocused
                ? placeholder
                : searchQuery + (searchFocused && (System.currentTimeMillis() / 500) % 2 == 0 ? "_" : "");
            int textCol = searchQuery.isEmpty() && !searchFocused ? COL_TEXT_MUTED : COL_TEXT_PRIMARY;
            context.drawText(this.textRenderer, trimToWidth(shownText, searchW - 14), contentX + 8, searchY + 8, textCol, false);

            hitActions.add(new HitAction(contentX, searchY, searchW, 24, () -> {
                this.searchFocused = true;
                this.configEditLine = -1;
            }));

            if (activeTab == Tab.MODRINTH) {
                int fx = contentX + searchW + 6;
                for (ModrinthClient.CategoryFilter f : ModrinthClient.CategoryFilter.values()) {
                    int fw = this.textRenderer.getWidth(f.label()) + 10;
                    boolean sel = f == modrinthFilter;
                    boolean hov = isInside(mouseX, mouseY, fx, searchY + 1, fw, 22);
                    context.fill(fx, searchY + 1, fx + fw, searchY + 23, sel ? theme.glow() : (hov ? COL_CARD_HOVER : COL_CARD_BG));
                    drawOutline(context, fx, searchY + 1, fw, 22, sel ? theme.primary() : COL_BORDER_SUBTLE);
                    context.drawText(this.textRenderer, f.label(), fx + 5, searchY + 8,
                        sel ? COL_TEXT_PRIMARY : COL_TEXT_SECONDARY, false);
                    ModrinthClient.CategoryFilter picked = f;
                    hitActions.add(new HitAction(fx, searchY + 1, fw, 22, () -> {
                        this.modrinthFilter = picked;
                        triggerModrinthSearch();
                    }));
                    fx += fw + 4;
                }
            }
        }
    }

    private int renderPendingRestartBanner(DrawContext context, int topY, int mouseX, int mouseY) {
        int pendingCount = engine.getPendingRestartMods().size();
        if (pendingCount == 0) {
            return topY;
        }
        int bannerH = 26;
        context.fill(contentX, topY, contentX + contentW, topY + bannerH, 0x33EF4444);
        drawOutline(context, contentX, topY, contentW, bannerH, COL_DANGER);
        int btnW = 92;
        String msg = pendingCount + " mod(s) staged in /mods for next launch.";
        context.drawText(this.textRenderer, trimToWidth(msg, contentW - btnW - 20),
            contentX + 8, topY + 9, COL_TEXT_PRIMARY, false);
        drawActionButton(context, contentX + contentW - btnW - 6, topY + 3, btnW, 20, "Clean Exit",
            mouseX, mouseY, COL_DANGER, () -> {
                if (this.client != null) {
                    this.client.scheduleStop();
                }
            });
        return topY + bannerH + 6;
    }

    private void renderLiveModsTab(DrawContext context, int mouseX, int mouseY, float deltaTicks, AetherConfig.AccentTheme theme) {
        int currentTop = listTop;

        if (engine.isWorldReloadPending() && WorldReloadBridge.canSaveAndRejoin(this.client)) {
            ScannedModInfo pending = engine.getPendingWorldReloadMod();
            int bannerH = 28;
            context.fill(contentX, currentTop, contentX + contentW, currentTop + bannerH, 0x33F59E0B);
            drawOutline(context, contentX, currentTop, contentW, bannerH, COL_WARN);
            int btnW = 112;
            String promptTxt = (pending != null ? pending.name() : "World-level mod")
                + " requires world reload to bind registries cleanly.";
            context.drawText(this.textRenderer, trimToWidth(promptTxt, contentW - btnW - 22),
                contentX + 8, currentTop + 10, COL_WARN, false);
            drawActionButton(context, contentX + contentW - btnW - 6, currentTop + 4, btnW, 20,
                "Save & Apply Now", mouseX, mouseY, COL_WARN, () -> engine.triggerSingleplayerRejoin(this.client));
            currentTop += bannerH + 6;
        }

        currentTop = renderPendingRestartBanner(context, currentTop, mouseX, mouseY);

        List<ScannedModInfo> filtered = filterMods(hotMods);
        if (filtered.isEmpty()) {
            renderEmptyState(context, currentTop, "No mods in .minecraft/hotmods yet.",
                "Drag & drop any Fabric 1.21.11 .jar or install from Modrinth Store.");
            maxScroll = 0;
            return;
        }

        int cardH = 58;
        int gap = 8;
        int totalH = filtered.size() * (cardH + gap);
        int viewH = Math.max(40, listBottom - currentTop);
        maxScroll = Math.max(0, totalH - viewH);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxScroll));

        context.enableScissor(contentX, currentTop, contentX + contentW, listBottom);
        int y = currentTop - (int) scrollOffset;

        for (ScannedModInfo mod : filtered) {
            if (y + cardH >= currentTop && y <= listBottom) {
                int cardW = contentW - 10;
                boolean hovered = isInside(mouseX, mouseY, contentX, y, cardW, cardH)
                    && mouseY >= currentTop && mouseY <= listBottom;
                context.fill(contentX, y, contentX + cardW, y + cardH, hovered ? COL_CARD_HOVER : COL_CARD_BG);
                boolean active = engine.isHotModLoaded(mod.id());
                drawOutline(context, contentX, y, cardW, cardH, active ? theme.primary() : COL_BORDER_SUBTLE);

                int pillW = 46;
                int pillH = 20;
                int pillX = contentX + cardW - 8 - pillW;
                int pillY = y + (cardH - pillH) / 2;
                int moveW = 76;
                int moveX = pillX - moveW - 8;
                int textBudget = Math.max(80, moveX - (contentX + 12) - 10);

                ModCompatibility compat = mod.compatibility();
                int badgeW = this.textRenderer.getWidth(compat.badgeLabel()) + 10;
                String verStr = "v" + mod.version();
                int verW = this.textRenderer.getWidth(verStr);
                int maxNameW = Math.max(50, textBudget - verW - badgeW - 18);
                String clippedName = trimToWidth(mod.name(), maxNameW);

                context.drawText(this.textRenderer, clippedName, contentX + 12, y + 8, COL_TEXT_PRIMARY, true);
                int nameW = this.textRenderer.getWidth(clippedName);
                context.drawText(this.textRenderer, verStr, contentX + 18 + nameW, y + 8, COL_TEXT_MUTED, false);
                drawBadge(context, contentX + 24 + nameW + verW, y + 6, compat.badgeLabel(),
                    compat.badgeTextArgb(), compat.badgeBgArgb());

                context.drawText(this.textRenderer, trimToWidth(mod.description(), textBudget),
                    contentX + 12, y + 24, COL_TEXT_SECONDARY, false);
                context.drawText(this.textRenderer, trimToWidth(mod.compatibilityReason(), textBudget),
                    contentX + 12, y + 39, COL_TEXT_MUTED, false);

                drawTogglePill(context, "hot:" + mod.id(), pillX, pillY, pillW, pillH, active, mod.canHotLoad(), deltaTicks, theme);
                if (mouseY >= currentTop && mouseY <= listBottom) {
                    hitActions.add(new HitAction(pillX, pillY, pillW, pillH, () -> {
                        RuntimeModEngine.InjectionResult res = engine.toggleHotMod(mod);
                        setStatus(res.message(), res.success()
                            ? ((res.worldReloadRecommended() || res.restartRequired()) ? COL_WARN : COL_SUCCESS)
                            : (res.restartRequired() ? COL_WARN : COL_DANGER));
                        refreshLocalLists();
                    }));
                    drawActionButton(context, moveX, pillY, moveW, pillH, "Move /mods", mouseX, mouseY, COL_BORDER_SUBTLE, () -> {
                        if (engine.moveHotModToStandard(mod)) {
                            setStatus("Moved " + mod.name() + " to /mods.", COL_SUCCESS);
                            refreshLocalLists();
                        }
                    });
                }
            }
            y += cardH + gap;
        }

        context.disableScissor();
        drawScrollbar(context, contentX + contentW - 5, currentTop, listBottom - currentTop, totalH, viewH, theme);
    }

    private void renderModrinthTab(DrawContext context, int mouseX, int mouseY, AetherConfig.AccentTheme theme) {
        int currentTop = renderPendingRestartBanner(context, listTop, mouseX, mouseY);

        if (modrinthLoading) {
            renderEmptyState(context, currentTop, "Querying Modrinth API...", "Fetching Minecraft 1.21.11 Fabric mods asynchronously.");
            return;
        }
        if (modrinthResults.isEmpty()) {
            renderEmptyState(context, currentTop, "No matching 1.21.11 Fabric mods found.",
                "Try a different search query or switch category filters above.");
            maxScroll = 0;
            return;
        }

        int cardH = 58;
        int gap = 8;
        int totalH = modrinthResults.size() * (cardH + gap);
        int viewH = Math.max(40, listBottom - currentTop);
        maxScroll = Math.max(0, totalH - viewH);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxScroll));

        context.enableScissor(contentX, currentTop, contentX + contentW, listBottom);
        int y = currentTop - (int) scrollOffset;

        for (ModrinthProject proj : modrinthResults) {
            if (y + cardH >= currentTop && y <= listBottom) {
                int cardW = contentW - 10;
                boolean hovered = isInside(mouseX, mouseY, contentX, y, cardW, cardH)
                    && mouseY >= currentTop && mouseY <= listBottom;
                context.fill(contentX, y, contentX + cardW, y + cardH, hovered ? COL_CARD_HOVER : COL_CARD_BG);
                drawOutline(context, contentX, y, cardW, cardH, hovered ? theme.secondary() : COL_BORDER_SUBTLE);

                context.fill(contentX + 10, y + 11, contentX + 46, y + 47, theme.glow());
                drawOutline(context, contentX + 10, y + 11, 36, 36, theme.secondary());
                String initial = proj.title().isEmpty() ? "?" : proj.title().substring(0, 1).toUpperCase(Locale.ROOT);
                context.drawText(this.textRenderer, initial, contentX + 25, y + 25, theme.primary(), true);

                int btnW = 100;
                int btnH = 22;
                int btnX = contentX + cardW - 8 - btnW;
                int btnY = y + (cardH - btnH) / 2;
                int textBudget = Math.max(80, btnX - (contentX + 56) - 10);

                context.drawText(this.textRenderer, trimToWidth(proj.title(), textBudget), contentX + 56, y + 9, COL_TEXT_PRIMARY, true);
                String meta = "by " + proj.author() + "  •  " + proj.formattedDownloads() + " downloads";
                context.drawText(this.textRenderer, trimToWidth(meta, textBudget), contentX + 56, y + 23, COL_TEXT_MUTED, false);
                context.drawText(this.textRenderer, trimToWidth(proj.description(), textBudget),
                    contentX + 56, y + 38, COL_TEXT_SECONDARY, false);

                boolean busy = installingProjectIds.contains(proj.projectId());
                String btnText = busy ? "Installing..." : "Install & Apply";

                if (mouseY >= currentTop && mouseY <= listBottom) {
                    drawActionButton(context, btnX, btnY, btnW, btnH, btnText, mouseX, mouseY,
                        busy ? COL_WARN : theme.primary(), () -> {
                            if (busy) {
                                return;
                            }
                            installingProjectIds.add(proj.projectId());
                            modrinth.installAndApply(proj, engine, config.isAutoInjectOnInstall(),
                                msg -> {
                                    if (this.client != null) {
                                        this.client.execute(() -> setStatus(msg, theme.primary()));
                                    }
                                }).whenComplete((res, err) -> {
                                    installingProjectIds.remove(proj.projectId());
                                    if (this.client != null) {
                                        this.client.execute(() -> {
                                            refreshLocalLists();
                                            if (err != null) {
                                                setStatus("Install error: " + err.getMessage(), COL_DANGER);
                                            } else if (res != null) {
                                                setStatus(res.message(),
                                                    res.success()
                                                        ? ((res.restartRequired() || res.worldReloadRecommended()) ? COL_WARN : COL_SUCCESS)
                                                        : COL_DANGER);
                                            }
                                        });
                                    }
                                });
                        });
                }
            }
            y += cardH + gap;
        }

        context.disableScissor();
        drawScrollbar(context, contentX + contentW - 5, currentTop, listBottom - currentTop, totalH, viewH, theme);
    }

    private void renderStandardModsTab(DrawContext context, int mouseX, int mouseY, float deltaTicks, AetherConfig.AccentTheme theme) {
        int currentTop = renderPendingRestartBanner(context, listTop, mouseX, mouseY);

        List<ScannedModInfo> filtered = filterMods(standardMods);
        if (filtered.isEmpty()) {
            renderEmptyState(context, currentTop, "No mods found in .minecraft/mods.",
                "Drop .jar files here or use + Import .jar.");
            maxScroll = 0;
            return;
        }

        int cardH = 52;
        int gap = 7;
        int totalH = filtered.size() * (cardH + gap);
        int viewH = Math.max(40, listBottom - currentTop);
        maxScroll = Math.max(0, totalH - viewH);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxScroll));

        context.enableScissor(contentX, currentTop, contentX + contentW, listBottom);
        int y = currentTop - (int) scrollOffset;

        for (ScannedModInfo mod : filtered) {
            if (y + cardH >= currentTop && y <= listBottom) {
                int cardW = contentW - 10;
                boolean hovered = isInside(mouseX, mouseY, contentX, y, cardW, cardH)
                    && mouseY >= currentTop && mouseY <= listBottom;
                context.fill(contentX, y, contentX + cardW, y + cardH, hovered ? COL_CARD_HOVER : COL_CARD_BG);
                drawOutline(context, contentX, y, cardW, cardH, mod.enabled() ? COL_BORDER_SUBTLE : 0xFF332228);

                int pillW = 46;
                int pillH = 20;
                int pillX = contentX + cardW - 8 - pillW;
                int pillY = y + (cardH - pillH) / 2;
                int textBudget = Math.max(80, pillX - (contentX + 12) - 10);

                ModCompatibility compat = mod.compatibility();
                int badgeW = this.textRenderer.getWidth(compat.badgeLabel()) + 10;
                String verStr = "v" + mod.version();
                int verW = this.textRenderer.getWidth(verStr);
                int maxNameW = Math.max(50, textBudget - verW - badgeW - 18);
                String clippedName = trimToWidth(mod.name(), maxNameW);

                int titleColor = mod.enabled() ? COL_TEXT_PRIMARY : COL_TEXT_MUTED;
                context.drawText(this.textRenderer, clippedName, contentX + 12, y + 8, titleColor, true);
                int nameW = this.textRenderer.getWidth(clippedName);
                context.drawText(this.textRenderer, verStr, contentX + 18 + nameW, y + 8, COL_TEXT_MUTED, false);
                drawBadge(context, contentX + 24 + nameW + verW, y + 6, compat.badgeLabel(),
                    compat.badgeTextArgb(), compat.badgeBgArgb());

                context.drawText(this.textRenderer, trimToWidth(mod.fileName() + "  •  " + mod.description(), textBudget),
                    contentX + 12, y + 28, COL_TEXT_SECONDARY, false);

                boolean isSelf = "modswitcher".equalsIgnoreCase(mod.id()) || "aetherloader".equalsIgnoreCase(mod.id());
                drawTogglePill(context, "std:" + mod.fileName(), pillX, pillY, pillW, pillH, mod.enabled(), !isSelf, deltaTicks, theme);

                if (!isSelf && mouseY >= currentTop && mouseY <= listBottom) {
                    hitActions.add(new HitAction(pillX, pillY, pillW, pillH, () -> {
                        if (engine.toggleStandardMod(mod)) {
                            refreshLocalLists();
                            setStatus("Toggled " + mod.name() + " (" + (mod.enabled() ? "disabled" : "enabled") + " on next launch).", COL_WARN);
                        }
                    }));
                }
            }
            y += cardH + gap;
        }

        context.disableScissor();
        drawScrollbar(context, contentX + contentW - 5, currentTop, listBottom - currentTop, totalH, viewH, theme);
    }

    private void renderConfigEditorTab(DrawContext context, int mouseX, int mouseY, AetherConfig.AccentTheme theme) {
        int leftW = Math.min(185, Math.max(130, contentW / 3));
        int rightX = contentX + leftW + 10;
        int rightW = contentW - leftW - 10;
        int panelH = listBottom - listTop;

        context.fill(contentX, listTop, contentX + leftW, listBottom, COL_CARD_BG);
        drawOutline(context, contentX, listTop, leftW, panelH, COL_BORDER_SUBTLE);

        String q = searchQuery.toLowerCase(Locale.ROOT).trim();
        List<Path> filteredConfigs = configFiles.stream()
            .filter(p -> q.isEmpty() || p.getFileName().toString().toLowerCase(Locale.ROOT).contains(q))
            .toList();

        int rowH = 22;
        int totalH = filteredConfigs.size() * rowH;
        maxScroll = Math.max(0, totalH - panelH + 8);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxScroll));

        context.enableScissor(contentX + 1, listTop + 1, contentX + leftW - 1, listBottom - 1);
        int fy = listTop + 4 - (int) scrollOffset;
        for (Path cfgPath : filteredConfigs) {
            boolean selected = cfgPath.equals(selectedConfigFile);
            boolean hov = isInside(mouseX, mouseY, contentX + 4, fy, leftW - 8, rowH)
                && mouseY >= listTop && mouseY <= listBottom;
            if (selected) {
                context.fill(contentX + 4, fy, contentX + leftW - 4, fy + rowH, theme.glow());
            } else if (hov) {
                context.fill(contentX + 4, fy, contentX + leftW - 4, fy + rowH, COL_CARD_HOVER);
            }
            String rel = engine.getConfigDir().relativize(cfgPath).toString();
            context.drawText(this.textRenderer, trimToWidth(rel, leftW - 16), contentX + 8, fy + 7,
                selected ? theme.primary() : COL_TEXT_SECONDARY, selected);
            if (mouseY >= listTop && mouseY <= listBottom) {
                hitActions.add(new HitAction(contentX + 4, fy, leftW - 8, rowH, () -> openConfigFile(cfgPath)));
            }
            fy += rowH;
        }
        context.disableScissor();

        context.fill(rightX, listTop, rightX + rightW, listBottom, COL_INPUT_BG);
        drawOutline(context, rightX, listTop, rightW, panelH, COL_BORDER_SUBTLE);

        if (selectedConfigFile == null) {
            context.drawText(this.textRenderer, "Select a .json, .toml, or .properties file on the left.",
                rightX + 14, listTop + 20, COL_TEXT_MUTED, false);
            return;
        }

        context.fill(rightX + 1, listTop + 1, rightX + rightW - 1, listTop + 26, COL_CARD_BG);
        String fileTitle = selectedConfigFile.getFileName().toString() + (configDirty ? " *" : "");
        context.drawText(this.textRenderer, trimToWidth(fileTitle, rightW - 154), rightX + 8, listTop + 9, COL_TEXT_PRIMARY, true);

        drawActionButton(context, rightX + rightW - 72, listTop + 4, 66, 18, "Open OS", mouseX, mouseY, COL_BORDER_SUBTLE, () -> {
            Util.getOperatingSystem().open(selectedConfigFile);
            setStatus("Opened " + selectedConfigFile.getFileName() + " in system editor.", COL_SUCCESS);
        });
        drawActionButton(context, rightX + rightW - 138, listTop + 4, 60, 18, "Save", mouseX, mouseY,
            configDirty ? COL_SUCCESS : COL_BORDER_SUBTLE, this::saveCurrentConfigFile);

        int editorTop = listTop + 30;
        int lineH = 14;
        context.enableScissor(rightX + 2, editorTop, rightX + rightW - 2, listBottom - 2);
        int ly = editorTop - (int) configScroll;
        for (int i = 0; i < configLines.size(); i++) {
            if (ly + lineH >= editorTop && ly <= listBottom) {
                boolean editing = (i == configEditLine);
                if (editing) {
                    context.fill(rightX + 4, ly, rightX + rightW - 4, ly + lineH, theme.glow());
                }
                String num = String.format("%3d ", i + 1);
                context.drawText(this.textRenderer, num, rightX + 6, ly + 3, COL_TEXT_MUTED, false);
                String lineTxt = configLines.get(i) + (editing && (System.currentTimeMillis() / 500) % 2 == 0 ? "_" : "");
                context.drawText(this.textRenderer, trimToWidth(lineTxt, rightW - 36), rightX + 30, ly + 3,
                    editing ? COL_TEXT_PRIMARY : COL_TEXT_SECONDARY, false);
                int idx = i;
                if (mouseY >= editorTop && mouseY <= listBottom) {
                    hitActions.add(new HitAction(rightX + 4, ly, rightW - 8, lineH, () -> {
                        this.configEditLine = idx;
                        this.searchFocused = false;
                    }));
                }
            }
            ly += lineH;
        }
        context.disableScissor();
    }

    private void renderSettingsTab(DrawContext context, int mouseX, int mouseY, AetherConfig.AccentTheme theme) {
        int y = contentY + 24;

        // 1. Zero-Flag Instrumentation Agent Status Card
        boolean attached = ZeroFlagAgentAttacher.isAttached();
        int agentH = 40;
        context.fill(contentX, y, contentX + contentW, y + agentH, COL_CARD_BG);
        drawOutline(context, contentX, y, contentW, agentH, attached ? COL_SUCCESS : COL_WARN);
        context.drawText(this.textRenderer, "JVM Instrumentation Agent", contentX + 12, y + 7, COL_TEXT_PRIMARY, true);
        String agentBanner = ZeroFlagAgentAttacher.getStatusBanner();
        int retryW = attached ? 0 : 88;
        context.drawText(this.textRenderer, trimToWidth(agentBanner, contentW - retryW - 26),
            contentX + 12, y + 22, attached ? COL_SUCCESS : COL_WARN, false);
        if (!attached) {
            drawActionButton(context, contentX + contentW - retryW - 10, y + 9, retryW, 22, "Retry Attach",
                mouseX, mouseY, theme.primary(), () -> {
                    setStatus("Retrying zero-flag JVM agent attach...", theme.primary());
                    CompletableFuture.runAsync(() -> ZeroFlagAgentAttacher.ensureAttached(engine))
                        .thenRun(() -> {
                            if (this.client != null) {
                                this.client.execute(() -> setStatus(ZeroFlagAgentAttacher.getStatusBanner(),
                                    ZeroFlagAgentAttacher.isAttached() ? COL_SUCCESS : COL_WARN));
                            }
                        });
                });
        }
        y += agentH + 8;

        // 2. Keybind Capture Card
        int kbH = 38;
        context.fill(contentX, y, contentX + contentW, y + kbH, COL_CARD_BG);
        drawOutline(context, contentX, y, contentW, kbH, capturingKeybind ? theme.primary() : COL_BORDER_SUBTLE);
        String boundName = AetherLoaderClient.getOpenGuiKey().getBoundKeyLocalizedText().getString();
        String kbLabel = capturingKeybind ? "> Press any key... <" : boundName;
        int kbBtnW = Math.max(96, this.textRenderer.getWidth(kbLabel) + 18);
        context.drawText(this.textRenderer, "GUI Open Keybind", contentX + 12, y + 7, COL_TEXT_PRIMARY, true);
        context.drawText(this.textRenderer, trimToWidth("Also in Controls -> Key Binds (or /modswitcher)", contentW - kbBtnW - 30),
            contentX + 12, y + 21, COL_TEXT_MUTED, false);
        drawActionButton(context, contentX + contentW - kbBtnW - 10, y + 8, kbBtnW, 22, kbLabel, mouseX, mouseY,
            capturingKeybind ? COL_WARN : theme.primary(), () -> {
                this.capturingKeybind = !this.capturingKeybind;
                setStatus(capturingKeybind ? "Press any key to rebind ModSwitcher (ESC to cancel)." : "Keybind capture cancelled.",
                    theme.primary());
            });
        y += kbH + 8;

        // 3. Accent Theme Selector
        int themeH = 44;
        context.fill(contentX, y, contentX + contentW, y + themeH, COL_CARD_BG);
        drawOutline(context, contentX, y, contentW, themeH, COL_BORDER_SUBTLE);
        context.drawText(this.textRenderer, "UI Accent Theme", contentX + 12, y + 6, COL_TEXT_PRIMARY, true);

        int tx = contentX + 12;
        for (AetherConfig.AccentTheme preset : AetherConfig.AccentTheme.values()) {
            boolean sel = preset == theme;
            int tw = this.textRenderer.getWidth(preset.displayName()) + 22;
            if (tx + tw > contentX + contentW - 8) {
                break;
            }
            context.fill(tx, y + 20, tx + tw, y + 38, sel ? preset.glow() : COL_INPUT_BG);
            drawOutline(context, tx, y + 20, tw, 18, sel ? preset.primary() : COL_BORDER_SUBTLE);
            context.fill(tx + 5, y + 25, tx + 12, y + 32, preset.primary());
            context.drawText(this.textRenderer, preset.displayName(), tx + 16, y + 25, COL_TEXT_PRIMARY, false);
            AetherConfig.AccentTheme picked = preset;
            hitActions.add(new HitAction(tx, y + 20, tw, 18, () -> {
                config.setTheme(picked);
                setStatus("Switched accent theme to " + picked.displayName() + ".", picked.primary());
            }));
            tx += tw + 6;
        }
        y += themeH + 8;

        // 4. Live JVM Memory Usage Bar
        Runtime rt = Runtime.getRuntime();
        long maxMb = Math.max(1, rt.maxMemory() / (1024 * 1024));
        long totalMb = rt.totalMemory() / (1024 * 1024);
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        double pct = Math.min(1.0, (double) usedMb / maxMb);

        int memH = 38;
        context.fill(contentX, y, contentX + contentW, y + memH, COL_CARD_BG);
        drawOutline(context, contentX, y, contentW, memH, COL_BORDER_SUBTLE);
        context.drawText(this.textRenderer, "Live JVM Memory", contentX + 12, y + 7, COL_TEXT_PRIMARY, true);
        String memStats = String.format("%d / %d MB (max %d MB, %.0f%%)", usedMb, totalMb, maxMb, pct * 100.0);
        int sw = this.textRenderer.getWidth(memStats);
        context.drawText(this.textRenderer, memStats, contentX + contentW - sw - 12, y + 7, COL_TEXT_SECONDARY, false);

        int barX = contentX + 12;
        int barY = y + 21;
        int barW = contentW - 24;
        context.fill(barX, barY, barX + barW, barY + 9, COL_INPUT_BG);
        int fillW = (int) (barW * pct);
        int barCol = pct > 0.85 ? COL_DANGER : (pct > 0.65 ? COL_WARN : theme.primary());
        context.fill(barX, barY, barX + fillW, barY + 9, barCol);
        drawOutline(context, barX, barY, barW, 9, COL_BORDER_SUBTLE);
        y += memH + 8;

        // 5. Live Retransformation & Sandbox Log
        int logH = Math.max(52, listBottom - y);
        context.fill(contentX, y, contentX + contentW, y + logH, COL_INPUT_BG);
        drawOutline(context, contentX, y, contentW, logH, COL_BORDER_SUBTLE);
        context.drawText(this.textRenderer, "Live Retransformation & Sandbox Log", contentX + 10, y + 6, COL_TEXT_PRIMARY, true);
        drawActionButton(context, contentX + contentW - 68, y + 3, 62, 16, "Clear Logs", mouseX, mouseY, COL_BORDER_SUBTLE,
            engine::clearDiagnosticsLog);

        List<RuntimeModEngine.LogEntry> logs = engine.getDiagnosticsLog();
        int logTop = y + 22;
        int rowH = 12;
        int viewH = Math.max(16, (y + logH - 4) - logTop);
        int totalLogH = logs.size() * rowH;
        maxScroll = Math.max(0, totalLogH - viewH);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxScroll));

        context.enableScissor(contentX + 4, logTop, contentX + contentW - 4, y + logH - 4);
        int ly = logTop - (int) scrollOffset;
        for (RuntimeModEngine.LogEntry entry : logs) {
            if (ly + rowH >= logTop && ly <= y + logH) {
                String line = "[" + entry.timestamp() + "] " + entry.message();
                context.drawText(this.textRenderer, trimToWidth(line, contentW - 18), contentX + 10, ly, entry.level().colorArgb(), false);
            }
            ly += rowH;
        }
        context.disableScissor();
    }

    private void renderFooter(DrawContext context, int mouseX, int mouseY, AetherConfig.AccentTheme theme) {
        int footerY = shellY + shellH - 24;
        context.fill(contentX, footerY, contentX + contentW, footerY + 1, COL_BORDER_SUBTLE);
        String stats = "Active Live: " + engine.getActiveHotMods().size();
        int sw = this.textRenderer.getWidth(stats);
        context.drawText(this.textRenderer, trimToWidth(statusMessage, contentW - sw - 16), contentX, footerY + 7, statusColor, false);
        context.drawText(this.textRenderer, stats, contentX + contentW - sw, footerY + 7, theme.primary(), false);
    }

    private void renderEmptyState(DrawContext context, int topY, String title, String subtitle) {
        int midY = topY + Math.max(20, (listBottom - topY) / 2 - 14);
        String t = trimToWidth(title, contentW - 20);
        String s = trimToWidth(subtitle, contentW - 20);
        int tw = this.textRenderer.getWidth(t);
        int sw = this.textRenderer.getWidth(s);
        context.drawText(this.textRenderer, t, contentX + (contentW - tw) / 2, midY, COL_TEXT_PRIMARY, true);
        context.drawText(this.textRenderer, s, contentX + (contentW - sw) / 2, midY + 16, COL_TEXT_MUTED, false);
    }

    private void drawTogglePill(
        DrawContext context,
        String key,
        int x,
        int y,
        int w,
        int h,
        boolean on,
        boolean interactive,
        float deltaTicks,
        AetherConfig.AccentTheme theme
    ) {
        float target = on ? 1.0f : 0.0f;
        float current = toggleAnimations.getOrDefault(key, target);
        float step = Math.min(1.0f, Math.max(0.18f, deltaTicks * 0.35f));
        current = current + (target - current) * step;
        if (Math.abs(target - current) < 0.01f) {
            current = target;
        }
        toggleAnimations.put(key, current);

        int trackBg = !interactive ? 0x881E293B : (on ? theme.glow() : 0xCC1E293B);
        int borderCol = !interactive ? COL_BORDER_SUBTLE : (on ? theme.primary() : COL_BORDER_SUBTLE);
        context.fill(x, y, x + w, y + h, trackBg);
        drawOutline(context, x, y, w, h, borderCol);

        int knobSize = h - 6;
        int travel = w - knobSize - 6;
        int knobX = x + 3 + Math.round(travel * current);
        int knobY = y + 3;
        int knobColor = !interactive ? COL_TEXT_MUTED : (on ? theme.primary() : COL_TEXT_SECONDARY);
        context.fill(knobX, knobY, knobX + knobSize, knobY + knobSize, knobColor);

        String txt = on ? "ON" : "OFF";
        int tx = on ? x + 5 : x + w - this.textRenderer.getWidth(txt) - 5;
        context.drawText(this.textRenderer, txt, tx, y + 6, on ? COL_TEXT_PRIMARY : COL_TEXT_MUTED, false);
    }

    private void drawActionButton(
        DrawContext context,
        int x,
        int y,
        int w,
        int h,
        String label,
        int mouseX,
        int mouseY,
        int accentBorder,
        Runnable onClick
    ) {
        boolean hov = isInside(mouseX, mouseY, x, y, w, h);
        context.fill(x, y, x + w, y + h, hov ? COL_CARD_HOVER : COL_CARD_BG);
        drawOutline(context, x, y, w, h, hov ? accentBorder : COL_BORDER_SUBTLE);
        String clipped = trimToWidth(label, w - 6);
        int lw = this.textRenderer.getWidth(clipped);
        context.drawText(this.textRenderer, clipped, x + (w - lw) / 2, y + (h - 8) / 2, COL_TEXT_PRIMARY, false);
        hitActions.add(new HitAction(x, y, w, h, onClick));
    }

    private void drawBadge(DrawContext context, int x, int y, String label, int textArgb, int bgArgb) {
        int bw = this.textRenderer.getWidth(label) + 10;
        context.fill(x, y, x + bw, y + 13, bgArgb);
        drawOutline(context, x, y, bw, 13, textArgb);
        context.drawText(this.textRenderer, label, x + 5, y + 3, textArgb, false);
    }

    private void drawScrollbar(DrawContext context, int x, int y, int trackH, int contentHeight, int viewH, AetherConfig.AccentTheme theme) {
        if (contentHeight <= viewH || trackH <= 0) {
            return;
        }
        context.fill(x, y, x + 4, y + trackH, 0x661E293B);
        int thumbH = Math.max(20, (int) ((double) viewH / contentHeight * trackH));
        double ratio = maxScroll > 0 ? scrollOffset / maxScroll : 0.0;
        int thumbY = y + (int) ((trackH - thumbH) * ratio);
        context.fill(x, thumbY, x + 4, thumbY + thumbH, theme.primary());
    }

    private static void drawOutline(DrawContext context, int x, int y, int w, int h, int colorArgb) {
        context.fill(x, y, x + w, y + 1, colorArgb);
        context.fill(x, y + h - 1, x + w, y + h, colorArgb);
        context.fill(x, y, x + 1, y + h, colorArgb);
        context.fill(x + w - 1, y, x + w, y + h, colorArgb);
    }

    private List<ScannedModInfo> filterMods(List<ScannedModInfo> source) {
        String q = searchQuery.toLowerCase(Locale.ROOT).trim();
        if (q.isEmpty()) {
            return source;
        }
        List<ScannedModInfo> out = new ArrayList<>();
        for (ScannedModInfo m : source) {
            if (m.name().toLowerCase(Locale.ROOT).contains(q)
                || m.id().toLowerCase(Locale.ROOT).contains(q)
                || m.fileName().toLowerCase(Locale.ROOT).contains(q)) {
                out.add(m);
            }
        }
        return out;
    }

    private void openConfigFile(Path file) {
        try {
            this.selectedConfigFile = file;
            this.configLines = new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8));
            if (this.configLines.isEmpty()) {
                this.configLines.add("");
            }
            this.configEditLine = -1;
            this.configDirty = false;
            this.configScroll = 0;
            setStatus("Loaded config: " + file.getFileName(), COL_TEXT_SECONDARY);
        } catch (IOException e) {
            setStatus("Failed to read config: " + e.getMessage(), COL_DANGER);
        }
    }

    private void saveCurrentConfigFile() {
        if (selectedConfigFile == null) {
            return;
        }
        try {
            Files.write(selectedConfigFile, configLines, StandardCharsets.UTF_8);
            configDirty = false;
            setStatus("Saved " + selectedConfigFile.getFileName() + " successfully.", COL_SUCCESS);
        } catch (IOException e) {
            setStatus("Failed to save config: " + e.getMessage(), COL_DANGER);
        }
    }

    private void openSystemJarPicker(boolean toHotMods) {
        setStatus("Opening file picker...", config.getTheme().primary());
        CompletableFuture.runAsync(() -> {
            try {
                String picked = TinyFileDialogs.tinyfd_openFileDialog(
                    "Select Fabric 1.21.11 Mod JAR",
                    engine.getHotModsDir().toString(),
                    null,
                    "Minecraft Mod JAR (*.jar)",
                    false
                );
                if (picked != null && !picked.isBlank() && this.client != null) {
                    Path jarPath = Path.of(picked);
                    this.client.execute(() -> {
                        RuntimeModEngine.InjectionResult res = engine.importJar(jarPath, toHotMods, config.isAutoInjectOnInstall());
                        refreshLocalLists();
                        setStatus(res.message(), res.success()
                            ? ((res.restartRequired() || res.worldReloadRecommended()) ? COL_WARN : COL_SUCCESS)
                            : COL_DANGER);
                    });
                }
            } catch (Throwable t) {
                if (this.client != null) {
                    this.client.execute(() -> setStatus("Drag & drop .jar files directly onto this window to import.", COL_WARN));
                }
            }
        });
    }

    @Override
    public void onFilesDropped(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        boolean toHot = (activeTab != Tab.STANDARD_MODS);
        int imported = 0;
        String lastMsg = "";
        for (Path p : paths) {
            if (p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                RuntimeModEngine.InjectionResult res = engine.importJar(p, toHot, config.isAutoInjectOnInstall());
                lastMsg = res.message();
                if (res.success()) {
                    imported++;
                }
            }
        }
        refreshLocalLists();
        if (imported == 1) {
            setStatus(lastMsg, COL_SUCCESS);
        } else if (imported > 1) {
            setStatus("Imported " + imported + " mod JAR(s).", COL_SUCCESS);
        } else {
            setStatus("Dropped file was not a .jar mod archive.", COL_WARN);
        }
    }

    @Override
    public boolean mouseClicked(Click click, boolean doubled) {
        if (click.buttonInfo().button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            double mx = click.x();
            double my = click.y();
            searchFocused = false;
            for (int i = hitActions.size() - 1; i >= 0; i--) {
                HitAction h = hitActions.get(i);
                if (h.contains(mx, my)) {
                    h.action().run();
                    return true;
                }
            }
        }
        return super.mouseClicked(click, doubled);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (activeTab == Tab.CONFIG_EDITOR && selectedConfigFile != null && mouseX > contentX + contentW / 3.0) {
            int maxCfgScroll = Math.max(0, configLines.size() * 14 - (listBottom - listTop - 36));
            configScroll = Math.max(0, Math.min(maxCfgScroll, configScroll - verticalAmount * 28.0));
            return true;
        }
        scrollOffset = Math.max(0, Math.min(maxScroll, scrollOffset - verticalAmount * 28.0));
        return true;
    }

    @Override
    public boolean keyPressed(KeyInput input) {
        int keyCode = input.key();

        if (capturingKeybind) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                capturingKeybind = false;
                setStatus("Keybind capture cancelled.", COL_TEXT_SECONDARY);
                return true;
            }
            InputUtil.Key newKey = InputUtil.Type.KEYSYM.createFromCode(keyCode);
            AetherLoaderClient.getOpenGuiKey().setBoundKey(newKey);
            KeyBinding.updateKeysByCode();
            if (this.client != null && this.client.options != null) {
                this.client.options.write();
            }
            capturingKeybind = false;
            setStatus("Rebound ModSwitcher GUI key to " + newKey.getLocalizedText().getString() + ".", COL_SUCCESS);
            return true;
        }

        if (activeTab == Tab.CONFIG_EDITOR && configEditLine >= 0 && configEditLine < configLines.size()) {
            if (keyCode == GLFW.GLFW_KEY_BACKSPACE) {
                String cur = configLines.get(configEditLine);
                if (!cur.isEmpty()) {
                    configLines.set(configEditLine, cur.substring(0, cur.length() - 1));
                    configDirty = true;
                }
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                configLines.add(configEditLine + 1, "");
                configEditLine++;
                configDirty = true;
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                configEditLine = -1;
                return true;
            }
        }

        if (searchFocused) {
            if (keyCode == GLFW.GLFW_KEY_BACKSPACE && !searchQuery.isEmpty()) {
                searchQuery = searchQuery.substring(0, searchQuery.length() - 1);
                scrollOffset = 0;
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                if (activeTab == Tab.MODRINTH) {
                    triggerModrinthSearch();
                }
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                searchFocused = false;
                return true;
            }
        }

        return super.keyPressed(input);
    }

    @Override
    public boolean charTyped(CharInput input) {
        if (!input.isValidChar()) {
            return false;
        }
        String ch = input.asString();
        if (activeTab == Tab.CONFIG_EDITOR && configEditLine >= 0 && configEditLine < configLines.size()) {
            configLines.set(configEditLine, configLines.get(configEditLine) + ch);
            configDirty = true;
            return true;
        }
        if (searchFocused) {
            searchQuery += ch;
            scrollOffset = 0;
            return true;
        }
        return super.charTyped(input);
    }

    @Override
    public void close() {
        if (this.client != null) {
            this.client.setScreen(parent);
        }
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private String trimToWidth(String text, int maxW) {
        if (text == null) {
            return "";
        }
        if (this.textRenderer.getWidth(text) <= maxW) {
            return text;
        }
        String trimmed = this.textRenderer.trimToWidth(text, Math.max(10, maxW - 10));
        return trimmed + "...";
    }

    private static boolean isInside(int mx, int my, int x, int y, int w, int h) {
        return mx >= x && mx <= x + w && my >= y && my <= y + h;
    }
}
