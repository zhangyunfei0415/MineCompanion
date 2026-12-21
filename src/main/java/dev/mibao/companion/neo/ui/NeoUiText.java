package dev.mibao.companion.neo.ui;

/**
 * Pure text sanitization and credential redaction helpers for NeoForge UI.
 * Zero Minecraft imports so display models can be verified offline.
 */
public final class NeoUiText {
  private NeoUiText() {}

  /** Strips unsafe control characters (preserving \n and \t) and bounds length. */
  public static String clean(String text, int max) {
    if (text == null || max <= 0) return "";
    int len = text.length();
    StringBuilder out = null;
    int limit = Math.min(len, max);
    for (int i = 0; i < len; i++) {
      char c = text.charAt(i);
      boolean ctrl = (c < 0x20 && c != '\n' && c != '\t') || c == 0x7f;
      if (ctrl) {
        if (out == null) {
          out = new StringBuilder(limit);
          out.append(text, 0, i);
        }
      } else if (out != null) {
        if (out.length() >= max) break;
        out.append(c);
      } else if (i >= max) {
        return text.substring(0, max);
      }
    }
    return out == null ? (len <= max ? text : text.substring(0, max)) : out.toString();
  }

  /** Redacts likely credential lines/tokens before rendering in dialogue or log panes. */
  public static String redactSecrets(String text) {
    String s = clean(text, 1400);
    return s.matches("(?is).*(authorization|bearer |api[_ -]?key|sk-[a-z0-9]).*")
        ? "内容已隐藏：可能包含凭据"
        : s;
  }

  /** Redacts an explicit secret value and runs pattern redaction. */
  public static String redactSecrets(String text, String secretKey) {
    if (text == null) return "";
    String masked =
        secretKey == null || secretKey.isBlank() ? text : text.replace(secretKey, "[隐藏密钥]");
    return redactSecrets(masked);
  }
}
