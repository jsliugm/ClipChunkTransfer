package com.universe.demo.model;

/**
 * 剪贴板传输消息模型，对应协议中的 START / DATA / END 三种类型。
 */
public class ClipboardMessage {

    private String Type;
    private String TransferID;
    private int Total;
    private int Seq;
    private String Payload;
    private String FileName;
    private int ChunkSizeKb;   // START 时携带，分片大小(KB)
    private int ResumeFrom;    // START 时携带，0=新传输，>0=续传起始序号

    public ClipboardMessage() {
    }

    // ========== 工厂方法 ==========

    public static ClipboardMessage createStart(String transferId, int total, String fileName, int chunkSizeKb, int resumeFrom) {
        ClipboardMessage msg = new ClipboardMessage();
        msg.Type = "START";
        msg.TransferID = transferId;
        msg.Total = total;
        msg.FileName = fileName;
        msg.ChunkSizeKb = chunkSizeKb;
        msg.ResumeFrom = resumeFrom;
        return msg;
    }

    public static ClipboardMessage createData(String transferId, int seq, String payload) {
        ClipboardMessage msg = new ClipboardMessage();
        msg.Type = "DATA";
        msg.TransferID = transferId;
        msg.Seq = seq;
        msg.Payload = payload;
        return msg;
    }

    public static ClipboardMessage createEnd(String transferId) {
        ClipboardMessage msg = new ClipboardMessage();
        msg.Type = "END";
        msg.TransferID = transferId;
        return msg;
    }

    // ========== Getters & Setters ==========

    public String getType() {
        return Type;
    }

    public void setType(String type) {
        Type = type;
    }

    public String getTransferID() {
        return TransferID;
    }

    public void setTransferID(String transferID) {
        TransferID = transferID;
    }

    public int getTotal() {
        return Total;
    }

    public void setTotal(int total) {
        Total = total;
    }

    public int getSeq() {
        return Seq;
    }

    public void setSeq(int seq) {
        Seq = seq;
    }

    public String getPayload() {
        return Payload;
    }

    public void setPayload(String payload) {
        Payload = payload;
    }

    public String getFileName() {
        return FileName;
    }

    public void setFileName(String fileName) {
        FileName = fileName;
    }

    public int getChunkSizeKb() {
        return ChunkSizeKb;
    }

    public void setChunkSizeKb(int chunkSizeKb) {
        ChunkSizeKb = chunkSizeKb;
    }

    public int getResumeFrom() {
        return ResumeFrom;
    }

    public void setResumeFrom(int resumeFrom) {
        ResumeFrom = resumeFrom;
    }
}