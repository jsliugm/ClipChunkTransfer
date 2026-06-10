package com.universe.demo.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.awt.datatransfer.*;

/**
 * 系统剪贴板工具类，封装文本读写与清理操作。
 */
public final class ClipboardUtils {

    private static final Logger log = LoggerFactory.getLogger(ClipboardUtils.class);

    private ClipboardUtils() {
    }

    /**
     * 向系统剪贴板写入文本。
     *
     * @param text 要写入的文本
     * @return 是否写入成功
     */
    public static boolean writeText(String text) {
        try {
            StringSelection selection = new StringSelection(text);
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            clipboard.setContents(selection, null);
            log.debug("已写入剪贴板，长度: {} 字符", text.length());
            return true;
        } catch (Exception e) {
            log.error("写入剪贴板失败: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * 从系统剪贴板读取文本内容。
     *
     * @return 剪贴板文本，如果无文本或读取失败则返回 null
     */
    public static String readText() {
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            Transferable contents = clipboard.getContents(null);
            if (contents != null && contents.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                return (String) contents.getTransferData(DataFlavor.stringFlavor);
            }
        } catch (Exception e) {
            log.debug("读取剪贴板失败: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 清空剪贴板内容。
     */
    public static void clear() {
        writeText("");
        log.info("已清空剪贴板");
    }
}
