package com.sonujangir.bridge;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * On-device command risk analyzer (Phase 3).
 * Independently classifies commands arriving from the desktop agent so the phone
 * highlights dangerous tokens and enforces high-risk biometric gating locally.
 */
public final class CommandRiskClassifier {

    public static final class RiskResult {
        public String level = "low";
        public int score = 10;
        public final List<String> reasons = new ArrayList<>();
        public final List<String> highlights = new ArrayList<>();
        public boolean outsideWorkspace = false;
        public boolean grantEligible = false;
        public String grantPrefix = "";
    }

    private static final class Rule {
        final String label;
        final int score;
        final Pattern pattern;

        Rule(String label, int score, String regex) {
            this.label = label;
            this.score = score;
            this.pattern = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        }
    }

    private static final Rule[] HIGH_RULES = new Rule[]{
            new Rule("Recursive/forced deletion", 90, "\\brm\\s+-[a-z]*r[a-z]*f|\\brm\\s+-[a-z]*f[a-z]*r|\\bdel\\s+/[sfq]|\\brmdir\\s+/s|\\brd\\s+/s|remove-item\\b[^\\n]*-recurse[^\\n]*-force|remove-item\\b[^\\n]*-force[^\\n]*-recurse"),
            new Rule("Disk format / partition modification", 95, "\\b(format|diskpart|fdisk|mkfs|dd)\\b|\\bcipher\\s+/w\\b"),
            new Rule("Remote download-and-execute", 95, "(curl|wget|iwr|invoke-webrequest|invoke-restmethod)[^\\n|]*\\|\\s*(sh|bash|zsh|pwsh|powershell|cmd|iex|invoke-expression)|powershell[^\\n]*\\s-(enc|encodedcommand)\\b"),
            new Rule("Encoded/LOLBin execution", 88, "\\b(certutil\\s+-urlcache|mshta|bitsadmin|regsvr32|rundll32\\s+javascript:)\\b"),
            new Rule("Privilege, firewall, registry, or task persistence", 88, "\\b(reg\\s+(add|delete)|net\\s+(user|localgroup)|netsh\\s+advfirewall|schtasks\\s+/create|sc\\s+(create|delete|config)|bcdedit|runas|sudo|chmod\\s+777|chown\\s+root)\\b"),
            new Rule("Destructive Git history overwrite", 85, "\\bgit\\s+(push\\s+[^\\n]*(--force|-f\\b|--force-with-lease)|reset\\s+--hard|clean\\s+-[a-z]*f)")
    };

    private static final Rule[] MEDIUM_RULES = new Rule[]{
            new Rule("Package installation or system tool", 45, "\\b(npm\\s+(install|i|add|uninstall)|pip\\s+install|pnpm\\s+(add|install)|yarn\\s+add|winget\\s+(install|uninstall)|choco\\s+(install|uninstall))\\b"),
            new Rule("Network transfer / remote shell", 50, "\\b(curl|wget|ssh|scp|sftp|rsync|invoke-webrequest|invoke-restmethod|iwr|nc|ncat)\\b"),
            new Rule("Process or service termination", 50, "\\b(taskkill|kill\\b|stop-process|stop-service|restart-service)\\b"),
            new Rule("Inline shell/script evaluation", 55, "\\b(node|python|python3|ruby|perl)\\s+-[ec]\\b|\\b(cmd|powershell|pwsh)\\s+(/c|-c|-command)\\b"),
            new Rule("Chained or redirected shell syntax", 45, "[;&|`]|\\$\\(|>>?|<\\s*\\S")
    };

