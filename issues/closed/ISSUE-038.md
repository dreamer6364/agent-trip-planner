# ISSUE-038 · docker-compose 对外暴露无认证中间件，容器以 root 运行并挂载 docker.sock

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-038 |
| 优先级 | **P1** |
| 模块 | docker-compose.yml |
| 类型 | 安全-部署 |
| 状态 | **CLOSED**（已修复，v1.38.38） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-13 |
| 发现人 | 测试 |
| 修复人 | 开发 |

## 位置

docker-compose.yml:20-21（mysql）、36-50（redis）、85-87（kafka）、125-147（jaeger）、154（vector）、28

## 问题描述

Compose 端口映射不写 IP 即绑定 0.0.0.0：redis 无 --requirepass 却暴露 6379，mysql 暴露 3307，kafka
暴露 9092。jaeger 显式 user: root；vector 挂载 /var/run/docker.sock 与 /var/lib/docker/containers。
健康检查 mysqladmin ping -p${MYSQL_ROOT_PASSWORD} 会把 root 密码放进容器进程命令行。

## 代码证据

```
docker-compose.yml:36-50  redis: command: redis-server --appendonly yes --maxmemory 512mb（无 requirepass）
  ports: - "6379:6379"   // 绑定 0.0.0.0
docker-compose.yml:125-147  jaeger: user: root
docker-compose.yml:154  vector: - /var/run/docker.sock:/var/run/docker.sock:ro
docker-compose.yml:28   mysqladmin ping -p${MYSQL_ROOT_PASSWORD}
```

## 影响

开发机在局域网/公网可达时，Redis/MySQL 被任意读写（Redis 无密码可写 RDB 提权）；docker.sock 挂载等价于
宿主机 root 权限；root 密码可从 docker inspect / ps 读取。

## 复现 / 触发条件

docker compose up -d 后从局域网另一台机器 redis-cli -h <ip> 直连，观察无需密码

## 修复建议

1) 所有中间件端口改为 127.0.0.1:PORT:PORT；
2) redis 增加 --requirepass；
3) jaeger 移除 user: root；
4) 评估 docker.sock 挂载是否必要，非必要则移除；
5) 健康检查改用不暴露密码的方式（如 mysqladmin ping 配合配置文件或 --defaults-file）。

---

# 修复记录（v1.38.38）

五项修复建议**全部落地**，另额外发现并修掉一个**连带缺陷**（见下）。

## 1. 端口只监听回环

`mysql` 3307、`redis` 6379、`kafka` 9092/29092、`victoria-metrics` 8428、`jaeger` 16686/4317/4318
全部写成 `"127.0.0.1:HOST:CONTAINER"`。

关键认知：**`"6379:6379"` 与 `"0.0.0.0:6379:6379"` 完全等价**，前者只是"看起来人畜无害"。
Compose 的这个默认值是危险的 —— 开发环境长期只有一台机器，问题因此从不暴露。

## 2. Redis 启用 `--requirepass`

```yaml
    environment:
      REDIS_PASSWORD: ${REDIS_PASSWORD:?REDIS_PASSWORD not set - configure in .env}
    command:
      - sh
      - -c
      - 'exec redis-server --appendonly yes --maxmemory 512mb
         --maxmemory-policy allkeys-lru --requirepass "$$REDIS_PASSWORD"'
```

**`$$` 是必须的**：写成单个 `$`，Compose 会在**本机**就地替换，明文口令随即被烧进
镜像/容器的 `Config.Cmd`，`docker inspect` 一查就有。写成 `$$` 才是把 `$REDIS_PASSWORD`
原样传进容器、由容器内的 `sh` 在启动时展开。

健康检查相应改为 `redis-cli ping`（redis-cli 会自动读取 `REDISCLI_AUTH` 环境变量），
命令行里不出现口令。

## 3. jaeger 移除 `user: root`

动手前先查了 `jaegertracing/all-in-one` v1.50.0 的 Dockerfile，确认其声明了 `USER 10001`，
因此**直接删掉 `user: root` 即落到非 root**，无需额外配置。
（教训：删除 `user: root` 不等于自动变安全 —— 若镜像默认就是 root，必须显式指定非 root 用户。）

## 4. vector 的 `docker.sock` 改为按需启用

