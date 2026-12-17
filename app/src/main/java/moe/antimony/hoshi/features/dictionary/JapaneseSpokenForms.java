// SPDX-License-Identifier: GPL-2.0-or-later
package moe.antimony.hoshi.features.dictionary;

import java.util.List;
import java.util.regex.Pattern;

/** Dictionary-only continuations. The spelling shown to the reader is always a prefix of the scan. */
final class JapaneseSpokenForms {
    private JapaneseSpokenForms() {}

    static <T> JapaneseTap.Choice<T> select(String scan, List<T> hits, JapaneseTap.Rows<T> rows) {
        String top = hits.isEmpty() ? "" : rows.surface(hits.get(0));
        int n = top.length();
        if (n >= scan.length() || !scan.startsWith(top)) return null;
        char next = scan.charAt(n);

        // 帰ろ may have no dictionary prefix at all. Only try restoring う at a
        // clause boundary, never inside another word or in place of a full hit.
        int end = 0;
        if (n < 2 && scan.length() >= 2 && "こごそぼろお".indexOf(scan.charAt(1)) >= 0
                && Character.isIdeographic(scan.charAt(0))) end = 2;
        else if (n > 0 && next == 'ま' && scan.startsWith("ましょ", n)) end = n + 3;
        if (end > 0 && clauseEnd(scan, end) && scan.codePointCount(0, scan.length()) < rows.scanLimit()) {
            String spoken = scan.substring(0, end);
            String full = spoken + "う";
            for (T row : rows.lookup(full)) {
                if (!full.equals(rows.surface(row))) continue;
                String trace = rows.trace(row);
                if ((end == 2 ? trace.equals("volitional") : starts(trace, "volitional\n-ます"))
                        && !rows.term(row).isEmpty())
                    return new JapaneseTap.Choice<>(row, spoken, "〜う省略\n" + trace);
            }
            return null;
        }
        if (n == 0) return null;

        T first = hits.get(0);
        if (isMark(next) && kana(top.charAt(n - 1)) && marksOnly(scan, n)
                && scan.codePointCount(0, scan.length()) < rows.scanLimit()) {
            // A katakana name may need the vowel for its ordinary spelling.
            // Do not promote an unrelated homonym (エリ → 領 or 撰る) for エリー.
            if (marksOnly(top, 0) || (next == 'ー' && KATAKANA.matcher(top).matches())) return null;
            String trace = rows.trace(first);
            String term = rows.term(first);
            if (term.isEmpty() || (trace.isEmpty() ? !sameSpelling(top, term) : !emphaticForm(trace))) return null;
            String mark = "〜" + scan.substring(n);
            return new JapaneseTap.Choice<>(first, scan, trace.isEmpty() ? mark : mark + "\n" + trace);
        }
        if (n >= 2 && "しすさせ".indexOf(next) >= 0 && n + 1 < scan.length()
                && suruStart(next, scan.charAt(n + 1)) && NOUN.matcher(top).matches())
            return verbalNoun(top, scan.substring(n), hits, rows);

        // Keep the ordinary path free of probes and decoding of homonyms.
        if ("だダ駄いけにもっ始終続".indexOf(next) < 0) return null;
        if (top.endsWith("ちゃ") || top.endsWith("じゃ")) {
            if (starts(rows.trace(first), "-ちゃ")) {
                for (String ending : PROHIBITIONS) {
                    if (scan.startsWith(ending, n))
                        return append(first, top + ending, "〜" + top.substring(n - 2) + ending, rows);
                }
            }
        } else if (next == 'け' && (top.endsWith("ちゃい") || top.endsWith("じゃい"))
                && (scan.startsWith("けない", n) || scan.startsWith("けません", n))
                && starts(rows.trace(first), "continuative\n-ちゃう")) {
            // 言っちゃい can look like a stem of 言っちゃう. For a prohibition
            // verify 言っちゃ (言っては) separately and keep its actual trace.
            String base = top.substring(0, n - 1);
            String ending = scan.startsWith("けない", n) ? "いけない" : "いけません";
            for (T row : rows.lookup(base)) {
                if (base.equals(rows.surface(row)) && rows.term(first).equals(rows.term(row))
                        && starts(rows.trace(row), "-ちゃ"))
                    return append(row, base + ending, "〜" + base.substring(base.length() - 2) + ending, rows);
            }
        } else if (top.endsWith("そう") && (scan.startsWith("にない", n) || scan.startsWith("もない", n))
                && starts(rows.trace(first), "-そう")) {
            String ending = scan.substring(n, n + 3);
            return append(first, top + ending, "〜そう" + ending, rows);
        } else if (next == 'だ' && (top.endsWith("てん") || top.endsWith("でん"))
                && (clauseEnd(scan, n + 1) || "よなねぞ".indexOf(scan.charAt(n + 1)) >= 0)) {
            // In 読んでんだ the ん explains, it does not negate 読んでいる.
            for (T row : hits) {
                if (!top.equals(rows.surface(row))) break;
                String trace = rows.trace(row);
                if (!starts(trace, "-ん\n-いる\n-て")) continue;
                String term = rows.term(row);
                if ((Character.isIdeographic(top.charAt(0)) && term.startsWith(top.substring(0, 1)))
                        || (top.equals("してん") && term.equals("する"))
                        || (top.equals("やってん") && term.equals("やる")))
                    return new JapaneseTap.Choice<>(row, top + "だ", "〜んだ\n" + trace.substring(3));
            }
        } else if (n >= 2 && Character.isIdeographic(top.charAt(0)) && (scan.startsWith("始め", n)
                || scan.startsWith("終わ", n) || scan.startsWith("続け", n) || scan.startsWith("っこない", n))) {
            // A bare noun can outrank the continuative (e.g. 読み). Require
            // the written stem's verb as well as the actual suffix analysis.
            for (T row : hits) {
                if (!top.equals(rows.surface(row))) break;
                if (!"continuative".equals(rows.trace(row)) || !rows.term(row).startsWith(top.substring(0, n - 1)))
                    continue;
                if (next == 'っ') return append(row, top + "っこない", "〜っこない", rows);
                String verb = next == '始' ? "始める" : next == '終' ? "終わる" : "続ける";
                String rest = scan.substring(n);
                for (T suffix : rows.lookup(rest)) {
                    String surface = rows.surface(suffix);
                    if (surface.length() <= 2 || !rest.startsWith(surface) || !verb.equals(rows.term(suffix))) continue;
                    String trace = rows.trace(suffix);
                    if (trace.isEmpty() && !surface.equals(verb)) continue;
                    return new JapaneseTap.Choice<>(row, top + surface,
                            (trace.isEmpty() ? "" : trace + "\n") + "〜" + verb + "\ncontinuative");
                }
                return null;
            }
        }
        return null;
    }

