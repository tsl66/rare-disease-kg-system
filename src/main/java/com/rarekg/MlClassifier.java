package com.rarekg;

import java.util.*;

/** 纯 Java 路径价值分类器：逻辑回归 + 浅层 GBDT + 5 折分层 AUC + 基因级剪枝对照。
 *  7 维图特征由 Rules.FEATURE_NAMES 定义；正样本 = 路径终点基因命中真值。 */
public final class MlClassifier {
    public static final class Data {
        public final double[][] X;
        public final int[] y;
        public final double[] mean, std;
        Data(double[][] X, int[] y) {
            this.X = X; this.y = y;
            mean = new double[7]; std = new double[7];
            for (int j = 0; j < 7; j++) {
                double s = 0;
                for (double[] row : X) s += row[j];
                mean[j] = X.length == 0 ? 0 : s / X.length;
                double v = 0;
                for (double[] row : X) v += Math.pow(row[j] - mean[j], 2);
                std[j] = X.length == 0 ? 1 : Math.sqrt(v / X.length);
                if (std[j] < 1e-9) std[j] = 1;
            }
        }
        public double[][] scaled() {
            double[][] z = new double[X.length][7];
            for (int i = 0; i < X.length; i++)
                for (int j = 0; j < 7; j++) z[i][j] = (X[i][j] - mean[j]) / std[j];
            return z;
        }
    }

    private final Kg kg;
    private final SearchEngine engine;
    private final Rules rules;
    public MlClassifier(Kg kg, SearchEngine engine, Rules rules) {
        this.kg = kg; this.engine = engine; this.rules = rules;
    }

    public Data collect(List<Kg.Task> tasks, int budget, int cap) {
        SearchEngine.Params p = new SearchEngine.Params(0.4, 1.0, 1.0, 0.0, 2, 0, 0.0);
        List<double[]> xs = new ArrayList<>();
        List<Integer> ys = new ArrayList<>();
        int n = Math.min(tasks.size(), cap);
        for (int i = 0; i < n; i++) {
            Kg.Task t = tasks.get(i);
            SearchEngine.SearchOutput out = engine.search(t.pq, "astar", budget, p, null, null, "none", i);
            Set<String> truth = new HashSet<>(t.truth);
            for (SearchEngine.Path path : out.paths) {
                xs.add(rules.features(path, t.pq));
                ys.add(truth.contains(path.target()) ? 1 : 0);
            }
        }
        double[][] X = xs.toArray(new double[0][]);
        int[] y = new int[ys.size()];
        for (int i = 0; i < y.length; i++) y[i] = ys.get(i);
        return new Data(X, y);
    }

    public static final class LogReg {
        private final double[] mean, std, w = new double[7];
        private double b = 0;
        LogReg(double[] mean, double[] std) { this.mean = mean; this.std = std; }
        public static LogReg fit(double[][] z, int[] y, double[] mean, double[] std) {
            LogReg m = new LogReg(mean, std);
            int pos = 0; for (int v : y) pos += v;
            double wPos = y.length / (2.0 * Math.max(1, pos));
            double wNeg = y.length / (2.0 * Math.max(1, y.length - pos));
            double[] wt = new double[y.length];
            for (int i = 0; i < y.length; i++) wt[i] = y[i] == 1 ? wPos : wNeg;
            double lr = 0.15, l2 = 0.002;
            for (int iter = 0; iter < 600; iter++) {
                double[] g = new double[7]; double gb = 0;
                for (int i = 0; i < y.length; i++) {
                    double s = m.b;
                    for (int j = 0; j < 7; j++) s += m.w[j] * z[i][j];
                    double pred = sigmoid(s);
                    double err = (pred - y[i]) * wt[i] / y.length;
                    gb += err;
                    for (int j = 0; j < 7; j++) g[j] += err * z[i][j] + l2 * m.w[j] / y.length;
                }
                m.b -= lr * gb;
                for (int j = 0; j < 7; j++) m.w[j] -= lr * g[j];
            }
            return m;
        }
        public double proba(double[] feat) {
            double s = b;
            for (int j = 0; j < 7; j++) s += w[j] * (feat[j] - mean[j]) / std[j];
            return sigmoid(s);
        }
        public double[] coef() { return w.clone(); }
        static double sigmoid(double x) { return 1.0 / (1.0 + Math.exp(-Math.max(-30, Math.min(30, x)))); }
    }

