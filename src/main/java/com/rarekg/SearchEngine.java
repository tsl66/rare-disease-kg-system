package com.rarekg;

import java.util.*;

/** 统一状态空间搜索内核：BFS / A* / MCTS + 启发函数 + 基因打分聚合。
 *  严格对应 DESIGN.md §3-§5：预算统一为「访问过的不同图节点数」；
 *  打分按路径经过的疾病加权；聚合用 max + 0.05·ln(1+|Π(g)|)。 */
public final class SearchEngine {
    public static final double DEFAULT_LAM = 0.4, DEFAULT_EPS = 1.0, DEFAULT_BETA = 1.0, DEFAULT_GAMMA = 0.0;
    public static final int[] FANOUT_OPTIONS = {50, 100, 200, 400};
    public static final int[] DEPTH_OPTIONS = {4, 5, 6};

    public static final class Params {
        public double lam, eps, beta, gamma, wPrior;
        public int fIdx, dIdx;
        public Params() { this(0.4, 1.0, 1.0, 0.0, 2, 0, 0.0); }
        public Params(double lam, double eps, double beta, double gamma, int fIdx, int dIdx, double wPrior) {
            this.lam = lam; this.eps = eps; this.beta = beta; this.gamma = gamma;
            this.fIdx = Math.max(0, Math.min(3, fIdx));
            this.dIdx = Math.max(0, Math.min(2, dIdx));
            this.wPrior = wPrior;
        }
        public List<Object> toList() {
            return Arrays.asList(lam, eps, beta, gamma, fIdx, dIdx, wPrior);
        }
        public Map<String, Object> toJson() {
            Map<String, Object> m = Json.newMap();
            m.put("lam", lam); m.put("eps", eps); m.put("beta", beta); m.put("gamma", gamma);
            m.put("fIdx", fIdx); m.put("fanout", FANOUT_OPTIONS[fIdx]);
            m.put("dIdx", dIdx); m.put("dMax", DEPTH_OPTIONS[dIdx]);
            m.put("wPrior", wPrior);
            return m;
        }
        public Params copy() { return new Params(lam, eps, beta, gamma, fIdx, dIdx, wPrior); }
    }

    public static final class Edge {
        public final String from, to, act;
        public final double cost;
        public Edge(String from, String to, String act, double cost) {
            this.from = from; this.to = to; this.act = act; this.cost = cost;
        }
        public Map<String, Object> toJson() {
            Map<String, Object> m = Json.newMap();
            m.put("from", from); m.put("to", to); m.put("act", act); m.put("cost", cost);
            m.put("from_name", ""); m.put("to_name", "");
            return m;
        }
    }

    public static final class Path {
        public final List<String> nodes;
        public final List<Edge> edges;
        public final double g;
        public final List<String> diseases;
        public String target() { return nodes.get(nodes.size() - 1); }
        public Path(List<String> nodes, List<Edge> edges, double g, List<String> diseases) {
            this.nodes = nodes; this.edges = edges; this.g = g; this.diseases = diseases;
        }
        public Map<String, Object> toJson(Kg kg) {
            Map<String, Object> m = Json.newMap();
            m.put("v", target());
            m.put("v_name", kg.nodeName(target()));
            m.put("g", g);
            m.put("hops", edges.size());
            m.put("nodes", nodes);
            List<Object> ns = Json.newList();
            for (String id : nodes) {
                Map<String, Object> n = Json.newMap();
                n.put("id", id); n.put("name", kg.nodeName(id)); n.put("type", kg.typeOf(id));
                n.put("ic", kg.ic(id));
                ns.add(n);
            }
            m.put("node_details", ns);
            List<Object> es = Json.newList();
            for (Edge e : edges) {
                Map<String, Object> x = e.toJson();
                x.put("from_name", kg.nodeName(e.from));
                x.put("to_name", kg.nodeName(e.to));
                es.add(x);
            }
            m.put("edges", es);
            m.put("diseases", diseases);
            return m;
        }
    }

    public static final class SearchOutput {
        public final List<Path> paths;
        public final Map<String, Integer> visitedOrder = new LinkedHashMap<>();
        public final int visited;
        public final int redundant;
        SearchOutput(List<Path> paths, int visited, int redundant) {
            this.paths = paths; this.visited = visited; this.redundant = redundant;
        }
    }

    private final Kg kg;
    public SearchEngine(Kg kg) { this.kg = kg; }

