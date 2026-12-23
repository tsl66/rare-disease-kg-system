package com.rarekg;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.*;

/** LLM 受限三件套（动作提案 / 路径打分 / 中文解释）+ 官方本体幻觉裁决器。
 *  确定性模拟，MD5 哈希与 Python 版 SimulatedLLM 同构，逐位可复现、无需 API Key。 */
public final class LlmSimulator {
    private final Kg kg;
    public final double hallucinationRate;
    public final double missRate;
    public final String salt;
    public final Set<String> fakePool = new HashSet<>();
    public final Map<String, Integer> calls = new LinkedHashMap<>();

    public LlmSimulator(Kg kg, double hallucinationRate, double missRate, String salt) {
        this.kg = kg;
        this.hallucinationRate = hallucinationRate;
        this.missRate = missRate;
        this.salt = salt;
        this.fakePool.addAll(kg.fakeGenes);
        calls.put("propose", 0); calls.put("reward", 0);
        calls.put("explain", 0); calls.put("fake", 0);
    }

    /** 与 Python hashlib.md5(h)[:8] / 2^32 一致的确定性 [0,1) 映射。 */
    public static double u(String h) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(h.getBytes(StandardCharsets.UTF_8));
            long v = 0;
            for (int i = 0; i < 4; i++) v = (v << 8) | (d[i] & 0xffL);
            return v / 4294967296.0;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private double r(String key) { return u(salt + "|" + key); }
    private void inc(String key) { calls.put(key, calls.getOrDefault(key, 0) + 1); }

    /** ① 动作提案：按幻觉率在疾病→基因处编造不存在的基因节点。 */
    public List<String> proposeFakeGenes(String disease) {
        inc("propose");
        List<String> out = new ArrayList<>();
        if (fakePool.isEmpty()) return out;
        if (r("fake|" + disease) < hallucinationRate) {
            int idx = (int) Math.floor(r("pick|" + disease) * fakePool.size()) % fakePool.size();
            out.add(new ArrayList<>(fakePool).get(idx));
            inc("fake");
        }
        return out;
    }

    /** 漏检：以 missRate 概率遗漏一条真边。 */
    public boolean willMiss(String disease, String gene) {
        return r("miss|" + disease + "|" + gene) < missRate;
    }

    /** ② 路径 reward：编造基因被虚高打分，挤占真值排名。 */
    public double pathReward(SearchEngine.Path path, boolean selfIsFake) {
        inc("reward");
        double x = r("reward|" + String.join("|", path.nodes));
        return selfIsFake ? (1.12 + 0.18 * x) : (0.9 + 0.2 * x);
    }

    /** ③ 中文推理链解释；高幻觉率时插入编造词条（可被裁决器检出）。 */
    public String explain(SearchEngine.Path path, List<String> pq) {
        inc("explain");
        List<String> phens = new ArrayList<>(), dis = new ArrayList<>(), genes = new ArrayList<>();
        for (String n : path.nodes) {
            String t = kg.typeOf(n);
            if ("P".equals(t)) phens.add(n);
            else if ("D".equals(t)) dis.add(n);
            else if ("G".equals(t)) genes.add(n);
        }
        List<String> parts = new ArrayList<>();
        parts.add("患者出现 " + String.join(", ", pq.subList(0, Math.min(2, pq.size()))) + " 等表型");
        if (!phens.isEmpty()) parts.add("沿 is_a 上溯至祖先表型 " + phens.get(phens.size() - 1));
        if (!dis.isEmpty()) {
            String d = dis.get(dis.size() - 1);
            parts.add("关联到疾病 " + d + "（" + kg.nodeName(d) + "）");
        }
        if (!genes.isEmpty()) {
            String g = genes.get(genes.size() - 1);
            parts.add("该疾病由 " + g + "（" + kg.nodeName(g) + "）导致");
        }
        if (r("expl|" + String.join("|", path.nodes)) < hallucinationRate && !kg.fakeHp.isEmpty()) {
            parts.add("，此外 " + kg.fakeHp.get(0) + " 也与本病高度相关");
        }
        return String.join(" → ", parts) + "。";
    }

    /** 幻觉裁决器：所有结构类幻觉用官方 KG 硬判定。 */
    public static final class Arbiter {
        private final Kg kg;
        public final Map<String, Integer> stats = new LinkedHashMap<>();
        public final List<String> blockedIds = new ArrayList<>();
        public Arbiter(Kg kg) {
            this.kg = kg;
            stats.put("checked", 0); stats.put("blocked", 0); stats.put("soft", 0);
        }
        private void bump(String k, int delta) { stats.put(k, stats.getOrDefault(k, 0) + delta); }
        public boolean nodeExists(String id) {
            bump("checked", 1);
            boolean ok = kg.nodes.containsKey(id);
            if (!ok) { bump("blocked", 1); blockedIds.add(id); }
            return ok;
        }
        public boolean tripleExists(String h, String rel, String t) {
            bump("checked", 1);
            boolean ok = kg.triples.contains(h + "|" + rel + "|" + t);
            if (!ok) bump("blocked", 1);
            return ok;
        }
        public Map<String, Object> auditExplanation(String text) {
            Matcher m = Pattern.compile("(?:HP|OMIM|ORPHA|NCBIGene):\\d+").matcher(text == null ? "" : text);
            List<String> ids = new ArrayList<>(), bad = new ArrayList<>();
            while (m.find()) {
                String id = m.group();
                ids.add(id);
                if (!kg.nodes.containsKey(id)) bad.add(id);
            }
            bump("soft", bad.size());
            Map<String, Object> o = Json.newMap();
            o.put("total", ids.size());
            o.put("hallucinated", bad);
            o.put("hallucination_rate", ids.isEmpty() ? 0.0 : (double) bad.size() / ids.size());
            return o;
        }
        public Map<String, Object> stats() { return new LinkedHashMap<>(stats); }
    }
}
