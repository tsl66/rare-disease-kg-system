package com.rarekg;

import com.sun.net.httpserver.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** REST API 处理器：推理实验、图谱查询、实时消融实验。 */
public final class ApiHandler {
    private final Kg kg;
    private final SearchEngine engine;
    private final ExperimentService exps;

    public ApiHandler(Kg kg) {
        this.kg = kg;
        this.engine = new SearchEngine(kg);
        this.exps = new ExperimentService(kg, engine);
    }

    public void handle(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        String query = x.getRequestURI().getRawQuery();
        Map<String, Object> req = new LinkedHashMap<>();
        try {
            if ("POST".equalsIgnoreCase(x.getRequestMethod())) {
                String body = readAll(x.getRequestBody());
                if (!body.trim().isEmpty()) req = Json.map(Json.parse(body));
            }
            req.putAll(parseQuery(query));
            Object res = route(path, req);
            respond(x, 200, Json.newMap("ok", true, "data", res));
        } catch (IllegalArgumentException e) {
            respond(x, 400, Json.newMap("ok", false, "error", e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            respond(x, 500, Json.newMap("ok", false, "error", e.toString()));
        }
    }

    private Object route(String path, Map<String, Object> q) {
        switch (path) {
            case "/api/health": return health();
            case "/api/meta": return meta();
            case "/api/tasks": return tasks(q);
            case "/api/node": return node(q);
            case "/api/reason": return reason(q);
            case "/api/experiments/budget-sweep":
                return exps.budgetSweep(Json.str(q.get("split"), "test"),
                        Json.integer(q.get("cap"), 60), intList(q.get("budgets"), Arrays.asList(5, 10, 15, 20, 40, 80, 160)));
            case "/api/experiments/llm-ablation":
                return exps.llmAblation(Json.str(q.get("split"), "test"),
                        Json.integer(q.get("cap"), 60), Json.integer(q.get("budget"), 40),
                        doubleList(q.get("rates"), Arrays.asList(0.1, 0.2, 0.3, 0.4, 0.5)),
                        Json.num(q.get("miss_rate"), 0.1));
            case "/api/experiments/matrix":
                return exps.matrix(Json.str(q.get("split"), "test"),
                        Json.integer(q.get("cap"), 60), Json.integer(q.get("budget"), 20));
            case "/api/experiments/ga":
                return exps.gaExperiment(Json.integer(q.get("budget"), 20),
                        Json.integer(q.get("generations"), 12),
                        Json.integer(q.get("pop_size"), 16),
                        Json.integer(q.get("cap"), 40));
            case "/api/experiments/ml":
                return exps.mlExperiment(Json.integer(q.get("budget"), 20), Json.integer(q.get("cap"), 60));
            case "/api/experiments/run-all": return exps.runAll();
            default: throw new IllegalArgumentException("未知接口: " + path);
        }
    }

    private Map<String, Object> health() {
        Map<String, Object> o = Json.newMap();
        o.put("status", "UP");
        o.put("backend", "Java " + System.getProperty("java.version"));
        o.put("node_count", kg.nodes.size());
        o.put("task_count", kg.tasks.values().stream().mapToInt(List::size).sum());
        o.put("timestamp", System.currentTimeMillis());
        return o;
    }

    private Map<String, Object> meta() {
        Map<String, Object> o = Json.newMap();
        o.put("kg_meta", kg.meta);
        o.put("ic_max", kg.icMax);
        o.put("real_cases", kg.realCases());
        o.put("params", new SearchEngine.Params().toJson());
        o.put("fanout_options", Arrays.asList(SearchEngine.FANOUT_OPTIONS));
        o.put("depth_options", Arrays.asList(SearchEngine.DEPTH_OPTIONS));
        return o;
    }

    private Map<String, Object> tasks(Map<String, Object> q) {
        String split = Json.str(q.get("split"), "test");
        int cap = Json.integer(q.get("limit"), 60);
        List<Kg.Task> ts = exps.tasks(split, cap);
        List<Object> out = Json.newList();
        for (Kg.Task t : ts) out.add(t.toJson());
        Map<String, Object> res = Json.newMap();
        res.put("split", split); res.put("total", kg.tasks.getOrDefault(split, Collections.emptyList()).size());
        res.put("items", out);
        return res;
    }

    private Map<String, Object> node(Map<String, Object> q) {
        String id = Json.str(q.get("id"), "");
        return kg.nodeDetail(id);
    }

    /** 单次推理：返回排序、推理链、搜索足迹、幻觉审计、算法对比与结论。 */
    private Map<String, Object> reason(Map<String, Object> q) {
        Kg.Task task = null;
        String taskId = Json.str(q.get("task_id"), "");
        for (List<Kg.Task> list : kg.tasks.values()) {
            for (Kg.Task t : list) if (t.id.equals(taskId)) { task = t; break; }
            if (task != null) break;
        }
        List<String> pq = new ArrayList<>();
        if (task != null) pq.addAll(task.pq);
        else if (q.get("Pq") instanceof List) {
            for (Object v : Json.list(q.get("Pq"))) pq.add(String.valueOf(v));
        }
        else {
            String raw = Json.str(q.get("Pq"), "");
            for (String s : raw.split("[,\\s;，；]+")) if (!s.trim().isEmpty()) pq.add(s.trim());
        }
        if (pq.isEmpty()) throw new IllegalArgumentException("请选择病例/任务或输入查询表型 Pq");
        if (task == null) {
            task = new Kg.Task("custom", Json.newMap("id", "custom", "Pq", pq, "truth", Collections.emptyList(), "disease", ""));
            task.KG = kg;
        }
        String algo = Json.str(q.get("algo"), "astar");
        int budget = Math.max(1, Math.min(400, Json.integer(q.get("budget"), 20)));
        String mode = Json.str(q.get("llm_mode"), "none");
        double hall = Json.num(q.get("hallucination_rate"), 0.2);
        double miss = Json.num(q.get("miss_rate"), 0.1);
        long seed = Json.integer(q.get("seed"), 0);
        SearchEngine.Params params = parseParams(q);

        LlmSimulator llm = null;
        LlmSimulator.Arbiter arb = null;
        if (!"none".equals(mode)) {
            llm = new LlmSimulator(kg, hall, miss, Json.str(q.get("salt"), "v1"));
            arb = new LlmSimulator.Arbiter(kg);
        }
        boolean useR3 = Json.bool(q.get("r3"), true);
        boolean useR4 = Json.bool(q.get("r4"), true);
        boolean useR2 = Json.bool(q.get("r2"), false);

        SearchEngine.SearchOutput out = engine.search(task.pq, algo, budget, params, llm, arb, mode, seed);
        List<SearchEngine.Path> paths = out.paths;
        List<Object[]> filtered = new Rules(kg).filter(paths, task.pq, useR3, useR4, useR2);
        if (filtered.size() != paths.size()) {
            paths = new ArrayList<>();
            for (Object[] item : filtered) paths.add((SearchEngine.Path) item[0]);
        }
        Map<String, Double> scored = engine.scoreGenes(task.pq, paths, llm, mode);
        List<Map.Entry<String, Double>> sorted = new ArrayList<>(scored.entrySet());
        sorted.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<String> ranking = new ArrayList<>();
        for (Map.Entry<String, Double> e : sorted) ranking.add(e.getKey());
        Map<String, Object> metrics = engine.evaluate(task, ranking, out.visitedOrder, budget);
        metrics.put("visited", out.visited);
        metrics.put("n_paths", out.paths.size());
        metrics.put("paths_after_rules", paths.size());
        metrics.put("redundant", out.redundant);

        List<Object> rankOut = Json.newList();
        Set<String> truth = new HashSet<>(task.truth);
        for (int i = 0; i < Math.min(10, sorted.size()); i++) {
            Map.Entry<String, Double> e = sorted.get(i);
            Map<String, Object> r = Json.newMap();
            r.put("rank", i + 1);
            r.put("id", e.getKey());
            r.put("name", kg.nodeName(e.getKey()));
            r.put("score", e.getValue());
            r.put("is_truth", truth.contains(e.getKey()));
            r.put("exists_in_kg", kg.nodes.containsKey(e.getKey()));
            rankOut.add(r);
        }

        // 推理链：优先展示真值中排名最高的路径，否则展示得分最高路径
        Map<String, Double> bestByGene = new HashMap<>();
        for (SearchEngine.Path p : paths) {
            double s = Math.exp(-p.g);
            if (bestByGene.getOrDefault(p.target(), -1.0) < s) bestByGene.put(p.target(), s);
        }
        SearchEngine.Path bestTruth = null; double bestTruthScore = -1;
        SearchEngine.Path bestAny = null; double bestAnyScore = -1;
        for (SearchEngine.Path p : paths) {
            double s = bestByGene.getOrDefault(p.target(), 0.0);
            if (truth.contains(p.target()) && s > bestTruthScore) { bestTruthScore = s; bestTruth = p; }
            if (s > bestAnyScore) { bestAnyScore = s; bestAny = p; }
        }
        SearchEngine.Path highlight = bestTruth != null ? bestTruth : bestAny;

        List<Object> traces = Json.newList();
        for (Map.Entry<String, Integer> e : out.visitedOrder.entrySet()) {
            Map<String, Object> t = Json.newMap();
            t.put("order", e.getValue()); t.put("id", e.getKey());
            t.put("name", kg.nodeName(e.getKey())); t.put("type", kg.typeOf(e.getKey()));
            t.put("ic", kg.ic(e.getKey()));
            traces.add(t);
        }

        Map<String, Object> outObj = Json.newMap();
        outObj.put("task", task.toJson());
        outObj.put("algo", algo);
        outObj.put("budget", budget);
        outObj.put("mode", mode);
        outObj.put("params", params.toJson());
        outObj.put("rules", Json.newMap("r3", useR3, "r4", useR4, "r2", useR2));
        outObj.put("llm_settings", Json.newMap("hallucination_rate", hall, "miss_rate", miss, "salt", Json.str(q.get("salt"), "v1")));
        outObj.put("metrics", metrics);
        outObj.put("ranking", rankOut);
        outObj.put("highlight_path", highlight == null ? null : highlight.toJson(kg));
        outObj.put("visit_trace", traces);

        String explanation = "", audit = "";
        Map<String, Object> auditObj = Json.newMap();
        if (llm != null && highlight != null) {
            explanation = llm.explain(highlight, task.pq);
            auditObj = arb.auditExplanation(explanation);
        }
        outObj.put("explanation", explanation);
        outObj.put("explanation_audit", auditObj);
        outObj.put("arbiter_stats", arb == null ? Json.newMap() : arb.stats());
        outObj.put("arbiter_blocked_ids", arb == null ? Json.newList() : arb.blockedIds);
        outObj.put("llm_calls", llm == null ? Json.newMap() : llm.calls);

        // 同预算算法对比
        List<Object> cmp = Json.newList();
        Object[][] algos = {{"bfs", "BFS 盲搜", ExperimentService.H0}, {"astar", "A*(h0)=UCS", ExperimentService.H0},
                            {"astar", "A*(h1)", ExperimentService.H1}, {"mcts", "MCTS", ExperimentService.H1}};
        for (Object[] a : algos) {
            Map<String, Object> ev = engine.runTask(task, (String) a[0], budget, (SearchEngine.Params) a[2], null, null, "none", seed);
            Map<String, Object> row = Json.newMap();
            row.put("name", a[1]); row.put("algo", a[0]);
            row.put("top10", Json.integer(ev.get("hit10"), 0));
            row.put("rank", ev.get("rank"));
            row.put("n2t", ev.get("n2t"));
            row.put("visited", ev.get("visited"));
            cmp.add(row);
        }
        outObj.put("algo_compare", cmp);

        // 一句话结论
        int rank = Json.integer(metrics.get("rank"), 1000000);
        int n2t = Json.integer(metrics.get("n2t"), budget);
        String truthName = truth.isEmpty() ? "" : ("，真值基因为 " + String.join("/", task.truth) + "（" + kg.nodeName(task.truth.get(0)) + "）");
        String conclusion = "预算 " + budget + " 个节点下，" + algo.toUpperCase() + " 访问 " + out.visited
                + " 个节点、生成 " + out.paths.size() + " 条基因路径，"
                + (rank <= 10 ? ("真值基因第 " + n2t + " 步被访问、排第 " + rank + " 位") : "未进入 Top-10")
                + truthName + "。";
        outObj.put("conclusion", conclusion);
        return outObj;
    }

    private SearchEngine.Params parseParams(Map<String, Object> q) {
        return new SearchEngine.Params(
                Json.num(q.get("lam"), SearchEngine.DEFAULT_LAM),
                Json.num(q.get("eps"), SearchEngine.DEFAULT_EPS),
                Json.num(q.get("beta"), SearchEngine.DEFAULT_BETA),
                Json.num(q.get("gamma"), SearchEngine.DEFAULT_GAMMA),
                Json.integer(q.get("f_idx"), 2),
                Json.integer(q.get("d_idx"), 0),
                Json.num(q.get("w_prior"), 0.0));
    }

    private static List<Integer> intList(Object o, List<Integer> def) {
        if (o == null) return def;
        List<Integer> out = new ArrayList<>();
        for (Object x : Json.list(o)) out.add(Json.integer(x, 0));
        return out.isEmpty() ? def : out;
    }

    private static List<Double> doubleList(Object o, List<Double> def) {
        if (o == null) return def;
        List<Double> out = new ArrayList<>();
        for (Object x : Json.list(o)) out.add(Json.num(x, 0));
        return out.isEmpty() ? def : out;
    }

    private static Map<String, Object> parseQuery(String raw) {
        Map<String, Object> m = Json.newMap();
        if (raw == null || raw.isEmpty()) return m;
        for (String part : raw.split("&")) {
            String[] kv = part.split("=", 2);
            if (kv.length < 2) continue;
            String k = decode(kv[0]), v = decode(kv[1]);
            if (v.startsWith("[") || v.startsWith("{")) {
                try { m.put(k, Json.parse(v)); continue; } catch (Exception ignored) {}
            }
            m.put(k, v);
        }
        return m;
    }

    private static String decode(String s) {
        try { return java.net.URLDecoder.decode(s, StandardCharsets.UTF_8); }
        catch (Exception e) { return s; }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange x, int status, Object body) throws IOException {
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        x.getResponseHeaders().set("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        x.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { x.sendResponseHeaders(204, -1); x.close(); return; }
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }
}