    /** 浅层 GBDT（回归树残差提升，log-odds 空间，depth≤2）。 */
    public static final class Gbdt {
        private static final class Tree {
            int feat = -1; double thr, left, right;
            Tree leftNode, rightNode;
            double predict(double[] x) {
                if (feat < 0) return thr;
                return x[feat] <= thr ? leftNode.predict(x) : rightNode.predict(x);
            }
        }
        private final List<Tree> trees = new ArrayList<>();
        private final double base;
        private final double[] mean, std;

        private Gbdt(double base, double[] mean, double[] std) {
            this.base = base; this.mean = mean; this.std = std;
        }

        public static Gbdt fit(double[][] z, int[] y, int nEst, int maxDepth,
                               double lr, double subsample, int minLeaf, long seed,
                               double[] mean, double[] std) {
            Random rng = new Random(seed);
            double pos = 0; for (int v : y) pos += v;
            double p = Math.max(1e-4, Math.min(1 - 1e-4, pos / y.length));
            double base = Math.log(p / (1 - p));
            Gbdt m = new Gbdt(base, mean, std);
            double[] f = new double[y.length];
            Arrays.fill(f, base);
            int n = y.length;
            for (int t = 0; t < nEst; t++) {
                double[] resid = new double[n];
                for (int i = 0; i < n; i++) resid[i] = y[i] - LogReg.sigmoid(f[i]);
                int[] idx = new int[n];
                for (int i = 0; i < n; i++) idx[i] = i;
                if (subsample < 1.0) {
                    for (int i = n - 1; i > 0; i--) { int j = rng.nextInt(i + 1); int tmp = idx[i]; idx[i] = idx[j]; idx[j] = tmp; }
                }
                int subN = (int) Math.round(n * subsample);
                Tree tree = build(z, resid, Arrays.copyOf(idx, subN), maxDepth, minLeaf);
                m.trees.add(tree);
                for (int i = 0; i < n; i++) f[i] += lr * tree.predict(z[i]);
            }
            return m;
        }

        private static Tree build(double[][] z, double[] r, int[] idx, int depth, int minLeaf) {
            Tree node = new Tree();
            double sum = 0; for (int i : idx) sum += r[i];
            node.thr = sum / Math.max(1, idx.length);
            if (depth <= 0 || idx.length < 2 * minLeaf) return node;
            double bestGain = -1;
            // 每列一次排序 + 前缀和扫描：O(d · n log n)，避免 O(n²) 重复遍历
            for (int j = 0; j < 7; j++) {
                Integer[] ord = new Integer[idx.length];
                for (int k = 0; k < idx.length; k++) ord[k] = idx[k];
                final int col = j;
                Arrays.sort(ord, Comparator.comparingDouble(i -> z[i][col]));
                double prefix = 0;
                for (int k = 0; k < idx.length - 1; k++) {
                    prefix += r[ord[k]];
                    int nLeft = k + 1, nRight = idx.length - nLeft;
                    if (nLeft < minLeaf || nRight < minLeaf) continue;
                    if (z[ord[k]][j] == z[ord[k + 1]][j]) continue;
                    double thr = (z[ord[k]][j] + z[ord[k + 1]][j]) / 2;
                    double sr = sum - prefix;
                    double gain = prefix * prefix / nLeft + sr * sr / nRight - sum * sum / idx.length;
                    if (gain > bestGain) { bestGain = gain; node.feat = j; node.thr = thr; }
                }
            }
            if (node.feat < 0 || bestGain <= 1e-9) { node.feat = -1; return node; }
            int nl = 0, nr = 0;
            for (int i : idx) if (z[i][node.feat] <= node.thr) nl++; else nr++;
            int[] li = new int[nl], ri = new int[nr];
            int a = 0, b = 0;
            for (int i : idx) {
                if (z[i][node.feat] <= node.thr) li[a++] = i; else ri[b++] = i;
            }
            node.leftNode = build(z, r, li, depth - 1, minLeaf);
            node.rightNode = build(z, r, ri, depth - 1, minLeaf);
            return node;
        }