    /** 启发函数 h(v)：UCS 基线时严格为 0；疾病层用 Phenomizer BMA，表型层用 Resnik+IC 上溯惩罚。 */
    public double h(List<String> pq, String v, Params p) {
        if (p.lam == 0 && p.beta == 0 && p.gamma == 0) return 0.0;
        String t = kg.typeOf(v);
        if ("G".equals(t)) return 0.0;
        if ("D".equals(t)) {
            double ds = kg.disSim(pq, v);
            return p.eps * (1.0 + p.beta * (1.0 - ds / kg.icMax));
        }
        if ("P".equals(t)) {
            double sim = kg.resnik(pq, v);
            int nDis = kg.diseaseOfPheno.getOrDefault(v, Collections.emptyList()).size();
            return p.eps * (2.0
                    + p.lam * (kg.icMax - kg.ic(v))
                    + p.beta * (1.0 - sim / kg.icMax)
                    + p.gamma / (1.0 + nDis));
        }
        return 0.0;
    }

    /** 动作展开：Gen(is_a 上溯) / ToDisease(反向 has_phenotype) / ToGene(反向 causes)。 */
    public List<Object[]> actions(String v, Params p, LlmSimulator llm, LlmSimulator.Arbiter arb, String mode) {
        String t = kg.typeOf(v);
        List<Object[]> out = new ArrayList<>();
        if ("P".equals(t)) {
            for (String par : kg.isA.getOrDefault(v, Collections.emptyList())) {
                out.add(new Object[]{par, Math.max(0.0, p.lam * (kg.ic(v) - kg.ic(par))), "Gen"});
            }
            for (String d : kg.diseaseOfPheno.getOrDefault(v, Collections.emptyList())) {
                out.add(new Object[]{d, 1.0, "ToDisease"});
            }
        } else if ("D".equals(t)) {
            List<String> real = kg.geneOfDisease.getOrDefault(v, Collections.emptyList());
            List<String> genes = new ArrayList<>(real);
            if (llm != null && ("naive".equals(mode) || "arbited".equals(mode))) {
                List<String> fake = llm.proposeFakeGenes(v);
                if ("naive".equals(mode)) {
                    List<String> kept = new ArrayList<>();
                    for (String g : real) if (!llm.willMiss(v, g)) kept.add(g);
                    genes = kept;
                    genes.addAll(fake);
                } else {
                    for (String g : fake) if (arb != null && arb.nodeExists(g)) genes.add(g);
                }
            }
            for (String g : genes) out.add(new Object[]{g, 1.0, "ToGene"});
        }
        return out;
    }

    /** 统一搜索入口：algo ∈ bfs | astar | mcts；预算 = 不同访问节点数。 */
    public SearchOutput search(List<String> pq, String algo, int budget, Params params,
                               LlmSimulator llm, LlmSimulator.Arbiter arb, String mode, long seed) {
        Params p = params == null ? new Params() : params;
        Random rng = new Random(seed);
        List<Path> paths = new ArrayList<>();
        Map<String, Integer> visitedOrder = new LinkedHashMap<>();
        int[] counter = {0};

        // 优先队列项 (f, tie, state)
        PriorityQueue<Object[]> heap = new PriorityQueue<>((a, b) -> {
            int c = Double.compare((Double) a[0], (Double) b[0]);
            return c != 0 ? c : Double.compare((Double) a[1], (Double) b[1]);
        });
        List<Path> frontier = new ArrayList<>();
        for (String s : pq) {
            visit(s, counter, visitedOrder);
            Path st = new Path(new ArrayList<>(Collections.singletonList(s)), new ArrayList<>(), 0.0, new ArrayList<>());
            if ("astar".equals(algo)) heap.add(new Object[]{h(pq, s, p), rng.nextDouble(), st});
            else frontier.add(st);
        }
        int dMax = DEPTH_OPTIONS[p.dIdx];

        java.util.function.Consumer<Path> expand = st -> {
            for (Object[] a : actions(st.target(), p, llm, arb, mode)) {
                String nxt = (String) a[0];
                double cost = (Double) a[1];
                String act = (String) a[2];
                int hops = st.edges.size() + 1;
                if (hops > dMax) continue;
                List<String> ns = new ArrayList<>(st.nodes); ns.add(nxt);
                List<Edge> ne = new ArrayList<>(st.edges); ne.add(new Edge(st.target(), nxt, act, cost));
                List<String> nd = new ArrayList<>(st.diseases);
                if ("ToGene".equals(act)) nd.add(st.target());
                Path child = new Path(ns, ne, st.g + cost, nd);
                visit(nxt, counter, visitedOrder);
                boolean isGene = "G".equals(kg.typeOf(nxt));
                boolean fakeTerminal = llm != null && "naive".equals(mode) && llm.fakePool.contains(nxt);
                if (isGene || fakeTerminal) {
                    paths.add(child);
                } else if ("astar".equals(algo)) {
                    heap.add(new Object[]{child.g + h(pq, nxt, p), rng.nextDouble(), child});
                } else {
                    frontier.add(child);
                }
            }
        };

        if ("bfs".equals(algo)) {
            int head = 0;
            while (head < frontier.size() && counter[0] < budget) expand.accept(frontier.get(head++));
        } else if ("astar".equals(algo)) {
            while (!heap.isEmpty() && counter[0] < budget) expand.accept((Path) heap.poll()[2]);
        } else if ("mcts".equals(algo)) {
            paths.addAll(mcts(pq, frontier, expand, counter, visitedOrder, budget, rng));
        } else {
            throw new IllegalArgumentException("未知算法: " + algo);
        }
        int sumEdges = 0;
        Set<String> allNodes = new HashSet<>();
        for (Path path : paths) { sumEdges += path.edges.size(); allNodes.addAll(path.nodes); }
        SearchOutput result = new SearchOutput(paths, counter[0], Math.max(0, sumEdges - allNodes.size()));
        result.visitedOrder.putAll(visitedOrder);
        return result;
    }

