# Clast v2 设计决策记录

本文档记录 Clast v2 重构与底层架构简化后确立的核心运行时、模型与构建期设计契约。

## 1. 构建组合与质量门禁

- 代码生成器与 Schema 同步逻辑位于标准 Gradle composite build [build-logic](../build-logic/build.gradle.kts)（不再使用独立的 `buildSrc`），根项目 `check` 与 `build` 自动串联 `:build-logic:test`。
- `SchemaResolver.auditDumperCoverage` 按 visitor 对应节点及其继承树（自身、祖先、子类）精确核对 `JSONNodeDumper.cpp` 导出的键，并通过方法参数类型区分 `Visit(Decl)`、`Visit(Stmt)`、`Visit(Type)`、`Visit(Attr)`、`Visit(Comment)`、`Visit(QualType)` 等通用重载及辅助结构体（`ignoredAuxiliaryVisitors`），先剥离 C++ 注释再扫描键与位置容器，`GenerateAstModelTask` 对未分类新键或已失效 `ignoredDumperKeys`/`ignoredAuxiliaryVisitors` 直接失败。
- `SyncClangSchemaTask` 从 `JSONNodeDumper.cpp` 自动提取带有 `writeSourceLocation`/`writeBareSourceLocation`/`writeSourceRange`/`Visit(...)` 的外延容器键（`locationContainerKeys`，如 `explicitTemplateArgs`、`defaultArg`、`templateArgsAsWritten`），并关闭增量 UP-TO-DATE 判定，确保固定 `-PllvmSourceDir` 下局部上游文件改动必触发重同步。

## 2. 统一解码契约、独立 `arrayFiller` 与原始属性边界

- **独立 `arrayFiller()`、$O(1)$ `children()` 视图与严格槽位验证**：`AstDecoder` 将 `InitListExpr` 与 `CXXParenListInitExpr` 的 `array_filler[0]` 解码为独立的 `@Nullable AstNode arrayFiller()` 字段，`inner()` 与 `initializers()` 仅保留真实初始化器列表；其余具体节点与回退节点统一通过 `NodeBuffer.freezeInnerWithFiller()` 保留意外出现的 `array_filler[0]`；`InitListExpr.children()` / `CXXParenListInitExpr.children()` 通过包级私有 `PrependedList` 提供 $O(1)$ 无复制只读 `RandomAccess` 视图，整体遵循 `array_filler` 先于 `inner` 的 JSON 文档顺序。`inner` 与 `array_filler` 中的显式 JSON `null` 统一按 `INVALID_AST` 拒绝，避免静默移位控制流槽位；错误诊断同时精确区分 `.inner[i]` 与 `.array_filler[i]` 路径；此外 `AstDecoder` 强制设定 `MAX_JSON_NESTING_DEPTH = 65_536` 嵌套护栏，`AstStream.trySplit()` 显式返回 `null` 防止 `.parallel()` 触发 spliterator 缓冲。
- **有界字符串去重池**：`ParseContext` 改用固定 4096 槽位直接映射缓存数组，无论流式读取多少唯一路径或 C++ 模板 `qualType`，上下文驻留内存保持严格有界；且仅对可继承路径/类型/枚举类字段做去重，不在高基数 `NamedDecl.name` 上开启去重（同槽位 `intern` 一致性由 `SchemaResolver.verify` 强校验）。
- **按需原始属性保留（`buf.retainRaw`）、键序保真与无损数值容错**：即使开启 `retainRawAttributes()`，一旦读取到 `"kind"` 且属于已知建模节点类型（`AstNodeBridge.isKnownKind`），解码器立即清空暂存并关闭当前节点的 `buf.retainRaw`，避免为已知节点分配 `rawAttributes` Map；在 `UnknownNode` 与 `Other*` 回退节点上，匹配 Clast Schema 的已知键保留解码后的 Clast 对象（`QualType`（含 `typeAliasDeclId`）、`NodeRef`、`SourceLocation` 等），未知键保留原始 JSON 值（显式 JSON `null` 用 `JsonNull.INSTANCE` 表示），并通过 `Collections.unmodifiableMap(new LinkedHashMap<>(...))` 在只读契约下保留 JSON 键插入顺序（含嵌套对象）。对于 `INT`/`LONG`/`INT_LIST` 等数值键出现超出有符号 32/64 位范围的整数时，解码器捕获 `InputCoercionException` 并回退至 `Long`/`BigInteger` 无损保留（若开启 `retainRawAttributes()`）而不中止解析；类型化的 `readIntList` 忽略超 32 位元素，仅在开启 `retainRawAttributes()` 的未知节点上由 `rawAttributes` 保留。
- **键序无关的早期剪枝与同构位置追踪**：仅当最高优先级来源 `buf.loc` 已给出明确有效文件时才在 `"inner"`/`"array_filler"` 处提前剪枝，缺少 `loc` 或仅见 `loc: {}` 的情况一律延迟至 `END_OBJECT` 按 `loc` -> `range.begin` -> 继承文件统一判定，保证显式坐标下的过滤结果与 JSON 属性顺序无关，且 `TopLevelFilter` 每个顶层声明最多调用一次。常规跳过、开启 `retainRawAttributes()` 时的 `JsonValues.readRawValue` 以及顶层剪枝 `JsonValues.skipAndTrackLocations` 共用 Schema 生成的 `FieldDecoder.isLocationKey` 与 `FieldDecoder.isLocationContainerKey`，严格只在 AST 节点、`range`、位置对象及已知含位置容器内追踪位置事件，避免跳过 `explicitTemplateArgs` 等未建模容器后污染后续坐标，也不进入任意扩展元数据内部。