        public double proba(double[] feat) {
            double[] z = new double[7];
            for (int j = 0; j < 7; j++) z[j] = (feat[j] - mean[j]) / std[j];
            double s = base;
            for (Tree t : trees) s += 0.05 * t.predict(z);
            return LogReg.sigmoid(s);
        }

        public double[] importance() {
            double[] imp = new double[7];
            for (Tree t : trees) accumulate(t, imp);
            double sum = 0; for (double v : imp) sum += v;
            if (sum > 0) for (int j = 0; j < 7; j++) imp[j] /= sum;
            return imp;
        }

        private static void accumulate(Tree t, double[] imp) {
            if (t == null || t.feat < 0) return;
            imp[t.feat] += 1;
            accumulate(t.leftNode, imp); accumulate(t.rightNode, imp);
        }
    }

    public static double rocAuc(double[] scores, int[] y) {
        Integer[] idx = new Integer[y.length];
        for (int i = 0; i < y.length; i++) idx[i] = i;
        Arrays.sort(idx, Comparator.comparingDouble(i -> scores[i]));
        double rankSum = 0;
        int pos = 0;
        for (int v : y) pos += v;
        int neg = y.length - pos;
        if (pos == 0 || neg == 0) return 0.5;
        int i = 0;
        while (i < idx.length) {
            int j = i;
            while (j < idx.length && scores[idx[j]] == scores[idx[i]]) j++;
            if (j == i) { i++; continue; }
            double avgRank = (i + 1 + j) / 2.0;
            for (int k = i; k < j; k++) if (y[idx[k]] == 1) rankSum += avgRank;
            i = j;
        }
        return (rankSum - pos * (pos + 1) / 2.0) / (pos * neg);
    }

    public Map<String, Object> trainEval(Data data, int folds, long seed) {
        Map<String, Object> out = Json.newMap();
        int pos = 0; for (int v : data.y) pos += v;
        int neg = data.y.length - pos;
        if (pos < 2 || neg < 2) {
            out.put("error", "样本单类，无法训练");
            out.put("positives", pos); out.put("n_samples", data.y.length);
            return out;
        }
        int k = Math.min(folds, Math.min(pos, neg));
        int[][] foldIdx = stratifiedFolds(data.y, k, seed);
        double[][] z = data.scaled();
        double[] lrScores = new double[data.y.length], gbScores = new double[data.y.length];
        for (int f = 0; f < k; f++) {
            int ntr = 0, nte = foldIdx[f].length;
            for (int q = 0; q < k; q++) if (q != f) ntr += foldIdx[q].length;
            double[][] xtr = new double[ntr][7], xte = new double[nte][7];
            int[] ytr = new int[ntr], yte = new int[nte];
            int a = 0;
            for (int q = 0; q < k; q++) {
                if (q == f) continue;
                for (int i : foldIdx[q]) { xtr[a] = z[i]; ytr[a] = data.y[i]; a++; }
            }
            for (int i = 0; i < nte; i++) { xte[i] = z[foldIdx[f][i]]; yte[i] = data.y[foldIdx[f][i]]; }
            LogReg lr = LogReg.fit(xtr, ytr, data.mean, data.std);
            Gbdt gb = Gbdt.fit(xtr, ytr, 80, 2, 0.05, 0.9, 5, seed + f, data.mean, data.std);
            for (int i = 0; i < nte; i++) {
                lrScores[foldIdx[f][i]] = lr.proba(data.X[foldIdx[f][i]]);
                gbScores[foldIdx[f][i]] = gb.proba(data.X[foldIdx[f][i]]);
            }
        }
        Map<String, Object> lr = Json.newMap(), gb = Json.newMap();
        lr.put("auc", rocAuc(lrScores, data.y));
        gb.put("auc", rocAuc(gbScores, data.y));
        LogReg lrFull = LogReg.fit(z, data.y, data.mean, data.std);
        Gbdt gbFull = Gbdt.fit(z, data.y, 80, 2, 0.05, 0.9, 5, seed, data.mean, data.std);
        lr.put("coef", box(lrFull.coef()));
        gb.put("importance", box(gbFull.importance()));
        out.put("logreg", lr);
        out.put("gbdt", gb);
        out.put("n_samples", data.y.length);
        out.put("positives", pos);
        out.put("folds", k);
        out.put("feature_names", Arrays.asList(Rules.FEATURE_NAMES));
        return out;
    }

