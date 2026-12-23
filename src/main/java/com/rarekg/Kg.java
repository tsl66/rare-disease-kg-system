package com.rarekg;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** 知识图谱模型：HPO-like 表型 DAG + 疾病-表型注释 + 基因-疾病真值边 + IC/ ancestors。 */
public final class Kg {
    public static final class Node {
        public final String id, type, name, alias, realId;
        public final int level;
        Node(String id, Map<String, Object> m) {
            this.id = id;
            this.type = Json.str(m.get("type"), "");
            this.name = Json.str(m.get("name"), id);
            this.alias = Json.str(m.get("alias"), "");
            this.realId = Json.str(m.get("real_id"), "");
            this.level = Json.integer(m.get("level"), 0);
        }
        public Map<String, Object> toJson() {
            Map<String, Object> o = Json.newMap();
            o.put("id", id); o.put("type", type); o.put("name", name);
            o.put("level", level);
            if (!alias.isEmpty()) o.put("alias", alias);
            if (!realId.isEmpty()) o.put("real_id", realId);
            return o;
        }
    }

    public static final class Task {
        public final String id, disease;
        public final List<String> pq, truth;
        public final int hops;
        public final String split;
        Task(String split, Map<String, Object> m) {
            this.split = split;
            this.id = Json.str(m.get("id"), "");
            this.disease = Json.str(m.get("disease"), "");
            this.pq = strList(m.get("Pq"));
            this.truth = strList(m.get("truth"));
            this.hops = Json.integer(m.get("hops"), 3);
        }
        public Map<String, Object> toJson() {
            Map<String, Object> o = Json.newMap();
            o.put("id", id); o.put("split", split); o.put("disease", disease);
            o.put("disease_name", KG == null ? "" : KG.nodeName(disease));
            o.put("alias", KG == null ? "" : KG.aliasOf(disease));
            o.put("Pq", pq); o.put("truth", truth); o.put("hops", hops);
            return o;
        }
        public Kg KG;
    }

    public final Map<String, Node> nodes = new LinkedHashMap<>();
    public final Map<String, List<String>> isA = new HashMap<>();
    public final Map<String, List<String>> children = new HashMap<>();
    public final Map<String, List<String>> phenoOfDisease = new HashMap<>();
    public final Map<String, List<String>> diseaseOfPheno = new HashMap<>();
    public final Map<String, List<String>> geneOfDisease = new HashMap<>();
    public final Map<String, List<String>> diseaseOfGene = new HashMap<>();
    public final Map<String, Set<String>> ancestors = new HashMap<>();
    public final Map<String, Double> ic = new HashMap<>();
    public final Map<String, List<Task>> tasks = new HashMap<>();
    public final List<String> fakeGenes = new ArrayList<>();
    public final List<String> fakeHp = new ArrayList<>();
    public final Map<String, Object> meta = Json.newMap();
    public double icMax = 1.0;
    public final Set<String> triples = new HashSet<>();

    private static List<String> strList(Object o) {
        List<String> out = new ArrayList<>();
        for (Object x : Json.list(o)) out.add(String.valueOf(x));
        return out;
    }

    private static Map<String, List<String>> mapLists(Object o) {
        Map<String, List<String>> m = new HashMap<>();
        for (Map.Entry<String, Object> e : Json.map(o).entrySet()) {
            m.put(e.getKey(), strList(e.getValue()));
        }
        return m;
    }

    public static Kg load(Path path) throws IOException {
        String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        return parse(Json.parse(text));
    }

    public static Kg parse(Object root) {
        Kg kg = new Kg();
        Map<String, Object> m = Json.map(root);
        for (Map.Entry<String, Object> e : Json.map(m.get("nodes")).entrySet()) {
            kg.nodes.put(e.getKey(), new Node(e.getKey(), Json.map(e.getValue())));
        }
        kg.isA.putAll(mapLists(m.get("is_a")));
        kg.children.putAll(mapLists(m.get("children")));
        kg.phenoOfDisease.putAll(mapLists(m.get("pheno_of_disease")));
        kg.diseaseOfPheno.putAll(mapLists(m.get("disease_of_pheno")));
        kg.geneOfDisease.putAll(mapLists(m.get("gene_of_disease")));
        kg.diseaseOfGene.putAll(mapLists(m.get("disease_of_gene")));
        for (Map.Entry<String, Object> e : Json.map(m.get("ancestors")).entrySet()) {
            kg.ancestors.put(e.getKey(), new HashSet<>(strList(e.getValue())));
        }
        for (Map.Entry<String, Object> e : Json.map(m.get("ic")).entrySet()) {
            kg.ic.put(e.getKey(), Json.num(e.getValue(), 0));
        }
        kg.icMax = Json.num(m.get("ic_max"), 1.0);
        kg.fakeGenes.addAll(strList(m.get("fake_genes")));
        kg.fakeHp.addAll(strList(m.get("fake_hp")));
        kg.meta.putAll(Json.map(m.get("meta")));
        for (Map.Entry<String, Object> e : Json.map(m.get("tasks")).entrySet()) {
            String split = e.getKey();
            List<Task> ts = new ArrayList<>();
            for (Object o : Json.list(e.getValue())) {
                Task t = new Task(split, Json.map(o));
                t.KG = kg;
                ts.add(t);
            }
            kg.tasks.put(split, ts);
        }
        for (Map.Entry<String, List<String>> e : kg.phenoOfDisease.entrySet()) {
            for (String p : e.getValue()) kg.triples.add(e.getKey() + "|has_phenotype|" + p);
        }
        for (Map.Entry<String, List<String>> e : kg.geneOfDisease.entrySet()) {
            for (String d : e.getValue()) kg.triples.add(e.getKey() + "|causes|" + d);
        }
        return kg;
    }

