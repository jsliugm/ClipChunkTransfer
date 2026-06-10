# 续传功能设计文档 v2

---

## 一、核心思路

续传单位为**一个分片**。发送端和接收端各自在临时目录中持久化元数据(`meta.json`)，重启后可恢复会话。**用户可在发送端和接收端分别手动指定续传起始分片序号**，解决两端进度不一致的问题。接收端对已存在的分片数据直接覆盖。

---

## 二、发送端续传

### 2.1 唯一性标识

- 使用源文件的 **Canonical Path** 计算哈希，取前 8 位作为临时目录后缀
- 例：`/Users/apple/test.zip` → MD5 哈希前8位 = `a1b2c3d4` → 临时目录 `clip_send_a1b2c3d4`

### 2.2 元数据文件 `meta.json`

```json
{
  "transferId": "uuid-string",
  "filePath": "/canonical/path/to/file",
  "fileSize": 10485760,
  "chunkSizeKb": 48,
  "totalChunks": 100,
  "lastSentSeq": 50
}
```

- 每成功发送一个分片后更新 `lastSentSeq`
- 传输完成后清理整个临时目录
- `fileSize` 用于校验文件是否被修改

### 2.3 交互流程

1. 用户输入文件路径
2. 计算路径哈希，检查 `clip_send_<hash>` 目录是否存在且含有效 `meta.json`
3. 若存在且文件未变：
   ```
   检测到未完成的传输会话:
     文件: /path/to/file
     TransferID: xxxx
     上次已发送到: 第 50 / 100 片
     分片大小: 48 KB
   是否续传? (y/n, 默认 y):
   ```
4. **y → 续传**：
   ```
   请输入续传起始分片序号 (1-100, 上次发送到第50片, 回车默认51):
   ```
   - 用户可输入任意 1~totalChunks 之间的序号
   - 回车默认 = `lastSentSeq + 1`
   - 复用 TransferID，跳过 split
5. **n → 重新开始**：清理旧目录，生成新 TransferID，重新 split

### 2.4 校验

- 续传时验证源文件仍存在且大小未变
- 若文件大小变化 → 提示无法续传，建议重新开始

### 2.5 分片文件保留策略

- 发送成功后**不再删除**单个分片文件
- 仅在传输完成后统一清理

---

## 三、接收端续传

### 3.1 元数据文件 `meta.json`

```json
{
  "transferId": "uuid-string",
  "totalChunks": 100,
  "sourceFileName": "example.zip",
  "lastReceivedSeq": 45
}
```

- 每接收成功一个分片，更新 `lastReceivedSeq` 并写回文件

### 3.2 启动时扫描

1. 接收端启动后，扫描输出目录下的 `clip_recv_*` 目录
2. 对每个找到的目录，读取 `meta.json`
3. 若存在未完成会话：
   ```
   检测到未完成的接收会话:
     TransferID: xxxx
     原始文件名: example.zip
     已接收: 45 / 100 片
     分片临时目录: /path/to/clip_recv_xxxx
   是否续传? (y/n, 默认 y):
   ```
4. **y → 续传**：
   ```
   请输入准备接收的起始分片序号 (1-100, 已接收至第45片, 回车默认46):
   ```
   - 用户可输入任意 1~totalChunks 之间的序号
   - 回车默认 = `lastReceivedSeq + 1`
   - 加载会话状态，等待发送端从指定序号开始发送
5. **n → 放弃**：清理旧目录，开始新监听
6. 若有多个未完成会话，逐个提示

### 3.3 START 消息处理变更

- 收到 START 时，检查 `clip_recv_<tid_prefix>` 是否已存在且 TransferID 匹配
- **续传模式**（TransferID 匹配 + 目录已存在）：
  - 不重建目录
  - 从用户指定的起始序号开始接收
- **新会话**：照原逻辑创建新目录

### 3.4 DATA 消息处理变更

- `expectedNextSeq` 初始化为用户指定的起始序号
- **分片覆盖**：如果分片文件已存在（如 `chunk_003`），直接覆盖写入
- 仍保持顺序接收

---

## 四、ClipboardMessage 变更

```java
// 新增字段
private int ChunkSizeKb;   // START 时携带
private int ResumeFrom;    // START 时携带，0=新传输，>0=续传起始序号

// 工厂方法变更
createStart(transferId, total, fileName, chunkSizeKb, resumeFrom)
```

接收端收到 `ResumeFrom > 0` 的 START 时，显示提示让发送端和接收端对齐序号。

---

## 五、两端进度不一致的处理

| 场景 | 处理方式 |
|------|---------|
| 发送端进度领先（发到50，接收端收到45） | 接收端选择从46开始，发送端也从46开始发送 |
| 发送端进度落后（发到45，接收端收到50） | 不太可能，但接收端可选择从46开始，覆盖重复的 |
| 用户想重传某些分片 | 接收端指定起始序号（如从30开始），发送端也指定从30开始，接收端覆盖已有的 chunk_030~chunk_045 |
| 一端新启动，另一端有历史 | 新启动端无历史会话，按新传输处理；有历史端可选择放弃旧会话重新开始 |

**关键原则：起始序号由两端用户各自手动指定，互不强制约束。** 接收端对已存在分片一律覆盖，保证数据正确。

---

## 六、涉及修改的文件

| 文件 | 修改内容 |
|------|---------|
| `ClipboardMessage.java` | 新增 `ChunkSizeKb`、`ResumeFrom` 字段及 getter/setter，修改 createStart |
| `LocalSender.java` | 添加 meta.json 读写、续传检测、用户指定起始序号、保留分片文件 |
| `CloudReceiver.java` | 添加 meta.json 读写、启动扫描、用户指定起始序号、分片覆盖、START 续传识别 |
| `Main.java` | 发送端/接收端交互流程增加续传提示和起始序号输入 |

---

## 七、边界情况

1. **文件被修改后续传**：发送端检测 `fileSize` 变化 → 提示无法续传
2. **分片大小不一致**：续传时强制使用 meta.json 中记录的 chunkSizeKb
3. **手动删除临时目录**：视为无历史会话，从头开始
4. **接收端指定的起始序号 > 发送端发送的序号**：接收端等待，直到收到对应序号的 DATA
5. **用户输入无效序号**：提示重新输入，范围 1~totalChunks