    private static final Pattern WIN_ABS_PATH = Pattern.compile("[a-zA-Z]:\\\\[^\\s\"';|&<>)]+");
    private static final Pattern TRAVERSAL_PATH = Pattern.compile("(?:^|[\\s\"'=])\\.\\.[\\\\/]");
    private static final Pattern SHELL_CHAIN_CHARS = Pattern.compile("[\\r\\n\\x00;&|`$<>()]");
    private static final Pattern INLINE_EVAL_TOKEN = Pattern.compile("^(-e|-c|/c|-command|-enc|-encodedcommand)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern TWO_TOKEN_TOOLS = Pattern.compile("^(git|npm|pnpm|yarn|node|python|pip|cargo|go|dotnet|gradle|gradle\\.bat|adb)$", Pattern.CASE_INSENSITIVE);

    private CommandRiskClassifier() {}

    private static String normalizeWinLikePath(String raw) {
        if (raw == null) return "";
        String norm = raw.trim().replace('/', '\\').toLowerCase(Locale.ROOT);
        while (norm.contains("\\\\")) norm = norm.replace("\\\\", "\\");
        while (norm.endsWith("\\") && norm.length() > 3) norm = norm.substring(0, norm.length() - 1);
        return norm;
    }

    private static boolean isChildOrEqual(String candidate, String root) {
        String c = normalizeWinLikePath(candidate);
        String r = normalizeWinLikePath(root);
        if (c.isEmpty() || r.isEmpty()) return false;
        return c.equals(r) || c.startsWith(r + "\\");
    }

    private static String deriveGrantPrefix(String cmd) {
        if (cmd == null) return "";
        String trimmed = cmd.trim();
        if (trimmed.isEmpty() || SHELL_CHAIN_CHARS.matcher(trimmed).find()) return "";

        List<String> tokens = new ArrayList<>();
        Matcher tm = Pattern.compile("\"[^\"]*\"|'[^']*'|\\S+").matcher(trimmed);
        while (tm.find()) {
            String tok = tm.group().replaceAll("^[\"']|[\"']$", "");
            if (INLINE_EVAL_TOKEN.matcher(tok).matches()) return "";
            tokens.add(tok);
        }
        if (tokens.isEmpty()) return "";
        String bin = tokens.get(0);
        int sep = Math.max(bin.lastIndexOf('/'), bin.lastIndexOf('\\'));
        String base = (sep >= 0 ? bin.substring(sep + 1) : bin).toLowerCase(Locale.ROOT);
        if (tokens.size() >= 2 && TWO_TOKEN_TOOLS.matcher(base).matches()) {
            return (tokens.get(0) + " " + tokens.get(1)).toLowerCase(Locale.ROOT);
        }
        return tokens.get(0).toLowerCase(Locale.ROOT);
    }

    public static RiskResult analyze(String tool, String command, String cwd, String workspace) {
        RiskResult out = new RiskResult();
        String cmd = command != null ? command.trim() : "";
        Set<String> reasonSet = new LinkedHashSet<>();
        Set<String> highlightSet = new LinkedHashSet<>();

        for (Rule r : HIGH_RULES) {
            Matcher m = r.pattern.matcher(cmd);
            if (m.find()) {
                out.score = Math.max(out.score, r.score);
                reasonSet.add(r.label);
                String tok = m.group().trim();
                if (!tok.isEmpty()) highlightSet.add(tok.length() > 48 ? tok.substring(0, 48) : tok);
            }
        }

        for (Rule r : MEDIUM_RULES) {
            Matcher m = r.pattern.matcher(cmd);
            if (m.find()) {
                out.score = Math.max(out.score, r.score);
                reasonSet.add(r.label);
                String tok = m.group().trim();
                if (!tok.isEmpty()) highlightSet.add(tok.length() > 48 ? tok.substring(0, 48) : tok);
            }
        }

        boolean outside = false;
        if (workspace != null && !workspace.trim().isEmpty()) {
            if (cwd != null && !cwd.trim().isEmpty() && !isChildOrEqual(cwd, workspace)) {
                outside = true;
            }
            if (TRAVERSAL_PATH.matcher(cmd).find()) {
                outside = true;
            }
            Matcher wm = WIN_ABS_PATH.matcher(cmd);
            while (wm.find()) {
                if (!isChildOrEqual(wm.group(), workspace)) {
                    outside = true;
                    break;
                }
            }
        }

        if (outside) {
            out.outsideWorkspace = true;
            out.score = Math.max(out.score, 55);
            reasonSet.add("References path outside workspace");
        }

        if (tool != null && !tool.isEmpty() && !"run_command".equals(tool)) {
            out.score = Math.max(out.score, 40);
            reasonSet.add("Tool invocation: " + tool);
        }

        out.score = Math.min(100, out.score);
        out.level = out.score >= 70 ? "high" : (out.score >= 35 ? "medium" : "low");
        out.reasons.addAll(reasonSet);
        out.highlights.addAll(highlightSet);

        out.grantPrefix = deriveGrantPrefix(cmd);
        out.grantEligible = "run_command".equals(tool) && !"high".equals(out.level) && !out.outsideWorkspace && !out.grantPrefix.isEmpty();
        return out;
    }
}
