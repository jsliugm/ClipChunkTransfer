# ClipChunkTransfer

基于单向剪贴板文本通道的大文件分片传输工具。

## 背景

在部分企业云桌面（VDI）环境中，剪贴板同步策略被配置为**单向通道**：仅允许将本地内容复制到云桌面，禁止从云桌面反向复制。本工具利用允许的本地 → 云端剪贴板文本通道，将文件内容进行 **Base64 编码与分片**，通过**用户确认驱动的推进机制**，实现大文件从本地到云端的可靠传输。

## 功能特性

- **分片传输**：将大文件拆分为多个小块，逐片通过剪贴板传输
- **断点续传**：传输中断后重启，可从上次进度继续发送/接收
- **手动指定续传序号**：发送端和接收端可分别手动指定续传起始序号，解决两端进度不一致的问题
- **纯 Java 实现**：文件分片与合并不依赖操作系统命令，跨平台兼容
- **无加密**：本版本不包含加密/解密功能
- **会话隔离**：基于 TransferID 区分不同传输会话，避免数据混淆

## 技术栈

| 组件 | 技术 |
|------|------|
| 语言 | Java 8 |
| 构建 | Maven |
| JSON | Gson 2.8.9 |
| 日志 | SLF4J + Logback |
| 测试 | JUnit 5 |

## 项目结构

```
ClipChunkTransfer/
├── src/
│   └── main/java/com/universe/demo/
│       ├── Main.java                    # 交互式命令行入口
│       ├── sender/
│       │   └── LocalSender.java         # 发送端：分片、写入剪贴板、续传
│       ├── receiver/
│       │   └── CloudReceiver.java       # 接收端：轮询剪贴板、解析、合并、续传
│       ├── model/
│       │   └── ClipboardMessage.java    # 剪贴板消息模型（START/DATA/END）
│       └── util/
│           ├── ClipboardUtils.java      # 系统剪贴板读写工具
│           └── FileSplitCatUtil.java    # 纯 Java 文件分片与合并工具
├── docs/
│   └── resume-transfer-design.md        # 续传功能设计文档
└── pom.xml
```

## 协议设计

所有写入剪贴板的内容均为 **JSON 文本**，通过 `Type` 字段区分消息类型：

### START 消息

传输开始时写入一次，声明传输上下文：

```json
{
  "Type": "START",
  "TransferID": "uuid-string",
  "Total": 100,
  "FileName": "example.zip",
  "ChunkSizeKb": 48,
  "ResumeFrom": 0
}
```

### DATA 消息

每次用户确认后写入一个分片：

```json
{
  "Type": "DATA",
  "TransferID": "uuid-string",
  "Seq": 1,
  "Payload": "base64-encoded-string"
}
```

### END 消息

发送完最后一个分片后写入，标记传输结束：

```json
{
  "Type": "END",
  "TransferID": "uuid-string"
}
```

## 使用方式

### 编译

```bash
mvn clean package
```

打包产物为可执行 fat jar：`target/ClipChunkTransfer.jar`。

### 运行

```bash
java -jar target/ClipChunkTransfer.jar
```

或直接运行 `mvn exec:java`。

### 交互流程

1. **选择模式**：输入 `1` 为发送端，`2` 为接收端
2. **发送端**：
   - 在弹出的文件选择对话框中选择要传输的文件
   - 设置分片大小（默认 48KB）
   - 按回车逐片发送，每次发送前需在接收端确认就绪
3. **接收端**：
   - 设置文件保存目录（默认 `./rec`）
   - 设置轮询间隔（默认 500ms）
   - 程序自动监听剪贴板，接收到全部分片后自动合并

### 续传流程

1. **发送端续传**：重启后自动检测未完成的会话，选择续传后输入起始序号
2. **接收端续传**：启动时扫描输出目录下的 `clip_recv_*` 目录，提示是否续传并输入起始序号
3. **两端序号对齐**：用户需手动确保发送端和接收端的起始序号一致

## 分片规则

- 默认分片大小：48KB（原始数据），Base64 编码后约 64KB
- 分片文件命名：`chunk_aa`, `chunk_ab`, ...（兼容 split 命令风格，最多 676 个分片后切换为数字后缀）
- 临时目录：发送端使用系统临时目录 `clip_send_<path_hash>`，接收端在输出目录下创建 `clip_recv_<tid_prefix>`

## 会话推进时序

```
发送端                              接收端
  │                                   │
  │── START(TransferID, Total) ──────>│ (写入剪贴板 → 轮询读取)
  │                                   │── 解析 START，提示"可接收序号: 1"
  │<── 用户确认就绪 ─────────────────│
  │── DATA(Seq=1, Payload) ──────────>│── 解码保存，提示"准备接收序号: 2"
  │<── 用户确认就绪 ─────────────────│
  │── DATA(Seq=2, Payload) ──────────>│
  │         ...                       │         ...
  │── DATA(Seq=Total, Payload) ──────>│
  │── END(TransferID) ───────────────>│── 校验完整性，合并文件
  │                                   │
```

## 验收标准

1. 发送端写入 START 后，接收端成功解析并显示"当前可开始接收的序号：1"
2. 分片从 Seq=1 开始按序发送，接收端按序写入
3. 发送端写入 END 后，接收端校验全部分片并提示"接收完成"
4. 传输完成后分片临时文件被清理
5. 续传场景下，两端可从指定序号继续传输