    private static final String[] PROHIBITIONS = {"ダメ", "だめ", "駄目", "いけない", "いけません"};
    private static final Pattern NOUN = Pattern.compile("[\\p{IsHan}々ァ-ヺー]{2,12}");
    private static final Pattern HIRAGANA = Pattern.compile("[ぁ-ゖ]{2,}");
    private static final Pattern KATAKANA = Pattern.compile("[ァ-ヺー]+");

    private static boolean suruStart(char first, char second) {
        switch (first) {
            case 'し': return "たてますよろなちと".indexOf(second) >= 0;
            case 'す': return second == 'る' || second == 'れ';
            case 'さ': return second == 'れ' || second == 'せ';
            case 'せ': return second == 'ず' || second == 'よ' || second == 'ぬ';
            default: return false;
        }
    }

    private static <T> JapaneseTap.Choice<T> verbalNoun(String base, String rest, List<T> hits, JapaneseTap.Rows<T> rows) {
        T noun = null;
        for (T hit : hits) {
            if (!base.equals(rows.surface(hit))) break;
            if (base.equals(rows.term(hit)) && rows.trace(hit).isEmpty() && rows.isVerbalNoun(hit)) {
                noun = hit;
                break;
            }
        }
        if (noun == null) return null;
        // A single probe after finding the actual vs sense. A する reading
        // below a longer unrelated result is not sufficient evidence.
        List<T> verbs = rows.lookup(rest);
        if (verbs.isEmpty()) return null;
        String form = rows.surface(verbs.get(0));
        if (!rest.startsWith(form) || !HIRAGANA.matcher(form).matches()) return null;
        for (T verb : verbs) {
            if (!form.equals(rows.surface(verb))) break;
            if (!"する".equals(rows.term(verb))) continue;
            String trace = rows.trace(verb);
            if (trace.isEmpty() != form.equals("する") || starts(trace, "continuative")
                    || starts(trace, "-げ") || starts(trace, "-ん\n-いる\n-て")) continue;
            if (!trace.isEmpty() && rest.length() > form.length()) {
                // Retain the same verified endings as a standalone verb, e.g.
                // 心配しないでください must not stop at the negative しない.
                JapaneseTap.Choice<T> longer = JapaneseTap.extend(form, rest.substring(form.length()), null, verb, trace);
                if (longer != null) return new JapaneseTap.Choice<>(noun, base + longer.surface, longer.trace + "\n〜する");
            }
            return new JapaneseTap.Choice<>(noun, base + form, trace.isEmpty() ? "〜する" : trace + "\n〜する");
        }
        return null;
    }

