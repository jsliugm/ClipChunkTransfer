package com.universe.demo.receiver;

import com.universe.demo.model.ClipboardMessage;
import com.universe.demo.util.ClipboardUtils;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 文件分片接收端 (CloudReceiver) - 命令行版本（支持续传）
 * <p>
 * 轮询系统剪贴板文本通道，解析 START / DATA / END 消息，
 * 将每个分片数据保存为独立的临时文件，全部接收完成后使用 cat 命令合并。
 * 支持续传：启动时扫描未完成会话，用户可指定续传起始序号。
 */
public class CloudReceiver {

    private static final Logger log = LoggerFactory.getLogger(CloudReceiver.class);
    private static final Gson gson = new Gson();
    private static final int DEFAULT_POLL_INTERVAL_MS = 500;

    // ========== 接收状态 ==========
    private enum State {
        WAITING_START, READY, RECEIVING, COMPLETED, ERROR
    }

    private State state = State.WAITING_START;
    private String sessionTransferId;
    private int totalChunks;
    private int receivedCount;
    private int expectedNextSeq = 1;
    private File outputDir;
    private File chunkDir;           // 分片临时目录
    private File outputFile;         // 最终合并输出文件
    private String sourceFileName;   // 原始文件名
    private String lastClipboardContent;

    // ========== 续传状态 ==========
    private boolean isResumeSession = false;  // 当前是否为续传会话
    private int resumeFromSeq = 0;            // 续传起始序号，0=新传输

    // ========== 轮询调度 ==========
    private ScheduledExecutorService scheduler;
    private final AtomicBoolean polling = new AtomicBoolean(false);

    /** 接收端元数据，持久化到 meta.json 用于续传 */
    private static class ReceiverMeta {
        String transferId;
        int totalChunks;
        String sourceFileName;
        int lastReceivedSeq;
    }

    public CloudReceiver(File outputDir) {
        this.outputDir = outputDir;
    }

