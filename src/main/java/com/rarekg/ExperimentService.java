package com.rarekg;

import java.util.*;

/** 实验编排服务：预算扫描 / 幻觉消融 / 12 配置矩阵 / GA / ML 评估，全部由 Java 后端实时计算。 */
public final class ExperimentService {
    public static final SearchEngine.Params H0 = new SearchEngine.Params(0, 1, 0, 0, 2, 0, 0);
    public static final SearchEngine.Params H1 = new SearchEngine.Params(0, 1, 1, 0, 2, 0, 0);
    public static final SearchEngine.Params H3 = new SearchEngine.Params(0.4, 1, 1, 0.5, 2, 0, 0);
    public static final SearchEngine.Params HGA = new SearchEngine.Params(1.35, 0.90, 0.16, 0.0, 2, 0, 0);

    private final Kg kg;
    private final SearchEngine engine;
    private final Rules rules;
    private final MlClassifier ml;
    private final GeneticOptimizer ga;

    public ExperimentService(Kg kg, SearchEngine engine) {
        this.kg = kg; this.engine = engine;
        this.rules = new Rules(kg);
        this.ml = new MlClassifier(kg, engine, rules);
        this.ga = new GeneticOptimizer(kg, engine);
    }

    public List<Kg.Task> tasks(String split, int cap) {
        List<Kg.Task> src = kg.tasks.getOrDefault(split, Collections.emptyList());
        return new ArrayList<>(src.subList(0, Math.min(src.size(), cap)));
    }

    public static Map<String, Object> aggregate(List<Map<String, Object>> recs) {
        int n = recs.size();
        Map<String, Object> o = Json.newMap();
        if (n == 0) return o;
        double h1 = 0, h5 = 0, h10 = 0, mrr = 0, n2t = 0, vis = 0, np = 0;
        for (Map<String, Object> r : recs) {
            h1 += Json.integer(r.get("hit1"), 0);
            h5 += Json.integer(r.get("hit5"), 0);
            h10 += Json.integer(r.get("hit10"), 0);
            mrr += Json.num(r.get("mrr"), 0);
            n2t += Json.integer(r.get("n2t"), 0);
            vis += Json.integer(r.get("visited"), 0);
            np += Json.integer(r.get("n_paths"), 0);
        }
        o.put("n", n);
        o.put("top1", h1 / n); o.put("top5", h5 / n); o.put("top10", h10 / n);
        o.put("mrr", mrr / n); o.put("n2t", n2t / n);
        o.put("visited", vis / n); o.put("n_paths", np / n);
        return o;
    }

    /** 核心证据一：预算扫描 4 算法 × 多档预算。 */
    public Map<String, Object> budgetSweep(String split, int cap, List<Integer> budgets) {
        List<Kg.Task> tasks = tasks(split, cap);
        Map<String, Object> out = Json.newMap();
        String[] algos = {"bfs", "h0", "h1", "mcts"};
        for (int b : budgets) {
            Map<String, Object> row = Json.newMap();
            for (String a : algos) {
                List<Map<String, Object>> recs = new ArrayList<>();
                for (int i = 0; i < tasks.size(); i++) {
                    String algo = "h0".equals(a) || "h1".equals(a) ? "astar" : a;
                    SearchEngine.Params p = "h0".equals(a) ? H0 : H1;
                    recs.add(engine.runTask(tasks.get(i), algo, b, p, null, null, "none", i));
                }
                row.put(a, aggregate(recs));
            }
            out.put(String.valueOf(b), row);
        }
        Map<String, Object> meta = Json.newMap();
        meta.put("split", split); meta.put("n_tasks", tasks.size());
        meta.put("budgets", budgets);
        out.put("meta", meta);
        return out;
    }

    /** 核心证据二：LLM 幻觉消融（盲信 vs 本体裁决器）。 */
    public Map<String, Object> llmAblation(String split, int cap, int budget,
                                           List<Double> rates, double missRate) {
        List<Kg.Task> tasks = tasks(split, cap);
        Map<String, Object> out = Json.newMap();
        int totalBlocked = 0;
        for (double rate : rates) {
            LlmSimulator llm = new LlmSimulator(kg, rate, missRate, "h" + rate);
            LlmSimulator.Arbiter arb = new LlmSimulator.Arbiter(kg);
            Map<String, Object> row = Json.newMap();
            for (String mode : new String[]{"naive", "arbited"}) {
                List<Map<String, Object>> recs = new ArrayList<>();
                for (int i = 0; i < tasks.size(); i++) {
                    recs.add(engine.runTask(tasks.get(i), "astar", budget, H1, llm, arb, mode, i));
                }
                row.put(mode, aggregate(recs));
            }
            row.put("arbiter", arb.stats());
            totalBlocked += Json.integer(arb.stats().get("blocked"), 0);
            out.put(String.valueOf(rate), row);
        }
        List<Map<String, Object>> baseRecs = new ArrayList<>();
        for (int i = 0; i < tasks.size(); i++) {
            baseRecs.add(engine.runTask(tasks.get(i), "astar", budget, H1, null, null, "none", i));
        }
        out.put("baseline", aggregate(baseRecs));
        Map<String, Object> meta = Json.newMap();
        meta.put("split", split); meta.put("n_tasks", tasks.size());
        meta.put("budget", budget); meta.put("miss_rate", missRate);
        meta.put("total_blocked", totalBlocked);
        out.put("meta", meta);
        return out;
    }

