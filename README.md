# codescope

基于 Eclipse JDT 的 MCP 工具。给定一个 Java 类+方法名，返回**所有调用方**的嵌套调用链树。

## 快速开始

```bash
mvn package
# 产出 target/codescope.jar
```

### CLI 模式

```bash
java -jar target/codescope.jar trace-callers com.example.Foo bar --project /abs/path
java -jar target/codescope.jar find-call-sites com.example.Foo bar --project /abs/path
java -jar target/codescope.jar find-symbols validate --project /abs/path --kind method
```

### MCP 模式（给 AI 用）

```bash
java -jar target/codescope.jar
```

无参数启动 = MCP server over stdio。Claude Desktop 配置：

```json
{
  "mcpServers": {
    "codescope": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/codescope.jar"]
    }
  }
}
```

## 工具

| 工具 | 功能 |
|------|------|
| `trace_callers` | 目标方法的所有调用方嵌套树，`max_depth` 控制展开层数 |
| `trace_callees` | 目标方法的所有被调方嵌套树（向下），`max_depth` 控制展开层数 |
| `find_call_sites` | 目标方法的所有调用点（精确行号），`offset`/`limit` 分页 |
| `find_symbols` | 按名称子串搜索符号定义位置，可选 `fuzzy` 容错匹配与 `offset` 分页；也能按 mapper SQL 正文搜 |

四个工具共享索引缓存。所有工具都支持 `project`（项目路径）、`refresh`（重建索引）、`include_tests`（索引测试代码）参数。结果附带源码行 `snippet`；`trace_callers` / `trace_callees` 的节点与 `find_call_sites` 的条目在框架入口处带 `entryPoint` 标记、`@Transactional` 边界带 `transactional` 标记；`find_symbols` 附带 `match` 匹配说明；`find_call_sites` / `find_symbols` 附带 `total` 总数。

MyBatis mapper XML 也会被解析（`include_tests` 同样作用于 `src/test/resources`）：`trace_callees` 一个 mapper 接口方法时，会把对应的 SQL 语句作为叶子节点挂上（`sql` 字段，`<include>` 已展开成真实列）；`find_symbols` 可以用 `kind=mapper-statement` 按 statement id 或 **SQL 正文**搜到（含 `<sql>` 片段和 `<resultMap>`）。

框架相关能力：

- **Spring 入口识别**：`@RestController`/`@RequestMapping`/`@Scheduled` 等注解、`@ControllerAdvice`/`@ExceptionHandler`、`ApplicationListener`、`CommandLineRunner`/`ApplicationRunner`、`@PostConstruct`/`@PreDestroy` 等都会标 `entryPoint`。
- **Lombok**：`@Data`/`@Getter`/`@Setter`/`@Value` 生成的访问器会被合成进符号表和调用边（JDT 不跑注解处理器，所以不做这一步这些方法就是不可见的）。
- **MyBatis-Plus 委托**：`XxxServiceImpl extends ServiceImpl<XxxMapper, E>`（含经项目基类间接继承，如 `XxxServiceImpl extends BaseServiceImpl<XxxMapper, E>`）的 CRUD 方法会跨框架委托到项目里的 mapper（按调用点 receiver 的静态类型限定到具体 Service 接口，不会串到别的服务），调用链不停在库边界。

**磁盘缓存**：两层，都在 `~/.cache/codescope/`，`-Dcodescope.cache.dir=<dir>` 可覆盖目录。

- **classpath 缓存**：`mvn dependency:build-classpath` 的结果按 pom 内容 + Maven 参数缓存。这一步在依赖已下载后仍要 ~28s（MyBatis-3 实测，主要是在线元数据解析），缓存后 ~2s。
- **索引缓存**：索引按「源码 + mapper XML + pom 内容 + 工具自身字节码」的指纹缓存，命中后直接反序列化（实测 386 文件的项目 ~26s → ~2s）。

两者都在 pom/源码变化时自动失效；依赖版本变化而 pom 未变（SNAPSHOT 覆盖）时仍需 `refresh`。索引构建的并发解析有上限（`max(4, 核数×2)`），内存占用在 512MB 堆内可完成。

详细参数见 [`docs/direct-stdio-usage.md`](docs/direct-stdio-usage.md) 或运行 `--help`。

## 配置

支持以下方式传递 Maven 额外参数（优先级从高到低）：

1. 程序调用 `DependencyResolverFactory.setMavenExtraArgs(...)`
2. JVM 系统属性: `-Dcodescope.mvn.args="-gs /path/to/settings.xml"`
3. 环境变量: `CODESCOPE_MVN_ARGS`

```bash
# JVM 系统属性（java -jar 时用）
java -Dcodescope.mvn.args="-gs /path/to/settings.xml" -jar codescope.jar

# 环境变量
export CODESCOPE_MVN_ARGS="-gs /path/to/settings.xml"
```

自动检测 Maven Wrapper（`mvnw` / `mvnw.cmd`）和 `MAVEN_HOME`。

单次 `mvn dependency:build-classpath` 调用有超时保护（默认 600 秒），避免 Maven 卡住时工具无限挂起。超时报错会提示常见原因（依赖尚未下载完成或网络需要代理）；首次拉取大量依赖时可先用上面的 `-gs` 指定代理 settings，依赖下载完成后重试会命中 classpath 缓存：

```bash
java -Dcodescope.mvn.timeout=1200 -jar codescope.jar   # 覆盖为 1200 秒
```

## 限制

- 支持 Maven 项目（调用 `mvn dependency:build-classpath` 获取依赖），Gradle 后续加入
- **多模块 / 聚合工程**：classpath 是逐模块解析的，兄弟模块只有在安装到本地仓库后才能被解析。首次使用未构建过的聚合工程会报 `Could not find artifact <g>:<a>:jar:<v>`；此时在**工程根目录**执行一次 `mvn install -DskipTests` 即可，报错也会指出缺失的构件对应哪个模块。
- `project` 可为绝对或相对路径（相对路径按进程工作目录解析）；缺省时使用 host 通过 MCP `roots` 广播的工作区根
- 重载需用 `arity` 或 `paramTypes` 消歧

## 测试

```bash
mvn test
# 337 个测试
```
