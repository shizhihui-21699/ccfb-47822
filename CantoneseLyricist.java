import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * 粤语填词助手(Cantopop lyric-fitting assistant)
 *
 * 流程:作曲给出旋律(音高+节奏,按字位组织,支持一字多音的拖腔),
 * “模型”按主题生成大量候选词句(带粤拼标注),本程序用集束搜索(beam search)
 * 找出整首歌的最佳组合。
 *
 * 评分 = 协音(字的声调走向 vs 所配音符的升降)+ 语义相关度
 *      + 押韵(粤语韵部,非普通话)+ 上下句意象连贯。
 *
 * 副歌反复:同一旋律再次出现(REUSE)时另填新词,每句各自对同一旋律协音,
 * 且共用韵脚标记,保证换词后仍押同一韵部。
 *
 * 用法: java CantoneseLyricist [旋律文件] [候选词句文件]
 *       缺省读取 ./melody.txt 与 ./candidates.txt
 */
public class CantoneseLyricist {

    /* ==================== 一、粤语九声声调模型 ====================
     * 粤拼声调 1-9,每个声调用 [起点音高, 终点音高](1-5 度)描写调形:
     *   1 阴平 55 高平    2 阴上 25 高升    3 阴去 33 中平
     *   4 阳平 21 低降    5 阳上 13 低升    6 阳去 22 低平
     *   7 阴入 5 / 8 中入 3 / 9 阳入 2 —— 调形同 1/3/6,但短促(入声),
     *   不宜拖长,更不宜一字拖多音。
     */
    static final double[][] CONTOUR = {
            {},
            {5, 5}, // 1 阴平
            {2, 5}, // 2 阴上
            {3, 3}, // 3 阴去
            {2, 1}, // 4 阳平
            {1, 3}, // 5 阳上
            {2, 2}, // 6 阳去
            {5, 5}, // 7 阴入
            {3, 3}, // 8 中入
            {2, 2}, // 9 阳入
    };
    static final String[] TONE_NAME = {"", "阴平", "阴上", "阴去", "阳平", "阳上", "阳去", "阴入", "中入", "阳入"};

    static boolean checked(int tone) { return tone >= 7; }   // 入声(促声)

    /* ==================== 二、评分权重 ==================== */
    static final double W_TONE = 3.0;        // 协音(最重要,倒字不可接受)
    static final double W_SEM  = 1.0;        // 语义(模型给的主题相关度)
    static final double W_LINK = 0.2;        // 上下句意象连贯(每个共同意象)
    static final double RHYME_BONUS   =  1.5; // 押韵成功
    static final double RHYME_PENALTY = -2.0; // 应押未押
    static final int    BEAM = 400;          // 集束宽度

    /* ==================== 三、音节与韵部 ==================== */
    static final class Syl {
        final String ch, jyut;
        final int tone;
        final String rhyme;                  // 韵部编码
        Syl(String ch, String jyut) {
            this.ch = ch;
            this.jyut = jyut;
            this.tone = jyut.charAt(jyut.length() - 1) - '0';
            this.rhyme = rhymeGroup(jyut.substring(0, jyut.length() - 1));
        }
    }

    static final String[] INITIALS = {
            "gw", "kw", "ng",
            "b", "p", "m", "f", "d", "t", "n", "l",
            "g", "k", "h", "w", "z", "c", "s", "j"
    };

    /**
     * 由韵母求韵部:主元音 + 韵尾类。
     * 韵尾按发音部位归类,同部位的鼻音/塞音相押(-m/-p、-n/-t、-ng/-k),
     * 这是粤语押韵的惯例(如「心 sam1」可押「十 sap6」之外的 -m 韵字;
     * 「八 baat3」与「发 faat3」同部)。
     */
    static String rhymeGroup(String fin) {
        if (fin.equals("m") || fin.equals("ng")) return fin;   // 自成音节
        for (String ini : INITIALS) {
            if (fin.startsWith(ini) && fin.length() > ini.length()) {
                fin = fin.substring(ini.length());
                break;
            }
        }
        String vowel;
        if (fin.startsWith("aa"))      vowel = "aa";
        else if (fin.startsWith("eo")) vowel = "eo";
        else if (fin.startsWith("oe")) vowel = "oe";
        else if (fin.startsWith("yu")) vowel = "yu";
        else                           vowel = fin.substring(0, 1);
        String coda = fin.substring(vowel.length());
        String cls;
        switch (coda) {
            case "":            cls = "0";  break;
            case "i":           cls = "i";  break;
            case "u":           cls = "u";  break;
            case "m": case "p": cls = "m";  break;
            case "n": case "t": cls = "n";  break;
            case "ng": case "k": cls = "ng"; break;
            default:            cls = coda;
        }
        return vowel + cls;
    }

