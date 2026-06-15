package com.universe.demo.sender;

import com.universe.demo.model.ClipboardMessage;
import com.universe.demo.util.ClipboardUtils;
import com.google.gson.Gson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 文件分片发送端 (LocalSender) - 命令行版本（支持续传）
 * <p>
 * 使用操作系统 split 命令将大文件分割为小片，然后逐片通过剪贴板文本通道发送。
 * 支持续传：发送中断后重启，可从上次进度继续发送。
 * 临时目录命名基于源文件路径哈希，便于重启时查找历史会话。
 */
public class LocalSender {

    private static final Logger log = LoggerFactory.getLogger(LocalSender.class);
    private static final Gson gson = new Gson();
    private static final int DEFAULT_CHUNK_SIZE_KB = 48;

    private final File sourceFile;
    private int chunkSizeKb;          // 续传时可被 meta 中的值覆盖
    private String transferId;        // 在 run() 中根据续传或新会话设置
    private String canonicalPath;     // 源文件规范路径，用于 meta 和哈希计算
    private final Scanner scanner;

    private File chunkDir;            // 分片临时目录
    private List<File> chunkFiles;    // 分片文件列表（按序号排列）
    private int totalChunks;
    private int currentSeq = 1;
    private int resumeFromSeq = 0;    // 续传起始序号，0=新传输

    /** 发送端元数据，持久化到 meta.json 用于续传 */
    private static class SenderMeta {
        String transferId;
        String filePath;
        long fileSize;
        int chunkSizeKb;
        int totalChunks;
        int lastSentSeq;
    }

    public LocalSender(File sourceFile, int chunkSizeKb) {
        this.sourceFile = sourceFile;
        this.chunkSizeKb = chunkSizeKb > 0 ? chunkSizeKb : DEFAULT_CHUNK_SIZE_KB;
        this.scanner = new Scanner(System.in);
    }

    /**
     * 执行发送流程（含续传检测）。
     */
    public void run() {
        printBanner();

        // 计算规范路径和哈希
        try {
            canonicalPath = sourceFile.getCanonicalPath();
        } catch (IOException e) {
            System.err.println("[错误] 获取文件规范路径失败: " + e.getMessage());
            return;
        }

        String pathHash = computePathHash(canonicalPath);
        String chunkDirName = "clip_send_" + pathHash;
        File sendDir = new File(System.getProperty("java.io.tmpdir"), chunkDirName);
        File metaFile = new File(sendDir, "meta.json");

        SenderMeta meta = null;
        boolean isResume = false;

        // 检测是否存在可续传的会话
        if (sendDir.exists() && metaFile.exists()) {
            meta = readSenderMeta(metaFile);
            if (meta != null) {
                if (meta.filePath.equals(canonicalPath) && meta.fileSize == sourceFile.length()) {
                    // 有效续传会话
                    System.out.println();
                    System.out.println("检测到未完成的传输会话:");
                    System.out.println("  文件: " + meta.filePath);
                    System.out.println("  TransferID: " + meta.transferId);
                    System.out.println("  上次已发送到: 第 " + meta.lastSentSeq + " / " + meta.totalChunks + " 片");
                    System.out.println("  分片大小: " + meta.chunkSizeKb + " KB");
                    System.out.print("是否续传? (y/n, 默认 y): ");
                    String choice = scanner.nextLine().trim();

                    if (choice.isEmpty() || choice.equalsIgnoreCase("y")) {
                        int defaultSeq = Math.min(meta.lastSentSeq + 1, meta.totalChunks);
                        System.out.print("请输入续传起始分片序号 (1-" + meta.totalChunks +
                                ", 上次发送到第" + meta.lastSentSeq + "片, 回车默认" + defaultSeq + "): ");
                        String seqInput = scanner.nextLine().trim();
                        if (seqInput.isEmpty()) {
                            resumeFromSeq = defaultSeq;
                        } else {
                            try {
                                resumeFromSeq = Integer.parseInt(seqInput);
                                if (resumeFromSeq < 1 || resumeFromSeq > meta.totalChunks) {
                                    System.err.println("[错误] 序号范围应为 1-" + meta.totalChunks);
                                    return;
                                }
                            } catch (NumberFormatException e) {
                                System.err.println("[错误] 无效序号");
                                return;
                            }
                        }
                        isResume = true;
                    } else {
                        // 用户选择重新开始
                        cleanupDir(sendDir);
                    }
                } else {
                    // 文件已变化，无法续传
                    if (meta.fileSize != sourceFile.length()) {
                        System.err.println("[提示] 源文件大小已变化(" + meta.fileSize + " → " + sourceFile.length() + "), 无法续传，将重新开始");
                    } else {
                        System.err.println("[提示] 文件路径已变化，无法续传，将重新开始");
                    }
                    cleanupDir(sendDir);
                }
            } else {
                // meta.json 无效
                cleanupDir(sendDir);
            }
        }

        if (isResume) {
            // 续传模式：复用 TransferID，跳过 split
            this.transferId = meta.transferId;
            this.chunkSizeKb = meta.chunkSizeKb;
            this.chunkDir = sendDir;
            this.totalChunks = meta.totalChunks;
            this.currentSeq = resumeFromSeq;

            // 收集现有分片文件
            File[] files = sendDir.listFiles((dir, name) -> name.startsWith("chunk_"));
            if (files == null || files.length == 0) {
                System.err.println("[错误] 续传目录中没有分片文件，无法续传");
                return;
            }
            chunkFiles = Arrays.stream(files)
                    .filter(File::isFile)
                    .sorted(Comparator.comparing(File::getName))
                    .collect(Collectors.toList());

            if (chunkFiles.size() != totalChunks) {
                System.err.println("[错误] 分片文件数量(" + chunkFiles.size() + ")与元数据记录(" + totalChunks + ")不一致");
                System.err.println("[提示] 建议删除临时目录重新开始: " + sendDir.getAbsolutePath());
                return;
            }

            printSummary();
        } else {
            // 新会话：生成新 TransferID，执行 split
            this.transferId = UUID.randomUUID().toString();
            if (!splitFile(sendDir)) {
                return;
            }
            writeSenderMeta(0);
            printSummary();
        }

        // 写入 START（携带 ChunkSizeKb 和 ResumeFrom）
        if (!writeStart()) {
            return;
        }

        // 逐片发送 DATA
        if (!sendAllChunks()) {
            // 传输中断，保留分片以便续传
            updateSenderMeta(currentSeq - 1);
            log.info("传输中断，分片文件保留以便续传 | 目录: {}", chunkDir.getAbsolutePath());
            System.out.println("[提示] 分片文件已保留，下次启动可续传");
            return;
        }

        // 等待接收端拉取最后一片
        waitBeforeEnd();

        // 写入 END
        writeEnd();

        // 传输完成，清理分片文件
        cleanupChunks();
    }