    private static boolean kana(char c) {
        return c >= 'ぁ' && c <= 'ゖ' || c >= 'ァ' && c <= 'ヺ' || c == 'ー';
    }

    private static boolean emphaticForm(String trace) {
        return starts(trace, "-た") || starts(trace, "-て") || starts(trace, "-ます")
                || starts(trace, "negative") || starts(trace, "imperative") || starts(trace, "volitional")
                || starts(trace, "-いる") || starts(trace, "-たい") || starts(trace, "-ください");
    }

    private static char fold(char c) {
        return c >= 'ァ' && c <= 'ヶ' ? (char) (c - 0x60) : c;
    }

    private static boolean sameSpelling(String a, String b) {
        if (a.length() != b.length()) return false;
        for (int i = 0; i < a.length(); i++) if (fold(a.charAt(i)) != fold(b.charAt(i))) return false;
        return true;
    }

    private static boolean isMark(char c) {
        return c == 'ー' || c == 'っ' || c == 'ッ';
    }

    private static boolean marksOnly(String text, int start) {
        if (text.length() - start > 4 || start >= text.length()) return false;
        for (int i = start; i < text.length(); i++) if (!isMark(text.charAt(i))) return false;
        return true;
    }

    private static boolean clauseEnd(String s, int end) {
        if (end < s.length() && "っか".indexOf(s.charAt(end)) >= 0) end++;
        return end == s.length() || "。！？!?…．、，」』）ー〜～".indexOf(s.charAt(end)) >= 0;
    }

    private static boolean starts(String trace, String steps) {
        return trace.startsWith(steps) && (trace.length() == steps.length() || trace.charAt(steps.length()) == '\n');
    }

    private static <T> JapaneseTap.Choice<T> append(T row, String surface, String label, JapaneseTap.Rows<T> rows) {
        return rows.term(row).isEmpty() ? null : new JapaneseTap.Choice<>(row, surface, label + "\n" + rows.trace(row));
    }

    static String description(String name) {
        if (name.startsWith("〜") && marksOnly(name, 1)) {
            if (name.indexOf('ー') < 0) return "Abrupt, emphatic stop";
            return name.indexOf('っ') >= 0 || name.indexOf('ッ') >= 0
                    ? "A drawn-out sound with an emphatic stop" : "The final sound is drawn out";
        }
        switch (name) {
            case "〜ちゃダメ": case "〜ちゃだめ": case "〜ちゃ駄目":
            case "〜ちゃいけない": case "〜ちゃいけません":
            case "〜じゃダメ": case "〜じゃだめ": case "〜じゃ駄目":
            case "〜じゃいけない": case "〜じゃいけません":
                return "Must not do, with ては or では shortened to ちゃ or じゃ";
            case "〜そうにない": case "〜そうもない": return "It seems unlikely to happen";
            case "〜っこない": return "There is no way it can happen";
            default: return name;
        }
    }
}