    /* ==================== 四、候选词句(“模型”的产物) ==================== */
    static final class Phrase {
        String text;
        List<Syl> syls;
        double sem;                 // 主题相关度 0-1(由生成模型给出)
        Set<String> tags;           // 意象标签(用于上下句连贯)
        String jyutping() {
            StringBuilder b = new StringBuilder();
            for (Syl s : syls) { if (b.length() > 0) b.append(' '); b.append(s.jyut); }
            return b.toString();
        }
    }

    /* ==================== 五、旋律 ==================== */
    static final class Slot {
        int[] notes;   // 一个字位所配的音;长度>1 即拖腔(一字多音)
        double beats;
    }
    static final class Line {
        String section;
        List<Slot> slots = new ArrayList<>();
        char rhyme;    // 韵脚标记:同一字母的句末须押同一韵部;0 = 不押
    }

    static List<Line> parseMelody(Path path) throws IOException {
        List<Line> lines = new ArrayList<>();
        Map<String, List<Line>> sections = new LinkedHashMap<>();
        String section = "";
        for (String raw : Files.readAllLines(path)) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String[] tok = s.split("\\s+");
            switch (tok[0]) {
                case "SECTION":
                    section = tok[1];
                    break;
                case "REUSE": {   // 副歌反复:旋律再来一遍,另填新词
                    List<Line> orig = sections.get(tok[1]);
                    if (orig == null) throw new IllegalArgumentException("REUSE 了未定义的段落: " + tok[1]);
                    for (Line l : orig) {
                        Line c = new Line();
                        c.section = l.section + "(反复)";
                        c.slots = l.slots;
                        c.rhyme = l.rhyme;   // 共用韵脚标记 → 换词仍须同韵部
                        lines.add(c);
                    }
                    break;
                }
                case "LINE": {
                    Line l = new Line();
                    l.section = section;
                    for (int i = 1; i < tok.length; i++) {
                        String t = tok[i];
                        if (t.startsWith("R=")) { l.rhyme = t.charAt(2); continue; }
                        String[] nb = t.split(":");
                        Slot slot = new Slot();
                        slot.beats = Double.parseDouble(nb[1]);
                        String[] ns = nb[0].split(",");
                        slot.notes = new int[ns.length];
                        for (int j = 0; j < ns.length; j++) slot.notes[j] = Integer.parseInt(ns[j]);
                        l.slots.add(slot);
                    }
                    lines.add(l);
                    sections.computeIfAbsent(section, k -> new ArrayList<>()).add(l);
                    break;
                }
                default:
                    throw new IllegalArgumentException("无法识别的旋律指令: " + s);
            }
        }
        return lines;
    }

    static List<Phrase> parseCandidates(Path path) throws IOException {
        List<Phrase> out = new ArrayList<>();
        for (String raw : Files.readAllLines(path)) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String[] f = s.split("\\|");
            Phrase p = new Phrase();
            p.text = f[0].trim();
            String[] js = f[1].trim().split("\\s+");
            List<String> chars = new ArrayList<>();
            p.text.codePoints().forEach(cp -> chars.add(new String(Character.toChars(cp))));
            if (chars.size() != js.length)
                throw new IllegalArgumentException("字数与粤拼数不符: " + s);
            p.syls = new ArrayList<>();
            for (int i = 0; i < js.length; i++) p.syls.add(new Syl(chars.get(i), js[i]));
            p.sem = Double.parseDouble(f[2].trim());
            p.tags = new HashSet<>();
            if (f.length > 3) for (String t : f[3].split(",")) p.tags.add(t.trim());
            out.add(p);
        }
        return out;
    }

    /* ==================== 六、协音评分 ==================== */

    /**
     * 方向匹配:声调走向 vs 旋律走向。
     * 同向 1.0;一方为平 0.65;反向即「倒字」,给负分(调差越大罚越重)。
     */
    static double dirScore(double toneDiff, double melDiff) {
        int td = toneDiff > 0.5 ? 1 : toneDiff < -0.5 ? -1 : 0;
        int md = melDiff > 0 ? 1 : melDiff < 0 ? -1 : 0;
        if (td == md) return 1.0;
        if (td == 0 || md == 0) return 0.65;
        return -0.3 * Math.min(1.0, Math.abs(toneDiff) / 2.0);
    }

    /**
     * 一句候选词对一行旋律的协音分(0~1,可能为负)。
     *  (a) 字内:单音字任何调形皆可;拖腔(一字多音)要求调形走向与音符走向一致,
     *      入声字短促,拖腔减半、长拖再罚。
     *  (b) 绝对高度(弱约束):高平调宜配高音区,低调宜配低音区。
     *  (c) 字间:前字收音 vs 本字起音的走向,对照两音之间的级进方向 —— 倒字在此现形。
     */
    static double toneFit(Phrase p, Line l, int lo, int hi, List<String> warn) {
        double raw = 0, max = 0;
        int n = p.syls.size();
        for (int i = 0; i < n; i++) {
            Syl y = p.syls.get(i);
            Slot s = l.slots.get(i);
            double[] c = CONTOUR[y.tone];

            // (a) 字内:单音或拖腔
            double m;
            if (s.notes.length == 1) {
                m = 1.0;
                if (checked(y.tone) && s.beats >= 2) m = 0.7;      // 入声不宜长拖
            } else {
                m = dirScore(c[1] - c[0], s.notes[s.notes.length - 1] - s.notes[0]);
                if (checked(y.tone)) m *= 0.5;                     // 入声不宜拖腔
                if (m < 0.3 && warn != null)
                    warn.add(String.format("    拖腔不协:「%s」(%s, %s)拖 %d→%d",
                            y.ch, y.jyut, TONE_NAME[y.tone],
                            s.notes[0], s.notes[s.notes.length - 1]));
            }
            raw += m; max += 1;

            // (b) 绝对高度(弱)
            double avg = 0;
            for (int v : s.notes) avg += v;
            avg /= s.notes.length;
            double noteH = hi == lo ? 0.5 : (avg - lo) / (hi - lo);
            raw += 0.15 * (1 - Math.abs((c[0] + c[1]) / 10.0 - noteH));
            max += 0.15;

            // (c) 字间过渡
            if (i > 0) {
                double[] pc = CONTOUR[p.syls.get(i - 1).tone];
                Slot ps = l.slots.get(i - 1);
                double d = dirScore(c[0] - pc[1], s.notes[0] - ps.notes[ps.notes.length - 1]);
                raw += d; max += 1;
                if (d < 0.3 && warn != null)
                    warn.add(String.format("    倒字风险:「%s%s」(%s %s,%s→%s)配音 %d→%d",
                            p.syls.get(i - 1).ch, y.ch,
                            p.syls.get(i - 1).jyut, y.jyut,
                            TONE_NAME[p.syls.get(i - 1).tone], TONE_NAME[y.tone],
                            ps.notes[ps.notes.length - 1], s.notes[0]));
            }
        }
        return raw / max;
    }

    /* ==================== 七、集束搜索 ==================== */
    static final class State {
        double score;
        double toneAcc, semAcc, rhymeAcc, linkAcc;   // 分项累计,供汇总
        List<Phrase> picks = new ArrayList<>();
        Map<Character, String> keys = new HashMap<>(); // 韵脚标记 → 已定韵部
        Set<String> used = new HashSet<>();            // 全歌不重复用同一句
        Set<String> lastTags = Collections.emptySet();
        State copy() {
            State s = new State();
            s.score = score;
            s.toneAcc = toneAcc; s.semAcc = semAcc; s.rhymeAcc = rhymeAcc; s.linkAcc = linkAcc;
            s.picks = new ArrayList<>(picks);
            s.keys = new HashMap<>(keys);
            s.used = new HashSet<>(used);
            s.lastTags = lastTags;
            return s;
        }
    }

    /** 用一行旋律的所有候选扩展集束;allowRhymeMismatch=false 时押韵为硬约束 */
    static List<State> expand(List<State> beam, List<Phrase> cands, Line l,
                              int lo, int hi, boolean allowRhymeMismatch) {
        List<State> next = new ArrayList<>();
        for (State st : beam) {
            for (Phrase p : cands) {
                if (st.used.contains(p.text)) continue;
                double fit = toneFit(p, l, lo, hi, null);
                double tone = W_TONE * fit;
                double sem  = W_SEM * p.sem;
                long shared = p.tags.stream().filter(st.lastTags::contains).count();
                double link = W_LINK * Math.min(2, shared);

                State ns = st.copy();
                double rhyme = 0;
                if (l.rhyme != 0) {
                    String k = p.syls.get(p.syls.size() - 1).rhyme;
                    String want = st.keys.get(l.rhyme);
                    if (want == null) ns.keys.put(l.rhyme, k);            // 首次定韵
                    else if (want.equals(k)) rhyme = RHYME_BONUS;
                    else if (!allowRhymeMismatch) continue;               // 不押:淘汰
                    else rhyme = RHYME_PENALTY;                           // 降级:扣分
                }
                ns.score   = st.score + tone + sem + link + rhyme;
                ns.toneAcc = st.toneAcc + tone;
                ns.semAcc  = st.semAcc + sem;
                ns.linkAcc = st.linkAcc + link;
                ns.rhymeAcc= st.rhymeAcc + rhyme;
                ns.picks.add(p);
                ns.used.add(p.text);
                ns.lastTags = p.tags;
                next.add(ns);
            }
        }
        return next;
    }

    public static void main(String[] args) throws IOException {
        Path melodyPath = Paths.get(args.length > 0 ? args[0] : "melody.txt");
        Path candPath   = Paths.get(args.length > 1 ? args[1] : "candidates.txt");
        List<Line> lines = parseMelody(melodyPath);
        List<Phrase> bank = parseCandidates(candPath);

        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        for (Line l : lines) for (Slot s : l.slots) for (int v : s.notes) {
            lo = Math.min(lo, v); hi = Math.max(hi, v);
        }

        Map<Integer, List<Phrase>> byLen = new HashMap<>();
        for (Phrase p : bank) byLen.computeIfAbsent(p.syls.size(), k -> new ArrayList<>()).add(p);

        System.out.println("旋律共 " + lines.size() + " 句,候选词句 " + bank.size() + " 条,音域 "
                + lo + "-" + hi + "\n");

        List<State> beam = new ArrayList<>();
        beam.add(new State());
        for (Line l : lines) {
            List<Phrase> cands = byLen.getOrDefault(l.slots.size(), Collections.emptyList());
            if (cands.isEmpty())
                throw new IllegalStateException("没有 " + l.slots.size() + " 字的候选句,请让模型补生成");
            // 押韵是硬约束:韵部已定却不押的候选直接淘汰;
            // 仅当集束被清空(候选库实在太穷)时才降级为扣分项。
            List<State> next = expand(beam, cands, l, lo, hi, false);
            if (next.isEmpty()) next = expand(beam, cands, l, lo, hi, true);
            next.sort((a, b) -> Double.compare(b.score, a.score));
            if (next.size() > BEAM) next = new ArrayList<>(next.subList(0, BEAM));
            beam = next;
        }

        State best = beam.get(0);

        /* ==================== 八、输出 ==================== */
        System.out.println("================ 最佳填词方案 ================");
        String curSec = null;
        double fitSum = 0;
        int warnCount = 0;
        Map<Character, List<String>> rhymeEndings = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            Line l = lines.get(i);
            Phrase p = best.picks.get(i);
            if (!Objects.equals(curSec, l.section)) {
                curSec = l.section;
                System.out.println("\n【" + curSec + "】");
            }
            List<String> warn = new ArrayList<>();
            double fit = toneFit(p, l, lo, hi, warn);
            fitSum += fit;
            warnCount += warn.size();
            String rhymeInfo = "";
            if (l.rhyme != 0) {
                Syl last = p.syls.get(p.syls.size() - 1);
                rhymeInfo = String.format("  韵[%c:%s]", l.rhyme, last.rhyme);
                rhymeEndings.computeIfAbsent(l.rhyme, k -> new ArrayList<>())
                        .add(last.ch + " " + last.jyut);
            }
            System.out.printf("%s%n  %s   协音 %.0f%%%s%n", p.text, p.jyutping(), fit * 100, rhymeInfo);
            for (String w : warn) System.out.println(w);
        }

        System.out.println("\n================ 评分汇总 ================");
        System.out.printf("协音 %6.2f + 语义 %5.2f + 押韵 %5.2f + 连贯 %4.2f = 总分 %6.2f%n",
                best.toneAcc, best.semAcc, best.rhymeAcc, best.linkAcc, best.score);
        System.out.printf("平均协音 %.0f%%,倒字/拖腔警告 %d 处%n", fitSum / lines.size() * 100, warnCount);
        System.out.println("韵部安排:");
        for (Map.Entry<Character, List<String>> e : rhymeEndings.entrySet())
            System.out.println("  韵脚 " + e.getKey() + " → 韵部 " + best.keys.get(e.getKey())
                    + "(" + String.join("、", e.getValue()) + ")");

        System.out.println("\n备选方案总分(前 3):");
        for (int i = 0; i < Math.min(3, beam.size()); i++)
            System.out.printf("  %d. %.2f%n", i + 1, beam.get(i).score);
    }
}