    /** 核心证据三：12 配置消融矩阵 C0-C11。 */
    public Map<String, Object> matrix(String split, int cap, int budget) {
        List<Kg.Task> tasks = tasks(split, cap);
        Object[][] configs = {
            {"C0", "BFS 盲搜", "bfs", H1, "none", 0.0},
            {"C1", "A*(h0)=UCS", "astar", H0, "none", 0.0},
            {"C2", "A*(h1)", "astar", H1, "none", 0.0},
            {"C3", "A*(h3) 手工复合", "astar", H3, "none", 0.0},
            {"C4", "MCTS", "mcts", H1, "none", 0.0},
            {"C5", "A*(hGA)", "astar", HGA, "none", 0.0},
            {"C6", "C5+LLM(naive)", "astar", HGA, "naive", 0.4},
            {"C7", "C5+ML(基因级剪枝)", "astar", HGA, "none", 0.0},
            {"C8", "完整(+规则/裁决器)", "astar", HGA, "arbited", 0.4},
            {"C9", "完整−LLM", "astar", HGA, "none", 0.0},
            {"C10", "完整−ML", "astar", HGA, "none", 0.0},
            {"C11", "完整−GA(h3替代)", "astar", H3, "none", 0.0}
        };
        MlClassifier.Data mlData = ml.collect(tasks, budget, cap);
        final MlClassifier.Gbdt clf = MlClassifier.Gbdt.fit(mlData.scaled(), mlData.y,
                60, 3, 0.05, 1.0, 5, 2026, mlData.mean, mlData.std);
        Map<String, Object> out = Json.newMap();
        for (Object[] c : configs) {
            String cid = (String) c[0], name = (String) c[1], algo = (String) c[2], mode = (String) c[4];
            SearchEngine.Params p = (SearchEngine.Params) c[3];
            double hall = (Double) c[5];
            LlmSimulator llm = null;
            LlmSimulator.Arbiter arb = null;
            if (!"none".equals(mode)) {
                llm = new LlmSimulator(kg, hall, 0.1, "matrix");
                arb = new LlmSimulator.Arbiter(kg);
            }
            List<Map<String, Object>> recs = new ArrayList<>();
            for (int i = 0; i < tasks.size(); i++) {
                Map<String, Object> r;
                if ("C7".equals(cid)) {
                    // 基因级 ML 剪枝：只保留规则过滤后且 7 维特征成本较低的路径
                    SearchEngine.SearchOutput so = engine.search(tasks.get(i).pq, algo, budget, p, null, null, "none", i);
                    List<SearchEngine.Path> keep = new ArrayList<>();
                    for (SearchEngine.Path path : so.paths) {
                        double[] f = rules.features(path, tasks.get(i).pq);
                        if (clf.proba(f) >= 0.12) keep.add(path);
                    }
                    List<String> rank = engine.rankGenes(tasks.get(i).pq, keep, null, "none");
                    r = engine.evaluate(tasks.get(i), rank, so.visitedOrder, budget);
                    r.put("visited", so.visited); r.put("n_paths", keep.size());
                } else {
                    r = engine.runTask(tasks.get(i), algo, budget, p, llm, arb, mode, i);
                }
                recs.add(r);
            }
            Map<String, Object> m = aggregate(recs);
            m.put("name", name);
            m.put("id", cid);
            out.put(cid, m);
        }
        Map<String, Object> meta = Json.newMap();
        meta.put("split", split); meta.put("n_tasks", tasks.size()); meta.put("budget", budget);
        out.put("meta", meta);
        return out;
    }

    public Map<String, Object> gaExperiment(int budget, int generations, int popSize, int valCap) {
        return ga.evolve(tasks("val", valCap), tasks("test", valCap), budget, generations, popSize, valCap, 2026);
    }

    public Map<String, Object> mlExperiment(int budget, int cap) {
        MlClassifier.Data data = ml.collect(tasks("test", cap), budget, cap);
        Map<String, Object> eval = ml.trainEval(data, 5, 2026);
        eval.put("prune", ml.geneLevelPrune(tasks("test", cap), budget, cap, 0.12));
        return eval;
    }

    public Map<String, Object> runAll() {
        Map<String, Object> all = Json.newMap();
        all.put("budget_sweep", budgetSweep("test", 60, Arrays.asList(5, 10, 15, 20, 40, 80, 160)));
        all.put("llm_ablation", llmAblation("test", 60, 40, Arrays.asList(0.1, 0.2, 0.3, 0.4, 0.5), 0.1));
        all.put("matrix", matrix("test", 60, 20));
        all.put("ga", gaExperiment(20, 25, 24, 60));
        all.put("ml", mlExperiment(20, 60));
        return all;
    }

    public GeneticOptimizer ga() { return ga; }
    public MlClassifier ml() { return ml; }
    public Rules rules() { return rules; }
}
