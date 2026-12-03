import { invoke } from "@tauri-apps/api/core";
import {
  SearchEngine,
  formatHostForOmnibox,
  isHttpsUrl,
  resolveOmniboxInput,
} from "./url";

interface BrowserTab {
  id: string;
  url: string;
  title: string;
  canGoBack: boolean;
  canGoForward: boolean;
  isLoading: boolean;
  progress: number;
  desktopMode: boolean;
  error: string | null;
}

type NativeEvent =
  | {
      type: "tab_update";
      id: string;
      url?: string;
      title?: string;
      canGoBack?: boolean;
      canGoForward?: boolean;
      isLoading?: boolean;
      progress?: number;
    }
  | { type: "tab_progress"; id: string; progress: number }
  | { type: "tab_error"; id: string; url: string; message: string }
  | { type: "open_new_tab"; url: string }
  | { type: "insets"; top: number; bottom: number; ime: number }
  | { type: "back_pressed" }
  | { type: "data_cleared" };

declare global {
  interface Window {
    __onNativeBrowserEvent?: (rawJson: string) => void;
  }
}

const STORAGE_ENGINE_KEY = "nb_search_engine";
const STORAGE_HISTORY_KEY = "nb_recent_queries";

const QUICK_SHORTCUTS = [
  { label: "DuckDuckGo", badge: "D", url: "https://duckduckgo.com" },
  { label: "Google", badge: "G", url: "https://www.google.com" },
  { label: "Wikipedia", badge: "W", url: "https://ru.wikipedia.org" },
  { label: "GitHub", badge: "GH", url: "https://github.com" },
  { label: "Habr", badge: "H", url: "https://habr.com" },
  { label: "YouTube", badge: "YT", url: "https://m.youtube.com" },
];

const QUICK_TOKENS = ["https://", ".com", ".ru", ".org", ".dev", "/"];

let tabCounter = 1;
function nextTabId(): string {
  tabCounter += 1;
  return `tab-${Date.now()}-${tabCounter}`;
}

function loadEngine(): SearchEngine {
  const saved = localStorage.getItem(STORAGE_ENGINE_KEY);
  return saved === "google" ? "google" : "duckduckgo";
}