    // ========== 各步骤实现 ==========

    private void printBanner() {
        System.out.println();
        System.out.println("╔══════════════════════════════════════════╗");
        System.out.println("║     文件分片发送端 (Local Sender)         ║");
        System.out.println("╚══════════════════════════════════════════╝");
    }

    /**
     * 使用操作系统的 split 命令分割文件。
     */
    private boolean splitFile(File sendDir) {
        this.chunkDir = sendDir;
        if (!chunkDir.exists()) {
            if (!chunkDir.mkdirs()) {
                System.err.println("[错误] 无法创建临时分片目录: " + chunkDir.getAbsolutePath());
                return false;
            }
        }

        String prefix = new File(chunkDir, "chunk_").getAbsolutePath();
        String sizeArg = chunkSizeKb + "k";

        System.out.println("[发送] 正在使用 split 命令分割文件...");
        System.out.println("  原始文件 : " + sourceFile.getAbsolutePath());
        System.out.println("  分片大小 : " + chunkSizeKb + " KB");
        System.out.println("  分片目录 : " + chunkDir.getAbsolutePath());

        try {
            ProcessBuilder pb = new ProcessBuilder("split", "-b", sizeArg, sourceFile.getAbsolutePath(), prefix);
            pb.redirectErrorStream(true);
            Process process = pb.start();

            String output = readProcessOutput(process);
            int exitCode = process.waitFor();

            if (exitCode != 0) {
                System.err.println("[错误] split 命令执行失败，退出码: " + exitCode);
                if (!output.isEmpty()) {
                    System.err.println("  输出: " + output);
                }
                cleanupDir(sendDir);
                return false;
            }
        } catch (IOException | InterruptedException e) {
            System.err.println("[错误] 执行 split 命令失败: " + e.getMessage());
            log.error("执行 split 命令失败", e);
            cleanupDir(sendDir);
            return false;
        }

        // 收集并排序分片文件
        File[] files = chunkDir.listFiles((dir, name) -> name.startsWith("chunk_"));
        if (files == null || files.length == 0) {
            System.err.println("[错误] split 后未找到分片文件");
            cleanupDir(sendDir);
            return false;
        }

        chunkFiles = Arrays.stream(files)
                .filter(File::isFile)
                .sorted(Comparator.comparing(File::getName))
                .collect(Collectors.toList());

        totalChunks = chunkFiles.size();
        System.out.println("[发送] 文件分割完成，共 " + totalChunks + " 个分片");
        log.info("split 完成 | 分片数: {} | 目录: {}", totalChunks, chunkDir.getAbsolutePath());
        return true;
    }

