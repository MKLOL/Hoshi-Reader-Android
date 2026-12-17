// SPDX-License-Identifier: GPL-2.0-or-later
package moe.antimony.hoshi.features.dictionary;

import java.util.List;

/** Productive suffixes with a verified dictionary base. Never probe a second dictionary. */
final class JapaneseEndings {
    private JapaneseEndings() {}

    static <T> JapaneseTap.Choice<T> select(String scan, List<T> hits, JapaneseTap.Rows<T> rows) {
        if (hits.isEmpty()) return null;
        T first = hits.get(0);
        String base = rows.surface(first);
        int n = base.length();
        if (n == 0 || n >= scan.length() || !scan.startsWith(base)) return null;
        char c = scan.charAt(n);
        if ("んのこへ子達た円本後前間号かだなで年に".indexOf(c) < 0) return null;
        if (c == 'だ' || c == 'な' || c == 'で') {
            // いいん can be 委員 in isolation. Before だ, look for the
            // actual adjective instead of attaching だ to the noun.
            if (base.equals("いいん") && (scan.startsWith("いいんだ") || scan.startsWith("いいんです"))
                    && !scan.startsWith("いいんだっ") && !scan.startsWith("いいんだろ")) {
                for (T hit : hits) {
                    if (rows.surface(hit).equals("いい") && rows.term(hit).equals("いい") && !rows.hasTrace(hit))
                        return new JapaneseTap.Choice<>(hit, c == 'だ' ? "いいんだ" : "いいんです",
                                c == 'だ' ? "〜んだ" : "〜んです");
                }
            }
            if (c == 'で') return null;
            // A な adjective may also be a noun, and なら, なんだ, だけ
            // and だろう start other constructions. Be conservative.
            if (n < 2 || n + 1 < scan.length() && (c == 'な'
                    ? "らんっいのでにるかくさ".indexOf(scan.charAt(n + 1)) >= 0
                    : "よねなぞわいと。！？!?…」".indexOf(scan.charAt(n + 1)) < 0)) return null;
            if (n + 1 == scan.length() && n + 1 >= rows.scanLimit()) return null;
            if (base.equals("はず") && c == 'だ' && "筈".equals(rows.term(first)))
                return new JapaneseTap.Choice<>(first, "はずだ", "はず＋だ");
            for (T hit : hits) {
                if (!base.equals(rows.surface(hit))) break;
                if (rows.hasTrace(hit) || !rows.isNaAdjective(hit)) continue;
                String lemma = rows.term(hit);
                if (base.equals(lemma) || lemma.equals("嫌") && base.equals("いや")
                        || lemma.equals("大事") && base.equals("だいじ")
                        || lemma.equals("駄目") && base.equals("だめ")
                        || lemma.equals("綺麗") && base.equals("きれい")
                        || lemma.equals("無理") && base.equals("むり")
                        || lemma.equals("馬鹿") && base.equals("ばか"))
                    return new JapaneseTap.Choice<>(hit, base + c, "な形容詞＋" + c);
            }
            return null;
        }
        if (c == 'に') {
            if (n >= 2 && (scan.startsWith("行", n + 1) || scan.startsWith("来", n + 1)
                    || scan.startsWith("いく", n + 1) || scan.startsWith("きた", n + 1))) {
                for (T hit : hits) {
                    if (!base.equals(rows.surface(hit))) break;
                    if (rows.trace(hit).equals("continuative") && !rows.term(hit).isEmpty())
                        return new JapaneseTap.Choice<>(hit, base + "に", "目的のに\ncontinuative");
                }
            }
            return null;
        }
        if (c == 'か' && scan.startsWith("から", n) && (base.endsWith("て") || base.endsWith("で"))
                && rows.trace(first).startsWith("-て"))
            return new JapaneseTap.Choice<>(first, base + "から", "〜てから\n" + rows.trace(first));
        String suffix = suffix(scan, base, first, rows);
        if (suffix == null || rows.term(first).isEmpty()) return null;
        String trace = rows.trace(first);
        return new JapaneseTap.Choice<>(first, base + suffix, "〜" + suffix + (trace.isEmpty() ? "" : "\n" + trace));
    }

