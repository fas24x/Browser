export type SearchEngine = "duckduckgo" | "google";

export interface ParsedInput {
  kind: "url" | "search";
  targetUrl: string;
  displayLabel: string;
}

const DOMAIN_RE =
  /^(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,63}(?::\d{1,5})?(?:[/?#].*)?$/;

const IPV4_RE =
  /^(?:(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?::\d{1,5})?(?:[/?#].*)?$/;

const LOCALHOST_RE = /^localhost(?::\d{1,5})?(?:[/?#].*)?$/i;

export function buildSearchUrl(query: string, engine: SearchEngine): string {
  const encoded = encodeURIComponent(query.trim());
  if (engine === "google") {
    return `https://www.google.com/search?q=${encoded}`;
  }
  return `https://duckduckgo.com/?q=${encoded}`;
}

export function resolveOmniboxInput(
  rawInput: string,
  engine: SearchEngine
): ParsedInput | null {
  const trimmed = rawInput.trim();
  if (!trimmed) return null;

  // Explicit scheme (http://, https://, etc.)
  if (/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(trimmed)) {
    return {
      kind: "url",
      targetUrl: trimmed,
      displayLabel: trimmed,
    };
  }

  // Any whitespace means it is a search query
  if (/\s/.test(trimmed)) {
    return {
      kind: "search",
      targetUrl: buildSearchUrl(trimmed, engine),
      displayLabel: trimmed,
    };
  }

  // Localhost or IPv4 address -> default to http://
  if (LOCALHOST_RE.test(trimmed) || IPV4_RE.test(trimmed)) {
    const url = `http://${trimmed}`;
    return {
      kind: "url",
      targetUrl: url,
      displayLabel: url,
    };
  }

  // Domain without protocol -> upgrade to https://
  if (DOMAIN_RE.test(trimmed)) {
    const url = `https://${trimmed}`;
    return {
      kind: "url",
      targetUrl: url,
      displayLabel: url,
    };
  }

  // Plain text without protocol or valid domain -> web search
  return {
    kind: "search",
    targetUrl: buildSearchUrl(trimmed, engine),
    displayLabel: trimmed,
  };
}

export function formatHostForOmnibox(url: string): string {
  if (!url) return "";
  try {
    const parsed = new URL(url);
    return parsed.hostname.replace(/^www\./, "") || url;
  } catch {
    return url;
  }
}

export function isHttpsUrl(url: string): boolean {
  return url.startsWith("https://");
}
