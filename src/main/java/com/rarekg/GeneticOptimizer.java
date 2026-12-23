package com.rarekg;

import java.util.*;

/** 遗传算法优化 7 维启发函数参数 θ=(lam,eps,beta,gamma,f_idx,d_idx,w_prior)。
 *  适应度 = (1-η)·(0.6·Top10 + 0.4·MRR) + η·(1 - n2t/budget)，η=0.25。
 *  锦标赛(3选1) + 均匀交叉 + 高斯变异(σ=0.12·基因跨度) + 精英保留 2。 */
public final class GeneticOptimizer {
    public static final double[][] GENE_BOUNDS = {
        {0.0, 2.5}, {0.3, 3.0}, {0.0, 3.0}, {0.0, 3.0},
        {0.0, 4.0}, {0.0, 3.0}, {0.0, 4.0}
    };
    public static final double ETA = 0.25;

    private final Kg kg;
    private final SearchEngine engine;
    public GeneticOptimizer(Kg kg, SearchEngine engine) { this.kg = kg; this.engine = engine; }

    public static SearchEngine.Params decode(double[] th) {
        return new SearchEngine.Params(th[0], th[1], th[2], th[3],
                (int) Math.floor(th[4]) % 4, (int) Math.floor(th[5]) % 3, th[6]);
    }

    private static double[] randomChromosome(Random rng) {
        double[] c = new double[7];
        for (int j = 0; j < 7; j++) c[j] = GENE_BOUNDS[j][0] + rng.nextDouble() * (GENE_BOUNDS[j][1] - GENE_BOUNDS[j][0]);
        return c;
    }

    public double fitness(List<Kg.Task> tasks, double[] th, int budget, int cap, boolean verbose) {
        SearchEngine.Params p = decode(th);
        int n = Math.min(tasks.size(), cap);
        double hit10 = 0, mrr = 0, step = 0;
        for (int i = 0; i < n; i++) {
            Map<String, Object> r = engine.runTask(tasks.get(i), "astar", budget, p, null, null, "none", i);
            hit10 += Json.integer(r.get("hit10"), 0);
            mrr += Json.num(r.get("mrr"), 0);
            step += Json.integer(r.get("n2t"), budget) / (double) budget;
        }
        double quality = 0.6 * (hit10 / n) + 0.4 * (mrr / n);
        double stepNorm = step / n;
        if (verbose) { /* 逐代日志由 evolve 统一输出 */}
        return (1 - ETA) * quality + ETA * (1 - stepNorm);
    }

    public Map<String, Object> evolve(List<Kg.Task> valTasks, List<Kg.Task> testTasks,
                                      int budget, int generations, int popSize, int cap, long seed) {
        Random rng = new Random(seed);
        double[][] pop = new double[popSize][7];
        for (int i = 0; i < popSize; i++) pop[i] = randomChromosome(rng);
        List<Object> bestLog = Json.newList(), meanLog = Json.newList(), thetaLog = Json.newList();

        double[] scores = new double[popSize];
        for (int i = 0; i < popSize; i++) scores[i] = fitness(valTasks, pop[i], budget, cap, false);
        double bestEver = Arrays.stream(scores).max().orElse(0);
        pushLog(bestLog, meanLog, thetaLog, scores, pop);

        for (int g = 1; g <= generations; g++) {
            Integer[] order = new Integer[popSize];
            for (int i = 0; i < popSize; i++) order[i] = i;
            Arrays.sort(order, (a, b) -> Double.compare(scores[b], scores[a]));
            double[][] next = new double[popSize][7];
            next[0] = pop[order[0]].clone();
            next[1] = pop[order[1]].clone();
            for (int i = 2; i < popSize; i++) {
                double[] a = select(pop, scores, popSize, rng);
                double[] b = select(pop, scores, popSize, rng);
                double[] child = new double[7];
                for (int j = 0; j < 7; j++) {
                    child[j] = rng.nextDouble() < 0.5 ? a[j] : b[j];
                    if (rng.nextDouble() < 0.25) {
                        double span = GENE_BOUNDS[j][1] - GENE_BOUNDS[j][0];
                        child[j] += gaussian(rng) * 0.12 * span;
                        child[j] = Math.min(GENE_BOUNDS[j][1], Math.max(GENE_BOUNDS[j][0], child[j]));
                    }
                }
                next[i] = child;
            }
            pop = next;
            for (int i = 0; i < popSize; i++) scores[i] = fitness(valTasks, pop[i], budget, cap, false);
            double genBest = Arrays.stream(scores).max().orElse(0);
            if (genBest > bestEver) bestEver = genBest;
            pushLog(bestLog, meanLog, thetaLog, scores, pop);
        }
        int bi = 0;
        for (int i = 1; i < popSize; i++) if (scores[i] > scores[bi]) bi = i;
        double[] best = pop[bi];
        SearchEngine.Params bestParams = decode(best);

        Map<String, Object> out = Json.newMap();
        List<Object> thetaList = Json.newList();
        for (double v : best) thetaList.add(v);
        out.put("best_theta", thetaList);
        out.put("best_params", bestParams.toJson());
        out.put("best_val_fitness", bestEver);
        Map<String, Object> log = Json.newMap();
        log.put("best", bestLog); log.put("mean", meanLog); log.put("best_theta", thetaLog);
        out.put("log", log);
        Map<String, Object> cfg = Json.newMap();
        cfg.put("budget", budget); cfg.put("generations", generations);
        cfg.put("pop_size", popSize); cfg.put("val_cap", cap); cfg.put("seed", seed);
        out.put("config", cfg);

        if (testTasks != null && !testTasks.isEmpty()) {
            int n = testTasks.size();
            double t10 = 0, mrr = 0, n2t = 0;
            for (int i = 0; i < n; i++) {
                Map<String, Object> r = engine.runTask(testTasks.get(i), "astar", budget, bestParams, null, null, "none", i);
                t10 += Json.integer(r.get("hit10"), 0);
                mrr += Json.num(r.get("mrr"), 0);
                n2t += Json.integer(r.get("n2t"), budget);
            }
            Map<String, Object> test = Json.newMap();
            test.put("n", n); test.put("top10", t10 / n); test.put("mrr", mrr / n);
            test.put("n2t", n2t / n); test.put("step_norm", n2t / n / budget);
            out.put("test", test);
        }
        return out;
    }

    private void pushLog(List<Object> best, List<Object> mean, List<Object> theta,
                         double[] scores, double[][] pop) {
        double mx = Arrays.stream(scores).max().orElse(0);
        double av = Arrays.stream(scores).average().orElse(0);
        best.add(mx); mean.add(av);
        int bi = 0;
        for (int i = 1; i < scores.length; i++) if (scores[i] > scores[bi]) bi = i;
        theta.add(Arrays.asList(decode(pop[bi]).toList().toArray()));
    }

    private double[] select(double[][] pop, double[] scores, int n, Random rng) {
        int a = rng.nextInt(n), b = rng.nextInt(n), c = rng.nextInt(n);
        int best = a;
        if (scores[b] > scores[best]) best = b;
        if (scores[c] > scores[best]) best = c;
        return pop[best].clone();
    }

    private static double gaussian(Random rng) {
        double u1 = Math.max(1e-12, rng.nextDouble()), u2 = rng.nextDouble();
        return Math.sqrt(-2 * Math.log(u1)) * Math.cos(2 * Math.PI * u2);
    }
}
