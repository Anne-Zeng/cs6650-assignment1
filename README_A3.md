# Assignment 3 — 实现与性能报告

[提交版 PDF](output/pdf/assignment3-design-and-performance.pdf) · [Oregon EC2 正式运行与配置](load-tests/results/ec2-formal/README.md)

下文记录本地部署和测试步骤。

保留 A2：`server-v2` 接收刷卡和 WebSocket；`consumer` 仍是 A2。
新增 `consumer-v3`：可靠 write-behind、PostgreSQL 历史查询及统计。
本地复现使用独立的 Docker 项目和数据卷。

## 启动与验证

Java11、Maven、Python3.9+、Docker Desktop 准备好后，在项目根目录：

```bash
./deployment/local-a3-up.sh
./deployment/test-a3.sh
python3 monitoring/verify_a3_local.py --day 270
python3 load-tests/run.py --mode smoke --docker
```

故障测试使用两个相邻的空 day；再次运行要换日期。不要同时运行多个测试发送器。
本地地址：ingest `http://localhost:18280` / `18282`；consumer `18281`。
首次启动生成 `deployment/.env.a3`，包含随机本地密码，已被 Git 忽略。

```bash
curl 'http://localhost:18280/skiers/1/stats?season=2026&resortID=1&dayID=1'
curl 'http://localhost:18280/analytics/metrics?skierID=1&resortID=1&dayID=1&n=100'
curl 'http://localhost:18281/drain'
```

Stats/Analytics 读取 PostgreSQL，默认最终一致性；201仅代表进入 broker。
数据库故障返回503；不会用内存结果冒充持久化查询。WebSocket 仍使用热榜单。
`/drain` 同时等待数据库待写日志及通知 outbox。

`GET /analytics/metrics` 的 `yesterdayByResort` 返回上一个 UTC 自然日各雪场的刷卡次数和累计垂直米数。
客户端报告显示统计日期和最近成功刷新时间 `lastUpdatedAt`。默认每 5 分钟刷新一次；
刷新间隔和数据来源见[历史报表说明](database/README.md#yesterdays-resort-report)。

## 作业里的查询是什么意思

一次 `swipe` 是一次缆车入口刷卡。系统据此计一次 `run`，并累加该缆车对应的垂直高度。例如，在同一雪场同一天乘 3 号缆车两次（每次 200 米）、5 号缆车一次（300 米），个人记录是 3 次、700 米，最常乘的缆车为 3 号。

| 输入 | 返回的结果 | 课程耗时目标 |
|---|---|---|
| 滑雪者 ID | 总次数、总垂直高度、最常乘缆车，以及按雪场和日期分组的明细 | < 200 ms |
| 雪场、日期、N | 当天在该雪场按个人累计垂直高度降序排列的前 N 人 | 前 100 人 < 100 ms |
| 滑雪者 ID | 去过的雪场，以及该人最后一次在每个雪场刷卡的时间 | < 50 ms |
| 开始、结束时间 | 时间窗内至少刷过一次卡的不同人数，同一人跨雪场也只算一次 | < 500 ms |

Analytics 使用查询时间窗。每秒或每分钟的刷卡数按事件计数；最活跃滑雪者按累计垂直高度排序；本项目将最忙雪场定义为刷卡次数最多的雪场。参与模式按 UTC 星期几和小时分组，同时显示不同人数和刷卡数。

个人接口 `GET /skiers/42/stats` 从 PostgreSQL 查 42 号滑雪者。假如第 11 次刷卡刚被接收，数据库里仍是 10 次，立即查询可能读到 10，后台提交后能读到 11。这是延后写入（write-behind）与立即读到自己刚写的数据（read-your-own-writes）之间的取舍。A3 要求实现接口并说明选择，Week 13 是对以后课程的引用。

测试客户端在排空后请求 `GET /analytics/metrics`，参数可包括 skierID、resortID、dayID、startTime、endTime 和 n。接口在一个 JSON 中返回核心和分析查询结果，客户端记录原文并保留截图。

## 文件入口

- `database/schema.sql`：原始事件、四类汇总、索引；`DESIGN.md` 为精简设计文稿。
- `consumer-v3/README.md`：事务边界、线程池、重试、死信、一致性与配置。
- `monitoring/collect_a3.py`：队列、日志、连接池、DB指标和本地容器资源。
- `monitoring/verify_a3_local.py`：跨节点、断库、进程重启、幂等与真实死信验证。
- `load-tests/README.md`：五组 batch实验、50万/100万/耐久测试命令及证据解释。
- `results/a3-local`：实际本地验证记录；与旧 A2 结果分开保存。

## 备份

`./database/backup-local.sh` 创建一致的 PostgreSQL custom-format dump。
要测试恢复，应创建新的本地数据库，再用 `pg_restore` 恢复到新库；不要覆盖原库。
SQLite journal需要停 consumer 后备份整个持久化目录，或使用SQLite备份API。
只恢复过旧 PostgreSQL 备份而没有对应日志/重放计划，不能保证没有数据损失。

## 性能与验收

[本地实测与逐项结论](results/a3-local/performance/README.md) 列出单节点和双节点的吞吐、积压、重试、耐久曲线及查询时延。
[课程要求核对表](REQUIREMENTS_A3.md) 对应代码、测试和原始证据。
[英文报告](output/pdf/assignment3-local-performance.pdf) 前两页为数据库设计，其后为实测结果与客户端截图。