    private static List<Double> box(double[] a) {
        List<Double> out = new ArrayList<>();
        for (double v : a) out.add(v);
        return out;
    }

    private static int[][] stratifiedFolds(int[] y, int k, long seed) {
        List<Integer>[] buckets = new List[k];
        for (int i = 0; i < k; i++) buckets[i] = new ArrayList<>();
        int[] cnt = new int[k];
        Random rng = new Random(seed);
        for (int cls = 0; cls <= 1; cls++) {
            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < y.length; i++) if (y[i] == cls) ids.add(i);
            Collections.shuffle(ids, rng);
            for (int i = 0; i < ids.size(); i++) buckets[(cnt[i % k]++) % k].add(ids.get(i));
        }
        int[][] out = new int[k][];
        for (int i = 0; i < k; i++) {
            out[i] = new int[buckets[i].size()];
            for (int j = 0; j < out[i].length; j++) out[i][j] = buckets[i].get(j);
        }
        return out;
    }

    /** 基因级 ML 剪枝对照：基线 vs 只保留预测概率 ≥ 阈值的路径。 */
    public Map<String, Object> geneLevelPrune(List<Kg.Task> tasks, int budget, int cap, double threshold) {
        Data data = collect(tasks, budget, cap);
        if (data.y.length < 4) return Json.newMap();
        int pos = 0; for (int v : data.y) pos += v;
        if (pos == 0 || pos == data.y.length) return Json.newMap();
        Gbdt gb = Gbdt.fit(data.scaled(), data.y, 60, 3, 0.05, 1.0, 5, 2026, data.mean, data.std);
        int n = Math.min(tasks.size(), cap);
        SearchEngine.Params p = new SearchEngine.Params();
        int baseHit = 0, pruneHit = 0;
        for (int i = 0; i < n; i++) {
            Kg.Task t = tasks.get(i);
            SearchEngine.SearchOutput out = engine.search(t.pq, "astar", budget, p, null, null, "none", i);
            List<String> base = engine.rankGenes(t.pq, out.paths, null, "none");
            if (intersects(base.subList(0, Math.min(10, base.size())), t.truth)) baseHit++;
            List<SearchEngine.Path> keep = new ArrayList<>();
            for (SearchEngine.Path path : out.paths) {
                if (gb.proba(rules.features(path, t.pq)) >= threshold) keep.add(path);
            }
            List<String> pruned = engine.rankGenes(t.pq, keep, null, "none");
            if (intersects(pruned.subList(0, Math.min(10, pruned.size())), t.truth)) pruneHit++;
        }
        Map<String, Object> o = Json.newMap();
        o.put("baseline_top10", baseHit / (double) n);
        o.put("gene_level_prune_top10", pruneHit / (double) n);
        o.put("threshold", threshold);
        o.put("n_tasks", n);
        return o;
    }

    private static boolean intersects(List<String> a, List<String> b) {
        Set<String> s = new HashSet<>(b);
        for (String x : a) if (s.contains(x)) return true;
        return false;
    }
}
