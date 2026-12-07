package com.callx.app.db;

/** Lean projection for the group "Shared Media" grid — see MessageDao#observeSharedMedia. */
public class SharedMediaRow {
    public String id;
    public long   timestamp;
    public String type;           // image | video | multi_media | file | document | pdf
    public String mediaUrl;
    public String thumbnailUrl;
    public String mediaItemsJson; // only for multi_media
    public String fileName;
}