评估结论：**当前配置下这个挂载是必要的** —— vector.yaml 的 `docker_logs` 源必须经
Docker API 读取容器日志，且 transforms 依赖 `container_labels` 推导 `.service`。
直接移除会连带丢掉服务归属与 `exclude_labels` 过滤，属于功能性回退。

因此改为**默认不启动**：

```yaml
    profiles: ["observability"]
    security_opt:
      - no-new-privileges:true
```

需要日志收集时：`docker compose --profile observability up -d`。
生产环境应改用 socket proxy（如 `tecnativa/docker-socket-proxy`，仅开放 `CONTAINERS=1`）
或改用文件日志采集。

顺带纠正一个认知：`- /var/run/docker.sock:/var/run/docker.sock:ro` 里的 `:ro`
**是假安慰** —— 它限定的是套接字文件的权限，而容器实际是拿它向 Docker **API**
发任意请求。这不减损任何危险性。

## 5. MySQL 健康检查不再携带口令

改为：

```yaml
      test: ["CMD", "mysqladmin", "ping", "-h", "127.0.0.1"]
```

依据是 MySQL 文档对 `mysqladmin ping` 的说明：**只要服务器有响应就退出 0**，
`Access denied` 也算"活着"，不可达才退出 1。本机实测三种情形确认：

| 情形 | 退出码 |
|---|---|
| 无凭据（Access denied） | 0 |
| 错误口令 | 0 |
| 端口不通（服务器未起） | 1 |

## 附带发现并修掉的缺陷：Redis 配置前缀整体失效

**这是本次修复过程中撞出来的，issue 原文没有提到。**

6 个服务的 `application.yml` 都把 Redis 配置写在 `spring.redis.*` 下：

```yaml
spring:
  redis:
    host: ...
    password: ...
    database: N
```

而 Spring Boot 3 的 `RedisProperties` **绑定前缀已经改成 `spring.data.redis`**。
用 `javap -v` 读 `spring-boot-autoconfigure-3.1.5.jar` 里
`org.springframework.boot.autoconfigure.data.redis.RedisProperties` 的字节码确认：

```
RuntimeVisibleAnnotations:
    org.springframework.boot.context.properties.ConfigurationProperties(
      prefix="spring.data.redis"
    )
```

后果：这些配置被**静默忽略** —— 不报错、不告警。最直接的伤害是
**各服务的 `database` 隔离（auth=0 / trip=1 / plan=2 / worker=3 / notification=4 / gateway=5）
从未生效，全都挤在 db0**，跨服务 key 冲突只是时间问题。

更关键的是**它与本 issue 直接耦合**：不先统一前缀，给 compose 的 redis 加
`--requirepass` 会导致所有服务立刻连不上。所以这里一并修了：
6 个 `application.yml` 的 `spring.redis` → `spring.data.redis`，
3 个 `TokenBlacklistRedisConfig` 里的 `@Value("${spring.redis.*}")` 同步改名。

> 注：`@Value("${spring.redis.password:}")` 之所以"看起来能用"，是因为 `@Value` 读的是
> Environment 里的**原始 key**，不受 Boot 属性绑定前缀变更影响。这正是本缺陷隐蔽的原因 ——
> 一半代码路径读到、另一半（Boot 自动配置的主连接工厂）读不到。

## 验证

| 项 | 结果 |
|------|------|
| `docker compose --env-file .env config` | **解析通过 exit=0**，所有 published 端口均 `host_ip: 127.0.0.1` |
| 静态守卫 `DockerComposeSecurityTest`（9 项） | 9/9 通过 |
| 反向验证（还原 docker-compose.yml / 6 个 application.yml / 3 个 Config / start-all.ps1 到 HEAD） | **9/9 全红**，每条均因对应真实缺失而失败 |
| 恢复修复后 | 9/9 全绿 |
| 全仓 `mvn -o test` | BUILD SUCCESS |

## 遗留

1. 端口改绑回环后，从其它机器/容器访问这些中间件需走反向代理或 SSH 隧道。
2. jaeger 若此前已用 root 建过 `jaeger_data` 卷，切到 `USER 10001` 后会无写权限 ——
   需先重建卷（`docker compose down -v`）。
3. 未做真实容器启动验证（本机 Docker 守护进程未运行），建议上线前手验：
   redis 需要口令、jaeger 非 root、默认不启动 vector。
