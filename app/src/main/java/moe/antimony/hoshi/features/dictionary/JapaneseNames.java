// SPDX-License-Identifier: GPL-2.0-or-later
package moe.antimony.hoshi.features.dictionary;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A small proper-name dictionary for readers without a name dictionary.
 * Only fills gaps. Never replace an equally long or longer native match.
 * No title detection, lesson data or per-tap file access.
 */
final class JapaneseNames {
    private JapaneseNames() {}

    static final class Name {
        final String surface, term, reading, gloss, trace;
        private final Name next;

        Name(String surface, String reading, String gloss, Name next) {
            this.surface = this.term = surface;
            trace = "";
            this.reading = reading;
            this.gloss = gloss;
            this.next = next;
        }

        Name(Name base, String suffix) {
            term = base.term;
            surface = term + suffix;
            reading = base.reading;
            gloss = base.gloss;
            trace = "〜" + suffix;
            next = null;
        }
    }

    private static final String[] suffixes = { "ちゃん", "くん", "さん", "さま" };
    private static final Map<Character, Name> names = new HashMap<>();

    private static void add(String surface, String reading, String gloss) {
        Character key = surface.charAt(0);
        names.put(key, new Name(surface, reading, gloss, names.get(key)));
    }

    private static boolean katakana(char c) {
        return c >= 'ァ' && c <= 'ヺ' || c == 'ー';
    }

    private static boolean startsName(String scan, int pos) {
        for (Name name = names.get(scan.charAt(pos)); name != null; name = name.next) {
            if (scan.startsWith(name.surface, pos)) return true;
        }
        return false;
    }

    // A single kanji such as 愛 or 望 is too ambiguous as a standalone
    // fallback, but can confirm a boundary after the family name.
    private static boolean fullName(String family, char given) {
        switch (given) {
            case '逢': return family.equals("七咲");
            case '詞': return family.equals("絢辻");
            case '薫': return family.equals("棚町");
            case '乾': return family.equals("天田");
            case '愛': return family.equals("美樹原");
            case '望': return family.equals("清川");
            case '桜': return family.equals("真宮寺");
            case '圭': return family.equals("倉本");
            default: return false;
        }
    }

    static <T> Name match(String scan, List<T> hits, JapaneseTap.Rows<T> rows) {
        if (scan.length() < 2) return null;
        Name best = null;
        for (Name name = names.get(scan.charAt(0)); name != null; name = name.next) {
            int n = name.surface.length();
            if (best != null && best.surface.length() >= n || !scan.startsWith(name.surface)) continue;
            // 俺にゃもう… and …の中多くの… cross word boundaries.
            if (scan.startsWith("にゃもう") || scan.startsWith("にゃもっと") || scan.startsWith("にゃもの")
                    || scan.startsWith("中多く") || scan.startsWith("中多い")) continue;
            if (name.surface.equals("セワシ") && scan.startsWith("セワシい")) continue;
            if (n < scan.length()) {
                char after = scan.charAt(n);
                if (katakana(after) && katakana(scan.charAt(n - 1))) continue;
                if (Character.isIdeographic(after) && "君様殿達姉兄家氏嬢".indexOf(after) < 0
                        && !scan.startsWith("先生", n) && !scan.startsWith("先輩", n)
                        && !scan.startsWith("隊長", n) && !scan.startsWith("大佐", n)
                        && !fullName(name.surface, after) && !startsName(scan, n)) continue;
            }
            best = name;
        }
        if (best == null) return null;
        int n = best.surface.length();
        int nativeLength = hits.isEmpty() ? 0 : rows.surface(hits.get(0)).length();
        // A name followed by a title also disambiguates ordinary homophones
        // such as よつば (a four-leaf clover). Never replace a full hit.
        for (String suffix : suffixes) {
            if (nativeLength < n + suffix.length() && scan.startsWith(suffix, n)) {
                if (suffix.equals("ちゃん") && scan.startsWith("ちゃんと", n)) continue;
                return new Name(best, suffix);
            }
        }
        if (best.surface.equals("しず") || best.surface.equals("のび") || best.surface.equals("ちよ")) return null;
        return nativeLength < n ? best : null;
    }