    public String nodeName(String id) {
        Node n = nodes.get(id);
        return n == null ? id : n.name;
    }

    public String aliasOf(String id) {
        Node n = nodes.get(id);
        return n == null ? "" : n.alias;
    }

    public String typeOf(String id) {
        Node n = nodes.get(id);
        return n == null ? "" : n.type;
    }

    public double ic(String id) { return ic.getOrDefault(id, 0.0); }

    /** 最近公共祖先（按 IC 最大取）。 */
    public String mica(String p, String q) {
        Set<String> ap = ancestors.getOrDefault(p, Collections.singleton(p));
        Set<String> aq = ancestors.getOrDefault(q, Collections.singleton(q));
        String best = null;
        double bestIc = -1;
        for (String x : ap) {
            if (aq.contains(x)) {
                double v = ic(x);
                if (v > bestIc) { bestIc = v; best = x; }
            }
        }
        return best;
    }

    /** 表型 v 相对患者表型集 Pq 的 Resnik 相似度（IC(MICA) 平均）。 */
    public double resnik(List<String> pq, String v) {
        if (!"P".equals(typeOf(v))) return 0.0;
        double sum = 0;
        int cnt = 0;
        for (String p : pq) {
            String mm = mica(p, v);
            if (mm != null) { sum += ic(mm); cnt++; }
        }
        return cnt == 0 ? 0.0 : sum / cnt;
    }

    /** 疾病 d 的 Phenomizer best-match-average 相似度。 */
    public double disSim(List<String> pq, String d) {
        List<String> phen = phenoOfDisease.getOrDefault(d, Collections.emptyList());
        if (phen.isEmpty()) return 0.0;
        double sum = 0;
        for (String p : pq) {
            double best = 0;
            for (String q : phen) {
                String mm = mica(p, q);
                if (mm != null) best = Math.max(best, ic(mm));
            }
            sum += best;
        }
        return sum / pq.size();
    }

    /** 节点详情 + 邻接边（供图谱浏览器）。 */
    public Map<String, Object> nodeDetail(String id) {
        Node n = nodes.get(id);
        Map<String, Object> out = Json.newMap();
        if (n == null) {
            out.put("found", false); out.put("id", id);
            return out;
        }
        out.put("found", true);
        out.put("node", n.toJson());
        out.put("ic", ic(id));
        List<Object> edges = Json.newList();
        addEdges(edges, isA.getOrDefault(id, Collections.emptyList()), "is_a", "parent");
        addEdges(edges, children.getOrDefault(id, Collections.emptyList()), "is_a_rev", "child");
        addEdges(edges, diseaseOfPheno.getOrDefault(id, Collections.emptyList()), "has_phenotype_rev", "disease");
        addEdges(edges, phenoOfDisease.getOrDefault(id, Collections.emptyList()), "has_phenotype", "phenotype");
        addEdges(edges, diseaseOfGene.getOrDefault(id, Collections.emptyList()), "causes_rev", "disease");
        addEdges(edges, geneOfDisease.getOrDefault(id, Collections.emptyList()), "causes", "gene");
        out.put("edges", edges);
        return out;
    }

    private void addEdges(List<Object> out, List<String> ids, String rel, String dir) {
        for (String id : ids) {
            Map<String, Object> e = Json.newMap();
            e.put("from", id); e.put("relation", rel); e.put("direction", dir);
            e.put("name", nodeName(id)); e.put("type", typeOf(id));
            out.add(e);
        }
    }

    /** 后端的真实病例列表（与报告 §10 一致）。 */
    public List<Object> realCases() {
        List<Object> out = Json.newList();
        for (String split : new String[]{"test", "val", "train"}) {
            for (Task t : tasks.getOrDefault(split, Collections.emptyList())) {
                Node d = nodes.get(t.disease);
                if (d != null && !d.alias.isEmpty()) {
                    out.add(t.toJson());
                }
            }
        }
        return out;
    }
}