    private void printSummary() {
        long fileSize = sourceFile.length();
        System.out.println();
        System.out.println("文件路径  : " + sourceFile.getAbsolutePath());
        System.out.println("文件大小  : " + formatSize(fileSize));
        System.out.println("分片大小  : " + chunkSizeKb + " KB (Base64膨胀后约 " + (chunkSizeKb * 4 / 3) + " KB)");
        System.out.println("总分片数  : " + totalChunks);
        System.out.println("TransferID: " + transferId);
        if (resumeFromSeq > 0) {
            System.out.println("续传起始  : 第 " + resumeFromSeq + " 片");
        }
        System.out.println();
    }

    private boolean writeStart() {
        String fileName = sourceFile.getName();
        ClipboardMessage msg = ClipboardMessage.createStart(transferId, totalChunks, fileName, chunkSizeKb, resumeFromSeq);
        String json = gson.toJson(msg);

        System.out.println("[发送] 正在写入 START 到剪贴板...");
        if (ClipboardUtils.writeText(json)) {
            System.out.println("[发送] START 写入成功");
            log.info("已写入 START | TransferID: {} | Total: {} | FileName: {} | ChunkSizeKb: {} | ResumeFrom: {}",
                    transferId, totalChunks, fileName, chunkSizeKb, resumeFromSeq);
            System.out.println();
            if (resumeFromSeq > 0) {
                System.out.println("┌──────────────────────────────────────────┐");
                System.out.println("│ 续传模式: 从第 " + resumeFromSeq + " 片开始发送              │");
                System.out.println("│ 请在接收端确认就绪后，按回车发送分片       │");
                System.out.println("└──────────────────────────────────────────┘");
            } else {
                System.out.println("┌──────────────────────────────────────────┐");
                System.out.println("│ 请在接收端确认就绪后，按回车发送第 1 片    │");
                System.out.println("└──────────────────────────────────────────┘");
            }
            return true;
        } else {
            System.err.println("[错误] 写入 START 消息到剪贴板失败！");
            log.error("写入 START 到剪贴板失败");
            return false;
        }
    }

    private boolean sendAllChunks() {
        while (currentSeq <= totalChunks) {
            System.out.print("\n>>> 按回车发送第 " + currentSeq + "/" + totalChunks +
                    " 片 (输入 q 退出, 输入序号跳转发送指定分片): ");
            String input = scanner.nextLine().trim();

            if ("q".equalsIgnoreCase(input) || "quit".equalsIgnoreCase(input)) {
                System.out.println("[取消] 用户取消传输");
                log.info("用户取消传输，已发送 {} / {} 片", currentSeq - 1, totalChunks);
                ClipboardUtils.clear();
                return false;
            }

            // 检查是否输入了跳转序号
            if (!input.isEmpty()) {
                try {
                    int targetSeq = Integer.parseInt(input);
                    if (targetSeq < 1 || targetSeq > totalChunks) {
                        System.err.println("[错误] 序号范围应为 1-" + totalChunks);
                        continue;
                    }
                    currentSeq = targetSeq;
                    System.out.println("[跳转] 将发送第 " + currentSeq + "/" + totalChunks + " 片");
                } catch (NumberFormatException e) {
                    // 非数字输入忽略，当作回车处理
                }
            }

            if (!sendOneChunk()) {
                return false;
            }
        }
        return true;
    }

    private boolean sendOneChunk() {
        File chunkFile = chunkFiles.get(currentSeq - 1);
        byte[] chunkData;
        try {
            chunkData = Files.readAllBytes(chunkFile.toPath());
        } catch (IOException e) {
            System.err.println("[错误] 读取分片文件失败: " + chunkFile.getName() + " - " + e.getMessage());
            log.error("读取分片文件失败: {}", chunkFile.getName(), e);
            return false;
        }

        String payload = Base64.getEncoder().encodeToString(chunkData);
        ClipboardMessage msg = ClipboardMessage.createData(transferId, currentSeq, payload);
        String json = gson.toJson(msg);

        System.out.println("[发送] 正在写入 DATA[" + currentSeq + "/" + totalChunks +
                "] | 文件: " + chunkFile.getName() +
                " | Payload " + payload.length() + " 字符...");

        if (ClipboardUtils.writeText(json)) {
            System.out.println("[发送] DATA[" + currentSeq + "/" + totalChunks + "] 写入成功 (" + chunkData.length + " 字节)");
            log.info("已写入 DATA[{}] | 文件: {} | chars: {}", currentSeq, chunkFile.getName(), payload.length());

            // 更新 meta.json（不再删除分片文件，保留以便续传）
            updateSenderMeta(currentSeq);

            currentSeq++;

            if (currentSeq <= totalChunks) {
                System.out.println("[提示] 下一片: Seq=" + currentSeq + "，准备按回车发送");
            } else {
                System.out.println("[提示] 全部 " + totalChunks + " 个分片已发送完毕");
            }
            return true;
        } else {
            System.err.println("[错误] 写入 DATA[" + currentSeq + "] 到剪贴板失败！");
            log.error("写入 DATA[{}] 到剪贴板失败", currentSeq);
            return false;
        }
    }

