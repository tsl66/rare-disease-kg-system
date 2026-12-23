# 面向低资源场景的知识图谱多跳混合推理系统

《人工智能》选修课期末项目 · 前后端完整实现（Java 后端 + Web 前端）

将「输入 2–5 个症状 → 在 HPO-like 知识图谱上多跳推理 → 输出致病基因排序」建模为状态空间搜索，
实现 **BFS / A* / MCTS 统一预算内核 + 7 维遗传算法优化启发函数 + LLM 受限语义引导与本体幻觉裁决 + 规则/ML 混合过滤**，
并提供实时 REST API 与交互式可视化实验台。

---

## 一、快速启动（零第三方依赖）

环境要求：**JDK 12+**（已验证 Java 12.0.1），无需 Maven、无需联网、无需 API Key。

**Windows**：双击 `start.bat`（或在项目目录运行 `start.bat`）  
**Linux / macOS / Git Bash**：`bash start.sh`

手动启动：

```bash
mkdir -p out
javac -encoding UTF-8 -d out src/main/java/com/rarekg/*.java
java -cp out com.rarekg.App
```

浏览器打开 <http://127.0.0.1:8080/>。可通过环境变量 `PORT` 修改端口（默认 8080）。

---

## 二、目录结构

```
rare-disease-kg-system/
├── data/kg.json                              自包含 HPO-like 知识图谱与 240 道题
├── src/main/java/com/rarekg/
│   ├── App.java                              HTTP 服务入口 + 静态资源服务
│   ├── Json.java                             零依赖 JSON 编解码
│   ├── Kg.java                               图谱模型、ancestors/IC、MICA/Resnik/BMA
│   ├── SearchEngine.java                     BFS/A*/MCTS 统一搜索、h(n)、max 聚合打分
│   ├── LlmSimulator.java                     LLM 三件套 + 官方本体幻觉裁决器
│   ├── Rules.java                            R1–R4 规则与 7 维路径特征
│   ├── GeneticOptimizer.java                 7 维染色体 GA 优化启发函数
│   ├── MlClassifier.java                     纯 Java LogReg + GBDT + 5 折 AUC + 基因级剪枝
│   ├── ExperimentService.java                预算扫描 / 幻觉消融 / 12 配置矩阵 / 一键复现
│   └── ApiHandler.java                       REST 路由
├── web/
│   ├── index.html                            单页应用
│   ├── styles.css                            样式
│   └── app.js                                API 调用与 SVG 可视化
├── start.bat / start.sh                      一键编译启动
└── README.md                                 本说明
```

数据规模：297 个表型节点（4 层 DAG）、60 个疾病、60 个基因、417 个节点；
240 道题按疾病切分 train 144 / val 48 / test 48，杜绝同疾病泄漏。
Dataset 由同一确定性生成逻辑导出自实验三 `kg.pkl`，与论文实验口径一致。

---

## 三、REST API

| 方法 | 路径 | 功能 |
|---|---|---|
| GET | `/api/health` | 后端状态与运行时版本 |
| GET | `/api/meta` | 图谱统计、真实病例列表、默认参数 |
| GET | `/api/tasks?split=test&limit=60` | 任务列表 |
| GET | `/api/node?id=HP:000204002` | 节点属性、IC 与邻接边 |
| POST | `/api/reason` | 单病例实时多跳推理：排序、推理链、足迹、幻觉审计、算法对比 |
| GET | `/api/experiments/budget-sweep` | 预算扫描（4 算法 × 多档预算） |
| GET | `/api/experiments/llm-ablation` | 幻觉率 0.1→0.5，盲信 vs 裁决器 |
| GET | `/api/experiments/matrix` | 12 配置消融矩阵 C0–C11 |
| GET | `/api/experiments/ga` | 遗传算法在线优化 7 维 h(n) |
| GET | `/api/experiments/ml` | LogReg / GBDT 5 折 AUC 与基因级剪枝对照 |
| GET | `/api/experiments/run-all` | 一键复现全部实验（约 2 秒） |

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

- **统一预算口径**：三算法预算均按「访问过的不同图节点数」计算；打分按路径经过疾病加权，聚合用 `max` + `0.05·ln(1+|Π(g)|)`。
- **LLM 定位**：只做动作提案、路径 reward 与中文解释，绝不直接给答案；编造节点与解释文本中的本体 ID 由官方 KG 硬判定。
- **规则取舍**：仅保留经验证安全的 R3/R4，R2（多效性降权）默认关闭，勾选可复现负结果。
- **ML 实现**：为避免外部依赖，GBDT/LogReg 在 Java 中从零实现；与 Python 版 scikit-learn 存在数值差异，但 5 折 AUC、特征方向与「基因级剪枝中性、中间节点预剪枝分布外有害」的结论一致。

---

## 五、前端交互说明（四视图独立侧栏）

- **推理实验台**：病例选择 / 随机一题、算法切换、预算滑杆、LLM 三模式与幻觉率、R2–R4 开关、7 维启发参数（含首次点击即在线计算并载入 GA 最优解）；任何控件改动都会立即重新请求 `/api/reason`，结果区同步更新结论横幅、KPI、SVG 推理链、基因排序、同预算算法对比、搜索足迹回放与解释审计。盲信模式下虚构基因在排序表中以红色「虚构」行标出。
- **图谱浏览器**：输入节点 ID 或点击示例节点查询；节点不存在时明确提示「结构幻觉、会被裁决器拦截」；邻域图与邻接列表均可点击跳转。
- **消融实验**：进入即并行计算 5 组实验并显示每组状态点；支持按 20/40/60 题规模整组重算或单项重算；每张图表下方给出基于实时数字自动生成的结论句；GA 卡片可直接「应用到实验台」。
- **系统与原理**：架构分层图、建模公式、11 个 REST 接口列表与关键实验数字卡片（由后端实时结果填充）。