    private static <T> String suffix(String scan, String base, T row, JapaneseTap.Rows<T> rows) {
        int n = base.length();
        char c = scan.charAt(n);
        if (c == 'た' || c == '達') {
            if (c == 'た' && !scan.startsWith("たち", n)) return null;
            switch (base) {
                case "僕": case "ぼく": case "ボク": case "私": case "わたし": case "あたし":
                case "オレ": case "俺": case "おれ": case "うち": case "彼": case "彼女":
                case "きみ": case "君": case "子供": case "子ども": case "こども": case "お前":
                case "おまえ": case "オマエ": case "あなた": case "あんた": case "みんな":
                    return c == 'た' ? "たち" : "達";
                default: return null;
            }
        }
        if (c == '円' || c == '本' || c == '号') {
            if (c == '号' && base.endsWith("月") && numeral(base, n - 1)) return "号";
            if (!numeral(base, n)) return null;
            // 本 can start another noun, e.g. 日本. Require a clear end.
            if (scan.length() > n + 1 && Character.isIdeographic(scan.charAt(n + 1))) return null;
            return String.valueOf(c);
        }
        if (c == '間' && base.endsWith("時") && numeral(base, n - 1)) {
            if (scan.startsWith("間後", n)) return "間後";
            if (scan.startsWith("間前", n)) return "間前";
            return "間";
        }
        if (c == '年' && numeral(base, n)) {
            if (scan.startsWith("年生", n)) return "年生";
            if (scan.startsWith("年後", n)) return "年後";
            if (scan.startsWith("年前", n)) return "年前";
        }
        if ((c == '後' || c == '前') && n >= 2 && "日年週分秒".indexOf(base.charAt(n - 1)) >= 0
                && numeral(base, n - 1) && !scan.startsWith("後半", n) && !scan.startsWith("前半", n)) return String.valueOf(c);
        boolean determiner = base.equals("その") || base.equals("あの") || base.equals("この")
                || base.equals("どの");
        if (determiner) {
            if (c == '子' && !scan.startsWith("子供", n) && !scan.startsWith("子ども", n)) return "子";
            if (scan.startsWith("へん", n) && !scan.startsWith("へんな", n)) return "へん";
            if (scan.startsWith("こと", n) && !scan.startsWith("ことば", n)) return "こと";
            return null;
        }
        if (c == 'か') {
            if (base.equals("どっち") && !scan.startsWith("から", n)) return "か";
            if (n + 1 < scan.length() && "。？?!！…」』".indexOf(scan.charAt(n + 1)) < 0) return null;
            if (rows.hasTrace(row) && (base.endsWith("ます") || base.endsWith("ません")
                    || base.endsWith("ました") || base.endsWith("ましょう"))) return "か";
            return null;
        }
        if (c != 'ん' && c != 'の' && c != 'こ') return null;
        if (base.equals("そんな") || base.equals("こんな") || base.equals("あんな") || base.equals("どんな")) {
            if (c == 'の' && !scan.startsWith("ので", n) && !scan.startsWith("のに", n)) return "の";
            if (scan.startsWith("こと", n) && !scan.startsWith("ことば", n)) return "こと";
            return null;
        }
        if (n < 2 || (c == 'ん' && !scan.startsWith("んだ", n) && !scan.startsWith("んです", n))
                || (c == 'こ' && (!scan.startsWith("こと", n) || scan.startsWith("ことば", n)))) return null;
        if (c == 'の' && n + 1 < scan.length() && !scan.substring(n).equals("のか") && "。？?!！…」』".indexOf(scan.charAt(n + 1)) < 0) return null;
        // Never take an explanatory ん from a continuative stem, a place
        // name or a short homophone. Require a finite form.
        if (rows.hasTrace(row)) {
            if (!base.endsWith("た") && !(base.endsWith("だ") && rows.trace(row).startsWith("-た"))
                    && !base.endsWith("ない") && !base.endsWith("てる")
                    && !base.endsWith("でる") && !base.endsWith("たい")) return null;
        } else if (!(base.equals("いい") || base.equals("じゃない") || base.equals("する")
                || base.equals("ある") || base.equals("いる") || base.equals("いう")
                || (c == 'こ' && base.endsWith("い") && rows.term(row).endsWith("い")
                    && Character.isIdeographic(rows.term(row).charAt(0)))
                || (Character.isIdeographic(base.charAt(0)) && base.equals(rows.term(row))
                && "いうくすつぬぶむるぐ".indexOf(base.charAt(n - 1)) >= 0))) return null;
        if (c == 'こ') return "こと";
        if (c == 'の') return scan.startsWith("のか", n) ? "のか" : "の";
        if (scan.startsWith("んです", n)) return "んです";
        if (n + 2 < scan.length() && "ろっけか".indexOf(scan.charAt(n + 2)) >= 0) return null;
        return "んだ";
    }

    private static boolean numeral(String s, int length) {
        if (length == 0) return false;
        for (int i = 0; i < length; ++i) {
            if ("一二三四五六七八九十百千万億兆半何".indexOf(s.charAt(i)) < 0 && !Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    static String description(String label) {
        switch (label) {
            case "〜ちゃん": return "Affectionate or familiar name suffix";
            case "〜くん": return "Familiar form of address, often for a boy or junior";
            case "〜さん": return "Polite name suffix";
            case "〜さま": return "Respectful form of address";
            case "〜たち": case "〜達": return "Plural or group including this person";
            case "〜円": return "Amount in yen";
            case "〜本": return "Counter for long objects and certain other items";
            case "〜号": return "Issue or identifying number";
            case "はず＋だ": return "だ states the expectation indicated by はず";
            case "目的のに": return "に marks the purpose of going or coming";
            case "〜のか": return "Explanatory の with the question particle か";
            case "〜間": return "時間 counts hours of duration";
            case "〜間後": return "That many hours later";
            case "〜間前": return "That many hours earlier";
            case "〜年生": return "Student in the indicated school year";
            case "〜年後": return "That many years later";
            case "〜年前": return "That many years earlier";
            case "〜前": return "Before this interval";
            case "〜後": return "After this interval";
            case "〜子": return "Child or young person indicated by the preceding word";
            case "〜へん": return "Approximate place or area";
            case "〜こと": return "Thing or fact, turning the preceding description into a noun";
            case "〜の": return "Nominalizing or explanatory の";
            case "〜んです": return "Polite explanatory のです in speech";
            default: return label;
        }
    }
}
