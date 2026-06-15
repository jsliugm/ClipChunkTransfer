package com.universe.demo;

import com.universe.demo.sender.LocalSender;
import com.universe.demo.receiver.CloudReceiver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.util.Properties;
import java.util.Scanner;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.UIManager;

/**
 * 剪贴板文件分片传输工具入口 - 交互式命令行版本
 * <p>
 * 每一步都有提示，引导用户选择模式和输入参数。
 */
public class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);
    private static final Scanner scanner = new Scanner(System.in);

    /** 记忆上次传输文件路径的配置文件 */
    private static final File LAST_PATH_CONFIG = new File(
            new File(System.getProperty("user.dir"), "conf"), "last_path.properties");

    public static void main(String[] args) {
        System.out.println();
        System.out.println("========================================");
        System.out.println("   剪贴板文件分片传输工具 v1.0");
        System.out.println("========================================");
        System.out.println();

        // 第一步: 选择模式
        String mode = chooseMode();
        if (mode == null) {
            System.out.println("已退出。");
            return;
        }

        // 第二步: 根据模式收集参数
        switch (mode) {
            case "sender":
                runSenderInteractive();
                break;
            case "receiver":
                runReceiverInteractive();
                break;
        }

        scanner.close();
    }

    /**
     * 选择运行模式
     */
    private static String chooseMode() {
        while (true) {
            System.out.println("请选择运行模式:");
            System.out.println("  [1] 发送端 (sender) - 将本地文件分片写入剪贴板");
            System.out.println("  [2] 接收端 (receiver) - 从剪贴板读取并还原文件");
            System.out.println("  [0] 退出");
            System.out.println();
            System.out.print("请输入选项 (0/1/2): ");

            String input = readLineTrimmed();
            switch (input) {
                case "1":
                    return "sender";
                case "2":
                    return "receiver";
                case "0":
                    return null;
                default:
                    System.out.println("[提示] 无效选项，请重新输入。");
                    System.out.println();
            }
        }
    }

    /**
     * 交互式收集发送端参数并启动
     */
    private static void runSenderInteractive() {
        System.out.println();
        System.out.println("--- 发送端配置 ---");
        System.out.println();

        // 1. 文件路径
        String filePath = promptFilePath();

        // 2. 分片大小
        int chunkSizeKb = promptChunkSize();

        // 3. 确认
        System.out.println();
        System.out.println("--- 配置确认 ---");
        System.out.println("  文件路径: " + filePath);
        System.out.println("  分片大小: " + (chunkSizeKb > 0 ? chunkSizeKb : 48) + " KB");
        System.out.println();
        System.out.print("确认启动发送端? (y/n, 默认 y): ");

        String confirm = readLineTrimmed();
        if (!confirm.isEmpty() && !confirm.equalsIgnoreCase("y")) {
            System.out.println("已取消。");
            return;
        }

        System.out.println();
        log.info("启动发送端 | file: {} | chunkSize: {}KB", filePath, chunkSizeKb > 0 ? chunkSizeKb : 48);
        LocalSender.launch(filePath, chunkSizeKb);
    }

    /**
     * 交互式收集接收端参数并启动
     */
    private static void runReceiverInteractive() {
        System.out.println();
        System.out.println("--- 接收端配置 ---");
        System.out.println();

        // 1. 输出目录
        String outputPath = promptOutputPath();

        // 2. 轮询间隔
        int pollIntervalMs = promptPollInterval();

        // 3. 确认
        System.out.println();
        System.out.println("--- 配置确认 ---");
        System.out.println("  保存目录: " + outputPath);
        System.out.println("  轮询间隔: " + (pollIntervalMs > 0 ? pollIntervalMs : 500) + " ms");
        System.out.println();
        System.out.print("确认启动接收端? (y/n, 默认 y): ");

        String confirm = readLineTrimmed();
        if (!confirm.isEmpty() && !confirm.equalsIgnoreCase("y")) {
            System.out.println("已取消。");
            return;
        }

        System.out.println();
        log.info("启动接收端 | output: {} | pollInterval: {}ms", outputPath, pollIntervalMs > 0 ? pollIntervalMs : 500);
        CloudReceiver.launch(outputPath, pollIntervalMs);
    }

    /**
     * 通过图形界面选择文件 (发送端)，选择成功后保存路径到配置文件。
     */
    private static String promptFilePath() {
        while (true) {
            System.out.println("[发送] 请在弹出的文件选择对话框中选择要传输的文件...");
            String path = chooseFileByDialog();

            if (path == null) {
                System.out.println("[提示] 未选择文件，请重新选择。");
                continue;
            }

            File file = new File(path);
            if (!file.exists()) {
                System.out.println("[提示] 文件不存在: " + path);
                continue;
            }
            if (!file.isFile()) {
                System.out.println("[提示] 路径不是一个文件: " + path);
                continue;
            }
            if (!file.canRead()) {
                System.out.println("[提示] 文件不可读: " + path);
                continue;
            }

            // 保存文件路径到配置
            saveLastFilePath(path);

            System.out.println("  已选择: " + path);
            System.out.println("  文件大小: " + formatFileSize(file.length()));
            return path;
        }
    }

    /**
     * 弹出图形界面文件选择对话框，返回选择的文件路径；用户取消则返回 null。
     * 如果存在上次传输文件路径记录，则默认定位到该文件所在目录。
     */
    private static String chooseFileByDialog() {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }

        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("选择要传输的文件");
        chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);

        // 设置默认目录为上次传输文件所在目录
        String lastPath = loadLastFilePath();
        if (lastPath != null) {
            File lastDir = new File(lastPath).getParentFile();
            if (lastDir != null && lastDir.isDirectory()) {
                chooser.setCurrentDirectory(lastDir);
            }
        }

        // 创建一个隐藏的置顶窗口作为父窗口，确保文件选择对话框始终在最顶部显示
        JFrame parentFrame = new JFrame();
        parentFrame.setAlwaysOnTop(true);
        parentFrame.setVisible(true);
        parentFrame.setLocation(-10000, -10000);

        int result = chooser.showOpenDialog(parentFrame);
        parentFrame.dispose();

        if (result == JFileChooser.APPROVE_OPTION) {
            return chooser.getSelectedFile().getAbsolutePath();
        }
        return null;
    }

    /**
     * 从配置文件读取上次传输的文件路径，文件或目录不存在时返回 null（不报错）。
     */
    private static String loadLastFilePath() {
        if (!LAST_PATH_CONFIG.exists()) {
            return null;
        }
        try (InputStream in = new FileInputStream(LAST_PATH_CONFIG)) {
            Properties props = new Properties();
            props.load(in);
            return props.getProperty("lastFilePath");
        } catch (IOException e) {
            log.debug("读取上次文件路径配置失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 将文件路径保存到配置文件，目录或文件不存在时静默忽略（不报错）。
     */
    private static void saveLastFilePath(String filePath) {
        try {
            File confDir = LAST_PATH_CONFIG.getParentFile();
            if (!confDir.exists()) {
                if (!confDir.mkdirs()) {
                    log.debug("创建conf目录失败，跳过保存路径配置");
                    return;
                }
            }
            Properties props = new Properties();
            props.setProperty("lastFilePath", filePath);
            try (OutputStream out = new FileOutputStream(LAST_PATH_CONFIG)) {
                props.store(out, "ClipChunkTransfer - last sent file path");
            }
        } catch (IOException e) {
            log.debug("保存上次文件路径配置失败: {}", e.getMessage());
        }
    }

    /**
     * 提示输入分片大小 (发送端)
     */
    private static int promptChunkSize() {
        while (true) {
            System.out.print("请输入分片大小 KB (默认 48, 回车跳过): ");
            String input = readLineTrimmed();

            if (input.isEmpty()) {
                return 0; // 使用默认值
            }

            try {
                int size = Integer.parseInt(input);
                if (size <= 0) {
                    System.out.println("[提示] 分片大小必须大于 0，请重新输入。");
                    continue;
                }
                if (size > 20480) {
                    System.out.println("[提示] 分片大小建议不超过 20480 KB (20MB)，请重新输入。");
                    continue;
                }
                return size;
            } catch (NumberFormatException e) {
                System.out.println("[提示] 请输入有效的数字。");
            }
        }
    }

    /**
     * 提示输入输出目录 (接收端)
     */
    private static String promptOutputPath() {
        String defaultPath = new File(System.getProperty("user.dir"), "rec").getAbsolutePath();
        while (true) {
            System.out.print("请输入文件保存目录 (默认 " + defaultPath + ", 回车跳过): ");
            String path = readLineTrimmed();

            if (path.isEmpty()) {
                path = defaultPath;
            }

            File dir = new File(path);
            if (!dir.exists()) {
                System.out.print("  目录不存在，是否创建? (y/n, 默认 y): ");
                String create = readLineTrimmed();
                if (create.isEmpty() || create.equalsIgnoreCase("y")) {
                    if (dir.mkdirs()) {
                        System.out.println("  已创建目录: " + dir.getAbsolutePath());
                        return path;
                    } else {
                        System.out.println("[提示] 目录创建失败，请重新输入。");
                        continue;
                    }
                } else {
                    continue;
                }
            }
            if (!dir.isDirectory()) {
                System.out.println("[提示] 路径已存在但不是目录: " + path);
                continue;
            }
            if (!dir.canWrite()) {
                System.out.println("[提示] 目录不可写: " + path);
                continue;
            }

            return path;
        }
    }

    /**
     * 提示输入轮询间隔 (接收端)
     */
    private static int promptPollInterval() {
        while (true) {
            System.out.print("请输入轮询间隔 ms (默认 500, 回车跳过): ");
            String input = readLineTrimmed();

            if (input.isEmpty()) {
                return 0; // 使用默认值
            }

            try {
                int interval = Integer.parseInt(input);
                if (interval < 100) {
                    System.out.println("[提示] 轮询间隔太短，建议不小于 100ms，请重新输入。");
                    continue;
                }
                if (interval > 10000) {
                    System.out.println("[提示] 轮询间隔太长，建议不超过 10000ms，请重新输入。");
                    continue;
                }
                return interval;
            } catch (NumberFormatException e) {
                System.out.println("[提示] 请输入有效的数字。");
            }
        }
    }

    /**
     * 读取一行输入并去除首尾空白
     */
    private static String readLineTrimmed() {
        String line = scanner.nextLine();
        return line == null ? "" : line.trim();
    }

    /**
     * 格式化文件大小
     */
    private static String formatFileSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