    private void visit(String node, int[] counter, Map<String, Integer> order) {
        if (!order.containsKey(node)) order.put(node, ++counter[0]);
    }

    /** UCB1 选择-扩展-模拟-回传简化版，复用动作集；rollout 用 h 贪心。 */
    private List<Path> mcts(List<String> pq, List<Path> roots,
                            java.util.function.Consumer<Path> expand,
                            int[] counter, Map<String, Integer> visitedOrder,
                            int budget, Random rng) {
        List<Path> paths = new ArrayList<>();
        Params base = new Params();
        // pool item: [state, N, W]
        List<Object[]> pool = new ArrayList<>();
        for (Path s : roots) pool.add(new Object[]{s, 1L, 0.0});
        int it = 0;
        while (it < budget * 5 && visitedOrder.size() < budget) {
            it++;
            int bestIdx = 0; double bestUcb = -1e18;
            for (int i = 0; i < pool.size(); i++) {
                Path st = (Path) pool.get(i)[0];
                long n = (Long) pool.get(i)[1];
                double w = (Double) pool.get(i)[2];
                double ucb = n == 0 ? 1e9 : w / n + 0.8 * Math.sqrt(Math.log(it + 1) / n);
                if (ucb > bestUcb) { bestUcb = ucb; bestIdx = i; }
            }
            Object[] item = pool.get(bestIdx);
            Path st = (Path) item[0];
            long n = (Long) item[1];
            double w = (Double) item[2];
            Path cur = st;
            int steps = 0;
            while (!"G".equals(kg.typeOf(cur.target())) && steps < 6) {
                List<Object[]> cands = actions(cur.target(), base, null, null, "none");
                if (cands.isEmpty()) break;
                Object[] pick = null; double best = Double.MAX_VALUE;
                for (Object[] c : cands) {
                    String nx = (String) c[0];
                    double val = (Double) c[1] + h(pq, nx, base);
                    if (val < best) { best = val; pick = c; }
                }
                if (pick == null) break;
                String nxt = (String) pick[0];
                double cost = (Double) pick[1];
                String act = (String) pick[2];
                List<String> ns = new ArrayList<>(cur.nodes); ns.add(nxt);
                List<Edge> ne = new ArrayList<>(cur.edges); ne.add(new Edge(cur.target(), nxt, act, cost));
                List<String> nd = new ArrayList<>(cur.diseases);
                if ("ToGene".equals(act)) nd.add(cur.target());
                cur = new Path(ns, ne, cur.g + cost, nd);
                visit(nxt, counter, visitedOrder);
                steps++;
            }
            double reward = "G".equals(kg.typeOf(cur.target())) ? 1.0 : 0.2;
            if (reward == 1.0) paths.add(cur);
            pool.set(bestIdx, new Object[]{st, n + 1, w + reward});
            List<Object[]> cands = actions(st.target(), base, null, null, "none");
            for (int k = 0; k < Math.min(4, cands.size()); k++) {
                Object[] c = cands.get(k);
                String nxt = (String) c[0]; double cost = (Double) c[1]; String act = (String) c[2];
                List<String> ns = new ArrayList<>(st.nodes); ns.add(nxt);
                List<Edge> ne = new ArrayList<>(st.edges); ne.add(new Edge(st.target(), nxt, act, cost));
                List<String> nd = new ArrayList<>(st.diseases);
                if ("ToGene".equals(act)) nd.add(st.target());
                pool.add(new Object[]{new Path(ns, ne, st.g + cost, nd), 1L, 0.0});
                if (pool.size() > 200) break;
            }
            if (pool.size() > 200) {
                pool.sort((a, b) -> Double.compare(-(Double) a[2] / Math.max(1, (Long) a[1]),
                        -(Double) b[2] / Math.max(1, (Long) b[1])));
                pool = new ArrayList<>(pool.subList(0, 100));
            }
        }
        return paths;
    }

