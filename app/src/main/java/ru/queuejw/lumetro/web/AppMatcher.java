package ru.queuejw.lumetro.web;

import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ru.queuejw.lumetro.model.App;

/**
 * v4.2: 本机搜索原生面板的应用匹配器。算法与 AppListPanel.matchAppsFromAiQuery
 * 严格一致（用户定调的两层）：
 *   层1 完全命中：输入 == App 中文名 / 英文名 / 数字名 → tier 100000
 *   层2 首字母 + T9 兜底 + 点击积分 → tier 10000
 * Match 前去掉所有 Unicode 空白（微信输入法会自作主张加空格）。
 * 横屏物理九键仍走 AppListPanel.filterAppsByT9，不受影响。
 */
public final class AppMatcher {
    private AppMatcher() {}

    private static final Map<Character, Character> T9 = new HashMap<>();
    static {
        String[][] groups = {
                {"2", "ABC"}, {"3", "DEF"}, {"4", "GHI"}, {"5", "JKL"},
                {"6", "MNO"}, {"7", "PQRS"}, {"8", "TUV"}, {"9", "WXYZ"}
        };
        for (String[] g : groups) {
            char digit = g[0].charAt(0);
            String letters = g[1];
            for (char u : letters.toCharArray()) {
                T9.put(u, digit);
                T9.put(Character.toLowerCase(u), digit);
            }
        }
    }

    // 与 AppListPanel.polyphoneMap 对齐的高频多音字（保证首字母一致）
    private static final Map<String, String> POLYPHONE = new HashMap<>();
    static {
        String[][] pairs = {
                {"行","hang"},{"重","chong"},{"长","chang"},{"朝","chao"},{"会","hui"},
                {"都","dou"},{"间","jian"},{"调","diao"},{"弹","dan"},{"藏","cang"},
                {"单","dan"},{"区","qu"},{"仇","chou"},{"查","cha"},{"解","jie"},
                {"朴","piao"},{"翟","zhai"},{"曾","zeng"},{"万","wan"},{"尉","wei"},
                {"华","hua"},{"燕","yan"},{"冼","xian"},{"乐","le"},{"校","xiao"},
                {"便","bian"},{"省","sheng"},{"传","chuan"},{"还","hai"},{"空","kong"},
                {"落","luo"},{"蔓","man"},{"蒙","meng"},{"难","nan"},{"宁","ning"},
                {"片","pian"},{"强","qiang"},{"悄","qiao"},{"曲","qu"},{"少","shao"},
                {"舍","she"},{"什","shen"},{"似","si"},{"为","wei"},{"系","xi"},
                {"兴","xing"},{"要","yao"},{"应","ying"},{"正","zheng"},{"种","zhong"},
                {"转","zhuan"},{"地","di"},{"得","de"},{"的","de"},{"了","le"},
                {"着","zhe"},{"中","zhong"},{"国","guo"},{"银","yin"},{"发","fa"},
                {"干","gan"},{"给","gei"},{"更","geng"},{"好","hao"},{"和","he"},
                {"将","jiang"},{"觉","jue"},{"看","kan"},{"可","ke"},{"没","mei"},
                {"那","na"},{"哪","na"},{"期","qi"},{"亲","qin"},{"去","qu"},
                {"上","shang"},{"说","shuo"},{"同","tong"},{"下","xia"},{"先","xian"},
                {"小","xiao"},{"些","xie"},{"心","xin"},{"新","xin"},{"样","yang"},
                {"一","yi"},{"已","yi"},{"以","yi"},{"意","yi"},{"用","yong"},
                {"有","you"},{"又","you"},{"在","zai"},{"再","zai"},{"早","zao"},
                {"怎","zen"},{"这","zhe"},{"只","zhi"},{"知","zhi"},{"走","zou"}
        };
        for (String[] p : pairs) POLYPHONE.put(p[0], p[1]);
    }

    private static final HanyuPinyinOutputFormat PINYIN_FMT = new HanyuPinyinOutputFormat();
    static {
        PINYIN_FMT.setCaseType(HanyuPinyinCaseType.LOWERCASE);
        PINYIN_FMT.setToneType(HanyuPinyinToneType.WITHOUT_TONE);
        PINYIN_FMT.setVCharType(HanyuPinyinVCharType.WITH_V);
    }

    private static final class Cache {
        final String firstLetters;
        final String firstEncoded;
        Cache(String fl, String fe) { firstLetters = fl; firstEncoded = fe; }
    }