    static {
        add("順平", "じゅんぺい", "Junpei");
        add("美鶴", "みつる", "Mitsuru");
        add("アイギス", "あいぎす", "Aigis");
        add("天田", "あまだ", "Amada");
        add("荒垣", "あらがき", "Aragaki");
        add("桐条", "きりじょう", "Kirijō");
        add("友近", "ともちか", "Tomochika");
        add("コロマル", "ころまる", "Koromaru");
        add("沙織", "さおり", "Saori");
        add("岳羽", "たけば", "Takeba");
        add("ニュクス", "にゅくす", "Nyx");
        add("伊織", "いおり", "Iori");
        add("明彦", "あきひこ", "Akihiko");
        add("綾時", "りょうじ", "Ryōji");
        add("宮本", "みやもと", "Miyamoto");
        add("理緒", "りお", "Rio");
        add("風花", "ふうか", "Fūka");
        add("山岸", "やまぎし", "Yamagishi");
        add("真田", "さなだ", "Sanada");
        add("真次郎", "しんじろう", "Shinjirō");
        add("幾月", "いくつき", "Ikutsuki");
        add("健二", "けんじ", "Kenji");
        add("結子", "ゆうこ", "Yūko");
        add("タルタロス", "たるたろす", "Tartarus");
        add("エリザベス", "えりざべす", "Elizabeth");
        add("テオドア", "ておどあ", "Theodore");
        add("千尋", "ちひろ", "Chihiro");
        add("パオフゥ", "ぱおふぅ", "Baofu");
        add("克哉", "かつや", "Katsuya");
        add("達哉", "たつや", "Tatsuya");
        add("南条", "なんじょう", "Nanjō");
        add("エリー", "えりー", "Elly");
        add("マーヤ", "まーや", "Maya");
        add("天野", "あまの", "Amano");
        add("舞耶", "まや", "Maya");
        add("ギンコ", "ぎんこ", "Ginko");
        add("栄吉", "えいきち", "Eikichi");
        add("周防", "すおう", "Suō");
        add("麗子", "れいこ", "Reiko");
        add("銀次", "ぎんじ", "Ginji");
        add("須藤", "すどう", "Sudō");
        add("竜蔵", "たつぞう", "Tatsuzō");
        add("新世塾", "しんせいじゅく", "Shinseijuku");
        add("七咲", "ななさき", "Nanasaki");
        add("梨穂子", "りほこ", "Rihoko");
        add("中多", "なかた", "Nakata");
        add("梅原", "うめはら", "Umehara");
        add("森島", "もりしま", "Morishima");
        add("絢辻", "あやつじ", "Ayatsuji");
        add("紗江", "さえ", "Sae");
        add("美也", "みや", "Miya");
        add("桜井", "さくらい", "Sakurai");
        add("棚町", "たなまち", "Tanamachi");
        add("正吉", "まさよし", "Masayoshi");
        add("藤崎", "ふじさき", "Fujisaki");
        add("詩織", "しおり", "Shiori");
        add("紐緒", "ひもお", "Himō");
        add("結奈", "ゆいな", "Yuina");
        add("美樹原", "みきはら", "Mikihara");
        add("如月", "きさらぎ", "Kisaragi");
        add("未緒", "みお", "Mio");
        add("虹野", "にじの", "Nijino");
        add("沙希", "さき", "Saki");
        add("清川", "きよかわ", "Kiyokawa");
        add("早乙女", "さおとめ", "Saotome");
        add("優美", "ゆみ", "Yumi");
        add("好雄", "よしお", "Yoshio");
        add("外井", "そとい", "Sotoi");
        add("雪之丞", "ゆきのじょう", "Yukinojō");
        add("古式", "こしき", "Koshiki");
        add("伊集院", "いじゅういん", "Ijūin");
        add("片桐", "かたぎり", "Katagiri");
        add("彩子", "あやこ", "Ayako");
        add("朝日奈", "あさひな", "Asahina");
        add("魅羅", "みら", "Mira");
        add("大神", "おおがみ", "Ōgami");
        add("一郎", "いちろう", "Ichirō");
        add("真宮寺", "しんぐうじ", "Shingūji");
        add("神崎", "かんざき", "Kanzaki");
        add("カンナ", "かんな", "Kanna");
        add("アイリス", "あいりす", "Iris");
        add("マリア", "まりあ", "Maria");
        add("紅蘭", "こうらん", "Kōran");
        add("米田", "よねだ", "Yoneda");
        add("藤枝", "ふじえだ", "Fujieda");
        add("華撃団", "かげきだん", "Combat Revue");
        add("帝撃", "ていげき", "Imperial Combat Revue (abbreviation)");
        add("光武", "こうぶ", "Kōbu");
        add("翔鯨丸", "しょうげいまる", "Shōgeimaru");
        add("ちよ", "ちよ", "Chiyo");
        add("しず", "しず", "Shizu");
        add("のび", "のび", "Nobi");
        add("セワシ", "せわし", "Sewashi");
        add("のび太", "のびた", "Nobita");
        add("ドラえもん", "どらえもん", "Doraemon");
        add("ジャイアン", "じゃいあん", "Gian");
        add("スネ夫", "すねお", "Suneo");
        add("ドラミ", "どらみ", "Dorami");
        add("出木杉", "できすぎ", "Dekisugi");
        add("のび助", "のびすけ", "Nobisuke");
        add("野比", "のび", "Nobi");
        add("剛田", "ごうだ", "Gōda");
        add("ジャイ子", "じゃいこ", "Jaiko");
        add("アーニャ", "あーにゃ", "Anya");
        add("ロイド", "ろいど", "Loid");
        add("フォージャー", "ふぉーじゃー", "Forger");
        add("フランキー", "ふらんきー", "Franky");
        add("ユーリ", "ゆーり", "Yuri");
        add("ベッキー", "べっきー", "Becky");
        add("ダミアン", "だみあん", "Damian");
        add("ヘンダーソン", "へんだーそん", "Henderson");
        add("ヨル", "よる", "Yor");
        add("イーデン", "いーでん", "Eden");
        add("エミール", "えみーる", "Emile");
        add("ドノバン", "どのばん", "Donovan");
        add("デズモンド", "でずもんど", "Desmond");
        add("シルヴィア", "しるゔぃあ", "Sylvia");
        add("ブライア", "ぶらいあ", "Briar");
        add("真琴", "まこと", "Makoto");
        add("千夏", "ちなつ", "Chinatsu");
        add("木幡", "こわた", "Kowata");
        add("倉本", "くらもと", "Kuramoto");
        add("犬養", "いぬかい", "Inukai");
        add("チト", "ちと", "Chito");
        add("杏子", "あんず", "Anzu");
        add("風香", "ふうか", "Fūka");
        add("恵那", "えな", "Ena");
        add("よつば", "よつば", "Yotsuba");
        add("みうら", "みうら", "Miura");
        add("綾瀬", "あやせ", "Ayase");
        add("木村", "きむら", "Kimura");
        add("黒沢", "くろさわ", "Kurosawa");
        add("谷崎", "たにざき", "Tanizaki");
        add("にゃも", "にゃも", "Nyamo");
        add("神楽", "かぐら", "Kagura");
        add("西表島", "いりおもてじま", "Iriomote Island");
        add("芹沢", "せりざわ", "Serizawa");
        add("イゴール", "いごーる", "Igor");
        add("平賀", "ひらが", "Hiraga");
        add("末光", "すえみつ", "Suemitsu");
        add("リサ", "りさ", "Lisa");
        add("塚原", "つかはら", "Tsukahara");
        add("珠閒瑠", "すまる", "Sumaru");
        add("千鶴", "ちづる", "Chizuru");
        add("西脇", "にしわき", "Nishiwaki");
        add("月光館", "げっこうかん", "Gekkōkan");
        add("ニャルラトホテプ", "にゃるらとほてぷ", "Nyarlathotep");
        add("松岡", "まつおか", "Matsuoka");
        add("タカヤ", "たかや", "Takaya");
        add("ベルベットルーム", "べるべっとるーむ", "Velvet Room");
        add("屋久島", "やくしま", "Yakushima");
        add("ポロニアンモール", "ぽろにあんもーる", "Paulownia Mall");
        add("牧村", "まきむら", "Makimura");
        add("水野", "みずの", "Mizuno");
        add("フィレモン", "ふぃれもん", "Philemon");
        add("小田桐", "おだぎり", "Odagiri");
        add("鳥海", "とりうみ", "Toriumi");
        add("長谷川", "はせがわ", "Hasegawa");
        add("杏奈", "あんな", "Anna");
        add("ストレガ", "すとれが", "Strega");
        add("ジニー", "じにー", "Ginny");
        add("トリッシュ", "とりっしゅ", "Trish");
        add("高橋", "たかはし", "Takahashi");
        add("田中", "たなか", "Tanaka");
        add("江戸川", "えどがわ", "Edogawa");
        add("麻希", "まき", "Maki");
        add("竜也", "たつや", "Tatsuya");
        add("杉本", "すぎもと", "Sugimoto");
        add("壬氏", "じんし", "Jinshi");
        add("猫猫", "まおまお", "Maomao");
        add("神取", "かんどり", "Kandori");
        add("神木", "かみき", "Kamiki");
        add("秋成", "あきなり", "Akinari");
        add("望美", "のぞみ", "Nozomi");
        add("美浜", "みはま", "Mihama");
    }
}