    /** 基因打分：w(π)=exp(-g(π))·(1+sim_dis(π)/ICmax)，max 聚合 + 0.05 ln(1+|Π(g)|)。 */
    public Map<String, Double> scoreGenes(List<String> pq, List<Path> paths,
                                          LlmSimulator llm, String mode) {
        Map<String, List<Double>> byGene = new HashMap<>();
        for (Path path : paths) {
            String g = path.target();
            double simDis = 0.0;
            for (String d : path.diseases) simDis = Math.max(simDis, kg.disSim(pq, d));
            double w = Math.exp(-path.g) * (1.0 + simDis / kg.icMax);
            if (llm != null && "naive".equals(mode)) {
                w *= llm.pathReward(path, llm.fakePool.contains(g));
            }
            byGene.computeIfAbsent(g, k -> new ArrayList<>()).add(w);
        }
        Map<String, Double> scored = new LinkedHashMap<>();
        for (Map.Entry<String, List<Double>> e : byGene.entrySet()) {
            double mx = Collections.max(e.getValue());
            scored.put(e.getKey(), mx * (1.0 + 0.05 * Math.log(1 + e.getValue().size())));
        }
        return scored;
    }

    public List<String> rankGenes(List<String> pq, List<Path> paths, LlmSimulator llm, String mode) {
        Map<String, Double> scored = scoreGenes(pq, paths, llm, mode);
        List<Map.Entry<String, Double>> list = new ArrayList<>(scored.entrySet());
        list.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Double> e : list) out.add(e.getKey());
        return out;
    }

    /** 评测单题：Hit@1/5/10、MRR、首次命中真值步数 n2t。 */
    public Map<String, Object> evaluate(Kg.Task task, List<String> ranking, Map<String, Integer> visitedOrder, int budget) {
        Set<String> truth = new HashSet<>(task.truth);
        int rank = 1000000;
        for (int i = 0; i < ranking.size(); i++) if (truth.contains(ranking.get(i))) { rank = i + 1; break; }
        int n2t = budget;
        for (String g : truth) {
            Integer v = visitedOrder.get(g);
            if (v != null && v < n2t) n2t = v;
        }
        Map<String, Object> o = Json.newMap();
        o.put("hit1", rank == 1 ? 1 : 0);
        o.put("hit5", rank <= 5 ? 1 : 0);
        o.put("hit10", rank <= 10 ? 1 : 0);
        o.put("mrr", rank == 1000000 ? 0.0 : 1.0 / rank);
        o.put("rank", rank == 1000000 ? null : rank);
        o.put("n2t", n2t);
        return o;
    }

    public Map<String, Object> runTask(Kg.Task task, String algo, int budget, Params params,
                                       LlmSimulator llm, LlmSimulator.Arbiter arb, String mode, long seed) {
        SearchOutput out = search(task.pq, algo, budget, params, llm, arb, mode, seed);
        List<String> ranking = rankGenes(task.pq, out.paths, llm, mode);
        Map<String, Object> ev = evaluate(task, ranking, out.visitedOrder, budget);
        ev.put("visited", out.visited);
        ev.put("n_paths", out.paths.size());
        ev.put("redundant", out.redundant);
        ev.put("ranking", new ArrayList<>(ranking.subList(0, Math.min(10, ranking.size()))));
        return ev;
    }
}