    /**
     * 等待接收端拉取最后一片 DATA，避免 END 写入后立即覆盖剪贴板。
     */
    private void waitBeforeEnd() {
        System.out.println();
        System.out.println("┌──────────────────────────────────────────┐");
        System.out.println("│ 全部分片已写入，等待接收端拉取最后一片...  │");
        System.out.println("│ 确认接收端已收到最后一片后，按回车发送 END │");
        System.out.println("└──────────────────────────────────────────┘");

        try {
            for (int i = 2; i > 0; i--) {
                System.out.print("\r>>> " + i + " 秒后可输入...");
                Thread.sleep(1000);
            }
            System.out.print("\r>>> 现在可按回车发送 END: ");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        scanner.nextLine();
    }

    private void writeEnd() {
        ClipboardMessage msg = ClipboardMessage.createEnd(transferId);
        String json = gson.toJson(msg);

        System.out.println("\n[发送] 正在写入 END 到剪贴板...");
        if (ClipboardUtils.writeText(json)) {
            System.out.println("[发送] END 写入成功");
            log.info("已写入 END | TransferID: {}", transferId);

            System.out.println();
            System.out.println("╔══════════════════════════════════════════╗");
            System.out.println("║           传输完成！                      ║");
            System.out.println("║ 共发送 " + totalChunks + " 个分片                     ║");
            System.out.println("╚══════════════════════════════════════════╝");
        } else {
            System.err.println("[错误] 写入 END 消息到剪贴板失败！");
            log.error("写入 END 到剪贴板失败");
        }

        System.out.println("[提示] END 消息保留在剪贴板中，供接收端读取");
    }

    /**
     * 清理分片临时目录（仅在传输完成后调用）。
     */
    private void cleanupChunks() {
        if (chunkDir != null && chunkDir.exists()) {
            File[] remaining = chunkDir.listFiles();
            if (remaining != null) {
                for (File f : remaining) {
                    f.delete();
                }
            }
            if (chunkDir.delete()) {
                log.info("已清理分片临时目录: {}", chunkDir.getAbsolutePath());
            }
        }
    }

    // ========== 续传相关方法 ==========

    /**
     * 计算文件路径的 MD5 哈希，取前 8 位作为临时目录后缀。
     */
    private static String computePathHash(String path) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] hash = md.digest(path.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            String hex = Integer.toHexString(path.hashCode());
            while (hex.length() < 8) hex = "0" + hex;
            return hex.substring(0, 8);
        }
    }

    private SenderMeta readSenderMeta(File metaFile) {
        try {
            String json = new String(Files.readAllBytes(metaFile.toPath()), "UTF-8");
            return gson.fromJson(json, SenderMeta.class);
        } catch (Exception e) {
            log.warn("读取 meta.json 失败: {}", e.getMessage());
            return null;
        }
    }

    private void writeSenderMeta(int lastSentSeq) {
        SenderMeta meta = new SenderMeta();
        meta.transferId = transferId;
        meta.filePath = canonicalPath;
        meta.fileSize = sourceFile.length();
        meta.chunkSizeKb = chunkSizeKb;
        meta.totalChunks = totalChunks;
        meta.lastSentSeq = lastSentSeq;
        writeSenderMetaToFile(meta);
    }

    private void updateSenderMeta(int lastSentSeq) {
        writeSenderMeta(lastSentSeq);
    }

    private void writeSenderMetaToFile(SenderMeta meta) {
        File metaFile = new File(chunkDir, "meta.json");
        try {
            String json = gson.toJson(meta);
            Files.write(metaFile.toPath(), json.getBytes("UTF-8"));
            log.debug("已更新 meta.json | lastSentSeq: {}", meta.lastSentSeq);
        } catch (IOException e) {
            log.warn("写入 meta.json 失败: {}", e.getMessage());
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

    // ========== 工具方法 ==========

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
     * @param filePath    源文件路径
     * @param chunkSizeKb 分片大小(KB)，使用 0 表示默认值 48KB
     */
    public static void launch(String filePath, int chunkSizeKb) {
        File file = new File(filePath);
        if (!file.exists() || !file.isFile()) {
            System.err.println("[错误] 文件不存在或不可读: " + filePath);
            System.exit(1);
        }

        int size = chunkSizeKb > 0 ? chunkSizeKb : DEFAULT_CHUNK_SIZE_KB;
        LocalSender sender = new LocalSender(file, size);
        sender.run();
    }
}