    private static List<String> pinyinChars(String text) {
        List<String> out = new ArrayList<>();
        for (char ch : text.toCharArray()) {
            String s = String.valueOf(ch);
            String mapped = POLYPHONE.get(s);
            if (mapped != null) { out.add(mapped); continue; }
            try {
                String[] arr = PinyinHelper.toHanyuPinyinStringArray(ch, PINYIN_FMT);
                if (arr != null && arr.length > 0) out.add(arr[0]);
                else out.add(s);
            } catch (Throwable t) {
                out.add(s);
            }
        }
        return out;
    }

    private static Cache cache(App app) {
        List<String> chars = pinyinChars(app.getMName() == null ? "" : app.getMName());
        StringBuilder fl = new StringBuilder();
        for (String c : chars) {
            if (!c.isEmpty()) fl.append(c.charAt(0));
        }
        return new Cache(fl.toString(), encodeT9(fl.toString()));
    }

    private static String encodeT9(String text) {
        StringBuilder sb = new StringBuilder();
        for (char c : text.toCharArray()) {
            Character d = T9.get(c);
            sb.append(d != null ? d.charValue() : c);
        }
        return sb.toString();
    }

    private static List<String> englishParts(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (c < 128 && Character.isLetter(c)) cur.append(c);
            else { if (cur.length() > 0) { parts.add(cur.toString()); cur.setLength(0); } }
        }
        if (cur.length() > 0) parts.add(cur.toString());
        return parts;
    }

    /** v7.56: 纯数字输入（如 "123"）与名称中的数字段（如 "交管12123"）匹配。 */
    private static int digitMatchBase(String nameLow, String q) {
        if (q.isEmpty()) return 0;
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c < '0' || c > '9') return 0;
        }
        int best = 0;
        int i = 0;
        while (i < nameLow.length()) {
            char ch = nameLow.charAt(i);
            if (ch >= '0' && ch <= '9') {
                int start = i;
                while (i < nameLow.length() && nameLow.charAt(i) >= '0' && nameLow.charAt(i) <= '9') i++;
                String seg = nameLow.substring(start, i);
                int s;
                if (seg.equals(q)) s = 50000;
                else if (seg.startsWith(q)) s = 30000;
                else if (seg.contains(q)) s = 20000;
                else s = 0;
                if (s > best) best = s;
            } else i++;
        }
        if (best == 0 && nameLow.contains(q)) best = 15000;
        return best;
    }

    /** 与 AppListPanel 两层匹配一致，返回排序后的应用（最多 50）。 */
    public static List<App> match(String query, List<App> apps) {
        List<App> empty = new ArrayList<>();
        if (apps == null || apps.isEmpty()) return empty;
        String raw = query == null ? "" : query.toLowerCase();
        StringBuilder clean = new StringBuilder();
        for (char c : raw.toCharArray()) {
            if (Character.isWhitespace(c) || c == '\u3000' || c == '\u00A0') continue;
            clean.append(c);
        }
        String q = clean.toString().replace('ü', 'v');
        if (q.isEmpty()) {
            List<App> all = new ArrayList<>(apps);
            Collections.sort(all, (a, b) -> a.getMName().compareTo(b.getMName()));
            return all.size() > 50 ? new ArrayList<>(all.subList(0, 50)) : all;
        }
        String t9 = encodeT9(q);

        final class Scored {
            final App app; final int score;
            Scored(App app, int score) { this.app = app; this.score = score; }
        }
        List<Scored> scored = new ArrayList<>();
        for (App app : apps) {
            Cache cache = cache(app);
            String nameLow = app.getMName() == null ? "" : app.getMName().toLowerCase();

            // 层1：完全命中
            boolean nameExactly = nameLow.equals(q);
            boolean englishExactly = false;
            for (String p : englishParts(app.getMName() == null ? "" : app.getMName())) {
                if (p.toLowerCase().equals(q)) { englishExactly = true; break; }
            }
            if (nameExactly || englishExactly) {
                scored.add(new Scored(app, 100000));
                continue;
            }

            // 层2：首字母 + T9 兜底
            int firstBase;
            if (cache.firstLetters.equals(q)) firstBase = 900;
            else if (cache.firstLetters.startsWith(q)) firstBase = 700 + q.length() * 10;
            else firstBase = 0;
            int t9Base;
            if (cache.firstEncoded.equals(t9)) t9Base = 600;
            else if (cache.firstEncoded.startsWith(t9)) t9Base = 450;
            else t9Base = 0;
            int digitBase = digitMatchBase(nameLow, q); // v7.56: 纯数字 → 名称数字段
            int base = Math.max(Math.max(firstBase, t9Base), digitBase);
            if (base > 0) scored.add(new Scored(app, 10000 + base));
        }
        scored.sort((x, y) -> Integer.compare(y.score, x.score));
        List<App> result = new ArrayList<>();
        for (Scored s : scored) {
            result.add(s.app);
            if (result.size() >= 50) break;
        }
        return result;
    }
}
