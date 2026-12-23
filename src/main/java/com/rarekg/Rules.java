package com.rarekg;

import java.util.*;

/** R1-R4 专家规则 + 7 维路径特征（对应 DESIGN.md §7.2 / 报告 §8）。
 *  结论：只做安全过滤(R3/R4)，不做重排惩罚(R2，误伤多效性真值基因)。 */
public final class Rules {
    public static final String[] FEATURE_NAMES = {
        "hops", "cost", "avg_ic", "min_ic", "pheno_cov", "dis_gene_cnt", "n_diseases"
    };

    private final Kg kg;
    public Rules(Kg kg) { this.kg = kg; }

    public double[] features(SearchEngine.Path path, List<String> pq) {
        List<String> phens = new ArrayList<>();
        for (String n : path.nodes) if ("P".equals(kg.typeOf(n))) phens.add(n);
        double sumIc = 0, minIc = Double.MAX_VALUE;
        for (String p : phens) {
            double v = kg.ic(p);
            sumIc += v;
            if (v < minIc) minIc = v;
        }
        if (phens.isEmpty()) minIc = 0;
        Set<String> qset = new HashSet<>(pq);
        int hit = 0;
        for (String p : phens) if (qset.contains(p)) hit++;
        double cov = hit / (double) Math.max(1, pq.size());
        int disGeneCnt = 1;
        for (String d : path.diseases) {
            disGeneCnt = Math.max(disGeneCnt, kg.geneOfDisease.getOrDefault(d, Collections.emptyList()).size());
        }
        Set<String> udis = new HashSet<>(path.diseases);
        return new double[]{
            path.edges.size(), path.g,
            phens.isEmpty() ? 0.0 : sumIc / phens.size(), minIc, cov,
            Math.min(disGeneCnt, 20), udis.size()
        };
    }

    public static Set<String> anchorBlacklist(Kg kg, int threshold) {
        Set<String> bad = new HashSet<>();
        for (Map.Entry<String, List<String>> e : kg.diseaseOfPheno.entrySet()) {
            if (e.getValue().size() > threshold) bad.add(e.getKey());
        }
        return bad;
    }

    public static boolean r3Keep(Kg kg, SearchEngine.Path path, List<String> pq) {
        Set<String> q = new HashSet<>(pq);
        for (String n : path.nodes) if ("P".equals(kg.typeOf(n)) && q.contains(n)) return true;
        return false;
    }

    /** R4 包含式疾病过滤：疾病表型须与查询表型祖先有交集（非 Jaccard）。 */
    public static boolean r4Keep(Kg kg, SearchEngine.Path path, List<String> pq) {
        Set<String> qAnc = new HashSet<>();
        for (String p : pq) qAnc.addAll(kg.ancestors.getOrDefault(p, Collections.singleton(p)));
        for (String d : path.diseases) {
            for (String p : kg.phenoOfDisease.getOrDefault(d, Collections.emptyList())) {
                if (qAnc.contains(p)) return true;
            }
        }
        return path.diseases.isEmpty();
    }

    public static double r2Penalty(Kg kg, String gene, int threshold) {
        return kg.diseaseOfGene.getOrDefault(gene, Collections.emptyList()).size() > threshold ? 0.5 : 1.0;
    }

    /** 返回过滤后的路径及其权重乘子。 */
    public List<Object[]> filter(List<SearchEngine.Path> paths, List<String> pq,
                                 boolean useR3, boolean useR4, boolean useR2) {
        List<Object[]> out = new ArrayList<>();
        for (SearchEngine.Path p : paths) {
            if (useR3 && !r3Keep(kg, p, pq)) continue;
            if (useR4 && !r4Keep(kg, p, pq)) continue;
            out.add(new Object[]{p, useR2 ? r2Penalty(kg, p.target(), 5) : 1.0});
        }
        return out;
    }
}