    /**
     * 开始轮询监听（含续传扫描）。
     */
    public void start(int pollIntervalMs) {
        if (pollIntervalMs < 100) {
            pollIntervalMs = 100;
        }

        polling.set(true);
        printBanner();

        System.out.println("保存目录 : " + outputDir.getAbsolutePath());
        System.out.println("轮询间隔 : " + pollIntervalMs + " ms");

        // 启动时扫描未完成的接收会话
        scanResumeSessions();

        System.out.println("当前状态 : " + (isResumeSession ? "续传等待START" : "等待START"));
        System.out.println();
        System.out.println("┌──────────────────────────────────────────┐");
        System.out.println("│ 正在监听剪贴板... 等待发送端写入 START     │");
        System.out.println("│ 按 Ctrl+C 可停止监听                     │");
        System.out.println("└──────────────────────────────────────────┘");
        System.out.println();

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "clipboard-poller");
            t.setDaemon(true);
            return t;
        });

        scheduler.scheduleWithFixedDelay(this::pollClipboard, 0, pollIntervalMs, TimeUnit.MILLISECONDS);

        // 主线程等待
        while (polling.get()) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * 停止轮询监听。
     */
    public void stop() {
        polling.set(false);
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdown();
            try {
                scheduler.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        System.out.println("[接收] 已停止监听");
    }

    // ========== 启动时续传扫描 ==========

    /**
     * 扫描输出目录下的 clip_recv_* 目录，逐个提示是否续传。
     */
    private void scanResumeSessions() {
        File[] dirs = outputDir.listFiles((dir, name) -> name.startsWith("clip_recv_"));
        if (dirs == null || dirs.length == 0) {
            return;
        }

        Scanner scanner = new Scanner(System.in);
        for (File dir : dirs) {
            File metaFile = new File(dir, "meta.json");
            if (!metaFile.exists()) {
                continue;
            }

            ReceiverMeta meta = readReceiverMeta(metaFile);
            if (meta == null) {
                continue;
            }

            if (meta.lastReceivedSeq >= meta.totalChunks) {
                // 已完成，清理
                cleanupDir(dir);
                continue;
            }

            System.out.println();
            System.out.println("检测到未完成的接收会话:");
            System.out.println("  TransferID: " + meta.transferId);
            System.out.println("  原始文件名: " + meta.sourceFileName);
            System.out.println("  已接收: " + meta.lastReceivedSeq + " / " + meta.totalChunks + " 片");
            System.out.println("  分片临时目录: " + dir.getAbsolutePath());
            System.out.print("是否续传? (y/n, 默认 y): ");
            String choice = scanner.nextLine().trim();

            if (choice.isEmpty() || choice.equalsIgnoreCase("y")) {
                int defaultSeq = Math.min(meta.lastReceivedSeq + 1, meta.totalChunks);
                System.out.print("请输入准备接收的起始分片序号 (1-" + meta.totalChunks +
                        ", 已接收至第" + meta.lastReceivedSeq + "片, 回车默认" + defaultSeq + "): ");
                String seqInput = scanner.nextLine().trim();
                if (seqInput.isEmpty()) {
                    resumeFromSeq = defaultSeq;
                } else {
                    try {
                        resumeFromSeq = Integer.parseInt(seqInput);
                        if (resumeFromSeq < 1 || resumeFromSeq > meta.totalChunks) {
                            System.err.println("[错误] 序号范围应为 1-" + meta.totalChunks);
                            continue;
                        }
                    } catch (NumberFormatException e) {
                        System.err.println("[错误] 无效序号");
                        continue;
                    }
                }

                // 加载续传会话
                this.isResumeSession = true;
                this.sessionTransferId = meta.transferId;
                this.totalChunks = meta.totalChunks;
                this.sourceFileName = meta.sourceFileName;
                this.chunkDir = dir;
                this.expectedNextSeq = resumeFromSeq;
                this.receivedCount = resumeFromSeq - 1;  // 更新已接收计数
                this.state = State.READY;

                // 确定输出文件路径
                outputFile = new File(outputDir, sourceFileName);
                if (outputFile.exists()) {
                    String baseName = sourceFileName;
                    String ext = "";
                    int dotIdx = sourceFileName.lastIndexOf('.');
                    if (dotIdx > 0) {
                        baseName = sourceFileName.substring(0, dotIdx);
                        ext = sourceFileName.substring(dotIdx);
                    }
                    int seq = 1;
                    do {
                        outputFile = new File(outputDir, baseName + "_" + seq + ext);
                        seq++;
                    } while (outputFile.exists());
                }

                System.out.println("[续传] 已加载会话 | TransferID: " + meta.transferId +
                        " | 从第 " + resumeFromSeq + " 片开始接收");
                log.info("续传会话已加载 | TransferID: {} | 起始序号: {}", meta.transferId, resumeFromSeq);

                // 只处理第一个找到的续传会话
                break;
            } else {
                // 用户选择放弃，清理旧目录
                cleanupDir(dir);
                System.out.println("[提示] 已放弃该会话并清理临时文件");
            }
        }
    }

    // ========== 剪贴板轮询 ==========

    private void pollClipboard() {
        if (!polling.get()) return;

        String content = ClipboardUtils.readText();
        if (content == null || content.isEmpty()) return;

        // 内容未变化则跳过
        if (content.equals(lastClipboardContent)) return;
        lastClipboardContent = content;

        // 尝试解析 JSON
        ClipboardMessage msg;
        try {
            msg = gson.fromJson(content, ClipboardMessage.class);
        } catch (JsonSyntaxException e) {
            return; // 非本协议消息
        }

        if (msg == null || msg.getType() == null) return;

        // 正在接收中时，只处理当前会话的 DATA 消息，忽略其他 START/END/无关消息
        if (state == State.RECEIVING || state == State.READY) {
            if (!"DATA".equals(msg.getType())) {
                log.debug("接收中，忽略非DATA消息 | type: {} | state: {}", msg.getType(), state);
                return;
            }
            // DATA 消息由 handleData 内部校验 TransferID
        }

        switch (msg.getType()) {
            case "START":
                handleStart(msg);
                break;
            case "DATA":
                handleData(msg);
                break;
            case "END":
                handleEnd(msg);
                break;
        }
    }

    // ========== 消息处理 ==========

    private void handleStart(ClipboardMessage msg) {
        String tid = msg.getTransferID();
        int total = msg.getTotal();
        String fileName = msg.getFileName();
        int msgChunkSizeKb = msg.getChunkSizeKb();
        int msgResumeFrom = msg.getResumeFrom();

        if (tid == null || tid.isEmpty() || total <= 0) {
            System.err.println("[错误] START 消息格式异常: TransferID 或 Total 无效");
            return;
        }

        // 检查是否为续传模式（TransferID 匹配 + 目录已存在）
        boolean isResumeStart = isResumeSession && sessionTransferId != null
                && sessionTransferId.equals(tid) && chunkDir != null && chunkDir.exists();

        if (isResumeStart) {
            // 续传模式：不重建目录，从用户指定的起始序号开始接收
            // expectedNextSeq 已在 scanResumeSessions 中设置
            state = State.READY;

            System.out.println();
            System.out.println("╔══════════════════════════════════════════╗");
            System.out.println("║  识别到 START 消息 (续传模式)            ║");
            System.out.println("╠══════════════════════════════════════════╣");
            System.out.println("║ TransferID : " + tid);
            System.out.println("║ 总分片数   : " + total);
            System.out.println("║ 原始文件名 : " + sourceFileName);
            System.out.println("║ 输出文件   : " + outputFile.getAbsolutePath());
            System.out.println("║ 续传起始   : 第 " + expectedNextSeq + " 片");
            System.out.println("╠══════════════════════════════════════════╣");
            System.out.println("║ 发送端续传序号: " + (msgResumeFrom > 0 ? "第 " + msgResumeFrom + " 片" : "未指定"));
            System.out.println("╚══════════════════════════════════════════╝");

            if (msgResumeFrom > 0 && msgResumeFrom != expectedNextSeq) {
                System.out.println("[注意] 发送端起始序号(" + msgResumeFrom + ")与本端起始序号(" + expectedNextSeq + ")不一致！");
                System.out.println("[注意] 请确保两端起始序号一致，否则可能丢失或重复分片");
            }

            System.out.println();
            System.out.println("[提示] 请在发送端按回车开始发送分片");
            log.info("识别到 START(续传) | TransferID: {} | Total: {} | 起始: {}", tid, total, expectedNextSeq);
            return;
        }

        // 非续传：新会话或覆盖旧会话
        if (sessionTransferId != null && !isResumeSession) {
            System.out.println("[提示] 检测到新的 START，覆盖之前的会话: " + sessionTransferId);
            cleanupChunks();
        }

        // 放弃续传会话（如果存在但 START 的 TransferID 不匹配）
        if (isResumeSession && !tid.equals(sessionTransferId)) {
            System.out.println("[提示] 新的 START TransferID 与续传会话不匹配，放弃续传会话");
            if (chunkDir != null && chunkDir.exists()) {
                cleanupDir(chunkDir);
            }
            isResumeSession = false;
        }

        sessionTransferId = tid;
        totalChunks = total;
        receivedCount = 0;
        expectedNextSeq = 1;
        resumeFromSeq = 0;
        sourceFileName = (fileName != null && !fileName.isEmpty()) ? fileName : "received.dat";
        state = State.READY;

        // 创建分片临时目录
        String chunkDirName = "clip_recv_" + tid.replace("-", "").substring(0, 8);
        chunkDir = new File(outputDir, chunkDirName);
        if (!chunkDir.exists()) {
            if (!chunkDir.mkdirs()) {
                System.err.println("[错误] 无法创建分片临时目录: " + chunkDir.getAbsolutePath());
                state = State.ERROR;
                return;
            }
        }

        // 确定最终输出文件路径
        outputFile = new File(outputDir, sourceFileName);
        if (outputFile.exists()) {
            String baseName = sourceFileName;
            String ext = "";
            int dotIdx = sourceFileName.lastIndexOf('.');
            if (dotIdx > 0) {
                baseName = sourceFileName.substring(0, dotIdx);
                ext = sourceFileName.substring(dotIdx);
            }
            int seq = 1;
            do {
                outputFile = new File(outputDir, baseName + "_" + seq + ext);
                seq++;
            } while (outputFile.exists());
        }

        // 写入初始 meta.json
        writeReceiverMeta(0);

        System.out.println();
        System.out.println("╔══════════════════════════════════════════╗");
        System.out.println("║  识别到 START 消息                       ║");
        System.out.println("╠══════════════════════════════════════════╣");
        System.out.println("║ TransferID : " + tid);
        System.out.println("║ 总分片数   : " + total);
        System.out.println("║ 原始文件名 : " + sourceFileName);
        System.out.println("║ 输出文件   : " + outputFile.getAbsolutePath());
        System.out.println("╠══════════════════════════════════════════╣");
        System.out.println("║ 当前可开始接收的序号: 1                   ║");
        System.out.println("╚══════════════════════════════════════════╝");
        System.out.println();
        System.out.println("[提示] 请在发送端按回车开始发送分片");
        log.info("识别到 START | TransferID: {} | Total: {} | FileName: {}", tid, total, sourceFileName);
    }

    private void handleData(ClipboardMessage msg) {
        String tid = msg.getTransferID();
        int seq = msg.getSeq();
        String payload = msg.getPayload();

        // 校验 TransferID
        if (sessionTransferId == null) {
            System.err.println("[异常] 收到 DATA Seq=" + seq + " 但尚未收到 START，请检查传输顺序");
            state = State.ERROR;
            return;
        }
        if (!sessionTransferId.equals(tid)) {
            System.err.println("[异常] TransferID 不匹配！期望: " + sessionTransferId + " 实际: " + tid + "。丢弃该分片。");
            state = State.ERROR;
            return;
        }

        // 校验 Seq
        if (seq != expectedNextSeq) {
            System.err.println("[异常] Seq 不符合预期！期望: " + expectedNextSeq + " 实际: " + seq + "。请检查发送顺序。");
            state = State.ERROR;
            return;
        }

        // 校验 Payload
        if (payload == null || payload.isEmpty()) {
            System.err.println("[异常] DATA Seq=" + seq + " Payload 为空");
            state = State.ERROR;
            return;
        }

        // Base64 解码
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(payload);
        } catch (IllegalArgumentException e) {
            System.err.println("[异常] Base64 解码失败 Seq=" + seq + ": " + e.getMessage());
            state = State.ERROR;
            return;
        }

        // 保存为分片文件（如果已存在则覆盖）
        String chunkFileName = String.format("chunk_%03d", seq);
        File chunkFile = new File(chunkDir, chunkFileName);
        try {
            Files.write(chunkFile.toPath(), decoded);
        } catch (IOException e) {
            System.err.println("[错误] 写入分片文件失败: " + e.getMessage());
            log.error("写入分片文件失败", e);
            state = State.ERROR;
            return;
        }

        receivedCount++;
        expectedNextSeq++;
        state = State.RECEIVING;

        // 更新 meta.json
        updateReceiverMeta(seq);

        System.out.println("[接收] DATA[" + seq + "/" + totalChunks + "] 保存成功 → " +
                chunkFileName + " (" + decoded.length + " 字节)");

        if (expectedNextSeq <= totalChunks) {
            System.out.println("        准备接收下一序号: " + expectedNextSeq);
        } else {
            System.out.println("        已接收全部分片，等待 END 消息");
        }
        log.info("已接收 DATA[{}] | {} 字节 → {}", seq, decoded.length, chunkFileName);
    }

    private void handleEnd(ClipboardMessage msg) {
        String tid = msg.getTransferID();

        if (sessionTransferId == null) {
            System.err.println("[异常] 收到 END 但尚未收到 START");
            return;
        }
        if (!sessionTransferId.equals(tid)) {
            System.err.println("[异常] END TransferID 不匹配！期望: " + sessionTransferId + " 实际: " + tid);
            return;
        }

        System.out.println();
        if (receivedCount == totalChunks) {
            state = State.COMPLETED;

            // 使用 cat 命令合并分片文件
            boolean merged = mergeChunks();

            if (merged) {
                System.out.println("╔══════════════════════════════════════════╗");
                System.out.println("║           接收完成！                      ║");
                System.out.println("╠══════════════════════════════════════════╣");
                System.out.println("║ 已接收分片 : " + receivedCount + " / " + totalChunks);
                System.out.println("║ 输出文件   : " + outputFile.getAbsolutePath());
                System.out.println("╚══════════════════════════════════════════╝");
                log.info("接收完成 | {}/{} 分片 | 输出: {}", receivedCount, totalChunks, outputFile);
            } else {
                System.out.println("╔══════════════════════════════════════════╗");
                System.out.println("║  合并文件失败！                           ║");
                System.out.println("╚══════════════════════════════════════════╝");
                log.error("cat 合并文件失败 | 分片目录: {}", chunkDir.getAbsolutePath());
            }

            // 清理分片临时目录
            cleanupChunks();

            // 清空剪贴板并停止监听
            ClipboardUtils.clear();
            System.out.println("[提示] 已清空剪贴板");
            System.out.println("[提示] 接收端自动停止监听");
            stop();
        } else {
            state = State.ERROR;
            System.out.println("╔══════════════════════════════════════════╗");
            System.out.println("║  接收异常：分片不完整！                   ║");
            System.out.println("╠══════════════════════════════════════════╣");
            System.out.println("║ 已接收 : " + receivedCount + " / " + totalChunks);
            System.out.println("║ 缺失   : " + (totalChunks - receivedCount) + " 片");
            System.out.println("╚══════════════════════════════════════════╝");
            log.error("接收不完整 | {}/{} 分片", receivedCount, totalChunks);
            // 不清理分片，保留以便续传
            System.out.println("[提示] 分片临时目录已保留，重启后可续传: " + chunkDir.getAbsolutePath());
        }
    }

    /**
     * 使用操作系统的 cat 命令合并分片文件。
     */
    private boolean mergeChunks() {
        System.out.println("[接收] 正在使用 cat 命令合并 " + totalChunks + " 个分片文件...");

        File[] chunkFiles = chunkDir.listFiles((dir, name) -> name.startsWith("chunk_"));
        if (chunkFiles == null || chunkFiles.length == 0) {
            System.err.println("[错误] 未找到分片文件");
            return false;
        }

        java.util.Arrays.sort(chunkFiles, java.util.Comparator.comparing(File::getName));

        try {
            ProcessBuilder pb = new ProcessBuilder();
            pb.directory(chunkDir);

            StringBuilder catCmd = new StringBuilder("cat");
            for (File cf : chunkFiles) {
                catCmd.append(" ").append(cf.getName());
            }
            catCmd.append(" > ").append(outputFile.getAbsolutePath());

            pb.command("sh", "-c", catCmd.toString());
            pb.redirectErrorStream(true);

            Process process = pb.start();
            String output = readProcessOutput(process);
            int exitCode = process.waitFor();

            if (exitCode != 0) {
                System.err.println("[错误] cat 命令执行失败，退出码: " + exitCode);
                if (!output.isEmpty()) {
                    System.err.println("  输出: " + output);
                }
                return false;
            }

            System.out.println("[接收] cat 合并完成，输出文件: " + outputFile.getAbsolutePath() +
                    " (" + formatSize(outputFile.length()) + ")");
            log.info("cat 合并完成 | 输出: {} | 大小: {}", outputFile.getAbsolutePath(), outputFile.length());
            return true;
        } catch (IOException | InterruptedException e) {
            System.err.println("[错误] 执行 cat 命令失败: " + e.getMessage());
            log.error("执行 cat 命令失败", e);
            return false;
        }
    }

    // ========== 续传相关方法 ==========

    private ReceiverMeta readReceiverMeta(File metaFile) {
        try {
            String json = new String(Files.readAllBytes(metaFile.toPath()), "UTF-8");
            return gson.fromJson(json, ReceiverMeta.class);
        } catch (Exception e) {
            log.warn("读取 meta.json 失败: {}", e.getMessage());
            return null;
        }
    }

    private void writeReceiverMeta(int lastReceivedSeq) {
        if (chunkDir == null || sessionTransferId == null) return;
        ReceiverMeta meta = new ReceiverMeta();
        meta.transferId = sessionTransferId;
        meta.totalChunks = totalChunks;
        meta.sourceFileName = sourceFileName;
        meta.lastReceivedSeq = lastReceivedSeq;
        writeReceiverMetaToFile(meta);
    }

    private void updateReceiverMeta(int lastReceivedSeq) {
        writeReceiverMeta(lastReceivedSeq);
    }

    private void writeReceiverMetaToFile(ReceiverMeta meta) {
        File metaFile = new File(chunkDir, "meta.json");
        try {
            String json = gson.toJson(meta);
            Files.write(metaFile.toPath(), json.getBytes("UTF-8"));
            log.debug("已更新 meta.json | lastReceivedSeq: {}", meta.lastReceivedSeq);
        } catch (IOException e) {
            log.warn("写入 meta.json 失败: {}", e.getMessage());
        }
    }

    // ========== 辅助方法 ==========

    private void printBanner() {
        System.out.println();
        System.out.println("╔══════════════════════════════════════════╗");
        System.out.println("║    文件分片接收端 (Cloud Receiver)        ║");
        System.out.println("╚══════════════════════════════════════════╝");
    }

    /**
     * 清理分片临时目录（仅在传输完成后调用）。
     */
    private void cleanupChunks() {
        if (chunkDir != null && chunkDir.exists()) {
            File[] files = chunkDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    f.delete();
                }
            }
            if (chunkDir.delete()) {
                log.info("已清理分片临时目录: {}", chunkDir.getAbsolutePath());
            }
        }
    }

    private static void cleanupDir(File dir) {
        if (dir.exists()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    f.delete();
                }
            }
            dir.delete();
        }
    }

    private static String readProcessOutput(Process process) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }

    // ========== 启动入口 ==========

    /**
     * 命令行启动。
     *
     * @param outputDirPath  文件保存目录
     * @param pollIntervalMs 轮询间隔(ms)，传 0 使用默认值 500ms
     */
    public static void launch(String outputDirPath, int pollIntervalMs) {
        File dir = new File(outputDirPath);
        if (!dir.exists()) {
            if (!dir.mkdirs()) {
                System.err.println("[错误] 无法创建保存目录: " + outputDirPath);
                System.exit(1);
            }
        }
        if (!dir.isDirectory()) {
            System.err.println("[错误] 路径不是目录: " + outputDirPath);
            System.exit(1);
        }

        int interval = pollIntervalMs > 0 ? pollIntervalMs : DEFAULT_POLL_INTERVAL_MS;
        CloudReceiver receiver = new CloudReceiver(dir);

        // 注册 Ctrl+C 钩子
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\n[接收] 收到退出信号，正在停止...");
            receiver.stop();
        }));

        receiver.start(interval);
    }
}