## 3. `SourceLocation` 和类型（`Bare` | `Macro`）与坐标分离

- `SourceLocation` 建模为 `public sealed interface SourceLocation permits SourceLocation.Bare, SourceLocation.Macro`：
  - `SourceLocation.Bare` 持有 `(file, line, col, offset, tokLen, presumedFile, presumedLine)`，物理坐标与 `#line` 逻辑坐标严格分离，通过 `ParseContext.resolveBareLocation` 按 Clang `JSONNodeDumper::writeBareSourceLocation` 差量规则各自继承。
  - `SourceLocation.Macro` 仅持有 `(expansionLoc, spellingLoc)`，不携带无用的裸坐标字段，并提供迭代栈安全的 `primaryBare()`、`equals()` 与 `hashCode()`。
- 接口统一暴露 `effectiveFile()`/`effectiveLine()`/`effectiveCol()`/`effectivePath()` 与 `physicalFile()`/`physicalLine()`/`physicalPath()`；`AstParser.Builder#filterByPhysicalFile()` 允许绕过 `#line` 指令按物理文件过滤。同时明确契约：物理坐标完全保真，而 `#line` 逻辑坐标在遇到上游与上一项或物理坐标同值而被 Clang 省略时只能尽力还原，且差量压缩本身依赖 JSON 事件流顺序。

## 4. 统一密封接口 AST 模型与无锁桥接