function loadHistory(): string[] {
  try {
    const raw = localStorage.getItem(STORAGE_HISTORY_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed.filter((x) => typeof x === "string") : [];
  } catch {
    return [];
  }
}

function saveHistory(items: string[]): void {
  localStorage.setItem(STORAGE_HISTORY_KEY, JSON.stringify(items.slice(0, 8)));
}

function escapeHtml(value: string): string {
  return value
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

const ICONS = {
  back: `<svg class="icon" viewBox="0 0 24 24"><path d="M15 18l-6-6 6-6"/></svg>`,
  forward: `<svg class="icon" viewBox="0 0 24 24"><path d="M9 18l6-6-6-6"/></svg>`,
  reload: `<svg class="icon" viewBox="0 0 24 24"><path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/></svg>`,
  stop: `<svg class="icon" viewBox="0 0 24 24"><path d="M18 6L6 18M6 6l12 12"/></svg>`,
  menu: `<svg class="icon" viewBox="0 0 24 24"><circle cx="12" cy="5" r="1.5" fill="currentColor" stroke="none"/><circle cx="12" cy="12" r="1.5" fill="currentColor" stroke="none"/><circle cx="12" cy="19" r="1.5" fill="currentColor" stroke="none"/></svg>`,
  lock: `<svg class="icon" style="width:16px;height:16px" viewBox="0 0 24 24"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg>`,
  search: `<svg class="icon" style="width:16px;height:16px" viewBox="0 0 24 24"><circle cx="11" cy="11" r="7"/><path d="M20 20l-3.5-3.5"/></svg>`,
  globe: `<svg class="icon" style="width:16px;height:16px" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3a14 14 0 0 1 0 18M12 3a14 14 0 0 0 0 18"/></svg>`,
  arrowRight: `<svg class="icon" style="width:16px;height:16px" viewBox="0 0 24 24"><path d="M5 12h14M13 6l6 6-6 6"/></svg>`,
  plus: `<svg class="icon" style="width:18px;height:18px" viewBox="0 0 24 24"><path d="M12 5v14M5 12h14"/></svg>`,
  compass: `<svg class="icon" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><polygon points="15.5 8.5 13.5 13.5 8.5 15.5 10.5 10.5 15.5 8.5" fill="currentColor" stroke="none"/></svg>`,
  home: `<svg class="icon" style="width:18px;height:18px" viewBox="0 0 24 24"><path d="M3 10.5L12 3l9 7.5V20a1 1 0 0 1-1 1h-5v-6h-6v6H4a1 1 0 0 1-1-1z"/></svg>`,
  copy: `<svg class="icon" style="width:18px;height:18px" viewBox="0 0 24 24"><rect x="9" y="9" width="11" height="11" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>`,
  desktop: `<svg class="icon" style="width:18px;height:18px" viewBox="0 0 24 24"><rect x="2" y="4" width="20" height="14" rx="2"/><path d="M8 21h8M12 18v3"/></svg>`,
  trash: `<svg class="icon" style="width:18px;height:18px" viewBox="0 0 24 24"><path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6"/></svg>`,
};

class BrowserApp {
  private tabs: BrowserTab[] = [];
  private activeTabId = "";
  private searchEngine: SearchEngine = loadEngine();
  private recentQueries: string[] = loadHistory();

  private isOmniboxFocused = false;
  private omniboxDraft = "";
  private isTabSwitcherOpen = false;
  private isMenuOpen = false;
  private toastTimer: number | null = null;
  private lastBarHeight = 116;

  private appEl!: HTMLElement;
  private stageEl!: HTMLElement;
  private dockEl!: HTMLElement;
  private toastEl!: HTMLElement;

  private omniboxInputEl!: HTMLInputElement;
  private omniboxRowEl!: HTMLElement;
  private omniboxStatusEl!: HTMLElement;
  private omniboxInlineBtnEl!: HTMLButtonElement;
  private progressFillEl!: HTMLElement;
  private backBtnEl!: HTMLButtonElement;
  private forwardBtnEl!: HTMLButtonElement;
  private reloadBtnEl!: HTMLButtonElement;
  private tabsCountEl!: HTMLElement;

  async init(): Promise<void> {
    const root = document.getElementById("app");
    if (!root) return;
    this.appEl = root;

    this.mountStaticSkeleton();

    window.__onNativeBrowserEvent = (rawJson: string) => {
      try {
        const evt = JSON.parse(rawJson) as NativeEvent;
        this.handleNativeEvent(evt);
      } catch {
        // Ignore malformed native events
      }
    };

    const initialTab = this.createTabRecord("");
    this.tabs.push(initialTab);
    this.activeTabId = initialTab.id;

    await this.sendNative({
      action: "create_tab",
      id: initialTab.id,
      url: "",
      activate: true,
      desktopMode: false,
    });
    await this.sendNative({ action: "request_insets" });

    this.measureAndSyncUiState();
    this.render();
  }

  private mountStaticSkeleton(): void {
    this.appEl.innerHTML = `
      <div id="slot-stage"></div>
      <footer id="slot-dock" class="bottom-dock">
        <div class="progress-track"><div id="progress-fill" class="progress-fill"></div></div>
        <div id="omnibox-row" class="omnibox-row">
          <span id="omnibox-status" class="omnibox-status-icon">${ICONS.search}</span>
          <form id="omnibox-form" class="omnibox-form">
            <input
              id="omnibox-input"
              class="omnibox-input"
              type="text"
              inputmode="url"
              enterkeyhint="go"
              autocomplete="off"
              autocapitalize="off"
              spellcheck="false"
              placeholder="Поиск или введите адрес"
            />
          </form>
          <button id="omnibox-inline-btn" class="omnibox-inline-btn" type="button" aria-label="Действие"></button>
        </div>
        <div class="nav-actions-row">
          <button id="btn-back" class="nav-btn" type="button" aria-label="Назад">${ICONS.back}</button>
          <button id="btn-forward" class="nav-btn" type="button" aria-label="Вперед">${ICONS.forward}</button>
          <button id="btn-reload" class="nav-btn" type="button" aria-label="Обновить">${ICONS.reload}</button>
          <button id="btn-tabs" class="nav-btn" type="button" aria-label="Вкладки">
            <span id="tabs-count" class="tab-count-box">1</span>
          </button>
          <button id="btn-menu" class="nav-btn" type="button" aria-label="Меню">${ICONS.menu}</button>
        </div>
      </footer>
      <div id="toast" class="toast" hidden></div>
    `;

    this.stageEl = document.getElementById("slot-stage")!;
    this.dockEl = document.getElementById("slot-dock")!;
    this.toastEl = document.getElementById("toast")!;
    this.omniboxInputEl = document.getElementById("omnibox-input") as HTMLInputElement;
    this.omniboxRowEl = document.getElementById("omnibox-row")!;
    this.omniboxStatusEl = document.getElementById("omnibox-status")!;
    this.omniboxInlineBtnEl = document.getElementById("omnibox-inline-btn") as HTMLButtonElement;
    this.progressFillEl = document.getElementById("progress-fill")!;
    this.backBtnEl = document.getElementById("btn-back") as HTMLButtonElement;
    this.forwardBtnEl = document.getElementById("btn-forward") as HTMLButtonElement;
    this.reloadBtnEl = document.getElementById("btn-reload") as HTMLButtonElement;
    this.tabsCountEl = document.getElementById("tabs-count")!;

    const form = document.getElementById("omnibox-form") as HTMLFormElement;
    form.addEventListener("submit", (e) => {
      e.preventDefault();
      void this.submitOmnibox(this.omniboxInputEl.value);
    });

    this.omniboxInputEl.addEventListener("focus", () => {
      const tab = this.activeTab;
      this.isOmniboxFocused = true;
      this.isMenuOpen = false;
      this.isTabSwitcherOpen = false;
      this.omniboxDraft = tab?.url ?? "";
      this.omniboxInputEl.value = this.omniboxDraft;
      requestAnimationFrame(() => {
        this.omniboxInputEl.select();
      });
      this.syncNativeUiState();
      this.render();
    });

    this.omniboxInputEl.addEventListener("input", () => {
      this.omniboxDraft = this.omniboxInputEl.value;
      this.renderStage();
      this.renderDockState();
    });

    this.omniboxInputEl.addEventListener("blur", () => {
      window.setTimeout(() => {
        if (document.activeElement !== this.omniboxInputEl && this.isOmniboxFocused) {
          this.isOmniboxFocused = false;
          this.syncNativeUiState();
          this.render();
        }
      }, 140);
    });

    this.omniboxInlineBtnEl.addEventListener("click", () => {
      if (this.isOmniboxFocused) {
        if (this.omniboxInputEl.value.length > 0) {
          this.omniboxDraft = "";
          this.omniboxInputEl.value = "";
          this.omniboxInputEl.focus();
          this.renderStage();
          this.renderDockState();
        } else {
          this.omniboxInputEl.blur();
          this.isOmniboxFocused = false;
          this.syncNativeUiState();
          this.render();
        }
      } else {
        const tab = this.activeTab;
        if (!tab || !tab.url) {
          this.omniboxInputEl.focus();
        } else if (tab.isLoading) {
          void this.sendNative({ action: "stop_loading", id: tab.id });
        } else {
          void this.sendNative({ action: "reload", id: tab.id });
        }
      }
    });

    this.backBtnEl.addEventListener("click", () => {
      const tab = this.activeTab;
      if (!tab) return;
      if (tab.canGoBack) {
        void this.sendNative({ action: "go_back", id: tab.id });
      } else if (tab.url) {
        void this.navigateTabToHome(tab.id);
      }
    });

    this.forwardBtnEl.addEventListener("click", () => {
      const tab = this.activeTab;
      if (!tab || !tab.canGoForward) return;
      void this.sendNative({ action: "go_forward", id: tab.id });
    });

    this.reloadBtnEl.addEventListener("click", () => {
      const tab = this.activeTab;
      if (!tab || !tab.url) return;
      if (tab.isLoading) {
        void this.sendNative({ action: "stop_loading", id: tab.id });
      } else {
        void this.sendNative({ action: "reload", id: tab.id });
      }
    });

    document.getElementById("btn-tabs")?.addEventListener("click", () => {
      this.isOmniboxFocused = false;
      this.omniboxInputEl.blur();
      this.isMenuOpen = false;
      this.isTabSwitcherOpen = !this.isTabSwitcherOpen;
      this.syncNativeUiState();
      this.render();
    });

    document.getElementById("btn-menu")?.addEventListener("click", () => {
      this.isOmniboxFocused = false;
      this.omniboxInputEl.blur();
      this.isTabSwitcherOpen = false;
      this.isMenuOpen = !this.isMenuOpen;
      this.syncNativeUiState();
      this.render();
    });

    const ro = new ResizeObserver(() => {
      this.measureAndSyncUiState();
    });
    ro.observe(this.dockEl);
  }

  private get activeTab(): BrowserTab | undefined {
    return this.tabs.find((t) => t.id === this.activeTabId);
  }

  private createTabRecord(url: string): BrowserTab {
    return {
      id: nextTabId(),
      url,
      title: url ? formatHostForOmnibox(url) : "Новая вкладка",
      canGoBack: false,
      canGoForward: false,
      isLoading: Boolean(url),
      progress: url ? 15 : 0,
      desktopMode: false,
      error: null,
    };
  }

  private async sendNative(command: Record<string, unknown>): Promise<void> {
    try {
      await invoke<string>("browser_command", {
        payload: JSON.stringify(command),
      });
    } catch (err) {
      console.error("Native command error:", err);
    }
  }

  private measureAndSyncUiState(): void {
    const rect = this.dockEl.getBoundingClientRect();
    if (rect.height > 0 && !this.isOmniboxFocused) {
      this.lastBarHeight = Math.round(rect.height);
    }
    this.syncNativeUiState();
  }

  private syncNativeUiState(): void {
    const overlayOpen =
      this.isOmniboxFocused || this.isTabSwitcherOpen || this.isMenuOpen;
    const activeTabHasUrl = Boolean(this.activeTab?.url);

    this.appEl.classList.toggle("is-fullscreen", overlayOpen || !activeTabHasUrl);

    void this.sendNative({
      action: "set_ui_state",
      overlayOpen,
      barHeightCssPx: this.lastBarHeight,
      activeTabHasUrl,
    });
  }

  private handleNativeEvent(evt: NativeEvent): void {
    switch (evt.type) {
      case "insets": {
        const rootStyle = document.documentElement.style;
        rootStyle.setProperty("--native-top", `${evt.top.toFixed(1)}px`);
        rootStyle.setProperty("--native-bottom", `${evt.bottom.toFixed(1)}px`);
        rootStyle.setProperty("--native-ime", `${evt.ime.toFixed(1)}px`);
        this.measureAndSyncUiState();
        break;
      }
      case "tab_progress": {
        const tab = this.tabs.find((t) => t.id === evt.id);
        if (!tab) return;
        tab.progress = evt.progress;
        tab.isLoading = evt.progress < 100;
        if (tab.id === this.activeTabId) {
          this.renderDockState();
        }
        break;
      }
      case "tab_update": {
        const tab = this.tabs.find((t) => t.id === evt.id);
        if (!tab) return;
        if (typeof evt.url === "string" && evt.url.length > 0) {
          tab.url = evt.url;
          tab.error = null;
        }
        if (typeof evt.title === "string" && evt.title.trim().length > 0) {
          tab.title = evt.title.trim();
        } else if (tab.url && (!tab.title || tab.title === "Новая вкладка")) {
          tab.title = formatHostForOmnibox(tab.url);
        }
        if (typeof evt.canGoBack === "boolean") tab.canGoBack = evt.canGoBack;
        if (typeof evt.canGoForward === "boolean") tab.canGoForward = evt.canGoForward;
        if (typeof evt.isLoading === "boolean") tab.isLoading = evt.isLoading;
        if (typeof evt.progress === "number") tab.progress = evt.progress;
        this.syncNativeUiState();
        this.render();
        break;
      }
      case "tab_error": {
        const tab = this.tabs.find((t) => t.id === evt.id);
        if (!tab) return;
        tab.isLoading = false;
        tab.progress = 0;
        tab.error = evt.message || "Не удалось загрузить страницу";
        this.render();
        break;
      }
      case "open_new_tab": {
        if (evt.url) {
          void this.openNewTab(evt.url);
        }
        break;
      }
      case "back_pressed": {
        if (this.isMenuOpen) {
          this.isMenuOpen = false;
        } else if (this.isTabSwitcherOpen) {
          this.isTabSwitcherOpen = false;
        } else if (this.isOmniboxFocused) {
          this.isOmniboxFocused = false;
          this.omniboxInputEl.blur();
        } else if (this.activeTab?.url) {
          void this.navigateTabToHome(this.activeTab.id);
          return;
        }
        this.syncNativeUiState();
        this.render();
        break;
      }
      case "data_cleared": {
        this.recentQueries = [];
        saveHistory([]);
        this.showToast("Кэш, cookie и история очищены");
        this.render();
        break;
      }
    }
  }

  private async submitOmnibox(raw: string): Promise<void> {
    const parsed = resolveOmniboxInput(raw, this.searchEngine);
    if (!parsed) return;

    this.rememberQuery(raw.trim());
    this.isOmniboxFocused = false;
    this.omniboxInputEl.blur();

    const tab = this.activeTab;
    if (tab) {
      await this.navigateTab(tab.id, parsed.targetUrl);
    } else {
      await this.openNewTab(parsed.targetUrl);
    }
  }

  private rememberQuery(entry: string): void {
    if (!entry) return;
    this.recentQueries = [
      entry,
      ...this.recentQueries.filter((item) => item !== entry),
    ].slice(0, 8);
    saveHistory(this.recentQueries);
  }

  private async navigateTab(tabId: string, url: string): Promise<void> {
    const tab = this.tabs.find((t) => t.id === tabId);
    if (!tab) return;
    tab.url = url;
    tab.title = formatHostForOmnibox(url) || url;
    tab.isLoading = true;
    tab.progress = 15;
    tab.error = null;
    this.isTabSwitcherOpen = false;
    this.isMenuOpen = false;
    this.isOmniboxFocused = false;
    this.syncNativeUiState();
    this.render();
    await this.sendNative({ action: "navigate", id: tabId, url });
  }

  private async navigateTabToHome(tabId: string): Promise<void> {
    const tab = this.tabs.find((t) => t.id === tabId);
    if (!tab) return;
    tab.url = "";
    tab.title = "Новая вкладка";
    tab.canGoBack = false;
    tab.canGoForward = false;
    tab.isLoading = false;
    tab.progress = 0;
    tab.error = null;
    this.isTabSwitcherOpen = false;
    this.isMenuOpen = false;
    this.syncNativeUiState();
    this.render();
    await this.sendNative({ action: "navigate", id: tabId, url: "" });
  }

  private async openNewTab(url = ""): Promise<void> {
    const newTab = this.createTabRecord(url);
    this.tabs.push(newTab);
    this.activeTabId = newTab.id;
    this.isTabSwitcherOpen = false;
    this.isMenuOpen = false;
    this.isOmniboxFocused = false;
    this.syncNativeUiState();
    this.render();
    await this.sendNative({
      action: "create_tab",
      id: newTab.id,
      url,
      activate: true,
      desktopMode: false,
    });
  }

  private async switchToTab(tabId: string): Promise<void> {
    if (!this.tabs.some((t) => t.id === tabId)) return;
    this.activeTabId = tabId;
    this.isTabSwitcherOpen = false;
    this.isMenuOpen = false;
    this.syncNativeUiState();
    this.render();
    await this.sendNative({ action: "switch_tab", id: tabId });
  }

  private async closeTab(tabId: string): Promise<void> {
    const idx = this.tabs.findIndex((t) => t.id === tabId);
    if (idx === -1) return;
    this.tabs.splice(idx, 1);
    await this.sendNative({ action: "close_tab", id: tabId });

    if (this.tabs.length === 0) {
      const fresh = this.createTabRecord("");
      this.tabs.push(fresh);
      this.activeTabId = fresh.id;
      await this.sendNative({
        action: "create_tab",
        id: fresh.id,
        url: "",
        activate: true,
        desktopMode: false,
      });
    } else if (this.activeTabId === tabId) {
      const next = this.tabs[Math.min(idx, this.tabs.length - 1)];
      this.activeTabId = next.id;
      await this.sendNative({ action: "switch_tab", id: next.id });
    }

    this.syncNativeUiState();
    this.render();
  }

  private async closeAllTabs(): Promise<void> {
    const ids = this.tabs.map((t) => t.id);
    this.tabs = [];
    for (const id of ids) {
      await this.sendNative({ action: "close_tab", id });
    }
    await this.openNewTab("");
  }

  private showToast(msg: string): void {
    this.toastEl.textContent = msg;
    this.toastEl.hidden = false;
    if (this.toastTimer !== null) {
      window.clearTimeout(this.toastTimer);
    }
    this.toastTimer = window.setTimeout(() => {
      this.toastEl.hidden = true;
    }, 2200);
  }

  private render(): void {
    this.renderStage();
    this.renderDockState();
  }

  private renderDockState(): void {
    const tab = this.activeTab;
    const hasUrl = Boolean(tab?.url);

    this.tabsCountEl.textContent = String(this.tabs.length);
    this.backBtnEl.disabled = !tab || (!tab.canGoBack && !hasUrl);
    this.forwardBtnEl.disabled = !tab || !tab.canGoForward;
    this.reloadBtnEl.disabled = !tab || !hasUrl;
    this.reloadBtnEl.innerHTML = tab?.isLoading ? ICONS.stop : ICONS.reload;

    if (tab?.isLoading) {
      this.progressFillEl.style.width = `${Math.max(10, tab.progress)}%`;
      this.progressFillEl.classList.add("is-visible");
    } else {
      this.progressFillEl.style.width = "100%";
      this.progressFillEl.classList.remove("is-visible");
    }

    this.omniboxRowEl.classList.toggle("is-focused", this.isOmniboxFocused);

    if (this.isOmniboxFocused) {
      this.omniboxStatusEl.innerHTML = ICONS.search;
      this.omniboxStatusEl.classList.remove("is-secure");
      const hasDraft = this.omniboxInputEl.value.trim().length > 0;
      this.omniboxInlineBtnEl.innerHTML = hasDraft ? ICONS.stop : ICONS.back;
      this.omniboxInlineBtnEl.classList.remove("go-btn");
    } else {
      if (hasUrl && tab) {
        const secure = isHttpsUrl(tab.url);
        this.omniboxStatusEl.innerHTML = secure ? ICONS.lock : ICONS.globe;
        this.omniboxStatusEl.classList.toggle("is-secure", secure);
        this.omniboxInputEl.value = formatHostForOmnibox(tab.url);
        this.omniboxInlineBtnEl.innerHTML = tab.isLoading ? ICONS.stop : ICONS.reload;
      } else {
        this.omniboxStatusEl.innerHTML = ICONS.search;
        this.omniboxStatusEl.classList.remove("is-secure");
        this.omniboxInputEl.value = "";
        this.omniboxInlineBtnEl.innerHTML = ICONS.arrowRight;
      }
      this.omniboxInlineBtnEl.classList.remove("go-btn");
    }
  }

  private renderStage(): void {
    if (this.isTabSwitcherOpen) {
      this.renderTabsOverlay();
      return;
    }
    if (this.isMenuOpen) {
      this.renderMenuOverlay();
      return;
    }
    if (this.isOmniboxFocused) {
      this.renderOmniboxOverlay();
      return;
    }
    const tab = this.activeTab;
    if (!tab || !tab.url) {
      this.renderHomeView();
      return;
    }
    this.stageEl.innerHTML = "";
  }

  private renderHomeView(): void {
    const tab = this.activeTab;
    const engineName = this.searchEngine === "google" ? "Google" : "DuckDuckGo";
    const errorHtml = tab?.error
      ? `
        <div class="error-banner">
          <span class="error-banner-text">${escapeHtml(tab.error)}</span>
          <button class="error-retry-btn" data-action="retry-error" type="button">Повтор</button>
        </div>
      `
      : "";

    const shortcutsHtml = QUICK_SHORTCUTS.map(
      (s) => `
        <button class="shortcut-card" data-url="${escapeHtml(s.url)}" type="button">
          <span class="shortcut-badge">${escapeHtml(s.badge)}</span>
          <span class="shortcut-label">${escapeHtml(s.label)}</span>
        </button>
      `
    ).join("");

    this.stageEl.innerHTML = `
      <main class="home-view">
        ${errorHtml}
        <section class="home-hero">
          <div class="brand-mark">${ICONS.compass}</div>
          <h1 class="home-title">NightBrowse</h1>
          <p class="home-subtitle">Быстрый темный браузер под одну руку</p>
          <button id="toggle-engine-chip" class="engine-chip" type="button">
            <span class="engine-dot"></span>
            <span>Поиск: ${engineName}</span>
          </button>
        </section>
        <section class="shortcuts-section">
          <h2 class="section-label">Быстрый доступ</h2>
          <div class="shortcuts-grid">${shortcutsHtml}</div>
        </section>
      </main>
    `;

    this.stageEl.querySelectorAll<HTMLButtonElement>(".shortcut-card").forEach((btn) => {
      btn.addEventListener("click", () => {
        const url = btn.dataset.url;
        if (url && this.activeTab) {
          void this.navigateTab(this.activeTab.id, url);
        }
      });
    });

    document.getElementById("toggle-engine-chip")?.addEventListener("click", () => {
      this.searchEngine = this.searchEngine === "duckduckgo" ? "google" : "duckduckgo";
      localStorage.setItem(STORAGE_ENGINE_KEY, this.searchEngine);
      this.showToast(
        `Поисковик: ${this.searchEngine === "google" ? "Google" : "DuckDuckGo"}`
      );
      this.render();
    });

    this.stageEl
      .querySelector<HTMLButtonElement>('[data-action="retry-error"]')
      ?.addEventListener("click", () => {
        if (this.activeTab?.url) {
          void this.navigateTab(this.activeTab.id, this.activeTab.url);
        }
      });
  }

  private renderOmniboxOverlay(): void {
    const draft = this.omniboxDraft.trim();
    const preview = resolveOmniboxInput(draft, this.searchEngine);
    const engineLabel = this.searchEngine === "google" ? "Google" : "DuckDuckGo";

    const previewHtml = preview
      ? `
        <button class="omnibox-preview" data-action="submit-draft" type="button">
          <span class="omnibox-preview-icon">${
            preview.kind === "url" ? ICONS.globe : ICONS.search
          }</span>
          <span class="omnibox-preview-text">
            <div class="omnibox-preview-title">${escapeHtml(preview.displayLabel)}</div>
            <div class="omnibox-preview-sub">${
              preview.kind === "url"
                ? `Открыть ${escapeHtml(preview.targetUrl)}`
                : `Искать в ${engineLabel}`
            }</div>
          </span>
        </button>
      `
      : "";

    const historyHtml = this.recentQueries
      .filter((q) => !draft || q.toLowerCase().includes(draft.toLowerCase()))
      .slice(0, 5)
      .map(
        (q) => `
          <button class="history-item" data-query="${escapeHtml(q)}" type="button">
            <span class="omnibox-status-icon">${ICONS.search}</span>
            <span class="history-item-text">${escapeHtml(q)}</span>
          </button>
        `
      )
      .join("");

    const tokensHtml = QUICK_TOKENS.map(
      (tok) =>
        `<button class="token-chip" data-token="${escapeHtml(tok)}" type="button">${escapeHtml(tok)}</button>`
    ).join("");

    this.stageEl.innerHTML = `
      <div class="omnibox-overlay">
        ${previewHtml}
        ${historyHtml ? `<div class="history-list">${historyHtml}</div>` : ""}
        <div class="quick-tokens">${tokensHtml}</div>
      </div>
    `;

    this.stageEl
      .querySelector<HTMLButtonElement>('[data-action="submit-draft"]')
      ?.addEventListener("mousedown", (e) => {
        e.preventDefault();
        void this.submitOmnibox(this.omniboxInputEl.value);
      });

    this.stageEl.querySelectorAll<HTMLButtonElement>(".history-item").forEach((btn) => {
      btn.addEventListener("mousedown", (e) => {
        e.preventDefault();
        const query = btn.dataset.query;
        if (query) void this.submitOmnibox(query);
      });
    });

    this.stageEl.querySelectorAll<HTMLButtonElement>(".token-chip").forEach((btn) => {
      btn.addEventListener("mousedown", (e) => {
        e.preventDefault();
        const token = btn.dataset.token ?? "";
        const nextVal =
          token === "https://" && !this.omniboxInputEl.value.startsWith("https://")
            ? `https://${this.omniboxInputEl.value}`
            : `${this.omniboxInputEl.value}${token}`;
        this.omniboxDraft = nextVal;
        this.omniboxInputEl.value = nextVal;
        this.omniboxInputEl.focus();
        this.renderStage();
        this.renderDockState();
      });
    });
  }

  private renderTabsOverlay(): void {
    const cardsHtml = this.tabs
      .map((t) => {
        const active = t.id === this.activeTabId;
        const subtitle = t.url || "Стартовая страница";
        return `
          <div class="tab-card ${active ? "is-active" : ""}">
            <button class="tab-card-body" data-switch-id="${escapeHtml(t.id)}" type="button">
              <div class="tab-card-title">${escapeHtml(t.title || "Новая вкладка")}</div>
              <div class="tab-card-url">${escapeHtml(subtitle)}</div>
            </button>
            <button class="tab-close-btn" data-close-id="${escapeHtml(t.id)}" type="button" aria-label="Закрыть вкладку">
              ${ICONS.stop}
            </button>
          </div>
        `;
      })
      .join("");

    const closeAllBtn =
      this.tabs.length > 1
        ? `<button id="btn-close-all-tabs" class="text-btn danger" type="button">Закрыть все</button>`
        : "";

    this.stageEl.innerHTML = `
      <div class="tabs-overlay">
        <header class="tabs-header">
          <h2 class="tabs-title">Вкладки (${this.tabs.length})</h2>
          <div class="tabs-header-actions">
            ${closeAllBtn}
            <button id="btn-close-tabs-sheet" class="text-btn" type="button">Готово</button>
          </div>
        </header>
        <div class="tabs-list">${cardsHtml}</div>
        <div class="tabs-footer">
          <button id="btn-new-tab" class="primary-btn" type="button">
            ${ICONS.plus}
            <span>Новая вкладка</span>
          </button>
        </div>
      </div>
    `;

    this.stageEl.querySelectorAll<HTMLButtonElement>("[data-switch-id]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const id = btn.dataset.switchId;
        if (id) void this.switchToTab(id);
      });
    });

    this.stageEl.querySelectorAll<HTMLButtonElement>("[data-close-id]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const id = btn.dataset.closeId;
        if (id) void this.closeTab(id);
      });
    });

    document.getElementById("btn-new-tab")?.addEventListener("click", () => {
      void this.openNewTab("");
    });

    document.getElementById("btn-close-all-tabs")?.addEventListener("click", () => {
      void this.closeAllTabs();
    });

    document.getElementById("btn-close-tabs-sheet")?.addEventListener("click", () => {
      this.isTabSwitcherOpen = false;
      this.syncNativeUiState();
      this.render();
    });
  }

  private renderMenuOverlay(): void {
    const tab = this.activeTab;
    const isDesktop = Boolean(tab?.desktopMode);
    const hasUrl = Boolean(tab?.url);

    this.stageEl.innerHTML = `
      <div id="menu-backdrop" class="menu-backdrop">
        <div class="menu-sheet">
          <div class="sheet-handle"></div>

          <div class="menu-section">
            <div class="menu-section-title">Поисковая система</div>
            <div class="segmented-control">
              <button
                class="segment-btn ${this.searchEngine === "duckduckgo" ? "is-active" : ""}"
                data-engine="duckduckgo"
                type="button"
              >DuckDuckGo</button>
              <button
                class="segment-btn ${this.searchEngine === "google" ? "is-active" : ""}"
                data-engine="google"
                type="button"
              >Google</button>
            </div>
          </div>

          <div class="menu-section">
            <button id="menu-new-tab" class="menu-row" type="button">
              <span class="menu-row-left">${ICONS.plus}<span>Новая вкладка</span></span>
            </button>
            <button id="menu-home" class="menu-row" type="button">
              <span class="menu-row-left">${ICONS.home}<span>Домой</span></span>
            </button>
            <button id="menu-desktop" class="menu-row" type="button">
              <span class="menu-row-left">${ICONS.desktop}<span>Полная версия сайта</span></span>
              <span class="switch-pill ${isDesktop ? "is-on" : ""}"><span class="switch-knob"></span></span>
            </button>
            ${
              hasUrl
                ? `<button id="menu-copy" class="menu-row" type="button">
                     <span class="menu-row-left">${ICONS.copy}<span>Копировать адрес</span></span>
                   </button>`
                : ""
            }
            <button id="menu-clear" class="menu-row danger" type="button">
              <span class="menu-row-left">${ICONS.trash}<span>Очистить кэш и cookie</span></span>
            </button>
          </div>
        </div>
      </div>
    `;

    document.getElementById("menu-backdrop")?.addEventListener("click", (e) => {
      if (e.target === e.currentTarget) {
        this.isMenuOpen = false;
        this.syncNativeUiState();
        this.render();
      }
    });

    this.stageEl.querySelectorAll<HTMLButtonElement>("[data-engine]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const nextEngine = btn.dataset.engine === "google" ? "google" : "duckduckgo";
        this.searchEngine = nextEngine;
        localStorage.setItem(STORAGE_ENGINE_KEY, nextEngine);
        this.renderStage();
      });
    });

    document.getElementById("menu-new-tab")?.addEventListener("click", () => {
      void this.openNewTab("");
    });

    document.getElementById("menu-home")?.addEventListener("click", () => {
      if (this.activeTab) {
        void this.navigateTabToHome(this.activeTab.id);
      }
    });

    document.getElementById("menu-desktop")?.addEventListener("click", () => {
      if (!this.activeTab) return;
      this.activeTab.desktopMode = !this.activeTab.desktopMode;
      this.isMenuOpen = false;
      this.syncNativeUiState();
      this.render();
      void this.sendNative({
        action: "set_desktop_mode",
        id: this.activeTab.id,
        enabled: this.activeTab.desktopMode,
      });
      this.showToast(
        this.activeTab.desktopMode ? "Включена версия для ПК" : "Мобильная версия сайта"
      );
    });

    document.getElementById("menu-copy")?.addEventListener("click", async () => {
      const url = this.activeTab?.url;
      this.isMenuOpen = false;
      this.syncNativeUiState();
      this.render();
      if (url && navigator.clipboard) {
        try {
          await navigator.clipboard.writeText(url);
          this.showToast("Адрес скопирован");
        } catch {
          this.showToast("Не удалось скопировать");
        }
      }
    });

    document.getElementById("menu-clear")?.addEventListener("click", () => {
      this.isMenuOpen = false;
      this.syncNativeUiState();
      this.render();
      void this.sendNative({ action: "clear_data" });
    });
  }
}

window.addEventListener("DOMContentLoaded", () => {
  const app = new BrowserApp();
  void app.init();
});
