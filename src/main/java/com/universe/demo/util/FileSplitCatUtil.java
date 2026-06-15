package com.universe.demo.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 纯 Java 实现的文件分片与合并工具，不依赖操作系统的 split / cat 命令。
 * 使用流式读写，避免大文件导致的内存溢出。
 */
public final class FileSplitCatUtil {

    private static final Logger log = LoggerFactory.getLogger(FileSplitCatUtil.class);
    private static final int BUFFER_SIZE = 64 * 1024; // 64KB 读写缓冲区

    private FileSplitCatUtil() {
    }

    /**
     * 将大文件按指定大小分片，每个分片写入目标目录。
     * <p>
     * 分片文件命名为 prefix + 后缀序号（如 chunk_aa, chunk_ab, ...），
     * 兼容原 split 命令的命名风格，保证与现有逻辑一致。
     *
     * @param sourceFile  源文件
     * @param outputDir   分片输出目录（需已存在）
     * @param prefix      分片文件名前缀（如 "/tmp/clip_xxx/chunk_"）
     * @param chunkSizeKb 每个分片的大小（KB）
     * @return 分片文件列表（按名称排序），失败返回 null
     */
    public static List<File> split(File sourceFile, File outputDir, String prefix, int chunkSizeKb) {
        long chunkSizeBytes = (long) chunkSizeKb * 1024;

        log.info("开始纯 Java 分片 | 源文件: {} | 分片大小: {}KB | 输出目录: {}",
                sourceFile.getAbsolutePath(), chunkSizeKb, outputDir.getAbsolutePath());

        byte[] buffer = new byte[BUFFER_SIZE];
        int suffixIndex = 0;

        try (InputStream in = new BufferedInputStream(new FileInputStream(sourceFile))) {
            while (true) {
                String suffix = toSuffix(suffixIndex);
                File chunkFile = new File(outputDir, prefix + suffix);

                long written = 0;
                try (OutputStream out = new BufferedOutputStream(new FileOutputStream(chunkFile))) {
                    while (written < chunkSizeBytes) {
                        long remaining = chunkSizeBytes - written;
                        int toRead = (int) Math.min(buffer.length, remaining);
                        int read = in.read(buffer, 0, toRead);
                        if (read == -1) {
                            break;
                        }
                        out.write(buffer, 0, read);
                        written += read;
                    }
                }

                if (written == 0) {
                    // 没有写入任何数据，说明源文件已读完，删除空分片
                    chunkFile.delete();
                    break;
                }

                suffixIndex++;
            }
        } catch (IOException e) {
            log.error("分片失败: {}", e.getMessage(), e);
            return null;
        }

        // 收集并排序分片文件
        File[] files = outputDir.listFiles((dir, name) -> name.startsWith(new File(prefix).getName()));
        if (files == null || files.length == 0) {
            log.error("分片后未找到分片文件");
            return null;
        }

        List<File> chunkFiles = Arrays.stream(files)
                .filter(File::isFile)
                .sorted(Comparator.comparing(File::getName))
                .collect(Collectors.toList());

        log.info("分片完成 | 分片数: {}", chunkFiles.size());
        return chunkFiles;
    }

    /**
     * 将多个分片文件按顺序合并为一个文件。
     * <p>
     * 使用流式读写，逐个分片顺序追加，避免大文件内存溢出。
     *
     * @param chunkFiles 分片文件列表（需按顺序排列）
     * @param outputFile 合并后的输出文件
     * @return 合并是否成功
     */
    public static boolean cat(List<File> chunkFiles, File outputFile) {
        log.info("开始纯 Java 合并 | 分片数: {} | 输出文件: {}", chunkFiles.size(), outputFile.getAbsolutePath());

        byte[] buffer = new byte[BUFFER_SIZE];

        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(outputFile))) {
            for (File chunkFile : chunkFiles) {
                try (InputStream in = new BufferedInputStream(new FileInputStream(chunkFile))) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                }
            }
        } catch (IOException e) {
            log.error("合并失败: {}", e.getMessage(), e);
            return false;
        }

        log.info("合并完成 | 输出文件: {} | 大小: {}", outputFile.getAbsolutePath(), outputFile.length());
        return true;
    }

    /**
     * 将序号转换为分片后缀（兼容 split 命令风格）。
     * <p>
     * 0 -> "aa", 1 -> "ab", ..., 25 -> "az", 26 -> "ba", ..., 675 -> "zz"
     * 可支持最多 676 个分片。如果需要更多，自动切换为数字后缀。
     */
    private static String toSuffix(int index) {
        if (index < 676) {
            // 双字母后缀: aa, ab, ..., zz
            char c1 = (char) ('a' + (index / 26));
            char c2 = (char) ('a' + (index % 26));
            return String.valueOf(c1) + c2;
        }
        // 超过 676 个分片时使用数字后缀
        return String.format("%04d", index);
    }
}