- **纯密封接口 + 包级私有实现**：`DeclNode`..`CommentNode` 中所有 647 个节点（含抽象节点与 608 个具体节点）及 `Other*`均统一生成为同编译单元内的嵌套 `sealed interface`，不再生成公开 `record` 构造器或 `DeclNode.CXXRecordDecl.Impl` 嵌套实现类型；所有具体实现与 `Other*Impl` 均为继承 `AbstractAstNode` 的包级私有 `static final class`（位于 `<Cat>Impls`），通过包级私有 `dev.gateguardian.clast.ast.NodeFactory` 构造。
- **对象身份语义**：AST 节点（生成节点及 `UnknownNode`）默认继承 $O(1)$ 引用身份 `equals` / `hashCode`，移除了生成 `AstNodeSupport` 与 608 处防御性拷贝构造器，`AbstractAstNode.toString()` 提供有界摘要。`AstNode.id()` 明确为单次 Clang JSON dump 内的指针派生标识，不跨进程或跨翻译单元稳定。
- **无静态锁环路桥接与十六进制解析护栏**：未导出的 `dev.gateguardian.clast.internal.AstNodeBridge` 不含 `static {}` 块，`register` 通过 `synchronized` 保证一次性注册原子性；首次使用时触碰 `NullNode.INSTANCE` 触发 `NullNode` 静态初始化并注册 `NodeFactory::create` 与 `NodeFactory::isKnownKind`，零反射、兼容 classpath 与 JPMS，且不存在双向 `<clinit>` 死锁。`HexIdParser.parse(JsonParser)` 在 `getStringCharacters()` 返回 `null` 时回退至 `getString()`，并将非法或超 64 位 ID 统一降级为 `0L`。
- **真实语义与类型契约**：为 `DeclNode` 补充与 `JSONNodeDumper::Visit(const Decl *)` 对齐的 `isUsed()` 与 `isReferenced()`（文档注明上游 `if/else if` 互斥输出）；为 `QualType` 补充 `typeAliasDeclId`；为 `StaticAssertDecl` 补充 `condition()` 与 `messageExpr()`，修正 `IfStmt` 在 `if consteval` 下的槽位偏移；`CType.parse()` 仅忽略 `_Nullable`/`_Nonnull`/`_Null_unspecified`，对 `typeof` / `typeof_unqual` / `decltype` / `_BitInt` / `_Alignas` / 未建模 ABI 关键字保守返回 `Optional.empty()`（保留 `QualType.parseDesugared()` 退路），并将平铺指针、数组和函数后缀统一纳入 `MAX_DEPTH = 256` 树高预算，避免极深类型在 `toCString()` 或 `hashCode()` 时栈溢出。

## 5. 按需索引与明确的重声明查询 API

- `AstIndex` 基于 `AstNode.children()` 建立索引（将 `arrayFiller` 纳入 `idIndex`、`parentIndex` 与 `findAllById`），通过 `nodeRichness` / `isDefinition` 评分在同 `id` 多存根场景下选出最完整节点作为 `idIndex` 代表，并用 `findAllById(long)` 保留全部出现位置。
- 移除语义模糊的 `canonicalOf(DeclNode)`，重声明链查询收敛为三个职责清晰的 API，且全数基于 `lexicalEnclosingScope` 穿透 `RedeclarableTemplateDecl` 包装与 `LinkageSpecDecl` 判断定义上下文：
  - `redeclarationsOf(DeclNode)`：返回当前索引内有序重声明链 `[first, ..., latest]`（无链时归一化为同 ID 代表单元素列表）；
  - `firstDeclarationOf(DeclNode)`：返回当前索引内可见的首声明（无链时归一化为同 ID 代表，调用方可用 `previousDeclId() == 0L` 判断上游前置声明是否因过滤而缺失）；
  - `definitionOf(DeclNode)`：返回声明链中的定义节点或同 ID 重复存根中的完整定义，覆盖结构体/枚举、函数（含 `= default` / `= delete`）、变量（区分单行无花括号 `extern "C"` 与花括号块、类内静态成员规则及 `VarTemplateDecl` 内外包装），在仅存在前向声明或 JSON 信息不足（如 Clang 不输出标志位的空 `enum` 定义、缺少外层作用域的孤立子树）时返回 `Optional.empty()`。
- `qualifiedNameOf` 明确界定为可读词法/上下文路径，不承诺跨重载或模板特化唯一；同 dump 内的节点身份归一化请使用非零 `AstNode.id()`（或经由 `AstIndex.findById` / `firstDeclarationOf` 归一化后的对象）。
