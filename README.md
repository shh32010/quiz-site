# 专转本计算机刷题

江苏专转本（计算机专业大类）刷题网站。**Vue 3 + Spring Boot + PostgreSQL** 全自建架构。

## 技术栈

| 层 | 选型 |
|---|---|
| 前端 | Nuxt 3（Vue 3 + SSR） + Tailwind |
| 后端 | Spring Boot 3.5.16 + Java 21 + Spring Security(JWT) |
| 数据库 | PostgreSQL 17 |
| 缓存 | Redis 8 |

## 目录

```
quiz-site/
├── backend/        Spring Boot 后端（端口 8080）
│   └── src/main/java/com/quiz/
│       ├── auth/         注册登录（JWT + BCrypt）
│       ├── knowledge/    知识库讲义、搜索与阅读进度
│       ├── chapter/      章节树 / 课程统计
│       ├── practice/     练习会话、判分与历史
│       ├── wrong/        错题本
│       ├── favorite/     收藏
│       ├── compose/      随机/章节组卷
│       ├── paper/        真题卷
│       ├── feedback/     题目与内容反馈
│       ├── announcement/ 站内公告
│       ├── admin/  stats/  report/  ai/
│       └── common/ config/  公共与配置
├── frontend/       Nuxt 3 前端（本地开发 3000 / 生产 3100）
│   ├── pages/            首页、章节、练习、知识库（course/kp/section）、搜索、错题、收藏、组卷、报告、账户与管理后台
│   ├── components/       知识块渲染、练习/反馈、管理后台六大工作台（admin/）、导航与通用 UI
│   ├── e2e/              Playwright 桌面 + 移动双视口端到端测试与离线 Mock 服务
│   ├── public/kb-assets/ 讲义图片与重绘资源
│   └── nuxt.config.ts    /api 反代到后端
├── .env.example    环境变量脱敏示例模板
├── docs/           规范（KNOWLEDGE_STANDARD）、SQL、Nginx/运维与历史归档（见 docs/README.md）
├── docs/project/   本机项目文档（Git 忽略）
├── docs/reference/ 大纲与真题（Git 忽略）
├── private/        本机原始资料与工作区（Git 忽略）
└── scripts/        备份拉取与日常巡检辅助脚本
```

## 本地开发

### 后端

```bash
cd backend
# 环境变量参考根目录 .env.example（QUIZ_DB_URL / QUIZ_DB_USER / QUIZ_DB_PASSWORD / QUIZ_JWT_SECRET 等）
mvn spring-boot:run
mvn -B test package  # 运行后端单元测试并构建可执行 JAR
```

### 前端

```bash
cd frontend
npm install
npm run dev          # http://localhost:3000
npm test             # Vitest 单元测试
npm run typecheck    # Nuxt / vue-tsc 类型检查
npm run test:e2e     # 离线双视口 Playwright 端到端测试
```

## 生产部署（阿里云 ECS）

| 服务 | 方式 | 端口 |
|---|---|---|
| 后端 | systemd `quiz-backend`，jar 在 `/opt/quiz-backend` | 8080 |
| 前端 | systemd `quiz-frontend`，`.output` 在 `/opt/quiz-frontend` | 3100 |
| 数据库 | PostgreSQL 17 本机 | 5432 |
| 缓存 | Redis | 6379 |

环境变量通过 `EnvironmentFile` 注入（`/opt/quiz-site/.dbapp.env`、`.backend.env`），**不入库**。

可用性监控：由独立外部节点运行的 Uptime Kuma 定时拨测 `/api/health`、前端首页、TLS 证书有效期与 HTTPS 443 端口（面板与凭据信息仅保存在本机 `docs/project/STATUS.md`，不入库）。

## 核心接口概览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/health` | 健康检查与题池可用探针 |
| GET | `/api/announcement` | 当前站内公告配置 |
| POST | `/api/auth/register` / `/api/auth/login` | 注册与登录（双层防爆破冷却，返回 JWT） |
| GET | `/api/auth/me` | 当前登录用户信息（需 Bearer） |
| GET | `/api/chapters/tree` / `/api/courses` | 考纲三级章节树（含综合题虚拟节点）与课程统计 |
| GET | `/api/knowledge/tree` / `/api/knowledge/section/{id}` | 考纲知识库树与结构化精编讲义 |
| GET/PUT | `/api/knowledge/progress` | 登录用户三级考点阅读进度同步 |
| GET | `/api/papers` / `/api/papers/{id}` | 历年真题列表与分节详情 |
| GET | `/api/questions` / `/api/questions/search` | 题库浏览与全文检索（**不含标准答案**） |
| POST | `/api/practice/start` / `/answer` / `/finish` | 登录刷题会话、判分与交卷结算 |
| POST | `/api/guest/answer` | 游客与讲义随堂自测受控判分（按日配额限流） |
| GET | `/api/wrong` / `/api/favorites` / `/api/report` | 错题本间隔复习、收藏夹分页与学情报告 |
| POST | `/api/ai/explain` | 题目 AI 引导/解析/变式答疑（单飞合并与失败退额） |
| POST/GET | `/api/feedback` / `/api/feedback/mine` | 题目勘误/联系作者提交与个人反馈回显 |
| ALL | `/api/admin/**` | 管理后台六大工作台（数据大盘、反馈与高错巡检、受控非金标题快修/回滚、缓存刷新、用户与工单、公告热更新、只追加审计，仅 `ROLE_ADMIN`） |

## 数据规模与文档导航

题库总计 54,223 行（活跃 44,341 题，前台可练 44,309 题，金标基准题 200 题），收录 27 套历年真题（2009–2025 年 23 套 100% 原卷满额覆盖，2005–2008 年 4 套早期真题按现存收录版全量可练，库内已录真题 0 隔离缺口），考纲 232 个三级节点实现 100% 结构化精编讲义覆盖。
- 公开规范、SQL 基线与运维脚本索引见 [`docs/README.md`](docs/README.md)，讲义编写与着色标准见 [`docs/KNOWLEDGE_STANDARD.md`](docs/KNOWLEDGE_STANDARD.md)，环境变量模板见 [`.env.example`](.env.example)。
- 本机日常运维手册见 `docs/project/STATUS.md`，待办与里程碑见 `docs/project/TODO.md`，考试大纲/真题与原始题库资料见 `docs/reference/`、`private/reference/`（均本机保留，Git 忽略）。

## 约定

- **答案永不下发**：`correct` 不出现在任何公开浏览或检索接口中，仅在作答后经受控判分接口返回
- **最小权限防线**：应用数据库账号对 `t_question` 仅具 `SELECT` 只读权限；后台非金标题快修与回滚统一经 `SECURITY DEFINER` 受控函数原子执行并写入只追加表 `admin_audit_log`
- 密钥只走环境变量（参考 `.env.example`），仓库不含任何凭据
- 代码与 SQL 注释统一使用中文
- Git 只提交代码、SQL 迁移和运维脚本；`docs/project/`、`docs/reference/`、`private/` 为本机资料，已忽略
- `docs/archive/` 仅保留各次数据修复的 Markdown 说明；一次性 SQL、结果 CSV/JSON/JSONL 与处理脚本存放于本机 `private/archive-data/`，不入库
