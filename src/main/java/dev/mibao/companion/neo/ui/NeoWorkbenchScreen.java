package dev.mibao.companion.neo.ui;

import dev.mibao.companion.neo.contract.NeoCapabilityRegistry;
import dev.mibao.companion.neo.contract.NeoSettingsPort;
import dev.mibao.companion.neo.contract.WorkJournalPort;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * G4Neon Studio Command Deck for NeoForge 1.21.1: unified 8-tab Ledger & 7-tab Settings workbench
 * backed solely by {@link NeoSettingsPort}, {@link WorkJournalPort}, and {@link
 * NeoCapabilityRegistry}.
 */
public final class NeoWorkbenchScreen extends Screen
    implements dev.mibao.companion.Panel.ManagedScreen {
  public record SegmentOption(String label, boolean selected, Runnable action) {}

  public record BadgeItem(String text, int color) {}

  public record OnlinePlayer(UUID uuid, String name) {}

  /** Optional host callbacks supplied by Foundation during Wave 1 integration. */
  public interface WorkbenchHost {
    default String buildId() {
      return "atm10-neoforge-1.21.1";
    }

    default String worldScope() {
      return "";
    }

    default String harnessSummary() {
      return "";
    }

    default boolean watchActive() {
      return false;
    }

    default void toggleWatch() {}

    default boolean submitCommand(String text) {
      return false;
    }

    default void openPersonaFolder() {}

    WorkbenchHost NOOP = new WorkbenchHost() {};
  }

  private record DrawLine(String text, int x, int y, int color) {}

  private record DrawCard(
      int x, int y, int w, int h, String title, String badge, int badgeColor, boolean alert) {}

  private record DrawBadge(String text, int x, int y, int color) {}

  private record DrawKeycap(String action, String key, int x, int y, int w) {}

  private record ScrollWidget(AbstractWidget widget, int baseY) {}

  public static final String[] SETTINGS_NAV = {
    "模型与配置档", "接入与唤醒", "角色与人设", "权限与安全", "输入与感知", "外观与显示", "数据与维护"
  };
  public static final String[] LEDGER_NAV = {
    "当前任务", "基地与库存", "技能与知识", "蓝图与建造", "历史与回滚", "空间与地图", "跟随与陪同", "记忆与对话"
  };

  private final NeoSettingsPort settingsPort;
  private final WorkJournalPort journalPort;
  private final NeoCapabilityRegistry capabilityRegistry;
  private final WorkbenchHost host;
  private final Screen previous;
  private final NeoDraftStore draftStore = new NeoDraftStore();
  private final NeoSettingsViews settingsViews = new NeoSettingsViews(this);
  private final NeoMemoryView memoryView = new NeoMemoryView(this);

  private boolean settings;
  private int page, scroll, y, maxY;
  private NeoDeskLayout box;
  private int winX, winY, winW, winH, headerBottom, viewLeft, viewRight;

  private String command = "";
  private String status = "";
  private String settingsSearch = "";
  private String lastFingerprint = "";
  private NeoDeskEditBox searchBox;
  private int section = -1;
  private int parentScroll;
  private int ticks;
  private boolean draggingScrollbar;
  private int dragStartMouseY;
  private int dragStartScroll;

  private final Map<String, EditBox> fields = new LinkedHashMap<>();
  private final Map<String, NeoDeskMultiLineBox> multiFields = new LinkedHashMap<>();
  private final Map<String, Integer> scrolls = new HashMap<>();
  private final List<DrawLine> lines = new ArrayList<>();
  private final List<DrawCard> cards = new ArrayList<>();
  private final List<DrawBadge> badges = new ArrayList<>();
  private final List<DrawKeycap> keycaps = new ArrayList<>();
  private final List<AbstractWidget> chromeWidgets = new ArrayList<>();
  private final List<ScrollWidget> contentWidgets = new ArrayList<>();

  public NeoWorkbenchScreen(
      NeoSettingsPort settingsPort,
      WorkJournalPort journalPort,
      NeoCapabilityRegistry capabilityRegistry) {
    this(settingsPort, journalPort, capabilityRegistry, WorkbenchHost.NOOP, null);
  }

  public NeoWorkbenchScreen(
      NeoSettingsPort settingsPort,
      WorkJournalPort journalPort,
      NeoCapabilityRegistry capabilityRegistry,
      WorkbenchHost host) {
    this(settingsPort, journalPort, capabilityRegistry, host, null);
  }

  public NeoWorkbenchScreen(
      NeoSettingsPort settingsPort,
      WorkJournalPort journalPort,
      NeoCapabilityRegistry capabilityRegistry,
      WorkbenchHost host,
      Screen previous) {
    super(Component.literal("后勤伙伴 G4Neon · 工作台"));
    this.settingsPort = Objects.requireNonNull(settingsPort, "settingsPort");
    this.journalPort = journalPort;
    this.capabilityRegistry =
        capabilityRegistry == null ? new NeoCapabilityRegistry() : capabilityRegistry;
    this.host = host == null ? WorkbenchHost.NOOP : host;
    this.previous = previous;
  }

  NeoSettingsPort settingsPort() {
    return settingsPort;
  }

  WorkJournalPort journalPort() {
    return journalPort;
  }

  NeoCapabilityRegistry capabilityRegistry() {
    return capabilityRegistry;
  }

  WorkbenchHost host() {
    return host;
  }

  NeoDraftStore draftStore() {
    return draftStore;
  }

  NeoUiTheme theme() {
    return NeoUiTheme.of(settingsPort.snapshot().theme());
  }

  String settingsQuery() {
    return settingsSearch;
  }

  void clearSettingsQuery() {
    settingsSearch = "";
    draftStore.remove("settings/search");
    if (searchBox != null && !searchBox.getValue().isEmpty()) searchBox.setValue("");
    scroll = 0;
    rebuild();
  }

  void clearSettingsQueryOnly() {
    settingsSearch = "";
    draftStore.remove("settings/search");
    if (searchBox != null && !searchBox.getValue().isEmpty()) searchBox.setValue("");
  }

  void setStatus(String s) {
    status = s == null ? "" : s;
  }

  void openNotice(String content) {
    minecraft.gui.setScreen(new NeoNoticeScreen(this, content, this::theme));
  }

  boolean hasDraftPrefix(String prefix) {
    return draftStore.hasPrefix(prefix);
  }

  boolean hasDraftKey(String key) {
    return draftStore.hasKey(key);
  }

  void resetScroll() {
    scroll = 0;
  }

  String value(String key, String fallback) {
    return draftStore.value(key, fallback);
  }

  void clearDrafts(String prefix) {
    draftStore.clearPrefix(prefix);
  }

  List<OnlinePlayer> onlinePlayers() {
    var mc = Minecraft.getInstance();
    var conn = mc.getConnection();
    if (conn == null || mc.player == null) return List.of();
    return conn.getOnlinePlayers().stream()
        .filter(p -> !p.getProfile().id().equals(mc.player.getUUID()))
        .sorted(Comparator.comparing(p -> p.getProfile().name()))
        .map(p -> new OnlinePlayer(p.getProfile().id(), p.getProfile().name()))
        .toList();
  }

  @Override
  protected void init() {
    try {
      rebuild();
    } catch (RuntimeException e) {
      fallbackRebuild(e);
    }
  }

  private void fallbackRebuild(RuntimeException e) {
    section = -1;
    scroll = 0;
    status = NeoUiText.clean("页面数据异常，已返回列表：" + e.getMessage(), 180);
    rebuild();
  }

  private void computeGeometry() {
    int marginX = width >= 620 ? 18 : 0;
    int marginY = height >= 360 ? 12 : 0;
    winX = marginX;
    winY = marginY;
    winW = Math.max(300, width - marginX * 2);
    winH = Math.max(200, height - marginY * 2);
    NeoDeskLayout base = NeoDeskLayout.of(winW, winH);
    int navW = Math.min(132, Math.max(base.nav(), width >= 680 ? 128 : base.nav()));
    int padLeft = winX + navW + 14;
    int padRight = winX + winW - 18;
    int contentW = Math.max(160, padRight - padLeft);
    headerBottom = winY + 52;
    int bottom = winY + winH - 26;
    box = new NeoDeskLayout(navW, padLeft, contentW, headerBottom + 8, bottom);
    viewLeft = box.left() - 2;
    viewRight = box.left() + box.width() + 2;
  }

  private <T extends AbstractWidget> T addChrome(T widget) {
    chromeWidgets.add(widget);
    return addRenderableWidget(widget);
  }

  private <T extends AbstractWidget> T addContent(T widget, int baseY) {
    if (widget instanceof NeoDeskButton db) db.clip(box.top(), box.bottom());
    if (widget instanceof NeoDeskEditBox de) de.clip(box.top(), box.bottom());
    if (widget instanceof NeoDeskMultiLineBox dm) dm.clip(box.top(), box.bottom());
    contentWidgets.add(new ScrollWidget(widget, baseY));
    int py = baseY - scroll;
    widget.setY(py);
    widget.visible = py + widget.getHeight() >= box.top() && py <= box.bottom();
    return addRenderableWidget(widget);
  }

  private void repositionContentWidgets() {
    for (var sw : contentWidgets) {
      int py = sw.baseY() - scroll;
      sw.widget().setY(py);
      sw.widget().visible = py + sw.widget().getHeight() >= box.top() && py <= box.bottom();
    }
  }

  private int maxScroll() {
    return Math.max(0, maxY - box.bottom() + 8);
  }

  // --- Layout DSL ---

  void card(String title, String badge, int badgeColor, Runnable body) {
    renderCardBox(title, badge, badgeColor, false, body);
  }

  void alertCard(String title, String badge, int badgeColor, Runnable body) {
    renderCardBox(title, badge, badgeColor, true, body);
  }

  private void renderCardBox(
      String title, String badge, int badgeColor, boolean alert, Runnable body) {
    int cardX = box.left();
    int cardW = box.width();
    int startY = y;
    boolean hasHeader = title != null && !title.isEmpty();
    y += hasHeader ? 24 : 8;
    NeoDeskLayout saved = box;
    box =
        new NeoDeskLayout(
            saved.nav(), cardX + 8, Math.max(120, cardW - 16), saved.top(), saved.bottom());
    body.run();
    box = saved;
    y += 6;
    int cardH = Math.max(24, y - startY);
    cards.add(
        new DrawCard(
            cardX,
            startY,
            cardW,
            cardH,
            title == null ? "" : title,
            badge == null ? "" : badge,
            badgeColor,
            alert));
    y += 8;
    maxY = Math.max(maxY, y);
  }

  void text(String s) {
    coloredText(s, theme().text());
  }

  void mutedText(String s) {
    coloredText(s, theme().textSecondary());
  }

  void coloredText(String s, int color) {
    if (s == null || s.isEmpty()) return;
    for (var line : font.split(Component.literal(s), Math.max(40, box.width() - 6))) {
      lines.add(new DrawLine(lineText(line), box.left() + 3, y, color));
      y += 11;
    }
    y += 4;
    maxY = Math.max(maxY, y);
  }

  private static String lineText(FormattedCharSequence line) {
    var s = new StringBuilder();
    line.accept(
        (i, style, cp) -> {
          s.appendCodePoint(cp);
          return true;
        });
    return s.toString();
  }

  NeoDeskButton button(String label, Runnable run) {
    return makeButton(label, NeoDeskButton.Variant.DEFAULT, run);
  }

  NeoDeskButton primaryButton(String label, Runnable run) {
    return makeButton(label, NeoDeskButton.Variant.PRIMARY, run);
  }

  NeoDeskButton dangerButton(String label, Runnable run) {
    return makeButton(label, NeoDeskButton.Variant.DANGER, run);
  }

  private NeoDeskButton makeButton(String label, NeoDeskButton.Variant variant, Runnable run) {
    var b =
        new NeoDeskButton(label, box.left(), y - scroll, box.width(), 22, () -> safe(run), this::theme)
            .variant(variant);
    addContent(b, y);
    y += 26;
    maxY = Math.max(maxY, y);
    return b;
  }

  void row(String a, Runnable ar, String b, Runnable br) {
    if (box.columns() == 1) {
      button(a, ar);
      button(b, br);
      return;
    }
    int cw = box.columnWidth();
    var aButton =
        new NeoDeskButton(a, box.left(), y - scroll, cw, 22, () -> safe(ar), this::theme);
    var bButton =
        new NeoDeskButton(
            b, box.left() + cw + 8, y - scroll, cw, 22, () -> safe(br), this::theme);
    addContent(aButton, y);
    addContent(bButton, y);
    y += 26;
    maxY = Math.max(maxY, y);
  }

  void toggleRow(
      String label,
      BooleanSupplier get,
      Consumer<Boolean> set,
      boolean danger,
      String badge,
      int badgeColor) {
    boolean on = get.getAsBoolean();
    var b =
        new NeoDeskButton(
                label,
                box.left(),
                y - scroll,
                box.width(),
                22,
                () ->
                    safe(
                        () -> {
                          set.accept(!get.getAsBoolean());
                          rebuild();
                        }),
                this::theme)
            .variant(NeoDeskButton.Variant.TOGGLE)
            .checked(on)
            .dangerTone(danger)
            .badge(badge, badgeColor);
    addContent(b, y);
    y += 26;
    maxY = Math.max(maxY, y);
  }

  void segmentRow(List<SegmentOption> options) {
    if (options.isEmpty()) return;
    int count = options.size();
    int gap = 4;
    int totalW = box.width();
    int segW = (totalW - gap * (count - 1)) / count;
    if (segW < 52 && count > 2) {
      int half = (count + 1) / 2;
      segmentRow(options.subList(0, half));
      segmentRow(options.subList(half, count));
      return;
    }
    int curX = box.left();
    for (int i = 0; i < count; i++) {
      var opt = options.get(i);
      int w = i == count - 1 ? (box.left() + totalW - curX) : segW;
      var seg =
          new NeoDeskButton(
                  opt.label(), curX, y - scroll, w, 20, () -> safe(opt.action()), this::theme)
              .variant(NeoDeskButton.Variant.SEGMENT);
      seg.selected = opt.selected();
      addContent(seg, y);
      curX += w + gap;
    }
    y += 24;
    maxY = Math.max(maxY, y);
  }

  void swatchRow(List<String> themeIds) {
    int cols = box.width() >= 280 ? 2 : 1;
    int colW = cols == 2 ? (box.width() - 8) / 2 : box.width();
    String currentTheme = settingsPort.snapshot().theme();
    for (int i = 0; i < themeIds.size(); i += cols) {
      for (int c = 0; c < cols && i + c < themeIds.size(); c++) {
        String id = themeIds.get(i + c);
        int bx = box.left() + c * (colW + 8);
        var b =
            new NeoDeskButton(
                    id,
                    bx,
                    y - scroll,
                    colW,
                    34,
                    () ->
                        safe(
                            () -> {
                              settingsPort.update(s -> s.theme = id);
                              rebuild();
                            }),
                    this::theme)
                .swatch(id);
        b.selected = id.equals(currentTheme);
        addContent(b, y);
      }
      y += 38;
      maxY = Math.max(maxY, y);
    }
  }

  void badgeGrid(List<BadgeItem> items) {
    int curX = box.left();
    int rowH = 16;
    for (var item : items) {
      int w = NeoUiDraw.badgeWidth(font, item.text());
      if (curX > box.left() && curX + w > box.left() + box.width()) {
        curX = box.left();
        y += rowH;
      }
      badges.add(new DrawBadge(item.text(), curX, y, item.color()));
      curX += w + 4;
    }
    y += rowH + 2;
    maxY = Math.max(maxY, y);
  }

  void keybindRow(String actionLabel, String keyText) {
    keycaps.add(new DrawKeycap(actionLabel, keyText, box.left(), y, box.width()));
    y += 19;
    maxY = Math.max(maxY, y);
  }

  EditBox field(String key, String label, String value, Consumer<String> responder) {
    return flowField(key, label, value, "command".equals(key) ? 4000 : 512, responder);
  }

  EditBox flowField(String key, String label, String value, int max, Consumer<String> responder) {
    mutedText(label);
    int py = y - scroll;
    var e =
        new NeoDeskEditBox(
                font,
                box.left() + 2,
                py,
                box.width() - 4,
                20,
                Component.literal(label),
                this::theme)
            .placeholder(label);
    e.setMaxLength(max);
    e.setValue(draftStore.value(key, value));
    boolean isDirty = !Objects.equals(e.getValue(), value);
    draftStore.putDirty(key, e.getValue(), value);
    e.dirty(isDirty);
    e.setResponder(
        v -> {
          draftStore.putDirty(key, v, value);
          e.dirty(!Objects.equals(v, value));
          responder.accept(v);
        });
    responder.accept(e.getValue());
    fields.put(key, e);
    addContent(e, y);
    y += 25;
    maxY = Math.max(maxY, y);
    return e;
  }

  NeoDeskMultiLineBox multiLineField(
      String key, String label, String value, int max, int boxHeight, Consumer<String> responder) {
    mutedText(label);
    int py = y - scroll;
    var boxWidget =
        new NeoDeskMultiLineBox(
            font,
            box.left() + 2,
            py,
            box.width() - 4,
            boxHeight,
            Component.literal(label),
            Component.literal(label),
            this::theme);
    boxWidget.setCharacterLimit(max);
    String initial = draftStore.value(key, value);
    boxWidget.setValue(initial);
    boolean isDirty = !Objects.equals(boxWidget.getValue(), value);
    draftStore.putDirty(key, boxWidget.getValue(), value);
    boxWidget.dirty(isDirty);
    boxWidget.setValueListener(
        v -> {
          draftStore.putDirty(key, v, value);
          boxWidget.dirty(!Objects.equals(v, value));
          responder.accept(v);
        });
    responder.accept(boxWidget.getValue());
    multiFields.put(key, boxWidget);
    addContent(boxWidget, y);
    y += boxHeight + 6;
    maxY = Math.max(maxY, y);
    return boxWidget;
  }

  // --- Navigation & State ---

  private void safe(Runnable run) {
    try {
      run.run();
    } catch (Exception e) {
      status = NeoUiText.clean(e.getMessage(), 180);
      try {
        rebuild();
      } catch (RuntimeException again) {
        fallbackRebuild(again);
      }
    }
  }

  void go(boolean root, int target) {
    saveDrafts();
    scrolls.put(settings + ":" + page + ":" + section, scroll);
    settings = root;
    page = target;
    section = -1;
    scroll = scrolls.getOrDefault(settings + ":" + page + ":-1", 0);
    status = "";
    rebuild();
  }

  void saveDrafts() {
    var live = new HashMap<String, String>();
    fields.forEach((key, value) -> live.put(key, value.getValue()));
    multiFields.forEach((key, value) -> live.put(key, value.getValue()));
    draftStore.saveDrafts(live);
  }

  private void submitLocalCommand(String text) {
    if (text == null || text.isBlank()) {
      status = "请先填写任务";
      rebuild();
      return;
    }
    String trimmed = text.strip();
    command = "";
    draftStore.clearCommandOnSubmit();
    onClose();
    if (!host.submitCommand(trimmed)) {
      // Host may log or route locally when integrated in Wave 1.
    }
  }

  void rebuild() {
    clearWidgets();
    chromeWidgets.clear();
    contentWidgets.clear();
    lines.clear();
    cards.clear();
    badges.clear();
    keycaps.clear();
    fields.clear();
    multiFields.clear();

    computeGeometry();
    y = box.top();
    maxY = y;
    lastFingerprint = liveFingerprint();

    int navX = winX + 8;
    int navInner = box.nav() - 16;
    int half = (navInner - 4) / 2;
    var ledger =
        new NeoDeskButton("账本", navX, winY + 34, half, 20, () -> go(false, 0), this::theme)
            .variant(NeoDeskButton.Variant.SEGMENT);
    ledger.selected = !settings;
    addChrome(ledger);
    var cfg =
        new NeoDeskButton(
                "设置",
                navX + half + 4,
                winY + 34,
                navInner - half - 4,
                20,
                () -> go(true, 0),
                this::theme)
            .variant(NeoDeskButton.Variant.SEGMENT);
    cfg.selected = settings;
    addChrome(cfg);

    int navTop = winY + 64;
    if (settings && winH >= 240) {
      if (searchBox == null) {
        searchBox =
            new NeoDeskEditBox(
                    font,
                    navX + 1,
                    navTop,
                    navInner - 2,
                    18,
                    Component.literal("搜索设置项"),
                    this::theme)
                .placeholder("搜索设置...");
        searchBox.setMaxLength(64);
        searchBox.setResponder(
            v -> {
              if (!Objects.equals(settingsSearch, v)) {
                settingsSearch = v;
                scroll = 0;
                rebuild();
                setFocused(searchBox);
              }
            });
      } else {
        searchBox.setX(navX + 1);
        searchBox.setY(navTop);
        searchBox.setWidth(navInner - 2);
      }
      if (!searchBox.getValue().equals(settingsSearch)) searchBox.setValue(settingsSearch);
      fields.put("settings/search", searchBox);
      addChrome(searchBox);
      navTop += 24;
    }

    String[] nav = settings ? SETTINGS_NAV : LEDGER_NAV;
    int bottomBtnY = winY + winH - 28;
    int availNavH = Math.max(nav.length * 17, bottomBtnY - navTop - 4);
    int navStep = Math.min(25, availNavH / nav.length);
    int navItemH = Math.max(15, navStep - 3);
    for (int i = 0; i < nav.length; i++) {
      int target = i;
      var b =
          new NeoDeskButton(
                  nav[i],
                  navX,
                  navTop + i * navStep,
                  navInner,
                  navItemH,
                  () -> go(settings, target),
                  this::theme)
              .variant(NeoDeskButton.Variant.NAV);
      b.selected = page == i && (!settings || settingsSearch.isBlank());
      addChrome(b);
    }

    int themeBtnW = 28;
    int closeW = Math.max(28, navInner - themeBtnW - 4);
    String closeLabel = closeW >= 62 ? "返回游戏" : "返回";
    addChrome(
        new NeoDeskButton(closeLabel, navX, bottomBtnY, closeW, 20, this::onClose, this::theme)
            .variant(NeoDeskButton.Variant.DEFAULT));
    addChrome(
        new NeoDeskButton(
                theme().light() ? "暗" : "亮",
                navX + closeW + 4,
                bottomBtnY,
                navInner - closeW - 4,
                20,
                () ->
                    safe(
                        () -> {
                          String nextTheme = theme().toggledLightDarkId();
                          settingsPort.update(s -> s.theme = nextTheme);
                          rebuild();
                        }),
                this::theme)
            .variant(NeoDeskButton.Variant.SEGMENT));

    int curRight = winX + winW - 10;
    int stopW = box.width() >= 250 ? 64 : 68;
    boolean harnessOn = settingsPort.harnessEnabled();
    var quickBtn =
        new NeoDeskButton(
                harnessOn ? "紧急停止" : "启用 Harness",
                curRight - stopW,
                winY + 10,
                stopW,
                18,
                () ->
                    safe(
                        () -> {
                          if (settingsPort.harnessEnabled()) settingsPort.emergencyStop();
                          else settingsPort.toggleHarness();
                          rebuild();
                        }),
                this::theme)
            .variant(harnessOn ? NeoDeskButton.Variant.DANGER : NeoDeskButton.Variant.PRIMARY);
    addChrome(quickBtn);

    if (!status.isBlank()) {
      alertCard(
          "操作提示",
          "最新",
          theme().accent(),
          () -> {
            text(status);
            button(
                "清除提示",
                () -> {
                  status = "";
                  rebuild();
                });
          });
    }

    if (settings) {
      settingsViews.render(page);
    } else {
      switch (page) {
        case 0 -> home();
        case 1 -> worldAndInventory();
        case 2 -> skillsAndKnowledge();
        case 3 -> blueprintsAndBuild();
        case 4 -> historyAndRollback();
        case 5 -> spatialAndMap();
        case 6 -> followAndDuty();
        default -> memoryView.render();
      }
    }
    scroll = Math.min(scroll, maxScroll());
    repositionContentWidgets();
  }

  /** Streamlined Ledger Tab 0 (当前任务): no redundant quick-action cards duplicating rail/header. */
  private void home() {
    NeoUiTheme t = theme();
    NeoSettingsPort.SettingsSnapshot snap = settingsPort.snapshot();
    boolean harnessOn = settingsPort.harnessEnabled();
    String scope = host.worldScope();
    WorkJournalPort.WorkOrder active = journalPort == null ? null : journalPort.active(scope);
    long verifiedMods =
        capabilityRegistry.all().stream().filter(c -> c.available() && c.verified()).count();

    var telemetry = new ArrayList<BadgeItem>();
    telemetry.add(
        new BadgeItem(
            "HARNESS".equals(snap.driver()) ? "Harness 接入" : "API 模式",
            t.accent()));
    telemetry.add(
        new BadgeItem(
            harnessOn ? "Harness 在线" : "待命未启用",
            harnessOn ? t.success() : t.textMuted()));
    telemetry.add(
        new BadgeItem(
            "授权玩家 " + settingsPort.authorizedPlayers().size(),
            t.accentAlt()));
    telemetry.add(
        new BadgeItem(
            "M3 模组核验 " + verifiedMods + "/" + capabilityRegistry.all().size(),
            verifiedMods > 0 ? t.success() : t.warning()));

    card("实时态势遥测", harnessOn ? "已激活" : "待命", harnessOn ? t.success() : t.textMuted(), () -> badgeGrid(telemetry));

    card(
        "当前运行状态与工单",
        active == null ? "待命" : active.state(),
        active == null ? t.textMuted() : t.accent(),
        () -> {
          if (active == null) {
            text("当前世界暂无进行中的派工工单。");
            mutedText(
                host.harnessSummary().isBlank()
                    ? "可通过下方本地派单或在聊天中 @ 伙伴下达任务。"
                    : host.harnessSummary());
          } else {
            var prog = journalPort.progressOf(active);
            text("工单 · " + active.workId() + " (" + active.senderName() + ")");
            mutedText(NeoUiText.clean(active.text(), 180));
            if (prog != null && (prog.target() > 0 || prog.verifiedDelivered() > 0)) {
              coloredText(
                  "核实进度 · "
                      + prog.verifiedDelivered()
                      + "/"
                      + prog.target()
                      + (prog.uncertain() ? "（待核实）" : ""),
                  t.accent());
            }
          }
        });

    card(
        "本地派单（仅本地，不发公屏）",
        "",
        0,
        () -> {
          field("command", "输入任务指令或口令", command, v -> command = v);
          row(
              "发送任务",
              () -> submitLocalCommand(command),
              "记忆与对话账本",
              () -> go(false, 7));
        });

    card(
        "运行控制",
        harnessOn ? "接管就绪" : "人工控制",
        harnessOn ? t.success() : t.textMuted(),
        () ->
            row(
                host.watchActive() ? "退出脱手观看" : "脱手观看 · 5 秒",
                () -> {
                  host.toggleWatch();
                  rebuild();
                },
                "角色与人设工坊",
                () -> go(true, 2)));
  }

  private void worldAndInventory() {
    NeoUiTheme t = theme();
    List<WorkJournalPort.WorkOrder> orders =
        journalPort == null ? List.of() : journalPort.list(host.worldScope(), "", "", 0, 12);
    card(
        "基地与库存核实摘要",
        orders.size() + " 笔工单",
        t.accent(),
        () -> {
          mutedText("NeoForge 1.21.1 储物回执严格绑定服务端容器同步槽位，未打开的容器按未知处理。");
          if (orders.isEmpty()) {
            mutedText("当前世界暂无库存/搬运工单记录。");
          } else {
            for (var o : orders) {
              var p = journalPort.progressOf(o);
              text(
                  o.workId()
                      + " · "
                      + o.targetItem()
                      + " ("
                      + (p != null ? p.verifiedDelivered() : o.deliveredCount())
                      + "/"
                      + (p != null ? p.target() : o.targetCount())
                      + ") ["
                      + o.state()
                      + "]");
            }
          }
        });
  }

  private void skillsAndKnowledge() {
    NeoUiTheme t = theme();
    var jei = capabilityRegistry.get("jei");
    card(
        "技能与配方知识状态",
        jei != null && jei.verified() ? "JEI 已核验" : "待 M3 核验",
        jei != null && jei.verified() ? t.success() : t.warning(),
        () -> {
          mutedText("JEI 集成状态：" + (jei == null ? "未登记" : jei.detail()));
          button("前往「模组能力状态」查看详情", () -> go(false, 7));
        });
  }

  private void blueprintsAndBuild() {
    NeoUiTheme t = theme();
    card(
        "蓝图与建造（M3 扩展项）",
        "待适配",
        t.warning(),
        () -> {
          mutedText("1.21.1 DataComponents 与客户端建造回执正在按阶段核验，未核验前不提供自动施工入口。");
          button("查看记忆与模组能力状态", () -> go(false, 7));
        });
  }

  private void historyAndRollback() {
    NeoUiTheme t = theme();
    List<WorkJournalPort.WorkOrder> orders =
        journalPort == null ? List.of() : journalPort.list(host.worldScope(), "", "", 0, 20);
    var terminal = orders.stream().filter(o -> WorkJournalPort.isTerminal(o.state())).toList();
    card(
        "任务与交付历史",
        terminal.size() + " 条已结案",
        t.accent(),
        () -> {
          if (terminal.isEmpty()) {
            mutedText("当前世界暂无已结案工单。");
          } else {
            for (var o : terminal) {
              text(o.workId() + " · [" + o.state() + "] · " + NeoUiText.clean(o.text(), 100));
            }
          }
          button("前往「记忆与对话」查看完整记录", () -> go(false, 7));
        });
  }

  private void spatialAndMap() {
    NeoUiTheme t = theme();
    var baritone = capabilityRegistry.get("baritone");
    card(
        "空间与寻路状态",
        baritone != null && baritone.verified() ? "已核验" : "待核验",
        baritone != null && baritone.verified() ? t.success() : t.warning(),
        () -> {
          mutedText("Baritone 寻路引擎：" + (baritone == null ? "未登记" : baritone.detail()));
          button("查看全部 M3 模组能力状态", () -> go(false, 7));
        });
  }

  private void followAndDuty() {
    NeoUiTheme t = theme();
    card(
        "跟随与多人授权概览",
        settingsPort.authorizedPlayers().size() + " 位授权",
        t.accent(),
        () -> {
          mutedText("前往设置「权限与安全」可在线授权或撤销其他玩家的 @ 触发权限。");
          button("管理在线玩家 @ 权限", () -> go(true, 3));
        });
  }

  // --- Rendering & Input ---

  @Override
  public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float partial) {}

  @Override
  public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
    NeoUiTheme t = theme();
    NeoSettingsPort.SettingsSnapshot snap = settingsPort.snapshot();
    String botName = snap.name() == null || snap.name().isBlank() ? "小勤" : snap.name();

    g.fill(0, 0, width, height, t.backdrop());
    NeoUiDraw.fillRounded(g, winX, winY, winW, winH, t.windowBg(), t.border());
    NeoUiDraw.fillAuroraBar(g, winX + 1, winY + 1, winW - 2, 2, t);

    g.fill(winX + 1, winY + 3, winX + box.nav(), winY + winH - 1, t.railBg());
    g.fill(winX + box.nav(), winY + 3, winX + box.nav() + 1, winY + winH - 1, t.border());

    g.text(
        font,
        font.plainSubstrByWidth(botName, box.nav() - 16),
        winX + 10,
        winY + 10,
        t.text(),
        false);
    g.text(
        font,
        font.plainSubstrByWidth(host.buildId(), box.nav() - 16),
        winX + 10,
        winY + 21,
        t.accent(),
        false);

    g.fill(winX + box.nav() + 1, winY + 3, winX + winW - 1, headerBottom, t.headerBg());
    g.fill(winX + box.nav() + 1, headerBottom, winX + winW - 1, headerBottom + 1, t.border());

    String[] navTitles = settings ? SETTINGS_NAV : LEDGER_NAV;
    String navTitle = navTitles[Math.max(0, Math.min(page, navTitles.length - 1))];
    String crumb =
        settings && !settingsSearch.isBlank()
            ? "设置 / 搜索：" + settingsSearch
            : (settings ? "设置" : "账本") + " / " + navTitle;
    g.text(
        font,
        font.plainSubstrByWidth(crumb, Math.max(40, box.width() - 80)),
        box.left(),
        winY + 14,
        t.text(),
        false);
    String subStatus =
        (settingsPort.harnessEnabled() ? "Harness 已开启" : "人工控制")
            + " · "
            + ("HARNESS".equals(snap.driver()) ? "Harness MCP" : "API 模式");
    g.text(
        font,
        font.plainSubstrByWidth(subStatus, Math.max(40, box.width() - 6)),
        box.left(),
        winY + 34,
        t.textSecondary(),
        false);

    for (var cw : chromeWidgets) cw.extractRenderState(g, mx, my, delta);

    boolean mouseInView =
        mx >= viewLeft && mx <= viewRight && my >= box.top() && my <= box.bottom();
    int contentMx = mouseInView ? mx : -9999;
    int contentMy = mouseInView ? my : -9999;

    g.enableScissor(viewLeft, box.top(), viewRight, box.bottom());

    for (var c : cards) {
      int cy = c.y() - scroll;
      if (cy + c.h() < box.top() || cy > box.bottom()) continue;
      if (c.alert()) {
        NeoUiDraw.fillRounded(
            g,
            c.x(),
            cy,
            c.w(),
            c.h(),
            NeoUiTheme.withAlpha(c.badgeColor() == 0 ? t.warning() : c.badgeColor(), t.light() ? 22 : 24),
            c.badgeColor() == 0 ? t.warning() : c.badgeColor());
      } else {
        NeoUiDraw.fillCard(g, c.x(), cy, c.w(), c.h(), t);
      }
      if (!c.title().isEmpty()) {
        g.fill(c.x() + 1, cy + 4, c.x() + 3, cy + 14, c.alert() ? t.warning() : t.accent());
        int rightReserve = 12;
        if (!c.badge().isEmpty()) {
          int bw = NeoUiDraw.badgeWidth(font, c.badge());
          int bc = c.badgeColor() == 0 ? t.accent() : c.badgeColor();
          NeoUiDraw.drawBadge(
              g,
              font,
              c.x() + c.w() - bw - 8,
              cy + 4,
              c.badge(),
              bc,
              NeoUiTheme.withAlpha(bc, 30),
              NeoUiTheme.withAlpha(bc, 110));
          rightReserve += bw + 8;
        }
        g.text(
            font,
            font.plainSubstrByWidth(c.title(), Math.max(20, c.w() - rightReserve - 10)),
            c.x() + 8,
            cy + 6,
            t.text(),
            false);
        g.fill(
            c.x() + 6,
            cy + 19,
            c.x() + c.w() - 6,
            cy + 20,
            NeoUiTheme.withAlpha(t.border(), 140));
      }
    }

    for (var l : lines) {
      int ly = l.y() - scroll;
      if (ly + 11 >= box.top() && ly <= box.bottom()) {
        g.text(font, l.text(), l.x(), ly, l.color(), false);
      }
    }
    for (var b : badges) {
      int by = b.y() - scroll;
      if (by + 13 >= box.top() && by <= box.bottom()) {
        NeoUiDraw.drawBadge(
            g,
            font,
            b.x(),
            by,
            b.text(),
            b.color(),
            NeoUiTheme.withAlpha(b.color(), 28),
            NeoUiTheme.withAlpha(b.color(), 100));
      }
    }
    for (var k : keycaps) {
      int ky = k.y() - scroll;
      if (ky + 16 >= box.top() && ky <= box.bottom()) {
        int kw = NeoUiDraw.drawKeycap(g, font, k.x() + 2, ky, k.key(), t);
        g.text(
            font,
            font.plainSubstrByWidth(k.action(), Math.max(20, k.w() - kw - 12)),
            k.x() + kw + 10,
            ky + 3,
            t.text(),
            false);
      }
    }

    for (var sw : contentWidgets) {
      if (sw.widget().visible) sw.widget().extractRenderState(g, contentMx, contentMy, delta);
    }

    g.disableScissor();

    int ms = maxScroll();
    int sbX = winX + winW - 9;
    boolean sbHovered =
        mx >= sbX - 4 && mx <= sbX + 8 && my >= box.top() && my <= box.bottom();
    NeoUiDraw.drawScrollbar(
        g,
        sbX,
        box.top(),
        box.bottom() - box.top(),
        scroll,
        ms,
        box.bottom() - box.top(),
        draggingScrollbar || sbHovered,
        t);

    g.fill(winX + box.nav() + 1, winY + winH - 23, winX + winW - 1, winY + winH - 22, t.border());
    String footerText =
        host.buildId()
            + (ms > 0 ? " · 滚轮或右侧滚动条查看更多" : " · 本地工作台")
            + (draftStore.hasDirty() ? " · 存在未保存输入草稿" : "");
    g.text(
        font,
        font.plainSubstrByWidth(footerText, box.width()),
        box.left(),
        winY + winH - 16,
        t.textMuted(),
        false);
  }

  private String liveFingerprint() {
    var snap = settingsPort.snapshot();
    var active = journalPort == null ? null : journalPort.active(host.worldScope());
    return settingsPort.harnessEnabled()
        + "|"
        + snap.theme()
        + "|"
        + snap.driver()
        + "|"
        + settingsPort.authorizedPlayers().size()
        + "|"
        + (active == null ? "" : active.workId() + ":" + active.state() + ":" + active.deliveredCount());
  }

  @Override
  public void tick() {
    super.tick();
    for (var dm : multiFields.values()) dm.tick();
    if (++ticks % 10 == 0
        && !(getFocused() instanceof EditBox)
        && !(getFocused() instanceof NeoDeskMultiLineBox)
        && section < 0
        && ((!settings && (page == 0 || page == 7)) || (settings && page == 2))) {
      String now = liveFingerprint();
      if (!now.equals(lastFingerprint)) {
        saveDrafts();
        rebuild();
      }
    }
  }

  @Override
  public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean isDoubleClick) {
    double mx = event.x(), my = event.y();
    int button = event.button();
    int sbX = winX + winW - 9;
    if (button == 0
        && maxScroll() > 0
        && mx >= sbX - 6
        && mx <= sbX + 10
        && my >= box.top()
        && my <= box.bottom()) {
      draggingScrollbar = true;
      dragStartMouseY = (int) my;
      dragStartScroll = scroll;
      setDragging(true);
      return true;
    }
    for (int i = chromeWidgets.size() - 1; i >= 0; i--) {
      var cw = chromeWidgets.get(i);
      if (cw.mouseClicked(event, isDoubleClick)) {
        setFocused(cw);
        if (button == 0) setDragging(true);
        return true;
      }
    }
    if (mx >= viewLeft && mx <= viewRight && my >= box.top() && my <= box.bottom()) {
      for (int i = contentWidgets.size() - 1; i >= 0; i--) {
        var sw = contentWidgets.get(i).widget();
        if (sw.visible && sw.mouseClicked(event, isDoubleClick)) {
          setFocused(sw);
          if (button == 0) setDragging(true);
          return true;
        }
      }
    }
    setFocused(null);
    return false;
  }

  @Override
  public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent event, double dx, double dy) {
    double my = event.y();
    int button = event.button();
    if (draggingScrollbar && button == 0) {
      int ms = maxScroll();
      int viewH = Math.max(1, box.bottom() - box.top());
      int thumbH =
          Math.max(22, Math.min(viewH, (int) ((long) viewH * viewH / Math.max(1L, viewH + ms))));
      int travel = Math.max(1, viewH - thumbH);
      int deltaY = (int) my - dragStartMouseY;
      scroll = NeoUiTheme.bounded(dragStartScroll + (int) ((long) deltaY * ms / travel), 0, ms);
      repositionContentWidgets();
      return true;
    }
    return super.mouseDragged(event, dx, dy);
  }

  @Override
  public boolean mouseReleased(net.minecraft.client.input.MouseButtonEvent event) {
    int button = event.button();
    if (button == 0) setDragging(false);
    if (button == 0 && draggingScrollbar) {
      draggingScrollbar = false;
      return true;
    }
    return super.mouseReleased(event);
  }

  @Override
  public boolean mouseScrolled(double mx, double my, double scrollX, double scrollY) {
    for (var dm : multiFields.values()) {
      if (dm.tryScrollInside(mx, my, scrollX, scrollY)) return true;
    }
    if (mx >= winX + box.nav()) {
      int next = NeoUiTheme.bounded(scroll - (int) (scrollY * 28), 0, maxScroll());
      if (next != scroll) {
        scroll = next;
        repositionContentWidgets();
      }
      return true;
    }
    return super.mouseScrolled(mx, my, scrollX, scrollY);
  }

  @Override
  public void onClose() {
    saveDrafts();
    minecraft.gui.setScreen(previous);
  }

  @Override
  public boolean isPauseScreen() {
    return false;
  }
}
