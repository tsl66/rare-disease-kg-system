# 面向低资源场景的知识图谱多跳混合推理系统

Java 后端 + 原生 Web 前端。输入 2–5 个症状，在 HPO-like 知识图谱上做多跳推理，输出致病基因排序。
包含 BFS / A* / MCTS 搜索、7 维遗传算法参数优化、LLM 语义引导与本体幻觉裁决、规则与机器学习过滤。

---

## 一、快速启动

环境：JDK 12 及以上。

Windows：运行 `start.bat`
Linux / macOS / Git Bash：`bash start.sh`

或手动编译运行：

```bash
mkdir -p out
javac -encoding UTF-8 -d out src/main/java/com/rarekg/*.java
java -cp out com.rarekg.App
```

浏览器打开 <http://127.0.0.1:8080/>。端口可用环境变量 `PORT` 修改，默认 8080。

---

## 二、目录结构

```
rare-disease-kg-system/
├── data/kg.json                              知识图谱与 240 道题
├── src/main/java/com/rarekg/
│   ├── App.java                              HTTP 服务与静态资源
│   ├── Json.java                             JSON 编解码
│   ├── Kg.java                               图谱模型、ancestors/IC、MICA/Resnik/BMA
│   ├── SearchEngine.java                     BFS / A* / MCTS 搜索、h(n)、路径打分
│   ├── LlmSimulator.java                     LLM 模拟与本体幻觉裁决
│   ├── Rules.java                            R1–R4 规则与 7 维路径特征
│   ├── GeneticOptimizer.java                 遗传算法（7 维启发参数）
│   ├── MlClassifier.java                     LogReg / GBDT、5 折 AUC、基因级剪枝
│   ├── ExperimentService.java                预算扫描、幻觉消融、12 配置矩阵等实验
│   └── ApiHandler.java                       REST 路由
├── web/
│   ├── index.html                            页面
│   ├── styles.css                            样式
│   └── app.js                                API 调用与 SVG 可视化
├── start.bat / start.sh                      编译并启动
└── README.md
```

图谱含 297 个表型节点（4 层 DAG）、60 个疾病、60 个基因，共 417 个节点；
240 道题按疾病切分 train 144 / val 48 / test 48。

---

## 三、REST API

| 方法 | 路径 | 功能 |
|---|---|---|
| GET | `/api/health` | 服务状态与 Java 版本 |
| GET | `/api/meta` | 图谱统计、病例列表、默认参数 |
| GET | `/api/tasks?split=test&limit=60` | 任务列表 |
| GET | `/api/node?id=HP:000204002` | 节点属性、IC 与邻接边 |
| POST | `/api/reason` | 单病例推理：基因排序、推理链、足迹、幻觉审计、算法对比 |
| GET | `/api/experiments/budget-sweep` | 预算扫描（4 算法 × 多档预算） |
| GET | `/api/experiments/llm-ablation` | 幻觉率 0.1→0.5，盲信与裁决器对比 |
| GET | `/api/experiments/matrix` | 12 配置消融矩阵 C0–C11 |
| GET | `/api/experiments/ga` | 遗传算法优化 7 维 h(n) |
| GET | `/api/experiments/ml` | LogReg / GBDT 5 折 AUC 与基因级剪枝对照 |
| GET | `/api/experiments/run-all` | 运行全部实验（约 2 秒） |

`/api/reason` 请求示例：

```json
{
  "task_id": "te-OMIM:619611-8",
  "algo": "astar", "budget": 15,
  "llm_mode": "arbited", "hallucination_rate": 0.4, "miss_rate": 0.1,
  "lam": 0.4, "eps": 1.0, "beta": 1.0, "gamma": 0.0,
  "f_idx": 2, "d_idx": 0, "r3": true, "r4": true, "r2": false
}
```

---

## 四、实现说明

- 预算：按访问过的不同图节点数计算。路径打分经过疾病加权，聚合用 `max` + `0.05·ln(1+|Π(g)|)`。
- LLM：只提出候选动作、给出路径 reward 和中文解释。生成的节点与解释中的本体 ID 由图谱校验，虚构节点会被拦截。
- 规则：启用 R3、R4；R2 默认关闭。
- 机器学习：GBDT / LogReg 用 Java 实现。5 折 AUC 与特征方向与 scikit-learn 版一致，数值略有差异。

---

## 五、前端页面

- **推理实验台**：选择病例、算法、预算、LLM 模式、规则开关和 7 维启发参数；改动后自动请求 `/api/reason`，更新推理链、基因排序、同预算算法对比、搜索足迹和解释审计。盲信 LLM 模式下虚构基因以红色「虚构」标出。
- **图谱浏览器**：按节点 ID 或示例节点查询；节点不存在时提示结构幻觉。邻域图与邻接列表可点击跳转。
- **消融实验**：进入后并行计算 5 组实验，可按 20 / 40 / 60 题重算或单项重算；每张图下方显示根据当前结果生成的结论；GA 卡片可把参数应用到实验台。
- **系统与原理**：架构图、建模公式、接口列表与结果数字卡片。
